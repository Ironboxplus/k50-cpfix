package top.ironbox.cpfix.ui

import top.ironbox.cpfix.Limit
import top.ironbox.cpfix.Sample
import top.ironbox.cpfix.Vendor
import kotlin.math.roundToInt

/** The sentence under the top bar: what the charge is doing now and why. */
enum class Tone { GOOD, WARN, CRITICAL, IDLE }

/** [text] is the main line, [detail] the smaller second line with the numbers. */
data class Headline(val text: String, val tone: Tone, val limit: Limit? = null, val charging: Boolean = false, val detail: String? = null)

/** Battery current as text: "1.8 A", discharge "−0.4 A 放电". */
fun currentText(ma: Int): String = if (ma < 0) "${f1(ma / 1000f)} A 放电" else "${f1(ma / 1000f)} A"

/**
 * [s]: the viewed moment (slow readings carried), [ibatMa] its battery current when known, [pumps] whether
 * both pumps run, [limit] the factor limiting the charge (or having stopped the pumps), [highSoc] the
 * entry line of the battery level, [exitVbatMv] the battery voltage when the pumps stopped.
 */
fun headline(s: Sample, ibatMa: Int?, pumps: Boolean, limit: Limit?, highSoc: Int, exitVbatMv: Int? = null): Headline {
    if ((s.online ?: 1) == 0) return Headline("未连接充电器", Tone.IDLE)
    val amps = ibatMa?.let { currentText(it) }
    val watts = if (s.vbatMv != null && ibatMa != null && ibatMa > 0) "${f1(s.vbatMv * ibatMa / 1e6f)} W" else null
    fun detail(vararg parts: String?): String? = parts.filterNotNull().joinToString(" · ").ifEmpty { null }
    if (pumps) {
        val both = (s.cpmIbusMa ?: 0) > 50 && (s.cpsIbusMa ?: 0) > 50
        val base = if (both) "双泵快充" else "单泵快充"
        val d = detail(amps, watts)
        return when (limit) {
            Limit.THERMAL -> Headline("温控限流中", Tone.WARN, limit, true, d)
            Limit.MANUAL -> Headline("手动电流上限生效中", Tone.WARN, limit, true, d)
            Limit.SOURCE -> Headline("充电器限流中", Tone.WARN, limit, true, d)
            Limit.NEAR_FULL -> Headline("接近满电，快充降流中", Tone.WARN, limit, true, d)
            else -> Headline(base, Tone.GOOD, null, true, d)
        }
    }
    val buck = "5 V 直充"
    val v = (exitVbatMv ?: s.vbatMv)?.let { f2(it / 1000f) + " V" }
    val why = when (limit) {
        Limit.NEAR_FULL -> "电池接近满电"
        Limit.THERMAL -> "温控限流"
        Limit.MANUAL -> "手动电流上限低于 ${f1(Vendor.PUMP_MIN_FCC_MA / 1000f)} A"
        Limit.SOURCE -> "充电器限流"
        Limit.PD_RESET -> "充电器通信复位"
        null -> null
    }
    val tone = if (limit == Limit.PD_RESET) Tone.CRITICAL else Tone.WARN
    if (why != null) {
        return Headline("快充已停：$why", tone, limit, false, detail(buck, amps, v.takeIf { limit == Limit.NEAR_FULL }))
    }
    if ((ibatMa ?: 0) < 0) return Headline("已连接充电器，电池仍在放电", Tone.WARN, detail = amps)
    val soc = s.soc
    if (soc != null && soc >= highSoc) return Headline("电量已高于进泵线（$highSoc %）", Tone.IDLE, detail = detail(buck, amps))
    return Headline(buck, Tone.IDLE, detail = amps)
}

/** Seconds as "2 分 10 秒前". */
fun agoWords(sec: Double): String {
    val s = sec.toInt().coerceAtLeast(0)
    return when {
        s < 60 -> "$s 秒前"
        s % 60 == 0 -> "${s / 60} 分钟前"
        else -> "${s / 60} 分 ${s % 60} 秒前"
    }
}

/** Length of a window as "5 分钟前" (left end of the time slider): whole minutes, seconds under 2 minutes. */
fun windowWords(sec: Double): String {
    val s = sec.toInt().coerceAtLeast(1)
    return if (s >= 120) "${(sec / 60).roundToInt()} 分钟前" else "$s 秒前"
}
