// SPDX-License-Identifier: GPL-2.0
/*
 * P12 source-limit adaptation replayed on real device traces
 * (tests/fixtures/traces, CSV made by tools/extract_tune_trace.py):
 *   klog_1130      20 W-class PPS source, APDO 3.3-11 V / 4.5 A, IBUS never above 2.44 A
 *   observe_135w   135 W source, the same phone and port: the source follows
 *   event_{a,b}_1129  the 2026-11-29 soft-reset events (short ranges)
 *   event_c_1203   the 20 W source, 2026-12-03 02:11: 20 mV steps, the source still
 *                  following, soft reset + hard reset at 2.29 A (no saturation, no hold)
 *   replug_1203    the same source after the replug at 14:28: 40 mV steps, held at 2.35 A
 * Each TUNE request (R row) goes through cpfix_sl_step with the latest measurement
 * (M row) and the last accepted request. Up to the first hold of a TUNE session the
 * replay is exactly what the probe would have seen. After it the vendor steps from
 * the held request: the logged step is applied to the held value, and where the
 * logged request sat on the P7 bound (the vendor wanted more but was clamped) a
 * +20 mV step is assumed; measurements stay the logged ones (the source sits in
 * its own current limit, so its output does not depend on the request).
 * Prints one line per soft reset / TUNE exit with the hold state at that moment.
 */
#include <stdlib.h>
#include <string.h>
#include "check.h"
#include "cpfix_policy.h"

struct replay {
	int holds, changed, bad_up, bad_low, tune_reqs;
	int changed_mv;		/* requests whose voltage was changed (HOLD only) */
	int bad_track;		/* outside HOLD, a current other than cpfix_sl_track */
	int binds;		/* a later IBUS sample above the current sent: the cap would have bitten */
	int hold_at_ms[64], nhold;
	unsigned int max_hold_ms;	/* longest single hold */
	unsigned long probes, drops, rehold, tracked;
	/* soft resets and TUNE-ending adapter errors / flag HOLDs, with the hold state and
	 * the last request as it would have been sent */
	unsigned int ev_t[64];
	int ev_hold[64], ev_ma[64], ev_oma[64], ev_top[64], nev;
};

static int event_index(const struct replay *o, unsigned int t)
{
	for (int i = 0; i < o->nev; i++)
		if (o->ev_t[i] == t)
			return i;
	return -1;
}

/* hold state recorded at the event at t (ms), -1 if no such event */
static int hold_at(const struct replay *o, unsigned int t)
{
	for (int i = 0; i < o->nev; i++)
		if (o->ev_t[i] == t)
			return o->ev_hold[i];
	return -1;
}

static int in_hold_at(const char *name, unsigned int t, const struct cpfix_sl *s)
{
	(void)name;
	(void)t;
	return s->mode == CP_SL_HOLD;
}

