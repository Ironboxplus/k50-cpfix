package top.ironbox.cpfix.proto

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import top.ironbox.cpfix.Param
import top.ironbox.cpfix.Params
import top.ironbox.cpfix.Pdo
import top.ironbox.cpfix.decodePdo
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Vendor behaviour the prototype replays (kernel/cpfix_policy.h, PLAN-20261121-cpfix.md R1/R3,
 * journal 12-04: pdm_taper_charge cv_vbat=4435 taper_count=4).
 */
object Vendor {
    const val DT_FV_MV = 4440
    /** diff_fv_val of this battery (1703 cycles): the cycle-count drop fv_drop_max_mv limits. */
    const val CYCLE_DROP_MV = 100
    /** Taper counts while vbat >= fv - 5 (cv_vbat). */
    const val CV_OFFSET_MV = 5
    /** Four consecutive ~1 s taper checks with FCC already at its floor: taper done, pumps exit. */
    const val TAPER_DONE_COUNT = 4
    /** Below this FCC the pump state machine holds and buck charging takes over (fccCapWarning). */
    const val PUMP_MIN_FCC_MA = 2500
    /** "接近满电" is shown while vbat is within this of fv in TUNE. */
    const val NEAR_FULL_MV = 20
    const val DT_HIGH_SOC = 88
    /** P7 stock clamp: request <= vbus + ibus * 350 mOhm (+ clamp_headroom_mv). */
    const val R_STOCK_MOHM = 350
    const val BAND_MIN_GAP = 10
}

/** What the module does with enable = 0 on this battery (>= 1200 cycles): stock values. */
val STOCK: Map<String, Int> = mapOf(
    "entry_vbat_margin_mv" to 250,
    "entry_high_soc" to 70,
    "fast_ramp" to 0,
    "taper_reduce_ma" to 1500,
    "ffc_any_pps" to 0,
    "thermal_override" to 0,
    "fcc_cap_ma" to 0,
    "clamp_headroom_mv" to 0,
    "fv_drop_max_mv" to 100,
    "fv_ceiling_mv" to 4440,
    "hvchg_icl_ma" to 1600,
    "sreset_limit" to 0,
    "pd_recovery" to 0,
    "source_limit" to 0,
    "tcpc_rx_fast" to 0,
)

/** Short names for popovers and the undo bar (Params.label is a sentence). */
private val SHORT: Map<String, String> = mapOf(
    "enable" to "修复",
    "entry_vbat_margin_mv" to "进泵电压余量",
    "entry_high_soc" to "进泵电量上限",
    "fast_ramp" to "快速升压",
    "taper_reduce_ma" to "降流台阶",
    "ffc_any_pps" to "任意 PPS 开 FFC",
    "thermal_override" to "放宽温控",
    "thermal_override_ma" to "温控放宽到",
    "batt_temp_hi" to "恢复温控温度",
    "batt_temp_lo" to "放宽温度",
    "fcc_cap_ma" to "手动上限",
    "clamp_headroom_mv" to "请求余量",
    "fv_drop_max_mv" to "循环降压",
    "fv_ceiling_mv" to "电压上限",
    "hvchg_icl_ma" to "QC 输入电流",
    "sreset_limit" to "软复位额度",
    "pd_recovery" to "掉线恢复",
    "source_limit" to "跟随实际电流",
    "tcpc_rx_fast" to "快速接收",
)

fun shortLabel(name: String): String = SHORT[name] ?: Params.byName[name]?.label ?: name

/** The factor limiting the charge; [phoneSide]: acts at the battery end of the path, else at the charger end. */
enum class Limit(val text: String, val critical: Boolean, val phoneSide: Boolean) {
    NEAR_FULL("接近满电", false, true),
    THERMAL("温控", false, true),
    MANUAL("手动上限", false, true),
    SOURCE("充电器上限", false, false),
    PD_RESET("PD 复位", true, false),
}

class Change(val id: Long, val name: String, val old: Int, val new: Int)

/** Exact-value popover of one parameter, anchored in the coordinates of section [area]. */
data class Popover(val name: String, val area: String, val anchor: Offset)

data class LimitSpan(val from: Int, val to: Int, val limit: Limit)

fun snapStep(v: Float, step: Int): Int = (v / step).roundToInt() * step

