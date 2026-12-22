package top.ironbox.cpfix

import android.app.Application
import com.topjohnwu.superuser.Shell

/** Initializes libsu once before any Activity, Service, or JobService can open the main shell. */
class CpfixApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Shell.setDefaultBuilder(Shell.Builder.create().setTimeout(10))
        PowerNotifyService.ensureChannel(this)
        PowerMonitorJobService.syncSchedule(this)
    }
}
