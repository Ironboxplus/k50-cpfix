/* SPDX-License-Identifier: GPL-2.0 */
/*
 * Pure decision logic of cpfix, shared by the module and tests/policy_test.c.
 * No kernel or libc headers: plain C types only, every function static inline.
 */
#ifndef CPFIX_POLICY_H
#define CPFIX_POLICY_H

/*
 * Module parameters: X(name, default, min, max, zero_ok).
 * zero_ok: 0 is a valid "off" value below min (entry_high_soc 0 = DT value,
 * fcc_cap_ma 0 = no cap); anything <= 0 then maps to 0.
 */
#define CPFIX_PARAMS(X)                                \
	X(enable, 1, 0, 1, 0)                          \
	X(startup_guard, 1, 0, 1, 0)                   \
	X(entry_vbat_margin_mv, 90, 0, 250, 0)         \
	X(entry_high_soc, 0, 50, 95, 1)                \
	X(fast_ramp, 1, 0, 1, 0)                       \
	X(taper_reduce_ma, 500, 100, 1500, 0)          \
	X(ffc_any_pps, 1, 0, 1, 0)                     \
	X(thermal_override, 1, 0, 1, 0)                \
	X(thermal_override_ma, 12400, 2000, 12400, 0)  \
	X(batt_temp_hi, 420, 300, 460, 0)              \
	X(batt_temp_lo, 410, 300, 460, 0)              \
	X(fcc_cap_ma, 0, 500, 12400, 1)                \
	X(clamp_headroom_mv, 400, 0, 800, 0)           \
	X(fv_drop_max_mv, 0, 0, 100, 0)                \
	X(fv_ceiling_mv, 4440, 4000, 4440, 0)          \
	X(cv_hold_mv, 20, 5, 50, 0)                    \
	X(hvchg_icl_ma, 2000, 500, 2000, 0)            \
	X(sreset_limit, 3, 2, 10, 1)                   \
	X(pd_recovery, 0, 0, 1, 0)                     \
	X(source_limit, 1, 0, 1, 0)                    \
	X(tcpc_rx_fast, 1, 0, 1, 0)

#define CPFIX_TEMP_MAX_AGE_MS 10000	/* older battery temperature counts as hot */
#define CPFIX_BAND_MIN_GAP 10		/* batt_temp_lo <= batt_temp_hi - 10 (0.1 degC) */
#define CPFIX_FCC_CAP_MIN 500
#define CPFIX_FCC_CAP_MAX 12400

/* P7 tune clamp */
#define CPFIX_R_STOCK 350		/* vendor MAX_CABLE_RESISTANCE (mOhm) */
#define CPFIX_CLAMP_MIN_IBUS 50		/* mA, divisor floor */
#define CPFIX_CLAMP_R_MAX 40000		/* mOhm: 6200 mA x 40000 < 2^31 in the vendor mul */

/* P10 HVCHG input current, the hvchg_icl_ma range: QC2 9 V 2 A at most */
#define CPFIX_HVCHG_ICL_MIN 500
#define CPFIX_HVCHG_ICL_MAX 2000

static inline int cpfix_streq(const char *a, const char *b)
{
	if (!a || !b)
		return 0;
	while (*a && *a == *b) {
		a++;
		b++;
	}
	return *a == *b;
}

/*
 * P11 PD soft reset during TUNE. Values verified in the installed binaries
 * (device/pd-softreset.md): enum adapter_cap_type MTK_PD_APDO = 3, enum
 * adapter_return_value MTK_ADAPTER_REJECT = 3 / MTK_ADAPTER_ERROR = 4,
 * tcp_dpm_return_code TCP_DPM_RET_DROP_RECV_SRESET = 12 ("SReset1"),
 * TCP_DPM_RET_DROP_SENT_SRESET = 11 ("SReset0", only from pd_send_soft_reset).
 */
#define CPFIX_PD_APDO 3
#define CPFIX_ADAPTER_REJECT 3
#define CPFIX_ADAPTER_ERROR 4
#define CPFIX_DPM_RET_DROP_SENT_SRESET 11
#define CPFIX_DPM_RET_DROP_RECV_SRESET 12
#define CPFIX_SRESET_WINDOW_MS 120000U
#define CPFIX_SRESET_HIST 10		/* sreset_limit max */
#define CPFIX_PD_CAPTURE_MAX_AGE_MS 1000

/* Raw TCPM result of the last pd_set_cap_xm call, as seen at P11a. */
struct cpfix_pd_capture {
	int valid;	/* captured by this task, fresh and not yet consumed */
	int type, mv, ma, code;
};

/* Times (ms, wrapping) of the received soft resets seen at P11b, newest last. */
struct cpfix_sreset_hist {
	unsigned int t[CPFIX_SRESET_HIST];
	int n;
};

/* Record a soft reset at now_ms; 1 while fewer than limit fall within the window. */
static inline int cpfix_sreset_note(struct cpfix_sreset_hist *h, unsigned int now_ms, int limit)
{
	int i, recent = 0;

	if (h->n == CPFIX_SRESET_HIST) {
		for (i = 1; i < CPFIX_SRESET_HIST; i++)
			h->t[i - 1] = h->t[i];
		h->n--;
	}
	h->t[h->n++] = now_ms;
	for (i = 0; i < h->n; i++)
		if (now_ms - h->t[i] < CPFIX_SRESET_WINDOW_MS)
			recent++;
	return recent < limit;
}

