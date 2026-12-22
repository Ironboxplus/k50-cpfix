package top.ironbox.cpfix

import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Android 14–16 compliant charging trigger via JobScheduler (replaces static ACTION_POWER_CONNECTED
 * manifest receivers which are blocked since API 26). Starts [PowerNotifyService] if permitted; if
 * background FGS start is restricted by OS policy, updates the notification directly while charging.
 */
class PowerMonitorJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (!PowerNotifyPrefs.isEnabled(this) || !PowerNotifyService.hasPermission(this)) {
            return false
        }
        if (PowerNotifyService.sync(this)) {
            // Foreground service took over cleanly.
            return false
        }
        // Fallback when background FGS start is blocked: keep updating while this charging job runs.
        PowerNotifyService.ensureChannel(this)
        job?.cancel()
        job = scope.launch {
            val nm = getSystemService(NotificationManager::class.java)
            val pm = getSystemService(PowerManager::class.java)
            var lastTitle = ""
            var lastText = ""
            var hasRoot = false
            var rootRetryAt = 0L
            while (isActive) {
                if (!PowerNotifyPrefs.isEnabled(this@PowerMonitorJobService) ||
                    !PowerNotifyService.isPluggedIn(this@PowerMonitorJobService) ||
                    PowerNotifyService.isRunning
                ) {
                    break
                }
                if (pm?.isInteractive == false) {
                    delay(10_000L)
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
                val notice = PowerNotifyService.readCurrentNotice(this@PowerMonitorJobService, hasRoot, true)
                if (!isActive || !PowerNotifyPrefs.isEnabled(this@PowerMonitorJobService)) break
                if (notice.title != lastTitle || notice.text != lastText) {
                    lastTitle = notice.title
                    lastText = notice.text
                    nm.notify(
                        PowerNotifyService.NOTIFICATION_ID,
                        PowerNotifyService.buildNotification(this@PowerMonitorJobService, notice.title, notice.text),
                    )
                }
                delay(2000L)
            }
            if (!PowerNotifyService.isRunning) {
                nm.cancel(PowerNotifyService.NOTIFICATION_ID)
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        job?.cancel()
        if (!PowerNotifyService.isRunning) {
            getSystemService(NotificationManager::class.java)?.cancel(PowerNotifyService.NOTIFICATION_ID)
        }
        // Reschedule for the next time a charger is connected if preference is still on.
        return PowerNotifyPrefs.isEnabled(this)
    }

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID = 4202

        fun syncSchedule(context: Context) {
            val appCtx = context.applicationContext
            val js = appCtx.getSystemService(JobScheduler::class.java) ?: return
            if (!PowerNotifyPrefs.isEnabled(appCtx)) {
                js.cancel(JOB_ID)
                return
            }
            if (js.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(appCtx, PowerMonitorJobService::class.java))
                .setRequiresCharging(true)
                .setPersisted(true)
                .build()
            js.schedule(info)
        }
    }
}

/** Non-exported boot receiver (delivered only by system_server) to ensure charging job & FGS are active. */
class PowerBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            PowerNotifyService.sync(context)
        }
    }
}
