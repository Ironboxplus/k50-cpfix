package top.ironbox.cpfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSampleTest {
    @Test
    fun pollPathsAreOneShellCommandWithoutThePdos() {
        assertTrue(Paths.poll.none { it.startsWith(Paths.ADAPTER) })
        assertTrue(Paths.poll.containsAll(Paths.live.filterNot { it.startsWith(Paths.ADAPTER) }))
        assertTrue("${Paths.CPFIX}/startup" in Paths.poll)
        assertTrue("${Paths.CPFIX}/source_limit" in Paths.poll)
        assertTrue(Paths.USB_ONLINE in Paths.poll)
        assertEquals(Paths.poll.size, Paths.poll.toSet().size)
        assertEquals(1, dumpCommand(Paths.poll).lines().size)
    }

    @Test
    fun kvLinesBecomeMaps() {
        val kv = parseKv("state=3 mode=1 converter=04,04 last_req=9502/1750")
        assertEquals("3", kv["state"])
        assertEquals("04,04", kv["converter"])
        assertEquals("9502/1750", kv["last_req"])
    }

    @Test
    fun aPollBecomesASample() {
        val m = mapOf(
            "${Paths.BATTERY}/voltage_now" to "4420000",
            "${Paths.BATTERY}/current_now" to "-1810000",
            "${Paths.BATTERY}/temp" to "338",
            "${Paths.BATTERY}/capacity" to "68",
            "${Paths.CP_MASTER}/cp_vbus" to "8962",
            "${Paths.CP_MASTER}/cp_ibus" to "640",
            "${Paths.CPFIX}/fcc_effective" to "2600",
            Paths.FV_EFFECTIVE to "4440",
            Paths.USB_ONLINE to "1",
            "${Paths.CPFIX}/startup" to "state=3 mode=1 enabled=3",
            "${Paths.CPFIX}/softreset" to "limit=10 in_window=2 tolerated=5 exits=1",
        )
        val s = liveSample(m, t = 12.5)
        assertEquals(12.5, s.t, 0.0)
        assertEquals(4420, s.vbatMv)
        assertEquals(1810, s.ibatMa)
        assertEquals(338, s.tempDc)
        assertEquals(68, s.soc)
        assertEquals(8962, s.cpmVbusMv)
        assertEquals(2600, s.fccEffMa)
        assertEquals(4440, s.fvEffMv)
        assertEquals(1, s.online)
        assertTrue(s.pumpsOn)
        assertEquals(5, s.counter(Status.SOFTRESET, "tolerated"))
        assertEquals(2, s.counter(Status.SOFTRESET, "in_window"))
        assertNull(s.cpsIbusMa)
        assertNull(s.status[Status.TCPC_RX])
    }

    @Test
    fun anEmptyPollIsStillASample() {
        val s = liveSample(emptyMap(), t = 1.0)
        assertFalse(s.pumpsOn)
        assertNull(s.vbatMv)
    }
}