/* A soft reset in either direction ended the request; the contract is renegotiated. */
static inline int cpfix_sreset_code(int code)
{
	return code == CPFIX_DPM_RET_DROP_RECV_SRESET || code == CPFIX_DPM_RET_DROP_SENT_SRESET;
}

/*
 * P11b: 1 when this failed TUNE request is to be handled like a rejected one
 * (stay in TUNE, keep the last accepted setpoint, retry next cycle) instead of
 * MTK_ADAPTER_ERROR -> EXIT. Only a soft reset (received or sent), matched to this
 * very request, and only within the budget; every other failure keeps vendor
 * behaviour. limit 0 is off. A soft reset is recorded only when everything else matched.
 */
static inline int cpfix_p11_tolerate(int on, int limit, int adapter_ret,
				     const struct cpfix_pd_capture *c, int req_mv, int req_ma,
				     struct cpfix_sreset_hist *h, unsigned int now_ms)
{
	if (!on || limit <= 0 || adapter_ret != CPFIX_ADAPTER_ERROR)
		return 0;
	if (!c->valid || c->type != CPFIX_PD_APDO || c->mv != req_mv || c->ma != req_ma ||
	    !cpfix_sreset_code(c->code))
		return 0;
	return cpfix_sreset_note(h, now_ms, limit);
}

/*
 * PD recovery backstop (device/pd-softreset.md sections 9 and 15). After a soft
 * reset this charger ends in a Hard Reset it does not survive: VBUS stays at 5 V,
 * no Source_Capabilities follow, TCPM reports TYPEC_ONLY_SNK and the policy engine
 * stays not ready until replug. Further hard resets never helped (0 of 10+ on the
 * device, 0.2.35-0.2.41); a replug always did. Since 0.2.42 the action is the
 * replug in software: Type-C ErrorRecovery (tcpm_typec_error_recovery, CC open
 * for TYPEC_TIMER_ERROR_RECOVERY = 25 ms, then unattached and a fresh attach).
 * Values verified in tcpc_class: typec_attach_name[1] = "SINK"
 * (TYPEC_ATTACHED_SNK); pe_ready is the byte tcpm_check_pd_attached turns into
 * TCPM_ERROR_PE_NOT_READY (-19).
 */
#define CPFIX_TYPEC_ATTACHED_SNK 1
#define CPFIX_PDR_LOST_MS 10000U	/* PE not ready this long before acting */
#define CPFIX_PDR_WINDOW_MS 60000U	/* PE ready again within this: restored */
#define CPFIX_PDR_GAP_MS 300000U	/* between two re-attaches, kept across detach */
#define CPFIX_PDR_CAP 2			/* strict max re-attaches per physical connection */
#define CPFIX_PDR_RELAPSE_MS 180000U	/* re-dropping within 3 min of restore locks out */

enum cpfix_pdr_link { CP_PDR_GONE, CP_PDR_READY, CP_PDR_LOST };
enum cpfix_pdr_action { CP_PDR_NONE, CP_PDR_REATTACH };

struct cpfix_pdr {
	int lost, pending, attempts, have_last;
	int have_restored, locked;
	unsigned int lost_since, pending_since, last_ms, restored_at;	/* ms, wrapping */
	unsigned int last_restore_ms;	/* re-attach to PE ready, last success */
	unsigned long reattaches, restored, not_restored;
};

static inline enum cpfix_pdr_link cpfix_pdr_link(int attach, int pe_ready)
{
	if (attach != CPFIX_TYPEC_ATTACHED_SNK)
		return CP_PDR_GONE;
	return pe_ready ? CP_PDR_READY : CP_PDR_LOST;
}

/*
 * P11c: the vendor flag pd_soft_reset (mtk_charger_framework, set when a soft reset
 * is notified, cleared only on the vendor EXIT path) makes pdm_check_condition HOLD
 * before any other check, so TUNE ends even after the contract is back. Verified:
 * PDM state 3 = TUNE, pdm pd_type 4 = PE_READY_SNK_APDO, tcpc_class
 * pe_state_name[34] = "SNK_READY".
 */
#define CPFIX_PDM_TUNE 3
#define CPFIX_PDM_PD_APDO 4
#define CPFIX_PE_SNK_START 28
#define CPFIX_PE_SNK_DISC 29
#define CPFIX_PE_SNK_WAIT_CAP 30
#define CPFIX_PE_SNK_EVA_CAP 31
#define CPFIX_PE_SNK_SEL_CAP 32
#define CPFIX_PE_SNK_TRANS_SINK 33
#define CPFIX_PE_SNK_READY 34
#define CPFIX_PE_SNK_HRESET 35
#define CPFIX_PE_SNK_TRANS_DFT 36
#define CPFIX_PE_SNK_SEND_SRESET 39
#define CPFIX_PE_SNK_SRESET 40
#define CPFIX_PE_ERR_RECOVERY 140
#define CPFIX_PE_ERR_RECOVERY1 141
#define CPFIX_PE_SEND_SRESET_TX 145
#define CPFIX_PE_RECV_SRESET_TX 146
#define CPFIX_PE_SEND_SRESET_STANDBY 147
#define CPFIX_PE_IDLE1 148
#define CPFIX_PE_IDLE2 149

