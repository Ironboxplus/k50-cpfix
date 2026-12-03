/* SPDX-License-Identifier: GPL-2.0 */
/*
 * Fast TCPC receive path (tcpc_rx_fast, runtime, default 0). Included by cpfix.c.
 *
 * Why: the 20 W PPS source sometimes misses the phone's automatic GoodCRC; it then sends the
 * message again ~1 ms later and a third time ~1 ms after that. The MT6375 holds two received
 * messages; the vendor 5.10 worker reads the first one 2-3 ms after it arrived, so the third
 * copy finds the buffer full (RX_OVERFLOW), is not acknowledged, and the source soft-resets.
 *
 * What: the receive path of MediaTek's own later driver (kernel_device_modules-6.12
 * tcpc_mt6375.c / tcpci_alert.c): alert status and mask in one bulk read, no
 * set_alert_mask(0) / set_alert_mask(mask) around every alert, loop while an unmasked alert
 * is pending. Everything else is the vendor code.
 *
 * R1 mt6375_irq_work_handler+0x0: run cpfix_rx_work instead: the vendor steps in the vendor
 *    order (alert_done reinit, lock_typec, +0x1798 count, tcpci_alert loop with the 0x1DF
 *    PD_EVT latch, count, unlock, complete, enable_irq, pm_relax); additionally after a fast
 *    round it re-reads ALERT/ALERT_MASK and loops while an unmasked bit is pending, which is
 *    what the mask toggle achieved (a new edge on PD_IRQB, latched in 0x1DF).
 * R2 tcpci_alert+0x64 `blr x20` (ops->get_alert_status): in that worker, call
 *    cpfix_rx_get_status: ALERT and ALERT_MASK (0x10..0x13) in one read, mask stashed.
 * R3 tcpci_alert+0x90 `blr x20` (ops->get_alert_mask): the stash, no I2C.
 * R4 tcpci_alert+0xc4 / +0x24c `blr x20` (ops->set_alert_mask(0) / (mask)): skipped when the
 *    pending alerts are PD message bits only (RX, TX done, RX overflow); otherwise the vendor
 *    masking runs unchanged. Fast rounds are limited to the first CPFIX_RX_FAST_ROUNDS
 *    iterations of one work, so a bit tcpci_alert does not clear cannot spin.
 *
 * Offsets (ddata = work - 0x58, from the vendor code at R1, checked at load against
 * cpfix_rx_layout): dev +0x0, rmap +0x8, tcpc +0x18, irq +0x90; tcpc alert_done +0x2d18,
 * pending count +0x1798.
 */
#include <linux/completion.h>
#include <linux/delay.h>
#include <linux/interrupt.h>
#include <linux/kthread.h>
#include <linux/pm_wakeup.h>
#include <linux/regmap.h>

int tcpci_alert(struct tcpc_device *tcpc);
void tcpci_lock_typec(struct tcpc_device *tcpc);
void tcpci_unlock_typec(struct tcpc_device *tcpc);

#define CPFIX_RX_WORK_TCPC	(-0x40)
#define CPFIX_RX_WORK_RMAP	(-0x50)
#define CPFIX_RX_WORK_DEV	(-0x58)
#define CPFIX_RX_WORK_IRQ	0x38
#define CPFIX_RX_TCPC_DONE	0x2d18
#define CPFIX_RX_TCPC_PENDING	0x1798
#define CPFIX_RX_REG_ALERT	0x10
#define CPFIX_RX_REG_PD_EVT	0x1df
#define CPFIX_RX_PD_BITS	0x0474	/* RX_STATUS, TX_FAILED, TX_DISCARDED, TX_SUCCESS, RX_OVERFLOW */
#define CPFIX_RX_FAST_ROUNDS	3
#define CPFIX_BLR_X20		0xd63f0280

/* instruction words of the running vendor code that encode the offsets above */
static const struct { unsigned int off; u32 insn; const char *what; } cpfix_rx_layout[] = {
	{ 0x40, 0xf85c0268, "ldur x8, [x19, #-0x40]: tcpc" },
	{ 0x44, 0xb92d191f, "str wzr, [x8, #0x2d18]: alert_done.done" },
	{ 0x54, 0x5282f309, "mov w9, #0x1798: pending count" },
	{ 0x8c, 0xf85b0260, "ldur x0, [x19, #-0x50]: rmap" },
	{ 0x94, 0x52803be1, "mov w1, #0x1df: PD_EVT" },
	{ 0x144, 0x5285a309, "mov w9, #0x2d18: alert_done" },
	{ 0x150, 0xb9403a60, "ldr w0, [x19, #0x38]: irq" },
	{ 0x158, 0xf85a8260, "ldur x0, [x19, #-0x58]: dev" },
};

