// SPDX-License-Identifier: GPL-2.0
#include "check.h"
#include "cpfix_startup.h"
#include "cpfix_policy.h"

/* Measurements at 321687.993522 in klog_nofast.txt, lines 24547-24558. */
static struct cpfix_start_sample failing_start(void)
{
	struct cpfix_start_sample s = {
		.state = 1, .mode = 1, .pd_type = 4, .valid = CP_START_VALID,
		.converter = {0x10, 0x10}, .vbus = 7991, .cp_vbat = 3225,
		.bms_vbat = 3718, .request = 7816, .min_request = 3600,
		.max_request = 11000, .low_gap = 400, .high_gap = 600,
		.init_count = 1,
	};
	return s;
}

/* 2026-11-29, tests/fixtures/logs/event_a.txt: first PDM cycle after the TUNE request
 * that returned 12 (180.182202). The request stays the last accepted one, 9438 mV. */
static struct cpfix_start_sample event_a_after_sreset(void)
{
	struct cpfix_start_sample s = {
		.state = 3, .mode = 1, .pd_type = 4, .valid = CP_START_VALID,
		.converter = {0x04, 0x04}, .enabled = 3, .vbus = 8752, .cp_vbat = 4308,
		.bms_vbat = 4309, .request = 9438, .min_request = 3600,
		.max_request = 11000, .low_gap = 400, .high_gap = 600,
	};
	return s;
}

/* tests/fixtures/logs/event_c.txt, 26.309618: TUNE entered with neither pump switching
 * (total IBUS 55 mA, battery discharging at 699 mA). */
static struct cpfix_start_sample event_c_tune(void)
{
	struct cpfix_start_sample s = {
		.state = 3, .mode = 1, .pd_type = 4, .valid = CP_START_VALID,
		.converter = {0x10, 0x00}, .enabled = 3, .vbus = 8523, .cp_vbat = 3605,
		.bms_vbat = 3987, .request = 8320, .min_request = 3600,
		.max_request = 11000, .low_gap = 400, .high_gap = 600,
	};
	return s;
}

static void test_events_20261129(void)
{
	struct cpfix_start_sample s = event_a_after_sreset();
	int ret;

	s.request_failed = cpfix_start_pd_failed(4, 1);
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "Event A: tolerated soft reset is not a failed setpoint");
	EQ(cpfix_start_healthy(&s), 1, "Event A: still healthy switching");
	s.request_failed = cpfix_start_pd_failed(4, 0);
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "Event A without P11: the guard would recover");
	for (ret = -16; ret <= 25; ret++) {
		if (!ret || ret == 3)
			continue;
		s.request_failed = cpfix_start_pd_failed(ret, 0);
		EQ(cpfix_start_decide(&s), CP_START_RECOVER, "untolerated adapter result %d", ret);
	}
	s.request_failed = cpfix_start_pd_failed(3, 0);
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "REJECT (3) is non-fatal in TUNE");
	s.request_failed = cpfix_start_pd_failed(0, 0);
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "accepted request");
	/* Event A, 180.149652, before the request: the healthy baseline the guard must keep. */
	s = event_a_after_sreset();
	s.vbus = 8778; s.cp_vbat = 4335;
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "Event A healthy TUNE at 2.25 A");
	/* A tolerated soft reset must still not hide a hardware fault in the same sample. */
	s.request_failed = cpfix_start_pd_failed(4, 1);
	s.converter[1] = 0x10;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "ERRORHI after a tolerated soft reset");
	s.converter[1] = 0x00;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "lost switching after a tolerated soft reset");
	s.converter[1] = 0x04; s.pd_type = 0;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "PD type lost after a tolerated soft reset");
	/* Event C: 80 s of TUNE with no conversion while startup_guard was 0 at boot. */
	s = event_c_tune();
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "Event C: ERRORHI/no switching in TUNE");
	EQ(cpfix_start_healthy(&s), 0, "Event C is not healthy");
	/* Event B, 361.586343: INIT_VBUS after the hard reset, APDO_START returned -16. */
	s = failing_start();
	s.converter[0] = s.converter[1] = 0x20; s.vbus = 5227; s.cp_vbat = 3877;
	s.bms_vbat = 4083; s.request = 8266; s.init_count = 1;
	s.request_failed = cpfix_start_pd_failed(4, 0);
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "Event B: failed request in INIT_VBUS");
}

