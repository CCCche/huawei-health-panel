package xyz.orachen.health.panel

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.widget.RemoteViews
import xyz.orachen.health.panel.watch.WatchProtocolConstants
import xyz.orachen.health.panel.watch.WatchProtocolException
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

internal object WatchAutoSyncNotificationPolicy {
    const val COLLAPSED_TITLE = "Health Panel"
    const val COLLAPSED_TEXT = "保活服务运行中"
    const val COLLAPSED_FAILURE_TEXT = "同步失败"
    const val CONTENT_HORIZONTAL_INSET_DP = 108f

    fun title(deviceName: String?): String {
        val clean = deviceName
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.take(48)
            .orEmpty()
        return clean.ifEmpty { "Health Panel · 穿戴设备后台服务" }
    }

    fun content(
        deviceName: String?,
        lastSyncLabel: String?,
        failureReason: String? = null,
    ): String {
        val reason = conciseFailureReason(failureReason)
        if (reason.isNotEmpty()) return "同步失败：$reason"
        if (deviceName.isNullOrBlank()) return "尚未绑定穿戴设备"
        val lastSync = lastSyncLabel
            ?.trim()
            ?.take(24)
            ?.takeIf { it.isNotEmpty() }
            ?: "尚未同步"
        return "上次同步 $lastSync"
    }

    fun collapsedText(syncFailed: Boolean): String =
        if (syncFailed) COLLAPSED_FAILURE_TEXT else COLLAPSED_TEXT

    private fun conciseFailureReason(value: String?): String {
        val lines = value
            ?.lineSequence()
            ?.map { it.replace(Regex("\\s+"), " ").trim() }
            ?.filter { it.isNotEmpty() }
            ?.toList()
            .orEmpty()
        if (lines.isEmpty()) return ""
        val markers = listOf(
            "未完成",
            "失败",
            "超时",
            "中断",
            "无法",
            "不可用",
            "未确认",
            "未连接",
            "拒绝",
            "请保持手机亮屏",
        )
        return (lines.firstOrNull { line -> markers.any(line::contains) } ?: lines.first())
            .take(180)
    }

    fun availableContentWidthPx(screenWidthPx: Int, density: Float): Float =
        (screenWidthPx - CONTENT_HORIZONTAL_INSET_DP * density).coerceAtLeast(0f)

    fun fitsInline(
        deviceWidthPx: Float,
        detailWidthPx: Float,
        gapPx: Float,
        availableWidthPx: Float,
    ): Boolean = deviceWidthPx + detailWidthPx + gapPx <= availableWidthPx
}

internal object WatchBackgroundSyncPolicy {
    const val ROUTINE_INTERVAL_MS = 10L * 60_000L
    const val FOREGROUND_REFRESH_MIN_GAP_MS = 2L * 60_000L

    fun nextDelayMs(
        lastSuccessfulHealthSyncElapsedMs: Long,
        nowElapsedMs: Long,
        backgroundEnabled: Boolean,
        completedHealth: Boolean,
    ): Long {
        if (!backgroundEnabled) return ROUTINE_INTERVAL_MS
        if (completedHealth) return ROUTINE_INTERVAL_MS
        if (lastSuccessfulHealthSyncElapsedMs <= 0L) return 0L
        return (
            lastSuccessfulHealthSyncElapsedMs +
                ROUTINE_INTERVAL_MS -
                nowElapsedMs
            ).coerceIn(0L, ROUTINE_INTERVAL_MS)
    }

    fun shouldRefreshOnForeground(
        lastSuccessfulHealthSyncElapsedMs: Long,
        nowElapsedMs: Long,
    ): Boolean = lastSuccessfulHealthSyncElapsedMs <= 0L ||
        nowElapsedMs - lastSuccessfulHealthSyncElapsedMs >=
        FOREGROUND_REFRESH_MIN_GAP_MS

    /**
     * Completing one bounded device session can schedule another session immediately.
     * A temporary failure between those sessions is not the final sync result, and a
     * session closed so that the user can connect in the foreground is intentional.
     */
    fun shouldPersistResult(
        success: Boolean,
        serviceStopped: Boolean,
        continuingImmediately: Boolean,
    ): Boolean = !serviceStopped && (success || !continuingImmediately)

}

/**
 * Optional foreground owner for periodic one-shot HP watch syncs.
 *
 * It uses the same saved Huawei binding as the manual flow and never asks Huawei Health to
 * connect or read its data. Keeping this work in a connected-device foreground service lets the
 * session grow into live notifications and reminders later.
 */