static void replay(const char *path, int on, struct replay *o, int print)
{
	FILE *f = fopen(path, "r");
	char line[256], kind[32], a[32], b[32];
	struct cpfix_sl s = { 0 };
	int tune = 0, vbus = 0, ibus = 0, last = 0, mv, ma, ret, omv, oma, v, real_mv;
	int sim = 0, sim_last = 0;	/* counterfactual vendor request once held */
	int sent_ma = 0, logged_ma = 0;	/* last TUNE request: current sent / logged */
	unsigned int t, hold_start = 0;
	enum cpfix_sl_mode prev = CP_SL_FREE;

	memset(o, 0, sizeof(*o));
	if (!f) {
		printf("FAIL cannot open %s\n", path);
		failed++;
		return;
	}
	while (fgets(line, sizeof(line), f)) {
		switch (line[0]) {
		case 'M':
			sscanf(line, "M,%u,%d,%d", &t, &vbus, &ibus);
			if (tune && sent_ma && ibus > sent_ma)
				o->binds++;
			break;
		case 'S':
			sscanf(line, "S,%u,%31[^,],%31[^,\n]", &t, a, b);
			if (tune && strcmp(b, "TUNE") && print)
				printf("  %s %u.%03u TUNE -> %s  hold=%d hold_mv=%d cap_ma=%d vbus=%d ibus=%d\n",
				       path, t / 1000, t % 1000, b, in_hold_at(path, t, &s),
				       s.mode == CP_SL_HOLD ? s.hold_mv : 0,
				       s.mode == CP_SL_HOLD ? s.plateau + CPFIX_SL_I_MARGIN_MA : 0, vbus, ibus);
			tune = !strcmp(b, "TUNE");
			sim = 0;
			sent_ma = 0;
			if (!tune)
				cpfix_sl_new_session(&s);	/* S6 outside TUNE */
			break;
		case 'E':
			sscanf(line, "E,%u,%31[^,\n]", &t, kind);
			if ((!strcmp(kind, "sreset_recv") || !strcmp(kind, "adapter_error") ||
			     !strcmp(kind, "flag_hold")) && o->nev < 64) {
				o->ev_t[o->nev] = t;
				o->ev_ma[o->nev] = logged_ma;
				o->ev_oma[o->nev] = sent_ma;
				o->ev_top[o->nev] = s.top;
				o->ev_hold[o->nev++] = s.mode == CP_SL_HOLD;
			}
			if (print && (!strcmp(kind, "sreset_recv") || !strcmp(kind, "hreset") ||
				      !strcmp(kind, "flag_hold") || !strcmp(kind, "adapter_error")))
				printf("  %s %u.%03u %-13s tune=%d hold=%d hold_mv=%d cap_ma=%d vbus=%d ibus=%d "
				       "last request mA %d -> %d (ibus high %d)\n",
				       path, t / 1000, t % 1000, kind, tune, in_hold_at(path, t, &s),
				       s.mode == CP_SL_HOLD ? s.hold_mv : 0,
				       s.mode == CP_SL_HOLD ? s.plateau + CPFIX_SL_I_MARGIN_MA : 0, vbus, ibus,
				       logged_ma, sent_ma, s.top);
			if (!strcmp(kind, "pd_state")) {
				sscanf(line, "E,%u,pd_state,%d", &t, &v);
				cpfix_sl_new_session(&s);	/* new contract or detach */
				sim = 0;
				sent_ma = 0;
			}
			break;
		case 'R':
			sscanf(line, "R,%u,%d,%d,%d", &t, &mv, &ma, &ret);
			real_mv = mv;
			if (tune && mv > 5000) {
				/* P7 bound with the default clamp_headroom_mv 400 */
				int bound = vbus + ibus * CPFIX_R_STOCK / 1000 + 400;

				o->tune_reqs++;
				if (sim) {
					/* counterfactual after the first hold: the vendor steps from
					 * the request really accepted (the held one); where the logged
					 * request sat on the P7 bound the vendor wanted more (+20) */
					int delta = mv >= bound - 40 ? 20 : mv - last;

					mv = cpfix_min(cpfix_min(sim_last + delta, bound), 11000);
				}
				cpfix_sl_step(&s, on, mv, ma, sim ? sim_last : last, vbus, ibus, t, &omv, &oma);
				if (on && s.mode != CP_SL_HOLD && oma != cpfix_sl_track(&s, ma))
					o->bad_track++;
				if (omv != mv)
					o->changed_mv++;
				logged_ma = ma;
				sent_ma = oma;
				if (s.mode != CP_SL_FREE)
					sim = 1;
				if (!ret)
					sim_last = omv;
				if (s.mode == CP_SL_HOLD && prev != CP_SL_HOLD) {
					hold_start = t;
					if (o->nhold < 64)
						o->hold_at_ms[o->nhold++] = (int)(t / 1000);
					if (print)
						printf("  %s %u.%03u hold: req %d/%d -> %d/%d (vbus %d ibus %d, onset req %d vbus %d)\n",
						       path, t / 1000, t % 1000, mv, ma, omv, oma, vbus, ibus,
						       s.req0, s.vbus0);
				}
				if (s.mode != CP_SL_HOLD && prev == CP_SL_HOLD && t - hold_start > o->max_hold_ms)
					o->max_hold_ms = t - hold_start;
				prev = s.mode;
				if (omv != mv || oma != ma) {
					o->changed++;
					/* never above the vendor, never below the measured point */
					if (omv > mv || oma > ma)
						o->bad_up++;
					if ((omv != mv && omv < vbus + CPFIX_SL_V_MARGIN_MV) ||
					    (oma != ma && oma < ibus + CPFIX_SL_I_MARGIN_MA))
						o->bad_low++;
				}
			}
			if (!ret)
				last = real_mv;
			break;
		}
	}
	fclose(f);
	o->holds = (int)s.holds;	/* counts survive resets */
	o->probes = s.probes;
	o->drops = s.drops;
	o->rehold = s.rehold;
	o->tracked = s.tracked;
}

