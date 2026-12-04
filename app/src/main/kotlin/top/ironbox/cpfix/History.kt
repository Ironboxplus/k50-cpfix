package top.ironbox.cpfix

/*
 * /sys/kernel/cpfix/history (module 0.2.41): the charge as the kernel recorded it, oldest first.
 *
 *   # cpfix history v1 now_ms=<ms since boot> n=<records> cap=1800
 *   # t_ms src state en vbus mvbus mibus sibus tibus vbat ibat soc tbat fcc req_mv req_ma temp thermal
 *   #   sr_tol sr_exit hr sl_mode sl_holds sl_probes
 *   <24 integers per line>
 *
 * -1 = not known. Pure Kotlin, covered by JVM unit tests.
 */

const val HISTORY_FIELDS = 24

/**
 * Battery current in mA, positive while charging, from the node's `ibat` column. The column is in mA
 * and negative while charging, like battery/current_now (checked on the device 12-04 during a 17 W
 * charge: current_now -3854000 µA, history ibat -3779).
 */
fun historyIbatMa(raw: Int): Int = -raw

/** Window of the soft-reset budget (softreset window_ms on the device: 120 s). */
private const val SR_WINDOW_S = 120.0

/**
 * Records of the history node as samples. Record time t_ms is mapped so that the moment the node was
 * read (the header's now_ms) is [nowS] on the caller's clock; without a header the last record is "now".
 */
fun parseHistory(text: String, nowS: Double): List<Sample> {
    var headerNowMs: Long? = null
    val rows = ArrayList<IntArray>()
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        if (line.startsWith("#")) {
            Regex("""now_ms=(\d+)""").find(line)?.let { headerNowMs = it.groupValues[1].toLongOrNull() }
            continue
        }
        val f = line.split(Regex("\\s+"))
        if (f.size < HISTORY_FIELDS) continue
        val v = IntArray(HISTORY_FIELDS)
        var ok = true
        for (k in 0 until HISTORY_FIELDS) {
            v[k] = f[k].toLongOrNull()?.toInt() ?: run { ok = false; 0 }
        }
        if (ok) rows += v
    }
    if (rows.isEmpty()) return emptyList()
    val now = (headerNowMs ?: rows.last()[0].toLong()).toDouble()
    val out = ArrayList<Sample>(rows.size)
    for (v in rows) out += historySample(v, nowS + (v[0] - now) / 1000.0)
    return withSoftResetWindow(out)
}

/** -1 is "not known"; ±32767 is a value the kernel clamped to 16 bits (vbus reads 32767), not a reading. */
private fun known(v: Int): Int? = if (v == -1 || v >= 32767 || v <= -32767) null else v

private fun historySample(v: IntArray, t: Double): Sample {
    val state = v[2]
    val mvbus = known(v[5])
    val status = LinkedHashMap<String, Map<String, String>>()
    if (state != -1) {
        status[Status.STARTUP] = buildMap {
            put("state", state.toString())
            known(v[3])?.let { put("enabled", it.toString()) }
        }
    }
    status[Status.SOFTRESET] = mapOf("tolerated" to v[18].toString(), "exits" to v[19].toString())
    status[Status.PD_RECOVERY] = mapOf("hard_resets" to v[20].toString())
    status[Status.SOURCE_LIMIT] = buildMap {
        put("holds", v[22].toString())
        put("probes", v[23].toString())
        known(v[21])?.let { put("mode", it.toString()); put("hold", if (it == 1) "1" else "0") }
    }
    return Sample(
        t = t,
        vbatMv = known(v[9]),
        ibatMa = known(v[10])?.let(::historyIbatMa),
        tempDc = known(v[16]),
        soc = known(v[11]),
        vbusMv = known(v[4]),
        cpmVbusMv = mvbus,
        // both pumps sit on the same bus; the node keeps one VBUS for them
        cpsVbusMv = mvbus,
        cpmIbusMa = known(v[6]),
        cpsIbusMa = known(v[7]),
        reqVbusMv = known(v[14]),
        reqIbusMa = known(v[15]),
        fccEffMa = known(v[13]),
        thermalActive = known(v[17]),
        status = status,
    )
}

/** softreset in_window: soft resets tolerated during the 120 s before each record. */
private fun withSoftResetWindow(samples: List<Sample>): List<Sample> {
    val tol = samples.map { it.counter(Status.SOFTRESET, "tolerated") ?: 0 }
    val out = ArrayList<Sample>(samples.size)
    var lo = 0
    for (i in samples.indices) {
        while (samples[i].t - samples[lo].t > SR_WINDOW_S) lo++
        var inWindow = 0
        for (k in lo + 1..i) inWindow += counterDelta(tol[k - 1], tol[k])
        val sr = samples[i].status[Status.SOFTRESET].orEmpty() + ("in_window" to inWindow.toString())
        out += samples[i].copy(status = samples[i].status + (Status.SOFTRESET to sr))
    }
    return out
}
