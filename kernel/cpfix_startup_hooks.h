/* SPDX-License-Identifier: GPL-2.0 */
/* Included by cpfix.c: handlers only inspect completed reads and CPU operands.
 * No I2C, sleeps, PD calls, or work scheduling in probe context. */
#include <linux/sched.h>
#include <linux/spinlock.h>
#include "cpfix_startup.h"

static DEFINE_RAW_SPINLOCK(cp_start_lock);
static struct {
	struct task_struct *owner;
	unsigned long pdpm, chip[2], stamp, last_s6_stamp, unready_since;
	struct cpfix_start_sample sample;
	struct cpfix_start_sample published;
	struct cpfix_start_session sess;
	enum cpfix_start_action action;
	enum cpfix_start_action published_action;
	enum cpfix_pd_link last_pd_link;
	unsigned long published_stamp;
	bool published_apply, published_available, published_terminated;
	bool collecting, apply, unready_active, fatal_tcpm_seen;
	int last_ret, retry_delay_ms, req_fail_streak;
	bool request_failed;
	unsigned long scans, recoveries, terminations, single_master_holds;
	unsigned long detaches;		/* S14 count, read by the PD recovery poll */
} cp_start;

static int cp_start_int(unsigned long base, unsigned int off)
{
	return READ_ONCE(*(int *)(base + off));
}

static unsigned long cp_start_ptr(unsigned long base, unsigned int off)
{
	return base ? READ_ONCE(*(unsigned long *)(base + off)) : 0;
}

static bool cp_start_owned(unsigned long pdpm)
{
	return cp_start.owner == current && cp_start.pdpm == pdpm;
}

/* pdm_main_sm+0x54: immediately after master charger_dev_get_vbus. */
static int cpfix_pre_start_begin(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq, base = r->regs[19];
	bool on = cpfix_on(p);
	if (!READ_ONCE(cpfix_armed))
		return 0;
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	if (cp_start.pdpm != base) {
		cpfix_start_session_reset(&cp_start.sess);
		cp_start.unready_active = false;
		cp_start.fatal_tcpm_seen = false;
		cp_start.last_s6_stamp = 0;
		cp_start.last_pd_link = CP_PD_UNKNOWN;
	}
	cp_start.retry_delay_ms = 0;
	if (cp_start_int(base, 0x218) == 0) {
		cp_start.request_failed = false;
		cp_start.req_fail_streak = 0;
		cp_start.last_ret = 0;
	}
	cp_start.owner = current;
	cp_start.pdpm = base;
	cp_start.chip[0] = cp_start_ptr(cp_start_ptr(base, 0x8), 0xe0);
	cp_start.chip[1] = cp_start_ptr(cp_start_ptr(base, 0x10), 0xe0);
	memset(&cp_start.sample, 0, sizeof(cp_start.sample));
	cp_start.sample.valid = (int)r->regs[0] == 0 ? 1 : 0;
	cp_start.action = CP_START_KEEP;
	cp_start.stamp = jiffies;
	cp_start.collecting = true;
	cp_start.apply = on && READ_ONCE(cp_startup_guard);
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	return 0;
}

static int cp_start_read_result(struct kprobe *p, struct pt_regs *r, unsigned int bit)
{
	unsigned long irq;
	cpfix_on(p);
	if (!READ_ONCE(cpfix_armed))
		return 0;
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	if (cp_start_owned(r->regs[19]) && cp_start.collecting && (int)r->regs[0] == 0)
		cp_start.sample.valid |= bit;
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	return 0;
}

static int cpfix_pre_start_vbat(struct kprobe *p, struct pt_regs *r)
{
	return cp_start_read_result(p, r, 2);
}
static int cpfix_pre_start_master(struct kprobe *p, struct pt_regs *r)
{
	return cp_start_read_result(p, r, 4);
}
static int cpfix_pre_start_slave(struct kprobe *p, struct pt_regs *r)
{
	return cp_start_read_result(p, r, 8);
}

