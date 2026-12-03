package top.ironbox.cpfix.ui

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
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
import top.ironbox.cpfix.forwardFill
import top.ironbox.cpfix.ok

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
class PageState(initial: Session, private val onWrite: (String, Int) -> Unit = { _, _ -> }) {
    var session: Session by mutableStateOf(initial)
        private set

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

    /** Left edge of the time axis (the right edge is the newest sample). */
    val winStart: Double
        get() = tEnd - (tEnd - (samples.firstOrNull()?.t ?: tEnd)).coerceIn(WINDOW_MIN_S, WINDOW_MAX_S)

    /** First sample the chart needs: the last one at or before the left edge, so lines enter from the side. */
    val firstVisible: Int get() = rules.indexAt(winStart)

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

    /** Replay time (s); null = now (the newest sample). */
    var cursor: Double? by mutableStateOf(null)
    var scrubbing: Boolean by mutableStateOf(false)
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
        cursor?.let { if (it < winStart) cursor = null }
    }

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

    fun endDrag() {
        val d = drag ?: return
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
    }
}
