// SPDX-License-Identifier: GPL-2.0
/*
 * Exhaustive Product-FSM Model Checker (BFS + Tarjan SCC) for cpfix.
 *
 * Directly #includes the exact kernel policy & startup headers (cpfix_policy.h and
 * cpfix_startup.h) and explores EVERY reachable joint state across:
 *   - Vendor pdm_main_sm (ENTRY / INIT_VBUS / ENABLE_CP / TUNE / EXIT / STOPPED),
 *     including stale pd_type==4 on dead PD and non-deterministic pdm_vbat_monitor
 *     resurrection (STOPPED -> EXIT with sm_status=1 HOLD).
 *   - TCPC PD link liveness (LIVE / TRANSIENT / DEAD / UNKNOWN when tcpc==NULL).
 *   - cpfix startup_guard session FSM (cpfix_start_step), bounded pd_recovery
 *     (cpfix_pdr_step), source_limit (cpfix_sl_step), and P19/P20 ramp guards.
 *
 * Proves mathematically across all parameter combinations and adversarial fault models:
 *   T1 (Safety)   Dead PD never cuts MT6375 buck powerpath when tcpc is present.
 *   T2 (Liveness) Zero cycles (Tarjan SCCs) under any fault contain powerpath==OFF.
 *   T3 (Safety)   Max powerpath cuts per connection is strictly finite & bounded.
 *   T4 (Safety)   pd_recovery re-attaches <= CPFIX_PDR_CAP (2), <=1 on fast relapse,
 *                 and == 0 on USB SDP/CDP data hosts.
 *   T5 (Liveness) Healthy and transient-recovering chargers reach stable TUNE.
 *   T6 (NegCtrl)  Old 0.2.45 rule (unconditional HOLD, no PD check) IS caught by SCC.
 *   T7 (Replay)   2026-12-24 P0 incident (history_p0.txt) verified end-to-end.
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "check.h"
#include "cpfix_policy.h"
#include "cpfix_startup.h"

enum env_kind {
	ENV_HEALTHY = 0,
	ENV_SNK_READY_DPM_BOOT,		/* pe_state=34/123, pd_conn=1, pe_ready=0 -> pe_ready=1 */
	ENV_DEAD_PD_STALE,		/* 12-24 P0: SNK_DISC + stale pd_type=4 forever */
	ENV_TRANSIENT_THEN_DEAD,	/* handshake stalls then dies into SNK_DISC */
	ENV_TRANSIENT_RECOVER,		/* brief handshake, recovers to LIVE -> must reach TUNE */
	ENV_MID_TUNE_PD_DROP,		/* enters TUNE healthy, then drops LIVE -> SNK_DISC mid-TUNE */
	ENV_LIVE_CP_SC_FAULT,		/* LIVE PD, SC8551 hardware fault 0xcb */
	ENV_LIVE_ENABLE_CP_FAIL,	/* LIVE PD, pumps never switch in ENABLE_CP */
	ENV_LIVE_IMPOSSIBLE_APDO,	/* LIVE PD, APDO ceiling unreachable */
	ENV_LIVE_REQ_FAIL_TRANSIENT,	/* LIVE PD, INIT_VBUS fails with PEBusy(17) forever */
	ENV_RELAPSING_CHARGER,		/* re-attach restores PD, then crashes < 180 s */
	ENV_COUNT
};

static const char *const env_names[ENV_COUNT] = {
	"healthy",
	"snk_ready_dpm_boot",
	"dead_pd_stale",
	"transient_then_dead",
	"transient_recover",
	"mid_tune_pd_drop",
	"live_cp_sc_fault",
	"live_enable_cp_fail",
	"live_impossible_apdo",
	"live_req_fail_transient",
	"relapsing_charger",
};

struct cfg {
	int guard;
	int pdr_on;
	int have_tcpc;
	int usb_data;
	int buggy_0245;		/* negative control: old unconditional HOLD, no PD check */
};

/* Joint Product-FSM state (compact, exact bit-packed key). */
struct fsm_state {
	uint8_t pdm_state;	/* 0=ENTRY, 1=INIT, 2=EN_CP, 3=TUNE, 4=EXIT, 5=STOPPED */
	uint8_t sm_status;	/* 0=CONT, 1=HOLD, 2=EXIT */
	uint8_t powerpath;	/* 0=OFF (draining), 1=ON (5V buck safe) */
	uint8_t cp_en;		/* 0=off, 1=dual_switching */
	uint8_t pd_phase;	/* 0=LIVE, 1=TRANS_0(WAIT_CAP/DPM), 2=TRANS_1, 3=DEAD */
	uint8_t healthy_ticks;	/* 0..2 (2 -> >=10s healthy_ms resets budget, Rule 4) */
	uint8_t init_cnt;	/* 0, 1, 2, 3(=39 exhausted) */
	uint8_t enable_cnt;	/* 0, 1, 2(=4 exhausted) */
	uint8_t req_failed;	/* 0..1 */
	uint8_t req_streak;	/* 0..2 */
	uint8_t fatal_tcpm;	/* 0..1 */
	uint8_t failures;	/* 0..4 */
	uint8_t hard_faults;	/* 0..2 */
	uint8_t trans_waits;	/* 0..2 */
	uint8_t terminated;	/* 0..1 */
	uint8_t pdr_attempts;	/* 0..2 */
	uint8_t pdr_locked;	/* 0..1 */
};

