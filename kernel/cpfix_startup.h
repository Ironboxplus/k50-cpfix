/* SPDX-License-Identifier: GPL-2.0 */
#ifndef CPFIX_STARTUP_H
#define CPFIX_STARTUP_H

/* State and mode values verified in the target pd_cp_manager ELF. */
enum cpfix_start_action {
	CP_START_KEEP, CP_START_FIRST, CP_START_UP, CP_START_DOWN,
	CP_START_READY, CP_START_WAIT, CP_START_RECOVER
};

struct cpfix_start_sample {
	int state, mode, pd_type, bypass;
	unsigned int valid; /* bit 0 VBUS, 1 VBAT, 2/3 enable reads, 4/5 converter reads */
	unsigned int converter[2], enabled;
	int vbus, cp_vbat, bms_vbat, total_ibus;
	int request, min_request, max_request, low_gap, high_gap;
	int init_count, enable_count, request_failed;
};

#define CP_START_VALID 0x3fU
#define CP_SC_SWITCHING 0x04U
#define CP_SC_ERRORHI 0x10U
#define CP_SC_ERRORLO 0x20U
#define CP_SC_FAULT 0xcbU
#define CP_START_BACKOFF_STAGES 3
#define CP_START_MAX_FAILURES 3		/* 3 HOLD retries (2/5/15 s); 4th -> terminal EXIT (2) */
#define CP_START_MAX_HARD_FAULTS 2	/* CP_SC_FAULT / impossible APDO / ENABLE_CP exhaustion */
#define CP_START_MAX_TRANSIENT_WAITS 2	/* ENTRY waits during transient PD handshake before EXIT */
#define CP_START_TRANSIENT_DELAY_MS 2000
#define CP_START_HEALTHY_RESET_MS 10000	/* sustained healthy TUNE before resetting retry budget */
#define CP_START_INIT_FAIL_MAX 2
#define CP_START_SINGLE_MASTER_MAX_MA 2500
#define CP_START_SINGLE_MASTER_REQ_MA 2250	/* P12 adapter current cap (250 mA below S6 cutoff) */
#define CP_START_SINGLE_MASTER_HOLD_MA 2200	/* P12 voltage-hold threshold on single master */
#define CP_START_SINGLE_MASTER_MAX_VBAT 4380

static inline int cpfix_start_single_master_ok(const struct cpfix_start_sample *s)
{
	return s->mode == 1 && !s->bypass && s->enabled == 1U &&
		(s->converter[0] & CP_SC_SWITCHING) &&
		!(s->converter[0] & (CP_SC_ERRORHI | CP_SC_ERRORLO)) &&
		s->total_ibus >= 0 && s->total_ibus <= CP_START_SINGLE_MASTER_MAX_MA &&
		s->cp_vbat > 0 && s->cp_vbat <= CP_START_SINGLE_MASTER_MAX_VBAT;
}

/* P17: allow TUNE to stay active on the master SC8551 alone when the slave drops out
 * at low current (e.g. 1-2% SOC, sibus ~160-185 mA), ONLY in verified 2:1 non-bypass
 * mode, with zero CP_SC_FAULT bits, and strictly below the single-chip IBUS/VBAT ceiling
 * so slave OCP/OVP faults are never masked and one die is never overloaded. */
static inline int cpfix_p17_allow_single_master(int on, int slave_en, int sample_fresh,
						int mode, int bypass,
						unsigned int c0, unsigned int c1,
						int total_ibus, int cp_vbat)
{
	if (!on || slave_en || !sample_fresh || mode != 1 || bypass)
		return 0;
	if ((c0 | c1) & CP_SC_FAULT)
		return 0;
	if (total_ibus < 0 || total_ibus > CP_START_SINGLE_MASTER_MAX_MA)
		return 0;
	if (cp_vbat <= 0 || cp_vbat > CP_START_SINGLE_MASTER_MAX_VBAT)
		return 0;
	return (c0 & CP_SC_SWITCHING) && !(c0 & (CP_SC_ERRORHI | CP_SC_ERRORLO));
}