/* sc8551_dump_important_regs+0x40: regmap_read(0x0a) returned in W0, data SP+4. */
static int cpfix_pre_start_converter(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq;
	int i;
	cpfix_on(p);
	if (!READ_ONCE(cpfix_armed))
		return 0;
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	if (cp_start.owner == current && cp_start.collecting) {
		for (i = 0; i < 2; i++) {
			if (!cp_start.chip[i] || cp_start.chip[i] != r->regs[19])
				continue;
			cp_start.sample.valid &= ~(16U << i);
			if ((int)r->regs[0] == 0) {
				cp_start.sample.converter[i] = READ_ONCE(*(u32 *)(r->sp + 4));
				cp_start.sample.valid |= 16U << i;
			}
		}
	}
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	return 0;
}

/* Lockless single-byte TCPC read of PD link liveness (no lock, I2C, or sleep). */
static enum cpfix_pd_link cp_start_read_pd_link(unsigned long now_jiffies)
{
	struct tcpc_device *tcpc = READ_ONCE(cpfix_tcpc);
	int attach, pe_ready, pd_conn, pe_state;
	unsigned int unready_ms = 0;

	if (!tcpc)
		return CP_PD_UNKNOWN;
	attach = tcpm_inquire_typec_attach_state(tcpc);
	pe_ready = tcpm_inquire_pd_pe_ready(tcpc);
	pd_conn = tcpm_inquire_pd_connected(tcpc);
	pe_state = tcpm_inquire_pd_state_curr(tcpc);
	if (attach == CPFIX_TYPEC_ATTACHED_SNK && (!pe_ready || !pd_conn)) {
		if (!cp_start.unready_active) {
			cp_start.unready_active = true;
			cp_start.unready_since = now_jiffies;
		}
		unready_ms = jiffies_to_msecs(now_jiffies - cp_start.unready_since);
	} else {
		cp_start.unready_active = false;
		if (attach == CPFIX_TYPEC_ATTACHED_SNK && pe_ready && pd_conn &&
		    !cpfix_pe_is_dead_state(pe_state))
			cp_start.fatal_tcpm_seen = false;
	}
	return cpfix_pd_link_classify(1, attach, pe_ready, pd_conn, pe_state,
				      unready_ms, cp_start.fatal_tcpm_seen ? 1 : 0);
}

/* State dispatch before its original jump table. EXIT executes ordinary vendor
 * pump-disable, adapter fallback and buck power-path restoration in process context. */
