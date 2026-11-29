/* SPDX-License-Identifier: GPL-2.0 */
/*
 * Included by cpfix.c after cpfix_startup_hooks.h. P11: a received PD soft reset
 * during TUNE is retried in TUNE instead of ending the charge-pump session.
 *
 * mtk_pd_adapter folds every TCPM failure except REJECT / INVALID_REQUEST into
 * MTK_ADAPTER_ERROR, on which the vendor TUNE disables both pumps and requests
 * 5 V. P11a keeps the raw tcp_dpm_return_code of the same call; P11b, at the
 * vendor's own failed-request branch, turns only a matching received soft reset
 * into the result the vendor already handles by staying in TUNE without storing
 * the setpoint. No PD calls, I2C or sleeps in probe context.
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
} cp_pd;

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
	} else if (on && c.valid && c.code == CPFIX_DPM_RET_DROP_RECV_SRESET &&
		   ret == CPFIX_ADAPTER_ERROR) {
		cp_pd.exits++;
	}
	raw_spin_unlock_irqrestore(&cp_pd_lock, irq);
	if (!tolerate)
		return 0;
	set_w(r, 0, CPFIX_ADAPTER_REJECT);
	/* S12 has just recorded this call as a failed setpoint for the startup guard. */
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	if (cp_start_owned(r->regs[19]))
		cp_start.request_failed = cpfix_start_pd_failed(cp_start.last_ret, 1);
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	return 0;
}

/* Called from the S14 detach observer: a new connection has its own budget. */
static void cpfix_sreset_forget(void)
{
	unsigned long irq;

	raw_spin_lock_irqsave(&cp_pd_lock, irq);
	cp_pd.cap.valid = 0;
	cp_pd.hist.n = 0;
	raw_spin_unlock_irqrestore(&cp_pd_lock, irq);
}

/* limit window_ms in_window tolerated exits last_code last_mv last_age_ms */
static ssize_t softreset_show(struct kobject *kobj, struct kobj_attribute *attr, char *buf)
{
	unsigned long irq, tolerated, exits, last;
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
	raw_spin_unlock_irqrestore(&cp_pd_lock, irq);
	return scnprintf(buf, PAGE_SIZE,
			 "limit=%d window_ms=%u in_window=%d tolerated=%lu exits=%lu "
			 "last_pd_code=%d last_tolerated_mv=%d last_tolerated_age_ms=%ld\n",
			 READ_ONCE(cp_sreset_limit), CPFIX_SRESET_WINDOW_MS, recent, tolerated, exits,
			 code, mv, tolerated ? (long)jiffies_to_msecs(jiffies - last) : -1L);
}