static uint64_t pack_state(const struct fsm_state *s)
{
	uint64_t k = 0;
	k = (k << 3) | (s->pdm_state & 7U);
	k = (k << 2) | (s->sm_status & 3U);
	k = (k << 1) | (s->powerpath & 1U);
	k = (k << 1) | (s->cp_en & 1U);
	k = (k << 2) | (s->pd_phase & 3U);
	k = (k << 2) | (s->healthy_ticks & 3U);
	k = (k << 2) | (s->init_cnt & 3U);
	k = (k << 2) | (s->enable_cnt & 3U);
	k = (k << 1) | (s->req_failed & 1U);
	k = (k << 2) | (s->req_streak & 3U);
	k = (k << 1) | (s->fatal_tcpm & 1U);
	k = (k << 3) | (s->failures & 7U);
	k = (k << 2) | (s->hard_faults & 3U);
	k = (k << 2) | (s->trans_waits & 3U);
	k = (k << 1) | (s->terminated & 1U);
	k = (k << 2) | (s->pdr_attempts & 3U);
	k = (k << 1) | (s->pdr_locked & 1U);
	return k;
}

#define MAX_NODES 16384
#define HASH_SIZE 32768
#define MAX_EDGES 65536

struct edge {
	int to;
	int next;
	uint8_t cut_powerpath;	/* 1 if this transition turns buck powerpath OFF */
	uint8_t dead_pd_cut;	/* 1 if ENTRY->INIT_VBUS cut powerpath while PD was DEAD */
};

static struct fsm_state g_nodes[MAX_NODES];
static uint64_t g_keys[MAX_NODES];
static int g_head[MAX_NODES];
static struct edge g_edges[MAX_EDGES];
static int g_ht_idx[HASH_SIZE];
static int g_n, g_m;

/* Tarjan SCC arrays */
static int t_index[MAX_NODES], t_low[MAX_NODES], t_onstk[MAX_NODES];
static int t_stk[MAX_NODES], t_comp[MAX_NODES], t_comp_sz[MAX_NODES];
static int t_comp_has_pp_off[MAX_NODES], t_comp_has_selfloop[MAX_NODES];
static int t_comp_out[MAX_NODES];
static int t_dfs_n, t_top, t_ncomp;

static void graph_reset(void)
{
	g_n = 0;
	g_m = 0;
	memset(g_ht_idx, -1, sizeof(g_ht_idx));
}

static int graph_intern(const struct fsm_state *s)
{
	uint64_t k = pack_state(s);
	uint32_t h = (uint32_t)((k ^ (k >> 17) ^ (k >> 33)) & (HASH_SIZE - 1));

	while (g_ht_idx[h] != -1) {
		int id = g_ht_idx[h];
		if (g_keys[id] == k)
			return id;
		h = (h + 1) & (HASH_SIZE - 1);
	}
	if (g_n >= MAX_NODES) {
		fprintf(stderr, "FATAL: FSM state table overflow (> %d states)\n", MAX_NODES);
		exit(2);
	}
	int id = g_n++;
	g_nodes[id] = *s;
	g_keys[id] = k;
	g_head[id] = -1;
	g_ht_idx[h] = id;
	return id;
}

static void graph_add_edge(int u, int v, int cut_pp, int dead_cut)
{
	for (int e = g_head[u]; e != -1; e = g_edges[e].next) {
		if (g_edges[e].to == v) {
			g_edges[e].cut_powerpath |= (uint8_t)cut_pp;
			g_edges[e].dead_pd_cut |= (uint8_t)dead_cut;
			return;
		}
	}
	if (g_m >= MAX_EDGES) {
		fprintf(stderr, "FATAL: FSM edge table overflow (> %d edges)\n", MAX_EDGES);
		exit(2);
	}
	g_edges[g_m].to = v;
	g_edges[g_m].next = g_head[u];
	g_edges[g_m].cut_powerpath = (uint8_t)cut_pp;
	g_edges[g_m].dead_pd_cut = (uint8_t)dead_cut;
	g_head[u] = g_m++;
}

