package top.ironbox.cpfix.ui

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import top.ironbox.cpfix.EventChip
import top.ironbox.cpfix.Limit
import top.ironbox.cpfix.LimitSpan
import top.ironbox.cpfix.Params
import top.ironbox.cpfix.Pdo
import top.ironbox.cpfix.PatchLine
import top.ironbox.cpfix.Rules
import top.ironbox.cpfix.STOCK
import top.ironbox.cpfix.Sample
import top.ironbox.cpfix.Session
import top.ironbox.cpfix.Vendor
import top.ironbox.cpfix.chipEvents
import top.ironbox.cpfix.forwardFill
import top.ironbox.cpfix.ok
import top.ironbox.cpfix.stepDown
import top.ironbox.cpfix.stepUp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs

class Change(val id: Long, val name: String, val old: Int, val new: Int)

/** Exact-value popover of one parameter, anchored in the coordinates of section [area]. */
data class Popover(val name: String, val area: String, val anchor: Offset)

/** Time axis: the last 10 minutes, less when there is less data, never under 2 minutes. */
const val WINDOW_MAX_S = 600.0
const val WINDOW_MIN_S = 120.0

/**
 * What the page shows and edits. [session] is the one data model (static information plus samples),
 * replaced as new data arrives; every change of a parameter goes through [onWrite] (the app writes
 * sysfs and cpfix.conf; the design harness writes nothing).
 */
