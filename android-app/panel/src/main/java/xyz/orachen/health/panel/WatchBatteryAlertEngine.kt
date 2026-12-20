package xyz.orachen.health.panel

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.SystemClock
import android.provider.Settings
import xyz.orachen.health.panel.watch.WatchCrypto
import xyz.orachen.health.panel.watch.WatchSession
import java.util.ArrayDeque

/**
 * Owns battery-alert transitions, phone notifications and pending watch alerts.
 * Notification delivery is independent from Huawei Health and uses HP's existing watch session.
 */
internal object WatchBatteryAlertEngine {
    private const val PHONE_CHANNEL = "watch_battery_customer_alerts"
    private const val LOW_PHONE_NOTIFICATION_ID = 0x48504201
    private const val CHARGED_WATCH_NOTIFICATION_ID = 0x48504202
    private const val WATCH_ALERT_PACKAGE = "xyz.orachen.health.panel.battery"
    private const val WATCH_ALERT_CHANNEL = "watch_battery"

    private data class PendingWatchAlert(
        val key: String,
        val title: String,
        val body: String,
        val quiet: Boolean,
        val postedMs: Long,
        val id: Int,
    )

    private val lock = Any()
    private val policy = WatchBatteryAlertPolicy()
    private val pendingWatchAlerts = ArrayDeque<PendingWatchAlert>()
    private var nextId = 1

    fun resetPolicy() {
        synchronized(lock) { policy.reset() }
    }

    /**
     * Evaluates one sticky battery broadcast. Returns a delayed re-check interval in milliseconds
     * when a charging-limit transition needs another sample before it can be confirmed.
     */
    fun evaluatePhoneIntent(context: Context, intent: Intent?): Long? {
        if (intent == null) return null
        val app = context.applicationContext
        val settings = WatchBatteryAlertPreferences.read(app)
        if (!settings.phoneLowToWatch && !settings.phoneFullToWatch) return null
        val sample = phoneSample(app, intent) ?: return null
        val alert: PhoneBatteryAlert?
        val delay: Long
        synchronized(lock) {
            alert = policy.onPhoneSample(
                sample,
                fullAlertEnabled = settings.phoneFullToWatch,
                lowAlertEnabled = settings.phoneLowToWatch,
                lowThreshold = settings.phoneLowThreshold,
            )
            delay = policy.pendingPhoneRecheckDelayMs(sample.elapsedMs)
        }
        if (alert != null) {
            val (title, body) = when (alert) {
                is PhoneBatteryAlert.Low -> "手机电量较低" to
                    "当前电量 ${alert.level}%，请及时充电"
                is PhoneBatteryAlert.Full -> when (alert.kind) {
                    PhoneBatteryFullKind.STANDARD_FULL -> "手机已充满" to
                        "当前电量 ${alert.level}%，可拔下充电器"
                    PhoneBatteryFullKind.COLOROS_LIMIT -> "手机已达充电上限" to
                        "当前电量 ${alert.level}%（充电保护上限）"
                    PhoneBatteryFullKind.GENERIC_LIMIT -> "手机已达到充电上限" to
                        "当前电量 ${alert.level}%，充电已停止"
                }
            }
            enqueueWatchAlert(app, title, body)
        }
        return delay.takeIf { it > 0L }
    }

    fun onWatchSample(
        context: Context,
        address: String,
        level: Int,
        charging: Boolean,
    ) {
        val app = context.applicationContext
        val settings = WatchBatteryAlertPreferences.read(app)
        if (!settings.watchesNeedSampling) return
        val alert = synchronized(lock) {
            policy.onWatchSample(
                address = address,
                level = level,
                charging = charging,
                lowAlertEnabled = settings.watchLowToPhone,
                fullAlertEnabled = settings.watchFullToPhone,
                lowThreshold = settings.watchLowThreshold,
                chargeThreshold = settings.watchChargeThreshold,
            )
        } ?: return
        when (alert) {
            is WatchBatteryAlert.Low -> postPhoneAlert(
                app,
                LOW_PHONE_NOTIFICATION_ID,
                "手表电量较低",
                "${WatchDevicePreferences.device(app)?.name ?: "华为穿戴设备"}当前电量 ${alert.level}%，请及时充电",
            )
            is WatchBatteryAlert.Charged -> {
                val title = if (alert.threshold == 100) {
                    "手表已充满"
                } else {
                    "手表已达到充电提醒阈值"
                }
                postPhoneAlert(
                    app,
                    CHARGED_WATCH_NOTIFICATION_ID,
                    title,
                    "手表电量已达 ${alert.level}%",
                )
            }
        }
    }