static enum cpfix_pd_link map_pd_link(enum env_kind env, const struct cfg *c, const struct fsm_state *s)
{
	if (!c->have_tcpc)
		return CP_PD_UNKNOWN;
	if (s->pd_phase == 0)
		return cpfix_pd_link_classify(1, 1, 1, 1, CPFIX_PE_SNK_READY, 0, 0);
	if (s->pd_phase == 1) {
		if (env == ENV_SNK_READY_DPM_BOOT)
			return cpfix_pd_link_classify(1, 1, 0, 1, CPFIX_PE_SNK_READY, 0, 0);
		return cpfix_pd_link_classify(1, 1, 0, 0, CPFIX_PE_SNK_WAIT_CAP, 500, 0);
	}
	if (s->pd_phase == 2) {
		if (env == ENV_SNK_READY_DPM_BOOT)
			return cpfix_pd_link_classify(1, 1, 0, 1, 123, 500, 0); /* D_UVDM_SEND */
		return cpfix_pd_link_classify(1, 1, 0, 0, CPFIX_PE_SNK_WAIT_CAP, 2500, 0);
	}
	return cpfix_pd_link_classify(1, 1, 0, 0, CPFIX_PE_SNK_DISC, 2000, s->fatal_tcpm);
}

static struct cpfix_start_sample make_sample(enum env_kind env, const struct fsm_state *s)
{
	struct cpfix_start_sample smp;

	memset(&smp, 0, sizeof(smp));
	smp.state = s->pdm_state;
	smp.mode = 1;
	smp.pd_type = 4; /* vendor retains stale pd_type=4 even in SNK_DISC! */
	smp.bypass = 0;
	smp.valid = CP_START_VALID;
	smp.cp_vbat = 3800;
	smp.bms_vbat = 3800;
	smp.vbus = (s->pdm_state == 1 && s->init_cnt == 0) ? 5200 : 8100;
	smp.total_ibus = s->cp_en ? 1200 : 6;
	smp.request = 8100;
	smp.min_request = 3600;
	smp.max_request = 11000;
	smp.low_gap = 400;
	smp.high_gap = 600;
	smp.enabled = s->cp_en ? 3U : 0U;
	smp.init_count = s->init_cnt == 3 ? 39 : s->init_cnt;
	smp.enable_count = s->enable_cnt == 2 ? 4 : s->enable_cnt;
	smp.request_failed = s->req_failed;
	if (s->cp_en) {
		smp.converter[0] = smp.converter[1] = CP_SC_SWITCHING;
	} else {
		smp.converter[0] = smp.converter[1] = (s->pdm_state == 1 && s->init_cnt == 0) ?
						      CP_SC_ERRORLO : 0x00;
	}

	if (env == ENV_LIVE_CP_SC_FAULT && s->pdm_state >= 1 && s->pdm_state <= 3) {
		smp.converter[0] = 0x08; /* CP_SC_FAULT (SS_TIMEOUT / OVP / OCP) */
		smp.converter[1] = 0x08;
	} else if (env == ENV_LIVE_IMPOSSIBLE_APDO && s->pdm_state == 1 && s->init_cnt > 0) {
		smp.vbus = 5200;
		smp.converter[0] = smp.converter[1] = CP_SC_ERRORLO;
		smp.request = 11000;
		smp.max_request = 11000;
	} else if (env == ENV_LIVE_ENABLE_CP_FAIL && s->pdm_state == 2) {
		smp.enabled = 3U;
		smp.converter[0] = smp.converter[1] = 0x00; /* enabled but not switching */
	}
	return smp;
}

