/* SPDX-License-Identifier: GPL-2.0 */
/*
 * Included by cpfix.c after cpfix_sreset_hooks.h. P12 source-limit adaptation
 * (cpfix_sl_step in cpfix_policy.h): when the source stops following the TUNE
 * request, request the operating point it actually delivers instead of an ever
 * higher voltage at the APDO maximum current. Only W20/W21 of the vendor's own
 * request are lowered, never raised; register and memory reads only. Outside HOLD
 * the current is tracked: at most this session's IBUS high + 300 mA (0.2.37).
 */

static DEFINE_RAW_SPINLOCK(cp_sl_lock);
static struct {
	struct cpfix_sl s;
	int last_req, last_ma, last_out_mv, last_out_ma, last_vbus, last_ibus;
	bool track_logged;		/* first tracked request of this TUNE session printed */
} cp_sl;

/*
 * P12 pd_cp_manager:pdm_main_sm+0x1270 `mov w1,#3`, where the logging and the
 * quiet TUNE path join right before W20 (mV) and W21 (mA) are copied into the
 * adapter_dev_set_cap_xm arguments. X19 is the pdm: +0x28c the last accepted
 * request, +0x23c master_cp_vbus and +0x250 total_ibus of this cycle (the operands
 * P7 uses). The vendor stores W20/W21 to +0x28c/+0x290 only if the request succeeds.
 */
static int cpfix_pre_p12_request(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq, base = r->regs[19];
	bool on = cpfix_on(p);
	int mv = (int)r->regs[20], ma = (int)r->regs[21], omv, oma, vbus, ibus, top;
	enum cpfix_sl_mode was, now;
	unsigned long tracked;
	bool first_track = false;

	if (!READ_ONCE(cpfix_armed))
		return 0;
	vbus = cp_start_int(base, 0x23c);
	ibus = cp_start_int(base, 0x250);
	raw_spin_lock_irqsave(&cp_sl_lock, irq);
	was = cp_sl.s.mode;
	tracked = cp_sl.s.tracked;
	cpfix_sl_step(&cp_sl.s, on && READ_ONCE(cp_source_limit), mv, ma, cp_start_int(base, 0x28c),
		      vbus, ibus, jiffies_to_msecs(jiffies), &omv, &oma);
	/* Hard single-master safety cap: when slave pump is off (enabled == 1), leave
	 * 250 mA PPS CL headroom below S6's 2500 mA cutoff and hold VBUS above 2200 mA. */
	if (on && READ_ONCE(*(u8 *)(base + 0x226)) && !READ_ONCE(*(u8 *)(base + 0x228))) {
		int last_req = cp_start_int(base, 0x28c);

		if (oma > CP_START_SINGLE_MASTER_REQ_MA)
			oma = CP_START_SINGLE_MASTER_REQ_MA;
		if (ibus >= CP_START_SINGLE_MASTER_HOLD_MA && last_req > 0 && omv > last_req)
			omv = last_req;
	}
	cp_sl.last_req = mv;
	cp_sl.last_ma = ma;
	cp_sl.last_out_mv = omv;
	cp_sl.last_out_ma = oma;
	cp_sl.last_vbus = vbus;
	cp_sl.last_ibus = ibus;
	now = cp_sl.s.mode;
	top = cp_sl.s.top;
	if (cp_sl.s.tracked != tracked && !cp_sl.track_logged) {
		cp_sl.track_logged = true;
		first_track = true;
	}
	atomic_set(&cpfix_sl_stalled, cp_sl.s.mode != CP_SL_FREE);
	raw_spin_unlock_irqrestore(&cp_sl_lock, irq);
	/* transitions only: a few lines per TUNE session at most */
	if (first_track)
		pr_info("source_limit: tracking current (ibus high %d): request %d/%d -> %d/%d\n",
			top, mv, ma, omv, oma);
	if (was == CP_SL_FREE && now == CP_SL_HOLD)
		pr_info("source_limit: source stopped following at vbus %d ibus %d: request %d/%d -> %d/%d\n",
			vbus, ibus, mv, ma, omv, oma);
	else if (was == CP_SL_PROBE && now == CP_SL_HOLD)
		pr_info("source_limit: probe not followed, held again at %d/%d\n", omv, oma);
	else if (was != CP_SL_FREE && now == CP_SL_FREE)
		pr_info("source_limit: released at vbus %d ibus %d (source followed, vendor stepped down, or IBUS drop)\n",
			vbus, ibus);
	if (omv != mv)
		set_w(r, 20, omv);
	if (oma != ma)
		set_w(r, 21, oma);
	return 0;
}

