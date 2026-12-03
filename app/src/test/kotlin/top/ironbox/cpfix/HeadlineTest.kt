package top.ironbox.cpfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import top.ironbox.cpfix.ui.Tone
import top.ironbox.cpfix.ui.agoWords
import top.ironbox.cpfix.ui.currentText
import top.ironbox.cpfix.ui.headline
import top.ironbox.cpfix.ui.windowWords

class HeadlineTest {
    private val charging = Sample(t = 0.0, vbatMv = 4430, ibatMa = 1800, soc = 80, cpmIbusMa = 900, cpsIbusMa = 900, online = 1)

    @Test
    fun pumpsRunning() {
        val h = headline(charging, 1800, pumps = true, limit = null, highSoc = 88)
        assertEquals("双泵快充", h.text)
        assertEquals("1.8 A · 8.0 W", h.detail)
        assertEquals(Tone.GOOD, h.tone)
    }

    @Test
    fun limitedBySomething() {
        assertTrue(headline(charging, 1800, true, Limit.THERMAL, 88).text.startsWith("温控限流中"))
        assertEquals(Tone.WARN, headline(charging, 1800, true, Limit.THERMAL, 88).tone)
    }

    @Test
    fun pumpsStoppedNearFullSaysWhy() {
        val h = headline(charging, 400, false, Limit.NEAR_FULL, 88)
        assertEquals("快充已停：电池接近满电", h.text)
        assertEquals("5 V 直充 · 0.4 A · 4.43 V", h.detail)
        assertTrue(headline(charging, 400, false, Limit.PD_RESET, 88).tone == Tone.CRITICAL)
    }

    @Test
    fun noCharger() {
        assertEquals("未连接充电器", headline(charging.copy(online = 0), -300, false, null, 88).text)
    }

    @Test
    fun dischargeIsSigned() {
        assertEquals("−0.4 A 放电", currentText(-400))
        assertEquals("1.8 A", currentText(1800))
    }

    @Test
    fun words() {
        assertEquals("2 分 10 秒前", agoWords(130.0))
        assertEquals("10 分钟前", windowWords(600.0))
        assertEquals("5 分钟前", windowWords(299.0))
        assertEquals("90 秒前", windowWords(90.0))
        assertEquals("45 秒前", agoWords(45.0))
    }
}
