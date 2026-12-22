// SPDX-License-Identifier: GPL-2.0
/* Host unit test for kernel/cpfix_policy.h: cc -std=c11 -Wall -Werror -I kernel -I tests tests/policy_test.c */
#include "check.h"
#include "cpfix_policy.h"

struct param {
	const char *name;
	int def, min, max, zero_ok;
};

static const struct param params[] = {
#define X(name, def, min, max, zero_ok) { #name, def, min, max, zero_ok },
	CPFIX_PARAMS(X)
#undef X
};

static void test_param_table(void)
{
	/* Ranges and defaults from PLAN §2.3, P7 v3, P8 and P10. */
	static const struct param want[] = {
		{ "enable", 1, 0, 1, 0 },
		{ "startup_guard", 1, 0, 1, 0 },	/* boot default after 2026-11-29 Event C */
		{ "entry_vbat_margin_mv", 90, 0, 250, 0 },
		{ "entry_high_soc", 0, 50, 95, 1 },
		{ "fast_ramp", 1, 0, 1, 0 },
		{ "taper_reduce_ma", 500, 100, 1500, 0 },
		{ "ffc_any_pps", 1, 0, 1, 0 },
		{ "thermal_override", 1, 0, 1, 0 },
		{ "thermal_override_ma", 12400, 2000, 12400, 0 },
		{ "batt_temp_hi", 420, 300, 460, 0 },
		{ "batt_temp_lo", 410, 300, 460, 0 },
		{ "fcc_cap_ma", 0, 500, 12400, 1 },
		{ "clamp_headroom_mv", 400, 0, 800, 0 },
		{ "fv_drop_max_mv", 0, 0, 100, 0 },
		{ "fv_ceiling_mv", 4440, 4000, 4440, 0 },
		{ "cv_hold_mv", 20, 5, 50, 0 },
		{ "hvchg_icl_ma", 2000, 500, 2000, 0 },
		{ "sreset_limit", 3, 2, 10, 1 },
		{ "pd_recovery", 0, 0, 1, 0 },		/* manual opt-in only; off by default */
		{ "source_limit", 1, 0, 1, 0 },		/* P12, off-switch */
		{ "tcpc_rx_fast", 1, 0, 1, 0 },		/* R1-R4, off-switch */
	};
	unsigned int i, j, n = sizeof(params) / sizeof(params[0]);

	EQ(n, sizeof(want) / sizeof(want[0]), "parameter count");
	for (i = 0; i < sizeof(want) / sizeof(want[0]); i++) {
		const struct param *p = 0;

		for (j = 0; j < n; j++)
			if (cpfix_streq(params[j].name, want[i].name))
				p = &params[j];
		EQ(p != 0, 1, "%s present", want[i].name);
		if (!p)
			continue;
		EQ(p->def, want[i].def, "%s default", p->name);
		EQ(p->min, want[i].min, "%s min", p->name);
		EQ(p->max, want[i].max, "%s max", p->name);
		EQ(p->zero_ok, want[i].zero_ok, "%s zero_ok", p->name);
		/* the default must survive its own clamp */
		EQ(cpfix_clamp_param(p->def, p->min, p->max, p->zero_ok), p->def, "%s default clamp", p->name);
	}
}

static void test_clamp_boundaries(void)
{
	unsigned int i;

	for (i = 0; i < sizeof(params) / sizeof(params[0]); i++) {
		const struct param *p = &params[i];
		int lo = p->zero_ok ? 0 : p->min;

		EQ(cpfix_clamp_param(-1, p->min, p->max, p->zero_ok), lo, "%s -1", p->name);
		EQ(cpfix_clamp_param(0, p->min, p->max, p->zero_ok), lo, "%s 0", p->name);
		EQ(cpfix_clamp_param(p->min, p->min, p->max, p->zero_ok), p->min, "%s min", p->name);
		EQ(cpfix_clamp_param(p->max, p->min, p->max, p->zero_ok), p->max, "%s max", p->name);
		EQ(cpfix_clamp_param(p->max + 1, p->min, p->max, p->zero_ok), p->max, "%s max+1", p->name);
		if (p->min > 1)
			EQ(cpfix_clamp_param(p->min - 1, p->min, p->max, p->zero_ok), p->min, "%s min-1", p->name);
	}
	/* spot checks with literal values */
	EQ(cpfix_clamp_param(-1, 500, 12400, 1), 0, "fcc_cap -1");
	EQ(cpfix_clamp_param(1, 500, 12400, 1), 500, "fcc_cap 1");
	EQ(cpfix_clamp_param(12401, 500, 12400, 1), 12400, "fcc_cap 12401");
	EQ(cpfix_clamp_param(251, 0, 250, 0), 250, "margin 251");
	EQ(cpfix_clamp_param(49, 50, 95, 1), 50, "high_soc 49");
	EQ(cpfix_clamp_param(96, 50, 95, 1), 95, "high_soc 96");
	EQ(cpfix_clamp_param(-1, 0, 800, 0), 0, "headroom -1");
	EQ(cpfix_clamp_param(801, 0, 800, 0), 800, "headroom 801");
	EQ(cpfix_clamp_param(-1, 0, 100, 0), 0, "fv_drop -1");
	EQ(cpfix_clamp_param(101, 0, 100, 0), 100, "fv_drop 101");
	EQ(cpfix_clamp_param(3999, 4000, 4440, 0), 4000, "fv_ceiling 3999");
	EQ(cpfix_clamp_param(4441, 4000, 4440, 0), 4440, "fv_ceiling 4441");
	EQ(cpfix_clamp_param(4500, 4000, 4440, 0), 4440, "fv_ceiling never above DT fv");
	EQ(cpfix_clamp_param(499, 500, 2000, 0), 500, "hvchg_icl 499");
	EQ(cpfix_clamp_param(2001, 500, 2000, 0), 2000, "hvchg_icl 2001");
}

static void test_high_soc(void)
{
	EQ(cpfix_high_soc(0, 88), 88, "0 -> DT");
	EQ(cpfix_high_soc(70, 88), 70, "param wins");
	EQ(cpfix_high_soc(95, 88), 95, "param above DT");
}

static void test_hysteresis(void)
{
	/* First sample must seed an inactive state from the upper threshold. */
	EQ(cpfix_thermal_initial(401, 420), 1, "first sample below hi enables");
	EQ(cpfix_thermal_initial(419, 420), 1, "first sample in band enables");
	EQ(cpfix_thermal_initial(420, 420), 0, "first sample at hi disables");
	EQ(cpfix_thermal_initial(450, 420), 0, "first sample above hi disables");
	/* 419 -> 420 -> 410 -> 400 -> 399 with hi 420 / lo 400, starting active */
	static const int temps[] = { 419, 420, 410, 400, 399 };
	static const int want[] = { 1, 0, 0, 1, 1 };
	int i, a = 1;

	for (i = 0; i < 5; i++) {
		a = cpfix_thermal_next(a, temps[i], 420, 400);
		EQ(a, want[i], "step %d temp %d", i, temps[i]);
	}
	/* starting inactive inside the band stays inactive until lo */
	EQ(cpfix_thermal_next(0, 410, 420, 400), 0, "inactive in band");
	EQ(cpfix_thermal_next(0, 300, 420, 400), 1, "cool turns on");
	/* lo is kept at least 10 below hi: hi 420, lo 415 acts as lo 410 */
	EQ(cpfix_band_lo(420, 415), 410, "lo pulled below hi-10");
	EQ(cpfix_band_lo(420, 400), 400, "lo kept");
	EQ(cpfix_thermal_next(0, 412, 420, 415), 0, "412 above effective lo 410");
	EQ(cpfix_thermal_next(0, 410, 420, 415), 1, "410 at effective lo");
	EQ(cpfix_thermal_next(1, 460, 460, 300), 0, "max hi");
}

