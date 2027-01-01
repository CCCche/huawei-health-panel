package xyz.orachen.health.panel

import android.content.Context
import org.json.JSONObject
import xyz.orachen.health.panel.watch.WatchHealthFile
import xyz.orachen.health.panel.watch.WatchHealthFileRetry
import xyz.orachen.health.panel.watch.WatchHealthFileSync

internal data class SavedWatchDevice(
    val address: String,
    val name: String,
)

internal object WatchDevicePreferences {
    private const val PREFERENCES = "watch_device_prefs"
    private const val KEY_ADDRESS = "address"
    private const val KEY_NAME = "name"
    private const val KEY_TRANSPORT_ADDRESS = "confirmed_transport_address"
    private const val KEY_TRANSPORT = "confirmed_transport"
    private const val KEY_HEALTH_AT = "health_attempt_ms"
    private const val KEY_HEALTH_MESSAGE = "health_message"
    private const val KEY_HEALTH_SUCCESS = "health_success"
    private const val KEY_HEALTH_SUCCESS_AT = "health_success_ms"
    private const val KEY_HEALTH_RESULT = "health_result"
    private const val KEY_HEALTH_STORED_AT = "health_stored_ms"
    private const val KEY_FILE_RETRY_ADDRESS = "health_file_retry_address"
    private const val KEY_FILE_RETRY = "health_file_retry_"
    private const val KEY_CONNECTION_AT = "connection_attempt_ms"
    private const val KEY_CONNECTION_SUCCESS = "connection_success"
    private const val KEY_INTERACTION_AT = "interaction_attempt_ms"
    private const val KEY_INTERACTION_RESULT = "interaction_result"
    private const val KEY_LAST_BATTERY = "last_battery"
    private const val KEY_COMPATIBILITY = "compatibility_profile"
    private const val KEY_ACCOUNT_ID = "huawei_account_id"
    private const val KEY_ACCOUNT_ID_PROBED_AT = "huawei_account_id_probed_at_ms"
    private const val ACCOUNT_ID_RETRY_INTERVAL_MS = 60 * 60 * 1000L
    private val OLD_USER_ID_REGEX = Regex("""name="old_user_id">([0-9]{6,32})</string>""")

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

    fun confirmedTransport(context: Context, address: String): WatchTransportKind? {
        val prefs = preferences(context)
        if (!address.equals(prefs.getString(KEY_TRANSPORT_ADDRESS, null), ignoreCase = true)) return null
        val code = prefs.getString(KEY_TRANSPORT, null)
        return WatchTransportKind.entries.firstOrNull { it.code == code }
    }

    fun confirmTransport(context: Context, address: String, kind: WatchTransportKind) {
        if (!BluetoothAddress.isValid(address) || confirmedTransport(context, address) == kind) return
        preferences(context).edit()
            .putString(KEY_TRANSPORT_ADDRESS, address)
            .putString(KEY_TRANSPORT, kind.code)
            .apply()
    }

    fun remember(context: Context, address: String, name: String?) {
        if (!BluetoothAddress.isValid(address)) return
        val preferences = preferences(context)
        val editor = preferences.edit()
            .putString(KEY_ADDRESS, address.uppercase())
            .putString(KEY_NAME, name?.takeIf { it.isNotBlank() } ?: "华为穿戴设备")
        if (!address.equals(preferences.getString(KEY_ADDRESS, null), ignoreCase = true)) {
            for (key in listOf(KEY_HEALTH_AT, KEY_HEALTH_MESSAGE, KEY_HEALTH_SUCCESS, KEY_HEALTH_SUCCESS_AT,
                KEY_HEALTH_RESULT, KEY_HEALTH_STORED_AT,
                KEY_CONNECTION_AT, KEY_CONNECTION_SUCCESS, KEY_INTERACTION_AT, KEY_INTERACTION_RESULT, KEY_LAST_BATTERY)) {
                editor.remove(key)
            }
        }
        editor.commit()
    }

