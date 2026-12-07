package top.ironbox.cpfix

/**
 * Module parameters of cpfix.ko. Names, defaults and ranges mirror CPFIX_PARAMS in
 * kernel/cpfix_policy.h (ParamsTest compares them); the rest is presentation.
 */
data class Param(
    val name: String,
    val default: Int,
    val min: Int,
    val max: Int,
    val zeroOk: Boolean,
    val label: String,
    val stock: String,
    val unit: String = "",
    val step: Int = 1,
    /** Shown value = raw / scale (temperatures are in 0.1 °C). */
    val scale: Int = 1,
    /** Text for 0 when zeroOk. */
    val zeroLabel: String? = null,
    val isSwitch: Boolean = false,
    /** false: kept in cpfix.conf and read back, but not shown in the settings page. */
    val inUi: Boolean = true,
    /** One short line on what the parameter does, shown under its name on the settings page. */
    val effect: String = "",
    /** When a change takes effect, if not at once (settings tag and undo bar); null = immediately. */
    val timing: String? = null,
) {
    fun clamp(v: Int): Int = if (zeroOk && v <= 0) 0 else v.coerceIn(min, max)

    /** Lowest slider position; one step below min stands for 0 when zeroOk. */
    val sliderMin: Int get() = if (zeroOk) min - step else min

    fun fromSlider(pos: Int): Int = if (zeroOk && pos < min) 0 else clamp(pos)
    fun toSlider(v: Int): Int = if (zeroOk && v == 0) sliderMin else clamp(v)

    fun format(v: Int): String = when {
        isSwitch -> if (v != 0) "开" else "关"
        zeroOk && v == 0 -> zeroLabel ?: "0"
        scale == 1 -> "$v $unit".trim()
        else -> "%.1f %s".format(v.toDouble() / scale, unit).trim()
    }
}

const val NEXT_START = "下次开始快充时生效"
const val NEXT_QC = "QC 充电器充电时生效"