static void test_staleness(void)
{
	EQ(cpfix_temp_fresh(1, 9900), 1, "9.9 s fresh");
	EQ(cpfix_temp_fresh(1, 10000), 1, "10.0 s fresh");
	EQ(cpfix_temp_fresh(1, 10100), 0, "10.1 s stale");
	EQ(cpfix_temp_fresh(0, 0), 0, "never read");
	EQ(cpfix_thermal_effective(1, 1), 1, "active and fresh");
	EQ(cpfix_thermal_effective(1, 0), 0, "stale cache counts as hot");
	EQ(cpfix_thermal_effective(0, 1), 0, "inactive");
}

static void test_vote_rewrite(void)
{
	const int ov = 12400;

	/* the only case that changes */
	EQ(cpfix_vote_value(1, "THERMAL_VOTER", 1, 3000, 1, 1, ov), 12400, "thermal fcc vote raised");
	/* raise only, never lower */
	EQ(cpfix_vote_value(1, "THERMAL_VOTER", 1, 3000, 1, 1, 2000), 3000, "override below vote");
	/* any missing condition leaves the value alone */
	EQ(cpfix_vote_value(0, "THERMAL_VOTER", 1, 3000, 1, 1, ov), 3000, "not fcc votable");
	EQ(cpfix_vote_value(1, "STEP_CHARGE_VOTER", 1, 3000, 1, 1, ov), 3000, "other client");
	EQ(cpfix_vote_value(1, "THERMAL_VOTER_X", 1, 3000, 1, 1, ov), 3000, "prefix client");
	EQ(cpfix_vote_value(1, "THERMAL_VOTE", 1, 3000, 1, 1, ov), 3000, "short client");
	EQ(cpfix_vote_value(1, 0, 1, 3000, 1, 1, ov), 3000, "null client");
	EQ(cpfix_vote_value(1, "THERMAL_VOTER", 0, 3000, 1, 1, ov), 3000, "vote disabled");
	EQ(cpfix_vote_value(1, "THERMAL_VOTER", 1, 3000, 0, 1, ov), 3000, "override off");
	EQ(cpfix_vote_value(1, "THERMAL_VOTER", 1, 3000, 1, 0, ov), 3000, "battery hot");
}

static void test_fcc_cap(void)
{
	int en = -1, val = -1;

	EQ(cpfix_cap_decide(1, 0, 0, &en, &val), 0, "0 with nothing voted: no vote");
	EQ(cpfix_cap_decide(1, 500, 0, &en, &val), 1, "500 votes");
	EQ(en, 1, "500 enabled");
	EQ(val, 500, "500 value");
	EQ(cpfix_cap_decide(1, 500, 500, &en, &val), 0, "unchanged: no vote");
	en = val = -1;
	EQ(cpfix_cap_decide(1, 0, 500, &en, &val), 1, "0 after 500 revokes");
	EQ(en, 0, "revoke disabled");
	EQ(val, 0, "revoke value");
	EQ(cpfix_cap_decide(1, 499, 0, &en, &val), 1, "499 votes");
	EQ(val, 500, "499 clamps to 500");
	EQ(cpfix_cap_decide(1, 20000, 0, &en, &val), 1, "20000 votes");
	EQ(val, 12400, "20000 clamps to 12400");
	en = val = -1;
	EQ(cpfix_cap_decide(0, 3000, 3000, &en, &val), 1, "enable=0 revokes");
	EQ(en, 0, "enable=0 disabled");
	EQ(cpfix_cap_decide(0, 3000, 0, &en, &val), 0, "enable=0 nothing voted");
}

static void test_fv(void)
{
	/* P8: diff_fv_val 100 limited to fv_drop_max_mv */
	EQ(cpfix_fv_drop(100, 0), 0, "drop removed");
	EQ(cpfix_fv_drop(100, 50), 50, "drop limited");
	EQ(cpfix_fv_drop(30, 50), 30, "smaller drop kept");
	EQ(cpfix_fv_drop(100, 100), 100, "max = stock");
	EQ(cpfix_fv_drop(0, 0), 0, "no drop");
	/* P6 on CHARGER_FV */
	EQ(cpfix_fv_vote_value(1, 1, 4450, 1, 4440), 4440, "JEITA 4450 capped");
	EQ(cpfix_fv_vote_value(1, 1, 4470, 1, 4440), 4440, "FFC 4440+30 compensation capped");
	EQ(cpfix_fv_vote_value(1, 1, 4340, 1, 4440), 4340, "lower vote untouched");
	EQ(cpfix_fv_vote_value(1, 1, 4440, 1, 4440), 4440, "equal");
	EQ(cpfix_fv_vote_value(1, 1, 4450, 1, 4000), 4000, "min ceiling");
	EQ(cpfix_fv_vote_value(0, 1, 4450, 1, 4440), 4450, "not the fv votable");
	EQ(cpfix_fv_vote_value(1, 0, 4450, 1, 4440), 4450, "disabled vote");
	EQ(cpfix_fv_vote_value(1, 1, 4450, 0, 4440), 4450, "cpfix off");
}

static void test_clamp_r(void)
{
	/* P7 v3: r = 350 + headroom * 1000 / max(ibus, 50), within 350..40000 */
	EQ(cpfix_clamp_r(1000, 400), 750, "1 A, 400 mV");
	EQ(cpfix_clamp_r(2400, 400), 516, "2.4 A: 350 + 166");
	EQ(cpfix_clamp_r(1800, 0), 350, "headroom 0 = stock");
	EQ(cpfix_clamp_r(0, 400), 8350, "ibus 0 counts as 50 mA");
	EQ(cpfix_clamp_r(49, 400), 8350, "49 mA counts as 50 mA");
	EQ(cpfix_clamp_r(-300, 400), 8350, "negative ibus counts as 50 mA");
	EQ(cpfix_clamp_r(50, 800), 16350, "max headroom at 50 mA");
	EQ(cpfix_clamp_r(10, 2000), 40000, "capped at 40000");
	EQ(cpfix_clamp_r(6200, 800), 479, "6.2 A");
	/* the vendor's 32-bit product ibus * r stays below 2^31 */
	EQ(6200LL * cpfix_clamp_r(6200, 800) < 2147483648LL, 1, "product at 6.2 A");
	EQ(50LL * cpfix_clamp_r(50, 800) < 2147483648LL, 1, "product at 50 mA");
	/* bound = vbus + ibus * r / 1000 lands within a few mV of vbus + 0.35 ibus + headroom */
	EQ(1000 * cpfix_clamp_r(1000, 400) / 1000, 350 + 400, "bound offset at 1 A");
	EQ(2400 * cpfix_clamp_r(2400, 400) / 1000, 840 + 398, "bound offset at 2.4 A (floor)");
}