/* Synthetic: a held source that recovers (follows the request again) is released
 * by the next probe and not held again; one that delivers less is released at once. */
static void test_release(void)
{
	struct cpfix_sl s = { 0 };
	int t, req = 9000, last = 9000, vbus = 8750, ibus = 2330, omv, oma, i;

	for (i = 0; i < 4; i++) {
		req = last + 60;
		cpfix_sl_step(&s, 1, req, 4500, last, vbus, ibus, 1000 + i * 7000, &omv, &oma);
		last = omv;
	}
	EQ(s.mode, CP_SL_HOLD, "4 steps of +60 mV, VBUS and IBUS flat: hold");
	EQ(oma, 2330 + CPFIX_SL_I_MARGIN_MA, "current request = plateau + margin");
	EQ(omv, 9000 + CPFIX_SL_V_MARGIN_MV, "voltage = onset request (gap 250 mV) + margin");
	/* the vendor keeps asking for more: held (hold began at 22000) */
	for (t = 29000; t < 22000 + (int)CPFIX_SL_PROBE_MS; t += 7000) {
		cpfix_sl_step(&s, 1, last + 60, 4500, last, vbus, ibus, t, &omv, &oma);
		EQ(omv, 9100, "held at %d", t);
		last = omv;
	}
	/* probe: the vendor's voltage step goes out, the current is tracked */
	cpfix_sl_step(&s, 1, last + 60, 4500, last, vbus, ibus, 22000 + CPFIX_SL_PROBE_MS, &omv, &oma);
	EQ(omv, 9160, "probe: vendor request");
	EQ(oma, 2330 + CPFIX_SL_TRACK_MA, "probe: current = IBUS high + tracking margin");
	EQ(s.probes, 1, "one probe");
	last = omv;
	/* the source now follows: VBUS and IBUS rise with the request */
	for (i = 0; i < 12; i++) {
		vbus += 55; ibus += 40;
		cpfix_sl_step(&s, 1, last + 60, 4500, last, vbus, ibus, 89000 + i * 7000, &omv, &oma);
		EQ(omv, last + 60, "following source not held (%d)", i);
		last = omv;
	}
	EQ(s.mode, CP_SL_FREE, "released");
	/* a held source that delivers 100+ mA less is released immediately */
	s = (struct cpfix_sl){ 0 };
	last = 9000; vbus = 8750; ibus = 2330;
	for (i = 0; i < 4; i++) {
		cpfix_sl_step(&s, 1, last + 60, 4500, last, vbus, ibus, i * 7000, &omv, &oma);
		last = omv;
	}
	EQ(s.mode, CP_SL_HOLD, "held");
	cpfix_sl_step(&s, 1, last + 60, 4500, last, vbus, 2229, 30000, &omv, &oma);
	EQ(s.mode, CP_SL_FREE, "IBUS 101 mA below the plateau: released");
	EQ(omv, last + 60, "the vendor request goes out");
	EQ(s.drops, 1, "drop counted");
	/* a +100 mV vendor jump when probing out of HOLD is bounded to CPFIX_SL_PROBE_STEP_MV */
	s = (struct cpfix_sl){ 0 };
	last = 9000; vbus = 8750; ibus = 2330;
	for (i = 0; i < 4; i++) {
		cpfix_sl_step(&s, 1, last + 60, 4500, last, vbus, ibus, 1000 + i * 7000, &omv, &oma);
		last = omv;
	}
	EQ(s.mode, CP_SL_HOLD, "probe cap setup: held");
	cpfix_sl_step(&s, 1, last + 100, 4500, last, vbus, ibus, 22000 + CPFIX_SL_PROBE_MS, &omv, &oma);
	EQ(s.mode, CP_SL_PROBE, "probe cap: entered PROBE");
	EQ(omv, last + CPFIX_SL_PROBE_STEP_MV, "probe cap: +100 mV jump clamped to +60 mV");
	/* the vendor stepping down is always passed through */
	s = (struct cpfix_sl){ 0 };
	last = 9000;
	for (i = 0; i < 4; i++) {
		cpfix_sl_step(&s, 1, last + 60, 4500, last, 8750, 2330, i * 7000, &omv, &oma);
		last = omv;
	}
	cpfix_sl_step(&s, 1, 8900, 3000, last, 8750, 2330, 30000, &omv, &oma);
	EQ(omv, 8900, "vendor below the hold: vendor voltage");
	EQ(oma, 2430, "vendor current above the cap: cap");
	cpfix_sl_step(&s, 1, 8900, 2000, last, 8750, 2330, 37000, &omv, &oma);
	EQ(oma, 2000, "vendor current below the cap: vendor");
	/* negative controls: off; not up-steps; source following; too small a rise */
	s = (struct cpfix_sl){ 0 };
	last = 9000;
	for (i = 0; i < 20; i++) {
		cpfix_sl_step(&s, 0, last + 60, 4500, last, 8750, 2330, i * 7000, &omv, &oma);
		last = omv;
	}
	EQ(s.mode, CP_SL_FREE, "source_limit=0: never");
	EQ(omv, last, "source_limit=0: vendor request");
	s = (struct cpfix_sl){ 0 };
	for (i = 0; i < 20; i++)
		cpfix_sl_step(&s, 1, 9000 - (i & 1) * 20, 4500, 9000, 8750, 2330, i * 7000, &omv, &oma);
	EQ(s.mode, CP_SL_FREE, "steady or down steps: never");
	s = (struct cpfix_sl){ 0 };
	last = 8000; vbus = 7800; ibus = 1500;
	for (i = 0; i < 20; i++) {
		vbus += 40; ibus += 20;
		cpfix_sl_step(&s, 1, last + 60, 4500, last, vbus, ibus, i * 7000, &omv, &oma);
		last = omv;
	}
	EQ(s.mode, CP_SL_FREE, "source following at 2/3 of the step: never");
	s = (struct cpfix_sl){ 0 };
	last = 9000;
	for (i = 0; i < 4; i++) {
		cpfix_sl_step(&s, 1, last + 20, 4500, last, 8750, 2330, i * 7000, &omv, &oma);
		last = omv;
	}
	EQ(s.mode, CP_SL_FREE, "4 x 20 mV = 80 mV: below the rise threshold");
}