#define CPFIX_PD_DEAD_DISC_MS 1500U	/* SNK_DISC / IDLE / ERR_RECOVERY unready -> DEAD */
#define CPFIX_PD_DEAD_ANY_MS 4000U	/* any unready PE state persisted -> DEAD */

enum cpfix_pd_link { CP_PD_UNKNOWN, CP_PD_LIVE, CP_PD_TRANSIENT, CP_PD_DEAD };

/* Raw TCPM return codes from P11a that immediately prove the PD link is not usable. */
static inline int cpfix_tcpm_is_fatal(int code)
{
	return code == -16 || code == 13 || code == 14 || code == 25;
}

static inline int cpfix_pe_is_dead_state(int pe_state)
{
	return pe_state == CPFIX_PE_SNK_DISC || pe_state == CPFIX_PE_ERR_RECOVERY ||
	       pe_state == CPFIX_PE_ERR_RECOVERY1 || pe_state == CPFIX_PE_IDLE1 ||
	       pe_state == CPFIX_PE_IDLE2;
}

/* The contract is in place now: attached sink, PE ready, PE in SNK_READY. */
static inline int cpfix_pe_contract(int attach, int pe_ready, int pe_state)
{
	return attach == CPFIX_TYPEC_ATTACHED_SNK && pe_ready && pe_state == CPFIX_PE_SNK_READY;
}

/* Transient soft-reset renegotiation (excludes SNK_DISC=29 and SNK_HRESET=35). */
static inline int cpfix_pe_renegotiating(int attach, int pe_state)
{
	if (attach != CPFIX_TYPEC_ATTACHED_SNK)
		return 0;
	switch (pe_state) {
	case CPFIX_PE_SNK_WAIT_CAP:
	case CPFIX_PE_SNK_EVA_CAP:
	case CPFIX_PE_SNK_SEL_CAP:
	case CPFIX_PE_SNK_TRANS_SINK:
	case CPFIX_PE_SNK_SEND_SRESET:
	case CPFIX_PE_SNK_SRESET:
	case CPFIX_PE_SEND_SRESET_TX:
	case CPFIX_PE_RECV_SRESET_TX:
	case CPFIX_PE_SEND_SRESET_STANDBY:
		return 1;
	default:
		return 0;
	}
}

/*
 * Single source of truth for TCPC PD link liveness (shared by S6 startup_guard, P15,
 * and the exhaustive FSM model checker). Never relies on vendor's stale pd_type==4.
 */
static inline enum cpfix_pd_link
cpfix_pd_link_classify(int have_tcpc, int attach, int pe_ready, int pd_conn,
		       int pe_state, unsigned int unready_ms, int fatal_tcpm_seen)
{
	if (!have_tcpc)
		return CP_PD_UNKNOWN;
	if (attach != CPFIX_TYPEC_ATTACHED_SNK)
		return CP_PD_DEAD;
	if (pe_ready && pd_conn && !cpfix_pe_is_dead_state(pe_state) &&
	    pe_state != CPFIX_PE_SNK_HRESET && pe_state != CPFIX_PE_SNK_TRANS_DFT)
		return CP_PD_LIVE;
	if (!pd_conn && cpfix_pe_is_dead_state(pe_state) &&
	    (unready_ms >= CPFIX_PD_DEAD_DISC_MS || fatal_tcpm_seen))
		return CP_PD_DEAD;
	if (unready_ms >= CPFIX_PD_DEAD_ANY_MS)
		return CP_PD_DEAD;
	if (cpfix_pe_renegotiating(attach, pe_state) ||
	    pe_state == CPFIX_PE_SNK_START ||
	    pe_state == CPFIX_PE_SNK_HRESET ||
	    pe_state == CPFIX_PE_SNK_TRANS_DFT ||
	    pe_state == CPFIX_PE_SNK_DISC)
		return CP_PD_TRANSIENT;
	return CP_PD_DEAD;
}

/*
 * 1: skip this flag HOLD, so the remaining checks of pdm_check_condition decide.
 * Only in TUNE, only with the contract back, within the soft-reset budget shared
 * with P11b. linked: the same soft reset was already counted (P11b tolerated the
 * request it ended, or our clear of the flag is still pending), so it is not
 * counted twice. Budget exhausted, PE not ready (a hard reset followed) or any
 * other state: the vendor HOLD -> EXIT, which also clears the flag.
 */
static inline int cpfix_p11c_tolerate(int on, int limit, int flag, int pdm_state, int pd_type,
				      int contract, int linked, struct cpfix_sreset_hist *h,
				      unsigned int now_ms)
{
	if (!on || limit <= 0 || !flag || pdm_state != CPFIX_PDM_TUNE ||
	    pd_type != CPFIX_PDM_PD_APDO || !contract)
		return 0;
	if (linked)
		return 1;
	return cpfix_sreset_note(h, now_ms, limit);
}

/*
 * The 2 s poll (temperature cache, FCC cap, PD recovery) re-queues itself only
 * while a charger is online, PD or not (QC/HVCHG and DCP never run the PDM, but
 * P6 and the cap still need the temperature). Online = POWER_SUPPLY_PROP_ONLINE of
 * any of CPFIX_ONLINE_PSY (the supplies the vendor modules look up by name).
 * known: at least one of them answered; unknown keeps polling as before, and so
 * does a failed notifier registration (nothing would restart the poll).
 */
