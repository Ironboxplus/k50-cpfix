package top.ironbox.cpfix

/** Every path the app reads or writes. */
object Paths {
    const val BATTERY = "/sys/class/power_supply/battery"
    const val CP_MASTER = "/sys/class/power_supply/cp_master"
    const val CP_SLAVE = "/sys/class/power_supply/cp_slave"
    const val PDM = "/sys/devices/platform/pd_cp_manager"
    const val ADAPTER = "/sys/class/Charging_Adapter/pd_adapter"
    const val CPFIX = "/sys/kernel/cpfix"
    const val CPFIX_MODULE = "/sys/module/cpfix"
    const val CPFIX_PARAMS = "$CPFIX_MODULE/parameters"
    const val DATA_DIR = "/data/adb/cpfix"
    const val CONF = "$DATA_DIR/cpfix.conf"
    const val LOG = "$DATA_DIR/cpfix.log"

    const val PDO_COUNT = 7

    fun pdo(n: Int) = "$ADAPTER/pdo$n"
    fun param(name: String) = "$CPFIX_PARAMS/$name"

    /** Files polled by the live page. */
    val live: List<String> = buildList {
        listOf("voltage_now", "current_now", "temp", "capacity",
            "constant_charge_voltage", "constant_charge_current", "charge_control_limit")
            .forEach { add("$BATTERY/$it") }
        listOf(CP_MASTER, CP_SLAVE).forEach { add("$it/cp_vbus"); add("$it/cp_ibus") }
        add("$PDM/request_vbus")
        add("$PDM/request_ibus")
        (1..PDO_COUNT).forEach { add(pdo(it)) }
        add("$CPFIX/fcc_effective")
        add("$CPFIX/thermal_active")
        add("$CPFIX/batt_temp")
    }

    const val HISTORY = "$CPFIX/history"
    const val VERSION = "$CPFIX/version"
    const val PATCHES = "$CPFIX/patches"
    const val FV_EFFECTIVE = "$CPFIX/fv_effective"
    const val CLAMP = "$CPFIX/clamp"
    const val USB_ONLINE = "/sys/class/power_supply/usb/online"

    /** One-line key=value status nodes, by [Status] key. */
    val status: Map<String, String> = mapOf(
        Status.STARTUP to "$CPFIX/startup",
        Status.SOURCE_LIMIT to "$CPFIX/source_limit",
        Status.SOFTRESET to "$CPFIX/softreset",
        Status.PD_RECOVERY to "$CPFIX/pd_recovery",
        Status.TCPC_RX to "$CPFIX/tcpc_rx",
    )

    /** Everything read once a second while the page is in the foreground (one shell command). */
    val poll: List<String> =
        live.filterNot { it.startsWith("$ADAPTER/") } + status.values + listOf(FV_EFFECTIVE, CLAMP, USB_ONLINE)

    const val BATTERY_STATUS = "$BATTERY/status"

    /** Minimal sysfs set polled by the ongoing charging-power notification service. */
    val notifyPoll: List<String> = listOf(
        BATTERY_STATUS,
        "$BATTERY/voltage_now",
        "$BATTERY/current_now",
        "$BATTERY/temp",
        "$BATTERY/capacity",
        "$CP_MASTER/cp_vbus",
        "$CP_MASTER/cp_ibus",
        "$CP_SLAVE/cp_vbus",
        "$CP_SLAVE/cp_ibus",
        USB_ONLINE,
        "$CPFIX/startup",
    )

    /** The charger's PDOs, read when the page opens and every 10 s after. */
    val pdos: List<String> = (1..PDO_COUNT).map { pdo(it) }
}
