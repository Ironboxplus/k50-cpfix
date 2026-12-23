/* SPDX-License-Identifier: GPL-2.0 */
/*
 * Charge history for the app's timeline (/sys/kernel/cpfix/history). Included by cpfix.c
 * after the hook headers whose counters it records.
 *
 * Sources, no I2C of our own:
 *  - S6 (pdm_main_sm state dispatch, X19 = struct usbpd_pm): the status the vendor read
 *    this cycle. Offsets from the vendor's own status printks in pdm_main_sm
 *    (+0x14b4 "mt6375 vbus=.. master_vbus=.. master_ibus=.. master_vbatt=.. slave_ibus=..
 *    total_ibus=..", +0x14f8 "soc=.. tbat=.. vbatt=.. ibatt=.. .. target_fcc=.."):
 *    vbus +0x244, master_vbus +0x23c, master_ibus +0x248, slave_ibus +0x24c,
 *    total_ibus +0x250, soc +0x258, ibatt +0x25c, vbatt +0x260, tbat +0x264,
 *    target_fcc +0x268, state +0x218, request +0x28c/+0x290, enables +0x226/+0x228.
 *  - the 2 s poll, only while the PDM is quiet (after EXIT): cpfix's temperature cache
 *    and the counters.
 *
 * Text, oldest first, one line per record; -1 = not known for that record:
 *   # cpfix history v1 now_ms=<ms since boot> n=<records> cap=<capacity>
 *   # t_ms src state en vbus mvbus mibus sibus tibus vbat ibat soc tbat fcc req_mv req_ma
 *     temp thermal sr_tol sr_exit hr sl_mode sl_holds sl_probes
 * src 1 = PDM cycle, 2 = poll; en bit0 master pump, bit1 slave; temp 0.1 degC (cpfix);
 * counters are cumulative since load (mod 65536), the app takes differences. hr: the
 * backstop's recovery actions (pd_recovery reattaches since 0.2.42, hard resets before).
 */
#include <linux/vmalloc.h>

struct cpfix_hist_rec {
	u32 t_ms;
	u8 src, state, en, thermal;	/* state/en 0xff = not known */
	s16 vbus, mvbus, mibus, sibus, tibus, vbat, ibat, soc, tbat, fcc, req_mv, req_ma, temp;
	u8 sl_mode, pad;
	u16 sr_tol, sr_exit, hr, sl_holds, sl_probes;
};

static DEFINE_RAW_SPINLOCK(cp_hist_lock);
static struct cpfix_hist_rec cp_hist_ring[CPFIX_HIST_N];
static unsigned int cp_hist_head, cp_hist_count;
static struct {
	bool have, have_pdm;
	u32 last_ms, last_pdm_ms;
	int last_state, last_en;
} cp_hist;

/* rendering buffers, allocated at load; the read lock keeps one render at a time */
static DEFINE_MUTEX(cp_hist_read_lock);
static struct cpfix_hist_rec *cp_hist_snap;
static char *cp_hist_text;
static size_t cp_hist_text_len;
#define CPFIX_HIST_LINE 160
#define CPFIX_HIST_TEXT_SIZE (CPFIX_HIST_N * CPFIX_HIST_LINE + 512)

static u32 cpfix_hist_now_ms(void)
{
	return (u32)jiffies_to_msecs(jiffies - INITIAL_JIFFIES);
}

/* counters and cpfix state shared by both sources; display only, no locks needed */
static void cpfix_hist_common(struct cpfix_hist_rec *r)
{
	r->temp = atomic_read(&cpfix_temp_valid) ? cpfix_hist_s16(atomic_read(&cpfix_temp)) :
						     CPFIX_HIST_NA;
	r->thermal = cpfix_thermal_now();
	r->sr_tol = (u16)READ_ONCE(cp_pd.tolerated);
	r->sr_exit = (u16)READ_ONCE(cp_pd.exits);
	r->hr = (u16)READ_ONCE(cp_pdr.s.reattaches);
	r->sl_mode = (u8)READ_ONCE(cp_sl.s.mode);
	r->sl_holds = (u16)READ_ONCE(cp_sl.s.holds);
	r->sl_probes = (u16)READ_ONCE(cp_sl.s.probes);
}