#define CPFIX_ONLINE_PSY { "usb", "mtk_charger_type", "mtk-master-charger" }
#define CPFIX_ONLINE_PSY_N 3

static inline int cpfix_poll_keep(int known, int online, int notifier_ok)
{
	return !notifier_ok || !known || online;
}

/* A change of one of those supplies (attach, detach, type) runs a stopped poll now.
 * The battery and others are ignored: they change periodically while unplugged. */
static inline int cpfix_psy_wakes(const char *name)
{
	static const char *const names[CPFIX_ONLINE_PSY_N] = CPFIX_ONLINE_PSY;
	int i;

	for (i = 0; i < CPFIX_ONLINE_PSY_N; i++)
		if (cpfix_streq(name, names[i]))
			return 1;
	return 0;
}

/* The backstop reads the PE only while attached in a connection that had pd_type 4. */
static inline int cpfix_pdr_watch(int attach, int apdo_seen)
{
	return attach == CPFIX_TYPEC_ATTACHED_SNK && apdo_seen;
}

/*
 * S14 saw a detach: the next attach is a new connection with its own cap. The time of
 * the last re-attach is kept, so the 5 min spacing still holds. A detach while a
 * re-attach is pending is the one it makes (same charger): the result is still awaited
 * and the attempts keep counting, so a charger that loses PD again and again after
 * each re-attach still falls back to one per 30 min.
 */
static inline void cpfix_pdr_new_connection(struct cpfix_pdr *s)
{
	s->lost = 0;
	if (s->pending)
		return;
	s->attempts = 0;
	s->locked = 0;
	s->have_restored = 0;
}

/*
 * One poll. on = enable && pd_recovery && !usb_data_host; apdo_seen: the PDM saw
 * pd_type 4 in this connection; pumps_off: both pumps are off (or terminal EXIT settled).
 * Strictly bounded: at most CPFIX_PDR_CAP re-attaches per connection, and locks out
 * immediately if PD relapses within CPFIX_PDR_RELAPSE_MS of a restoration.
 */
static inline enum cpfix_pdr_action
cpfix_pdr_step(struct cpfix_pdr *s, int on, int apdo_seen, enum cpfix_pdr_link link,
	       int pumps_off, unsigned int now_ms)
{
	if (s->pending && link == CP_PDR_READY) {
		s->pending = 0;
		s->restored++;
		s->last_restore_ms = now_ms - s->pending_since;
		s->have_restored = 1;
		s->restored_at = now_ms;
	} else if (s->pending && now_ms - s->pending_since >= CPFIX_PDR_WINDOW_MS) {
		s->pending = 0;
		s->not_restored++;
	}
	if (link != CP_PDR_LOST) {
		s->lost = 0;
		return CP_PDR_NONE;
	}
	if (!s->lost) {
		s->lost = 1;
		s->lost_since = now_ms;
		if (s->have_restored && now_ms - s->restored_at < CPFIX_PDR_RELAPSE_MS)
			s->locked = 1;
	}
	if (!on || !apdo_seen || !pumps_off || s->pending || s->locked ||
	    s->attempts >= CPFIX_PDR_CAP || now_ms - s->lost_since < CPFIX_PDR_LOST_MS)
		return CP_PDR_NONE;
	if (s->have_last && now_ms - s->last_ms < CPFIX_PDR_GAP_MS)
		return CP_PDR_NONE;
	s->attempts++;
	s->have_last = 1;
	s->last_ms = now_ms;
	s->pending = 1;
	s->pending_since = now_ms;
	s->reattaches++;
	return CP_PDR_REATTACH;
}

/*
 * P12 source-limit adaptation (device/pd-softreset.md section 12). In TUNE the
 * vendor keeps adding final_step * 20 mV to the last accepted request while a
 * source in its own current limit no longer follows: klog_1130 shows the request
 * climbing to 10.1 V at 4500 mA while VBUS stays near 8.8 V and IBUS near 2.33 A.
 * Once that is seen, the request is held at the operating point the source
 * actually delivers (voltage gap at the onset + margin, current plateau + margin),
 * never above the vendor's own request and never below the measured point.
 *
 * "Visible rise": the measurement of this cycle reflects the requests accepted so
 * far (last), not the step about to be sent, so following is judged on last - req0.
 *
 * Current tracking (0.2.37): the operating current of a PPS request is the source's
 * current limit. Outside HOLD the vendor asks for the APDO maximum (4500 mA) from a
 * source that delivers about 2.4 A, so on a voltage step only the source's own
 * protection stands between the inrush and a soft reset. Every TUNE request is
 * therefore capped at the highest IBUS this session has delivered + CPFIX_SL_TRACK_MA
 * (never below CPFIX_SL_TRACK_FLOOR_MA): the cap moves up with every measurement,
 * so the vendor's voltage ramp and the power reached are unchanged; a step can add at
 * most that much current at once. Device logs 11-26..12-03, same source: 8 soft
 * resets in 1371 requests at >= 1200 mA above IBUS (7 of them on a voltage up-step),
 * none in 701 requests < 600 mA above IBUS. The 12-03 02:11 drop came at 2.29 A
 * with the source still following 20 mV steps, before any saturation to detect.
 */
