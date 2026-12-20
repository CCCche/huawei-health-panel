package xyz.orachen.health.panel

import android.content.Context
import org.json.JSONObject

internal data class SavedWatchDevice(
    val address: String,
    val name: String,
)

internal object WatchDevicePreferences {
    private const val PREFERENCES = "watch_device_prefs"
    private const val KEY_ADDRESS = "address"
    private const val KEY_NAME = "name"
    private const val KEY_LAST_SYNC = "last_sync_ms"
    private const val KEY_LAST_MESSAGE = "last_message"
    private const val KEY_LAST_SUCCESS = "last_success"
    private const val KEY_LAST_BATTERY = "last_battery"
    private const val KEY_COMPATIBILITY = "compatibility_profile"

    fun device(context: Context): SavedWatchDevice? {
        val preferences = preferences(context)
        val address = preferences.getString(KEY_ADDRESS, null)?.takeIf(BluetoothAddress::isValid)
            ?: return null
        return SavedWatchDevice(
            address = address,
            name = preferences.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() }
                ?: "华为穿戴设备",
        )
    }

    fun remember(context: Context, address: String, name: String?) {
        if (!BluetoothAddress.isValid(address)) return
        preferences(context).edit()
            .putString(KEY_ADDRESS, address.uppercase())
            .putString(KEY_NAME, name?.takeIf { it.isNotBlank() } ?: "华为穿戴设备")
            .commit()
    }

    fun recordSync(
        context: Context,
        message: String,
        success: Boolean,
        battery: Int? = null,
        timestamp: Long = System.currentTimeMillis(),
    ) {
        val editor = preferences(context).edit()
            .putLong(KEY_LAST_SYNC, timestamp)
            .putString(KEY_LAST_MESSAGE, message.take(600))
            .putBoolean(KEY_LAST_SUCCESS, success)
        if (battery != null) editor.putInt(KEY_LAST_BATTERY, battery)
        editor.commit()
    }

    fun status(context: Context, backgroundRunning: Boolean): JSONObject {
        val preferences = preferences(context)
        val device = device(context)
        return JSONObject()
            .put("address", device?.address ?: JSONObject.NULL)
            .put("name", device?.name ?: JSONObject.NULL)
            .put("watch_linked", device != null)
            .put("last_sync_ms", preferences.getLong(KEY_LAST_SYNC, 0L))
            .put(
                "last_message",
                preferences.getString(KEY_LAST_MESSAGE, null) ?: JSONObject.NULL,
            )
            .put("last_success", preferences.getBoolean(KEY_LAST_SUCCESS, false))
            .put(
                "last_battery",
                preferences.contains(KEY_LAST_BATTERY)
                    .let { if (it) preferences.getInt(KEY_LAST_BATTERY, -1) else -1 },
            )
            .put("background_running", backgroundRunning)
            .put(
                "compatibility",
                preferences.getString(KEY_COMPATIBILITY, null)
                    ?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() }
                    ?: JSONObject.NULL,
            )
    }

    fun recordCompatibility(context: Context, profile: JSONObject) {
        preferences(context).edit()
            .putString(KEY_COMPATIBILITY, profile.toString().take(8_000))
            .commit()
    }

    fun lastBattery(context: Context): Int {
        val preferences = preferences(context)
        return if (preferences.contains(KEY_LAST_BATTERY)) {
            preferences.getInt(KEY_LAST_BATTERY, -1).coerceIn(-1, 100)
        } else {
            -1
        }
    }

    fun lastSyncMs(context: Context): Long =
        preferences(context).getLong(KEY_LAST_SYNC, 0L)

    fun lastSyncSucceeded(context: Context): Boolean =
        preferences(context).getBoolean(KEY_LAST_SUCCESS, false)

    fun lastSyncMessage(context: Context): String? =
        preferences(context).getString(KEY_LAST_MESSAGE, null)

    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences(
        PREFERENCES,
        Context.MODE_PRIVATE,
    )
}

private object BluetoothAddress {
    private val pattern = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
    fun isValid(value: String): Boolean = pattern.matches(value.uppercase())
}