static void cpfix_hist_push(const struct cpfix_hist_rec *r)
{
	cp_hist_ring[cp_hist_head] = *r;
	cpfix_hist_advance(&cp_hist_head, &cp_hist_count, CPFIX_HIST_N);
}

/* S6, probe context: the vendor's completed reads of this cycle */
static void cpfix_hist_pdm(unsigned long base)
{
	struct cpfix_hist_rec r = { .src = 1 };
	unsigned long irq;
	int state = cp_start_int(base, 0x218);
	int en = !!READ_ONCE(*(u8 *)(base + 0x226)) | (!!READ_ONCE(*(u8 *)(base + 0x228)) << 1);

	r.t_ms = cpfix_hist_now_ms();
	r.state = state >= 0 && state < 0xff ? state : 0xff;
	r.en = en;
	r.vbus = cpfix_hist_vbus_mv(cp_start_int(base, 0x244));
	r.mvbus = cpfix_hist_s16(cp_start_int(base, 0x23c));
	r.mibus = cpfix_hist_s16(cp_start_int(base, 0x248));
	r.sibus = cpfix_hist_s16(cp_start_int(base, 0x24c));
	r.tibus = cpfix_hist_s16(cp_start_int(base, 0x250));
	r.soc = cpfix_hist_s16(cp_start_int(base, 0x258));
	r.ibat = cpfix_hist_s16(cp_start_int(base, 0x25c));
	r.vbat = cpfix_hist_s16(cp_start_int(base, 0x260));
	r.tbat = cpfix_hist_s16(cp_start_int(base, 0x264));
	r.fcc = cpfix_hist_s16(cp_start_int(base, 0x268));
	r.req_mv = cpfix_hist_s16(cp_start_int(base, 0x28c));
	r.req_ma = cpfix_hist_s16(cp_start_int(base, 0x290));
	cpfix_hist_common(&r);

	raw_spin_lock_irqsave(&cp_hist_lock, irq);
	if (cpfix_hist_keep_pdm(cp_hist.have, r.t_ms, cp_hist.last_ms, state, cp_hist.last_state,
				en, cp_hist.last_en)) {
		cpfix_hist_push(&r);
		cp_hist.have = true;
		cp_hist.last_ms = r.t_ms;
		cp_hist.last_state = state;
		cp_hist.last_en = en;
	}
	/* the PDM is running even when this cycle was not stored */
	cp_hist.have_pdm = true;
	cp_hist.last_pdm_ms = r.t_ms;
	raw_spin_unlock_irqrestore(&cp_hist_lock, irq);
}

/* the 2 s poll (process context): only while the PDM is quiet */
static void cpfix_hist_poll(void)
{
	struct cpfix_hist_rec r = {
		.src = 2, .state = 0xff, .en = 0xff,
		.vbus = CPFIX_HIST_NA, .mvbus = CPFIX_HIST_NA, .mibus = CPFIX_HIST_NA,
		.sibus = CPFIX_HIST_NA, .tibus = CPFIX_HIST_NA, .vbat = CPFIX_HIST_NA,
		.ibat = CPFIX_HIST_NA, .soc = CPFIX_HIST_NA, .tbat = CPFIX_HIST_NA,
		.fcc = CPFIX_HIST_NA, .req_mv = CPFIX_HIST_NA, .req_ma = CPFIX_HIST_NA,
	};
	unsigned long irq;

	r.t_ms = cpfix_hist_now_ms();
	cpfix_hist_common(&r);
	raw_spin_lock_irqsave(&cp_hist_lock, irq);
	if (cpfix_hist_keep_poll(cp_hist.have_pdm, r.t_ms, cp_hist.last_pdm_ms)) {
		cpfix_hist_push(&r);
		cp_hist.have = true;
		cp_hist.last_ms = r.t_ms;
		cp_hist.last_state = -1;	/* never suppress the next PDM cycle on dt < 900 ms */
	}
	raw_spin_unlock_irqrestore(&cp_hist_lock, irq);
}

static int cpfix_hist_val(s16 v)
{
	return v == CPFIX_HIST_NA ? -1 : v;
}

static int cpfix_hist_u8(u8 v)
{
	return v == 0xff ? -1 : v;
}