/* Generate all outgoing transitions from state u in the Product FSM. */
static void expand_state(enum env_kind env, const struct cfg *c, int u)
{
	struct fsm_state s = g_nodes[u];

	/* 1. STOPPED (terminal 5V buck charging):
	 *    - Non-deterministic pdm_vbat_monitor_workfunc resurrection (EXIT sm_status=1 HOLD)
	 *    - pd_recovery re-attach if PD is dead, pumps off, enabled, not USB data host */
	if (s.pdm_state == 5) {
		/* Self-loop: steady 5V buck charging */
		graph_add_edge(u, u, 0, 0);

		/* Non-deterministic vbat_monitor OVP wake: sets state=4, sm_status=1 (HOLD) */
		struct fsm_state wake = s;
		wake.pdm_state = 4;
		wake.sm_status = 1;
		graph_add_edge(u, graph_intern(&wake), 0, 0);

		/* Non-deterministic vendor INIT_VBUS-timeout EXIT(sm_status=0) wake */
		struct fsm_state wake0 = s;
		wake0.pdm_state = 4;
		wake0.sm_status = 0;
		graph_add_edge(u, graph_intern(&wake0), 0, 0);

		/* pd_recovery Type-C ErrorRecovery: drive real cpfix_pdr_step() directly */
		if (c->have_tcpc && s.pd_phase == 3) {
			struct cpfix_pdr pdr;
			memset(&pdr, 0, sizeof(pdr));
			pdr.attempts = s.pdr_attempts;
			pdr.locked = s.pdr_locked;
			pdr.lost = 1;
			pdr.lost_since = 0;
			int eff_on = c->pdr_on && !c->usb_data;
			/* pumps_off: true in STOPPED (terminated settled >=2s or !cp_en) */
			int pumps_off = (!s.cp_en || s.terminated);
			enum cpfix_pdr_action act = cpfix_pdr_step(&pdr, eff_on, 1, CP_PDR_LOST,
								   pumps_off, CPFIX_PDR_LOST_MS + 1000);
			if (act == CP_PDR_REATTACH) {
				struct fsm_state ra = s;
				ra.pdm_state = 0;
				ra.sm_status = 0;
				ra.powerpath = 1;
				ra.cp_en = 0;
				ra.init_cnt = 0;
				ra.enable_cnt = 0;
				ra.req_failed = 0;
				ra.req_streak = 0;
				ra.fatal_tcpm = 0;
				/* Models cpfix_pdr_work_fn clearing startup_guard even if 25ms
				 * re-attach coalesced pdm_psy_change and bypassed S14. */
				ra.failures = 0;
				ra.hard_faults = 0;
				ra.trans_waits = 0;
				ra.terminated = 0;
				ra.healthy_ticks = 0;
				ra.pdr_attempts = (uint8_t)pdr.attempts;
				if (env == ENV_RELAPSING_CHARGER) {
					/* Restores then crashes within 60 s (< 180 s) -> real cpfix_pdr_step locks */
					cpfix_pdr_step(&pdr, eff_on, 1, CP_PDR_READY, 0, CPFIX_PDR_LOST_MS + 5000);
					cpfix_pdr_step(&pdr, eff_on, 1, CP_PDR_LOST, 1, CPFIX_PDR_LOST_MS + 65000);
					ra.pdr_locked = (uint8_t)pdr.locked;
					ra.pd_phase = 3;
				} else {
					ra.pd_phase = 3;
				}
				graph_add_edge(u, graph_intern(&ra), 0, 0);
			}
		}
		return;
	}

	/* 2. Active pdm_main_sm tick: S1 resets req_failed/streak on ENTRY (state==0) */
	if (s.pdm_state == 0) {
		s.req_failed = 0;
		s.req_streak = 0;
	}

	/* S6: run exact kernel startup_guard decision */
	struct cpfix_start_sample smp = make_sample(env, &s);
	enum cpfix_pd_link link = map_pd_link(env, c, &s);
	struct cpfix_start_session sess = {
		.failures = s.failures,
		.hard_faults = s.hard_faults,
		.transient_waits = s.trans_waits,
		.terminated = s.terminated,
		.healthy_ms = s.healthy_ticks * 5000,
	};
	struct cpfix_start_verdict v;

	if (c->buggy_0245) {
		/* Exact old 0.2.45 behavior (negative control): no PD check, infinite HOLD */
		v.action = cpfix_start_decide(&smp);
		v.ovr = (c->guard && v.action == CP_START_RECOVER) ? CP_OVR_HOLD_EXIT : CP_OVR_NONE;
		v.retry_delay_ms = 0;
		if (v.ovr == CP_OVR_HOLD_EXIT && sess.failures < 3)
			sess.failures++;
	} else {
		v = cpfix_start_step(&sess, &smp, c->guard, (int)link, s.sm_status, 5000);
	}

	struct fsm_state next = s;
	next.failures = (uint8_t)(sess.failures > 4 ? 4 : sess.failures);
	next.hard_faults = (uint8_t)(sess.hard_faults > 2 ? 2 : sess.hard_faults);
	next.trans_waits = (uint8_t)(sess.transient_waits > 2 ? 2 : sess.transient_waits);
	next.terminated = (uint8_t)(sess.terminated ? 1 : 0);
	next.healthy_ticks = (uint8_t)(sess.healthy_ms >= CP_START_HEALTHY_RESET_MS ? 2 :
				       sess.healthy_ms >= 5000 ? 1 : 0);

	/* Advance environment PD phase on transient/boot scenarios */
	if (env == ENV_TRANSIENT_THEN_DEAD && (next.pd_phase == 1 || next.pd_phase == 2))
		next.pd_phase++;
	else if (env == ENV_TRANSIENT_RECOVER && next.pd_phase == 1)
		next.pd_phase = 0; /* recovers to LIVE */
	else if (env == ENV_SNK_READY_DPM_BOOT && next.pd_phase == 1)
		next.pd_phase = 2; /* SNK_READY(pe_ready=0) -> D_UVDM_SEND(pe_ready=0) */
	else if (env == ENV_SNK_READY_DPM_BOOT && next.pd_phase == 2)
		next.pd_phase = 0; /* dpm_reaction_update_pe_ready sets pe_ready=1 -> LIVE */

	int dispatch_state = s.pdm_state;
	if (v.ovr == CP_OVR_HOLD_EXIT) {
		next.sm_status = 1;
		next.pdm_state = 4;
		dispatch_state = 4;
	} else if (v.ovr == CP_OVR_TERM_EXIT) {
		next.sm_status = 2;
		if (s.pdm_state != 4) {
			next.pdm_state = 4;
			dispatch_state = 4;
		}
	} else if (v.ovr == CP_OVR_ENTRY_WAIT) {
		/* Vendor switch default (W9=5): keeps state=0, powerpath=1, no PD call */
		graph_add_edge(u, graph_intern(&next), 0, 0);
		return;
	}

	/* 3. Execute vendor pdm_main_sm switch(dispatch_state) */
	if (dispatch_state == 0) {
		/* ENTRY: vendor pdm_check_condition ignores dead TCPC (stale pd_type==4),
		 * disables MT6375 buck powerpath (0x1ed4), transitions to INIT_VBUS(1). */
		int dead_cut = (s.pd_phase == 3);
		next.pdm_state = 1;
		next.powerpath = 0;
		next.init_cnt = 0;
		next.enable_cnt = 0;
		graph_add_edge(u, graph_intern(&next), 1, dead_cut);
	} else if (dispatch_state == 1) {
		/* INIT_VBUS: sends PD request (S10/S11) */
		int raw_code = 0, pd_ret = 0;
		if (s.pd_phase == 3) {
			raw_code = (s.init_cnt == 0) ? -16 : 25;
			pd_ret = 4;
		} else if (s.pd_phase == 1 || s.pd_phase == 2 ||
			   env == ENV_LIVE_REQ_FAIL_TRANSIENT) {
			raw_code = 17; /* PEBusy */
			pd_ret = 4;
		}

		if (pd_ret != 0) {
			int streak = next.req_streak;
			if (cpfix_tcpm_is_fatal(raw_code))
				next.fatal_tcpm = 1;
			next.req_failed = (uint8_t)cpfix_start_pd_fail_next(1, pd_ret, raw_code, 0, &streak);
			next.req_streak = (uint8_t)(streak > 2 ? 2 : streak);
			if (next.init_cnt < 3)
				next.init_cnt++;
			/* Without startup_guard, real vendor INIT_VBUS timeout leaves sm_status=0! */
			if (!c->guard && next.init_cnt == 3) {
				next.pdm_state = 4;
				next.sm_status = 0;
			}
			graph_add_edge(u, graph_intern(&next), 0, 0);
		} else if (env == ENV_LIVE_IMPOSSIBLE_APDO) {
			if (next.init_cnt < 3)
				next.init_cnt++;
			if (!c->guard && next.init_cnt == 3) {
				next.pdm_state = 4;
				next.sm_status = 0;
			}
			graph_add_edge(u, graph_intern(&next), 0, 0);
		} else if (s.init_cnt == 0) {
			next.init_cnt = 1;
			graph_add_edge(u, graph_intern(&next), 0, 0);
		} else {
			/* Window ready -> ENABLE_CP */
			next.pdm_state = 2;
			next.enable_cnt = 0;
			graph_add_edge(u, graph_intern(&next), 0, 0);
		}
	} else if (dispatch_state == 2) {
		/* ENABLE_CP */
		if (env == ENV_LIVE_ENABLE_CP_FAIL) {
			if (next.enable_cnt < 2)
				next.enable_cnt++;
			else if (!c->guard) {
				next.pdm_state = 4;
				next.sm_status = 2; /* vendor terminal EXIT at enable_cnt==5 */
			}
			graph_add_edge(u, graph_intern(&next), 0, 0);
		} else {
			next.cp_en = 1;
			next.pdm_state = 3;
			graph_add_edge(u, graph_intern(&next), 0, 0);
		}
	} else if (dispatch_state == 3) {
		/* TUNE: steady charging, or mid-TUNE PD drop to SNK_DISC */
		if (env == ENV_MID_TUNE_PD_DROP && next.pd_phase == 0) {
			struct fsm_state drop = next;
			drop.pd_phase = 3; /* hard reset -> SNK_DISC mid-TUNE */
			drop.fatal_tcpm = 1;
			drop.req_failed = 1;
			graph_add_edge(u, graph_intern(&drop), 0, 0);
		} else {
			graph_add_edge(u, graph_intern(&next), 0, 0);
		}
	} else if (dispatch_state == 4) {
		/* EXIT: disables pumps, restores MT6375 powerpath=ON */
		next.cp_en = 0;
		next.powerpath = 1;
		next.init_cnt = 0;
		next.enable_cnt = 0;
		if (next.sm_status == 2) {
			next.pdm_state = 5; /* STOPPED: returns at 0x2130 without requeue */
		} else if (next.sm_status == 1) {
			next.pdm_state = 0; /* HOLD: restarts ENTRY */
			next.sm_status = 0;
		} else {
			/* Real vendor sm_status==0 bug: requeues EXIT(4) with powerpath=1 */
			next.pdm_state = 4;
		}
		graph_add_edge(u, graph_intern(&next), 0, 0);
	}
}

