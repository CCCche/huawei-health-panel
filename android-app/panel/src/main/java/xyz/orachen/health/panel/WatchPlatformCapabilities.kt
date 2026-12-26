package xyz.orachen.health.panel

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject

internal data class WatchPlatformCapabilitySet(
    val colorOs: Boolean,
    val liveWindow: Boolean,
    val deviceSpace: Boolean,
    val clock: Boolean,
    val calendar: Boolean,
    val weather: Boolean = false,
) {
    fun supports(capability: String): Boolean = when (capability) {
        "live_window" -> liveWindow
        "device_space" -> deviceSpace
        "clock" -> clock
        "calendar" -> calendar
        "weather" -> weather
        "scope_reload" -> liveWindow || deviceSpace || clock || calendar
        else -> true
    }
}

internal object WatchPlatformCapabilityPolicy {
    private val featureCapabilities = mapOf(
        "coloros_live" to "live_window",
        "game_flashback" to "live_window",
        "device_space" to "device_space",
        "alarm_bridge" to "clock",
        "timer_bridge" to "clock",
        "calendar_bridge" to "calendar",
        "weather_sync" to "weather",
    )

    fun supportsFeature(
        capabilities: WatchPlatformCapabilitySet,
        feature: String,
    ): Boolean {
        val capability = featureCapabilities[feature] ?: return true
        return capabilities.supports(capability)
    }

    fun unsupportedFeatures(
        capabilities: WatchPlatformCapabilitySet,
    ): Set<String> = featureCapabilities
        .filterValues { capability -> !capabilities.supports(capability) }
        .keys
}

internal object WatchPlatformCapabilityDetector {
    private const val UMS_PACKAGE = "com.oplus.pantanal.ums"
    private const val DEVICE_SPACE_PACKAGE = "com.heytap.mydevices"
    private const val CLOCK_PACKAGE = "com.coloros.alarmclock"
    private const val CALENDAR_PACKAGE = "com.coloros.calendar"

    fun read(context: Context): WatchPlatformCapabilitySet {
        val manager = context.applicationContext.packageManager
        val liveWindow = available(manager, UMS_PACKAGE)
        val deviceSpace = available(manager, DEVICE_SPACE_PACKAGE)
        val clock = available(manager, CLOCK_PACKAGE)
        val calendar = available(manager, CALENDAR_PACKAGE)
        return WatchPlatformCapabilitySet(
            colorOs = liveWindow || deviceSpace || clock || calendar,
            liveWindow = liveWindow,
            deviceSpace = deviceSpace,
            clock = clock,
            calendar = calendar,
            weather = available(manager, "com.coloros.weather.service"),
        )
    }

    fun supports(context: Context, capability: String): Boolean =
        read(context).supports(capability)

    fun supportsFeature(context: Context, feature: String): Boolean =
        WatchPlatformCapabilityPolicy.supportsFeature(read(context), feature)

    fun stateJson(context: Context): String {
        val capabilities = read(context)
        return JSONObject()
            .put("coloros", capabilities.colorOs)
            .put("live_window", capabilities.liveWindow)
            .put("device_space", capabilities.deviceSpace)
            .put("clock", capabilities.clock)
            .put("calendar", capabilities.calendar)
            .put("weather", capabilities.weather)
            .put("scope_reload", capabilities.supports("scope_reload"))
            .toString()
    }

    /**
     * Removes preferences imported from another OS and clears work that this system cannot show.
     */
    fun reconcileFeatures(context: Context) {
        val app = context.applicationContext
        val unsupported = WatchPlatformCapabilityPolicy.unsupportedFeatures(read(app))
        if (unsupported.isEmpty()) return
        val preferences = WatchFeaturePreferences.read(app)
        for (feature in unsupported) {
            if (!preferences.optBoolean(feature, false)) continue
            if (!WatchFeaturePreferences.set(app, feature, false)) continue
            WatchDiagnosticLog.info(
                app,
                "feature",
                "unsupported_feature_cleared",
                mapOf("feature" to feature),
            )
            when (feature) {
                "coloros_live" -> WatchLiveWindowQueue.clear()
                "game_flashback" -> WatchGameFlashbackManager.onFeatureChanged(app, false)
                "device_space" -> WatchDeviceSpacePublisher.publishEnabled(app, false)
                "alarm_bridge" -> WatchReminderQueue.clearKind(WatchReminderKind.ALARM)
                "timer_bridge" -> WatchReminderQueue.clearKind(WatchReminderKind.TIMER)
                "calendar_bridge" -> WatchReminderQueue.clearKind(WatchReminderKind.CALENDAR)
            }
        }
    }

    private fun available(manager: PackageManager, packageName: String): Boolean {
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.getApplicationInfo(
                    packageName,
                    PackageManager.ApplicationInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                manager.getApplicationInfo(packageName, 0)
            }
        }.getOrNull() ?: return false
        return info.enabled &&
            (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
    }
}
