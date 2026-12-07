package top.ironbox.cpfix

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Kernel and vendor rules the page replays (kernel/cpfix_policy.h, PLAN-20261121-cpfix.md R1/R3,
 * journal 12-04: pdm_taper_charge cv_vbat=4435 taper_count=4). Pure Kotlin, covered by JVM unit tests.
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
    "cv_hold_mv" to 5,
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
    "taper_reduce_ma" to "接近满电每次降流",
    "ffc_any_pps" to "任意 PPS 充电器开 FFC",
    "thermal_override" to "放宽温控",
    "thermal_override_ma" to "放宽后的电流上限",
    "batt_temp_hi" to "温控恢复温度",
    "batt_temp_lo" to "温控放宽温度",
    "fcc_cap_ma" to "手动电流上限",
    "clamp_headroom_mv" to "请求电压余量",
    "fv_drop_max_mv" to "循环次数降压上限",
    "fv_ceiling_mv" to "充电电压上限",
    "cv_hold_mv" to "恒压稳压余量",
    "hvchg_icl_ma" to "QC 快充输入电流",
    "sreset_limit" to "软复位容忍次数",
    "pd_recovery" to "PD 掉线自动恢复",
    "source_limit" to "适配充电器实际输出",
    "tcpc_rx_fast" to "快速接收 PD 消息",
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

data class LimitSpan(val from: Int, val to: Int, val limit: Limit)

fun snapStep(v: Float, step: Int): Int = (v / step).roundToInt() * step

fun stepUp(p: Param, v: Int): Int = if (p.zeroOk && v == 0) p.min else p.clamp(v + p.step)
fun stepDown(p: Param, v: Int): Int = if (p.zeroOk && v - p.step < p.min) 0 else p.clamp(v - p.step)

// ---------------------------------------------------------------- cpfix_policy.h

/** cpfix_band_lo: the relax edge is at least [Vendor.BAND_MIN_GAP] (1.0 °C) below the restore edge. */
fun bandLo(hi: Int, lo: Int): Int = min(lo, hi - Vendor.BAND_MIN_GAP)

/** cpfix_thermal_initial: relaxed (override applies) when the first reading is below hi. */
fun thermalInitial(temp: Int, hi: Int): Boolean = temp < hi

/** cpfix_thermal_next: hysteresis. temp >= hi restores stock thermal, temp <= lo (effective) relaxes, else keep. */
fun thermalNext(temp: Int, hi: Int, lo: Int, cur: Boolean): Boolean =
    if (temp >= hi) false else if (temp <= bandLo(hi, lo)) true else cur

/** FV in force: no vote above the ceiling; the cycle-count drop limited to fv_drop_max_mv (P6, P8). */
fun fvTarget(ceilingMv: Int, dropMaxMv: Int): Int =
    min(ceilingMv, Vendor.DT_FV_MV - min(Vendor.CYCLE_DROP_MV, dropMaxMv))

/**
 * Rules evaluated over a list of samples (oldest first). The "run" is the latest stretch with the pumps
 * running: its end is the pump exit the taper replay and the limit spans talk about.
 */
class Rules(val samples: List<Sample>) {
    val n: Int = samples.size
    val t = DoubleArray(n) { samples[it].t }
    val tEnd: Double = if (n > 0) t[n - 1] else 0.0
    val pumpsOn = BooleanArray(n) { samples[it].pumpsOn }

    /** First sample of the latest pump run; -1 when the pumps never ran. */
    val tuneStart: Int

    /** First sample after that run; -1 while the pumps are still running (or never ran). */
    val recordedExitIdx: Int
    val recordedExitT: Double? get() = if (recordedExitIdx >= 0) t[recordedExitIdx] else null

    init {
        val last = (n - 1 downTo 0).firstOrNull { pumpsOn[it] } ?: -1
        if (last < 0) {
            tuneStart = -1
            recordedExitIdx = -1
        } else {
            var s = last
            while (s > 0 && pumpsOn[s - 1]) s--
            tuneStart = s
            recordedExitIdx = if (last + 1 < n) last + 1 else -1
        }
    }

