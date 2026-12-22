package top.ironbox.cpfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerNotificationTest {
    @Test
    fun formatsDualPumpFastChargePower() {
        val raw = mapOf(
            Paths.BATTERY_STATUS to "Charging",
            "${Paths.BATTERY}/voltage_now" to "4372000",
            "${Paths.BATTERY}/current_now" to "-4356000",
            "${Paths.BATTERY}/temp" to "357",
            "${Paths.BATTERY}/capacity" to "22",
            "${Paths.CP_MASTER}/cp_vbus" to "8932",
            "${Paths.CP_MASTER}/cp_ibus" to "1265",
            "${Paths.CP_SLAVE}/cp_vbus" to "8932",
            "${Paths.CP_SLAVE}/cp_ibus" to "1265",
            Paths.USB_ONLINE to "1",
            "${Paths.CPFIX}/startup" to "state=3 mode=1 pd_type=4 enabled=3",
        )
        val n = formatPowerNotice(raw)
        assertTrue(n.charging)
        assertTrue(n.title.startsWith("快充 22.6 W（入电 19.0 W）"))
        assertTrue(n.title.contains("22%"))
        assertTrue(n.title.contains("35.7°C"))
        assertTrue(n.text.contains("输入 8.93 V / 2.53 A"))
        assertTrue(n.text.contains("电池 4.37 V / +4.36 A"))
    }

    @Test
    fun formatsSingleMasterFastChargePower() {
        val raw = mapOf(
            Paths.BATTERY_STATUS to "Charging",
            "${Paths.BATTERY}/voltage_now" to "3590000",
            "${Paths.BATTERY}/current_now" to "-1500000",
            "${Paths.BATTERY}/temp" to "285",
            "${Paths.BATTERY}/capacity" to "2",
            "${Paths.CP_MASTER}/cp_vbus" to "7400",
            "${Paths.CP_MASTER}/cp_ibus" to "800",
            "${Paths.CP_SLAVE}/cp_vbus" to "7400",
            "${Paths.CP_SLAVE}/cp_ibus" to "3",
            Paths.USB_ONLINE to "1",
            "${Paths.CPFIX}/startup" to "state=3 mode=1 pd_type=4 enabled=1",
        )
        val n = formatPowerNotice(raw)
        assertTrue(n.charging)
        assertTrue(n.title.startsWith("单泵快充 5.9 W"))
    }

    @Test
    fun formatsRegularBuckCharging() {
        val raw = mapOf(
            Paths.BATTERY_STATUS to "Charging",
            "${Paths.BATTERY}/voltage_now" to "4100000",
            "${Paths.BATTERY}/current_now" to "-2000000",
            "${Paths.BATTERY}/temp" to "320",
            "${Paths.BATTERY}/capacity" to "45",
            Paths.USB_ONLINE to "1",
        )
        val n = formatPowerNotice(raw)
        assertTrue(n.charging)
        assertEquals("充电 8.2 W · 45% · 32.0°C", n.title)
        assertTrue(n.text.contains("常规充电"))
    }

    @Test
    fun detectsUnpluggedDischarging() {
        val raw = mapOf(
            Paths.BATTERY_STATUS to "Discharging",
            "${Paths.BATTERY}/voltage_now" to "4000000",
            "${Paths.BATTERY}/current_now" to "500000",
            "${Paths.BATTERY}/capacity" to "50",
            Paths.USB_ONLINE to "0",
        )
        val n = formatPowerNotice(raw)
        assertFalse(n.charging)
        assertEquals("未在充电", n.title)
    }

    @Test
    fun avoidsNegativeZeroAndSupportsStockFastChargeWithoutCpfixNode() {
        val nearZero = mapOf(
            Paths.BATTERY_STATUS to "Charging",
            "${Paths.BATTERY}/voltage_now" to "4000000",
            "${Paths.BATTERY}/current_now" to "5000", // -20 mW -> must format 0.0 W, not -0.0 W
            "${Paths.BATTERY}/capacity" to "50",
            Paths.USB_ONLINE to "1",
        )
        val n0 = formatPowerNotice(nearZero)
        assertTrue(n0.charging)
        assertFalse(n0.title.contains("-0.0"))
        assertTrue(n0.title.contains("0.0 W"))

        val stockPump = mapOf(
            Paths.BATTERY_STATUS to "Charging",
            "${Paths.BATTERY}/voltage_now" to "4200000",
            "${Paths.BATTERY}/current_now" to "-4000000",
            "${Paths.CP_MASTER}/cp_vbus" to "8600",
            "${Paths.CP_MASTER}/cp_ibus" to "1200",
            "${Paths.CP_SLAVE}/cp_vbus" to "8600",
            "${Paths.CP_SLAVE}/cp_ibus" to "1200",
            Paths.USB_ONLINE to "1",
        )
        val n1 = formatPowerNotice(stockPump)
        assertTrue(n1.title.startsWith("快充 20.6 W"))
        assertTrue(dumpCommandFast(listOf("/a", "/b")).contains("read -r v"))
    }
}
