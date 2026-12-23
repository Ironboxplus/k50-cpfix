/* SPDX-License-Identifier: GPL-2.0 */
/*
 * Included by cpfix.c after the hooks. PD recovery backstop (cpfix_pdr_step in
 * cpfix_policy.h): when the policy engine stays not ready after a connection that
 * had a PPS contract, and both pumps are off, re-attach the port once: Type-C
 * ErrorRecovery through tcpm_typec_error_recovery (CC open 25 ms, the source sees a
 * detach and drops VBUS, then a fresh attach and PD from the start), what a replug
 * does. Process context only: the inquiry runs in the 2 s poll, the call (takes the
 * typec mutex, does not wait for the PE) in its own work item outside cp_pdr_lock,
 * because the detach it causes notifies power supplies. No kprobe is involved. The
 * poll stops while no charger is attached; a power_supply notifier restarts it.
 */

/* tcpc_class prototypes and cpfix_tcpc are declared in cpfix.c (P11c reads it too) */
#define CPFIX_TCPC_NAME "type_c_port0"	/* mtk_pd_adapter_probe uses the same name */

static struct work_struct cpfix_pdr_work;
static DEFINE_MUTEX(cp_pdr_lock);	/* poll, work and sysfs: process context */
static struct {
	struct cpfix_pdr s;
	unsigned long detaches;		/* last seen cp_start.detaches */
	int apdo_seen, pumps_off, attach, pe_ready, pd_connected, pe_state, usb_data;
	bool sampled, lookup_logged, ret_valid;
	unsigned long stamp;
	int last_ret;
} cp_pdr;

/* Process context: never trigger Type-C ErrorRecovery on an active PC/ADB data host.
 * On MTK K50, "usb" (mt_usb_get_property) rejects properties > 17 with -EINVAL, while
 * "mtk_charger_type" (mt6375-chg) serves POWER_SUPPLY_PROP_USB_TYPE and _TYPE directly;
 * fall back to refreshing "usb" ONLINE and inspecting psy->desc->type if needed. */
static int cpfix_pdr_usb_data_host(void)
{
	union power_supply_propval v;
	struct power_supply *psy;
	int data = 0, got = 0;

	psy = power_supply_get_by_name("mtk_charger_type");
	if (psy) {
		if (!power_supply_get_property(psy, POWER_SUPPLY_PROP_USB_TYPE, &v)) {
			got = 1;
			if (v.intval == POWER_SUPPLY_USB_TYPE_SDP ||
			    v.intval == POWER_SUPPLY_USB_TYPE_CDP)
				data = 1;
		} else if (!power_supply_get_property(psy, POWER_SUPPLY_PROP_TYPE, &v)) {
			got = 1;
			if (v.intval == POWER_SUPPLY_TYPE_USB ||
			    v.intval == POWER_SUPPLY_TYPE_USB_CDP)
				data = 1;
		}
		power_supply_put(psy);
		if (got)
			return data;
	}
	psy = power_supply_get_by_name("usb");
	if (psy) {
		if (!power_supply_get_property(psy, POWER_SUPPLY_PROP_ONLINE, &v) &&
		    v.intval > 0 && psy->desc &&
		    (psy->desc->type == POWER_SUPPLY_TYPE_USB ||
		     psy->desc->type == POWER_SUPPLY_TYPE_USB_CDP))
			data = 1;
		power_supply_put(psy);
	}
	return data;
}

static void cpfix_pdr_work_fn(struct work_struct *work)
{
	unsigned long irq;
	int ret = tcpm_typec_error_recovery(cpfix_tcpc);

	/* Fast 25 ms CC-open re-attach can coalesce pdm_psy_change so S14 never fires;
	 * clear startup_guard's terminated latch here without touching detaches. */
	if (ret == 0) {
		raw_spin_lock_irqsave(&cp_start_lock, irq);
		cpfix_start_session_reset(&cp_start.sess);
		cp_start.unready_active = false;
		cp_start.fatal_tcpm_seen = false;
		cp_start.published_terminated = false;
		raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	}
	mutex_lock(&cp_pdr_lock);
	cp_pdr.last_ret = ret;
	cp_pdr.ret_valid = true;
	mutex_unlock(&cp_pdr_lock);
	pr_warn("pd_recovery: re-attach (Type-C error recovery) returned %d\n", ret);
}

/*
 * One poll of the PD recovery backstop (the work decides whether to poll again). The PE
 * is read only while attached in a connection that had pd_type 4 (cpfix_pdr_watch).
 */
