package top.ironbox.cpfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EventsTest {
    private fun sample(i: Int, pumps: Boolean, tolerated: Int = 0, hard: Int = 0, exits: Int = 0, vbat: Int = 4300) = Sample(
        t = i.toDouble(), vbatMv = vbat, ibatMa = 2000, tempDc = 330, soc = 70,
        status = mapOf(
            Status.STARTUP to mapOf("state" to if (pumps) "3" else "0"),
            Status.SOFTRESET to mapOf("tolerated" to tolerated.toString(), "exits" to exits.toString()),
            Status.PD_RECOVERY to mapOf("reattaches" to hard.toString()),
        ),
    )

    private fun chips(samples: List<Sample>, since: Double = 0.0, until: Double = 1e9): List<EventChip> {
        val rules = Rules(samples)
        val relax = rules.relaxStates(true, 420, 410)
        return chipEvents(rules, relax, fv = 4440, pred = null, capMa = 0, since = since, until = until)
    }

    @Test
    fun pumpExitCarriesTheReasonAndNewestComesFirst() {
        // pumps run 0..9 near full, stop at 10, run again at 15
        val s = (0 until 20).map { sample(it, pumps = it < 10 || it >= 15, vbat = 4430) }
        val c = chips(s)
        assertEquals(listOf("进泵", "退泵"), c.map { it.title })
        assertEquals(15.0, c[0].t, 0.0)
        assertEquals("接近满电", c[1].reason)
        assertEquals("退泵 · 接近满电", c[1].text)
    }

    @Test
    fun counterEventsBecomeChips() {
        val s = (0 until 30).map {
            sample(it, pumps = true, tolerated = if (it >= 5) 1 else 0, hard = if (it >= 20) 1 else 0, exits = if (it >= 25) 1 else 0)
        }
        val c = chips(s)
        assertEquals(listOf("软复位 · 退出快充", "自动重连 · PD 掉线", "软复位 · 已容忍"), c.map { it.text })
        assertTrue(c[0].critical)
        assertTrue(c[1].critical)
        assertTrue(!c[2].critical)
    }

    @Test
    fun onlyEventsInsideTheWindow() {
        val s = (0 until 30).map { sample(it, pumps = true, tolerated = if (it >= 5) 1 else 0, hard = if (it >= 20) 1 else 0) }
        assertEquals(listOf("自动重连 · PD 掉线"), chips(s, since = 10.0).map { it.text })
        assertEquals(listOf("软复位 · 已容忍"), chips(s, until = 10.0).map { it.text })
        assertTrue(chips((0 until 30).map { sample(it, pumps = true) }).isEmpty())
    }

    @Test
    fun aPdResetBehindThePumpExitIsTheReason() {
        val s = (0 until 20).map { sample(it, pumps = it < 10, exits = if (it >= 10) 1 else 0) }
        val exit = chips(s).first { it.title == "退泵" }
        assertEquals("PD 复位", exit.reason)
        assertTrue(exit.critical)
    }
}