static int cp_tcpc_rx_fast;
static bool cpfix_rx_ready;			/* layout verified */
static atomic_t cpfix_rx_inside = ATOMIC_INIT(0);	/* threads executing redirected code */
static struct task_struct *cpfix_rx_task;	/* the worker while it runs cpfix_rx_work */
static struct regmap *cpfix_rx_map;
static bool cpfix_rx_in_alert;			/* inside a fast tcpci_alert call */
static struct {
	bool valid, fast;
	u32 mask;
} cpfix_rx_stash;
static atomic_long_t cpfix_rx_works, cpfix_rx_rounds, cpfix_rx_fast_rounds, cpfix_rx_loops,
	cpfix_rx_skipped_io;

static bool cpfix_rx_mine(void)
{
	return READ_ONCE(cpfix_rx_in_alert) && current == READ_ONCE(cpfix_rx_task);
}

/* R2 target: ops->get_alert_status(tcpc, &alert) with the mask in the same transfer */
static int cpfix_rx_get_status(struct tcpc_device *tcpc, u32 *alert)
{
	u8 b[4];
	int ret = regmap_bulk_read(cpfix_rx_map, CPFIX_RX_REG_ALERT, b, sizeof(b));

	if (!ret) {
		u32 a = b[0] | b[1] << 8, m = b[2] | b[3] << 8;

		*alert = a;
		cpfix_rx_stash.mask = m;
		cpfix_rx_stash.fast = !(a & m & ~CPFIX_RX_PD_BITS);
		cpfix_rx_stash.valid = true;
	}
	atomic_dec(&cpfix_rx_inside);
	return ret;
}

/* R1: the worker */
static void cpfix_rx_work(struct kthread_work *work)
{
	char *w = (char *)work;
	struct tcpc_device *tcpc = *(struct tcpc_device **)(w + CPFIX_RX_WORK_TCPC);
	struct regmap *map = *(struct regmap **)(w + CPFIX_RX_WORK_RMAP);
	struct device *dev = *(struct device **)(w + CPFIX_RX_WORK_DEV);
	int irq = *(int *)(w + CPFIX_RX_WORK_IRQ);
	atomic_t *pending = (atomic_t *)((char *)tcpc + CPFIX_RX_TCPC_PENDING);
	struct completion *done = (struct completion *)((char *)tcpc + CPFIX_RX_TCPC_DONE);
	unsigned int evt;
	int ret, round = 0;
	u8 b[4];

	atomic_long_inc(&cpfix_rx_works);
	reinit_completion(done);
	tcpci_lock_typec(tcpc);
	atomic_inc(pending);
	WRITE_ONCE(cpfix_rx_map, map);
	WRITE_ONCE(cpfix_rx_task, current);
	for (;; round++) {
		bool fast = READ_ONCE(cp_tcpc_rx_fast) && round < CPFIX_RX_FAST_ROUNDS;

		cpfix_rx_stash.valid = false;
		cpfix_rx_stash.fast = false;
		WRITE_ONCE(cpfix_rx_in_alert, fast);
		ret = tcpci_alert(tcpc);
		WRITE_ONCE(cpfix_rx_in_alert, false);
		atomic_long_inc(&cpfix_rx_rounds);
		if (ret < 0)
			break;
		if (fast && cpfix_rx_stash.fast) {
			atomic_long_inc(&cpfix_rx_fast_rounds);
			/* no mask toggle, so no new PD_IRQB edge: look for what is still pending */
			ret = regmap_bulk_read(map, CPFIX_RX_REG_ALERT, b, sizeof(b));
			if (ret < 0)
				break;
			if ((b[0] | b[1] << 8) & (b[2] | b[3] << 8)) {
				atomic_long_inc(&cpfix_rx_loops);
				continue;
			}
		}
		ret = regmap_read(map, CPFIX_RX_REG_PD_EVT, &evt);
		if (ret < 0 || !(evt & 0x01))
			break;
		ret = regmap_write(map, CPFIX_RX_REG_PD_EVT, 0x01);
		if (ret < 0)
			break;
	}
	WRITE_ONCE(cpfix_rx_task, NULL);
	atomic_dec_if_positive(pending);
	tcpci_unlock_typec(tcpc);
	complete(done);
	enable_irq(irq);
	pm_relax(dev);
	atomic_dec(&cpfix_rx_inside);
}

/* R1 mt6375_irq_work_handler entry */
static int cpfix_pre_r1_work(struct kprobe *p, struct pt_regs *regs)
{
	if (!cpfix_on(p) || !READ_ONCE(cp_tcpc_rx_fast) || !READ_ONCE(cpfix_rx_ready))
		return 0;
	atomic_inc(&cpfix_rx_inside);
	instruction_pointer_set(regs, (unsigned long)cpfix_rx_work);
	return 1;
}

