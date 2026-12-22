/* SPDX-License-Identifier: GPL-2.0 */
/*
 * Included by cpfix.c after cpfix_startup_hooks.h. P11: a PD soft reset during
 * TUNE is retried in TUNE instead of ending the charge-pump session.
 *
 * mtk_pd_adapter folds every TCPM failure except REJECT / INVALID_REQUEST into
 * MTK_ADAPTER_ERROR, on which the vendor TUNE disables both pumps and requests
 * 5 V. P11a keeps the raw tcp_dpm_return_code of the same call; P11b, at the
 * vendor's own failed-request branch, turns only a matching soft reset (received
 * 12 or sent 11) into the result the vendor already handles by staying in TUNE
 * without storing the setpoint. P11c skips the HOLD the vendor's pd_soft_reset
 * flag forces on the next cycle while the contract is back. Probe context reads
 * tcpc_class bytes only; the flag is cleared from a work item, with the same
 * set_soft_reset_status(0) the vendor EXIT path calls. No I2C or sleeps in probes.
 */

static DEFINE_RAW_SPINLOCK(cp_pd_lock);
static struct {
	struct task_struct *owner;
	unsigned long stamp;
	struct cpfix_pd_capture cap;
	struct cpfix_sreset_hist hist;
	int last_code;
	unsigned long tolerated, exits;
	unsigned long last_jiffies;
	int last_mv;
	/* P11c */
	bool unlinked;			/* P11b tolerated a soft reset, flag HOLD not seen yet */
	unsigned long unlinked_stamp;
	bool clear_pending;		/* cpfix_sreset_clear_work queued, flag not yet cleared */
	unsigned long flag_tolerated, flag_exits, flag_clears;
	bool reneg_active;		/* holding vendor HOLD during brief PE renegotiation */
	unsigned long reneg_stamp;
	unsigned long reneg_held;
	/* P16 */
	struct cpfix_discard_hist discard_hist;
	unsigned long discard_rescued, discard_exits;
} cp_pd;

#define CPFIX_P16_TAIL_DELTA 0x670UL	/* pd_process_event_com: 0x31c -> 0x98c */
#define CPFIX_P16_TAIL_INSN0 0x3900f668U /* strb w8, [x19, #0x3d] */
#define CPFIX_P16_TAIL_INSN1 0x52800020U /* mov w0, #1 */
static bool cpfix_p16_ready;

static void cpfix_p16_start(struct cpfix_point *p16)
{
	bool ok = false;
	u32 i0 = 0, i1 = 0;

	if (p16 && p16->registered && p16->kp.addr) {
		unsigned long tail = (unsigned long)p16->kp.addr + CPFIX_P16_TAIL_DELTA;

		i0 = READ_ONCE(*(u32 *)tail);
		i1 = READ_ONCE(*(u32 *)(tail + 4));
		ok = i0 == CPFIX_P16_TAIL_INSN0 && i1 == CPFIX_P16_TAIL_INSN1;
	}
	WRITE_ONCE(cpfix_p16_ready, ok);
	if (!ok)
		pr_warn("P16 tail mismatch: got %#010x/%#010x expected %#010x/%#010x, disabled\n",
			i0, i1, CPFIX_P16_TAIL_INSN0, CPFIX_P16_TAIL_INSN1);
}

/* The P11b tolerance and the flag HOLD it causes on the next PDM cycle (~0.6 s in
 * the 2026-11-30 log) are one soft reset; after this long they are separate. */
#define CPFIX_SRESET_LINK_MS 5000

/* P11a mtk_pd_adapter:pd_set_cap_xm+0x10c `mov w22,w0`: W0 is the TCPM result of
 * all three call paths, W21 type, W20 mV, W19 mA (the function's own copies). */
static int cpfix_pre_p11_capture(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq;

	cpfix_on(p);
	if (!READ_ONCE(cpfix_armed))
		return 0;
	raw_spin_lock_irqsave(&cp_pd_lock, irq);
	cp_pd.owner = current;
	cp_pd.stamp = jiffies;
	cp_pd.cap.valid = 1;
	cp_pd.cap.type = (int)r->regs[21];
	cp_pd.cap.mv = (int)r->regs[20];
	cp_pd.cap.ma = (int)r->regs[19];
	cp_pd.cap.code = (int)r->regs[0];
	cp_pd.last_code = cp_pd.cap.code;
	raw_spin_unlock_irqrestore(&cp_pd_lock, irq);
	return 0;
}

/* P11b pd_cp_manager:pdm_main_sm+0x128c `mov w22,w0`, reached only when the TUNE
 * request (MTK_PD_APDO, W20 mV, W21 mA) returned nonzero. W22 is next compared
 * with MTK_ADAPTER_ERROR on both the logging and the quiet path. */