/* Current tracking (0.2.37) */
static void test_track(void)
{
	struct cpfix_sl s = { 0 };
	int omv, oma, i, last, ibus;

	/* TUNE start: IBUS 0.75 A, the vendor asks for 4500 mA */
	cpfix_sl_step(&s, 1, 7850, 4500, 7780, 7781, 753, 0, &omv, &oma);
	EQ(omv, 7850, "tracking leaves the voltage alone");
	EQ(oma, CPFIX_SL_TRACK_FLOOR_MA, "IBUS 753: the floor");
	cpfix_sl_step(&s, 1, 7950, 4500, 7850, 7794, 1380, 1250, &omv, &oma);
	EQ(oma, 1380 + CPFIX_SL_TRACK_MA, "IBUS 1380: IBUS + margin");
	/* a lower sample does not lower the cap: the session high counts */
	cpfix_sl_step(&s, 1, 8050, 4500, 7950, 7900, 1141, 2500, &omv, &oma);
	EQ(oma, 1380 + CPFIX_SL_TRACK_MA, "IBUS 1141 after 1380: still 1380 + margin");
	/* the vendor's own lower current wins */
	cpfix_sl_step(&s, 1, 8050, 1200, 8050, 7900, 1141, 3750, &omv, &oma);
	EQ(oma, 1200, "vendor 1200 below the cap: vendor");
	EQ(s.tracked, 3, "three requests lowered");
	/* the 12-03 02:11 request that met the soft reset: 9320/3690 at an IBUS high of 2295 */
	s = (struct cpfix_sl){ 0 };
	cpfix_sl_step(&s, 1, 9100, 4500, 9080, 8812, 2295, 0, &omv, &oma);
	cpfix_sl_step(&s, 1, 9320, 3690, 9300, 8943, 2255, 2300, &omv, &oma);
	EQ(omv, 9320, "02:11: the vendor voltage");
	EQ(oma, 2295 + CPFIX_SL_TRACK_MA, "02:11: 3690 -> IBUS high + margin");
	/* off: nothing, and the session high is forgotten */
	cpfix_sl_step(&s, 0, 9320, 3690, 9300, 8943, 2255, 4600, &omv, &oma);
	EQ(oma, 3690, "source_limit=0: vendor current");
	EQ(s.top, 0, "source_limit=0: session high cleared");
	/* a new session starts from the floor again */
	s.top = 2400;
	cpfix_sl_new_session(&s);
	cpfix_sl_step(&s, 1, 7850, 4500, 7780, 7781, 700, 0, &omv, &oma);
	EQ(oma, CPFIX_SL_TRACK_FLOOR_MA, "new session: floor, not the old high");
	/* a source that follows, IBUS +250 per 100 mV step (135 W ramp): never held, the
	 * cap stays ahead of IBUS by the margin */
	s = (struct cpfix_sl){ 0 };
	last = 8000;
	ibus = 1500;
	for (i = 0; i < 12; i++) {
		cpfix_sl_step(&s, 1, last + 100, 4500, last, 7900 + i * 90, ibus, i * 1250, &omv, &oma);
		EQ(oma, cpfix_min(4500, ibus + CPFIX_SL_TRACK_MA), "following ramp %d: IBUS + margin", i);
		last = omv;
		ibus += 250;
	}
	EQ(s.mode, CP_SL_FREE, "following ramp: never held");
	EQ(s.holds, 0, "following ramp: no hold");
	/* 20 mV steps with the source saturated (VBUS flat +-20, IBUS +-80 around 2.33 A):
	 * held once 150 mV of requests are visible */
	s = (struct cpfix_sl){ 0 };
	last = 9000;
	for (i = 0; i < 16 && s.mode != CP_SL_HOLD; i++) {
		cpfix_sl_step(&s, 1, last + 20, 4500, last, 8750 + (i & 1 ? 20 : -20),
			      2330 + (i % 3 - 1) * 80, i * 2300, &omv, &oma);
		last = omv;
	}
	EQ(s.mode, CP_SL_HOLD, "20 mV steps, saturated: held");
	LE(i, 12, "20 mV steps, saturated: within 12 requests (%d)", i);
	/* the 02:11 shape: 20 mV steps, VBUS following about half, IBUS creeping: no hold */
	s = (struct cpfix_sl){ 0 };
	last = 9000;
	for (i = 0; i < 40; i++) {
		cpfix_sl_step(&s, 1, last + 20, 4500, last, 8700 + i * 10, 2100 + i * 4, i * 2300, &omv, &oma);
		last = omv;
	}
	EQ(s.holds, 0, "02:11 shape (source following): no hold, only tracking");
	EQ(oma, 2100 + 39 * 4 + CPFIX_SL_TRACK_MA, "02:11 shape: tracked");
}