#define CPFIX_SL_STEPS 4		/* consecutive up-steps ... */
#define CPFIX_SL_RISE_MV 150		/* ... with a visible request rise of at least this ... */
#define CPFIX_SL_IBUS_FLAT_MA 50	/* ... IBUS up by no more than this, VBUS < 1/4 */
#define CPFIX_SL_VBUS_NOISE_MV 60	/* VBUS sample spread in a held klog_1130 stretch: +-45 */
#define CPFIX_SL_V_MARGIN_MV 100
#define CPFIX_SL_I_MARGIN_MA 100
#define CPFIX_SL_DROP_MA 100		/* IBUS this far below the plateau: release */
#define CPFIX_SL_PROBE_MS 60000U	/* held this long: let a bounded probe step through */
#define CPFIX_SL_PROBE_RISE_MV 100	/* probe judged once this much of it is visible */
#define CPFIX_SL_PROBE_STEP_MV 60	/* max single-step jump when probing out of HOLD */
#define CPFIX_SL_SRESET_BACKOFF_MV 40	/* ceiling below a voltage that triggered a soft reset */
#define CPFIX_SL_TRACK_MA 300		/* request <= session IBUS high + this (PPS CL accuracy 150 + noise) */
#define CPFIX_SL_TRACK_FLOOR_MA 1500	/* ... and never below this (TUNE starts near 0.75 A) */
#define CPFIX_SL_START_MA 2000		/* INIT_VBUS safe startup cap while charge pumps are off */

static inline int cpfix_sl_start_ma(int on, int ma)
{
	return on && ma > CPFIX_SL_START_MA ? CPFIX_SL_START_MA : ma;
}
#define CPFIX_SL_IBUS_SANE_MA 8000	/* DT max_ibus 6200; a larger total_ibus is a read error */

enum cpfix_sl_mode { CP_SL_FREE, CP_SL_HOLD, CP_SL_PROBE };

struct cpfix_sl {
	enum cpfix_sl_mode mode;
	int n, req0, vbus0, ibus0, peak;	/* streak of up-steps (FREE) or the probe */
	int gap, hold_mv, plateau;		/* HOLD / PROBE */
	unsigned int since;			/* HOLD start, ms (wrapping) */
	int top;				/* highest IBUS of this TUNE session */
	int sreset_ceil_mv;			/* per-connection ceiling after a P11b soft reset */
	unsigned long holds, probes, rehold, drops, tracked;
};

static inline void cpfix_sl_reset(struct cpfix_sl *s)
{
	s->mode = CP_SL_FREE;
	s->n = 0;
}

/* S6 outside TUNE: next TUNE tracks fresh while keeping per-connection sreset_ceil_mv. */
static inline void cpfix_sl_new_session(struct cpfix_sl *s)
{
	cpfix_sl_reset(s);
	s->top = 0;
}

/* S14 detach: new physical charger starts with no soft-reset voltage ceiling. */
static inline void cpfix_sl_new_connection(struct cpfix_sl *s)
{
	cpfix_sl_new_session(s);
	s->sreset_ceil_mv = 0;
}

static inline void cpfix_sl_record_sreset(struct cpfix_sl *s, int mv)
{
	int ceil = mv - CPFIX_SL_SRESET_BACKOFF_MV;

	if (ceil > 3600 && (!s->sreset_ceil_mv || ceil < s->sreset_ceil_mv))
		s->sreset_ceil_mv = ceil;
}

static inline int cpfix_max(int a, int b)
{
	return a > b ? a : b;
}

static inline int cpfix_min(int a, int b)
{
	return a < b ? a : b;
}

/* The source followed the visible request rise, or delivered more current. */
static inline int cpfix_sl_followed(const struct cpfix_sl *s, int last, int vbus, int ibus)
{
	int dv = vbus - s->vbus0;

	return (dv >= CPFIX_SL_VBUS_NOISE_MV && dv * 4 >= last - s->req0) ||
		ibus - s->ibus0 > CPFIX_SL_IBUS_FLAT_MA;
}

/* Current tracking: never more than the session's IBUS high + margin, never above ma. */
static inline int cpfix_sl_track(const struct cpfix_sl *s, int ma)
{
	return cpfix_min(ma, cpfix_max(s->top + CPFIX_SL_TRACK_MA, CPFIX_SL_TRACK_FLOOR_MA));
}

static inline void cpfix_sl_mark(struct cpfix_sl *s, int last, int vbus, int ibus)
{
	s->req0 = last;
	s->vbus0 = vbus;
	s->ibus0 = ibus;
	s->peak = ibus;
	s->n = 1;
}

/* Request of a HOLD cycle; the held point only moves up with the measurement. */
static inline void cpfix_sl_held(struct cpfix_sl *s, int req, int ma, int vbus, int ibus,
				 int *out_mv, int *out_ma)
{
	s->plateau = cpfix_max(s->plateau, ibus);
	s->hold_mv = cpfix_max(s->hold_mv, vbus + s->gap + CPFIX_SL_V_MARGIN_MV);
	*out_mv = cpfix_min(req, s->hold_mv);
	*out_ma = cpfix_min(ma, s->plateau + CPFIX_SL_I_MARGIN_MA);
}

