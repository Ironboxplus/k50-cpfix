package top.ironbox.cpfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MergeTest {
    private fun s(t: Double, vbat: Int? = 4200) = Sample(t = t, vbatMv = vbat)

    @Test
    fun liveSamplesAppendAfterTheHistory() {
        val history = listOf(s(90.0), s(91.0), s(92.0))
        val live = listOf(s(91.5, 1), s(92.0, 2), s(93.0), s(94.0))
        val m = mergeSamples(history, live)
        assertEquals(listOf(90.0, 91.0, 92.0, 93.0, 94.0), m.map { it.t })
        // the history wins where both have the moment
        assertEquals(4200, m[2].vbatMv)
    }

    @Test
    fun withoutHistoryItIsLiveOnly() {
        assertEquals(listOf(5.0, 6.0), mergeSamples(emptyList(), listOf(s(5.0), s(6.0))).map { it.t })
        assertTrue(mergeSamples(emptyList(), emptyList()).isEmpty())
    }

    @Test
    fun keepsTheNewestWindowOnly() {
        val history = (0..10).map { s(it * 100.0) }
        val m = mergeSamples(history, listOf(s(1005.0)), keepS = 300.0)
        assertEquals(listOf(800.0, 900.0, 1000.0, 1005.0), m.map { it.t })
    }

    @Test
    fun historyAndLiveShareOneClockAndOneCounterStream() {
        val h = parseHistory(
            "# cpfix history v1 now_ms=10000 n=1 cap=1800\n" +
                "9000 1 3 3 4430 8962 640 610 1250 4420 1810 68 335 2600 9422 1750 338 1 0 0 3 0 6 12\n",
            nowS = 500.0,
        )
        val live = listOf(
            Sample(t = 500.5, status = mapOf(Status.PD_RECOVERY to mapOf("hard_resets" to "3"))),
            Sample(t = 501.5, status = mapOf(Status.PD_RECOVERY to mapOf("hard_resets" to "4"))),
        )
        val m = mergeSamples(h, live)
        assertEquals(listOf(499.0, 500.5, 501.5), m.map { it.t })
        val ev = counterEvents(m).filter { it.kind == EventKind.HARD_RESET }
        assertEquals(1, ev.size)
        assertEquals(2, ev[0].index)
    }

    @Test
    fun forwardFillCarriesSlowValuesButNotCurrents() {
        val a = Sample(t = 0.0, soc = 70, vbatMv = 4300, ibatMa = 1500, cpmIbusMa = 600, fccEffMa = 2600)
        val b = Sample(t = 2.0, tempDc = 335)
        val f = forwardFill(listOf(a, b))
        assertEquals(70, f[1].soc)
        assertEquals(4300, f[1].vbatMv)
        assertEquals(2600, f[1].fccEffMa)
        assertNull(f[1].ibatMa)
        assertNull(f[1].cpmIbusMa)
        assertEquals(335, f[1].tempDc)
    }
}