int main(void)
{
	struct replay r, off;
	int e;

	test_release();
	test_track();

	replay("tests/fixtures/traces/klog_1130.csv", 1, &r, 1);
	printf("klog_1130: %d TUNE requests, %d holds at", r.tune_reqs, r.holds);
	for (int i = 0; i < r.nhold; i++)
		printf(" %d", r.hold_at_ms[i]);
	printf(" s; %d changed, %lu probes, %lu re-holds, %lu drops, longest hold %u ms\n",
	       r.changed, r.probes, r.rehold, r.drops, r.max_hold_ms);
	printf("hold at klog_1130 42612.092: %d, 42685.606: %d, 42742.527: %d, 42840.852: %d\n",
	       hold_at(&r, 42612092), hold_at(&r, 42685606), hold_at(&r, 42742527), hold_at(&r, 42840852));
	LE(1, r.holds, "klog_1130: the saturated TUNE sessions are held");
	/* the 1.58 A ramp soft reset and the first ret 11 (source still following) are not
	 * in a hold; the second ret 11 and the received soft reset (B) are */
	EQ(hold_at(&r, 42612092), 0, "42612.092 soft reset during the ramp: no hold");
	EQ(hold_at(&r, 42685606), 0, "42685.606 ret 11, source still following: no hold");
	EQ(hold_at(&r, 42742527), 1, "42742.527 ret 11 in the 2.32 A plateau: held");
	EQ(hold_at(&r, 42840852), 1, "42840.852 received soft reset in the plateau: held");
	EQ(r.bad_up, 0, "klog_1130: never above the vendor request");
	EQ(r.bad_low, 0, "klog_1130: never below the measured operating point + margin");
	LE(r.max_hold_ms, CPFIX_SL_PROBE_MS + 10000, "klog_1130: every hold re-probes within 60 s (+1 cycle)");
	replay("tests/fixtures/traces/klog_1130.csv", 0, &off, 0);
	EQ(off.changed, 0, "klog_1130 with source_limit=0: vendor requests unchanged");

	EQ(r.bad_track, 0, "klog_1130: outside HOLD the current is the tracking cap");

	replay("tests/fixtures/traces/observe_135w.csv", 1, &r, 1);
	printf("observe_135w: %d TUNE requests, %d holds, %d changed (%d voltage), %lu tracked, "
	       "%d samples above the current sent\n",
	       r.tune_reqs, r.holds, r.changed, r.changed_mv, r.tracked, r.binds);
	LE(10, r.tune_reqs, "135 W: TUNE requests replayed");
	EQ(r.holds, 0, "135 W source follows: no hold");
	EQ(r.changed_mv, 0, "135 W: every request voltage unchanged");
	EQ(r.bad_track, 0, "135 W: current = tracking cap");
	EQ(r.bad_low, 0, "135 W: current never below IBUS + margin");

	replay("tests/fixtures/traces/klog_live_1129.csv", 1, &r, 1);
	printf("klog_live_1129: %d TUNE requests, %d holds, %d changed\n", r.tune_reqs, r.holds, r.changed);
	EQ(r.bad_up + r.bad_low, 0, "klog_live 11-29: invariants");
	printf("hold at 11-29 Event A 180.165: %d, Event B 359.213: %d\n", hold_at(&r, 180165), hold_at(&r, 359213));
	EQ(hold_at(&r, 180165), 0, "11-29 Event A: no hold");
	EQ(hold_at(&r, 359213), 1, "11-29 Event B (counterfactual after the first hold): held");

	replay("tests/fixtures/traces/event_a_1129.csv", 1, &r, 1);
	EQ(r.bad_up + r.bad_low, 0, "Event A 11-29: invariants");
	replay("tests/fixtures/traces/event_b_1129.csv", 1, &r, 1);
	EQ(r.bad_up + r.bad_low, 0, "Event B 11-29: invariants");

	/* 12-03 02:11: no saturation to hold; the request that met the soft reset would
	 * have asked for the IBUS high + margin instead of 3690 mA */
	replay("tests/fixtures/traces/event_c_1203.csv", 1, &r, 1);
	printf("event_c_1203: %d TUNE requests, %d holds, %lu tracked, %d samples above the current sent\n",
	       r.tune_reqs, r.holds, r.tracked, r.binds);
	e = event_index(&r, 297917586);
	LE(0, e, "event_c_1203: the 297917.586 soft reset is replayed");
	if (e >= 0) {
		EQ(r.ev_hold[e], 0, "event_c_1203: source still following, no hold");
		EQ(r.ev_ma[e], 3690, "event_c_1203: the vendor asked for 3690 mA");
		EQ(r.ev_oma[e], r.ev_top[e] + CPFIX_SL_TRACK_MA, "event_c_1203: sent IBUS high + margin");
		LE(r.ev_oma[e], 2700, "event_c_1203: at most 2.7 A instead of 3.69 A");
	}
	EQ(r.bad_up + r.bad_low + r.bad_track, 0, "event_c_1203: invariants");

	/* 12-03 14:28 replug, same source, 40 mV steps. Recorded with 0.2.36 P12 on: the R
	 * rows are what was sent (the device held at 342244 on the vendor's 9210/4500 and
	 * sent 9110/2466), so the hold times here are not the device's; only that the
	 * saturated source is held and the invariants hold with tracking on. */
	replay("tests/fixtures/traces/replug_1203.csv", 1, &r, 1);
	printf("replug_1203: %d TUNE requests, %d holds at", r.tune_reqs, r.holds);
	for (int i = 0; i < r.nhold; i++)
		printf(" %d", r.hold_at_ms[i]);
	printf(" s, %lu tracked\n", r.tracked);
	LE(1, r.holds, "replug_1203: held");
	EQ(r.bad_up + r.bad_low + r.bad_track, 0, "replug_1203: invariants");
	return check_report();
}