static int cpfix_pre_start_dispatch(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq, base = r->regs[19], now_j = jiffies;
	struct cpfix_start_sample *s = &cp_start.sample;
	struct cpfix_start_verdict v;
	enum cpfix_pd_link pd_link = CP_PD_UNKNOWN;
	int max_dt, max_apdo, cur_exit_mode, dt_ms = 0, newly_term = 0;
	int term_state = 0, term_failures = 0, term_hard = 0;
	bool on = cpfix_on(p), owned, was_term;

	if (!READ_ONCE(cpfix_armed))
		return 0;
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	owned = cp_start_owned(base);
	if (!owned)
		goto out;
	cp_start.collecting = false;
	cp_start.apply = cp_start.apply && on && READ_ONCE(cp_startup_guard);
	s->state = cp_start_int(base, 0x218);
	s->mode = cp_start_int(base, 0x2d0);
	s->pd_type = cp_start_int(base, 0x220);
	s->bypass = READ_ONCE(*(u8 *)(base + 0x22a));
	s->vbus = cp_start_int(base, 0x23c);
	s->cp_vbat = cp_start_int(base, 0x240);
	s->bms_vbat = cp_start_int(base, 0x260);
	s->total_ibus = cp_start_int(base, 0x250);
	s->request = cp_start_int(base, 0x28c);
	s->enabled = !!READ_ONCE(*(u8 *)(base + 0x226)) |
		(!!READ_ONCE(*(u8 *)(base + 0x228)) << 1);
	s->init_count = cp_start_int(base, 0x2a4);
	s->enable_count = cp_start_int(base, 0x2ac);
	s->low_gap = cp_start_int(base, 0x29c);
	s->high_gap = cp_start_int(base, 0x2a0);
	max_dt = cp_start_int(base, 0x1a0);
	max_apdo = cp_start_int(base, 0x2c0);
	s->min_request = 3600; /* installed vendor's initial-request floor */
	s->max_request = min(max_dt, max_apdo);
	s->request_failed = cp_start.request_failed;
	if (time_after(now_j, cp_start.stamp + msecs_to_jiffies(1000)))
		s->valid = 0;

	if (cp_start.last_s6_stamp) {
		unsigned long delta = jiffies_to_msecs(now_j - cp_start.last_s6_stamp);
		dt_ms = delta > 2000 ? 2000 : (int)delta;
	}
	cp_start.last_s6_stamp = now_j;

	pd_link = cp_start_read_pd_link(now_j);
	cp_start.last_pd_link = pd_link;
	cur_exit_mode = cp_start_int(base, 0x21c);
	was_term = cp_start.sess.terminated != 0;

	v = cpfix_start_step(&cp_start.sess, s, cp_start.apply ? 1 : 0,
			     (int)pd_link, cur_exit_mode, dt_ms);
	cp_start.action = v.action;
	cp_start.scans++;

	if (v.ovr == CP_OVR_HOLD_EXIT) {
		cp_start.retry_delay_ms = v.retry_delay_ms;
		cp_start.recoveries++;
		WRITE_ONCE(*(int *)(base + 0x21c), 1); /* vendor HOLD, bounded retry */
		WRITE_ONCE(*(int *)(base + 0x218), 4);
		set_w(r, 9, 4);
	} else if (v.ovr == CP_OVR_TERM_EXIT) {
		cp_start.retry_delay_ms = 0;
		cp_start.terminations++;
		WRITE_ONCE(*(int *)(base + 0x21c), 2); /* terminal PDM_SM_EXIT -> 5V buck */
		if (s->state != 4) {
			WRITE_ONCE(*(int *)(base + 0x218), 4);
			set_w(r, 9, 4);
		}
		if (!was_term) {
			newly_term = 1;
			term_state = s->state;
			term_failures = cp_start.sess.failures;
			term_hard = cp_start.sess.hard_faults;
		}
	} else if (v.ovr == CP_OVR_ENTRY_WAIT) {
		cp_start.retry_delay_ms = v.retry_delay_ms;
		/* Jump to vendor switch default (pdm_main_sm+0x778 -> 0x1090 -> S13):
		 * keeps pdpm->state == 0 without cutting powerpath or sending PD requests. */
		set_w(r, 9, 5);
	}

	/* Do not expose a partially filled sample while the next I2C reads run. */
	cp_start.published = *s;
	cp_start.published_action = cp_start.action;
	cp_start.published_apply = cp_start.apply;
	cp_start.published_terminated = cp_start.sess.terminated != 0;
	cp_start.published_stamp = cp_start.stamp;
	cp_start.published_available = true;
out:
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	if (newly_term)
		pr_warn("startup_guard: terminal fallback to 5V buck (state=%d pd_link=%d failures=%d hard=%d)\n",
			term_state, (int)pd_link, term_failures, term_hard);
	/* the app's timeline: this cycle's completed reads (after a RECOVER above: state 4) */
	if (owned)
		cpfix_hist_pdm(base);
	/* P12: a TUNE session that ended (or a RECOVER above) starts the next one free */
	if (cp_start_int(base, 0x218) != CPFIX_PDM_TUNE)
		cpfix_sl_forget();
	return 0;
}

/* pdm_main_sm+0x10d4: W0 is the delay in milliseconds, before conversion to
 * jiffies. This is reached after vendor EXIT/HOLD finished restoring powerpath.
 * Change only the next scheduling delay; no sleep or new work item in a probe. */
static int cpfix_pre_start_retry_delay(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq;
	cpfix_on(p);
	if (!READ_ONCE(cpfix_armed))
		return 0;
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	if (cp_start_owned(r->regs[19]) && cp_start.apply && cp_start.retry_delay_ms) {
		set_w(r, 0, max((int)r->regs[0], cp_start.retry_delay_ms));
		cp_start.retry_delay_ms = 0;
	}
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	return 0;
}

/* pdm_psy_change+0x1c4: after cancel_delayed_work_sync(main_sm_work) has joined
 * the old worker. Reset our state only, without touching the vendor detach path. */
