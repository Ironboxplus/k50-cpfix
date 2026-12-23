/* SPDX-License-Identifier: GPL-2.0 */
/*
 * Included by cpfix.c after cpfix_startup_hooks.h.
 * High-impedance battery CV stability & stale-gauge ENTRY recovery (P13, P14, P15).
 * Never raises fv_ceiling_mv or the vendor fv + 10 mV soft-OVP cutoff.
 */

#define CPFIX_P15_HOLD_DELTA 0x378UL	/* pdm_check_condition: 0x43c -> 0xc4 */
#define CPFIX_P15_HOLD_INSN 0x52800034U	/* mov w20, #1 (PDM_SM_HOLD) */

static DEFINE_RAW_SPINLOCK(cp_ovp_lock);
static bool cpfix_p15_ready;
static struct {
	atomic_long_t cv_holds;
	atomic_long_t ov_relaxed;
	atomic_long_t vbat_ramp_boosts;
	atomic_long_t ibat_ramp_boosts;
	unsigned long stale_holds;
	unsigned long stale_exits;
	int stale_streak;
} cp_ovp;

static void cpfix_ovp_start(struct cpfix_point *p15)
{
	bool ok = false;
	u32 insn = 0;

	if (p15 && p15->registered && p15->kp.addr) {
		insn = READ_ONCE(*(u32 *)((unsigned long)p15->kp.addr - CPFIX_P15_HOLD_DELTA));
		ok = insn == CPFIX_P15_HOLD_INSN;
	}
	WRITE_ONCE(cpfix_p15_ready, ok);
	if (!ok)
		pr_warn("P15 HOLD target mismatch: got %#010x expected %#010x, disabled\n",
			insn, CPFIX_P15_HOLD_INSN);
}

/* P13 pd_cp_manager:pdm_main_sm+0xf9c `cmp w9, #5`: w9 = vbat_limit - vbatt */
static int cpfix_pre_p13_cv_hold(struct kprobe *p, struct pt_regs *r)
{
	bool on = cpfix_on(p);
	int diff = (s32)(u32)r->regs[9];
	int ndiff = cpfix_cv_step_diff(on, diff, READ_ONCE(cp_cv_hold_mv));

	if (ndiff != diff) {
		set_w(r, 9, (u32)ndiff);
		atomic_long_inc(&cp_ovp.cv_holds);
	}
	return 0;
}

static inline bool cpfix_ramp_unsafe(unsigned long base)
{
	int mode = cp_start_int(base, 0x2d0);
	bool single_master = READ_ONCE(*(u8 *)(base + 0x226)) &&
			     !READ_ONCE(*(u8 *)(base + 0x228));

	/* Fail closed on 1:1 bypass, unknown cp_work_mode (vendor maps !=0/1 to 1:1),
	 * or single-master SC8551 (P17) where one die carries the full bus current. */
	return READ_ONCE(*(u8 *)(base + 0x22a)) || (mode != 0 && mode != 1) || single_master;
}

/* P19 pd_cp_manager:pdm_main_sm+0xf7c `cmp w9, #0x190`: w9 = vbat_limit - vbatt */
static int cpfix_pre_p19_vbat_ramp(struct kprobe *p, struct pt_regs *r)
{
	unsigned long base = r->regs[19];
	int diff, ndiff, unsafe, stalled, sresets, ibus, req, vbus, sag;

	if (!cpfix_on(p) || !READ_ONCE(cp_fast_ramp))
		return 0;
	unsafe = cpfix_ramp_unsafe(base);
	stalled = READ_ONCE(cp_source_limit) && atomic_read(&cpfix_sl_stalled);
	sresets = atomic_read(&cpfix_session_sresets) > 0;
	ibus = cp_start_int(base, 0x250);
	req = cp_start_int(base, 0x28c);
	vbus = cp_start_int(base, 0x23c);
	sag = (req > 0 && vbus > 0) ? (req - vbus) : CPFIX_RAMP_MAX_SAG_MV;
	diff = (s32)(u32)r->regs[9];
	ndiff = cpfix_vbat_ramp_diff(1, 1, unsafe, stalled, sresets, ibus, sag,
				     diff, READ_ONCE(cp_cv_hold_mv));
	if (ndiff != diff) {
		set_w(r, 9, (u32)ndiff);
		atomic_long_inc(&cp_ovp.vbat_ramp_boosts);
	}
	return 0;
}

/* P20 pd_cp_manager:pdm_main_sm+0xd8c `cmp w8, w9`: w8 = (target_fcc - gap) - (-ibatt) > 0 */
static int cpfix_pre_p20_ibat_ramp(struct kprobe *p, struct pt_regs *r)
{
	unsigned long base = r->regs[19];
	int diff, ndiff, unsafe, stalled, sresets, ibus, req, vbus, sag;

	if (!cpfix_on(p) || !READ_ONCE(cp_fast_ramp))
		return 0;
	unsafe = cpfix_ramp_unsafe(base);
	stalled = READ_ONCE(cp_source_limit) && atomic_read(&cpfix_sl_stalled);
	sresets = atomic_read(&cpfix_session_sresets) > 0;
	ibus = cp_start_int(base, 0x250);
	req = cp_start_int(base, 0x28c);
	vbus = cp_start_int(base, 0x23c);
	sag = (req > 0 && vbus > 0) ? (req - vbus) : CPFIX_RAMP_MAX_SAG_MV;
	diff = (s32)(u32)r->regs[8];
	ndiff = cpfix_ibat_ramp_diff(1, 1, unsafe, stalled, sresets, ibus, sag, diff);
	if (ndiff != diff) {
		set_w(r, 8, (u32)ndiff);
		atomic_long_inc(&cp_ovp.ibat_ramp_boosts);
	}
	return 0;
}