/*
 * One TUNE request. req/ma: what the vendor is about to request; last: the last
 * accepted request (pdm+0x28c); vbus/ibus: master_cp_vbus and total_ibus of this
 * cycle. *out_mv / *out_ma: the request to send, never above req / ma.
 *   FREE  -> HOLD   CPFIX_SL_STEPS up-steps, visible rise >= CPFIX_SL_RISE_MV, not followed
 *   HOLD  -> PROBE  after CPFIX_SL_PROBE_MS: this one vendor voltage step goes out
 *   PROBE -> FREE   the source followed the probe, or the vendor no longer steps up
 *   PROBE -> HOLD   CPFIX_SL_PROBE_RISE_MV of the probe visible (or STEPS steps), not followed
 *   HOLD/PROBE -> FREE  IBUS CPFIX_SL_DROP_MA below the plateau
 * Outside HOLD the current is tracked (cpfix_sl_track); in HOLD it is plateau + margin.
 */
static inline void cpfix_sl_apply_ceil(const struct cpfix_sl *s, int *out_mv)
{
	if (s->sreset_ceil_mv > 0 && *out_mv > s->sreset_ceil_mv)
		*out_mv = s->sreset_ceil_mv;
}

static inline void cpfix_sl_step(struct cpfix_sl *s, int on, int req, int ma, int last,
				 int vbus, int ibus, unsigned int now_ms, int *out_mv, int *out_ma)
{
	*out_mv = req;
	*out_ma = ma;
	if (!on) {
		cpfix_sl_new_session(s);
		return;
	}
	if (ibus > 0 && ibus <= CPFIX_SL_IBUS_SANE_MA)	/* an ADC error never moves the cap */
		s->top = cpfix_max(s->top, ibus);
	if (s->mode != CP_SL_FREE && ibus < s->plateau - CPFIX_SL_DROP_MA) {
		s->drops++;			/* less delivered than held for: give it back */
		cpfix_sl_reset(s);
		goto track_out;
	}
	if (s->mode == CP_SL_HOLD) {
		if (now_ms - s->since < CPFIX_SL_PROBE_MS) {
			cpfix_sl_held(s, req, ma, vbus, ibus, out_mv, out_ma);
			cpfix_sl_apply_ceil(s, out_mv);
			return;
		}
		s->probes++;
		s->mode = CP_SL_PROBE;
		cpfix_sl_mark(s, last, vbus, ibus);
		if (last > 0)
			*out_mv = cpfix_min(req, last + CPFIX_SL_PROBE_STEP_MV);
		goto track_out;
	}
	if (s->mode == CP_SL_PROBE) {
		if (req <= last || cpfix_sl_followed(s, last, vbus, ibus)) {
			cpfix_sl_reset(s);
			goto track_out;
		}
		s->n++;
		if (last - s->req0 < CPFIX_SL_PROBE_RISE_MV && s->n < CPFIX_SL_STEPS) {
			if (last > 0)
				*out_mv = cpfix_min(req, last + CPFIX_SL_PROBE_STEP_MV);
			goto track_out;
		}
		s->rehold++;
		s->mode = CP_SL_HOLD;
		s->since = now_ms;
		cpfix_sl_held(s, req, ma, vbus, ibus, out_mv, out_ma);
		cpfix_sl_apply_ceil(s, out_mv);
		return;
	}
	if (req <= last) {			/* not an up-step: no streak */
		s->n = 0;
		goto track_out;
	}
	if (!s->n || cpfix_sl_followed(s, last, vbus, ibus)) {
		cpfix_sl_mark(s, last, vbus, ibus);
		goto track_out;
	}
	s->n++;
	s->peak = cpfix_max(s->peak, ibus);
	if (s->n < CPFIX_SL_STEPS || last - s->req0 < CPFIX_SL_RISE_MV ||
	    (vbus - s->vbus0) * 4 >= last - s->req0)
		goto track_out;
	s->mode = CP_SL_HOLD;
	s->holds++;
	s->since = now_ms;
	s->gap = cpfix_max(s->req0 - s->vbus0, 0);
	s->plateau = s->peak;
	s->hold_mv = cpfix_max(s->req0, vbus + s->gap) + CPFIX_SL_V_MARGIN_MV;
	cpfix_sl_held(s, req, ma, vbus, ibus, out_mv, out_ma);
	cpfix_sl_apply_ceil(s, out_mv);
	return;
track_out:
	*out_ma = cpfix_sl_track(s, ma);
	if (*out_ma != ma)
		s->tracked++;
	cpfix_sl_apply_ceil(s, out_mv);
}

static inline int cpfix_clamp(int v, int lo, int hi)
{
	return v < lo ? lo : v > hi ? hi : v;
}

static inline int cpfix_clamp_param(int v, int min, int max, int zero_ok)
{
	if (zero_ok && v <= 0)
		return 0;
	return cpfix_clamp(v, min, max);
}

/* SOC ceiling for entering the charge pump: the parameter, or the DT high_soc when 0. */
static inline int cpfix_high_soc(int param, int dt_high_soc)
{
	return param ? param : dt_high_soc;
}

/* Effective lower threshold: at least CPFIX_BAND_MIN_GAP below hi, whatever order they were set in. */
static inline int cpfix_band_lo(int hi, int lo)
{
	return lo > hi - CPFIX_BAND_MIN_GAP ? hi - CPFIX_BAND_MIN_GAP : lo;
}