/* Decisions for the verified SC8551 2:1 path only. Never a running-voltage cap. */
static inline enum cpfix_start_action
cpfix_start_decide(const struct cpfix_start_sample *s)
{
	unsigned int status = s->converter[0] | s->converter[1];
	enum cpfix_start_action action;
	int low, high;
	if (s->mode != 1 || s->bypass || s->state < 1 || s->state > 3)
		return CP_START_KEEP;
	if (s->valid != CP_START_VALID || s->pd_type != 4 || s->request_failed ||
	    s->cp_vbat <= 0 || s->cp_vbat > 5118 || s->vbus < 0 || s->vbus > 15356 ||
	    s->converter[0] > 255 || s->converter[1] > 255 ||
	    (status & CP_SC_FAULT) ||
	    (status & (CP_SC_ERRORHI | CP_SC_ERRORLO)) == (CP_SC_ERRORHI | CP_SC_ERRORLO))
		return CP_START_RECOVER;
	if (s->state == 1) {
		if (s->enabled || (status & CP_SC_SWITCHING) || s->init_count >= 39 ||
		    s->min_request < 3600 || s->max_request > 15356 ||
		    s->max_request < s->min_request || s->low_gap < 0 ||
		    s->high_gap <= s->low_gap || s->high_gap > 2000)
			return CP_START_RECOVER;
		if (!s->init_count)
			return CP_START_FIRST;
		low = 2 * s->cp_vbat + s->low_gap;
		high = 2 * s->cp_vbat + s->high_gap;
		/* Hardware window status takes priority over asynchronously sampled ADCs. */
		if (status & CP_SC_ERRORHI)
			action = CP_START_DOWN;
		else if (status & CP_SC_ERRORLO)
			action = CP_START_UP;
		else
			action = s->vbus <= low ? CP_START_UP :
				s->vbus >= high ? CP_START_DOWN : CP_START_READY;
		if (s->request < s->min_request || s->request > s->max_request ||
		    (action == CP_START_UP && s->request > s->max_request - 40) ||
		    (action == CP_START_DOWN && s->request < s->min_request + 40))
			return CP_START_RECOVER;
		return action;
	}
	if (s->state == 3) {
		if (cpfix_start_single_master_ok(s))
			return CP_START_KEEP;
		if (status & (CP_SC_ERRORHI | CP_SC_ERRORLO))
			return CP_START_RECOVER;
		if (s->enabled == 3 && (s->converter[0] & CP_SC_SWITCHING) &&
		    (s->converter[1] & CP_SC_SWITCHING))
			return CP_START_KEEP;
		return CP_START_RECOVER;
	}
	if (status & (CP_SC_ERRORHI | CP_SC_ERRORLO))
		return CP_START_RECOVER;
	if (s->enabled == 3 && (s->converter[0] & CP_SC_SWITCHING) &&
	    (s->converter[1] & CP_SC_SWITCHING))
		return CP_START_KEEP;
	return s->state == 2 && s->enable_count < 4 ? CP_START_WAIT : CP_START_RECOVER;
}

/* A PD result that the guard treats as a failed setpoint. MTK_ADAPTER_REJECT (3) is
 * non-fatal in both vendor INIT_VBUS and TUNE; a soft reset that P11 tolerates is not
 * a failure either, so the guard must not turn either event into RECOVER. */
static inline int cpfix_start_pd_failed(int ret, int sreset_tolerated)
{
	return ret != 0 && ret != 3 && !sreset_tolerated;
}

/* Consecutive PD request failure tracking: fatal raw TCPM codes (-16, 13, 14, 25)
 * fail INIT_VBUS immediately on attempt 1 so buck powerpath is not starved across retries;
 * transient codes (17 PEBusy, 18 DISCARD, 22 TIMEOUT) tolerate 1 retry (MAX=2). */