static void test_hvchg_icl(void)
{
	/* P10: x9 of do_algorithm's HVCHG branch in uA, stock 1600000 */
	EQ(cpfix_hvchg_icl_ua(2000), 2000000, "default 2 A");
	EQ(cpfix_hvchg_icl_ua(1600), 1600000, "1600 = stock");
	EQ(cpfix_hvchg_icl_ua(500), 500000, "min");
	EQ(cpfix_hvchg_icl_ua(1700), 1700000, "in range");
	/* never outside 500..2000 mA, whatever the variable holds */
	EQ(cpfix_hvchg_icl_ua(2001), 2000000, "above max");
	EQ(cpfix_hvchg_icl_ua(100000), 2000000, "far above max");
	EQ(cpfix_hvchg_icl_ua(499), 500000, "below min");
	EQ(cpfix_hvchg_icl_ua(0), 500000, "0");
	EQ(cpfix_hvchg_icl_ua(-1), 500000, "negative");
}

/*
 * P11 with the two device events of 2026-11-29 (tests/fixtures/logs/event_a.txt,
 * event_b.txt): both TUNE requests returned raw code 12 after "tcpc received soft
 * reset"; mtk_pd_adapter folded it into MTK_ADAPTER_ERROR (4).
 */
static void test_sreset(void)
{
	struct cpfix_pd_capture a = { 1, CPFIX_PD_APDO, 9458, 4500, 12 };	/* 180.165256 */
	struct cpfix_pd_capture b = { 1, CPFIX_PD_APDO, 10085, 4500, 12 };	/* 359.213598 */
	struct cpfix_pd_capture c;
	struct cpfix_sreset_hist h = { { 0 }, 0 };
	static const int other[] = { 0, 10, 13, 14, 17, 21, 22, 25, -4, -16 };
	unsigned int i, t0 = 180165, t1 = 359213;

	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9458, 4500, &h, t0), 1, "Event A: soft reset kept in TUNE");
	EQ(h.n, 1, "Event A recorded");
	EQ(cpfix_p11_tolerate(1, 3, 4, &b, 10085, 4500, &h, t1), 1, "Event B, 179 s later: new window");
	/* the budget: a third soft reset within 120 s falls through to the vendor exit */
	h.n = 0;
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9458, 4500, &h, 1000), 1, "1st in window");
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9458, 4500, &h, 30000), 1, "2nd in window");
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9458, 4500, &h, 60000), 0, "3rd in window exits");
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9458, 4500, &h, 90000), 0, "4th in window exits");
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9458, 4500, &h, 300000), 1, "window passed");
	h.n = 0;
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9458, 4500, &h, 1000), 1, "1st");
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9458, 4500, &h, 1000 + CPFIX_SRESET_WINDOW_MS), 1,
	   "exactly one window later the first no longer counts");
	h.n = 0;
	EQ(cpfix_p11_tolerate(1, 2, 4, &a, 9458, 4500, &h, 1000), 1, "limit 2: 1st");
	EQ(cpfix_p11_tolerate(1, 2, 4, &a, 9458, 4500, &h, 2000), 0, "limit 2: 2nd exits");
	/* jiffies_to_msecs wraps: differences stay correct across the wrap */
	h.n = 0;
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9458, 4500, &h, 0xffffff00U), 1, "before wrap");
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9458, 4500, &h, 0x100U), 1, "after wrap");
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9458, 4500, &h, 0x200U), 0, "third across the wrap");
	/* history is bounded at the largest limit */
	h.n = 0;
	for (i = 0; i < 25; i++)
		cpfix_p11_tolerate(1, 10, 4, &a, 9458, 4500, &h, i * 1000);
	EQ(h.n, CPFIX_SRESET_HIST, "history bounded");
	EQ(h.t[CPFIX_SRESET_HIST - 1], 24000, "newest kept");
	EQ(cpfix_p11_tolerate(1, 10, 4, &a, 9458, 4500, &h, 25000), 0, "10 in window with limit 10");

	/* negative controls: everything else keeps the vendor exit and is not recorded */
	h.n = 0;
	EQ(cpfix_p11_tolerate(0, 3, 4, &a, 9458, 4500, &h, 1000), 0, "enable=0");
	EQ(cpfix_p11_tolerate(1, 0, 4, &a, 9458, 4500, &h, 1000), 0, "sreset_limit=0 is off");
	EQ(cpfix_p11_tolerate(1, 3, 3, &a, 9458, 4500, &h, 1000), 0, "REJECT already stays in TUNE");
	EQ(cpfix_p11_tolerate(1, 3, 5, &a, 9458, 4500, &h, 1000), 0, "ADJUST");
	EQ(cpfix_p11_tolerate(1, 3, 0, &a, 9458, 4500, &h, 1000), 0, "success");
	EQ(cpfix_p11_tolerate(1, 3, -1, &a, 9458, 4500, &h, 1000), 0, "adapter early return");
	for (i = 0; i < sizeof(other) / sizeof(other[0]); i++) {
		c = a;
		c.code = other[i];
		EQ(cpfix_p11_tolerate(1, 3, 4, &c, 9458, 4500, &h, 1000), 0, "raw code %d", other[i]);
	}
	c = a; c.valid = 0;
	EQ(cpfix_p11_tolerate(1, 3, 4, &c, 9458, 4500, &h, 1000), 0, "no capture from this task");
	c = a; c.type = 0;
	EQ(cpfix_p11_tolerate(1, 3, 4, &c, 9458, 4500, &h, 1000), 0, "APDO_START, not a TUNE request");
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9438, 4500, &h, 1000), 0, "capture of another voltage");
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9458, 4050, &h, 1000), 0, "capture of another current");
	EQ(h.n, 0, "negative controls recorded nothing");
}

/*
 * 2026-11-30 device log (0.2.35, same 20 W PPS charger, about 2.26 A / 8.7 V, both
 * pumps 0x04). (A) 42685.6 s and 42742.5 s: "[pd_set_cap_xm] type:3 mV:9074 mA:4500
 * ret:11" (the phone sent Soft_Reset), contract back 45 ms later. (B) request ret 0 at
 * 42840.239, "tcpc received soft reset." 42840.852, contract back 42840.885, then
 * 42841.4928 "PDM_SM_HOLD state = 3, pd_soft_reset=1" -> TUNE->EXIT. (C) 42612.09:
 * received soft reset, Hard Reset 7 ms later, TYPEC_ONLY until replug.
 */