fun stepUp(p: Param, v: Int): Int = if (p.zeroOk && v == 0) p.min else p.clamp(v + p.step)
fun stepDown(p: Param, v: Int): Int = if (p.zeroOk && v - p.step < p.min) 0 else p.clamp(v - p.step)

class ProtoState(val session: Session) {
    val samples: List<Sample> = session.samples
    val n: Int = samples.size
    val t = DoubleArray(n) { samples[it].t }
    val tEnd: Double = t.last()
    val pumpsOn = BooleanArray(n) { samples[it].status["startup"]?.get("state") == "3" }
    val pdos: List<Pdo> = session.pdos.mapNotNull { decodePdo(it) }
    val tuneStart: Int = pumpsOn.indexOfFirst { it }
    val recordedExitIdx: Int = if (tuneStart < 0) -1 else (tuneStart until n).firstOrNull { !pumpsOn[it] } ?: -1
    val recordedExitT: Double? = if (recordedExitIdx >= 0) t[recordedExitIdx] else null

    val patchGroups: List<Pair<String, List<Map<String, String>>>> =
        session.patches.groupBy { it["target"].orEmpty().substringBefore(':') }.toList()

    fun patchOk(p: Map<String, String>): Boolean =
        p["expected"].equals(p["actual"], ignoreCase = true) && (p["state"] == "active" || p["state"] == "observe")

    val patchesOk: Int = session.patches.count(::patchOk)

    private val committed = mutableStateMapOf<String, Int>().apply {
        Params.all.forEach { put(it.name, it.default) }
        putAll(session.params)
    }

    /** Live value of the parameter being dragged; committed on release. */
    var drag: Pair<String, Int>? by mutableStateOf(null)
        private set
    var snack: Change? by mutableStateOf(null)
    private val history = mutableStateListOf<Change>()
    private var nextId = 1L

    /** Replay time (s); null = now (the last sample). */
    var cursor: Double? by mutableStateOf(null)
    var scrubbing: Boolean by mutableStateOf(false)
    var popover: Popover? by mutableStateOf(null)
    var sheet: Boolean by mutableStateOf(false)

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

    fun commit(name: String, v: Int) {
        val nv = Params.byName.getValue(name).clamp(v)
        val old = committed.getValue(name)
        drag = null
        if (nv == old) return
        committed[name] = nv
        val c = Change(nextId++, name, old, nv)
        history.add(c)
        snack = c
    }

    fun undo() {
        val c = snack ?: history.lastOrNull() ?: return
        committed[c.name] = c.old
        history.remove(c)
        snack = null
    }