/* Iterative Tarjan SCC over the entire reachable graph */
static void run_tarjan(void)
{
	static int call_u[MAX_NODES], call_e[MAX_NODES];
	int sp = 0;

	t_dfs_n = 0;
	t_top = 0;
	t_ncomp = 0;
	for (int i = 0; i < g_n; i++) {
		t_index[i] = -1;
		t_low[i] = 0;
		t_onstk[i] = 0;
		t_comp[i] = -1;
	}

	for (int start = 0; start < g_n; start++) {
		if (t_index[start] != -1)
			continue;
		call_u[sp] = start;
		call_e[sp] = g_head[start];
		t_index[start] = t_low[start] = t_dfs_n++;
		t_stk[t_top++] = start;
		t_onstk[start] = 1;
		sp++;

		while (sp > 0) {
			int u = call_u[sp - 1];
			int e = call_e[sp - 1];
			if (e != -1) {
				call_e[sp - 1] = g_edges[e].next;
				int w = g_edges[e].to;
				if (t_index[w] == -1) {
					t_index[w] = t_low[w] = t_dfs_n++;
					t_stk[t_top++] = w;
					t_onstk[w] = 1;
					call_u[sp] = w;
					call_e[sp] = g_head[w];
					sp++;
				} else if (t_onstk[w] && t_index[w] < t_low[u]) {
					t_low[u] = t_index[w];
				}
			} else {
				sp--;
				if (sp > 0) {
					int p = call_u[sp - 1];
					if (t_low[u] < t_low[p])
						t_low[p] = t_low[u];
				}
				if (t_low[u] == t_index[u]) {
					int cid = t_ncomp++;
					t_comp_sz[cid] = 0;
					t_comp_has_pp_off[cid] = 0;
					t_comp_has_selfloop[cid] = 0;
					t_comp_out[cid] = 0;
					while (1) {
						int w = t_stk[--t_top];
						t_onstk[w] = 0;
						t_comp[w] = cid;
						t_comp_sz[cid]++;
						if (g_nodes[w].powerpath == 0)
							t_comp_has_pp_off[cid] = 1;
						if (w == u)
							break;
					}
				}
			}
		}
	}

	for (int u = 0; u < g_n; u++) {
		int cu = t_comp[u];
		for (int e = g_head[u]; e != -1; e = g_edges[e].next) {
			int v = g_edges[e].to;
			int cv = t_comp[v];
			if (u == v)
				t_comp_has_selfloop[cu] = 1;
			if (cu != cv)
				t_comp_out[cu]++;
		}
	}
}