static void test_sreset_20261130(void)
{
	struct cpfix_pd_capture a = { 1, CPFIX_PD_APDO, 9074, 4500, CPFIX_DPM_RET_DROP_SENT_SRESET };
	struct cpfix_pd_capture c;
	struct cpfix_sreset_hist h = { { 0 }, 0 };
	int ready = cpfix_pe_contract(CPFIX_TYPEC_ATTACHED_SNK, 1, CPFIX_PE_SNK_READY);
	static const int states[] = { 0, 1, 2, 4, 5 }, types[] = { 0, 1, 2, 3, 5 };
	unsigned int i;

	EQ(ready, 1, "attached sink, PE ready, SNK_READY");
	/* (A) both sent soft resets kept in TUNE, 57 s apart */
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9074, 4500, &h, 42685600), 1, "(A) 1st ret 11 kept in TUNE");
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9074, 4500, &h, 42742500), 1, "(A) 2nd ret 11 kept in TUNE");
	/* (B) 99 s after the 2nd: the 1st has left the window, so this is the 2nd of 3 */
	EQ(cpfix_p11c_tolerate(1, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, ready, 0, &h, 42841493), 1,
	   "(B) flag HOLD skipped with the contract back");
	EQ(h.n, 3, "(B) recorded in the shared budget");
	/* one more within 120 s of the last two: the vendor HOLD -> EXIT */
	EQ(cpfix_p11c_tolerate(1, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, ready, 0, &h, 42850000), 0,
	   "3rd soft reset in 120 s goes to the vendor");
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9074, 4500, &h, 42860000), 0, "and so does a ret 11 after it");

	/* shared budget: P11b and P11c count together; a linked HOLD is not counted twice */
	h.n = 0;
	c = a; c.code = CPFIX_DPM_RET_DROP_RECV_SRESET;
	EQ(cpfix_p11_tolerate(1, 3, 4, &c, 9074, 4500, &h, 1000), 1, "P11b ret 12");
	EQ(cpfix_p11c_tolerate(1, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, ready, 1, &h, 1600), 1,
	   "the flag HOLD of the same soft reset");
	EQ(h.n, 1, "linked HOLD not counted");
	EQ(cpfix_p11c_tolerate(1, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, ready, 0, &h, 30000), 1,
	   "a new asynchronous soft reset: 2nd");
	EQ(cpfix_p11c_tolerate(1, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, ready, 0, &h, 60000), 0,
	   "3rd in window: vendor");
	EQ(cpfix_p11c_tolerate(1, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, ready, 1, &h, 60500), 1,
	   "linked (clear pending) still skipped: the counted one is in force");
	h.n = 0;
	EQ(cpfix_p11c_tolerate(1, 2, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, ready, 0, &h, 1000), 1, "limit 2: 1st");
	EQ(cpfix_p11c_tolerate(1, 2, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, ready, 0, &h, 2000), 0, "limit 2: 2nd");

	/* (C) soft reset then hard reset: at the next cycle the PE is not in SNK_READY */
	EQ(cpfix_pe_contract(CPFIX_TYPEC_ATTACHED_SNK, 0, 35), 0, "(C) SNK_HRESET, PE not ready");
	EQ(cpfix_pe_contract(CPFIX_TYPEC_ATTACHED_SNK, 0, 148), 0, "(C) TYPEC_ONLY, IDLE1");
	EQ(cpfix_pe_contract(CPFIX_TYPEC_ATTACHED_SNK, 1, 30), 0, "pe_ready left set, PE in SNK_WAIT_CAP");
	EQ(cpfix_pe_contract(CPFIX_TYPEC_ATTACHED_SNK, 1, 33), 0, "SNK_TRANS_SINK, not ready yet");
	EQ(cpfix_pe_contract(0, 1, CPFIX_PE_SNK_READY), 0, "unattached");
	EQ(cpfix_pe_contract(2, 1, CPFIX_PE_SNK_READY), 0, "attached as source");

	/* negative controls: vendor HOLD, nothing recorded */
	h.n = 0;
	EQ(cpfix_p11c_tolerate(0, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, ready, 0, &h, 1000), 0, "enable=0");
	EQ(cpfix_p11c_tolerate(1, 0, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, ready, 0, &h, 1000), 0, "sreset_limit=0");
	EQ(cpfix_p11c_tolerate(1, 0, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, ready, 1, &h, 1000), 0,
	   "sreset_limit=0 even when linked");
	EQ(cpfix_p11c_tolerate(1, 3, 0, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, ready, 0, &h, 1000), 0, "flag clear");
	EQ(cpfix_p11c_tolerate(1, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, 0, 0, &h, 1000), 0, "PE not ready");
	EQ(cpfix_p11c_tolerate(1, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, 0, 1, &h, 1000), 0,
	   "PE not ready even when linked");
	for (i = 0; i < sizeof(states) / sizeof(states[0]); i++)
		EQ(cpfix_p11c_tolerate(1, 3, 1, states[i], CPFIX_PDM_PD_APDO, ready, 0, &h, 1000), 0,
		   "PDM state %d is not TUNE", states[i]);
	for (i = 0; i < sizeof(types) / sizeof(types[0]); i++)
		EQ(cpfix_p11c_tolerate(1, 3, 1, CPFIX_PDM_TUNE, types[i], ready, 0, &h, 1000), 0,
		   "pd_type %d is not APDO", types[i]);
	c = a; c.type = 0;
	EQ(cpfix_p11_tolerate(1, 3, 4, &c, 9074, 4500, &h, 1000), 0, "ret 11 of APDO_START");
	EQ(cpfix_p11_tolerate(1, 3, 4, &a, 9054, 4500, &h, 1000), 0, "ret 11 of another request");
	EQ(cpfix_p11_tolerate(1, 3, 3, &a, 9074, 4500, &h, 1000), 0, "ret 11 but adapter REJECT");
	EQ(h.n, 0, "negative controls recorded nothing");
	EQ(cpfix_sreset_code(11) && cpfix_sreset_code(12) && !cpfix_sreset_code(13) &&
	   !cpfix_sreset_code(10), 1, "only 11 and 12 are soft resets");
}

/* Poll the backstop every 2 s from t0 to t1 with fixed inputs; returns the number
 * of re-attaches and the time of the first one in *first (0 if none). */
static int pdr_run(struct cpfix_pdr *s, int on, int apdo, enum cpfix_pdr_link link, int pumps_off,
		   unsigned int t0, unsigned int t1, unsigned int *first)
{
	unsigned int t;
	int n = 0;

	if (first)
		*first = 0;
	for (t = t0; t - t0 <= t1 - t0; t += 2000)
		if (cpfix_pdr_step(s, on, apdo, link, pumps_off, t) == CP_PDR_REATTACH) {
			if (first && !n)
				*first = t;
			n++;
		}
	return n;
}

/*
 * PD recovery backstop. Event B (tests/fixtures/logs/event_b.txt): "pd state = 2"
 * (TYPEC_ONLY_SNK) at 361.022631, both pumps disabled at 359.231, pd_type 4 earlier
 * in the connection; the source never answered again until replug. 2026-12-06
 * (output/hist/dmesg_1206_033816.txt on the dev machine): soft reset 562213.127,
 * "TYPE-C Only Charger!" 562214.566; DPM hard resets at 562223.6 and 562524.0 both
 * returned 25 with VBUS never leaving 5 V. A replug always restored PD.
 */
