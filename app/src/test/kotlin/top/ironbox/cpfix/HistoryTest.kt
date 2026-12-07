package top.ironbox.cpfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryTest {
    private val text = """
        # cpfix history v1 now_ms=385200000 n=3 cap=1800
        # t_ms src state en vbus mvbus mibus sibus tibus vbat ibat soc tbat fcc req_mv req_ma temp thermal sr_tol sr_exit hr sl_mode sl_holds sl_probes
        385144072 1 3 3 32767 8962 640 610 1250 4420 -1810 68 335 2600 9422 1750 338 1 0 0 3 0 6 12
        385200000 2 -1 -1 -1 -1 -1 -1 -1 -1 -1 -1 -1 -1 -1 -1 335 1 0 0 3 0 6 12
    """.trimIndent()

    @Test
    fun vendorRowKeepsEveryColumn() {
        val s = parseHistory(text, nowS = 1000.0)[0]
        assertEquals(1000.0 + (385144072 - 385200000) / 1000.0, s.t, 1e-9)
        assertEquals(4420, s.vbatMv)
        assertEquals(1810, s.ibatMa)
        assertEquals(68, s.soc)
        assertEquals(338, s.tempDc)
        // legacy 0.2.41/0.2.42 rows clamped raw uV to 32767; still ignored as unknown
        assertNull(s.vbusMv)
        assertEquals(8962, s.cpmVbusMv)
        assertEquals(640, s.cpmIbusMa)
        assertEquals(610, s.cpsIbusMa)
        assertEquals(2600, s.fccEffMa)
        assertEquals(9422, s.reqVbusMv)
        assertEquals(1750, s.reqIbusMa)
        assertEquals(1, s.thermalActive)
        assertTrue(s.pumpsOn)
        assertEquals(3, s.counter(Status.PD_RECOVERY, "reattaches"))
        assertEquals(6, s.counter(Status.SOURCE_LIMIT, "holds"))
        assertEquals(12, s.counter(Status.SOURCE_LIMIT, "probes"))
        assertEquals("0", s.status[Status.SOURCE_LIMIT]?.get("hold"))
    }

    @Test
    fun scaledVbusMvIsKept() {
        val row = """
            # cpfix history v1 now_ms=714587300 n=1 cap=1800
            714587300 1 3 3 9068 9086 1439 1470 2909 4426 -4719 47 342 6480 9660 3210 342 1 0 0 0 0 0 0
        """.trimIndent()
        val s = parseHistory(row, nowS = 1000.0).single()
        assertEquals(9068, s.vbusMv)
        assertEquals(9086, s.cpmVbusMv)
    }

    @Test
    fun quietRowKnowsOnlyTemperatureThermalAndCounters() {
        val s = parseHistory(text, nowS = 1000.0)[1]
        assertEquals(1000.0, s.t, 1e-9)
        assertEquals(335, s.tempDc)
        assertEquals(1, s.thermalActive)
        assertNull(s.vbatMv)
        assertNull(s.ibatMa)
        assertNull(s.soc)
        assertNull(s.cpmVbusMv)
        assertNull(s.reqVbusMv)
        assertNull(s.fccEffMa)
        // state -1: treated as pumps off
        assertFalse(s.pumpsOn)
        assertNull(s.status[Status.STARTUP])
        assertEquals(12, s.counter(Status.SOURCE_LIMIT, "probes"))
    }

    @Test
    fun sourceLimitModeOneIsAHold() {
        val row = "100 1 3 3 4430 8962 640 610 1250 4420 1810 68 335 2600 9422 1750 338 1 0 0 3 1 6 12"
        val s = parseHistory("# cpfix history v1 now_ms=100 n=1 cap=1800\n$row\n", 0.0)[0]
        assertEquals("1", s.status[Status.SOURCE_LIMIT]?.get("hold"))
        assertEquals("1", s.status[Status.SOURCE_LIMIT]?.get("mode"))
    }

    @Test
    fun withoutHeaderTheLastRecordIsNow() {
        val body = text.lines().filterNot { it.startsWith("#") }.joinToString("\n")
        val out = parseHistory(body, nowS = 50.0)
        assertEquals(50.0, out.last().t, 1e-9)
        assertEquals(50.0 - 55.928, out.first().t, 1e-9)
    }

    @Test
    fun badLinesAreSkipped() {
        val out = parseHistory(text + "\n1 2 3\nabc " + "x ".repeat(30) + "\n\n", 0.0)
        assertEquals(2, out.size)
        assertTrue(parseHistory("", 0.0).isEmpty())
        assertTrue(parseHistory("# cpfix history v1 now_ms=1 n=0 cap=1800\n", 0.0).isEmpty())
    }

    @Test
    fun ibatIsNegativeWhileChargingLikeCurrentNow() {
        // device 12-04, 17 W charge: battery/current_now -3854000 µA, history ibat -3779
        assertEquals(3779, historyIbatMa(-3779))
        // charger online but the battery feeds the phone (pumps starting, buck off)
        assertEquals(-987, historyIbatMa(987))
        val live = liveSample(mapOf("${Paths.BATTERY}/current_now" to "-3854000"), t = 0.0)
        assertEquals(3854, live.ibatMa)
    }

    private fun row(t: Int, tol: Int, exit: Int, hr: Int, holds: Int = 0, probes: Int = 0) =
        "$t 1 3 3 4430 8962 640 610 1250 4420 1810 68 335 2600 9422 1750 338 1 $tol $exit $hr 0 $holds $probes"

    @Test
    fun countersBecomeEventsAndWrapMod65536() {
        val rows = listOf(
            row(0, 65534, 0, 3), row(1000, 65535, 0, 3), row(2000, 1, 1, 3), row(3000, 1, 1, 4, 1, 0),
            row(4000, 1, 1, 4, 1, 1),
        ).joinToString("\n")
        val samples = parseHistory("# cpfix history v1 now_ms=4000 n=5 cap=1800\n$rows\n", 0.0)
        val ev = counterEvents(samples)
        fun count(k: EventKind) = ev.filter { it.kind == k }.sumOf { it.count }
        // 65534 -> 65535 -> 1: one, then two (wrapping through 0)
        assertEquals(3, count(EventKind.SOFT_RESET_TOLERATED))
        assertEquals(1, count(EventKind.SOFT_RESET_EXIT))
        assertEquals(1, count(EventKind.REATTACH))
        assertEquals(1, count(EventKind.SOURCE_HOLD))
        assertEquals(1, count(EventKind.SOURCE_PROBE))
        // the re-attach is attached to the record where the counter moved
        assertEquals(3, ev.single { it.kind == EventKind.REATTACH }.index)
        val soft = ev.filter { it.kind == EventKind.SOFT_RESET_TOLERATED || it.kind == EventKind.SOFT_RESET_EXIT }
        assertEquals(listOf(1, 2, 2), soft.map { it.index })
    }

    @Test
    fun counterDeltaTreatsABigDropAsAReset() {
        assertEquals(3, counterDelta(65535, 2))
        assertEquals(0, counterDelta(7, 7))
        assertEquals(5, counterDelta(7, 12))
        // module reloaded: counter fell back to a small value, not 65 000 events
        assertEquals(0, counterDelta(5000, 3))
    }

    @Test
    fun softResetWindowCountsTheLast120Seconds() {
        val rows = listOf(row(0, 0, 0, 0), row(10_000, 1, 0, 0), row(20_000, 3, 0, 0), row(200_000, 3, 0, 0))
            .joinToString("\n")
        val s = parseHistory("# cpfix history v1 now_ms=200000 n=4 cap=1800\n$rows\n", 0.0)
        val inWindow = s.map { it.counter(Status.SOFTRESET, "in_window") }
        assertEquals(listOf(0, 1, 3, 0), inWindow)
    }
}