static int cpfix_pre_start_detached(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq;
	cpfix_on(p);
	if (!READ_ONCE(cpfix_armed))
		return 0;
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	if (cp_start.pdpm == r->regs[19]) {
		cp_start.owner = NULL;
		cp_start.collecting = false;
		cp_start.apply = false;
		cpfix_start_session_reset(&cp_start.sess);
		cp_start.unready_active = false;
		cp_start.fatal_tcpm_seen = false;
		cp_start.last_s6_stamp = 0;
		cp_start.last_pd_link = CP_PD_UNKNOWN;
		cp_start.request_failed = false;
		cp_start.req_fail_streak = 0;
		cp_start.last_ret = 0;
		cp_start.retry_delay_ms = 0;
		cp_start.published.valid = 0;
		cp_start.published_apply = false;
		cp_start.published_available = false;
		cp_start.published_terminated = false;
		cp_start.detaches++;
		atomic_set(&cpfix_session_sresets, 0);
		cpfix_ovp_forget();
		cpfix_sreset_forget();
		cpfix_sl_forget_conn();
	}
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	return 0;
}

static int cpfix_pre_start_first(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq;
	bool on = cpfix_on(p);
	int ma, nma;

	if (!READ_ONCE(cpfix_armed))
		return 0;
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	if (cp_start_owned(r->regs[19]) && cp_start.apply && cp_start.action == CP_START_FIRST)
		set_w(r, 2, cpfix_start_first_mv(&cp_start.sample));
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	ma = (int)r->regs[3];
	nma = cpfix_sl_start_ma(on && READ_ONCE(cp_source_limit), ma);
	if (nma != ma)
		set_w(r, 3, (u32)nma);
	return 0;
}

/* Both comparison operands are prepared atomically at the first CMP. W11 is
 * the base to which the next instructions add high_gap. Stored ADCs are unchanged. */
static int cpfix_pre_start_window(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq;
	int v, low, base;
	cpfix_on(p);
	if (!READ_ONCE(cpfix_armed))
		return 0;
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	if (cp_start_owned(r->regs[19]) && cp_start.apply) {
		v = (int)r->regs[10];
		low = (int)r->regs[12];
		base = (int)r->regs[11];
		cpfix_start_window_operands(cp_start.action, v, cp_start.sample.high_gap, &low, &base);
		set_w(r, 12, low);
		set_w(r, 11, base);
	}
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	return 0;
}

static int cpfix_pre_start_enabled(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq;
	cpfix_on(p);
	if (!READ_ONCE(cpfix_armed))
		return 0;
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	if (cp_start_owned(r->regs[19]) && cp_start.apply && cp_start.action == CP_START_WAIT)
		set_w(r, 1, 0); /* take the existing waiting branch, not TUNE */
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	return 0;
}

/* Three call-site returns, not a global PD hook. Preserve the original return value
 * and vendor handling; fail fast on fatal raw TCPM codes (-16, 13, 14, 25). */
static int cpfix_pre_start_pd_result(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq;
	int raw_code;

	cpfix_on(p);
	if (!READ_ONCE(cpfix_armed))
		return 0;
	raw_code = cpfix_p11a_last_code();
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	if (cp_start_owned(r->regs[19]) && cp_start.sample.pd_type == 4) {
		cp_start.last_ret = (int)r->regs[0];
		if (cp_start.last_ret != 0 && cpfix_tcpm_is_fatal(raw_code))
			cp_start.fatal_tcpm_seen = true;
		cp_start.request_failed = cpfix_start_pd_fail_next(
			cp_start.sample.state, cp_start.last_ret, raw_code, 0,
			&cp_start.req_fail_streak);
	}
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	return 0;
}

/* P17 pd_cp_manager:pdm_check_condition+0x29c `cbz w8, 0x2c44`: reached only in TUNE
 * after vendor verified master_cp_enable != 0. W8 is slave_cp_enable and is overwritten
 * at the very next instruction (`ldr w8, [x27]`). Setting W8=1 keeps single-master TUNE
 * alive when slave drops out at low current with zero hardware faults. */
