package top.ironbox.cpfix

import java.util.Locale
import kotlin.math.abs

/** Formatted content of the ongoing charging-power notification (pure Kotlin, JVM-tested). */
data class PowerNotice(
    val title: String,
    val text: String,
    val charging: Boolean,
)

/**
 * Format one [Paths.notifyPoll] dump into a compact notification showing real-time wattage.
 * Shows charger input power + battery net charging power when charge pumps are running,
 * or battery charging power during standard 5V/QC buck charging.
 */
fun formatPowerNotice(raw: Map<String, String>, fallbackCharging: Boolean? = null): PowerNotice {
    val live = buildLive(raw)
    val startup = raw["${Paths.CPFIX}/startup"]?.let(::parseKv).orEmpty()
    val statusStr = raw[Paths.BATTERY_STATUS]?.trim()
    val usbOnline = raw[Paths.USB_ONLINE]?.trim()?.toIntOrNull()

    val isDischarging = statusStr.equals("Discharging", ignoreCase = true)
    val isFull = statusStr.equals("Full", ignoreCase = true)
    val isCharging = when {
        statusStr.equals("Charging", ignoreCase = true) -> true
        isFull && usbOnline == 1 -> true
        isDischarging -> false
        usbOnline != null -> usbOnline == 1
        fallbackCharging != null -> fallbackCharging
        else -> (live.batteryChargeMa ?: 0) > 0
    }

    val inMw = live.cpInputMw
    val batMw = live.batteryMw
    val vbusMv = live.cpMasterVbusMv ?: live.cpSlaveVbusMv
    val ibusMa = live.cpIbusTotalMa
    val vbatMv = live.batteryMv
    val ibatMa = live.batteryChargeMa
    val soc = live.soc
    val tempDc = live.batteryTemp

    // Support both cpfix-loaded startup status and stock fast-charging when cpfix.ko is unloaded.
    val pumpsRunning = if (startup.isNotEmpty()) {
        startup["state"] == Status.STATE_TUNE
    } else {
        (inMw ?: 0L) >= 2000L && (ibusMa ?: 0) >= 200
    }
    val enabledMask = startup["enabled"]?.toIntOrNull()

    if (!isCharging) {
        val parts = buildList {
            if (batMw != null) add(String.format(Locale.US, "功耗 %.1f W", abs(batMw) / 1000.0))
            if (soc != null) add("$soc%")
            if (tempDc != null) add(String.format(Locale.US, "%.1f°C", tempDc / 10.0))
        }
        return PowerNotice(
            title = "未在充电",
            text = parts.joinToString(" · ").ifEmpty { "等待接入电源" },
            charging = false,
        )
    }

    val usePumpInput = pumpsRunning && inMw != null && inMw >= 2000L
    val title = buildString {
        if (usePumpInput) {
            val mode = if (enabledMask == 1) "单泵快充" else "快充"
            append(String.format(Locale.US, "%s %.1f W", mode, inMw / 1000.0))
            if (batMw != null && batMw >= 50L) {
                append(String.format(Locale.US, "（入电 %.1f W）", batMw / 1000.0))
            }
        } else if (isFull) {
            append("已充满")
        } else if (batMw != null) {
            val w = batMw / 1000.0
            val cleanW = if (abs(w) < 0.05) 0.0 else w
            if (cleanW >= 0.05) {
                append(String.format(Locale.US, "充电 %.1f W", cleanW))
            } else {
                append(String.format(Locale.US, "充电中（净 %.1f W）", cleanW))
            }
        } else {
            append("充电中")
        }
        if (soc != null) append(" · $soc%")
        if (tempDc != null) append(String.format(Locale.US, " · %.1f°C", tempDc / 10.0))
    }

    val detail = buildList {
        if (usePumpInput && vbusMv != null && ibusMa != null) {
            add(String.format(Locale.US, "输入 %.2f V / %.2f A", vbusMv / 1000.0, ibusMa / 1000.0))
        }
        if (vbatMv != null && ibatMa != null) {
            val sign = if (ibatMa >= 0) "+" else ""
            add(String.format(Locale.US, "电池 %.2f V / %s%.2f A", vbatMv / 1000.0, sign, ibatMa / 1000.0))
        } else if (vbatMv != null) {
            add(String.format(Locale.US, "电池 %.2f V", vbatMv / 1000.0))
        }
        if (!usePumpInput && !isFull) {
            add("常规充电")
        }
    }.joinToString("  |  ")

    return PowerNotice(
        title = title,
        text = detail.ifEmpty { "正在采集充电遥测…" },
        charging = true,
    )
}