    /** Last sample at or before [time] (the first one when time is earlier than all). */
    fun indexAt(time: Double): Int {
        if (n == 0 || time <= t[0]) return 0
        var lo = 0
        var hi = n - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (t[mid] <= time) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** Latest sample with the pumps running at or before [i] (the operating point of the PD view). */
    fun tuneIndexAtOrBefore(i: Int): Int? = (i downTo 0).firstOrNull { pumpsOn[it] } ?: tuneStart.takeIf { it >= 0 }

    /**
     * cpfix_thermal_initial + cpfix_thermal_next over all samples: true = relaxed (the override
     * applies), false = stock thermal. [override] off: never relaxed. Samples without a reading keep the state.
     */
    fun relaxStates(override: Boolean, hi: Int, lo: Int): BooleanArray {
        val out = BooleanArray(n)
        if (!override) return out
        var active: Boolean? = null
        for (i in 0 until n) {
            val temp = samples[i].tempDc
            if (temp != null) {
                val cur = active ?: thermalInitial(temp, hi)
                active = thermalNext(temp, hi, lo, cur)
            }
            out[i] = active ?: false
        }
        return out
    }

    private fun vbatAt(time: Double): Int? {
        var i = indexAt(time)
        val stop = (i - 3).coerceAtLeast(0)
        while (i >= stop) {
            samples[i].vbatMv?.let { return it }
            i--
        }
        return null
    }

    /**
     * Vendor taper end replayed on the recorded vbat: one check per second from the start of the run,
     * vbat >= fv - 5 counts, a check below resets; the fourth in a row ends TUNE (FCC already at its
     * 2600 mA floor in the recording, so no reduction step can intervene). Null: not reached while
     * the pumps were recorded running.
     */
    fun taperExit(fv: Int): Double? {
        if (tuneStart < 0) return null
        val endT = recordedExitT ?: tEnd
        var count = 0
        var tick = ceil(t[tuneStart])
        while (tick <= endT + 0.5) {
            val v = vbatAt(tick)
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

    /** Pump exit under the given parameters: a cap below 2500 mA holds the pumps at once, else the taper. */
    fun predictedExit(capMa: Int, fv: Int): Double? {
        if (tuneStart >= 0 && capMa in 1 until Vendor.PUMP_MIN_FCC_MA) return t[tuneStart]
        return taperExit(fv)
    }

    fun exitChanged(pred: Double?): Boolean {
        val rec = recordedExitT ?: return pred != null
        return pred == null || abs(pred - rec) > 1.5
    }

    private fun counter(i: Int, node: String, key: String): Int = samples[i].counter(node, key) ?: 0

    /** A soft-reset exit or a PD re-attach counted around sample [e]. */
    fun pdResetAt(e: Int): Boolean {
        val a = (e - 1).coerceAtLeast(0)
        val b = (e + 1).coerceAtMost(n - 1)
        return counterDelta(counter(a, Status.SOFTRESET, "exits"), counter(b, Status.SOFTRESET, "exits")) > 0 ||
            counterDelta(counter(a, Status.PD_RECOVERY, "reattaches"), counter(b, Status.PD_RECOVERY, "reattaches")) > 0
    }

    fun capActive(i: Int, capMa: Int): Boolean {
        if (capMa <= 0) return false
        val fcc = samples[i].fccEffMa ?: return true
        return capMa < fcc
    }

    /** Limiting factor at sample [i]; with the pumps off: the reason they stopped, kept from that moment. */
    fun limitAt(i: Int, relax: BooleanArray, fv: Int, pred: Double?, capMa: Int): Limit? {
        val s = samples[i]
        if (pumpsOn[i]) {
            if (capActive(i, capMa)) return Limit.MANUAL
            if (s.status[Status.SOURCE_LIMIT]?.get("hold") == "1") return Limit.SOURCE
            if (!relax[i] && (s.thermalLevel ?: 0) > 0) return Limit.THERMAL
            val v = s.vbatMv
            if (v != null && v >= fv - Vendor.NEAR_FULL_MV) return Limit.NEAR_FULL
            if (pred != null && t[i] >= pred) return Limit.NEAR_FULL
            return null
        }
        val e = (i downTo 1).firstOrNull { pumpsOn[it - 1] && !pumpsOn[it] } ?: return null
        if (pdResetAt(e)) return Limit.PD_RESET
        return limitAt(e - 1, relax, fv, pred, capMa)
    }

    /** Runs of one limit while the pumps were running (the bar under the state strip), from sample [from] on. */
    fun limitSpans(relax: BooleanArray, fv: Int, pred: Double?, capMa: Int, from: Int = 0): List<LimitSpan> {
        val out = ArrayList<LimitSpan>()
        var i = from
        while (i < n) {
            val l = if (pumpsOn[i]) limitAt(i, relax, fv, pred, capMa) else null
            if (l == null) {
                i++
                continue
            }
            var j = i
            while (j + 1 < n && pumpsOn[j + 1] && limitAt(j + 1, relax, fv, pred, capMa) == l) j++
            out += LimitSpan(i, j, l)
            i = j + 1
        }
        return out
    }
}