static inline int cpfix_start_pd_fail_next(int state, int ret, int raw_code,
					   int sreset_tolerated, int *streak)
{
	if (!cpfix_start_pd_failed(ret, sreset_tolerated)) {
		*streak = 0;
		return 0;
	}
	if (raw_code == -16 || raw_code == 13 || raw_code == 14 || raw_code == 25) {
		*streak = CP_START_INIT_FAIL_MAX;
		return 1;
	}
	if (*streak < CP_START_INIT_FAIL_MAX)
		++*streak;
	return state == 1 ? *streak >= CP_START_INIT_FAIL_MAX : 1;
}

/* KEEP also means outside our scope: it is not, by itself, evidence of health. */
static inline int cpfix_start_healthy(const struct cpfix_start_sample *s)
{
	return s->state == 3 && s->mode == 1 && !s->bypass &&
		cpfix_start_decide(s) == CP_START_KEEP;
}

/* Called only after CP_START_FIRST validated the sample and bounds. */
static inline int cpfix_start_first_mv(const struct cpfix_start_sample *s)
{
	int v = 2 * s->cp_vbat + s->low_gap;
	return v < s->min_request ? s->min_request :
		v > s->max_request ? s->max_request : v;
}

/* Operands of the installed INIT_VBUS CMPs: second threshold is base+high_gap. */
static inline void cpfix_start_window_operands(enum cpfix_start_action action,
		int vbus, int high_gap, int *low, int *base)
{
	if (action == CP_START_UP)
		*low = vbus;
	else if (action == CP_START_DOWN || action == CP_START_READY) {
		*low = vbus - 1;
		*base = vbus + (action == CP_START_READY) - high_gap;
	}
}

/* Delay automatic retry after vendor HOLD has disabled the pumps and restored
 * the buck path. Caller bounds total retries via struct cpfix_start_session. */
static inline int cpfix_start_backoff_ms(int *failures)
{
	if (*failures < CP_START_BACKOFF_STAGES)
		++*failures;
	return *failures == 1 ? 2000 : *failures == 2 ? 5000 : 15000;
}

/*
 * Bounded per-connection startup_guard FSM (shared verbatim by S6 and tests/fsm_model_test.c).
 * Guarantees:
 *   1. Never lets ENTRY cut buck powerpath when PD link is DEAD or TRANSIENT.
 *   2. Never loops HOLD forever: every fault class terminates into PDM_SM_EXIT (2).
 *   3. Latched terminated state also overrides EXIT with sm_status=1 (blocking
 *      pdm_vbat_monitor_workfunc resurrection) until S14 physical detach.
 */
enum cpfix_start_override {
	CP_OVR_NONE = 0,	/* let vendor switch execute normally */
	CP_OVR_HOLD_EXIT = 1,	/* route to EXIT with sm_status=1 (HOLD) + backoff delay */
	CP_OVR_TERM_EXIT = 2,	/* route to EXIT with sm_status=2 (terminal 5V buck) */
	CP_OVR_ENTRY_WAIT = 3,	/* keep ENTRY without cutting powerpath or sending PD reqs */
};

struct cpfix_start_session {
	int failures;
	int hard_faults;
	int transient_waits;
	int terminated;
	int healthy_ms;
};

struct cpfix_start_verdict {
	enum cpfix_start_action action;
	enum cpfix_start_override ovr;
	int retry_delay_ms;
};

static inline void cpfix_start_session_reset(struct cpfix_start_session *sess)
{
	sess->failures = 0;
	sess->hard_faults = 0;
	sess->transient_waits = 0;
	sess->terminated = 0;
	sess->healthy_ms = 0;
}