static int cpfix_pre_p17_single_master(struct kprobe *p, struct pt_regs *r)
{
	unsigned long irq, base = r->regs[19];
	bool on = cpfix_on(p);
	int allow = 0, first = 0, fresh = 0;
	int mode = 0, bypass = 1, total_ibus = 0, cp_vbat = 0;
	unsigned int c0 = 0, c1 = 0;

	if (!READ_ONCE(cpfix_armed) || (u32)r->regs[8] != 0)
		return 0;
	total_ibus = cp_start_int(base, 0x250);
	cp_vbat = cp_start_int(base, 0x240);
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	if (cp_start_owned(base) &&
	    !time_after(jiffies, cp_start.stamp + msecs_to_jiffies(1000)) &&
	    (cp_start.sample.valid & 0x30U) == 0x30U) {
		fresh = 1;
		mode = cp_start.sample.mode;
		bypass = cp_start.sample.bypass;
		c0 = cp_start.sample.converter[0];
		c1 = cp_start.sample.converter[1];
	}
	allow = cpfix_p17_allow_single_master(on && READ_ONCE(cp_startup_guard), 0, fresh,
					      mode, bypass, c0, c1, total_ibus, cp_vbat);
	if (allow) {
		cp_start.single_master_holds++;
		first = cp_start.single_master_holds == 1;
	}
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	if (!allow)
		return 0;
	set_w(r, 8, 1);
	if (first)
		pr_info("P17 keeping TUNE on master pump (slave off, ibus=%d vbat=%d conv=%02x,%02x)\n",
			total_ibus, cp_vbat, c0, c1);
	return 0;
}

/* P18 pd_cp_manager:pdm_main_sm+0x1018 `str w3, [x19, #0x290]`: INIT_VBUS step request
 * current right before adapter_dev_set_cap_xm. Both pumps are off (~6 mA), so cap to
 * CPFIX_SL_START_MA instead of requesting 4500-4960 mA from a 20 W charger / power bank. */
static int cpfix_pre_p18_init_ma(struct kprobe *p, struct pt_regs *r)
{
	bool on = cpfix_on(p);
	int ma, nma;

	if (!READ_ONCE(cpfix_armed))
		return 0;
	ma = (int)r->regs[3];
	nma = cpfix_sl_start_ma(on && READ_ONCE(cp_source_limit), ma);
	if (nma != ma)
		set_w(r, 3, (u32)nma);
	return 0;
}

static ssize_t startup_show(struct kobject *kobj, struct kobj_attribute *attr, char *buf)
{
	struct cpfix_start_sample s;
	unsigned long irq, scans, recoveries, terms, sm_holds;
	long age;
	int action, failures, hard_faults, terminated, pd_link, ret, apply;

	raw_spin_lock_irqsave(&cp_start_lock, irq);
	s = cp_start.published;
	action = cp_start.published_action;
	failures = cp_start.sess.failures;
	hard_faults = cp_start.sess.hard_faults;
	terminated = cp_start.sess.terminated;
	pd_link = (int)cp_start.last_pd_link;
	ret = cp_start.last_ret;
	apply = cp_start.published_apply;
	scans = cp_start.scans;
	recoveries = cp_start.recoveries;
	terms = cp_start.terminations;
	sm_holds = cp_start.single_master_holds;
	age = cp_start.published_available ?
		(long)jiffies_to_msecs(jiffies - cp_start.published_stamp) : -1;
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	return scnprintf(buf, PAGE_SIZE,
		"state=%d mode=%d pd_type=%d bypass=%d valid=%#x converter=%02x,%02x enabled=%u "
		"vbus=%d cp_vbat=%d bms_vbat=%d request=%d action=%d apply=%d "
		"failures=%d hard_faults=%d terminated=%d pd_link=%d pd_ret=%d "
		"scans=%lu recoveries=%lu terminations=%lu single_master=%lu age_ms=%ld\n",
		s.state, s.mode, s.pd_type, s.bypass, s.valid, s.converter[0], s.converter[1], s.enabled,
		s.vbus, s.cp_vbat, s.bms_vbat, s.request, action, apply,
		failures, hard_faults, terminated, pd_link, ret,
		scans, recoveries, terms, sm_holds, age);
}