static void test_pdr(void)
{
	struct cpfix_pdr s = { 0 };
	unsigned int first, t, last, gaps_ok = 1, lost_at;
	int n, i;

	EQ(cpfix_pdr_link(CPFIX_TYPEC_ATTACHED_SNK, 0), CP_PDR_LOST, "attached sink, PE not ready");
	EQ(cpfix_pdr_link(CPFIX_TYPEC_ATTACHED_SNK, 1), CP_PDR_READY, "PE ready");
	EQ(cpfix_pdr_link(0, 0), CP_PDR_GONE, "unattached");
	EQ(cpfix_pdr_link(2, 0), CP_PDR_GONE, "attached as source");

	/* Event B: first re-attach 10 s after the poll that first saw PE not ready */
	n = pdr_run(&s, 1, 1, CP_PDR_LOST, 1, 362000, 372000, &first);
	EQ(n, 1, "Event B: one re-attach");
	EQ(first, 372000, "Event B: after 10 s of PE not ready");
	/* the slow case: PE ready again only 30 s later */
	pdr_run(&s, 1, 1, CP_PDR_LOST, 1, 374000, 400000, 0);
	EQ(cpfix_pdr_step(&s, 1, 1, CP_PDR_READY, 0, 402000), CP_PDR_NONE, "restored");
	EQ(s.restored, 1, "restoration counted");
	EQ(s.last_restore_ms, 30000, "re-attach to PE ready");
	EQ(s.pending, 0, "nothing pending");
	EQ(pdr_run(&s, 1, 1, CP_PDR_READY, 0, 404000, 7600000, 0), 0, "healthy PD: no action for 2 h");

	/* 12-06: the re-attach detaches (S14 counts it, cpfix_pdr_poll calls new_connection),
	 * the port is unattached for a moment, then a fresh attach brings PD back */
	s = (struct cpfix_pdr){ 0 };
	n = pdr_run(&s, 1, 1, CP_PDR_LOST, 1, 562214000U, 562224000U, &first);
	EQ(n, 1, "12-06: one re-attach");
	EQ(first, 562224000U, "12-06: 10 s after TYPE-C only");
	cpfix_pdr_new_connection(&s);		/* the detach it makes */
	EQ(s.pending, 1, "own detach: the result is still awaited");
	EQ(s.attempts, 1, "own detach: same charger, the attempt still counts");
	EQ(cpfix_pdr_step(&s, 1, 0, CP_PDR_GONE, 1, 562226000U), CP_PDR_NONE, "unattached: nothing");
	EQ(cpfix_pdr_step(&s, 1, 1, CP_PDR_READY, 1, 562228000U), CP_PDR_NONE, "fresh contract");
	EQ(s.restored, 1, "12-06: restored by the re-attach");
	EQ(s.last_restore_ms, 4000, "12-06: re-attach to PE ready");
	EQ(s.reattaches, 1, "12-06: one action counted");

	/* PD comes back after every re-attach but is lost again a minute later: the attempts
	 * survive the detaches they cause, so 3 at 5 min, then 1 per 30 min */
	s = (struct cpfix_pdr){ 0 };
	n = 0; last = 0; lost_at = 0;
	for (t = 0; t <= 3 * 3600000U; t += 2000) {
		enum cpfix_pdr_link link = t >= lost_at ? CP_PDR_LOST : CP_PDR_READY;

		if (n && t - last < 4000)
			link = CP_PDR_GONE;		/* re-attaching */
		if (cpfix_pdr_step(&s, 1, 1, link, 1, t) == CP_PDR_REATTACH) {
			if (n && t - last < (n < CPFIX_PDR_CAP ? CPFIX_PDR_GAP_MS : CPFIX_PDR_SLOW_GAP_MS))
				gaps_ok = 0;
			cpfix_pdr_new_connection(&s);
			last = t;
			lost_at = t + 64000;		/* ready at +4 s, lost again at +64 s */
			n++;
		}
	}
	EQ(gaps_ok, 1, "lost again and again: spacing as for one connection");
	EQ(n, 3 + (3 * 3600000 - 10000 - 2 * 300000) / 1800000, "lost again and again: 3 fast + slow ones");
	EQ(s.restored, (unsigned long)n, "lost again and again: every re-attach restored PD");
	EQ(s.not_restored, 0, "lost again and again: none timed out");

	/* the re-attach does not bring PD back: after its detach the PDM never sees pd_type 4
	 * again (apdo_seen 0, the PE is not read), so nothing more until a real replug */
	s = (struct cpfix_pdr){ 0 };
	EQ(pdr_run(&s, 1, 1, CP_PDR_LOST, 1, 0, 10000, 0), 1, "no PD after it: the first one");
	cpfix_pdr_new_connection(&s);
	EQ(pdr_run(&s, 1, 0, CP_PDR_GONE, 1, 12000, 7200000, 0), 0, "no PD after it: no more for 2 h");
	EQ(s.not_restored, 1, "no PD after it: timed out once");
	EQ(s.pending, 0, "no PD after it: nothing pending");

	/* persistence: 9.99 s of PE not ready is not enough; a ready sample restarts it */
	s = (struct cpfix_pdr){ 0 };
	EQ(pdr_run(&s, 1, 1, CP_PDR_LOST, 1, 1000, 9000, 0), 0, "8 s: wait");
	EQ(cpfix_pdr_step(&s, 1, 1, CP_PDR_READY, 1, 10999), CP_PDR_NONE, "ready in between");
	EQ(pdr_run(&s, 1, 1, CP_PDR_LOST, 1, 12000, 20000, 0), 0, "streak restarted");
	EQ(cpfix_pdr_step(&s, 1, 1, CP_PDR_LOST, 1, 22000), CP_PDR_REATTACH, "10 s after restart");

	/* the source never answers: 3 per connection 5 min apart, then 1 per 30 min */
	s = (struct cpfix_pdr){ 0 };
	n = 0; last = 0;
	for (t = 0; t <= 3 * 3600000U; t += 2000)
		if (cpfix_pdr_step(&s, 1, 1, CP_PDR_LOST, 1, t) == CP_PDR_REATTACH) {
			if (n && t - last < (n < CPFIX_PDR_CAP ? CPFIX_PDR_GAP_MS : CPFIX_PDR_SLOW_GAP_MS))
				gaps_ok = 0;
			if (n == 2)
				EQ(t, 10000 + 2 * CPFIX_PDR_GAP_MS, "3rd attempt");
			if (n == 3)
				EQ(t, 10000 + 2 * CPFIX_PDR_GAP_MS + CPFIX_PDR_SLOW_GAP_MS, "4th after 30 min");
			last = t;
			n++;
		}
	EQ(gaps_ok, 1, "spacing never shorter than 5 min, 30 min after the cap");
	EQ(n, 3 + (3 * 3600000 - 10000 - 2 * 300000) / 1800000, "3 h: 3 fast + slow ones, never stops");
	EQ(s.not_restored, (unsigned long)n, "every attempt timed out after 60 s");
	EQ(s.restored, 0, "none restored");

	/* a new connection gets 3 again, but the 5 min spacing survives the detach */
	cpfix_pdr_new_connection(&s);
	EQ(s.attempts, 0, "attempts reset on detach");
	EQ(s.lost, 0, "streak reset on detach");
	EQ(pdr_run(&s, 1, 1, CP_PDR_LOST, 1, last + 12000, last + CPFIX_PDR_GAP_MS - 2000, 0), 0,
	   "spacing kept across detach");
	EQ(cpfix_pdr_step(&s, 1, 1, CP_PDR_LOST, 1, last + CPFIX_PDR_GAP_MS), CP_PDR_REATTACH,
	   "5 min after the last one");

	/* jiffies_to_msecs wraps */
	s = (struct cpfix_pdr){ 0 };
	n = pdr_run(&s, 1, 1, CP_PDR_LOST, 1, 0xffffd000U, 0x00004000U, &first);
	EQ(n, 1, "across the wrap: one");
	EQ(first, 0xffffd000U + CPFIX_PDR_LOST_MS, "across the wrap: after 10 s");

	/* negative controls over 2 h: nothing */
	for (i = 0; i < 5; i++) {
		s = (struct cpfix_pdr){ 0 };
		n = pdr_run(&s, i != 0, i != 1, i == 3 ? CP_PDR_GONE : i == 4 ? CP_PDR_READY : CP_PDR_LOST,
			    i != 2, 0, 7200000, 0);
		EQ(n, 0, "negative control %d (0 off, 1 no PPS this connection, 2 pumps on, 3 unattached, 4 ready)", i);
	}
}

/*
 * 0.2.36 poll scheduling, as cpfix_work_fn / cpfix_psy_notify do it: the work reads
 * the temperature first, then re-queues itself (2 s, deferrable) only while a
 * charger supply reports ONLINE; a change of a charger supply queues it at once.
 * The backstop reads the PE only while attached in a connection with pd_type 4.
 */
struct sched {
	int queued;		/* work pending */
	unsigned int due;	/* when it runs */
	int runs;
	unsigned int temp_ms;	/* last temperature sample */
	int temp_valid, thermal;
};

