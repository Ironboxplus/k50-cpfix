/* SPDX-License-Identifier: GPL-2.0 */
/*
 * MT6375 TCPC PHYCTRL9 trial knob (values and rationale in cpfix_policy.h).
 *
 * Written through the regmap the vendor TCPC driver itself uses: dev_get_regmap() of the
 * MT6375 MFD i2c device 5-0034 (16-bit reg, bank 0 = TCPC slave 0x4E, no cache), so the
 * regmap lock serializes it with the driver's accesses. The vendor driver writes PHYCTRL9
 * only in mt6375_tcpc_init (probe; tcpci_init otherwise only on Attached.SRC exit), so a
 * value written here stays until reboot or until it is put back.
 *
 *   /sys/module/cpfix/parameters/tcpc_phy9  0 = boot value, 0x3C..0xFF = raw period
 *   /sys/kernel/cpfix/tcpc_phy9             live register read and state
 *
 * Runtime only: not in CPFIX_PARAMS, cpfix.conf or the boot allowlist. rmmod puts the
 * boot value back. Independent of enable.
 */
#include <linux/device.h>
#include <linux/i2c.h>
#include <linux/regmap.h>
#include <linux/string.h>

#define CPFIX_PHY9_DEV "5-0034"
#define CPFIX_PHY9_DRV "mt6375"

static DEFINE_MUTEX(cpfix_phy9_lock);
static int cp_tcpc_phy9;		/* requested; 0 = boot value */
static int cpfix_phy9_boot = -1;	/* read before the first write; -1 = never written */
static int cpfix_phy9_err;
static unsigned long cpfix_phy9_writes;
static bool cpfix_phy9_live;		/* between init and exit: a set applies at once */

/* the MT6375 MFD i2c device, referenced; NULL if absent or bound to another driver */
static struct device *cpfix_phy9_get_dev(void)
{
	struct device *dev = bus_find_device_by_name(&i2c_bus_type, NULL, CPFIX_PHY9_DEV);

	if (dev && (!dev->driver || strcmp(dev->driver->name, CPFIX_PHY9_DRV))) {
		put_device(dev);
		dev = NULL;
	}
	return dev;
}

/* cpfix_phy9_lock held. want 0 = put the boot value back (no-op if never written). */
static int cpfix_phy9_apply(int want)
{
	struct device *dev = cpfix_phy9_get_dev();
	struct regmap *map;
	unsigned int cur, now;
	int target, ret;

	if (!dev)
		return cpfix_phy9_err = -ENODEV;
	map = dev_get_regmap(dev, NULL);
	ret = map ? regmap_read(map, CPFIX_PHY9_REG, &cur) : -ENODEV;
	if (ret)
		goto out;
	if (cpfix_phy9_boot < 0) {
		if (!want)
			goto out;
		if (cur != CPFIX_PHY9_STOCK) {
			pr_err("tcpc PHYCTRL9 reads 0x%02x, not the stock 0x%02x: left alone\n",
			       cur, CPFIX_PHY9_STOCK);
			ret = -EPROTO;
			goto out;
		}
		cpfix_phy9_boot = cur;
	}
	target = want ? want : cpfix_phy9_boot;
	if (cur == target)
		goto out;
	ret = regmap_write(map, CPFIX_PHY9_REG, target);
	if (!ret)
		ret = regmap_read(map, CPFIX_PHY9_REG, &now);
	if (!ret && now != target) {
		pr_err("tcpc PHYCTRL9 wrote 0x%02x, reads back 0x%02x: restoring 0x%02x\n",
		       target, now, cpfix_phy9_boot);
		regmap_write(map, CPFIX_PHY9_REG, cpfix_phy9_boot);
		ret = -EIO;
	}
	if (!ret) {
		cpfix_phy9_writes++;
		pr_info("tcpc PHYCTRL9 0x%02x -> 0x%02x (%d -> %d ns)\n", cur, target,
			cpfix_phy9_ns(cur), cpfix_phy9_ns(target));
	}
out:
	put_device(dev);
	cpfix_phy9_err = ret;
	return ret;
}

static int cpfix_phy9_set(const char *buf, const struct kernel_param *kp)
{
	int v, ret;

	ret = kstrtoint(buf, 0, &v);
	if (ret)
		return ret;
	if (!cpfix_phy9_valid(v))
		return -EINVAL;
	mutex_lock(&cpfix_phy9_lock);
	if (cpfix_phy9_live)
		ret = cpfix_phy9_apply(v);
	if (!ret)
		cp_tcpc_phy9 = v;
	else if (ret == -EIO)
		cp_tcpc_phy9 = 0;	/* the boot value was put back */
	mutex_unlock(&cpfix_phy9_lock);
	return ret;
}

static int cpfix_phy9_get(char *buf, const struct kernel_param *kp)
{
	return scnprintf(buf, PAGE_SIZE, "%d\n", READ_ONCE(cp_tcpc_phy9));
}

static const struct kernel_param_ops cpfix_phy9_ops = {
	.set = cpfix_phy9_set,
	.get = cpfix_phy9_get,
};
module_param_cb(tcpc_phy9, &cpfix_phy9_ops, NULL, 0644);
MODULE_PARM_DESC(tcpc_phy9, "MT6375 PHYCTRL9 trial: 0 = boot value, 0x3C-0xFF = 436.8 ns steps (runtime only)");

static ssize_t tcpc_phy9_show(struct kobject *kobj, struct kobj_attribute *attr, char *buf)
{
	struct device *dev;
	struct regmap *map;
	unsigned int cur = 0;
	int rd = -ENODEV;
	ssize_t n;

	mutex_lock(&cpfix_phy9_lock);
	dev = cpfix_phy9_get_dev();
	if (dev) {
		map = dev_get_regmap(dev, NULL);
		rd = map ? regmap_read(map, CPFIX_PHY9_REG, &cur) : -ENODEV;
		put_device(dev);
	}
	n = scnprintf(buf, PAGE_SIZE,
		      "now=0x%02x now_ns=%d read=%d want=0x%02x boot=%d writes=%lu err=%d\n",
		      cur, cpfix_phy9_ns(cur), rd, cp_tcpc_phy9, cpfix_phy9_boot,
		      cpfix_phy9_writes, cpfix_phy9_err);
	mutex_unlock(&cpfix_phy9_lock);
	return n;
}

/* after the sysfs group exists; a value given at insmod is applied here */
static void cpfix_phy9_start(void)
{
	mutex_lock(&cpfix_phy9_lock);
	cpfix_phy9_live = true;
	if (cp_tcpc_phy9 && cpfix_phy9_apply(cp_tcpc_phy9))
		cp_tcpc_phy9 = 0;
	mutex_unlock(&cpfix_phy9_lock);
}

static void cpfix_phy9_stop(void)
{
	mutex_lock(&cpfix_phy9_lock);
	cpfix_phy9_live = false;
	if (cpfix_phy9_boot >= 0)
		cpfix_phy9_apply(0);
	mutex_unlock(&cpfix_phy9_lock);
}