/* copy the ring under the spinlock (a memcpy), format outside it */
static void cpfix_hist_render(void)
{
	unsigned int head, count, i;
	unsigned long irq;
	size_t n = 0;

	raw_spin_lock_irqsave(&cp_hist_lock, irq);
	head = cp_hist_head;
	count = cp_hist_count;
	for (i = 0; i < count; i++)
		cp_hist_snap[i] = cp_hist_ring[cpfix_hist_index(head, count, CPFIX_HIST_N, i)];
	raw_spin_unlock_irqrestore(&cp_hist_lock, irq);

	n += scnprintf(cp_hist_text + n, CPFIX_HIST_TEXT_SIZE - n,
		       "# cpfix history v1 now_ms=%u n=%u cap=%u\n"
		       "# t_ms src state en vbus mvbus mibus sibus tibus vbat ibat soc tbat fcc "
		       "req_mv req_ma temp thermal sr_tol sr_exit hr sl_mode sl_holds sl_probes\n",
		       cpfix_hist_now_ms(), count, CPFIX_HIST_N);
	for (i = 0; i < count; i++) {
		const struct cpfix_hist_rec *r = &cp_hist_snap[i];

		n += scnprintf(cp_hist_text + n, CPFIX_HIST_TEXT_SIZE - n,
			       "%u %u %d %d %d %d %d %d %d %d %d %d %d %d %d %d %d %u %u %u %u %u %u %u\n",
			       r->t_ms, r->src, cpfix_hist_u8(r->state), cpfix_hist_u8(r->en),
			       cpfix_hist_val(r->vbus), cpfix_hist_val(r->mvbus),
			       cpfix_hist_val(r->mibus), cpfix_hist_val(r->sibus),
			       cpfix_hist_val(r->tibus), cpfix_hist_val(r->vbat),
			       cpfix_hist_val(r->ibat), cpfix_hist_val(r->soc),
			       cpfix_hist_val(r->tbat), cpfix_hist_val(r->fcc),
			       cpfix_hist_val(r->req_mv), cpfix_hist_val(r->req_ma),
			       cpfix_hist_val(r->temp), r->thermal, r->sr_tol, r->sr_exit, r->hr,
			       r->sl_mode, r->sl_holds, r->sl_probes);
	}
	cp_hist_text_len = n;
}

/* rendered at offset 0, later chunks of the same read come from that render */
static ssize_t cpfix_hist_read(struct file *f, struct kobject *kobj, struct bin_attribute *a,
			       char *buf, loff_t off, size_t count)
{
	ssize_t ret = 0;

	mutex_lock(&cp_hist_read_lock);
	if (off == 0)
		cpfix_hist_render();
	if (off < cp_hist_text_len) {
		ret = min_t(size_t, count, cp_hist_text_len - off);
		memcpy(buf, cp_hist_text + off, ret);
	}
	mutex_unlock(&cp_hist_read_lock);
	return ret;
}

static struct bin_attribute cpfix_hist_attr = {
	.attr = { .name = "history", .mode = 0400 },
	.read = cpfix_hist_read,
};

static bool cpfix_hist_ok;

/* before the probes can call cpfix_hist_pdm: the ring is static, only the read buffers allocate */
static int cpfix_hist_start(struct kobject *kobj)
{
	int ret;

	cp_hist_snap = vmalloc(sizeof(*cp_hist_snap) * CPFIX_HIST_N);
	cp_hist_text = vmalloc(CPFIX_HIST_TEXT_SIZE);
	if (!cp_hist_snap || !cp_hist_text)
		goto nomem;
	ret = sysfs_create_bin_file(kobj, &cpfix_hist_attr);
	if (ret) {
		pr_warn("history: sysfs_create_bin_file: %d\n", ret);
		goto free;
	}
	cpfix_hist_ok = true;
	return 0;
nomem:
	pr_warn("history: no memory, no history node\n");
free:
	vfree(cp_hist_snap);
	vfree(cp_hist_text);
	cp_hist_snap = NULL;
	cp_hist_text = NULL;
	return -ENOMEM;
}

static void cpfix_hist_stop(struct kobject *kobj)
{
	if (!cpfix_hist_ok)
		return;
	sysfs_remove_bin_file(kobj, &cpfix_hist_attr);
	cpfix_hist_ok = false;
	vfree(cp_hist_snap);
	vfree(cp_hist_text);
}