    fun hasPendingWatchAlerts(): Boolean = synchronized(lock) {
        pendingWatchAlerts.isNotEmpty()
    }

    fun clearPendingWatchAlerts() {
        synchronized(lock) { pendingWatchAlerts.clear() }
    }

    fun deliverPendingToWatch(session: WatchSession): Int {
        val batch = synchronized(lock) { pendingWatchAlerts.toList() }
        if (batch.isEmpty()) return 0
        val sink = WatchSessionNoticeSink(session)
        var delivered = 0
        for (item in batch) {
            val fields = WatchNotificationEncoding.encodePost(
                wireKey = "hp-bat-" + WatchCrypto.hex(WatchCrypto.random(12)),
                serial = synchronized(lock) { (nextId++ % 255).coerceAtLeast(1) },
                packageName = WATCH_ALERT_PACKAGE,
                channel = WATCH_ALERT_CHANNEL,
                category = "status",
                id = item.id,
                postedMs = item.postedMs,
                title = item.title,
                body = item.body,
                quiet = item.quiet,
            )
            sink.post(fields)
            synchronized(lock) { pendingWatchAlerts.remove(item) }
            delivered++
        }
        return delivered
    }

    fun notificationAccess(context: Context): Boolean {
        val app = context.applicationContext
        if (app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return runCatching {
            app.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
        }.getOrDefault(false)
    }

    private fun enqueueWatchAlert(context: Context, title: String, body: String) {
        val id: Int
        synchronized(lock) {
            id = nextId++
            pendingWatchAlerts.addLast(
                PendingWatchAlert(
                    key = "battery-$id",
                    title = title,
                    body = body,
                    quiet = context.getSystemService(NotificationManager::class.java)
                        .currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL,
                    postedMs = System.currentTimeMillis(),
                    id = id,
                ),
            )
            while (pendingWatchAlerts.size > 5) pendingWatchAlerts.removeFirst()
        }
        WatchAutoSyncService.start(context)
        WatchAutoSyncService.syncNow(context)
    }

    private fun phoneSample(context: Context, intent: Intent): PhoneBatterySample? {
        val raw = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (raw < 0 || scale <= 0) return null
        val level = (raw * 100 / scale).coerceIn(0, 100)
        return PhoneBatterySample(
            level = level,
            plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
            status = intent.getIntExtra(
                BatteryManager.EXTRA_STATUS,
                WatchBatteryAlertPolicy.STATUS_UNKNOWN,
            ),
            overheated = intent.getIntExtra(
                BatteryManager.EXTRA_HEALTH,
                BatteryManager.BATTERY_HEALTH_UNKNOWN,
            ) == BatteryManager.BATTERY_HEALTH_OVERHEAT,
            bypassCharging = systemInt(context, "bypass_charge_state", 0) > 0,
            smartChargeProtection = systemInt(
                context,
                "smart_charge_protection_status",
                0,
            ) > 0,
            regularLimitEnabled = systemInt(
                context,
                "regular_charge_protection_switch_state",
                0,
            ) > 0,
            regularLimitLevel = systemInt(
                context,
                "regular_charge_protection_open_power_level",
                -1,
            ),
            regularLimitActive = systemInt(
                context,
                "regular_charge_protection_status",
                0,
            ) > 0,
            chargeProtectionActive = systemInt(
                context,
                "charge_protection_current_state",
                0,
            ) > 0,
            elapsedMs = SystemClock.elapsedRealtime(),
        )
    }

    private fun systemInt(context: Context, key: String, fallback: Int): Int =
        runCatching {
            Settings.System.getInt(context.contentResolver, key, fallback)
        }.getOrDefault(fallback)

    private fun postPhoneAlert(
        context: Context,
        notificationId: Int,
        title: String,
        body: String,
    ) {
        if (!notificationAccess(context)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                PHONE_CHANNEL,
                "Health Panel · 电量提醒",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "手表低电量或达到充电提醒阈值时通知手机"
            },
        )
        val open = PendingIntent.getActivity(
            context,
            notificationId,
            Intent(context, PanelActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, PHONE_CHANNEL)
            .setSmallIcon(R.drawable.ic_health)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .build()
        runCatching { manager.notify(notificationId, notification) }
    }
}