struct check_result {
	int states;
	int dead_pd_cuts;
	int pp_off_cycles;
	int unsafe_term_sccs;
	int max_cuts;
	int max_pdr_attempts;
	int reached_tune;
};

static struct check_result verify_scenario(enum env_kind env, const struct cfg *c)
{
	struct fsm_state init;
	struct check_result res = { 0 };
	static int bfs_q[MAX_NODES];
	static int max_cut_dp[MAX_NODES];
	int qh = 0, qt = 0;

	graph_reset();
	memset(&init, 0, sizeof(init));
	init.pdm_state = 0; /* ENTRY */
	init.powerpath = 1; /* buck ON before ENTRY */
	if (env == ENV_DEAD_PD_STALE || env == ENV_RELAPSING_CHARGER)
		init.pd_phase = 3;
	else if (env == ENV_TRANSIENT_THEN_DEAD || env == ENV_TRANSIENT_RECOVER ||
		 env == ENV_SNK_READY_DPM_BOOT)
		init.pd_phase = 1;
	else
		init.pd_phase = 0;

	int s0 = graph_intern(&init);
	bfs_q[qt++] = s0;
	while (qh < qt) {
		int u = bfs_q[qh++];
		int prev_n = g_n;
		expand_state(env, c, u);
		for (int id = prev_n; id < g_n; id++)
			bfs_q[qt++] = id;
	}

	run_tarjan();
	res.states = g_n;

	for (int u = 0; u < g_n; u++) {
		if (g_nodes[u].pdm_state == 3 && g_nodes[u].cp_en == 1)
			res.reached_tune = 1;
		if (g_nodes[u].pdr_attempts > res.max_pdr_attempts)
			res.max_pdr_attempts = g_nodes[u].pdr_attempts;
		for (int e = g_head[u]; e != -1; e = g_edges[e].next)
			if (g_edges[e].dead_pd_cut)
				res.dead_pd_cuts++;
	}

	for (int cid = 0; cid < t_ncomp; cid++) {
		int is_cycle = (t_comp_sz[cid] > 1) || t_comp_has_selfloop[cid];
		if (is_cycle && t_comp_has_pp_off[cid])
			res.pp_off_cycles++;
		if (t_comp_out[cid] == 0 && t_comp_has_pp_off[cid])
			res.unsafe_term_sccs++;
	}