/* Thermal override hysteresis: off at temp >= hi, on at temp <= lo, else unchanged. */
static inline int cpfix_thermal_next(int active, int temp, int hi, int lo)
{
	if (temp >= hi)
		return 0;
	if (temp <= cpfix_band_lo(hi, lo))
		return 1;
	return active;
}

/* Seed the hysteresis state from the first valid sample.  A zero-initialized
 * state must not strand a cool battery in the dead band until it reaches lo. */
static inline int cpfix_thermal_initial(int temp, int hi)
{
	return temp < hi;
}

static inline int cpfix_temp_fresh(int valid, unsigned long age_ms)
{
	return valid && age_ms <= CPFIX_TEMP_MAX_AGE_MS;
}

static inline int cpfix_thermal_effective(int active, int fresh)
{
	return active && fresh;
}

/*
 * Value a vote() call should carry. Only an enabled THERMAL_VOTER vote on the
 * FCC votable is touched, and only raised to override_ma, never lowered.
 * on = enable && thermal_override; thermal_active already includes freshness.
 */
static inline int cpfix_vote_value(int is_fcc, const char *client, int enabled, int val,
				   int on, int thermal_active, int override_ma)
{
	if (!is_fcc || !enabled || !on || !thermal_active)
		return val;
	if (!cpfix_streq(client, "THERMAL_VOTER"))
		return val;
	return val > override_ma ? val : override_ma;
}

/*
 * User FCC cap. applied is the value currently voted by CPFIX_USER_VOTER
 * (0 = no vote). Returns 1 when a vote must be cast, described by *en / *val.
 */
static inline int cpfix_cap_decide(int enable, int cap_ma, int applied, int *en, int *val)
{
	int want = enable && cap_ma > 0 ?
		cpfix_clamp(cap_ma, CPFIX_FCC_CAP_MIN, CPFIX_FCC_CAP_MAX) : 0;

	if (want == applied)
		return 0;
	*en = want != 0;
	*val = want;
	return 1;
}

/*
 * P8: subtrahend of the three fv votes (diff_fv_val, the cycle-count drop),
 * limited to drop_max. A smaller original value is kept.
 */
static inline int cpfix_fv_drop(int orig, int drop_max)
{
	return orig < drop_max ? orig : drop_max;
}

/* P6 on CHARGER_FV: no enabled voltage vote above ceiling_mv. */
static inline int cpfix_fv_vote_value(int is_fv, int enabled, int val, int on, int ceiling_mv)
{
	if (!is_fv || !enabled || !on)
		return val;
	return val < ceiling_mv ? val : ceiling_mv;
}

/*
 * P13: CV-knee hold band in pdm_main_sm+0xf9c (`cmp w9, #5`, w9 = vbat_limit - vbatt).
 * Stock keeps stepping VBUS up (+20 mV) until vbatt >= vbat_limit - 5 mV; on a worn,
 * high-impedance battery with ~1 s gauge lag that overshoots the fv + 10 mV soft OVP
 * (135 W log: 4426 -> 4452 mV). Returning 0 for 5 < diff_mv <= hold_mv leaves
 * vbatt_step = 0 (skipping upward requests) without altering taper or downward steps.
 */
#define CPFIX_CV_STOCK_MV 5
static inline int cpfix_cv_step_diff(int on, int diff_mv, int hold_mv)
{
	if (on && hold_mv > CPFIX_CV_STOCK_MV &&
	    diff_mv > CPFIX_CV_STOCK_MV && diff_mv <= hold_mv)
		return 0;
	return diff_mv;
}

/*
 * P19/P20: bounded high-voltage and low-FCC ramp acceleration when fast_ramp=1.
 * Stock drops vbatt_step to 1 once vbatt > vbat_limit - 200 mV and drops ibatt_step
 * to 1 whenever (target_fcc - gap) - (-ibatt) <= 4000 mA, and P3 +-1 damping skips
 * every second +1 tick (~+8 mV/s).
 *
 * Boosts are strictly capped at step=2 (+40 mV/tick, undamped = 4x faster than damped +1)
 * and NEVER boost to step=5 (+100 mV). Both stand down once IBUS >= 1500 mA, VBUS sag
 * >= 200 mV, a P11 soft reset occurred in this connection, source_limit is held/probing,
 * or the pump is in bypass / unknown mode / single-master.
 */
#define CPFIX_RAMP_VBAT_FAST2_MV 70
#define CPFIX_RAMP_IBAT_FAST2_MA 500
#define CPFIX_RAMP_MAX_IBUS_MA 1500
#define CPFIX_RAMP_MAX_SAG_MV 200

static inline int cpfix_ramp_allow(int on, int fast_ramp, int unsafe, int sl_stalled,
				   int sreset_seen, int total_ibus, int vbus_sag_mv)
{
	return on && fast_ramp && !unsafe && !sl_stalled && !sreset_seen &&
	       total_ibus >= 0 && total_ibus < CPFIX_RAMP_MAX_IBUS_MA &&
	       vbus_sag_mv < CPFIX_RAMP_MAX_SAG_MV;
}

static inline int cpfix_vbat_ramp_diff(int on, int fast_ramp, int unsafe, int sl_stalled,
				       int sreset_seen, int total_ibus, int vbus_sag_mv,
				       int diff_mv, int cv_hold_mv)
{
	int floor_mv = cv_hold_mv > CPFIX_RAMP_VBAT_FAST2_MV
			? cv_hold_mv : CPFIX_RAMP_VBAT_FAST2_MV;

	if (!cpfix_ramp_allow(on, fast_ramp, unsafe, sl_stalled, sreset_seen,
			      total_ibus, vbus_sag_mv) || diff_mv <= floor_mv)
		return diff_mv;
	return diff_mv > 200 ? diff_mv : 201;
}