/* P14 pd_cp_manager:pdm_vbat_monitor_workfunc+0x60 `cmp w12, #0x321`: restore max_ov=2 */
static int cpfix_pre_p14_ov_limit(struct kprobe *p, struct pt_regs *r)
{
	if (cpfix_on(p) && (u32)r->regs[12] >= 0x321U) {
		set_w(r, 12, 0);
		atomic_long_inc(&cp_ovp.ov_relaxed);
	}
	return 0;
}

/*
 * P15 pd_cp_manager:pdm_check_condition+0x43c `cmp w2, w3` (ENTRY only):
 * w2 = bq28z610 vbatt, w3 = fv - entry_vbat_margin_mv, x19 = pdm.
 */
static int cpfix_pre_p15_stale_entry(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq, base = r->regs[19];
	bool on = cpfix_on(p);
	int vbat = (s32)(u32)r->regs[2];
	int limit = (s32)(u32)r->regs[3];
	int cp_vbat_valid = 0, cp_vbat, enabled, hold = 0, first = 0;

	if (!READ_ONCE(cpfix_armed))
		return 0;
	/* Never redirect ENTRY -> HOLD (which spams 5000/3000 PD requests every 300 ms)
	 * when the TCPC PD link is not live. */
	{
		struct tcpc_device *tcpc = READ_ONCE(cpfix_tcpc);

		if (tcpc && (!tcpm_inquire_pd_pe_ready(tcpc) ||
			     !tcpm_inquire_pd_connected(tcpc)))
			return 0;
	}
	if (vbat <= limit) {
		raw_spin_lock_irqsave(&cp_ovp_lock, irq);
		cp_ovp.stale_streak = 0;
		raw_spin_unlock_irqrestore(&cp_ovp_lock, irq);
		return 0;
	}

	/* Never hold cp_start_lock and cp_ovp_lock together (S14 calls forget under cp_start_lock). */
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	if (cp_start_owned(base) &&
	    !time_after(jiffies, cp_start.stamp + msecs_to_jiffies(1000)) &&
	    (cp_start.sample.valid & 2U))
		cp_vbat_valid = 1;
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);

	cp_vbat = cp_start_int(base, 0x240);
	enabled = !!READ_ONCE(*(u8 *)(base + 0x226)) |
		  (!!READ_ONCE(*(u8 *)(base + 0x228)) << 1);

	raw_spin_lock_irqsave(&cp_ovp_lock, irq);
	if (READ_ONCE(cpfix_p15_ready) &&
	    cpfix_entry_stale_hold(on, vbat, limit, cp_vbat_valid, cp_vbat,
				   enabled, cp_ovp.stale_streak)) {
		cp_ovp.stale_streak++;
		cp_ovp.stale_holds++;
		hold = 1;
		first = cp_ovp.stale_streak == 1;
	} else if (on) {
		cp_ovp.stale_streak = 0;
		cp_ovp.stale_exits++;
	}
	raw_spin_unlock_irqrestore(&cp_ovp_lock, irq);

	if (!hold)
		return 0;
	if (first)
		pr_info("P15 holding stale ENTRY: bms=%d cp=%d limit=%d\n",
			vbat, cp_vbat, limit);
	instruction_pointer_set(r, (unsigned long)p->addr - CPFIX_P15_HOLD_DELTA);
	return 1;
}

static void cpfix_ovp_forget(void)
{
	unsigned long irq;

	raw_spin_lock_irqsave(&cp_ovp_lock, irq);
	cp_ovp.stale_streak = 0;
	raw_spin_unlock_irqrestore(&cp_ovp_lock, irq);
}

static ssize_t ovp_guard_show(struct kobject *kobj, struct kobj_attribute *attr, char *buf)
{
	unsigned long irq, holds, exits;
	int streak;

	raw_spin_lock_irqsave(&cp_ovp_lock, irq);
	holds = cp_ovp.stale_holds;
	exits = cp_ovp.stale_exits;
	streak = cp_ovp.stale_streak;
	raw_spin_unlock_irqrestore(&cp_ovp_lock, irq);
	return scnprintf(buf, PAGE_SIZE,
			 "cv_hold_mv=%d p15_ready=%d cv_holds=%ld ov_relaxed=%ld "
			 "stale_holds=%lu stale_streak=%d stale_exits=%lu "
			 "vbat_ramp_boosts=%ld ibat_ramp_boosts=%ld\n",
			 READ_ONCE(cp_cv_hold_mv), READ_ONCE(cpfix_p15_ready) ? 1 : 0,
			 atomic_long_read(&cp_ovp.cv_holds),
			 atomic_long_read(&cp_ovp.ov_relaxed),
			 holds, streak, exits,
			 atomic_long_read(&cp_ovp.vbat_ramp_boosts),
			 atomic_long_read(&cp_ovp.ibat_ramp_boosts));
}
