package xyz.orachen.health.panel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings

/**
 * Registers phone battery and ColorOS charging-limit observers only while the background
 * service is alive and at least one phone-to-watch alert is enabled.
 */
internal class WatchBatteryAlertMonitor(context: Context) {
    private companion object {
        val CHARGING_SETTINGS = arrayOf(
            "regular_charge_protection_switch_state",
            "regular_charge_protection_open_power_level",
            "regular_charge_protection_status",
            "charge_protection_current_state",
            "smart_charge_protection_status",
            "bypass_charge_state",
        )
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var batteryReceiver: BroadcastReceiver? = null
    private var chargingObserver: ContentObserver? = null
    private val recheck = Runnable { evaluateSticky() }

    fun start() {
        refresh()
    }

    fun reload() {
        unregisterObservers()
        main.removeCallbacks(recheck)
        WatchBatteryAlertEngine.resetPolicy()
        refresh()
    }

    fun stop() {
        unregisterObservers()
        main.removeCallbacks(recheck)
        WatchBatteryAlertEngine.resetPolicy()
    }

    private fun refresh() {
        val settings = WatchBatteryAlertPreferences.read(app)
        val needsPhone =
            settings.phoneLowToWatch || settings.phoneFullToWatch
        if (needsPhone && batteryReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == Intent.ACTION_BATTERY_CHANGED) {
                        evaluate(intent)
                    }
                }
            }
            val sticky = registerBatteryReceiver(receiver)
            batteryReceiver = receiver
            if (sticky != null) evaluate(sticky)
        } else if (!needsPhone) {
            unregisterBatteryReceiver()
        }

        if (settings.phoneFullToWatch && chargingObserver == null) {
            val observer = object : ContentObserver(main) {
                override fun onChange(selfChange: Boolean) {
                    evaluateSticky()
                }
            }
            for (key in CHARGING_SETTINGS) {
                runCatching {
                    app.contentResolver.registerContentObserver(
                        Settings.System.getUriFor(key),
                        false,
                        observer,
                    )
                }
            }
            chargingObserver = observer
        } else if (!settings.phoneFullToWatch) {
            chargingObserver?.let {
                runCatching { app.contentResolver.unregisterContentObserver(it) }
            }
            chargingObserver = null
        }
    }

    private fun evaluateSticky() {
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val sticky = if (Build.VERSION.SDK_INT >= 33) {
            runCatching { app.registerReceiver(null, filter, Context.RECEIVER_EXPORTED) }.getOrNull()
        } else {
            @Suppress("DEPRECATION")
            runCatching { app.registerReceiver(null, filter) }.getOrNull()
        }
        if (sticky != null) evaluate(sticky)
    }

    private fun evaluate(intent: Intent) {
        val delay = WatchBatteryAlertEngine.evaluatePhoneIntent(app, intent)
        main.removeCallbacks(recheck)
        if (delay != null) main.postDelayed(recheck, delay + 250L)
    }

    private fun registerBatteryReceiver(receiver: BroadcastReceiver): Intent? {
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        return if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            app.registerReceiver(receiver, filter)
        }
    }

    private fun unregisterBatteryReceiver() {
        batteryReceiver?.let {
            runCatching { app.unregisterReceiver(it) }
        }
        batteryReceiver = null
    }

    private fun unregisterObservers() {
        unregisterBatteryReceiver()
        chargingObserver?.let {
            runCatching { app.contentResolver.unregisterContentObserver(it) }
        }
        chargingObserver = null
    }
}