static inline int cpfix_ibat_ramp_diff(int on, int fast_ramp, int unsafe, int sl_stalled,
				       int sreset_seen, int total_ibus, int vbus_sag_mv,
				       int diff_ma)
{
	if (!cpfix_ramp_allow(on, fast_ramp, unsafe, sl_stalled, sreset_seen,
			      total_ibus, vbus_sag_mv) || diff_ma <= CPFIX_RAMP_IBAT_FAST2_MA)
		return diff_ma;
	return diff_ma > 4000 ? diff_ma : 4001;
}

/*
 * P15: stale-gauge ENTRY guard in pdm_check_condition+0x43c (`cmp w2, w3`).
 * Right after TUNE -> EXIT -> ENTRY both pumps are off and SC8551 master_vbatt
 * (pdm+0x240) drops immediately, while bq28z610 (pdm+0x260) lags ~1-2 s
 * (4445 vs 4071 mV). Hold ENTRY for up to 15 cycles (4.5 s at 300 ms delay) while
 * the fresh hardware ADC is safely <= limit; genuine high vbat exits immediately.
 */
#define CPFIX_STALE_ENTRY_MAX 15
static inline int cpfix_entry_stale_hold(int on, int vbat, int limit,
					 int cp_vbat_valid, int cp_vbat,
					 int enabled, int streak)
{
	if (!on || vbat <= limit || enabled != 0)
		return 0;
	if (!cp_vbat_valid || cp_vbat <= 0 || cp_vbat > limit)
		return 0;
	return streak < CPFIX_STALE_ENTRY_MAX;
}

/*
 * P7 v3: resistance (mOhm) for the vendor tune clamp
 *   request <= master_cp_vbus + total_ibus * r / 1000
 * chosen so that the bound becomes vbus + ibus * 350 / 1000 + headroom_mv:
 * the stock clamp plus a fixed voltage headroom, independent of the current.
 * headroom_mv 0 is the stock clamp.
 */
static inline int cpfix_clamp_r(int ibus, int headroom_mv)
{
	int i = ibus > CPFIX_CLAMP_MIN_IBUS ? ibus : CPFIX_CLAMP_MIN_IBUS;

	return cpfix_clamp(CPFIX_R_STOCK + headroom_mv * 1000 / i, CPFIX_R_STOCK, CPFIX_CLAMP_R_MAX);
}

/* P10: input current (uA) of the HVCHG (QC2 9 V) branch of do_algorithm, stock 1600 mA. */
static inline int cpfix_hvchg_icl_ua(int icl_ma)
{
	return cpfix_clamp(icl_ma, CPFIX_HVCHG_ICL_MIN, CPFIX_HVCHG_ICL_MAX) * 1000;
}

/*
 * Charge history (cpfix_hist.h) for the app's timeline. Values the vendor PDM already
 * read this cycle (no I2C of our own): at most one record per CPFIX_HIST_PDM_MS unless
 * the PDM state or the pump enables changed. After EXIT the PDM stops cycling; the 2 s
 * poll then adds a record (temperature, counters) while the PDM has been quiet for
 * CPFIX_HIST_QUIET_MS. Times are ms since boot, compared with unsigned wrap-around.
 */
#define CPFIX_HIST_N 1800		/* 30 min at one record per second */
#define CPFIX_HIST_PDM_MS 900
#define CPFIX_HIST_QUIET_MS 1500

static inline int cpfix_hist_keep_pdm(int have, unsigned int now_ms, unsigned int last_ms,
				      int state, int last_state, int en, int last_en)
{
	return !have || state != last_state || en != last_en ||
	       now_ms - last_ms >= CPFIX_HIST_PDM_MS;
}

static inline int cpfix_hist_keep_poll(int have_pdm, unsigned int now_ms, unsigned int last_pdm_ms)
{
	return !have_pdm || now_ms - last_pdm_ms >= CPFIX_HIST_QUIET_MS;
}

/* stored as s16; -32768 is "unknown" */
#define CPFIX_HIST_NA (-32768)
static inline int cpfix_hist_s16(int v)
{
	return v < -32767 ? -32767 : v > 32767 ? 32767 : v;
}

/* pdm+0x244 (mt6375 vbus) is stored in uV (e.g. 9075000); scale to mV so s16 never saturates. */
static inline int cpfix_hist_vbus_mv(int raw_uv)
{
	return raw_uv < 0 ? CPFIX_HIST_NA : cpfix_hist_s16(raw_uv / 1000);
}

/* next write slot and the count after appending one record to a ring of n */
static inline void cpfix_hist_advance(unsigned int *head, unsigned int *count, unsigned int n)
{
	*head = (*head + 1) % n;
	if (*count < n)
		(*count)++;
}

/* index of the i-th oldest record (0 = oldest) */
static inline unsigned int cpfix_hist_index(unsigned int head, unsigned int count, unsigned int n,
					    unsigned int i)
{
	return (head + n - count + i) % n;
}

#endif /* CPFIX_POLICY_H */