static void cpfix_pdr_poll(void)
{
	unsigned long irq, detaches, restored, not_restored, pub_age_ms = 0;
	bool published, terminated;
	int pd_type, enabled, attach, pe_ready = 0, on, watch, usb_data;
	unsigned int now = jiffies_to_msecs(jiffies);
	enum cpfix_pdr_action act;

	if (!READ_ONCE(cpfix_tcpc)) {
		struct tcpc_device *t = tcpc_dev_get_by_name(CPFIX_TCPC_NAME);

		if (!t) {
			if (!cp_pdr.lookup_logged)
				pr_warn("pd_recovery: %s not found, retrying\n", CPFIX_TCPC_NAME);
			cp_pdr.lookup_logged = true;
			return;
		}
		WRITE_ONCE(cpfix_tcpc, t);
		pr_info("pd_recovery: %s found\n", CPFIX_TCPC_NAME);
	}
	/* the latest S6 sample of the PDM and the S14 detach count */
	raw_spin_lock_irqsave(&cp_start_lock, irq);
	detaches = cp_start.detaches;
	published = cp_start.published_available;
	terminated = cp_start.published_terminated;
	pd_type = cp_start.published.pd_type;
	enabled = cp_start.published.enabled;
	if (published)
		pub_age_ms = jiffies_to_msecs(jiffies - cp_start.published_stamp);
	raw_spin_unlock_irqrestore(&cp_start_lock, irq);
	attach = tcpm_inquire_typec_attach_state(cpfix_tcpc);
	usb_data = attach == CPFIX_TYPEC_ATTACHED_SNK ? cpfix_pdr_usb_data_host() : 0;
	on = READ_ONCE(cp_enable) && READ_ONCE(cp_pd_recovery) && !usb_data;

	mutex_lock(&cp_pdr_lock);
	/* Reset per-connection budget on S14 detach OR on physical unplug after a failed
	 * re-attach where pdm_active was already 0 (so S14 could not fire). */
	if (detaches != cp_pdr.detaches ||
	    (attach != CPFIX_TYPEC_ATTACHED_SNK && !cp_pdr.s.pending)) {
		cp_pdr.detaches = detaches;
		cp_pdr.apdo_seen = 0;
		cpfix_pdr_new_connection(&cp_pdr.s);
	}
	if (published && pd_type == 4)	/* the PDM's PE_READY_SNK_APDO, as for the guard */
		cp_pdr.apdo_seen = 1;
	/* After terminal PDM_SM_EXIT from TUNE, S6 published enabled=3 before EXIT disabled
	 * both pumps (~100 ms); once settled >=2 s after termination, pumps are off. */
	cp_pdr.pumps_off = published && (!enabled || (terminated && pub_age_ms >= 2000));
	cp_pdr.attach = attach;
	cp_pdr.usb_data = usb_data;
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
		pr_info("pd_recovery: PE ready %u ms after the re-attach\n", cp_pdr.s.last_restore_ms);
	if (cp_pdr.s.not_restored != not_restored)
		pr_warn("pd_recovery: PE still not ready %u ms after the re-attach\n",
			CPFIX_PDR_WINDOW_MS);
	if (act == CP_PDR_REATTACH) {
		pr_warn("pd_recovery: PE not ready for %u ms after a PPS contract, pumps off, "
			"pe_state %d: re-attach %d of this connection\n",
			now - cp_pdr.s.lost_since, cp_pdr.pe_state, cp_pdr.s.attempts);
		queue_work(system_long_wq, &cpfix_pdr_work);
	}
	mutex_unlock(&cp_pdr_lock);
}

static ssize_t pd_recovery_show(struct kobject *kobj, struct kobj_attribute *attr, char *buf)
{
	unsigned int now = jiffies_to_msecs(jiffies);
	ssize_t n;

	mutex_lock(&cp_pdr_lock);
	n = scnprintf(buf, PAGE_SIZE,
		"on=%d tcpc=%d attach=%d pe_ready=%d pd_connected=%d pe_state=%d apdo_seen=%d "
		"pumps_off=%d lost_ms=%ld attempts=%d locked=%d usb_data=%d "
		"reattaches=%lu restored=%lu not_restored=%lu "
		"pending=%d ret_valid=%d last_ret=%d last_age_ms=%ld last_restore_ms=%u sample_age_ms=%ld "
		"polling=%d psy_notifier=%d online=%d online_known=%d\n",
		READ_ONCE(cp_enable) && READ_ONCE(cp_pd_recovery), READ_ONCE(cpfix_tcpc) != NULL,
		cp_pdr.attach, cp_pdr.pe_ready, cp_pdr.pd_connected, cp_pdr.pe_state,
		cp_pdr.apdo_seen, cp_pdr.pumps_off,
		cp_pdr.s.lost ? (long)(now - cp_pdr.s.lost_since) : -1L, cp_pdr.s.attempts,
		cp_pdr.s.locked, cp_pdr.usb_data,
		cp_pdr.s.reattaches, cp_pdr.s.restored, cp_pdr.s.not_restored, cp_pdr.s.pending,
		cp_pdr.ret_valid, cp_pdr.last_ret,
		cp_pdr.s.have_last ? (long)(now - cp_pdr.s.last_ms) : -1L, cp_pdr.s.last_restore_ms,
		cp_pdr.sampled ? (long)jiffies_to_msecs(jiffies - cp_pdr.stamp) : -1L,
		READ_ONCE(cpfix_polling), READ_ONCE(cpfix_psy_nb_ok), READ_ONCE(cpfix_online),
		READ_ONCE(cpfix_online_known));
	mutex_unlock(&cp_pdr_lock);
	return n;
}
