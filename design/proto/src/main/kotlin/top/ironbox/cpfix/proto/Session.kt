package top.ironbox.cpfix.proto

import org.json.JSONObject

/** One recorded sample (design/tools/capture_to_json.py); null = node unreadable. */
data class Sample(
    val t: Double,
    val vbatMv: Int?,
    val ibatMa: Int?,
    val tempDc: Int?,
    val soc: Int?,
    val thermalLevel: Int?,
    val cpmVbusMv: Int?,
    val cpmIbusMa: Int?,
    val cpsVbusMv: Int?,
    val cpsIbusMa: Int?,
    val reqVbusMv: Int?,
    val reqIbusMa: Int?,
    val fccEffMa: Int?,
    val thermalActive: Int?,
    val fvEffMv: Int?,
    val online: Int?,
    /** key=value status nodes: softreset, pdRecovery, sourceLimit, startup, tcpcRx */
    val status: Map<String, Map<String, String>>,
)

data class Session(
    val version: String,
    val pdos: List<String>,
    val params: Map<String, Int>,
    val patches: List<Map<String, String>>,
    val samples: List<Sample>,
)

fun parseSession(text: String): Session {
    val o = JSONObject(text)
    fun JSONObject.intOrNull(k: String): Int? = if (isNull(k) || !has(k)) null else getInt(k)
    fun JSONObject.strMap(): Map<String, String> = keys().asSequence().associateWith { get(it).toString() }
    val pdos = o.getJSONArray("pdos").let { a -> (0 until a.length()).map { a.getString(it) } }
    val params = o.getJSONObject("params").let { p -> p.keys().asSequence().associateWith { p.getInt(it) } }
    val patches = o.getJSONArray("patches").let { a -> (0 until a.length()).map { a.getJSONObject(it).strMap() } }
    val samples = o.getJSONArray("samples").let { a ->
        (0 until a.length()).map { i ->
            val s = a.getJSONObject(i)
            Sample(
                t = s.getDouble("t"),
                vbatMv = s.intOrNull("vbatMv"),
                ibatMa = s.intOrNull("ibatMa"),
                tempDc = s.intOrNull("tempDc"),
                soc = s.intOrNull("soc"),
                thermalLevel = s.intOrNull("thermalLevel"),
                cpmVbusMv = s.intOrNull("cpmVbusMv"),
                cpmIbusMa = s.intOrNull("cpmIbusMa"),
                cpsVbusMv = s.intOrNull("cpsVbusMv"),
                cpsIbusMa = s.intOrNull("cpsIbusMa"),
                reqVbusMv = s.intOrNull("reqVbusMv"),
                reqIbusMa = s.intOrNull("reqIbusMa"),
                fccEffMa = s.intOrNull("fccEffMa"),
                thermalActive = s.intOrNull("thermalActive"),
                fvEffMv = s.intOrNull("fvEffMv"),
                online = s.intOrNull("online"),
                status = listOf("softreset", "pdRecovery", "sourceLimit", "startup", "tcpcRx")
                    .associateWith { k -> s.optJSONObject(k)?.strMap() ?: emptyMap() },
            )
        }
    }
    return Session(o.getString("version"), pdos, params, patches, samples)
}
