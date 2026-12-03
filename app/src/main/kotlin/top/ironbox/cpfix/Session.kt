package top.ironbox.cpfix

/*
 * The one data model of the page: static information plus a list of samples. The app fills it from
 * the history node and its own live polling; the design harness from a recording (SessionJson.kt).
 * Pure Kotlin, covered by JVM unit tests.
 */

/** Keys of the key=value status nodes kept per sample. */
object Status {
    const val STARTUP = "startup"
    const val SOFTRESET = "softreset"
    const val PD_RECOVERY = "pdRecovery"
    const val SOURCE_LIMIT = "sourceLimit"
    const val TCPC_RX = "tcpcRx"
    val all = listOf(SOFTRESET, PD_RECOVERY, SOURCE_LIMIT, STARTUP, TCPC_RX)

    /** PDM state with the pumps running (TUNE). */
    const val STATE_TUNE = "3"
}

/** One moment of the charge; null = not known at that moment. [t] in seconds, one clock per session. */
data class Sample(
    val t: Double,
    val vbatMv: Int? = null,
    /** Positive while charging. */
    val ibatMa: Int? = null,
    /** Battery temperature in 0.1 °C. */
    val tempDc: Int? = null,
    val soc: Int? = null,
    /** Vendor thermal level (charge_control_limit). */
    val thermalLevel: Int? = null,
    /** Charger VBUS at the PMIC (history node only). */
    val vbusMv: Int? = null,
    val cpmVbusMv: Int? = null,
    val cpmIbusMa: Int? = null,
    val cpsVbusMv: Int? = null,
    val cpsIbusMa: Int? = null,
    val reqVbusMv: Int? = null,
    val reqIbusMa: Int? = null,
    val fccEffMa: Int? = null,
    val thermalActive: Int? = null,
    val fvEffMv: Int? = null,
    val online: Int? = null,
    /** key=value status nodes by [Status] key. */
    val status: Map<String, Map<String, String>> = emptyMap(),
) {
    val pumpsOn: Boolean get() = status[Status.STARTUP]?.get("state") == Status.STATE_TUNE

    fun counter(node: String, key: String): Int? = status[node]?.get(key)?.toIntOrNull()
}

data class Session(
    val version: String,
    /** Decoded PDOs of the charger, in order. */
    val pdos: List<Pdo>,
    val params: Map<String, Int>,
    val patches: List<PatchLine>,
    val samples: List<Sample>,
    /** /sys/module/cpfix present: edits apply at once; otherwise they only go to cpfix.conf. */
    val moduleLoaded: Boolean = true,
    /** Wall-clock time (ms since 1970) of the newest sample; null = unknown (times are then shown as "ago"). */
    val newestWallMs: Long? = null,
)

/** Applied or observed patch point whose bytes are as expected. */
fun PatchLine.ok(): Boolean = matches && (state == "active" || state == "observe")

/** "a=1 b=x" (one status node) as a map. */
fun parseKv(text: String): Map<String, String> =
    Regex("""(\w+)=(\S+)""").findAll(text).associate { it.groupValues[1] to it.groupValues[2] }

/** One live poll (dump of [Paths.poll]) as a sample at time [t]. */
fun liveSample(m: Map<String, String>, t: Double): Sample {
    val l = buildLive(m)
    fun int(path: String) = m[path]?.trim()?.toIntOrNull()
    return Sample(
        t = t,
        vbatMv = l.batteryMv,
        ibatMa = l.batteryChargeMa,
        tempDc = l.batteryTemp,
        soc = l.soc,
        thermalLevel = l.chargeControlLimit,
        cpmVbusMv = l.cpMasterVbusMv,
        cpmIbusMa = l.cpMasterIbusMa,
        cpsVbusMv = l.cpSlaveVbusMv,
        cpsIbusMa = l.cpSlaveIbusMa,
        reqVbusMv = l.requestVbusMv,
        reqIbusMa = l.requestIbusMa,
        fccEffMa = l.fccEffectiveMa,
        thermalActive = l.thermalActive,
        fvEffMv = int(Paths.FV_EFFECTIVE),
        online = int(Paths.USB_ONLINE),
        status = Paths.status.mapValues { (_, path) -> m[path]?.let(::parseKv).orEmpty() }.filterValues { it.isNotEmpty() },
    )
}

/**
 * History first, then the live samples taken after its last record; at most [keepS] seconds up to
 * the newest sample.
 */
fun mergeSamples(history: List<Sample>, live: List<Sample>, keepS: Double = 1800.0): List<Sample> {
    val lastH = history.lastOrNull()?.t ?: Double.NEGATIVE_INFINITY
    val all = history + live.filter { it.t > lastH }
    val end = all.lastOrNull()?.t ?: return all
    return all.filter { it.t >= end - keepS }
}

// ---------------------------------------------------------------- events from cumulative counters

enum class EventKind(val node: String, val key: String) {
    SOFT_RESET_TOLERATED(Status.SOFTRESET, "tolerated"),
    SOFT_RESET_EXIT(Status.SOFTRESET, "exits"),
    HARD_RESET(Status.PD_RECOVERY, "hard_resets"),
    SOURCE_HOLD(Status.SOURCE_LIMIT, "holds"),
    SOURCE_PROBE(Status.SOURCE_LIMIT, "probes"),
}

/** [count] events of [kind] counted between the previous known value and sample [index]. */
data class ChargeEvent(val index: Int, val kind: EventKind, val count: Int)

/**
 * Increase of a counter kept mod 65536. A decrease of more than half the range is a reset (module
 * reloaded), not 65 000 events.
 */
fun counterDelta(prev: Int, cur: Int): Int {
    val d = (cur - prev) and 0xffff
    return if (d >= 0x8000) 0 else d
}

/** Positive differences of the cumulative counters between consecutive known values. */
fun counterEvents(samples: List<Sample>): List<ChargeEvent> {
    val out = ArrayList<ChargeEvent>()
    for (kind in EventKind.entries) {
        var prev: Int? = null
        for ((i, s) in samples.withIndex()) {
            val v = s.counter(kind.node, kind.key) ?: continue
            val p = prev
            prev = v
            if (p == null) continue
            val d = counterDelta(p, v)
            if (d > 0) out += ChargeEvent(i, kind, d)
        }
    }
    return out.sortedBy { it.index }
}

/**
 * Samples with the slowly varying readings carried forward over gaps (the history node's 2 s rows know
 * only temperature and counters), for the places that show one moment: the power path and the V×I plane.
 * Battery current and pump currents are not carried: a missing value is not "still charging".
 */
fun forwardFill(samples: List<Sample>): List<Sample> {
    var soc: Int? = null
    var vbat: Int? = null
    var cpm: Int? = null
    var cps: Int? = null
    var reqV: Int? = null
    var reqA: Int? = null
    var fcc: Int? = null
    return samples.map { s ->
        soc = s.soc ?: soc
        vbat = s.vbatMv ?: vbat
        cpm = s.cpmVbusMv ?: cpm
        cps = s.cpsVbusMv ?: cps
        reqV = s.reqVbusMv ?: reqV
        reqA = s.reqIbusMa ?: reqA
        fcc = s.fccEffMa ?: fcc
        s.copy(soc = soc, vbatMv = vbat, cpmVbusMv = cpm, cpsVbusMv = cps, reqVbusMv = reqV, reqIbusMa = reqA, fccEffMa = fcc)
    }
}
