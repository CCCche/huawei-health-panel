package xyz.orachen.health.panel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Lets ColorOS Device Space request the last HP snapshot after its process restarts.
 * It exposes no health data and accepts only the installed MyDevices system package.
 */
class WatchDeviceSpacePullReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext
        if (intent?.action != "${app.packageName}${WatchDeviceSpaceModel.PULL_SUFFIX}") return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val uid = sentFromUid
        if (uid < 0) return
        val packages = app.packageManager.getPackagesForUid(uid)
        if (packages?.contains(HOST_PACKAGE) != true) return
        WatchDeviceSpacePublisher.publishCurrent(app)
        if (intent.getBooleanExtra(WatchDeviceSpaceModel.EXTRA_REFRESH, false)) {
            WatchAutoSyncService.refreshDeviceSpace(app)
        }
    }

    private companion object {
        const val HOST_PACKAGE = "com.heytap.mydevices"
    }
}