/* one work run at now: temperature, then the re-queue decision */
static void sched_run(struct sched *k, unsigned int now, int known, int online, int nb_ok, int temp)
{
	k->runs++;
	k->queued = 0;
	k->thermal = k->temp_valid ? cpfix_thermal_next(k->thermal, temp, 420, 410) :
		cpfix_thermal_initial(temp, 420);
	k->temp_valid = 1;
	k->temp_ms = now;
	if (cpfix_poll_keep(known, online, nb_ok)) {
		k->queued = 1;
		k->due = now + 2000;
	}
}

/* cpfix_psy_notify: queue now unless already queued */
static void sched_notify(struct sched *k, unsigned int now, const char *name)
{
	if (!cpfix_psy_wakes(name) || k->queued)
		return;
	k->queued = 1;
	k->due = now;
}

/* the P6 view of the thermal state at now */
static int sched_override(const struct sched *k, unsigned int now)
{
	return cpfix_thermal_effective(k->thermal, cpfix_temp_fresh(k->temp_valid, now - k->temp_ms));
}

static void test_poll(void)
{
	struct cpfix_pdr s = { 0 };
	struct sched k = { 0 };
	unsigned int t, first = 0;
	int polls = 0, n = 0, watch, online;

	/* the decision */
	EQ(cpfix_poll_keep(1, 1, 1), 1, "online: re-queue");
	EQ(cpfix_poll_keep(1, 0, 1), 0, "offline: stop");
	EQ(cpfix_poll_keep(0, 0, 1), 1, "no supply answered: keep polling (0.2.35 behaviour)");
	EQ(cpfix_poll_keep(1, 0, 0), 1, "notifier not registered: keep polling, nothing would restart it");
	EQ(cpfix_psy_wakes("usb"), 1, "usb change wakes");
	EQ(cpfix_psy_wakes("mtk_charger_type"), 1, "charger type change wakes");
	EQ(cpfix_psy_wakes("mtk-master-charger"), 1, "charger change wakes");
	EQ(cpfix_psy_wakes("battery"), 0, "battery change (periodic while unplugged) does not");
	EQ(cpfix_psy_wakes("bms"), 0, "bms does not");
	EQ(cpfix_psy_wakes(0), 0, "no name");
	EQ(cpfix_pdr_watch(CPFIX_TYPEC_ATTACHED_SNK, 1), 1, "attached, PPS seen: PE read");
	EQ(cpfix_pdr_watch(CPFIX_TYPEC_ATTACHED_SNK, 0), 0, "attached, no pd_type 4 yet: not read");
	EQ(cpfix_pdr_watch(0, 1), 0, "unattached: not read");

	/* timeline: charging 0-60 s (cool battery), unplug at 60 s, 1 h unplugged with
	 * battery updates every 30 s, plug in at 3660 s (a QC charger: no PDM) */
	sched_run(&k, 0, 1, 1, 1, 300);			/* the init kick */
	for (t = 1; t < 3700000; t++) {
		online = t < 60000 || t >= 3660000;
		if (t % 30000 == 0)
			sched_notify(&k, t, "battery");
		if (t == 60000 || t == 3660000)
			sched_notify(&k, t, "usb");	/* detach / attach */
		if (t == 3660000)
			EQ(sched_override(&k, t), 0, "plug-in, before the first sample: stale = hot");
		if (k.queued && t >= k.due) {
			if (t > 61000 && t < 3660000)
				polls++;
			sched_run(&k, t, 1, online, 1, 300);
			if (t == 3660000)
				EQ(sched_override(&k, t), 1, "fresh sample at plug-in: override allowed at once");
		}
		if (t == 30000)
			EQ(sched_override(&k, t), 1, "charging: fresh sample every 2 s");
		if (t == 600000)
			EQ(k.queued, 0, "unplugged: nothing queued");
	}
	EQ(polls, 0, "no work run during the hour unplugged (battery changes ignored)");
	EQ(k.queued, 1, "charging again: re-queued");
	EQ(k.runs, 1 + 29 + 1 + 20, "init, 29 while charging, 1 at unplug, 20 after plug-in");

	/* Event B: the source stops answering, VBUS stays 5 V (TYPEC_ONLY): still online,
	 * still attached as sink, PE lost at 361.022 s -> the backstop acts as in 0.2.35 */
	for (t = 360000; t <= 400000; t += 2000) {
		watch = cpfix_pdr_watch(CPFIX_TYPEC_ATTACHED_SNK, 1);
		if (cpfix_pdr_step(&s, 1, 1, watch ? cpfix_pdr_link(CPFIX_TYPEC_ATTACHED_SNK, t < 361022) :
				   CP_PDR_GONE, 1, t) == CP_PDR_REATTACH && !n++)
			first = t;
		if (!cpfix_poll_keep(1, 1, 1))
			break;
	}
	EQ(n, 1, "Event B still gets one re-attach");
	EQ(first, 372000, "at the same time as with the 0.2.35 poll");

	/* attached but never PPS: polled (temperature), the PE never read, no action */
	s = (struct cpfix_pdr){ 0 };
	n = 0;
	for (t = 0; t < 600000; t += 2000)
		n += cpfix_pdr_step(&s, 1, 0, cpfix_pdr_watch(CPFIX_TYPEC_ATTACHED_SNK, 0) ?
				    CP_PDR_LOST : CP_PDR_GONE, 1, t) == CP_PDR_REATTACH;
	EQ(n, 0, "non-PPS charger: no re-attach");
	EQ(s.lost, 0, "non-PPS charger: no PE-lost streak");
}

static void test_hist(void)
{
	unsigned int head = 0, count = 0, i;

	/* PDM: the first cycle, every 900 ms, and every state or pump change */
	EQ(cpfix_hist_keep_pdm(0, 100, 0, 3, 0, 3, 0), 1, "first PDM cycle stored");
	EQ(cpfix_hist_keep_pdm(1, 1000, 500, 3, 3, 3, 3), 0, "500 ms later, same state: skipped");
	EQ(cpfix_hist_keep_pdm(1, 1400, 500, 3, 3, 3, 3), 1, "900 ms later: stored");
	EQ(cpfix_hist_keep_pdm(1, 600, 500, 4, 3, 3, 3), 1, "TUNE -> EXIT stored at once");
	EQ(cpfix_hist_keep_pdm(1, 600, 500, 3, 3, 1, 3), 1, "a pump stopped: stored at once");
	EQ(cpfix_hist_keep_pdm(1, 5, 0xfffffff0u, 3, 3, 3, 3), 0, "21 ms across the u32 wrap: skipped");
	EQ(cpfix_hist_keep_pdm(1, 1000, 0xfffffff0u, 3, 3, 3, 3), 1, "1016 ms across the wrap: stored");
	/* poll: only while the PDM is quiet */
	EQ(cpfix_hist_keep_poll(0, 2000, 0), 1, "no PDM cycle yet: poll stored");
	EQ(cpfix_hist_keep_poll(1, 2000, 1200), 0, "PDM ran 800 ms ago: poll skipped");
	EQ(cpfix_hist_keep_poll(1, 4000, 2000), 1, "PDM quiet 2 s (after EXIT): poll stored");
	/* s16 storage */
	EQ(cpfix_hist_s16(8977), 8977, "VBUS mV fits");
	EQ(cpfix_hist_s16(-1697), -1697, "negative current kept");
	EQ(cpfix_hist_s16(22000000), 32767, "uA-scale value clamped, not wrapped");
	EQ(cpfix_hist_s16(-40000), -32767, "never the NA marker");
	/* pdm+0x244 mt6375 vbus (uV -> mV) */
	EQ(cpfix_hist_vbus_mv(9075000), 9075, "9.075 V uV -> mV");
	EQ(cpfix_hist_vbus_mv(4625000), 4625, "4.625 V uV -> mV");
	EQ(cpfix_hist_vbus_mv(0), 0, "0 uV -> 0 mV");
	EQ(cpfix_hist_vbus_mv(-1), CPFIX_HIST_NA, "negative uV -> NA");
	EQ(cpfix_hist_vbus_mv(50000000), 32767, "extreme uV still clamped safely");
	/* ring of 3: oldest-first order after wrapping */
	for (i = 0; i < 5; i++)
		cpfix_hist_advance(&head, &count, 3);
	EQ(head, 2, "five appends to a ring of 3: next slot 2");
	EQ(count, 3, "count saturates at capacity");
	EQ(cpfix_hist_index(head, count, 3, 0), 2, "oldest is the slot about to be overwritten");
	EQ(cpfix_hist_index(head, count, 3, 2), 1, "newest is the slot before head");
	head = 2;
	count = 2;
	EQ(cpfix_hist_index(head, count, 3, 0), 0, "not yet full: oldest at 0");
	EQ(cpfix_hist_index(head, count, 3, 1), 1, "not yet full: newest at 1");
	EQ(CPFIX_HIST_N * CPFIX_HIST_PDM_MS / 60000 >= 27, 1, "the ring holds about half an hour");
}