static inline int cpfix_start_is_hard_fault(const struct cpfix_start_sample *s)
{
	unsigned int status = s->converter[0] | s->converter[1];

	if (status & CP_SC_FAULT)
		return 1;
	if (s->state == 2 && s->enable_count >= 4)
		return 1;
	if (s->state == 1 && s->init_count > 0) {
		int low = 2 * s->cp_vbat + s->low_gap;
		int high = 2 * s->cp_vbat + s->high_gap;

		if (s->init_count >= 39 || s->request < s->min_request ||
		    s->request > s->max_request ||
		    (((status & CP_SC_ERRORLO) || (!(status & CP_SC_ERRORHI) && s->vbus <= low)) &&
		     s->request > s->max_request - 40) ||
		    (((status & CP_SC_ERRORHI) || (!(status & CP_SC_ERRORLO) && s->vbus >= high)) &&
		     s->request < s->min_request + 40))
			return 1;
	}
	return 0;
}

/* pd_link matches enum cpfix_pd_link: 0=UNKNOWN, 1=LIVE, 2=TRANSIENT, 3=DEAD. */
static inline struct cpfix_start_verdict
cpfix_start_step(struct cpfix_start_session *sess, const struct cpfix_start_sample *s,
		 int apply, int pd_link, int cur_exit_mode, int dt_ms)
{
	struct cpfix_start_verdict v = { CP_START_KEEP, CP_OVR_NONE, 0 };

	v.action = cpfix_start_decide(s);
	if (!apply)
		return v;

	/* Rule 1: Dead PD link or latched termination -> terminal PDM_SM_EXIT (2).
	 * Also converts EXIT(HOLD=1) to EXIT(2) to block vbat_monitor resurrection. */
	if (sess->terminated || pd_link == 3) {
		sess->terminated = 1;
		sess->healthy_ms = 0;
		if (s->state >= 0 && s->state <= 3) {
			v.action = CP_START_RECOVER;
			v.ovr = CP_OVR_TERM_EXIT;
		} else if (s->state == 4 && cur_exit_mode == 1) {
			v.ovr = CP_OVR_TERM_EXIT;
		}
		return v;
	}

	/* Rule 2: ENTRY while PD is mid-handshake/renegotiation -> wait cleanly without
	 * disabling MT6375 powerpath or sending 5V/3A PD requests. */
	if (s->state == 0 && pd_link == 2) {
		sess->healthy_ms = 0;
		if (sess->transient_waits < CP_START_MAX_TRANSIENT_WAITS) {
			sess->transient_waits++;
			v.ovr = CP_OVR_ENTRY_WAIT;
			v.retry_delay_ms = CP_START_TRANSIENT_DELAY_MS;
		} else {
			sess->terminated = 1;
			v.action = CP_START_RECOVER;
			v.ovr = CP_OVR_TERM_EXIT;
		}
		return v;
	}

	/* Rule 3: Bounded recovery from INIT_VBUS / ENABLE_CP / TUNE failures. */
	if (v.action == CP_START_RECOVER) {
		int hard = cpfix_start_is_hard_fault(s);

		sess->healthy_ms = 0;
		if (hard)
			sess->hard_faults++;
		sess->failures++;
		if (sess->failures > CP_START_MAX_FAILURES ||
		    sess->hard_faults >= CP_START_MAX_HARD_FAULTS) {
			sess->terminated = 1;
			v.ovr = CP_OVR_TERM_EXIT;
		} else {
			v.ovr = CP_OVR_HOLD_EXIT;
			v.retry_delay_ms = sess->failures == 1 ? 2000 :
					   sess->failures == 2 ? 5000 : 15000;
		}
		return v;
	}

	/* Rule 4: Reset retry budget only after sustained healthy TUNE. */
	if (cpfix_start_healthy(s)) {
		if (dt_ms > 0) {
			sess->healthy_ms += dt_ms;
			if (sess->healthy_ms >= CP_START_HEALTHY_RESET_MS) {
				sess->failures = 0;
				sess->hard_faults = 0;
				sess->transient_waits = 0;
				sess->healthy_ms = CP_START_HEALTHY_RESET_MS;
			}
		}
	} else {
		sess->healthy_ms = 0;
	}
	return v;
}
#endif