object Params {
    val all: List<Param> = listOf(
        Param("enable", 1, 0, 1, false, "启用修复", "关 = 原厂行为（探针保留，撤销功率上限）", isSwitch = true),
        // Boot-only (576e91a): not on the settings page, but a value saved in cpfix.conf
        // must survive the app rewriting the file for another parameter.
        Param("startup_guard", 1, 0, 1, false, "电荷泵启动保护", "原厂不检查泵是否真正开关", isSwitch = true,
            inUi = false),
        Param("entry_vbat_margin_mv", 90, 0, 250, false, "进入快充的电压余量", "原厂按循环次数 90/200/250 mV",
            unit = "mV", step = 10,
            effect = "电池电压比充电上限至少低这么多才启动电荷泵", timing = NEXT_START),
        Param("entry_high_soc", 0, 50, 95, true, "进入快充的电量上限", "原厂按循环次数 DT 值(88)/80/70 %",
            unit = "%", zeroLabel = "厂商值（88 %）",
            effect = "电量低于它才启动电荷泵；0 = 厂商值 88 %", timing = NEXT_START),
        Param("fast_ramp", 1, 0, 1, false, "快速升压", "原厂 ≥800 次循环时步长锁定 20 mV", isSwitch = true,
            effect = "启动时不因循环次数多而放慢升压"),
        Param("taper_reduce_ma", 500, 100, 1500, false, "接近满电时每次降流", "原厂按循环次数 500/1000/1500 mA，隔次执行",
            unit = "mA", step = 100, effect = "接近满电时每次把电流降这么多"),
        Param("ffc_any_pps", 1, 0, 1, false, "任意 PPS 充电器开 FFC", "原厂需小米适配器认证", isSwitch = true,
            effect = "非小米认证的充电器也走满电快充阶段"),
        Param("thermal_override", 1, 0, 1, false, "放宽温控限流", "原厂按 mi_thermald 档位限流", isSwitch = true,
            effect = "电池不热时不让系统温控压低电流"),
        Param("thermal_override_ma", 12400, 2000, 12400, false, "温控限流放宽到", "原厂档位 2000–12400 mA",
            unit = "mA", step = 100, effect = "放宽温控期间允许的最大电流"),
        Param("batt_temp_hi", 420, 300, 460, false, "电池温度达到此值恢复原厂温控", "旧脚本 42.0 °C",
            unit = "°C", step = 10, scale = 10, effect = "电池温度到这里就恢复系统温控"),
        Param("batt_temp_lo", 410, 300, 460, false, "电池温度降到此值再放宽", "默认 41.0 °C（至少比上限低 1.0 °C）",
            unit = "°C", step = 10, scale = 10, effect = "降回这里以下再放宽，至少比恢复温度低 1 °C"),
        Param("fcc_cap_ma", 0, 500, 12400, true, "手动充电电流上限", "原厂无此项",
            unit = "mA", step = 100, zeroLabel = "不限制", effect = "0 = 不限；低于 2.5 A 电荷泵会退出"),
        Param("clamp_headroom_mv", 400, 0, 800, false, "请求电压余量",
            "原厂 0（请求最多比实测高 ibus × 350 mΩ）；此项在其上再加固定电压",
            unit = "mV", step = 20, effect = "请求电压最多比实测高出这么多"),
        Param("fv_drop_max_mv", 0, 0, 100, false, "循环次数降压上限", "原厂按循环次数降 100 mV（4.44 → 4.34 V）",
            unit = "mV", step = 10, effect = "厂商按循环次数降低满电电压，最多降这么多"),
        Param("fv_ceiling_mv", 4440, 4000, 4440, false, "充电电压硬上限", "原厂 DT fv / fv_ffc 4440 mV，不允许更高",
            unit = "mV", step = 10, effect = "充电电压不会超过它"),
        Param("cv_hold_mv", 20, 5, 50, false, "恒压段提前稳压余量", "原厂 5 mV（高内阻电池易冲过软过压退出快充）",
            unit = "mV", step = 5, effect = "电池电压距充电上限不足这么多时停止继续抬压，防过压掉泵"),
        Param("hvchg_icl_ma", 2000, 500, 2000, false, "QC 快充输入电流", "原厂 1600 mA（HVCHG，A 口 QC2 9 V）",
            unit = "mA", step = 100, effect = "QC 快充充电器的输入电流上限", timing = NEXT_QC),
        Param("sreset_limit", 3, 2, 10, true, "PD 软复位后保持快充",
            "原厂收到充电器软复位即关泵、改 5 V；此项为 120 s 内第几次软复位时才按原厂退出",
            unit = "次", zeroLabel = "关", effect = "2 分钟内第几次软复位才退出快充；关 = 厂商行为"),
        Param("pd_recovery", 1, 0, 1, false, "PD 掉线后自动恢复",
            "原厂充电器不再应答后只剩 Type-C 5 V，直到重新插拔；开 = 泵已关、PE 10 s 未就绪时做一次 Type-C 重新连接（等同拔插，约 1–2 s 不充电），每次连接前 3 次间隔 5 min，之后 30 min 一次",
            isSwitch = true, effect = "快充掉线 10 秒后自动断开重连一次（相当于替你拔插，1–2 秒不充电）"),
        Param("source_limit", 1, 0, 1, false, "适配充电器实际输出",
            "原厂始终按 APDO 最大电流请求、充电器限流后仍不断抬高电压；开 = 请求电流只比本次实际给出过的最大电流高 300 mA（随实测上调），限流后改为请求充电器实际给出的电压/电流；不降功率，60 s 重新试探",
            isSwitch = true, effect = "充电器限流时按它实际给出的电压电流请求，不降功率"),
        Param("tcpc_rx_fast", 1, 0, 1, false, "快速接收 PD 消息",
            "原厂 TCPC 中断每轮都写两次屏蔽寄存器、收消息慢，充电头重发撞满接收缓冲就软复位；开 = 按联发科新版驱动的做法少做 I2C、先读消息",
            isSwitch = true, effect = "更快读走充电器消息，避免缓冲溢出导致软复位"),
    )

    /** The settings page: every shown parameter once, grouped by what it acts on (enable is the top-bar switch). */
    val groups: List<Pair<String, List<String>>> = listOf(
        "快充启动" to listOf("entry_high_soc", "entry_vbat_margin_mv", "fast_ramp"),
        "电流与温控" to listOf("thermal_override", "thermal_override_ma", "batt_temp_hi", "batt_temp_lo", "fcc_cap_ma"),
        "电压与满电" to listOf("fv_ceiling_mv", "cv_hold_mv", "fv_drop_max_mv", "taper_reduce_ma"),
        "充电器与 PD" to listOf(
            "source_limit", "clamp_headroom_mv", "ffc_any_pps", "tcpc_rx_fast", "sreset_limit", "pd_recovery", "hvchg_icl_ma",
        ),
    )

    /** Shown on the settings page. */
    val ui: List<Param> = all.filter { it.inUi }

    val byName: Map<String, Param> = all.associateBy { it.name }
}

/** Below 2500 mA the vendor state machine holds the charge pump and buck charging takes over. */
fun fccCapWarning(capMa: Int): String? =
    if (capMa in 1 until 2500) "电荷泵会退出，改用 5 V 直充" else null
