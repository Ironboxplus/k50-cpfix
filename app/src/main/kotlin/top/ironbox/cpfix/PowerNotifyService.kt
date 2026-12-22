package top.ironbox.cpfix

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
 * while a charger is connected, and automatically exits once unplugged.
 */
class PowerNotifyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    private var lastTitle = ""
    private var lastText = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || !PowerNotifyPrefs.isEnabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        val initial = buildNotification("实时充电功率", "正在读取充电数据…")
        startForeground(
            NOTIFICATION_ID,
            initial,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        if (pollJob?.isActive != true) {
            pollJob = scope.launch { pollLoop() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        pollJob?.cancel()
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private suspend fun pollLoop() {
        val nm = getSystemService(NotificationManager::class.java)
        val pm = getSystemService(PowerManager::class.java)
        var unpluggedStreak = 0
        val hasRoot = runCatching { Root.available() }.getOrDefault(false)

        while (scope.isActive) {
            if (!PowerNotifyPrefs.isEnabled(this@PowerNotifyService)) {
                stopSelf()
                return
            }
            val plugged = isPluggedIn(this@PowerNotifyService)
            val notice = if (hasRoot) {
                val raw = runCatching { Root.dump(Paths.notifyPoll) }.getOrDefault(emptyMap())
                if (raw.isNotEmpty()) formatPowerNotice(raw, plugged) else fallbackNotice(plugged)
            } else {
                fallbackNotice(plugged)
            }

            if (!notice.charging && !plugged) {
                unpluggedStreak++
                if (unpluggedStreak >= 2) {
                    stopSelf()
                    return
                }
            } else {
                unpluggedStreak = 0
                if (notice.title != lastTitle || notice.text != lastText) {
                    lastTitle = notice.title
                    lastText = notice.text
                    nm.notify(NOTIFICATION_ID, buildNotification(notice.title, notice.text))
                }
            }
            val intervalMs = if (pm?.isInteractive == false) POLL_OFF_MS else POLL_ON_MS
            delay(intervalMs)
        }
    }

    private fun fallbackNotice(plugged: Boolean): PowerNotice {
        val bm = getSystemService(BatteryManager::class.java)
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val mv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)?.takeIf { it > 0 }
        val soc = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)?.takeIf { it >= 0 }
        val temp = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)?.takeIf { it > 0 }
        val uaNow = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val raw = buildMap {
            put(Paths.BATTERY_STATUS, if (plugged) "Charging" else "Discharging")
            if (mv != null) put("${Paths.BATTERY}/voltage_now", (mv * 1000).toString())
            if (uaNow != null && uaNow != Int.MIN_VALUE) {
                // Android BatteryManager reports positive uA while charging; sysfs is negative while charging.
                put("${Paths.BATTERY}/current_now", (-uaNow).toString())
            }
            if (soc != null) put("${Paths.BATTERY}/capacity", soc.toString())
            if (temp != null) put("${Paths.BATTERY}/temp", temp.toString())
        }
        return formatPowerNotice(raw, plugged)
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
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

    companion object {
        const val CHANNEL_ID = "cpfix_live_power"
        const val NOTIFICATION_ID = 4201
        const val ACTION_STOP = "top.ironbox.cpfix.STOP_POWER_NOTIFY"
        private const val POLL_ON_MS = 2000L
        private const val POLL_OFF_MS = 5000L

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

        fun hasPermission(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        fun isPluggedIn(context: Context): Boolean {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            return plugged != 0
        }

        fun sync(context: Context) {
            val appCtx = context.applicationContext
            if (!PowerNotifyPrefs.isEnabled(appCtx) || !hasPermission(appCtx) || !isPluggedIn(appCtx)) {
                stop(appCtx)
                return
            }
            ensureChannel(appCtx)
            runCatching {
                appCtx.startForegroundService(Intent(appCtx, PowerNotifyService::class.java))
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.applicationContext.stopService(Intent(context.applicationContext, PowerNotifyService::class.java))
            }
        }
    }
}