static int cpfix_pre_p11_tune_failed(struct kprobe *p, struct pt_regs *r)
{
	struct cpfix_pd_capture c;
	unsigned long irq;
	bool on = cpfix_on(p);
	int tolerate, ret = (int)r->regs[0];

	if (!READ_ONCE(cpfix_armed))
		return 0;
	raw_spin_lock_irqsave(&cp_pd_lock, irq);
	c = cp_pd.cap;
	c.valid = c.valid && cp_pd.owner == current &&
		time_before_eq(jiffies, cp_pd.stamp + msecs_to_jiffies(CPFIX_PD_CAPTURE_MAX_AGE_MS));
	cp_pd.cap.valid = 0;
	tolerate = cpfix_p11_tolerate(on, READ_ONCE(cp_sreset_limit), ret, &c,
				      (int)r->regs[20], (int)r->regs[21], &cp_pd.hist,
				      jiffies_to_msecs(jiffies));
	if (tolerate) {
		cp_pd.tolerated++;
		cp_pd.last_jiffies = jiffies;
		cp_pd.last_mv = (int)r->regs[20];
		cp_pd.unlinked = true;
		cp_pd.unlinked_stamp = jiffies;
	} else if (on && c.valid && cpfix_sreset_code(c.code) && ret == CPFIX_ADAPTER_ERROR) {
		cp_pd.exits++;
	}
	raw_spin_unlock_irqrestore(&cp_pd_lock, irq);
	if (!tolerate)
		return 0;
	set_w(r, 0, CPFIX_ADAPTER_REJECT);
	/* S12 has just recorded this call as a failed setpoint for the startup guard. */
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	if (cp_start_owned(r->regs[19])) {
		cp_start.request_failed = cpfix_start_pd_failed(cp_start.last_ret, 1);
		cp_start.req_fail_streak = 0;
	}
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	return 0;
}

/* Process context: the vendor setter only stores the byte and may printk. A soft
 * reset notified between the P11c hit and this call is cleared too (ms window);
 * it was renegotiated like the one being cleared. */
static void cpfix_sreset_clear_fn(struct work_struct *work)
{
	unsigned long irq;

	set_soft_reset_status(0);
	raw_spin_lock_irqsave(&cp_pd_lock, irq);
	cp_pd.clear_pending = false;
	cp_pd.flag_clears++;
	raw_spin_unlock_irqrestore(&cp_pd_lock, irq);
}
static DECLARE_WORK(cpfix_sreset_clear_work, cpfix_sreset_clear_fn);

/* P11c pd_cp_manager:pdm_check_condition+0xb8 `cbz w9`: W9 is the pd_soft_reset
 * byte the PDM cached this cycle (pdm+0x232), X19 the pdm. Nonzero returns HOLD
 * before every other check; zero falls through to all of them. */
static int cpfix_pre_p11c_flag_hold(struct kprobe *p, struct pt_regs *r)
{
	struct tcpc_device *tcpc = READ_ONCE(cpfix_tcpc);
	unsigned long irq, base = r->regs[19];
	bool on = cpfix_on(p), queue = false;
	int state, pd_type, attach = 0, pe_ready = 0, pe_state = 0;
	int contract = 0, reneg = 0, linked, tolerate, hold_reneg = 0;
	int limit = READ_ONCE(cp_sreset_limit);
	unsigned int now_ms = jiffies_to_msecs(jiffies);

	if (!READ_ONCE(cpfix_armed))
		return 0;
	if (!(u8)r->regs[9]) {
		if (READ_ONCE(cp_pd.reneg_active)) {
			raw_spin_lock_irqsave(&cp_pd_lock, irq);
			cp_pd.reneg_active = false;
			raw_spin_unlock_irqrestore(&cp_pd_lock, irq);
		}
		return 0;
	}
	state = cp_start_int(base, 0x218);
	pd_type = cp_start_int(base, 0x220);
	/* single byte loads of struct tcpc_device, no lock or sleep */
	if (tcpc) {
		attach = tcpm_inquire_typec_attach_state(tcpc);
		pe_ready = tcpm_inquire_pd_pe_ready(tcpc);
		pe_state = tcpm_inquire_pd_state_curr(tcpc);
		contract = cpfix_pe_contract(attach, pe_ready, pe_state);
		reneg = !contract && cpfix_pe_renegotiating(attach, pe_state);
	}
	raw_spin_lock_irqsave(&cp_pd_lock, irq);
	linked = cp_pd.clear_pending ||
		(cp_pd.unlinked &&
		 time_before_eq(jiffies, cp_pd.unlinked_stamp + msecs_to_jiffies(CPFIX_SRESET_LINK_MS)));
	tolerate = cpfix_p11c_tolerate(on, limit, 1, state, pd_type, contract,
				       linked, &cp_pd.hist, now_ms);
	if (tolerate) {
		cp_pd.reneg_active = false;
		cp_pd.unlinked = false;
		cp_pd.flag_tolerated++;
		queue = !cp_pd.clear_pending;
		cp_pd.clear_pending = true;
	} else if (cpfix_p11c_reneg_hold(on, limit, 1, state, pd_type, reneg,
					 cp_pd.reneg_active,
					 jiffies_to_msecs(cp_pd.reneg_stamp), now_ms)) {
		if (!cp_pd.reneg_active) {
			cp_pd.reneg_active = true;
			cp_pd.reneg_stamp = jiffies;
		}
		cp_pd.reneg_held++;
		hold_reneg = 1;
	} else {
		cp_pd.reneg_active = false;
		if (on && state == CPFIX_PDM_TUNE)
			cp_pd.flag_exits++;
	}
	raw_spin_unlock_irqrestore(&cp_pd_lock, irq);
	if (!tolerate && !hold_reneg)
		return 0;
	set_w(r, 9, 0);
	if (tolerate && queue)
		queue_work(system_wq, &cpfix_sreset_clear_work);
	return 0;
}

