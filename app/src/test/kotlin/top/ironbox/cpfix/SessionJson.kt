package top.ironbox.cpfix

import org.json.JSONObject

/**
 * design/data/session_20261204.json (design/tools/capture_to_json.py) as the app's [Session]: the
 * recorded session goes through the same model as the live data. Used by the JVM tests and, synced
 * into the build, by the design harness (design/proto).
 */
object SessionJson {
    fun parse(text: String): Session {
        val o = JSONObject(text)
        fun JSONObject.intOrNull(k: String): Int? = if (!has(k) || isNull(k)) null else getInt(k)
        fun JSONObject.strMap(): Map<String, String> = keys().asSequence().associateWith { get(it).toString() }
        val pdos = o.getJSONArray("pdos").let { a -> (0 until a.length()).mapNotNull { decodePdo(a.getString(it)) } }
        val params = o.getJSONObject("params").let { p -> p.keys().asSequence().associateWith { p.getInt(it) } }
        val patches = o.getJSONArray("patches").let { a ->
            (0 until a.length()).map {
                val m = a.getJSONObject(it).strMap()
                PatchLine(
                    id = m.getValue("id"), target = m.getValue("target"), addr = m.getValue("addr"),
                    expected = m.getValue("expected"), actual = m.getValue("actual"), state = m.getValue("state"),
                    hits = m.getValue("hits").toLong(),
                )
            }
        }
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
                    status = Status.all.associateWith { k -> s.optJSONObject(k)?.strMap() ?: emptyMap() }
                        .filterValues { it.isNotEmpty() },
                )
            }
        }
        return Session(
            version = o.getString("version"),
            pdos = pdos,
            params = params,
            patches = patches,
            samples = samples.sortedBy { it.t },
        )
    }
}