    fun recordHealthSync(
        context: Context,
        message: String,
        success: Boolean,
        timestamp: Long = System.currentTimeMillis(),
    ) = recordHealthSync(
        context, message, if (success) WatchHealthSyncResult.COMPLETED else WatchHealthSyncResult.FAILED, timestamp,
    )

    fun recordHealthSync(
        context: Context,
        message: String,
        result: WatchHealthSyncResult,
        timestamp: Long = System.currentTimeMillis(),
    ) {
        if (result == WatchHealthSyncResult.NOT_REQUESTED) return
        val editor = preferences(context).edit()
            .putLong(KEY_HEALTH_AT, timestamp)
            .putString(KEY_HEALTH_MESSAGE, message.take(600))
            .putBoolean(KEY_HEALTH_SUCCESS, result == WatchHealthSyncResult.COMPLETED)
            .putString(KEY_HEALTH_RESULT, result.code)
        if (result.stored) editor.putLong(KEY_HEALTH_STORED_AT, timestamp)
        if (result == WatchHealthSyncResult.COMPLETED) editor.putLong(KEY_HEALTH_SUCCESS_AT, timestamp)
        editor.commit()
    }

    fun healthFileRetries(context: Context, address: String): Map<WatchHealthFile, WatchHealthFileRetry> {
        val prefs = preferences(context)
        if (!address.equals(prefs.getString(KEY_FILE_RETRY_ADDRESS, null), ignoreCase = true)) return emptyMap()
        return buildMap {
            for (file in WatchHealthFile.entries) {
                val key = KEY_FILE_RETRY + file.stream.key
                val failures = prefs.getInt("${key}_failures", 0)
                val retryAt = prefs.getLong("${key}_at_ms", 0L)
                if (failures in 1..WatchHealthFileSync.MAX_FAILURES && retryAt > 0L) {
                    put(file, WatchHealthFileRetry(failures, retryAt))
                }
            }
        }
    }

    fun recordHealthFileRetries(
        context: Context,
        address: String,
        updates: Map<WatchHealthFile, WatchHealthFileRetry?>,
    ) {
        if (updates.isEmpty() || !BluetoothAddress.isValid(address)) return
        val prefs = preferences(context)
        val sameDevice = address.equals(prefs.getString(KEY_FILE_RETRY_ADDRESS, null), ignoreCase = true)
        val editor = prefs.edit().putString(KEY_FILE_RETRY_ADDRESS, address)
        for (file in WatchHealthFile.entries) {
            if (sameDevice && file !in updates) continue
            val key = KEY_FILE_RETRY + file.stream.key
            val retry = updates[file]
            if (retry == null) {
                editor.remove("${key}_failures").remove("${key}_at_ms")
            } else {
                editor.putInt("${key}_failures", retry.failures).putLong("${key}_at_ms", retry.retryAtMs)
            }
        }
        editor.apply()
    }

    fun recordConnection(context: Context, success: Boolean, battery: Int? = null) {
        val editor = preferences(context).edit()
            .putLong(KEY_CONNECTION_AT, System.currentTimeMillis())
            .putBoolean(KEY_CONNECTION_SUCCESS, success)
        if (battery != null) editor.putInt(KEY_LAST_BATTERY, battery)
        editor.apply()
    }

    fun recordInteraction(context: Context, status: String) {
        preferences(context).edit()
            .putLong(KEY_INTERACTION_AT, System.currentTimeMillis())
            .putString(KEY_INTERACTION_RESULT, status)
            .apply()
    }

