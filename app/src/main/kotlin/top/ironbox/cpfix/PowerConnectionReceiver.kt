package top.ironbox.cpfix

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Starts or stops [PowerNotifyService] automatically when the charger is plugged or unplugged. */
class PowerConnectionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_POWER_DISCONNECTED -> PowerNotifyService.stop(context)
            Intent.ACTION_POWER_CONNECTED, Intent.ACTION_BOOT_COMPLETED -> PowerNotifyService.sync(context)
        }
    }
}