static void test_ovp_guard(void)
{
	/* 2026-12-07 135 W replay: fv=4440, 714584.731 vbatt=4426 (diff=14) stepped to 4452 soft OVP */
	EQ(cpfix_cv_step_diff(1, 4440 - 4426, 20), 0, "P13 holds +20 mV step at 4426 mV (diff=14)");
	EQ(cpfix_cv_step_diff(1, 20, 20), 0, "P13 hold band inclusive at upper edge");
	EQ(cpfix_cv_step_diff(1, 21, 20), 21, "P13 allows up-step when 21 mV below limit");
	EQ(cpfix_cv_step_diff(1, 6, 20), 0, "P13 holds 6 mV below limit");
	EQ(cpfix_cv_step_diff(1, 5, 20), 5, "P13 leaves stock <=5 mV region untouched");
	EQ(cpfix_cv_step_diff(1, 0, 20), 0, "P13 leaves diff=0 untouched");
	EQ(cpfix_cv_step_diff(1, -12, 20), -12, "P13 preserves downward step above fv");
	EQ(cpfix_cv_step_diff(1, 14, 5), 14, "P13 stock hold_mv=5 acts as off");
	EQ(cpfix_cv_step_diff(0, 14, 20), 14, "P13 disabled passes diff unchanged");

	/* 714588.203 ENTRY replay: pumps off, bq28z610 stale 4445 vs SC8551 4071, limit=4350 */
	EQ(cpfix_entry_stale_hold(1, 4445, 4350, 1, 4071, 0, 0), 1, "P15 holds stale ENTRY at 4445 vs 4071");
	EQ(cpfix_entry_stale_hold(1, 4445, 4350, 1, 4350, 0, CPFIX_STALE_ENTRY_MAX - 1), 1,
	   "P15 holds up to last cycle when cp_vbat == limit");
	EQ(cpfix_entry_stale_hold(1, 4445, 4350, 1, 4071, 0, CPFIX_STALE_ENTRY_MAX), 0,
	   "P15 falls back to vendor EXIT after 15 cycles (4.5 s)");
	EQ(cpfix_entry_stale_hold(1, 4400, 4350, 1, 4380, 0, 0), 0,
	   "P15 genuine high vbat (cp=4380 > 4350) exits immediately");
	EQ(cpfix_entry_stale_hold(1, 4445, 4350, 0, 4071, 0, 0), 0,
	   "P15 requires valid S2 hardware ADC read");
	EQ(cpfix_entry_stale_hold(1, 4445, 4350, 1, 0, 0, 0), 0,
	   "P15 rejects zero cp_vbat");
	EQ(cpfix_entry_stale_hold(1, 4445, 4350, 1, 4071, 1, 0), 0,
	   "P15 never holds while master pump is enabled");
	EQ(cpfix_entry_stale_hold(1, 4445, 4350, 1, 4071, 2, 0), 0,
	   "P15 never holds while slave pump is enabled");
	EQ(cpfix_entry_stale_hold(1, 4340, 4350, 1, 4071, 0, 0), 0,
	   "P15 inactive when bms vbatt <= limit");
	EQ(cpfix_entry_stale_hold(0, 4445, 4350, 1, 4071, 0, 0), 0,
	   "P15 inactive when disabled");
}

static void test_p16_and_reneg(void)
{
	struct cpfix_discard_hist h = { { 0 }, 0 };

	/* 676564.348 & 676645.266 & 562213: TX_DISCARD(8) during SNK_SRESET(40) / SNK_SEND_SRESET(39) */
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 40, &h, 1000), 1, "P16 rescues TX_DISCARD in SNK_SRESET");
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 39, &h, 1500), 1, "P16 rescues TX_DISCARD in SNK_SEND_SRESET");
	EQ(cpfix_p16_rescue_discard(1, 3, 7, 40, &h, 1600), 0, "P16 leaves TX_FAILED(7) untouched");
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 34, &h, 1600), 0, "P16 ignores SNK_READY(34)");
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 35, &h, 1600), 0, "P16 ignores SNK_HRESET(35)");
	EQ(cpfix_p16_rescue_discard(1, 0, 8, 40, &h, 1600), 0, "P16 off when sreset_limit == 0");
	EQ(cpfix_p16_rescue_discard(0, 3, 8, 40, &h, 1600), 0, "P16 off when disabled");
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 40, &h, 2000), 1, "P16 3rd rescue in 5 s");
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 40, &h, 2500), 1, "P16 4th rescue in 5 s");
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 40, &h, 2600), 0, "P16 budget exhausted -> vendor HRESET");
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 40, &h, 6000), 1, "P16 old entry expired at +5000 ms");

	/* u32 wraparound across 0xffffffff */
	h.n = 0;
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 40, &h, 0xfffff800U), 1, "P16 wrap 1");
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 40, &h, 0xfffffc00U), 1, "P16 wrap 2");
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 40, &h, 0x00000100U), 1, "P16 wrap 3");
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 40, &h, 0x00000200U), 1, "P16 wrap 4");
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 40, &h, 0x00000300U), 0, "P16 wrap budget exhausted");
	EQ(cpfix_p16_rescue_discard(1, 3, 8, 40, &h, 0xfffff800U + 5000U), 1, "P16 wrap expired");

	/* 677081.304 P11c transient renegotiation grace window */
	EQ(cpfix_pe_renegotiating(CPFIX_TYPEC_ATTACHED_SNK, 30), 1, "SNK_WAIT_CAP is renegotiating");
	EQ(cpfix_pe_renegotiating(CPFIX_TYPEC_ATTACHED_SNK, 31), 1, "SNK_EVA_CAP is renegotiating");
	EQ(cpfix_pe_renegotiating(CPFIX_TYPEC_ATTACHED_SNK, 32), 1, "SNK_SEL_CAP is renegotiating");
	EQ(cpfix_pe_renegotiating(CPFIX_TYPEC_ATTACHED_SNK, 33), 1, "SNK_TRANS_SINK is renegotiating");
	EQ(cpfix_pe_renegotiating(CPFIX_TYPEC_ATTACHED_SNK, 39), 1, "SNK_SEND_SRESET is renegotiating");
	EQ(cpfix_pe_renegotiating(CPFIX_TYPEC_ATTACHED_SNK, 40), 1, "SNK_SRESET is renegotiating");
	EQ(cpfix_pe_renegotiating(CPFIX_TYPEC_ATTACHED_SNK, 145), 1, "SEND_SRESET_TX is renegotiating");
	EQ(cpfix_pe_renegotiating(CPFIX_TYPEC_ATTACHED_SNK, 146), 1, "RECV_SRESET_TX is renegotiating");
	EQ(cpfix_pe_renegotiating(CPFIX_TYPEC_ATTACHED_SNK, 147), 1, "SEND_SRESET_STANDBY is renegotiating");
	EQ(cpfix_pe_renegotiating(CPFIX_TYPEC_ATTACHED_SNK, 35), 0, "SNK_HRESET exits immediately");
	EQ(cpfix_pe_renegotiating(CPFIX_TYPEC_ATTACHED_SNK, 29), 0, "SNK_DISC exits immediately");
	EQ(cpfix_pe_renegotiating(CPFIX_TYPEC_ATTACHED_SNK, 34), 0, "SNK_READY handled by contract path");
	EQ(cpfix_pe_renegotiating(0, 30), 0, "detached exits immediately");

	EQ(cpfix_p11c_reneg_hold(1, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, 1, 0, 0, 10000), 1,
	   "P11c starts grace window on first renegotiating cycle");
	EQ(cpfix_p11c_reneg_hold(1, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, 1, 1, 10000, 10190), 1,
	   "P11c holds at 190 ms (677081.304 replay)");
	EQ(cpfix_p11c_reneg_hold(1, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, 1, 1, 10000, 11000), 1,
	   "P11c holds at exact 1000 ms boundary");
	EQ(cpfix_p11c_reneg_hold(1, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, 1, 1, 10000, 11001), 0,
	   "P11c exits after 1000 ms grace expires");
	EQ(cpfix_p11c_reneg_hold(1, 3, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, 0, 1, 10000, 10190), 0,
	   "P11c exits immediately on SNK_HRESET / SNK_DISC");
	EQ(cpfix_p11c_reneg_hold(1, 0, 1, CPFIX_PDM_TUNE, CPFIX_PDM_PD_APDO, 1, 0, 0, 10000), 0,
	   "P11c grace off when sreset_limit == 0");
}