    fun status(context: Context, backgroundRunning: Boolean): JSONObject {
        val preferences = preferences(context)
        val device = device(context)
        return JSONObject()
            .put("address", device?.address ?: JSONObject.NULL)
            .put("name", device?.name ?: JSONObject.NULL)
            .put("watch_linked", device != null)
            .put("last_sync_ms", preferences.getLong(KEY_HEALTH_AT, 0L))
            .put("last_health_success_ms", preferences.getLong(KEY_HEALTH_SUCCESS_AT, 0L))
            .put(
                "last_message",
                preferences.getString(KEY_HEALTH_MESSAGE, null) ?: JSONObject.NULL,
            )
            .put("last_success", preferences.getBoolean(KEY_HEALTH_SUCCESS, false))
            .put("last_health_result", lastHealthResult(context).code)
            .put("last_connection_ms", preferences.getLong(KEY_CONNECTION_AT, 0L))
            .put("last_connection_success", preferences.getBoolean(KEY_CONNECTION_SUCCESS, false))
            .put("last_interaction_ms", preferences.getLong(KEY_INTERACTION_AT, 0L))
            .put("last_interaction_result", preferences.getString(KEY_INTERACTION_RESULT, null) ?: JSONObject.NULL)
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

    fun lastSuccessfulHealthSyncMs(context: Context): Long =
        preferences(context).getLong(KEY_HEALTH_SUCCESS_AT, 0L)

    fun lastStoredHealthSyncMs(context: Context): Long =
        preferences(context).getLong(KEY_HEALTH_STORED_AT, lastSuccessfulHealthSyncMs(context))

    fun lastHealthResult(context: Context): WatchHealthSyncResult {
        val prefs = preferences(context)
        val code = prefs.getString(KEY_HEALTH_RESULT, null)
        return WatchHealthSyncResult.entries.firstOrNull { it.code == code } ?: when {
            prefs.getLong(KEY_HEALTH_AT, 0L) <= 0L -> WatchHealthSyncResult.NOT_REQUESTED
            prefs.getBoolean(KEY_HEALTH_SUCCESS, false) -> WatchHealthSyncResult.COMPLETED
            else -> WatchHealthSyncResult.FAILED
        }
    }

    fun accountId(context: Context): String? {
        val preferences = preferences(context)
        val cached = preferences.getString(KEY_ACCOUNT_ID, null)?.trim()
        if (!cached.isNullOrEmpty() && cached.length >= 6 && cached.all(Char::isDigit)) {
            return cached
        }
        val now = System.currentTimeMillis()
        val lastProbed = preferences.getLong(KEY_ACCOUNT_ID_PROBED_AT, 0L)
        if (lastProbed > 0L && now - lastProbed < ACCOUNT_ID_RETRY_INTERVAL_MS) {
            return null
        }
        val probed = probeHuaweiHealthAccountId()
        preferences.edit()
            .putLong(KEY_ACCOUNT_ID_PROBED_AT, now)
            .apply {
                if (probed != null) putString(KEY_ACCOUNT_ID, probed)
            }
            .apply()
        return probed
    }

    fun setAccountId(context: Context, accountId: String?) {
        val cleaned = accountId?.trim()?.takeIf { it.length >= 6 && it.all(Char::isDigit) }
        preferences(context).edit()
            .putLong(KEY_ACCOUNT_ID_PROBED_AT, System.currentTimeMillis())
            .apply {
                if (cleaned != null) putString(KEY_ACCOUNT_ID, cleaned)
                else remove(KEY_ACCOUNT_ID)
            }
            .commit()
    }

    private fun probeHuaweiHealthAccountId(): String? = runCatching {
        val process = ProcessBuilder(
            "su",
            "-M",
            "-c",
            "cat /data/data/com.huawei.health/shared_prefs/login_data.xml",
        ).redirectErrorStream(true).start()
        val xml = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val exit = process.waitFor()
        if (exit != 0) return null
        OLD_USER_ID_REGEX.find(xml)?.groupValues?.getOrNull(1)
            ?.takeIf { it.length >= 6 && it.all(Char::isDigit) }
    }.getOrNull()

    fun lastSyncMessage(context: Context): String? =
        preferences(context).getString(KEY_HEALTH_MESSAGE, null)

    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences(
        PREFERENCES,
        Context.MODE_PRIVATE,
    )
}

private object BluetoothAddress {
    private val pattern = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
    fun isValid(value: String): Boolean = pattern.matches(value.uppercase())
}
