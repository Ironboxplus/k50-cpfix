package top.ironbox.cpfix

/*
 * The events the page offers for looking back: pump on/off changes with the reason the pumps stopped,
 * and the counted events of the history node (soft resets, PD re-attaches, charger limit). Pure Kotlin.
 */

/** One event at sample [index] (time [t], seconds). [reason] is the short why, null when there is none. */
data class EventChip(
    val index: Int,
    val t: Double,
    val title: String,
    val reason: String? = null,
    /** Shown with a warning icon: the fast charge was lost. */
    val critical: Boolean = false,
) {
    val text: String get() = if (reason == null) title else "$title · $reason"
}

private fun counterChip(e: ChargeEvent, t: Double): EventChip {
    val times = if (e.count > 1) " ×${e.count}" else ""
    return when (e.kind) {
        EventKind.SOFT_RESET_TOLERATED -> EventChip(e.index, t, "软复位$times", "已容忍")
        EventKind.SOFT_RESET_EXIT -> EventChip(e.index, t, "软复位$times", "退出快充", critical = true)
        EventKind.REATTACH -> EventChip(e.index, t, "自动重连$times", "PD 掉线", critical = true)
        EventKind.SOURCE_HOLD -> EventChip(e.index, t, "充电器限流$times")
        EventKind.SOURCE_PROBE -> EventChip(e.index, t, "充电器限流$times", "重新试探")
    }
}

/**
 * Events with time in [since, until], newest first: pump off ("退泵" with the limit at that moment as
 * reason), pump on ("进泵"), and the counter events.
 */
fun chipEvents(
    rules: Rules,
    relax: BooleanArray,
    fv: Int,
    pred: Double?,
    capMa: Int,
    since: Double,
    until: Double,
): List<EventChip> {
    val out = ArrayList<EventChip>()
    for (i in 1 until rules.n) {
        val t = rules.t[i]
        if (rules.pumpsOn[i - 1] == rules.pumpsOn[i]) continue
        if (rules.pumpsOn[i]) {
            out += EventChip(i, t, "进泵")
        } else {
            val limit = rules.limitAt(i, relax, fv, pred, capMa)
            out += EventChip(i, t, "退泵", limit?.text, critical = limit == Limit.PD_RESET)
        }
    }
    for (e in counterEvents(rules.samples)) out += counterChip(e, rules.t[e.index])
    return out.filter { it.t >= since && it.t <= until }.sortedWith(compareByDescending<EventChip> { it.t }.thenBy { it.title })
}
