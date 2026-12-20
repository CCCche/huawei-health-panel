package xyz.orachen.health.panel

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import org.json.JSONObject

/** Coordinates the system battery exemption with HP's existing connected-device sync service. */
internal object WatchKeepAlive {
    private const val PREFERENCES = "watch_keepalive_prefs"
    private const val KEY_LAST_REQUEST = "last_request"

    fun stateJson(context: Context): String {
        val status = readStatus(context.applicationContext)
        val presentation = WatchKeepAlivePolicy.present(status)
        return JSONObject()
            .put("phase", presentation.phase)
            .put("message", presentation.message)
            .put("action_label", presentation.actionLabel)
            .put("actionable", presentation.actionable)
            .put("battery_optimization_exempt", status.batteryOptimizationExempt)
            .put("background_sync_enabled", status.backgroundSyncEnabled)
            .put("watch_linked", status.watchLinked)
            .put("service_running", status.serviceRunning)
            .put("last_request", status.lastRequest)
            .toString()
    }

    fun prepare(context: Context): Boolean {
        val app = context.applicationContext
        val saved = WatchFeaturePreferences.set(app, "background_sync", true)
        if (!saved) return false
        preferences(app).edit().putString(KEY_LAST_REQUEST, "requested").commit()
        WatchAutoSyncService.start(app)
        WatchDiagnosticLog.info(app, "keepalive", "keepalive_requested")
        return true
    }

    fun finishRequest(context: Context) {
        val app = context.applicationContext
        val exempt = isBatteryOptimizationExempt(app)
        preferences(app).edit()
            .putString(KEY_LAST_REQUEST, if (exempt) "granted" else "denied")
            .commit()
        if (exempt) WatchAutoSyncService.start(app)
        WatchDiagnosticLog.info(
            app,
            "keepalive",
            "keepalive_finished",
            mapOf("success" to exempt),
        )
    }

    fun shouldRestoreAfterBoot(context: Context): Boolean =
        WatchKeepAlivePolicy.shouldRestoreAfterBoot(readStatus(context.applicationContext))

    fun requestIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}"),
        )

    fun backgroundSettingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}"),
        )

    fun isBatteryOptimizationExempt(context: Context): Boolean {
        val power = context.getSystemService(PowerManager::class.java) ?: return false
        return runCatching {
            power.isIgnoringBatteryOptimizations(context.packageName)
        }.getOrDefault(false)
    }

    private fun readStatus(app: Context): WatchKeepAliveStatus = WatchKeepAliveStatus(
        batteryOptimizationExempt = isBatteryOptimizationExempt(app),
        backgroundSyncEnabled = WatchFeaturePreferences.read(app)
            .optBoolean("background_sync", false),
        watchLinked = WatchDevicePreferences.device(app) != null,
        serviceRunning = WatchAutoSyncService.running,
        lastRequest = preferences(app).getString(KEY_LAST_REQUEST, "none") ?: "none",
    )

    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences(
        PREFERENCES,
        Context.MODE_PRIVATE,
    )
}