class PageState(
    initial: Session,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val onWrite: (String, Int) -> Unit = { _, _ -> },
    initialNotifyEnabled: Boolean = false,
    val onToggleNotify: (() -> Unit)? = null,
) {
    var session: Session by mutableStateOf(initial)
        private set

    var notifyEnabled: Boolean by mutableStateOf(initialNotifyEnabled)

    private val rulesState = derivedStateOf { Rules(session.samples) }
    private val viewState = derivedStateOf { forwardFill(session.samples) }
    val rules: Rules get() = rulesState.value

    /** Raw samples (unknown = null), for the charts. */
    val samples: List<Sample> get() = session.samples

    /** Samples with slow readings carried over gaps, for the places that show one moment. */
    val view: List<Sample> get() = viewState.value

    val n: Int get() = rules.n
    val t: DoubleArray get() = rules.t
    val tEnd: Double get() = rules.tEnd
    val pumpsOn: BooleanArray get() = rules.pumpsOn
    val pdos: List<Pdo> get() = session.pdos
    val tuneStart: Int get() = rules.tuneStart
    val recordedExitT: Double? get() = rules.recordedExitT

    /**
     * Right edge of the time axis: the newest sample while live; while looking back the moment the look
     * started (the window is frozen, samples keep arriving behind it).
     */
    val winEnd: Double get() = frozenEnd ?: tEnd

    /** Left edge of the time axis. */
    val winStart: Double
        get() = winEnd - (winEnd - (samples.firstOrNull()?.t ?: winEnd)).coerceIn(WINDOW_MIN_S, WINDOW_MAX_S)

    /** First sample the chart needs: the last one at or before the left edge, so lines enter from the side. */
    val firstVisible: Int get() = rules.indexAt(winStart)

    /** One past the last sample inside the window. */
    val visibleEnd: Int get() = if (frozenEnd == null) n else rules.indexAt(winEnd) + 1

    val patchGroups: List<Pair<String, List<PatchLine>>>
        get() = session.patches.groupBy { it.target.substringBefore(':') }.toList()

    fun patchOk(p: PatchLine): Boolean = p.ok()

    val patchesOk: Int get() = session.patches.count { it.ok() }

    private val committed = mutableStateMapOf<String, Int>().apply {
        Params.all.forEach { put(it.name, it.default) }
        putAll(initial.params)
    }

    /** Parameters changed while the module is not loaded: saved in cpfix.conf, in force at the next load. */
    private val pending = mutableStateListOf<String>()
    private val written = HashMap<String, Long>()
    private var appliedParams: Map<String, Int> = initial.params

    fun pendingLoad(name: String): Boolean = name in pending

    /** Live value of the parameter being dragged; committed on release. */
    var drag: Pair<String, Int>? by mutableStateOf(null)
        private set
    var snack: Change? by mutableStateOf(null)
    private val history = mutableStateListOf<Change>()
    private var nextId = 1L

    /**
     * Looking back: the moment shown (s). Null = live, the newest sample; then the window slides with the data.
     * Data updates never change it.
     */
    var cursor: Double? by mutableStateOf(null)
        private set
    private var frozenEnd: Double? by mutableStateOf(null)

    /** The event the look was started from (event chip), for the banner. */
    var lookEvent: EventChip? by mutableStateOf(null)
        private set
    var scrubbing: Boolean by mutableStateOf(false)

    /** Handle that was picked up by a long press (lifted look), until released. */
    var lifted: String? by mutableStateOf(null)
    var popover: Popover? by mutableStateOf(null)
    var sheet: Boolean by mutableStateOf(false)

    /** Tail of cpfix.log, read when the patch sheet opens. */
    var log: List<String> by mutableStateOf(emptyList())

    /**
     * New data. Parameter values read back from the device replace the shown ones, except those just
     * written by hand (the read may have started before the write landed).
     */
    fun update(s: Session) {
        session = s
        if (s.params !== appliedParams) {
            // a new read of the parameters (not the previous one handed in again with fresh samples)
            appliedParams = s.params
            val now = System.currentTimeMillis()
            for ((k, v) in s.params) {
                if (drag?.first == k) continue
                if (now - (written[k] ?: 0L) < PARAM_SETTLE_MS) continue
                if (committed[k] != v) committed[k] = v
            }
        }
        if (s.moduleLoaded) pending.clear()
    }

    // ---- looking back

    /** Look at [time] (clamped to the window). Entering freezes the window at the newest sample. */
    fun lookAt(time: Double, event: EventChip? = null) {
        if (frozenEnd == null) frozenEnd = tEnd
        cursor = time.coerceIn(winStart, winEnd)
        lookEvent = event
    }

    fun lookAt(event: EventChip) = lookAt(event.t, event)

    /** Back to live: cursor off, window follows the data again. */
    fun goLive() {
        cursor = null
        frozenEnd = null
        lookEvent = null
    }

    /** Time slider position 0..1 over the window; the right end is live. */
    fun slideTo(f: Float) {
        if (f >= LIVE_SNAP) {
            goLive()
        } else {
            lookAt(winStart + f.coerceAtLeast(0f) * (winEnd - winStart))
        }
    }

    val sliderPos: Float
        get() = cursor?.let { ((it - winStart) / (winEnd - winStart)).toFloat().coerceIn(0f, LIVE_SNAP - 0.01f) } ?: 1f

    /** Seconds between the viewed moment and now (the newest sample). */
    val agoS: Double get() = cursor?.let { tEnd - it } ?: 0.0

    /** Events in the window, newest first. */
    fun chips(): List<EventChip> =
        chipEvents(rules, relaxStates(), fvTarget(), predictedExit(), eff("fcc_cap_ma"), winStart, winEnd)

    /** Clock text "03:42" of time [t] when the wall clock of the data is known, else "2:10 前". */
    fun clockText(t: Double): String {
        val wall = session.newestWallMs ?: return agoText(tEnd - t)
        return CLOCK.withZone(zone).format(Instant.ofEpochMilli(wall - ((tEnd - t) * 1000).toLong()))
    }

    /** Latest value of [f] at or shortly before sample [i] (slow readings are not in every record). */
    fun <T : Any> recent(i: Int, back: Int = 5, f: (Sample) -> T?): T? {
        var k = i.coerceIn(0, (n - 1).coerceAtLeast(0))
        val stop = (k - back).coerceAtLeast(0)
        while (k >= stop) {
            samples.getOrNull(k)?.let(f)?.let { return it }
            k--
        }
        return null
    }

    // ---- steps (settings rows and the knob popover)

    fun stepUpValue(name: String): Int {
        val p = Params.byName.getValue(name)
        val v = shown(name)
        return if (name == "batt_temp_lo") minOf(stepUp(p, v), raw("batt_temp_hi") - Vendor.BAND_MIN_GAP) else stepUp(p, v)
    }

    fun stepDownValue(name: String): Int = stepDown(Params.byName.getValue(name), shown(name))

    fun raw(name: String): Int {
        val d = drag
        return if (d != null && d.first == name) d.second else committed.getValue(name)
    }

    val enabled: Boolean get() = raw("enable") != 0

    /** Value in force: the parameter, or the stock behaviour while the fix is off. */
    fun eff(name: String): Int = if (!enabled) STOCK[name] ?: raw(name) else raw(name)

    /** Shown value: batt_temp_lo is drawn where it acts (at least 1.0 °C below hi). */
    fun effShown(name: String): Int =
        if (name == "batt_temp_lo") bandLo(eff("batt_temp_hi"), eff("batt_temp_lo")) else eff(name)

    fun shown(name: String): Int =
        if (name == "batt_temp_lo") bandLo(raw("batt_temp_hi"), raw("batt_temp_lo")) else raw(name)

    fun isDragging(name: String): Boolean = drag?.first == name

    fun preview(name: String, v: Int) {
        drag = name to Params.byName.getValue(name).clamp(v)
    }

    /** Release of a dragged handle: committed unless it moved less than one step from where it started. */
    fun endDrag() {
        val d = drag
        lifted = null
        if (d == null) return
        val p = Params.byName.getValue(d.first)
        val start = committed.getValue(d.first)
        if (abs(d.second - start) < p.step) {
            drag = null
            return
        }
        commit(d.first, d.second)
    }

    private fun write(name: String, v: Int) {
        committed[name] = v
        written[name] = System.currentTimeMillis()
        if (!session.moduleLoaded && name !in pending) pending += name
        onWrite(name, v)
    }

    fun commit(name: String, v: Int) {
        val nv = Params.byName.getValue(name).clamp(v)
        val old = committed.getValue(name)
        drag = null
        if (nv == old) return
        write(name, nv)
        val c = Change(nextId++, name, old, nv)
        history.add(c)
        snack = c
    }

    fun undo() {
        val c = snack ?: history.lastOrNull() ?: return
        write(c.name, c.old)
        history.remove(c)
        snack = null
    }

    fun indexAt(time: Double): Int = rules.indexAt(time)

    val shownIndex: Int get() = cursor?.let(::indexAt) ?: (n - 1)

    /** Latest sample with the pumps running at or before [i] (the operating point of the PD view). */
    fun tuneIndexAtOrBefore(i: Int): Int? = rules.tuneIndexAtOrBefore(i)

    // ---- rules ported from kernel/cpfix_policy.h (see Rules.kt) ----

    fun bandLo(hi: Int, lo: Int): Int = top.ironbox.cpfix.bandLo(hi, lo)

    fun fvTarget(): Int = top.ironbox.cpfix.fvTarget(eff("fv_ceiling_mv"), eff("fv_drop_max_mv"))

    fun highSoc(): Int = eff("entry_high_soc").let { if (it == 0) Vendor.DT_HIGH_SOC else it }

    /** True = relaxed thermal (the override applies) at each sample; see [Rules.relaxStates]. */
    fun relaxStates(): BooleanArray =
        rules.relaxStates(eff("thermal_override") != 0, eff("batt_temp_hi"), eff("batt_temp_lo"))

    fun taperExit(fv: Int): Double? = rules.taperExit(fv)

    fun predictedExit(): Double? = rules.predictedExit(eff("fcc_cap_ma"), fvTarget())

    fun exitChanged(pred: Double?): Boolean = rules.exitChanged(pred)

    fun pdResetAt(e: Int): Boolean = rules.pdResetAt(e)

    fun capActive(i: Int): Boolean = rules.capActive(i, eff("fcc_cap_ma"))

    fun limitAt(i: Int, relax: BooleanArray, fv: Int, pred: Double?): Limit? =
        rules.limitAt(i, relax, fv, pred, eff("fcc_cap_ma"))

    /** Limit runs from the first visible sample on. */
    fun limitSpans(relax: BooleanArray, fv: Int, pred: Double?): List<LimitSpan> =
        rules.limitSpans(relax, fv, pred, eff("fcc_cap_ma"), firstVisible)

    companion object {
        const val PARAM_SETTLE_MS = 5000L

        /** A slider position from here on is "now". */
        const val LIVE_SNAP = 0.985f
        private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")
    }
}
