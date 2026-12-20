package xyz.orachen.health.panel

import android.content.Context
import org.json.JSONObject

internal data class WatchBatteryAlertSettings(
    val phoneLowToWatch: Boolean = false,
    val phoneLowThreshold: Int = 20,
    val phoneFullToWatch: Boolean = false,
    val watchLowToPhone: Boolean = false,
    val watchLowThreshold: Int = 20,
    val watchFullToPhone: Boolean = false,
    val watchChargeThreshold: Int = 100,
) {
    val anyEnabled: Boolean
        get() = phoneLowToWatch || phoneFullToWatch || watchLowToPhone || watchFullToPhone

    val watchesNeedSampling: Boolean
        get() = watchLowToPhone || watchFullToPhone

    fun normalized(): WatchBatteryAlertSettings = copy(
        phoneLowThreshold = phoneLowThreshold.coerceIn(1, 80),
        watchLowThreshold = watchLowThreshold.coerceIn(1, 80),
        watchChargeThreshold = watchChargeThreshold.coerceIn(60, 100),
    )

    fun toJson(): JSONObject = JSONObject()
        .put("phone_low_to_watch", phoneLowToWatch)
        .put("phone_low_threshold", phoneLowThreshold.coerceIn(1, 80))
        .put("phone_full_to_watch", phoneFullToWatch)
        .put("watch_low_to_phone", watchLowToPhone)
        .put("watch_low_threshold", watchLowThreshold.coerceIn(1, 80))
        .put("watch_full_to_phone", watchFullToPhone)
        .put("watch_charge_threshold", watchChargeThreshold.coerceIn(60, 100))
}

internal object WatchBatteryAlertPreferences {
    private const val PREFERENCES = "watch_battery_alerts"

    fun read(context: Context): WatchBatteryAlertSettings {
        val p = context.applicationContext.getSharedPreferences(
            PREFERENCES,
            Context.MODE_PRIVATE,
        )
        return WatchBatteryAlertSettings(
            phoneLowToWatch = p.getBoolean("phone_low_to_watch", false),
            phoneLowThreshold = p.getInt("phone_low_threshold", 20),
            phoneFullToWatch = p.getBoolean("phone_full_to_watch", false),
            watchLowToPhone = p.getBoolean("watch_low_to_phone", false),
            watchLowThreshold = p.getInt("watch_low_threshold", 20),
            watchFullToPhone = p.getBoolean("watch_full_to_phone", false),
            watchChargeThreshold = p.getInt("watch_charge_threshold", 100),
        ).normalized()
    }

    fun stateJson(context: Context): String = read(context).toJson().toString()

    fun saveJson(context: Context, raw: String): Boolean {
        if (raw.length > 16_000) return false
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        val settings = WatchBatteryAlertSettings(
            phoneLowToWatch = root.optBoolean("phone_low_to_watch", false),
            phoneLowThreshold = root.optInt("phone_low_threshold", 20),
            phoneFullToWatch = root.optBoolean("phone_full_to_watch", false),
            watchLowToPhone = root.optBoolean("watch_low_to_phone", false),
            watchLowThreshold = root.optInt("watch_low_threshold", 20),
            watchFullToPhone = root.optBoolean("watch_full_to_phone", false),
            watchChargeThreshold = root.optInt("watch_charge_threshold", 100),
        ).normalized()
        return context.applicationContext.getSharedPreferences(
            PREFERENCES,
            Context.MODE_PRIVATE,
        ).edit()
            .putBoolean("phone_low_to_watch", settings.phoneLowToWatch)
            .putInt("phone_low_threshold", settings.phoneLowThreshold)
            .putBoolean("phone_full_to_watch", settings.phoneFullToWatch)
            .putBoolean("watch_low_to_phone", settings.watchLowToPhone)
            .putInt("watch_low_threshold", settings.watchLowThreshold)
            .putBoolean("watch_full_to_phone", settings.watchFullToPhone)
            .putInt("watch_charge_threshold", settings.watchChargeThreshold)
            .commit()
    }
}
