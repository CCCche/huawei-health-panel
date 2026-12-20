package xyz.orachen.health.panel

import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.os.Build

/** Sends HP's watch snapshot to the HP LSPosed bridge inside ColorOS Device Space. */
internal object WatchDeviceSpacePublisher {
    private const val HOST_PACKAGE = "com.heytap.mydevices"
    private const val STATE_PREFERENCES = "watch_device_space_state"

    fun publishConnected(
        context: Context,
        device: SavedWatchDevice,
        batteryPercent: Int,
        charging: Boolean,
    ) {
        if (!WatchFeaturePreferences.read(context).optBoolean("device_space", false)) return
        rememberState(context, connected = true, batteryPercent, charging)
        send(
            context = context,
            device = device,
            connected = true,
            batteryPercent = batteryPercent,
            charging = charging,
            enabled = true,
        )
    }

    fun publishDisconnected(context: Context) {
        val device = WatchDevicePreferences.device(context) ?: return
        val enabled = WatchFeaturePreferences.read(context).optBoolean("device_space", false)
        rememberState(
            context,
            connected = false,
            batteryPercent = WatchDevicePreferences.lastBattery(context),
            charging = false,
        )
        send(
            context = context,
            device = device,
            connected = false,
            batteryPercent = WatchDevicePreferences.lastBattery(context),
            charging = false,
            enabled = enabled,
        )
    }

    fun publishEnabled(context: Context, enabled: Boolean) {
        val device = WatchDevicePreferences.device(context) ?: return
        rememberState(
            context,
            connected = false,
            batteryPercent = WatchDevicePreferences.lastBattery(context),
            charging = false,
        )
        send(
            context = context,
            device = device,
            connected = false,
            batteryPercent = WatchDevicePreferences.lastBattery(context),
            charging = false,
            enabled = enabled,
        )
    }

    fun publishCurrent(context: Context) {
        val device = WatchDevicePreferences.device(context) ?: return
        val enabled = WatchFeaturePreferences.read(context).optBoolean("device_space", false)
        val state = context.applicationContext.getSharedPreferences(
            STATE_PREFERENCES,
            Context.MODE_PRIVATE,
        )
        send(
            context = context,
            device = device,
            connected = enabled && state.getBoolean("connected", false),
            batteryPercent = if (state.contains("battery")) {
                state.getInt("battery", -1)
            } else {
                WatchDevicePreferences.lastBattery(context)
            },
            charging = enabled && state.getBoolean("charging", false),
            enabled = enabled,
        )
    }

    private fun rememberState(
        context: Context,
        connected: Boolean,
        batteryPercent: Int,
        charging: Boolean,
    ) {
        context.applicationContext.getSharedPreferences(
            STATE_PREFERENCES,
            Context.MODE_PRIVATE,
        ).edit()
            .putBoolean("connected", connected)
            .putInt("battery", batteryPercent.coerceIn(-1, 100))
            .putBoolean("charging", connected && charging)
            .apply()
    }

    private fun send(
        context: Context,
        device: SavedWatchDevice,
        connected: Boolean,
        batteryPercent: Int,
        charging: Boolean,
        enabled: Boolean,
    ) {
        val app = context.applicationContext
        val deviceId = WatchDeviceSpaceModel.syntheticDeviceId(device.address)
        val image = if (enabled) {
            runCatching {
                WatchDeviceSpaceImage.current(app, deviceId)
            }.getOrNull()
        } else {
            null
        }
        val intent = Intent("${app.packageName}${WatchDeviceSpaceModel.BROADCAST_SUFFIX}")
            .setPackage(HOST_PACKAGE)
            .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
            .putExtra(WatchDeviceSpaceModel.EXTRA_ENABLED, enabled)
            .putExtra(
                WatchDeviceSpaceModel.EXTRA_DEVICE_ID,
                deviceId,
            )
            .putExtra(WatchDeviceSpaceModel.EXTRA_WATCH_NAME, device.name)
            .putExtra(WatchDeviceSpaceModel.EXTRA_CONNECTED, connected)
            .putExtra(
                WatchDeviceSpaceModel.EXTRA_BATTERY,
                batteryPercent.coerceIn(-1, 100),
            )
            .putExtra(WatchDeviceSpaceModel.EXTRA_CHARGING, connected && charging)
            .putExtra(WatchDeviceSpaceModel.EXTRA_UPDATED_AT, System.currentTimeMillis())
        if (image != null) {
            intent.putExtra(WatchDeviceSpaceModel.EXTRA_ICON_BYTES, image.bytes)
            intent.putExtra(WatchDeviceSpaceModel.EXTRA_ICON_HASH, image.hash)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                app.sendBroadcast(
                    intent,
                    null,
                    BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle(),
                )
            } else {
                app.sendBroadcast(intent)
            }
        }
    }
}
