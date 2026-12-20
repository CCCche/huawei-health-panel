package xyz.orachen.health.panel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restores the opted-in foreground sync after Android delivers the normal boot broadcast. */
class WatchKeepAliveBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext
        if (!WatchKeepAlive.shouldRestoreAfterBoot(app)) return
        WatchDiagnosticLog.info(app, "keepalive", "boot_restore")
        WatchAutoSyncService.start(app)
    }
}