/* R2 tcpci_alert `blr x20` to ops->get_alert_status */
static int cpfix_pre_r2_status(struct kprobe *p, struct pt_regs *regs)
{
	if (!cpfix_on(p) || !cpfix_rx_mine())
		return 0;
	atomic_inc(&cpfix_rx_inside);
	regs->regs[20] = (unsigned long)cpfix_rx_get_status;
	return 0;	/* the simulated blr calls it, lr = the next instruction */
}

/* Skip a `blr` whose callee would only do I2C: w0 = 0, continue after it. */
static int cpfix_rx_skip_call(struct pt_regs *regs)
{
	regs->regs[0] = 0;
	instruction_pointer_set(regs, instruction_pointer(regs) + 4);
	atomic_long_inc(&cpfix_rx_skipped_io);
	return 1;
}

/* R3 tcpci_alert `blr x20` to ops->get_alert_mask(tcpc, &mask), x1 = &mask */
static int cpfix_pre_r3_mask(struct kprobe *p, struct pt_regs *regs)
{
	if (!cpfix_on(p) || !cpfix_rx_mine() || !cpfix_rx_stash.valid)
		return 0;
	*(u32 *)regs->regs[1] = cpfix_rx_stash.mask;
	return cpfix_rx_skip_call(regs);
}

/* R4 tcpci_alert `blr x20` to ops->set_alert_mask(0) and (mask) */
static int cpfix_pre_r4_setmask(struct kprobe *p, struct pt_regs *regs)
{
	if (!cpfix_on(p) || !cpfix_rx_mine() || !cpfix_rx_stash.valid || !cpfix_rx_stash.fast)
		return 0;
	return cpfix_rx_skip_call(regs);
}

static int cpfix_rx_param_set(const char *buf, const struct kernel_param *kp)
{
	int v, ret = kstrtoint(buf, 0, &v);

	if (ret)
		return ret;
	if (v != 0 && v != 1)
		return -EINVAL;
	if (v && !READ_ONCE(cpfix_rx_ready))
		return -ENODEV;
	WRITE_ONCE(cp_tcpc_rx_fast, v);
	pr_info("tcpc_rx_fast=%d\n", v);
	return 0;
}

static int cpfix_rx_param_get(char *buf, const struct kernel_param *kp)
{
	return scnprintf(buf, PAGE_SIZE, "%d\n", READ_ONCE(cp_tcpc_rx_fast));
}

static const struct kernel_param_ops cpfix_rx_param_ops = {
	.set = cpfix_rx_param_set,
	.get = cpfix_rx_param_get,
};
module_param_cb(tcpc_rx_fast, &cpfix_rx_param_ops, NULL, 0644);
MODULE_PARM_DESC(tcpc_rx_fast, "fast TCPC receive path (MediaTek 6.12 style), runtime only");

static ssize_t tcpc_rx_show(struct kobject *kobj, struct kobj_attribute *attr, char *buf)
{
	return scnprintf(buf, PAGE_SIZE,
			 "fast=%d ready=%d works=%ld rounds=%ld fast_rounds=%ld loops=%ld skipped_io=%ld inside=%d\n",
			 READ_ONCE(cp_tcpc_rx_fast), READ_ONCE(cpfix_rx_ready),
			 atomic_long_read(&cpfix_rx_works), atomic_long_read(&cpfix_rx_rounds),
			 atomic_long_read(&cpfix_rx_fast_rounds), atomic_long_read(&cpfix_rx_loops),
			 atomic_long_read(&cpfix_rx_skipped_io), atomic_read(&cpfix_rx_inside));
}

/* after cpfix_register_all: the R1 address is known; compare the layout words */
static void cpfix_rx_start(const struct cpfix_point *r1)
{
	unsigned int i;

	for (i = 0; i < ARRAY_SIZE(cpfix_rx_layout); i++) {
		u32 got = READ_ONCE(*(u32 *)((char *)r1->kp.addr + cpfix_rx_layout[i].off));

		if (got != cpfix_rx_layout[i].insn) {
			pr_err("tcpc_rx: %s+%#x %s: expected %#010x, found %#010x; fast path off\n",
			       r1->name, cpfix_rx_layout[i].off, cpfix_rx_layout[i].what,
			       cpfix_rx_layout[i].insn, got);
			return;
		}
	}
	WRITE_ONCE(cpfix_rx_ready, true);
}

/* after cpfix_unregister_all: nothing new enters; wait for what is running */
static void cpfix_rx_stop(void)
{
	int i;

	WRITE_ONCE(cp_tcpc_rx_fast, 0);
	for (i = 0; i < 500 && atomic_read(&cpfix_rx_inside); i++)
		msleep(10);
	if (atomic_read(&cpfix_rx_inside))
		pr_err("tcpc_rx: %d still inside after 5 s\n", atomic_read(&cpfix_rx_inside));
	msleep(20);	/* the last instructions after the decrement */
}