class WatchAutoSyncService : Service() {
    companion object {
        const val CHANNEL_ID = "watch_background_sync"
        const val NOTIFICATION_ID = 18767
        const val ACTION_START = "xyz.orachen.health.panel.START_WATCH_SYNC"
        const val ACTION_STOP = "xyz.orachen.health.panel.STOP_WATCH_SYNC"
        const val ACTION_SYNC_NOW = "xyz.orachen.health.panel.SYNC_WATCH_NOW"
        const val ACTION_DEVICE_SPACE_REFRESH =
            "xyz.orachen.health.panel.DEVICE_SPACE_REFRESH"
        const val ACTION_BATTERY_SETTINGS_CHANGED =
            "xyz.orachen.health.panel.BATTERY_SETTINGS_CHANGED"
        const val ACTION_WIFI_SETTINGS_CHANGED =
            "xyz.orachen.health.panel.WIFI_SETTINGS_CHANGED"
        const val ACTION_SLEEP_SETTINGS_CHANGED =
            "xyz.orachen.health.panel.SLEEP_SETTINGS_CHANGED"
        const val RETRY_INTERVAL_MS = 60_000L
        const val DEFERRED_RETRY_INTERVAL_MS = 15_000L
        const val SLEEP_LISTEN_ROTATE_MS = 15L * 60_000L
        const val DEVICE_SPACE_REFRESH_MIN_INTERVAL_MS = 15_000L

        @Volatile
        private var lastDeviceSpaceRefreshElapsedMs =
            Long.MIN_VALUE / 2L

        @Volatile
        private var lastSuccessfulHealthSyncElapsedMs = 0L

        @Volatile
        var running: Boolean = false
            private set

        @Volatile
        var statusText: String = "后台同步尚未启动"
            private set

        @Volatile
        private var activeInstance: WatchAutoSyncService? = null

        @Volatile
        private var sleepInterruptor: (() -> Unit)? = null

        fun start(context: Context) {
            val app = context.applicationContext
            val preferences = WatchFeaturePreferences.read(app)
            if (!preferences.optBoolean("background_sync", false) &&
                !preferences.optBoolean("notification_bridge", false) &&
                !preferences.optBoolean("alarm_bridge", false) &&
                !preferences.optBoolean("timer_bridge", false) &&
                !preferences.optBoolean("calendar_bridge", false) &&
                !preferences.optBoolean("coloros_live", false) &&
                !preferences.optBoolean("game_flashback", false) &&
                !preferences.optBoolean("wifi_sync", false) &&
                !WatchSleepLinkPreferences.read(app).anyEnabled &&
                !preferences.optBoolean("device_space", false) &&
                !WatchBatteryAlertPreferences.read(app).anyEnabled &&
                !WatchLiveWindowQueue.hasWork() &&
                !WatchWifiSyncQueue.hasWork()
            ) {
                return
            }
            if (WatchDevicePreferences.device(app) == null) {
                statusText = "等待完成一次手动设备同步"
                WatchDiagnosticLog.warn(
                    app,
                    "sync",
                    "service_waiting",
                    mapOf("code" to "no_binding"),
                )
                return
            }
            runCatching {
                app.startForegroundService(
                    Intent(app, WatchAutoSyncService::class.java).setAction(ACTION_START),
                )
            }.onFailure {
                statusText = "无法启动后台同步服务"
            }
        }

        fun syncNow(context: Context) {
            val app = context.applicationContext
            if (!running || WatchDevicePreferences.device(app) == null) {
                start(app)
                return
            }
            if (running) sleepInterruptor?.invoke()
            runCatching {
                app.startService(
                    Intent(app, WatchAutoSyncService::class.java).setAction(ACTION_SYNC_NOW),
                )
            }
        }

        fun refreshNotification(context: Context, message: String? = null) {
            val service = activeInstance ?: return
            val next = message
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?.take(160)
                ?.takeIf { it.isNotEmpty() }
            if (next != null) statusText = next
            service.updateStatus(statusText)
        }

        fun refreshHealthOnForeground(context: Context) {
            val app = context.applicationContext
            if (!WatchFeaturePreferences.read(app).optBoolean("background_sync", false)) return
            if (!running) {
                start(app)
                return
            }
            if (WatchBackgroundSyncPolicy.shouldRefreshOnForeground(
                    lastSuccessfulHealthSyncElapsedMs,
                    SystemClock.elapsedRealtime(),
                )
            ) {
                syncNow(app)
            }
        }

        /**
         * Reads one fresh battery sample when Device Space opens. Repeated openings within
         * 15 seconds reuse the just-refreshed snapshot instead of opening another RFCOMM session.
         */
        fun refreshDeviceSpace(context: Context): Boolean {
            val app = context.applicationContext
            if (!WatchFeaturePreferences.read(app)
                    .optBoolean("device_space", false) ||
                WatchDevicePreferences.device(app) == null ||
                WatchSyncGate.isBusy()
            ) {
                return false
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastDeviceSpaceRefreshElapsedMs <
                DEVICE_SPACE_REFRESH_MIN_INTERVAL_MS
            ) {
                return false
            }
            val previous = lastDeviceSpaceRefreshElapsedMs
            lastDeviceSpaceRefreshElapsedMs = now
            return runCatching {
                val refresh = Intent(app, WatchAutoSyncService::class.java)
                    .setAction(ACTION_DEVICE_SPACE_REFRESH)
                if (running) app.startService(refresh)
                else app.startForegroundService(refresh)
                true
            }.getOrElse {
                lastDeviceSpaceRefreshElapsedMs = previous
                false
            }
        }

        fun stop(context: Context) {
            context.applicationContext.stopService(
                Intent(context.applicationContext, WatchAutoSyncService::class.java),
            )
        }

        fun batterySettingsChanged(context: Context) {
            val app = context.applicationContext
            if (WatchBatteryAlertPreferences.read(app).anyEnabled) start(app)
            if (running) {
                runCatching {
                    app.startService(
                        Intent(app, WatchAutoSyncService::class.java)
                            .setAction(ACTION_BATTERY_SETTINGS_CHANGED),
                    )
                }
            }
        }

        fun wifiSettingsChanged(context: Context) {
            val app = context.applicationContext
            if (WatchFeaturePreferences.read(app).optBoolean("wifi_sync", false)) start(app)
            if (running) {
                runCatching {
                    app.startService(
                        Intent(app, WatchAutoSyncService::class.java)
                            .setAction(ACTION_WIFI_SETTINGS_CHANGED),
                    )
                }
            }
        }

        fun sleepSettingsChanged(context: Context) {
            val app = context.applicationContext
            if (WatchSleepLinkPreferences.read(app).anyEnabled) start(app)
            if (running) {
                runCatching {
                    app.startService(
                        Intent(app, WatchAutoSyncService::class.java)
                            .setAction(ACTION_SLEEP_SETTINGS_CHANGED),
                    )
                }
            }
        }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val watchdog: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val wake = Semaphore(0)
    private var watchdogTask: ScheduledFuture<*>? = null
    private val batteryAlertMonitor by lazy { WatchBatteryAlertMonitor(applicationContext) }
    private val wifiNetworkMonitor by lazy { WatchWifiCurrentNetworkMonitor(applicationContext) }

    @Volatile
    private var stopped = false

    @Volatile
    private var socket: BluetoothSocket? = null

    @Volatile
    private var sleepListening = false

    @Volatile
    private var sleepListenerWakeRequested = false

    @Volatile
    private var immediateRetry = false

    @Volatile
    private var pulseResumeOnly = false

    @Volatile
    private var sleepRotationTask: ScheduledFuture<*>? = null

    @Volatile
    private var loopStarted = false

    @Volatile
    private var deviceSpaceRefreshOnly = false

    @Volatile
    private var lastFullSyncElapsedMs = 0L

    @Volatile
    private var lastRunCompletedHealth = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        running = true
        WatchDiagnosticsContext.attach(applicationContext)
        sleepInterruptor = { interruptSleepListener() }
        batteryAlertMonitor.start()
        wifiNetworkMonitor.start()
        WatchMediaLiveMonitor.refresh(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val command = when (intent?.action) {
            ACTION_START -> "start"
            ACTION_STOP -> "stop"
            ACTION_SYNC_NOW -> "sync_now"
            ACTION_DEVICE_SPACE_REFRESH -> "device_space_refresh"
            ACTION_BATTERY_SETTINGS_CHANGED -> "battery_settings_changed"
            ACTION_WIFI_SETTINGS_CHANGED -> "wifi_settings_changed"
            ACTION_SLEEP_SETTINGS_CHANGED -> "sleep_settings_changed"
            else -> "sticky_restart"
        }
        WatchDiagnosticLog.info(
            applicationContext,
            "sync",
            "service_command",
            mapOf("operation" to command),
        )
        if (intent?.action == ACTION_STOP) {
            WatchFeaturePreferences.set(applicationContext, "background_sync", false)
            statusText = "后台同步已停止"
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(
            NOTIFICATION_ID,
            notification(statusText),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        if (!loopStarted) {
            loopStarted = true
            worker.execute(::runLoop)
        }
        when (intent?.action) {
            ACTION_BATTERY_SETTINGS_CHANGED -> {
                batteryAlertMonitor.reload()
                wake.release()
            }
            ACTION_WIFI_SETTINGS_CHANGED -> {
                wifiNetworkMonitor.reload()
                wake.release()
            }
            ACTION_SLEEP_SETTINGS_CHANGED -> {
                if (!WatchSleepLinkPreferences.read(applicationContext).anyEnabled) {
                    interruptSleepListener()
                }
                wake.release()
            }
            ACTION_SYNC_NOW -> wake.release()
            ACTION_DEVICE_SPACE_REFRESH -> {
                deviceSpaceRefreshOnly = true
                wake.release()
            }
        }
        return START_STICKY
    }

    private fun runLoop() {
        while (!stopped) {
            val succeeded = runCatching { syncOnce() }.getOrElse { error ->
                if (!stopped) {
                    val detail = error.message
                        ?.replace(Regex("\\s+"), " ")
                        ?.trim()
                        ?.take(160)
                        ?.takeIf { it.isNotEmpty() }
                        ?: error.javaClass.simpleName
                    val message = "后台同步异常：$detail"
                    WatchDevicePreferences.recordSync(
                        applicationContext,
                        message,
                        success = false,
                    )
                    updateStatus(message)
                }
                false
            }
            if (stopped) break
            if (immediateRetry) {
                immediateRetry = false
                wake.drainPermits()
                continue
            }
            val background = WatchFeaturePreferences.read(applicationContext)
                .optBoolean("background_sync", false)
            val periodicBatterySampling =
                WatchBatteryAlertPreferences.read(applicationContext).watchesNeedSampling
            if (background || periodicBatterySampling) {
                val now = SystemClock.elapsedRealtime()
                val waitMs = if (succeeded) {
                    WatchBackgroundSyncPolicy.nextDelayMs(
                        lastSuccessfulHealthSyncElapsedMs = lastFullSyncElapsedMs,
                        nowElapsedMs = now,
                        backgroundEnabled = background,
                        completedHealth = lastRunCompletedHealth,
                    )
                } else {
                    RETRY_INTERVAL_MS
                }
                try {
                    wake.tryAcquire(waitMs, TimeUnit.MILLISECONDS)
                    wake.drainPermits()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            } else if (
                WatchNotificationQueue.bridge.hasWork() ||
                WatchReminderQueue.hasWork() ||
                WatchLiveWindowQueue.hasWork() ||
                WatchWifiSyncQueue.hasWork() ||
                WatchBatteryAlertEngine.hasPendingWatchAlerts()
            ) {
                try {
                    wake.tryAcquire(DEFERRED_RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS)
                    wake.drainPermits()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            } else if (WatchSleepLinkPreferences.read(applicationContext).anyEnabled) {
                try {
                    val waitMs = if (succeeded) {
                        WatchBackgroundSyncPolicy.ROUTINE_INTERVAL_MS
                    } else {
                        RETRY_INTERVAL_MS
                    }
                    wake.tryAcquire(waitMs, TimeUnit.MILLISECONDS)
                    wake.drainPermits()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            } else {
                val features = WatchFeaturePreferences.read(applicationContext)
                val keepWaiting = listOf(
                    "background_sync",
                    "coloros_live",
                    "game_flashback",
                    "notification_bridge",
                    "alarm_bridge",
                    "timer_bridge",
                    "calendar_bridge",
                    "device_space",
                    "wifi_sync",
                    "sleep_link",
                ).any { features.optBoolean(it, false) } ||
                    WatchBatteryAlertPreferences.read(applicationContext).anyEnabled ||
                    WatchSleepLinkPreferences.read(applicationContext).anyEnabled
                if (!keepWaiting) {
                    updateStatus("后台同步已停止")
                    stopSelf()
                    break
                }
                try {
                    wake.acquire()
                    wake.drainPermits()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    private fun syncOnce(): Boolean {
        val app = applicationContext
        val batteryOnlyRefresh = deviceSpaceRefreshOnly
        deviceSpaceRefreshOnly = false
        val resumePulseOnly = pulseResumeOnly && !batteryOnlyRefresh
        lastRunCompletedHealth = false
        val preferences = WatchFeaturePreferences.read(app)
        val background = preferences.optBoolean("background_sync", false)
        val notifications = preferences.optBoolean("notification_bridge", false)
        val reminderBridge = preferences.optBoolean("alarm_bridge", false) ||
            preferences.optBoolean("timer_bridge", false) ||
            preferences.optBoolean("calendar_bridge", false)
        val liveEnabled = preferences.optBoolean("coloros_live", false)
        val gameFlashback = preferences.optBoolean("game_flashback", false)
        val wifiEnabled = preferences.optBoolean("wifi_sync", false)
        val deviceSpace = preferences.optBoolean("device_space", false)
        val sleepSettings = WatchSleepLinkPreferences.read(app)
        val sleepEnabled = sleepSettings.anyEnabled
        val batterySettings = WatchBatteryAlertPreferences.read(app)
        val batteryAlerts = batterySettings.anyEnabled
        val periodicBatterySampling = batterySettings.watchesNeedSampling
        val hasLiveWork = WatchLiveWindowQueue.hasWork()
        val hasWifiWork = WatchWifiSyncQueue.hasWork()
        if (!background && !notifications && !reminderBridge && !liveEnabled &&
            !gameFlashback &&
            !wifiEnabled && !sleepEnabled && !deviceSpace &&
            !batteryAlerts && !hasLiveWork && !hasWifiWork
        ) {
            updateStatus("后台同步已关闭")
            stopped = true
            stopSelf()
            return false
        }
        WatchDiagnosticLog.info(
            app,
            "sync",
            "sync_started",
            mapOf(
                "background" to background,
                "notifications" to notifications,
                "reminders" to reminderBridge,
                "live_window" to liveEnabled,
                "device_space" to deviceSpace,
                "wifi_sync" to wifiEnabled,
                "sleep_link" to sleepEnabled,
                "battery_alerts" to batteryAlerts,
            ),
        )
        val hasNotificationWork = notifications && WatchNotificationQueue.bridge.hasWork()
        val hasReminderWork = reminderBridge && WatchReminderQueue.hasWork()
        val hasBatteryWork = batteryAlerts && WatchBatteryAlertEngine.hasPendingWatchAlerts()
        if (!background && !hasNotificationWork && !hasReminderWork && !hasLiveWork &&
            !gameFlashback &&
            !wifiEnabled && !hasWifiWork &&
            !sleepEnabled &&
            !deviceSpace && !hasBatteryWork && !periodicBatterySampling
        ) {
            updateStatus("等待通知、提醒、电量或实况窗")
            return true
        }
        val saved = WatchDevicePreferences.device(app)
        if (saved == null) {
            updateStatus("等待完成一次手动设备同步")
            return false
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            failSync("缺少附近设备权限", null)
            return false
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            failSync("蓝牙未开启，等待重连", null)
            return false
        }
        val device = try {
            adapter.getRemoteDevice(saved.address)
        } catch (error: IllegalArgumentException) {
            failSync("已保存的设备地址无效", error)
            return false
        }
        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            failSync("系统已没有 ${saved.name} 的配对记录", null)
            return false
        }
        var handledInteractiveWork = false
        fun hasPendingInteractiveWork(): Boolean =
            (notifications && WatchNotificationQueue.bridge.hasWork()) ||
                (reminderBridge && WatchReminderQueue.hasWork()) ||
                (batteryAlerts && WatchBatteryAlertEngine.hasPendingWatchAlerts()) ||
                ((liveEnabled || gameFlashback) && WatchLiveWindowQueue.hasWork()) ||
                (wifiEnabled && WatchWifiSyncQueue.hasWork())
        if (!WatchSyncGate.tryAcquire()) {
            updateStatus("另一个设备同步正在进行，稍后重试")
            return false
        }
        var opened: BluetoothSocket? = null
        return try {
            updateStatus("正在后台连接 ${saved.name}")
            opened = device.createRfcommSocketToServiceRecord(
                WatchProtocolConstants.HUAWEI_RFCOMM_UUID,
            )
            socket = opened
            armWatchdog(opened, 15_000L)
            opened.connect()
            armWatchdog(opened, 60_000L)
            updateStatus(
                when {
                    hasReminderWork -> "已连接，正在发送设备提醒"
                    hasBatteryWork -> "已连接，正在发送电量提醒"
                    hasWifiWork -> "已连接，正在发送保存的 Wi-Fi 网络"
                    hasLiveWork -> "已连接，正在发送实况窗"
                    background -> "已连接，正在同步健康数据"
                    else -> "已连接，正在发送通知"
                },
            )
            val outcome = WatchSyncRunner.run(
                app,
                saved.address,
                opened.inputStream,
                opened.outputStream,
                progress = { stage ->
                    android.util.Log.i("WatchAutoSync", stage)
                    updateStatus(stage)
                    opened.let { armWatchdog(it, 60_000L) }
                },
                pullHealth = background && !batteryOnlyRefresh,
                interact = if (notifications || reminderBridge || batteryAlerts ||
                    liveEnabled || gameFlashback || wifiEnabled
                ) {
                    { session: xyz.orachen.health.panel.watch.WatchSession ->
                        val messages = ArrayList<String>()
                        var notificationChannelReady = false
                        if (notifications && WatchNotificationQueue.bridge.hasWork()) {
                            handledInteractiveWork = true
                            notificationChannelReady = session.deliverWatchNotifications()
                            if (notificationChannelReady) {
                                messages += "通知与撤回已发送到设备。"
                            }
                        }
                        if (batteryAlerts &&
                            WatchBatteryAlertEngine.hasPendingWatchAlerts()
                        ) {
                            handledInteractiveWork = true
                            val ready = notificationChannelReady || session.enableNotifications()
                            if (ready) {
                                val count = WatchBatteryAlertEngine.deliverPendingToWatch(session)
                                if (count > 0) messages += "已发送 $count 条电量提醒到设备。"
                            }
                        }
                        if (reminderBridge && WatchReminderQueue.hasWork()) {
                            handledInteractiveWork = true
                            WatchReminderQueue.deliver(session)
                                .takeIf { it.isNotBlank() }
                                ?.let(messages::add)
                            WatchReminderQueue.openActionWait(session)
                                ?.takeIf { it.isNotBlank() }
                                ?.let(messages::add)
                        }
                        if (wifiEnabled && WatchWifiSyncQueue.hasWork()) {
                            handledInteractiveWork = true
                            WatchWifiSyncQueue.deliver(session)
                                .takeIf { it.isNotBlank() }
                                ?.let(messages::add)
                        }
                        if ((liveEnabled || gameFlashback) &&
                            WatchLiveWindowQueue.hasWork()
                        ) {
                            handledInteractiveWork = true
                            try {
                                val count = WatchLiveWindowQueue.deliver(session)
                                if (count > 0) messages += "已发送 $count 条实况窗更新。"
                            } catch (unsupported: WatchProtocolException) {
                                if (unsupported.message?.contains("未声明实况窗能力") == true) {
                                    WatchLiveWindowQueue.clear()
                                    messages += "当前设备未声明实况窗能力，已跳过本次卡片。"
                                } else {
                                    throw unsupported
                                }
                            }
                        }
                        messages.joinToString("；")
                    }
                } else {
                    null
                },
                afterHealth = if (sleepEnabled) {
                    { session ->
                        if (!session.supportsSleepStatus()) {
                            WatchSleepLinkPreferences.recordEvent(
                                app,
                                "sleep-link:unsupported-device",
                            )
                            "当前设备未声明睡眠状态能力，未保持实时监听"
                        } else {
                            listenForSleepEvents(app, session)
                        }
                    }
                } else {
                    null
                },
                allowNewBinding = false,
                pulseResumeOnly = resumePulseOnly,
            )
            if (stopped) return false
            if (periodicBatterySampling) {
                WatchBatteryAlertEngine.onWatchSample(
                    app,
                    saved.address,
                    outcome.batteryPercent,
                    outcome.batteryCharging,
                )
            }
            val pendingInteractiveWork = hasPendingInteractiveWork()
            if (outcome.healthFollowUp) pulseResumeOnly = true
            else if (resumePulseOnly) pulseResumeOnly = false
            if (pendingInteractiveWork || outcome.healthFollowUp) immediateRetry = true
            val workSucceeded =
                !pendingInteractiveWork &&
                (!handledInteractiveWork || outcome.notificationCompleted) &&
                (!background || outcome.healthCompleted) &&
                (!hasNotificationWork || outcome.notificationCompleted) &&
                (!hasReminderWork || outcome.notificationCompleted) &&
                (!hasBatteryWork || outcome.notificationCompleted) &&
                (!hasLiveWork || outcome.notificationCompleted) &&
                (!hasWifiWork || outcome.notificationCompleted)
            val continuingImmediately =
                pendingInteractiveWork || outcome.healthFollowUp
            val storedMessage = if (workSucceeded) outcome.message else outcome.failureMessage
            if (WatchBackgroundSyncPolicy.shouldPersistResult(
                    success = workSucceeded,
                    serviceStopped = stopped,
                    continuingImmediately = continuingImmediately,
                )
            ) {
                WatchDevicePreferences.recordSync(
                    app,
                    storedMessage,
                    success = workSucceeded,
                    battery = outcome.batteryPercent,
                )
                WatchDeviceSpacePublisher.publishConnected(
                    app,
                    saved,
                    outcome.batteryPercent,
                    outcome.batteryCharging,
                )
            }
            HuaweiHealthDeviceImageResolver.refreshAsync(app, saved)
            val completedHealth = background &&
                !batteryOnlyRefresh &&
                outcome.healthCompleted &&
                workSucceeded
            lastRunCompletedHealth = completedHealth
            if (completedHealth) {
                val now = SystemClock.elapsedRealtime()
                lastFullSyncElapsedMs = now
                lastSuccessfulHealthSyncElapsedMs = now
            }
            val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date())
            WatchDiagnosticLog.info(
                app,
                "sync",
                "sync_finished",
                mapOf(
                    "success" to workSucceeded,
                    "background" to background,
                    "notifications" to hasNotificationWork,
                    "reminders" to hasReminderWork,
                    "live_window" to hasLiveWork,
                    "interactive" to handledInteractiveWork,
                    "wifi_sync" to hasWifiWork,
                    "device_space" to deviceSpace,
                ),
            )
            val label = when {
                hasReminderWork -> "提醒交互已完成 · $time"
                hasBatteryWork -> "电量提醒已同步到 ${saved.name} · $time"
                hasWifiWork -> "Wi-Fi 同步已处理并发送到 ${saved.name} · $time"
                hasLiveWork -> "实况窗已同步到 ${saved.name} · $time"
                handledInteractiveWork -> "穿戴设备交互已同步 · $time"
                batteryOnlyRefresh -> "设备空间电量已刷新 ${saved.name} · $time"
                !background && deviceSpace -> "设备空间已更新 ${saved.name} · $time"
                background -> "已同步 ${saved.name} · $time · 电量 ${outcome.batteryPercent}%"
                periodicBatterySampling -> "设备电量已检查 · ${outcome.batteryPercent}% · $time"
                else -> "通知已镜像到 ${saved.name} · $time"
            }
            updateStatus(
                if (workSucceeded) {
                    label
                } else if (continuingImmediately) {
                    "正在继续同步剩余数据…"
                } else {
                    outcome.failureMessage
                },
            )
            workSucceeded
        } catch (error: WatchProtocolException) {
            failSync("后台认证失败：${error.message ?: "设备未确认"}", error)
            false
        } catch (error: SecurityException) {
            failSync("附近设备权限不可用", error)
            false
        } catch (error: GeneralSecurityException) {
            failSync("本应用保存的设备绑定无法解密", error)
            false
        } catch (error: IOException) {
            if (stopped) {
                false
            } else if (sleepListenerWakeRequested) {
                updateStatus("正在切换设备会话")
                false
            } else {
                failSync("经典蓝牙通道暂不可用，稍后重试", error)
                false
            }
        } finally {
            cancelWatchdog()
            sleepRotationTask?.cancel(false)
            sleepRotationTask = null
            sleepListening = false
            sleepListenerWakeRequested = false
            runCatching { opened?.close() }
            socket = null
            WatchSyncGate.release()
        }
    }

    private fun failSync(message: String, error: Exception?) {
        if (error != null) {
            android.util.Log.w("WatchAutoSync", message, error)
        }
        WatchDevicePreferences.recordSync(
            applicationContext,
            message,
            success = false,
        )
        WatchDeviceSpacePublisher.publishDisconnected(applicationContext)
        WatchDiagnosticLog.error(
            applicationContext,
            "sync",
            "sync_failed",
            error,
            mapOf("success" to false),
        )
        updateStatus(message)
    }

    private fun armWatchdog(target: BluetoothSocket, timeoutMs: Long) {
        watchdogTask?.cancel(false)
        watchdogTask = watchdog.schedule(
            {
                if (socket === target) {
                    runCatching { target.close() }
                    WatchDiagnosticLog.warn(
                        applicationContext,
                        "sync",
                        "watchdog_timeout",
                        mapOf("code" to "socket_timeout"),
                    )
                }
            },
            timeoutMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun interruptSleepListener() {
        if (!sleepListening) return
        sleepListenerWakeRequested = true
        immediateRetry = true
        runCatching { socket?.close() }
    }

    private fun listenForSleepEvents(
        app: android.content.Context,
        session: xyz.orachen.health.panel.watch.WatchSession,
    ): String {
        val activeSocket = socket ?: return "入睡监听无法取得当前蓝牙会话"
        cancelWatchdog()
        sleepListenerWakeRequested = false
        sleepListening = true
        sleepRotationTask?.cancel(false)
        sleepRotationTask = watchdog.schedule(
            {
                if (socket === activeSocket && sleepListening) {
                    sleepListenerWakeRequested = true
                    immediateRetry = true
                    runCatching { activeSocket.close() }
                }
            },
            SLEEP_LISTEN_ROTATE_MS,
            TimeUnit.MILLISECONDS,
        )
        updateStatus("已连接，正在监听设备实时入睡与醒来状态")
        try {
            while (!stopped && WatchSleepLinkPreferences.read(app).anyEnabled) {
                val event = session.receiveSleepAction()
                WatchSleepLinkController.handle(app, event)
                updateStatus(
                    when (event) {
                        xyz.orachen.health.panel.watch.WatchSleepEvent.FALL_ASLEEP ->
                            "设备检测到入睡，已执行联动"
                        xyz.orachen.health.panel.watch.WatchSleepEvent.WAKE_UP ->
                            "设备检测到醒来，已执行联动"
                    },
                )
            }
        } finally {
            sleepRotationTask?.cancel(false)
            sleepRotationTask = null
            sleepListening = false
        }
        return "入睡监听已结束"
    }

    private fun cancelWatchdog() {
        watchdogTask?.cancel(false)
        watchdogTask = null
    }

    private fun updateStatus(message: String) {
        statusText = message.take(160)
        runCatching {
            getSystemService(NotificationManager::class.java).notify(
                NOTIFICATION_ID,
                notification(statusText),
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (running) {
            updateStatus(statusText)
        }
    }

    private fun notification(message: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "穿戴设备后台同步",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "显示穿戴设备名称、上次同步时间和后台服务状态，不包含电量、地址或健康数据"
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            },
        )
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(
            this,
            12,
            Intent(this, PanelActivity::class.java),
            flags,
        )
        val device = WatchDevicePreferences.device(this)
        val lastSyncMs = WatchDevicePreferences.lastSyncMs(this)
        val syncFailed = lastSyncMs > 0L && !WatchDevicePreferences.lastSyncSucceeded(this)
        val lastSyncLabel = if (lastSyncMs > 0L) {
            java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date(lastSyncMs))
        } else {
            null
        }
        val content = WatchAutoSyncNotificationPolicy.content(
            device?.name,
            lastSyncLabel,
            if (syncFailed) WatchDevicePreferences.lastSyncMessage(this) else null,
        )
        val collapsedText = WatchAutoSyncNotificationPolicy.collapsedText(syncFailed)
        val expandedTitle = WatchAutoSyncNotificationPolicy.title(device?.name)
        val collapsedView = RemoteViews(
            packageName,
            R.layout.notification_watch_collapsed,
        ).apply {
            setTextViewText(R.id.watch_notification_status, collapsedText)
        }
        val expandedView = buildExpandedNotificationView(expandedTitle, content)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_health)
            .setContentTitle(WatchAutoSyncNotificationPolicy.COLLAPSED_TITLE)
            .setContentText(collapsedText)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(collapsedView)
            .setCustomBigContentView(expandedView)
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    private fun buildExpandedNotificationView(title: String, detail: String): RemoteViews {
        val metrics = resources.displayMetrics
        val measurementPaint = Paint().apply {
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            textSize = resources.getDimension(R.dimen.watch_notification_text_size)
        }
        val gapPx = resources.getDimension(R.dimen.watch_notification_inline_gap)
        val availableWidthPx = WatchAutoSyncNotificationPolicy.availableContentWidthPx(
            metrics.widthPixels,
            metrics.density,
        )
        val useInlineLayout = WatchAutoSyncNotificationPolicy.fitsInline(
            deviceWidthPx = measurementPaint.measureText(title),
            detailWidthPx = measurementPaint.measureText(detail),
            gapPx = gapPx,
            availableWidthPx = availableWidthPx,
        )
        val layoutId = if (useInlineLayout) {
            R.layout.notification_watch_expanded_inline
        } else {
            R.layout.notification_watch_expanded
        }
        return RemoteViews(packageName, layoutId).apply {
            setTextViewText(R.id.watch_notification_device, title)
            setTextViewText(R.id.watch_notification_detail, detail)
        }
    }

    override fun onDestroy() {
        stopped = true
        if (activeInstance === this) activeInstance = null
        WatchDiagnosticLog.info(applicationContext, "sync", "service_destroyed")
        cancelWatchdog()
        batteryAlertMonitor.stop()
        wifiNetworkMonitor.stop()
        WatchMediaLiveMonitor.detach()
        sleepRotationTask?.cancel(false)
        sleepRotationTask = null
        sleepInterruptor = null
        runCatching { socket?.close() }
        socket = null
        wake.release()
        worker.shutdownNow()
        watchdog.shutdownNow()
        running = false
        statusText = "后台同步已停止"
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf(startId)
    }
}