	/* Bounded max powerpath cuts (Bellman-Ford on acyclic cut transitions) */
	for (int i = 0; i < g_n; i++)
		max_cut_dp[i] = -1;
	max_cut_dp[s0] = 0;
	if (res.pp_off_cycles == 0) {
		for (int iter = 0; iter < g_n; iter++) {
			int changed = 0;
			for (int u = 0; u < g_n; u++) {
				if (max_cut_dp[u] < 0)
					continue;
				for (int e = g_head[u]; e != -1; e = g_edges[e].next) {
					int v = g_edges[e].to;
					int cand = max_cut_dp[u] + g_edges[e].cut_powerpath;
					if (cand > max_cut_dp[v]) {
						max_cut_dp[v] = cand;
						changed = 1;
					}
				}
			}
			if (!changed)
				break;
		}
		for (int i = 0; i < g_n; i++)
			if (max_cut_dp[i] > res.max_cuts)
				res.max_cuts = max_cut_dp[i];
	} else {
		res.max_cuts = 999999; /* unbounded livelock */
	}
	return res;
}

static void test_exhaustive_product_fsm(void)
{
	int total_runs = 0, total_states = 0;

	/* Exhaustively sweep all 16 config combinations x all 11 environments */
	for (int env = 0; env < ENV_COUNT; env++) {
		int is_fault = (env != ENV_HEALTHY && env != ENV_TRANSIENT_RECOVER &&
				env != ENV_SNK_READY_DPM_BOOT);
		for (int guard = 0; guard <= 1; guard++)
		for (int pdr_on = 0; pdr_on <= 1; pdr_on++)
		for (int have_tcpc = 0; have_tcpc <= 1; have_tcpc++)
		for (int usb_data = 0; usb_data <= 1; usb_data++) {
			struct cfg c = { guard, pdr_on, have_tcpc, usb_data, 0 };
			struct check_result r = verify_scenario((enum env_kind)env, &c);
			total_runs++;
			total_states += r.states;

			/* T1: With guard=1 & tcpc present, DEAD PD NEVER cuts buck powerpath */
			if (guard && have_tcpc)
				EQ(r.dead_pd_cuts, 0, "%s (g=%d pdr=%d tcpc=%d usb=%d): zero dead-PD buck cuts",
				   env_names[env], guard, pdr_on, have_tcpc, usb_data);

			/* T2: Under ANY persistent fault with guard=1, ZERO powerpath-OFF cycles (SCCs) */
			if (is_fault && guard) {
				EQ(r.pp_off_cycles, 0, "%s (g=1 pdr=%d tcpc=%d usb=%d): zero powerpath-OFF SCCs",
				   env_names[env], pdr_on, have_tcpc, usb_data);
				EQ(r.unsafe_term_sccs, 0, "%s (g=1 pdr=%d tcpc=%d usb=%d): every terminal SCC has buck ON",
				   env_names[env], pdr_on, have_tcpc, usb_data);
				/* T3: Strict upper bound on total buck cuts per connection */
				int bound = (CP_START_MAX_FAILURES + 1) * (1 + (pdr_on && !usb_data ? CPFIX_PDR_CAP : 0));
				LE(r.max_cuts, bound, "%s (g=1 pdr=%d tcpc=%d usb=%d): bounded buck cuts (%d <= %d)",
				   env_names[env], pdr_on, have_tcpc, usb_data, r.max_cuts, bound);
			}

			/* T4: Strict pd_recovery bounds */
			LE(r.max_pdr_attempts, CPFIX_PDR_CAP, "%s: pdr attempts <= CAP", env_names[env]);
			if (!pdr_on || usb_data || !have_tcpc)
				EQ(r.max_pdr_attempts, 0, "%s: zero pdr reattaches when off/usb_data/no_tcpc", env_names[env]);
			if (env == ENV_RELAPSING_CHARGER && pdr_on && !usb_data && have_tcpc && guard)
				LE(r.max_pdr_attempts, 1, "relapsing charger locked out after 1 attempt");

			/* T5: Liveness — healthy, DPM boot, transient-recover, and mid-tune drop reach TUNE */
			if (env == ENV_HEALTHY || env == ENV_TRANSIENT_RECOVER ||
			    env == ENV_SNK_READY_DPM_BOOT || env == ENV_MID_TUNE_PD_DROP)
				EQ(r.reached_tune, 1, "%s (g=%d tcpc=%d): reaches TUNE", env_names[env], guard, have_tcpc);
		}
	}

	/* T6 (Negative Control): prove our Tarjan SCC verifier catches the 0.2.45 livelock! */
	{
		struct cfg old_0245 = { .guard = 1, .pdr_on = 0, .have_tcpc = 1, .usb_data = 0, .buggy_0245 = 1 };
		struct check_result bad = verify_scenario(ENV_DEAD_PD_STALE, &old_0245);
		LE(1, bad.pp_off_cycles, "negative control: 0.2.45 dead-PD livelock caught by SCC (%d cycles)",
		   bad.pp_off_cycles);
		LE(1, bad.dead_pd_cuts, "negative control: 0.2.45 dead-PD buck cut caught (%d edges)",
		   bad.dead_pd_cuts);
	}

	printf("exhaustive Product-FSM verified: %d (env x cfg) models, %d total reachable states, 0 livelocks\n",
	       total_runs, total_states);
}