/* 2026-11-30 (0.2.35 log): TUNE at about 8.7 V / 2.26 A with both pumps 0x04. The
 * sample values other than the converter status are approximations of that log. */
static void test_events_20261130(void)
{
	struct cpfix_start_sample s = event_a_after_sreset();

	s.vbus = 8700; s.request = 9054;
	/* (A) ret 11 tolerated by P11b: S12 recorded 4, P11b cleared it */
	s.request_failed = cpfix_start_pd_failed(4, 1);
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "(A) tolerated sent soft reset is not a failed setpoint");
	s.request_failed = cpfix_start_pd_failed(4, 0);
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "(A) the same without P11b recovers");
	/* (B) the cycle whose pdm_check_condition skips the flag HOLD: the last request
	 * returned 0 and the contract is back, so the guard keeps TUNE */
	s.request_failed = cpfix_start_pd_failed(0, 0);
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "(B) guard keeps TUNE in the P11c cycle");
	EQ(cpfix_start_healthy(&s), 1, "(B) still healthy switching");
	/* P11c never hides a converter fault: the guard decides at S6, before the check */
	s.converter[0] = 0x10;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "(B) ERRORHI in the same cycle");
	s.converter[0] = 0x04; s.pd_type = 0;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "(B) PD not back: guard recovers");
}

/*
 * Event B with startup_guard=1 (or 0) and the PD recovery backstop running side by
 * side, 20 min from the TCPM hard reset at 359.598 s. PE not ready from 361.022 s;
 * the source answers again 30 s after the backstop's re-attach (the slow case; a
 * fresh attach usually has a contract within a few seconds).
 * The PDM retries INIT_VBUS once per cycle; the guard recovers each failed request
 * with its 2/5/15 s backoff, without the guard the vendor EXIT loop repeats every
 * 2.6 s with the pumps off. The two must not fight: the backstop acts only with
 * both pumps off, the guard's decision does not depend on the backstop, and after
 * PD is back the guard lets the startup continue.
 */
static void guard_backstop_run(int guard, unsigned int *hr_at, int *recoveries, int *after_ok)
{
	struct cpfix_pdr pdr = { 0 };
	struct cpfix_start_sample s;
	unsigned int t, t_lost = 361022, ready_at = 0, next_cycle = 360784, end = 359598 + 1200000;
	unsigned int req_t = 0;
	int failures = 0, failed = 0, enabled = 0, cycles_ready = 0, reattaches = 0, pe_ready;
	enum cpfix_start_action a;

	*hr_at = 0; *recoveries = 0; *after_ok = 1;
	for (t = 359600; t <= end; t += 100) {
		pe_ready = t < t_lost || (ready_at && t >= ready_at);
		if (t >= next_cycle) {			/* one PDM cycle */
			if (!guard) {
				enabled = 0;		/* vendor EXIT loop, pumps off */
				next_cycle = t + 2600;
			} else if (cycles_ready < 3) {	/* INIT_VBUS */
				s = failing_start();
				s.converter[0] = s.converter[1] = 0x20; s.vbus = 5227;
				s.request = 8266; s.request_failed = failed;
				a = cpfix_start_decide(&s);
				if (a == CP_START_RECOVER) {
					++*recoveries;
					next_cycle = t + cpfix_start_backoff_ms(&failures);
					if (ready_at && req_t >= ready_at)
						*after_ok = 0;	/* a request to a working source recovered */
				} else {
					next_cycle = t + 350;
				}
				failed = !pe_ready;	/* this cycle's request */
				req_t = t;
				cycles_ready = pe_ready ? cycles_ready + 1 : 0;
				enabled = 0;
			} else {			/* TUNE, both pumps switching */
				s = event_a_after_sreset();
				if (cpfix_start_decide(&s) != CP_START_KEEP)
					*after_ok = 0;
				enabled = 3;
				next_cycle = t + 1000;
			}
		}
		if (t % 2000 == 0 &&
		    cpfix_pdr_step(&pdr, 1, 1, cpfix_pdr_link(CPFIX_TYPEC_ATTACHED_SNK, pe_ready),
				   enabled == 0, t) == CP_PDR_REATTACH) {
			EQ(enabled, 0, "guard %d: re-attach only with both pumps off", guard);
			if (!reattaches++)
				*hr_at = t;
			ready_at = t + 30000;
			failed = 1;		/* the request during the re-attach fails */
		}
	}
	EQ(reattaches, 1, "guard %d: one re-attach in 20 min", guard);
	EQ(pdr.restored, 1, "guard %d: PE ready again", guard);
	EQ(failures <= CP_START_BACKOFF_STAGES, 1, "guard %d: backoff bounded", guard);
	if (guard)
		EQ(enabled, 3, "guard 1: charge pump running again after recovery");
	/* a later soft reset during TUNE: PE not ready for 4 s, pumps on: no re-attach */
	for (t = end; t < end + 4000; t += 2000)
		EQ(cpfix_pdr_step(&pdr, 1, 1, CP_PDR_LOST, enabled == 0, t), CP_PDR_NONE,
		   "guard %d: soft reset in TUNE is P11's, not the backstop's", guard);
}

