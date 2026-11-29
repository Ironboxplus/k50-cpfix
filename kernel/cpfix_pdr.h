/* SPDX-License-Identifier: GPL-2.0 */
/*
 * Included by cpfix.c after the hooks. PD recovery backstop (cpfix_pdr_step in
 * cpfix_policy.h): when the policy engine stays not ready after a connection that
 * had a PPS contract, and both pumps are off, send one DPM Hard Reset, the request
 * mtk_pd_adapter:pd_send_hardreset and `echo 5 > pd_test` make. Process context
 * only: the inquiry runs in the 2 s poll, the blocking hard reset (up to 3.5 s in
 * tcpm_put_tcp_dpm_event_bk) in its own work item. No kprobe is involved. The
 * poll stops while no charger is attached; a tcpc notifier restarts it.
 */

/* tcpc_class prototypes and cpfix_tcpc are declared in cpfix.c (P11c reads it too) */
#define CPFIX_TCPC_NAME "type_c_port0"	/* mtk_pd_adapter_probe uses the same name */

static struct work_struct cpfix_pdr_work;
static DEFINE_MUTEX(cp_pdr_lock);	/* poll, work and sysfs: process context */
static struct {
	struct cpfix_pdr s;
	unsigned long detaches;		/* last seen cp_start.detaches */
	int apdo_seen, pumps_off, attach, pe_ready, pd_connected, pe_state;
	bool sampled, lookup_logged, ret_valid;
	unsigned long stamp;
	int last_ret;
} cp_pdr;

static void cpfix_pdr_work_fn(struct work_struct *work)
{
	int ret = tcpm_dpm_pd_hard_reset(cpfix_tcpc, NULL);

	mutex_lock(&cp_pdr_lock);
	cp_pdr.last_ret = ret;
	cp_pdr.ret_valid = true;
	mutex_unlock(&cp_pdr_lock);
	pr_warn("pd_recovery: hard reset returned %d\n", ret);
}

/* Any Type-C / PD notification (attach first of all) restarts a stopped poll at
 * once, so the temperature cache is fresh when charging starts. srcu chain:
 * process context. A poll already queued keeps its time. */
static int cpfix_tcp_notify(struct notifier_block *nb, unsigned long event, void *data)
{
	cpfix_wake();
	return NOTIFY_OK;
}

static struct notifier_block cpfix_tcp_nb = { .notifier_call = cpfix_tcp_notify };
static bool cpfix_tcp_nb_ok;

/*
 * One poll; returns 1 while the 2 s poll should go on (cpfix_poll_keep). The PE
 * is read only while attached in a connection that had pd_type 4 (cpfix_pdr_watch).
 */