static void test_fast_ramp_steps(void)
{
	/* P19: high-voltage vbatt_step acceleration (fv=4440, cv_hold_mv=20, floor=70, fast5=170) */
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 401, 20), 401, "P19 >400 mV already step 5 (no-op)");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 400, 20), 401, "P19 400 mV -> step 5");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 171, 20), 401, "P19 171 mV (vbatt 4269) -> step 5");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 170, 20), 201, "P19 170 mV (vbatt 4270) -> step 2");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 71, 20), 201, "P19 71 mV (vbatt 4369) -> step 2");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 70, 20), 70, "P19 70 mV (vbatt 4370) left for gentle step 1");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 20, 20), 20, "P19 20 mV untouched for P13 cv_hold");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 5, 20), 5, "P19 5 mV untouched");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 0, 20), 0, "P19 0 mV untouched");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, -15, 20), -15, "P19 negative diff (over fv) untouched");
	/* P19 respects larger cv_hold_mv floor and all safety gates */
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 70, 50), 70, "P19 cv_hold_mv=50 boundary untouched");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 71, 50), 201, "P19 cv_hold_mv=50 + 71 mV -> step 2");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 80, 80), 80, "P19 custom cv_hold_mv=80 never overridden");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 180, 80), 201, "P19 custom cv_hold_mv=80 keeps 100 mV step-2 band");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 181, 80), 401, "P19 custom cv_hold_mv=80 + 101 mV -> step 5");
	EQ(cpfix_vbat_ramp_diff(0, 1, 0, 0, 100, 20), 100, "P19 off passes diff unchanged");
	EQ(cpfix_vbat_ramp_diff(1, 0, 0, 0, 100, 20), 100, "P19 fast_ramp=0 passes diff unchanged");
	EQ(cpfix_vbat_ramp_diff(1, 1, 1, 0, 100, 20), 100, "P19 unsafe (bypass/single-master) never boosts");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 1, 100, 20), 100, "P19 source_limit held/probe never boosts");

	/* Composed P19 -> P13 invariant: P19 never bypasses P13 hold band or downward steps */
	for (int hold = 5; hold <= 50; hold += 5) {
		int bad = 0;
		for (int d = -20; d <= 450; d++) {
			int after_p19 = cpfix_vbat_ramp_diff(1, 1, 0, 0, d, hold);
			int after_p13 = cpfix_cv_step_diff(1, after_p19, hold);
			if (d <= hold && after_p13 != cpfix_cv_step_diff(1, d, hold))
				bad++;
		}
		EQ(bad, 0, "P19 -> P13 preserves hold band and downward steps");
	}

	/* P20: low-FCC ibatt_step acceleration (fast2=500, fast5=2000) */
	EQ(cpfix_ibat_ramp_diff(1, 1, 0, 0, 6001), 6001, "P20 >6000 mA already step 5 (no-op)");
	EQ(cpfix_ibat_ramp_diff(1, 1, 0, 0, 6000), 6001, "P20 6000 mA -> step 5");
	EQ(cpfix_ibat_ramp_diff(1, 1, 0, 0, 2400), 6001, "P20 2400 mA (20W start) -> step 5");
	EQ(cpfix_ibat_ramp_diff(1, 1, 0, 0, 2001), 6001, "P20 2001 mA -> step 5");
	EQ(cpfix_ibat_ramp_diff(1, 1, 0, 0, 2000), 4001, "P20 2000 mA -> step 2");
	EQ(cpfix_ibat_ramp_diff(1, 1, 0, 0, 501), 4001, "P20 501 mA -> step 2");
	EQ(cpfix_ibat_ramp_diff(1, 1, 0, 0, 500), 500, "P20 500 mA left for gentle step 1");
	EQ(cpfix_ibat_ramp_diff(1, 1, 0, 0, 100), 100, "P20 100 mA untouched");
	EQ(cpfix_ibat_ramp_diff(1, 1, 0, 0, 0), 0, "P20 0 mA untouched");
	EQ(cpfix_ibat_ramp_diff(1, 1, 0, 0, -200), -200, "P20 negative diff untouched");
	EQ(cpfix_ibat_ramp_diff(0, 1, 0, 0, 2500), 2500, "P20 off passes diff unchanged");
	EQ(cpfix_ibat_ramp_diff(1, 0, 0, 0, 2500), 2500, "P20 fast_ramp=0 passes diff unchanged");
	EQ(cpfix_ibat_ramp_diff(1, 1, 1, 0, 2500), 2500, "P20 unsafe (bypass/single-master) never boosts");
	EQ(cpfix_ibat_ramp_diff(1, 1, 0, 1, 2500), 2500, "P20 source_limit held/probe never boosts");
}

int main(void)
{
	test_param_table();
	test_hist();
	test_ovp_guard();
	test_fast_ramp_steps();
	test_p16_and_reneg();
	test_clamp_boundaries();
	test_high_soc();
	test_hysteresis();
	test_staleness();
	test_vote_rewrite();
	test_fcc_cap();
	test_fv();
	test_clamp_r();
	test_hvchg_icl();
	test_sreset();
	test_sreset_20261130();
	test_pdr();
	test_poll();
	return check_report();
}