    fun indexAt(time: Double): Int {
        if (time <= t[0]) return 0
        var lo = 0
        var hi = n - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (t[mid] <= time) lo = mid else hi = mid - 1
        }
        return lo
    }

    val shownIndex: Int get() = cursor?.let(::indexAt) ?: (n - 1)

    /** Latest sample with the pumps running at or before [i] (the operating point of the PD view). */
    fun tuneIndexAtOrBefore(i: Int): Int? = (i downTo 0).firstOrNull { pumpsOn[it] } ?: tuneStart.takeIf { it >= 0 }

    // ---- rules ported from kernel/cpfix_policy.h ----

    /** cpfix_band_lo */
    fun bandLo(hi: Int, lo: Int): Int = if (lo > hi - Vendor.BAND_MIN_GAP) hi - Vendor.BAND_MIN_GAP else lo

    /** FV in force: no vote above the ceiling; the cycle-count drop limited to fv_drop_max_mv (P6, P8). */
    fun fvTarget(): Int =
        min(eff("fv_ceiling_mv"), Vendor.DT_FV_MV - min(Vendor.CYCLE_DROP_MV, eff("fv_drop_max_mv")))

    fun highSoc(): Int = eff("entry_high_soc").let { if (it == 0) Vendor.DT_HIGH_SOC else it }

    /**
     * cpfix_thermal_initial + cpfix_thermal_next over the whole recording: true = relaxed
     * (the override applies), false = stock thermal. thermal_override off: never relaxed.
     */
    fun relaxStates(): BooleanArray {
        val out = BooleanArray(n)
        if (eff("thermal_override") == 0) return out
        val hi = eff("batt_temp_hi")
        val lo = bandLo(hi, eff("batt_temp_lo"))
        var active: Boolean? = null
        for (i in 0 until n) {
            val temp = samples[i].tempDc
            if (temp != null) {
                val prev = active ?: (temp < hi)
                active = if (temp >= hi) false else if (temp <= lo) true else prev
            }
            out[i] = active ?: false
        }
        return out
    }

    /**
     * Vendor taper end replayed on the recorded vbat: one check per second from the start of TUNE,
     * vbat >= fv - 5 counts, a check below resets; the fourth in a row ends TUNE (FCC already at its
     * 2600 mA floor in this recording, so no reduction step can intervene). Null: not reached while
     * the pumps were recorded running.
     */
    fun taperExit(fv: Int): Double? {
        if (tuneStart < 0) return null
        val endT = recordedExitT ?: tEnd
        var count = 0
        var tick = ceil(t[tuneStart])
        while (tick <= endT + 0.5) {
            val v = samples[indexAt(tick)].vbatMv
            if (v != null && v >= fv - Vendor.CV_OFFSET_MV) {
                count++
                if (count >= Vendor.TAPER_DONE_COUNT) return tick
            } else {
                count = 0
            }
            tick += 1.0
        }
        return null
    }

    /** Pump exit under the current parameters: a cap below 2500 mA holds the pumps at once, else the taper. */
    fun predictedExit(): Double? {
        val cap = eff("fcc_cap_ma")
        if (tuneStart >= 0 && cap in 1 until Vendor.PUMP_MIN_FCC_MA) return t[tuneStart]
        return taperExit(fvTarget())
    }

    fun exitChanged(pred: Double?): Boolean {
        val rec = recordedExitT ?: return pred != null
        return pred == null || abs(pred - rec) > 1.5
    }

    private fun counter(i: Int, node: String, key: String): Int =
        samples[i].status[node]?.get(key)?.toIntOrNull() ?: 0

    /** A soft-reset exit or a hard reset counted around sample [e]. */
    fun pdResetAt(e: Int): Boolean {
        val a = (e - 1).coerceAtLeast(0)
        val b = (e + 1).coerceAtMost(n - 1)
        return counter(b, "softreset", "exits") > counter(a, "softreset", "exits") ||
            counter(b, "pdRecovery", "hard_resets") > counter(a, "pdRecovery", "hard_resets")
    }

    fun capActive(i: Int): Boolean {
        val cap = eff("fcc_cap_ma")
        if (cap <= 0) return false
        val fcc = samples[i].fccEffMa ?: return true
        return cap < fcc
    }

    /** Limiting factor at sample [i]; with the pumps off: the reason they stopped, kept from that moment. */
    fun limitAt(i: Int, relax: BooleanArray, fv: Int, pred: Double?): Limit? {
        val s = samples[i]
        if (pumpsOn[i]) {
            if (capActive(i)) return Limit.MANUAL
            if (s.status["sourceLimit"]?.get("hold") == "1") return Limit.SOURCE
            if (!relax[i] && (s.thermalLevel ?: 0) > 0) return Limit.THERMAL
            val v = s.vbatMv
            if (v != null && v >= fv - Vendor.NEAR_FULL_MV) return Limit.NEAR_FULL
            if (pred != null && t[i] >= pred) return Limit.NEAR_FULL
            return null
        }
        val e = (i downTo 1).firstOrNull { pumpsOn[it - 1] && !pumpsOn[it] } ?: return null
        if (pdResetAt(e)) return Limit.PD_RESET
        return limitAt(e - 1, relax, fv, pred)
    }

    /** Runs of one limit while the pumps were running (the bar under the state strip). */
    fun limitSpans(relax: BooleanArray, fv: Int, pred: Double?): List<LimitSpan> {
        val out = ArrayList<LimitSpan>()
        var i = 0
        while (i < n) {
            val l = if (pumpsOn[i]) limitAt(i, relax, fv, pred) else null
            if (l == null) {
                i++
                continue
            }
            var j = i
            while (j + 1 < n && pumpsOn[j + 1] && limitAt(j + 1, relax, fv, pred) == l) j++
            out += LimitSpan(i, j, l)
            i = j + 1
        }
        return out
    }
}