static int cpfix_pdr_poll(void)
{
	unsigned long irq, detaches, restored, not_restored;
	bool published;
	int pd_type, enabled, attach, pe_ready = 0, on, watch, ret;
	unsigned int now = jiffies_to_msecs(jiffies);
	enum cpfix_pdr_action act;

	if (!cpfix_tcpc) {
		WRITE_ONCE(cpfix_tcpc, tcpc_dev_get_by_name(CPFIX_TCPC_NAME));
		if (!cpfix_tcpc) {
			if (!cp_pdr.lookup_logged)
				pr_warn("pd_recovery: %s not found, retrying
", CPFIX_TCPC_NAME);
			cp_pdr.lookup_logged = true;
			return cpfix_poll_keep(0, 0, -1);
		}
		pr_info("pd_recovery: %s found
", CPFIX_TCPC_NAME);
	}
	if (!cpfix_tcp_nb_ok) {
		/* all four notifier types, as mtk_pd_adapter_probe registers (flags 0xf) */
		ret = register_tcp_dev_notifier(cpfix_tcpc, &cpfix_tcp_nb, CPFIX_TCP_NOTIFY_ALL);
		cpfix_tcp_nb_ok = !ret;
		if (ret)
			pr_warn("poll: register_tcp_dev_notifier: %d, polling continuously
", ret);
	}
	/* the latest S6 sample of the PDM and the S14 detach count */
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	detaches = cp_start.detaches;
	published = cp_start.published_available;
	pd_type = cp_start.published.pd_type;
	enabled = cp_start.published.enabled;
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	attach = tcpm_inquire_typec_attach_state(cpfix_tcpc);
	on = READ_ONCE(cp_enable) && READ_ONCE(cp_pd_recovery);

	mutex_lock(&cp_pdr_lock);
	if (detaches != cp_pdr.detaches) {
		cp_pdr.detaches = detaches;
		cp_pdr.apdo_seen = 0;
		cpfix_pdr_new_connection(&cp_pdr.s);
	}
	if (published && pd_type == 4)	/* the PDM's PE_READY_SNK_APDO, as for the guard */
		cp_pdr.apdo_seen = 1;
	cp_pdr.pumps_off = published && !enabled;
	cp_pdr.attach = attach;
	watch = cpfix_pdr_watch(attach, cp_pdr.apdo_seen);
	if (watch) {
		pe_ready = tcpm_inquire_pd_pe_ready(cpfix_tcpc);
		cp_pdr.pe_ready = pe_ready;
		cp_pdr.pd_connected = tcpm_inquire_pd_connected(cpfix_tcpc);
		cp_pdr.pe_state = tcpm_inquire_pd_state_curr(cpfix_tcpc);
		cp_pdr.sampled = true;
		cp_pdr.stamp = jiffies;
	}
	restored = cp_pdr.s.restored;
	not_restored = cp_pdr.s.not_restored;
	/* not watched: nothing to recover; a pending result still times out */
	act = cpfix_pdr_step(&cp_pdr.s, on, cp_pdr.apdo_seen,
			     watch ? cpfix_pdr_link(attach, pe_ready) : CP_PDR_GONE,
			     cp_pdr.pumps_off, now);
	if (cp_pdr.s.restored != restored)
		pr_info("pd_recovery: PE ready %u ms after the hard reset
", cp_pdr.s.last_restore_ms);
	if (cp_pdr.s.not_restored != not_restored)
		pr_warn("pd_recovery: PE still not ready %u ms after the hard reset
",
			CPFIX_PDR_WINDOW_MS);
	if (act == CP_PDR_HARD_RESET) {
		pr_warn("pd_recovery: PE not ready for %u ms after a PPS contract, pumps off, "
			"pe_state %d: hard reset %d of this connection
",
			now - cp_pdr.s.lost_since, cp_pdr.pe_state, cp_pdr.s.attempts);
		queue_work(system_long_wq, &cpfix_pdr_work);
	}
	mutex_unlock(&cp_pdr_lock);
	return cpfix_poll_keep(1, cpfix_tcp_nb_ok, attach);
}

static ssize_t pd_recovery_show(struct kobject *kobj, struct kobj_attribute *attr, char *buf)
{
	unsigned int now = jiffies_to_msecs(jiffies);
	ssize_t n;

	mutex_lock(&cp_pdr_lock);
	n = scnprintf(buf, PAGE_SIZE,
		"on=%d tcpc=%d attach=%d pe_ready=%d pd_connected=%d pe_state=%d apdo_seen=%d "
		"pumps_off=%d lost_ms=%ld attempts=%d hard_resets=%lu restored=%lu not_restored=%lu "
		"pending=%d ret_valid=%d last_ret=%d last_age_ms=%ld last_restore_ms=%u sample_age_ms=%ld "
		"polling=%d tcp_notifier=%d\n",
		READ_ONCE(cp_enable) && READ_ONCE(cp_pd_recovery), cpfix_tcpc != NULL,
		cp_pdr.attach, cp_pdr.pe_ready, cp_pdr.pd_connected, cp_pdr.pe_state,
		cp_pdr.apdo_seen, cp_pdr.pumps_off,
		cp_pdr.s.lost ? (long)(now - cp_pdr.s.lost_since) : -1L, cp_pdr.s.attempts,
		cp_pdr.s.hard_resets, cp_pdr.s.restored, cp_pdr.s.not_restored, cp_pdr.s.pending,
		cp_pdr.ret_valid, cp_pdr.last_ret,
		cp_pdr.s.have_last ? (long)(now - cp_pdr.s.last_ms) : -1L, cp_pdr.s.last_restore_ms,
		cp_pdr.sampled ? (long)jiffies_to_msecs(jiffies - cp_pdr.stamp) : -1L,
		READ_ONCE(cpfix_polling), cpfix_tcp_nb_ok);
	mutex_unlock(&cp_pdr_lock);
	return n;
}