/* S6 outside TUNE: next TUNE starts free, preserving per-connection sreset_ceil_mv. */
static void cpfix_sl_forget(void)
{
	unsigned long irq;

	raw_spin_lock_irqsave(&cp_sl_lock, irq);
	cpfix_sl_new_session(&cp_sl.s);
	cp_sl.track_logged = false;
	atomic_set(&cpfix_sl_stalled, 0);
	raw_spin_unlock_irqrestore(&cp_sl_lock, irq);
}

/* S14 detach: clear both session state and per-connection soft-reset voltage ceiling. */
static void cpfix_sl_forget_conn(void)
{
	unsigned long irq;

	raw_spin_lock_irqsave(&cp_sl_lock, irq);
	cpfix_sl_new_connection(&cp_sl.s);
	cp_sl.track_logged = false;
	atomic_set(&cpfix_sl_stalled, 0);
	raw_spin_unlock_irqrestore(&cp_sl_lock, irq);
}

static void cpfix_sl_record_sreset_mv(int mv)
{
	unsigned long irq;

	raw_spin_lock_irqsave(&cp_sl_lock, irq);
	cpfix_sl_record_sreset(&cp_sl.s, mv);
	raw_spin_unlock_irqrestore(&cp_sl_lock, irq);
}

/* on hold mode(0 free 1 hold 2 probe) streak hold_mv cap_ma held_ms holds probes
 * rehold drops, then the last request seen and what was sent, then the session's
 * IBUS high, current-tracking count, and per-connection soft-reset voltage ceiling */
static ssize_t source_limit_show(struct kobject *kobj, struct kobj_attribute *attr, char *buf)
{
	unsigned long irq;
	struct cpfix_sl s;
	int req, ma, omv, oma, vbus, ibus;

	raw_spin_lock_irqsave(&cp_sl_lock, irq);
	s = cp_sl.s;
	req = cp_sl.last_req; ma = cp_sl.last_ma; omv = cp_sl.last_out_mv; oma = cp_sl.last_out_ma;
	vbus = cp_sl.last_vbus; ibus = cp_sl.last_ibus;
	raw_spin_unlock_irqrestore(&cp_sl_lock, irq);
	return scnprintf(buf, PAGE_SIZE,
			 "on=%d hold=%d mode=%d streak=%d hold_mv=%d cap_ma=%d held_ms=%ld holds=%lu "
			 "probes=%lu rehold=%lu drops=%lu last_req=%d/%d sent=%d/%d vbus=%d ibus=%d "
			 "ibus_high=%d track_ma=%d tracked=%lu sreset_ceil_mv=%d\n",
			 READ_ONCE(cp_enable) && READ_ONCE(cp_source_limit), s.mode == CP_SL_HOLD, s.mode,
			 s.n, s.mode != CP_SL_FREE ? s.hold_mv : 0,
			 s.mode != CP_SL_FREE ? s.plateau + CPFIX_SL_I_MARGIN_MA : 0,
			 s.mode == CP_SL_HOLD ? (long)(jiffies_to_msecs(jiffies) - s.since) : -1L,
			 s.holds, s.probes, s.rehold, s.drops, req, ma, omv, oma, vbus, ibus,
			 s.top, CPFIX_SL_TRACK_MA, s.tracked, s.sreset_ceil_mv);
}