static void test_guard_backstop(void)
{
	unsigned int hr1, hr0;
	int rec1, rec0, ok1, ok0;

	guard_backstop_run(1, &hr1, &rec1, &ok1);
	guard_backstop_run(0, &hr0, &rec0, &ok0);
	EQ(hr1 >= 361022 + CPFIX_PDR_LOST_MS && hr1 <= 361022 + CPFIX_PDR_LOST_MS + 4000, 1,
	   "backstop 10-14 s after TYPEC_ONLY (%u)", hr1);
	EQ(hr1, hr0, "the guard does not delay or advance the backstop");
	LE(1, rec1, "the guard recovered the failed INIT_VBUS requests");
	EQ(rec0, 0, "no guard, no recoveries");
	EQ(ok1, 1, "after PD is back the guard neither recovers nor stops TUNE");
}

int main(void)
{
	struct cpfix_start_sample s = failing_start();
	unsigned int bit;
	int failures = 0, i, low, base;
	EQ(cpfix_start_decide(&s), CP_START_DOWN, "hardware ERRORHI overrides stale BMS window");
	s.state = 2; s.enabled = 3; s.cp_vbat = 3182;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "321688.338: enabled but not switching");
	s.state = 3; s.vbus = 10965; s.request = 10796;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "321767: never continue the unloaded ramp");
	s.converter[0] = s.converter[1] = 0x18;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "soft-start timeout");
	/* Positive control: the later startup at 321770.088 really switches. */
	s.converter[0] = s.converter[1] = 0x04;
	s.cp_vbat = 3563; s.bms_vbat = 3573; s.vbus = 7698;
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "working pump allowed to regulate");
	EQ(cpfix_start_healthy(&s), 1, "confirmed switching can reset the recovery budget");
	s.bypass = 1;
	EQ(cpfix_start_healthy(&s), 0, "unsupported bypass is not healthy 2:1 evidence");
	s.bypass = 0;
	/* A high source request can be valid when the cable carries current. */
	s.request = 10800; s.vbus = 8500; s.cp_vbat = 4000;
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "no universal 2VBAT+600 request cap");
	for (bit = 1; bit <= 32; bit <<= 1) {
		s.valid = CP_START_VALID & ~bit;
		EQ(cpfix_start_decide(&s), CP_START_RECOVER, "read failure bit %u", bit);
		EQ(cpfix_start_healthy(&s), 0, "read failure cannot reset the recovery budget %u", bit);
	}
	s.valid = CP_START_VALID; s.request_failed = 1;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "failed PD request must exit regulation");
	s.request_failed = 0; s.pd_type = 0;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "PD reset");
	s.pd_type = 4; s.converter[1] = 0; s.enabled = 3; s.total_ibus = 800; s.cp_vbat = 3800;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "enabled slave stopped switching recovers");
	s.enabled = 1;
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "slave disabled keeps TUNE while master switches");
	s.total_ibus = CP_START_SINGLE_MASTER_MAX_MA + 100;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "single-master above IBUS ceiling recovers to re-enable slave");
	s.total_ibus = 800; s.cp_vbat = CP_START_SINGLE_MASTER_MAX_VBAT + 10;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "single-master near CV/OVP ceiling recovers");
	s.cp_vbat = 3800; s.converter[1] = 0x10;
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "idle slave window flag does not kill active master");
	s.converter[1] = 0x01;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "slave hardware fault (CP_SC_FAULT) still exits");
	s.converter[1] = 0; s.converter[0] = 0;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "master stopped switching exits");
	s.converter[0] = 0x04; s.enabled = 1; s.state = 2; s.enable_count = 4;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "ENABLE_CP with slave still off recovers via HOLD (never terminal EXIT)");
	s.state = 3; s.enabled = 3;
	/* P17 pure guard tests */
	EQ(cpfix_p17_allow_single_master(1, 0, 1, 1, 0, 0x04, 0x00, 800, 3800), 1, "P17 allows master-only when slave off");
	EQ(cpfix_p17_allow_single_master(1, 0, 1, 0, 0, 0x04, 0x00, 800, 3800), 0, "P17 refuses non-2:1 mode");
	EQ(cpfix_p17_allow_single_master(1, 0, 1, 1, 1, 0x04, 0x00, 800, 3800), 0, "P17 refuses bypass mode");
	EQ(cpfix_p17_allow_single_master(1, 0, 1, 1, 0, 0x04, 0x00, 2600, 3800), 0, "P17 refuses high IBUS");
	EQ(cpfix_p17_allow_single_master(1, 0, 1, 1, 0, 0x04, 0x00, 800, 4400), 0, "P17 refuses high VBAT");
	EQ(cpfix_p17_allow_single_master(1, 0, 1, 1, 0, 0x04, 0x01, 800, 3800), 0, "P17 refuses when slave has hardware fault");
	EQ(cpfix_p17_allow_single_master(1, 0, 1, 1, 0, 0x00, 0x00, 800, 3800), 0, "P17 refuses when master not switching");
	EQ(cpfix_p17_allow_single_master(1, 0, 0, 1, 0, 0x04, 0x00, 800, 3800), 0, "P17 refuses on stale sample");
	EQ(cpfix_p17_allow_single_master(0, 0, 1, 1, 0, 0x04, 0x00, 800, 3800), 0, "P17 disabled when off");
	/* REJECT (3) and INIT_VBUS transient failure streak tests */
	EQ(cpfix_start_pd_failed(3, 0), 0, "REJECT (3) is non-fatal");
	EQ(cpfix_start_pd_failed(4, 0), 1, "untolerated soft-reset (4) fails");
	{
		int streak = 0;
		EQ(cpfix_start_pd_fail_next(1, 4, 17, 0, &streak), 0, "INIT_VBUS 1st transient PEBusy retries");
		EQ(cpfix_start_pd_fail_next(1, 3, 0, 0, &streak), 0, "REJECT resets INIT_VBUS error streak");
		EQ(streak, 0, "streak cleared on REJECT");
		EQ(cpfix_start_pd_fail_next(1, 4, 17, 0, &streak), 0, "INIT_VBUS 1st PEBusy again");
		EQ(cpfix_start_pd_fail_next(1, 4, 17, 0, &streak), 1, "INIT_VBUS 2nd consecutive transient recovers");
		streak = 0;
		EQ(cpfix_start_pd_fail_next(1, 4, -16, 0, &streak), 1, "INIT_VBUS fatal -16 fails immediately on 1st attempt");
		streak = 0;
		EQ(cpfix_start_pd_fail_next(1, 4, 25, 0, &streak), 1, "INIT_VBUS fatal 25 BKTOUT fails immediately on 1st attempt");
		EQ(cpfix_start_pd_fail_next(3, 4, 17, 0, &streak), 1, "TUNE fatal error still recovers");
		EQ(cpfix_start_pd_fail_next(3, 3, 0, 0, &streak), 0, "TUNE REJECT does not recover");
	}
	/* INIT_VBUS startup current cap (S7 + P18) */
	EQ(cpfix_sl_start_ma(1, 4500), CPFIX_SL_START_MA, "INIT_VBUS caps 4500 mA to 2000 mA");
	EQ(cpfix_sl_start_ma(1, 1500), 1500, "INIT_VBUS never raises below 2000 mA");
	EQ(cpfix_sl_start_ma(0, 4500), 4500, "INIT_VBUS cap off leaves 4500 mA");
	s.state = 2; s.converter[0] = 0; s.enable_count = 1;
	EQ(cpfix_start_decide(&s), CP_START_WAIT, "pending startup cannot enter TUNE");
	s.enable_count = 4;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "pending startup has a deadline");
	s = failing_start(); s.converter[1] = 0x20;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "contradictory input-window states");
	s = failing_start(); s.converter[0] = s.converter[1] = 0;
	s.vbus = 7000; s.request = 6900;
	EQ(cpfix_start_decide(&s), CP_START_READY, "fresh CP window allows startup");
	s.cp_vbat = 0;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "invalid ADC");
	s = failing_start(); s.request = 3600;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "do not request below lower bound");
	s = failing_start(); s.converter[0] = s.converter[1] = 0x20; s.request = 11000;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "do not request above APDO maximum");
	s = failing_start(); s.init_count = 39;
	EQ(cpfix_start_decide(&s), CP_START_RECOVER, "bounded voltage search");
	s = failing_start(); s.mode = 2;
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "bypass is outside this verified repair");
	s.mode = 0;
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "4:1 is outside this verified repair");
	s.mode = 1; s.state = 4;
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "never interfere with vendor EXIT");
	s = failing_start(); s.bypass = 1;
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "pending bypass transition is not a 2:1 startup");
	s = failing_start(); s.init_count = 0; s.cp_vbat = 3642;
	EQ(cpfix_start_decide(&s), CP_START_FIRST, "first request uses a valid fresh sample");
	EQ(cpfix_start_first_mv(&s), 7684, "entry setpoint from pump-side VBAT");
	s.max_request = 7600;
	EQ(cpfix_start_first_mv(&s), 7600, "entry obeys source maximum");
	s.cp_vbat = 1400;
	EQ(cpfix_start_first_mv(&s), 3600, "entry obeys vendor lower bound");
	EQ(cpfix_start_backoff_ms(&failures), 2000, "first failure retries after restoring buck");
	EQ(cpfix_start_backoff_ms(&failures), 5000, "repeated failure increases delay");
	for (i = 0; i < 100; i++)
		EQ(cpfix_start_backoff_ms(&failures), 15000, "persistent fault waits, not permanent lockout %d", i);
	EQ(failures, 3, "backoff stage saturates");
	failures = 0;
	EQ(cpfix_start_backoff_ms(&failures), 2000, "new session starts with its own retry budget");
	/* Coarse offline plant: source follows request with a 175mV offset,
	 * hardware window is 400..600mV above 2*CP_VBAT. This is a convergence
	 * check, not a claim to model the SC8551 analogue thresholds or the battery. */
	s = failing_start();
	for (i = 0; i < 40; i++) {
		enum cpfix_start_action a;
		s.vbus = s.request + 175;
		s.converter[0] = s.converter[1] = s.vbus >= 2*s.cp_vbat+600 ? 0x10 :
			s.vbus <= 2*s.cp_vbat+400 ? 0x20 : 0;
		a = cpfix_start_decide(&s);
		if (a == CP_START_READY)
			break;
		EQ(a, CP_START_DOWN, "initial ERRORHI moves toward the startup window");
		s.request -= 40;
		s.init_count++;
	}
	LE(i, 38, "startup reaches a valid window before vendor timeout");
	s.state = 2; s.enabled = 3; s.converter[0] = s.converter[1] = 0x04;
	EQ(cpfix_start_decide(&s), CP_START_KEEP, "converged startup can enter regulation");
	for (i = CP_START_UP; i <= CP_START_READY; i++) {
		low = 7836; base = 7436;
		cpfix_start_window_operands(i, 7991, 600, &low, &base);
		/* The actual ELF checks VBUS<=low, then VBUS>=base+high_gap. */
		EQ(7991 <= low ? CP_START_UP : 7991 >= base+600 ? CP_START_DOWN : CP_START_READY,
		   i, "comparison operands reach the intended vendor branch %d", i);
	}
	test_events_20261129();
	test_events_20261130();
	test_guard_backstop();
	return check_report();
}
