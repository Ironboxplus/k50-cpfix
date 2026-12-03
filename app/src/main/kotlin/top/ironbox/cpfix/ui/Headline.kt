package top.ironbox.cpfix.ui

import top.ironbox.cpfix.Limit
import top.ironbox.cpfix.Sample
import top.ironbox.cpfix.Vendor

/** The sentence under the top bar: what the charge is doing now and why. */
enum class Tone { GOOD, WARN, CRITICAL, IDLE }

data class Headline(val text: String, val tone: Tone, val limit: Limit? = null, val charging: Boolean = false)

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
    val watts = if (s.vbatMv != null && ibatMa != null) "${f1(s.vbatMv * ibatMa / 1e6f)} W" else null
    val tail = listOfNotNull(amps, watts.takeIf { (ibatMa ?: 0) > 0 }).joinToString(" · ")
    fun withTail(head: String) = if (tail.isEmpty()) head else "$head · $tail"
    if (pumps) {
        val both = (s.cpmIbusMa ?: 0) > 50 && (s.cpsIbusMa ?: 0) > 50
        val base = if (both) "双泵快充" else "单泵快充"
        return when (limit) {
            Limit.THERMAL -> Headline(withTail("温控限流中"), Tone.WARN, limit, true)
            Limit.MANUAL -> Headline(withTail("手动电流上限生效中"), Tone.WARN, limit, true)
            Limit.SOURCE -> Headline(withTail("充电器限流中"), Tone.WARN, limit, true)
            Limit.NEAR_FULL -> Headline(withTail("接近满电，快充降流中"), Tone.WARN, limit, true)
            else -> Headline(withTail(base), Tone.GOOD, null, true)
        }
    }
    val buck = "5 V 直充"
    val v = (exitVbatMv ?: s.vbatMv)?.let { f2(it / 1000f) }
    val why = when (limit) {
        Limit.NEAR_FULL -> "电池接近满电" + (v?.let { "（$it V）" } ?: "")
        Limit.THERMAL -> "温控限流"
        Limit.MANUAL -> "手动电流上限低于 ${f1(Vendor.PUMP_MIN_FCC_MA / 1000f)} A"
        Limit.SOURCE -> "充电器限流"
        Limit.PD_RESET -> "充电器通信复位"
        null -> null
    }
    val tone = if (limit == Limit.PD_RESET) Tone.CRITICAL else Tone.WARN
    if (why != null) {
        val sep = if (why.endsWith("）")) "· " else " · "
        return Headline(withTail("快充已停：$why$sep$buck"), tone, limit)
    }
    if ((ibatMa ?: 0) < 0) return Headline(withTail("已连接充电器，电池仍在放电"), Tone.WARN)
    val soc = s.soc
    if (soc != null && soc >= highSoc) return Headline(withTail("电量已高于进泵线（$highSoc %）· $buck"), Tone.IDLE)
    return Headline(withTail(buck), Tone.IDLE)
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

/** Length of a window as "10 分钟前" (left end of the time slider). */
fun windowWords(sec: Double): String {
    val s = sec.toInt().coerceAtLeast(1)
    return if (s >= 120 && s % 60 == 0) "${s / 60} 分钟前" else if (s >= 60) "${s / 60} 分 ${s % 60} 秒前" else "$s 秒前"
}