/*
 * P16 tcpc_class:pd_process_event_com+0x31c `ldrb w8, [x19, #0x6e]`:
 * W8 = hw_msg (8 = PD_HW_TX_DISCARD), W9 = pe_state_curr, X19 = pd_port.
 * Redirects TX_DISCARD during soft reset to SNK_WAIT_CAP (30) via +0x98c tail.
 */
static int cpfix_pre_p16_sreset_discard(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq, rescued = 0;
	bool on = cpfix_on(p);
	int hw_msg = (int)(u32)r->regs[8];
	int pe_state = (int)(u32)r->regs[9];
	int limit = READ_ONCE(cp_sreset_limit);
	int rescue = 0;

	if (!READ_ONCE(cpfix_armed) || hw_msg != CPFIX_HW_TX_DISCARD)
		return 0;
	if (pe_state != CPFIX_PE_SNK_SRESET && pe_state != CPFIX_PE_SNK_SEND_SRESET)
		return 0;

	raw_spin_lock_irqsave(&cp_pd_lock, irq);
	if (READ_ONCE(cpfix_p16_ready) &&
	    cpfix_p16_rescue_discard(on, limit, hw_msg, pe_state, &cp_pd.discard_hist,
				     jiffies_to_msecs(jiffies))) {
		cp_pd.discard_rescued++;
		rescued = cp_pd.discard_rescued;
		rescue = 1;
	} else if (on && limit > 0) {
		cp_pd.discard_exits++;
	}
	raw_spin_unlock_irqrestore(&cp_pd_lock, irq);
	if (!rescue)
		return 0;

	pr_info_ratelimited("P16 rescued TX_DISCARD in pe_state=%d -> SNK_WAIT_CAP (%lu)\n",
			    pe_state, rescued);
	set_w(r, 8, CPFIX_PE_SNK_WAIT_CAP);
	instruction_pointer_set(r, (unsigned long)p->addr + CPFIX_P16_TAIL_DELTA);
	return 1;
}

/* Called from the S14 detach observer: a new connection has its own budget. */
static void cpfix_sreset_forget(void)
{
	unsigned long irq;

	raw_spin_lock_irqsave(&cp_pd_lock, irq);
	cp_pd.cap.valid = 0;
	cp_pd.hist.n = 0;
	cp_pd.unlinked = false;
	cp_pd.reneg_active = false;
	cp_pd.discard_hist.n = 0;
	raw_spin_unlock_irqrestore(&cp_pd_lock, irq);
}

/* limit window_ms in_window tolerated exits last_code last_mv last_age_ms,
 * then the P11c flag HOLDs skipped / left to the vendor in TUNE / flag clears,
 * and P16 TX_DISCARD rescue + P11c renegotiation grace counters */
static ssize_t softreset_show(struct kobject *kobj, struct kobj_attribute *attr, char *buf)
{
	unsigned long irq, tolerated, exits, last, ftol, fexit, fclr;
	unsigned long dresc, dexit, rheld;
	unsigned int now = jiffies_to_msecs(jiffies);
	int i, recent = 0, code, mv;

	raw_spin_lock_irqsave(&cp_pd_lock, irq);
	for (i = 0; i < cp_pd.hist.n; i++)
		if (now - cp_pd.hist.t[i] < CPFIX_SRESET_WINDOW_MS)
			recent++;
	tolerated = cp_pd.tolerated;
	exits = cp_pd.exits;
	last = cp_pd.last_jiffies;
	code = cp_pd.last_code;
	mv = cp_pd.last_mv;
	ftol = cp_pd.flag_tolerated;
	fexit = cp_pd.flag_exits;
	fclr = cp_pd.flag_clears;
	dresc = cp_pd.discard_rescued;
	dexit = cp_pd.discard_exits;
	rheld = cp_pd.reneg_held;
	raw_spin_unlock_irqrestore(&cp_pd_lock, irq);
	return scnprintf(buf, PAGE_SIZE,
			 "limit=%d window_ms=%u in_window=%d tolerated=%lu exits=%lu "
			 "last_pd_code=%d last_tolerated_mv=%d last_tolerated_age_ms=%ld "
			 "flag_tolerated=%lu flag_exits=%lu flag_clears=%lu "
			 "p16_ready=%d discard_rescued=%lu discard_exits=%lu reneg_held=%lu\n",
			 READ_ONCE(cp_sreset_limit), CPFIX_SRESET_WINDOW_MS, recent, tolerated, exits,
			 code, mv, tolerated ? (long)jiffies_to_msecs(jiffies - last) : -1L,
			 ftol, fexit, fclr, READ_ONCE(cpfix_p16_ready) ? 1 : 0,
			 dresc, dexit, rheld);
}
