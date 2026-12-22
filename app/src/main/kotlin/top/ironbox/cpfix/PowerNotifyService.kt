package top.ironbox.cpfix

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

object PowerNotifyPrefs {
    private const val FILE = "cpfix_ui"
    private const val KEY = "power_notify"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY, enabled)
            .apply()
    }
}

/**
 * Lightweight foreground service that displays live charging power in a silent ongoing notification
 * while a charger is connected, pauses polling completely while the screen is off, and exits
 * immediately when unplugged.
 */
class PowerNotifyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var latestStartId = 0
    @Volatile private var screenOn = true
    @Volatile private var lastTitle = ""
    @Volatile private var lastText = ""

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> screenOn = false
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    wakeSignal.trySend(Unit)
                }
                Intent.ACTION_POWER_DISCONNECTED -> {
                    stopSelf(latestStartId)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureChannel(this)
        screenOn = getSystemService(PowerManager::class.java)?.isInteractive != false
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        // Always satisfy Android 14+ foreground-service start contract before any early stopSelf(),
        // reusing lastTitle/lastText so resuming MainActivity never clobbers live wattage.
        val title = lastTitle.ifEmpty { "实时充电功率" }
        val text = lastText.ifEmpty { "正在读取充电数据…" }
        startForeground(
            NOTIFICATION_ID,
            buildNotification(this, title, text),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        val shouldStop = intent?.action == ACTION_STOP ||
            !PowerNotifyPrefs.isEnabled(this) ||
            !hasPermission(this) ||
            !isPluggedIn(this)
        if (shouldStop) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (pollJob?.isActive != true) {
            pollJob = scope.launch { pollLoop() }
        } else {
            wakeSignal.trySend(Unit)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        runCatching { unregisterReceiver(stateReceiver) }
        pollJob?.cancel()
        scope.cancel()
        wakeSignal.close()
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        super.onDestroy()
    }

    private suspend fun pollLoop() {
        val nm = getSystemService(NotificationManager::class.java)
        var unpluggedStreak = 0
        var hasRoot = false
        var rootRetryAt = 0L

        while (scope.isActive) {
            if (!PowerNotifyPrefs.isEnabled(this@PowerNotifyService)) {
                stopSelf(latestStartId)
                return
            }
            if (!screenOn) {
                // Zero wakeups / zero I2C polling while the screen is off.
                if (!isPluggedIn(this@PowerNotifyService)) {
                    stopSelf(latestStartId)
                    return
                }
                withTimeoutOrNull(30_000L) { wakeSignal.receiveCatching() }
                continue
            }

            val now = System.currentTimeMillis()
            if (!hasRoot && now >= rootRetryAt) {
                hasRoot = try {
                    Root.available()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (!hasRoot) rootRetryAt = now + 30_000L
            }

            val plugged = isPluggedIn(this@PowerNotifyService)
            val notice = readCurrentNotice(this@PowerNotifyService, hasRoot, plugged)

            if (!notice.charging && !plugged) {
                unpluggedStreak++
                if (unpluggedStreak >= 2) {
                    stopSelf(latestStartId)
                    return
                }
            } else {
                unpluggedStreak = 0
                if (!scope.isActive || !PowerNotifyPrefs.isEnabled(this@PowerNotifyService)) {
                    return
                }
                if (notice.title != lastTitle || notice.text != lastText) {
                    lastTitle = notice.title
                    lastText = notice.text
                    nm.notify(NOTIFICATION_ID, buildNotification(this@PowerNotifyService, notice.title, notice.text))
                }
            }
            withTimeoutOrNull(POLL_ON_MS) { wakeSignal.receiveCatching() }
        }
    }

    companion object {
        const val CHANNEL_ID = "cpfix_live_power"
        const val NOTIFICATION_ID = 4201
        const val ACTION_STOP = "top.ironbox.cpfix.STOP_POWER_NOTIFY"
        private const val POLL_ON_MS = 2000L

        @Volatile
        var isRunning: Boolean = false
            private set

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val ch = NotificationChannel(
                CHANNEL_ID,
                "实时充电功率",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "充电时在通知栏实时显示输入与电池功率"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(ch)
        }

        fun buildNotification(context: Context, title: String, text: String): Notification {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_bolt)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(pi)
                .build()
        }

        suspend fun readCurrentNotice(context: Context, hasRoot: Boolean, plugged: Boolean): PowerNotice {
            if (hasRoot) {
                val raw = try {
                    Root.dumpFast(Paths.notifyPoll)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyMap()
                }
                if (raw.isNotEmpty()) return formatPowerNotice(raw, plugged)
            }
            return fallbackNotice(context, plugged)
        }

        fun fallbackNotice(context: Context, plugged: Boolean): PowerNotice {
            val bm = context.getSystemService(BatteryManager::class.java)
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val statusCode = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
                ?: BatteryManager.BATTERY_STATUS_UNKNOWN
            val statusStr = when (statusCode) {
                BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
                BatteryManager.BATTERY_STATUS_FULL -> "Full"
                BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> if (plugged) "Not charging" else "Discharging"
                else -> if (plugged) "Charging" else "Discharging"
            }
            val mv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)?.takeIf { it > 0 }
            val soc = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)?.takeIf { it >= 0 }
            val temp = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)?.takeIf { it > 0 }
            val uaNow = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            val raw = buildMap {
                put(Paths.BATTERY_STATUS, statusStr)
                put(Paths.USB_ONLINE, if (plugged) "1" else "0")
                if (mv != null) put("${Paths.BATTERY}/voltage_now", (mv * 1000).toString())
                if (uaNow != null && uaNow != Int.MIN_VALUE) {
                    // Align sign with BatteryManager status so ROM HAL sign quirks never invert wattage:
                    // sysfs current_now is negative while charging, positive while discharging.
                    val mag = abs(uaNow)
                    val sysfsUa = when (statusCode) {
                        BatteryManager.BATTERY_STATUS_CHARGING -> -mag
                        BatteryManager.BATTERY_STATUS_DISCHARGING -> mag
                        else -> if (plugged) -mag else mag
                    }
                    put("${Paths.BATTERY}/current_now", sysfsUa.toString())
                }
                if (soc != null) put("${Paths.BATTERY}/capacity", soc.toString())
                if (temp != null) put("${Paths.BATTERY}/temp", temp.toString())
            }
            return formatPowerNotice(raw, plugged)
        }

        fun hasPermission(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        fun isPluggedIn(context: Context): Boolean {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            return plugged != 0
        }

        /** Try starting foreground service; returns true if running or started. */
        fun sync(context: Context): Boolean {
            val appCtx = context.applicationContext
            PowerMonitorJobService.syncSchedule(appCtx)
            if (!PowerNotifyPrefs.isEnabled(appCtx) || !hasPermission(appCtx) || !isPluggedIn(appCtx)) {
                stop(appCtx)
                return false
            }
            if (isRunning) return true
            ensureChannel(appCtx)
            return runCatching {
                appCtx.startForegroundService(Intent(appCtx, PowerNotifyService::class.java))
                true
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                appCtx.stopService(Intent(appCtx, PowerNotifyService::class.java))
            }
            runCatching {
                appCtx.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            }
        }
    }
}