/* T7: Replay exact 2026-12-24 P0 incident (history_p0.txt 129439..131497 s) */
static void test_p0_20261224_replay(void)
{
	struct cpfix_sl sl = { 0 };
	struct cpfix_start_session sess = { 0 };
	struct cpfix_start_sample smp;
	int omv, oma;

	/* 129459.888 s: tibus=1985 mA, vbat=4251 mV (diff=189), req=8980, mvbus=8681 (sag=299).
	 * 0.2.45 boosted diff=189 -> 401 (step=+5, +100 mV -> 9080 mV OCP).
	 * 0.2.46 MUST leave diff=189 untouched (stock step=+1, +20 mV). */
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 0, 1985, 8980 - 8681, 4440 - 4251, 20), 189,
	   "12-24 129459.888: P19 stands down at 1985 mA / 299 mV sag (no +100 mV slam)");
	EQ(cpfix_ibat_ramp_diff(1, 1, 0, 0, 0, 1985, 8980 - 8681, 9720 - 3296), 9720 - 3296,
	   "12-24 129459.888: P20 stands down at 1985 mA / 299 mV sag");

	/* Even at low current (600 mA, sag=100 mV), P19 NEVER boosts to step=5 (401); max is 201 (+2) */
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 0, 600, 100, 189, 20), 201,
	   "low-current high-vbat boosts to undamped step=2 (+40 mV), never +5");
	EQ(cpfix_ibat_ramp_diff(1, 1, 0, 0, 0, 600, 100, 2400), 4001,
	   "low-FCC 20W start boosts to undamped step=2 (+40 mV), never +5");

	/* If P11b tolerates a soft reset at 9080 mV, P12 records ceiling 9040 mV and preserves it
	 * across TUNE exit until S14 detach, and P19/P20 stay disabled (sreset_seen=1). */
	cpfix_sl_record_sreset(&sl, 9080);
	EQ(sl.sreset_ceil_mv, 9040, "P11b soft reset sets ceiling 9080 - 40 = 9040 mV");
	cpfix_sl_new_session(&sl);
	EQ(sl.sreset_ceil_mv, 9040, "sreset ceiling survives TUNE restart on same charger");
	cpfix_sl_step(&sl, 1, 9080, 4500, 8980, 8681, 1985, 129461000U, &omv, &oma);
	EQ(omv, 9040, "P12 clamps next request to <= sreset_ceil_mv");
	EQ(cpfix_vbat_ramp_diff(1, 1, 0, 0, 1, 600, 50, 150, 20), 150,
	   "sreset_seen=1 keeps P19 disabled for the rest of this connection");
	cpfix_sl_new_connection(&sl);
	EQ(sl.sreset_ceil_mv, 0, "S14 detach clears sreset ceiling for next charger");

	/* 129460..131497 s: TCPC dropped to SNK_DISC (29), pe_ready=0, pd_conn=0, pd_recovery=0.
	 * S6 sees CP_PD_DEAD -> immediately terminates with CP_OVR_TERM_EXIT (sm_status=2),
	 * and all 96 subsequent ENTRY / vbat_monitor wakeups produce ZERO buck cuts. */
	memset(&smp, 0, sizeof(smp));
	smp.state = 0; smp.mode = 1; smp.pd_type = 4; smp.valid = CP_START_VALID;
	enum cpfix_pd_link dead = cpfix_pd_link_classify(1, 1, 0, 0, CPFIX_PE_SNK_DISC, 1500, 1);
	EQ(dead, CP_PD_DEAD, "SNK_DISC with fatal TCPM / 1.5 s classifies as CP_PD_DEAD");
	struct cpfix_start_verdict v = cpfix_start_step(&sess, &smp, 1, dead, 0, 1000);
	EQ(v.ovr, CP_OVR_TERM_EXIT, "12-24 dead PD: ENTRY immediately forces terminal EXIT (2)");
	EQ(sess.terminated, 1, "12-24 dead PD: session latched terminated");

	int cuts = 0;
	for (int i = 0; i < 96; i++) {
		smp.state = (i & 1) ? 0 : 4; /* alternate ENTRY and vbat_monitor EXIT(HOLD=1) */
		v = cpfix_start_step(&sess, &smp, 1, dead, 1, 1000);
		if (v.ovr != CP_OVR_TERM_EXIT)
			cuts++;
	}
	EQ(cuts, 0, "12-24 96x wakeups: 0 buck powerpath cuts (was 96 cuts / 34 min drain)");
}

int main(void)
{
	test_exhaustive_product_fsm();
	test_p0_20261224_replay();
	return check_report();
}
