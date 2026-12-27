package xyz.orachen.health.panel

import android.Manifest
import android.app.AlarmManager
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
import android.os.PowerManager
import android.os.SystemClock
import android.widget.RemoteViews
import xyz.orachen.health.panel.watch.WatchCallAction
import xyz.orachen.health.panel.watch.WatchCallProtocol
import xyz.orachen.health.panel.watch.WatchMusicProtocol
import xyz.orachen.health.panel.watch.WatchProtocolConstants
import xyz.orachen.health.panel.watch.WatchSleepProtocol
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
    const val MAX_FAILURE_DELAY_MS = 15L * 60_000L
    const val INTERACTIVE_RETRY_GAP_MS = 15_000L
    const val CALL_RETRY_GAP_MS = 1_000L

    fun failureDelayMs(consecutiveFailures: Int): Long =
        (60_000L shl (consecutiveFailures.coerceIn(1, 5) - 1))
            .coerceAtMost(MAX_FAILURE_DELAY_MS)

    fun healthPullDue(lastSuccess: Long, now: Long): Boolean =
        lastSuccess <= 0L || now - lastSuccess >= ROUTINE_INTERVAL_MS

    fun healthResult(attempted: Boolean, completed: Boolean): String = when {
        !attempted -> "not_requested"
        completed -> "completed"
        else -> "failed"
    }

    fun nextDelayMs(
        lastSuccessfulHealthSyncElapsedMs: Long,
        nowElapsedMs: Long,
        backgroundEnabled: Boolean,
        completedHealth: Boolean,
    ): Long {
        if (!backgroundEnabled || completedHealth) return ROUTINE_INTERVAL_MS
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
        nowElapsedMs - lastSuccessfulHealthSyncElapsedMs >= FOREGROUND_REFRESH_MIN_GAP_MS

    /**
     * Reconstructs an elapsed-realtime timestamp from the persisted wall-clock success
     * timestamp when the process was recreated and its in-memory stamp disappeared.
     * A timestamp older than the current boot is intentionally treated as overdue.
     */
    fun persistedElapsedMs(
        lastSuccessWallMs: Long,
        nowWallMs: Long,
        nowElapsedMs: Long,
    ): Long {
        if (lastSuccessWallMs <= 0L) return 0L
        val ageMs = (nowWallMs - lastSuccessWallMs).coerceAtLeast(0L)
        if (ageMs >= nowElapsedMs) return 1L
        return (nowElapsedMs - ageMs).coerceAtLeast(1L)
    }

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
        private const val ACTION_HEALTH_SCHEDULE_CHANGED =
            "xyz.orachen.health.panel.WATCH_HEALTH_SCHEDULE_CHANGED"
        private const val ACTION_PERIODIC_WAKEUP =
            "xyz.orachen.health.panel.WATCH_PERIODIC_WAKEUP"
        const val ACTION_DEVICE_SPACE_REFRESH =
            "xyz.orachen.health.panel.DEVICE_SPACE_REFRESH"
        const val ACTION_BATTERY_SETTINGS_CHANGED =
            "xyz.orachen.health.panel.BATTERY_SETTINGS_CHANGED"
        const val ACTION_WIFI_SETTINGS_CHANGED =
            "xyz.orachen.health.panel.WIFI_SETTINGS_CHANGED"
        const val ACTION_SLEEP_SETTINGS_CHANGED =
            "xyz.orachen.health.panel.SLEEP_SETTINGS_CHANGED"
        const val ACTION_MUSIC_SETTINGS_CHANGED =
            "xyz.orachen.health.panel.WATCH_MUSIC_SETTINGS_CHANGED"
        const val ACTION_CALL_SETTINGS_CHANGED =
            "xyz.orachen.health.panel.WATCH_CALL_SETTINGS_CHANGED"
        const val DEFERRED_RETRY_INTERVAL_MS = 15_000L
        const val SLEEP_LISTEN_ROTATE_MS = 15L * 60_000L
        const val DEVICE_SPACE_REFRESH_MIN_INTERVAL_MS = 15_000L
        private const val PERIODIC_WAKEUP_REQUEST_CODE = 18768
        private const val MIN_WAKEUP_DELAY_MS = 1_000L

        @Volatile
        private var lastDeviceSpaceRefreshElapsedMs =
            Long.MIN_VALUE / 2L

        private data class HealthSyncStamp(val address: String, val elapsedMs: Long)

        @Volatile
        private var lastHealthSync: HealthSyncStamp? = null

        internal fun recordHealthSyncSuccess(address: String) {
            lastHealthSync = HealthSyncStamp(address, SystemClock.elapsedRealtime())
        }

        private fun lastHealthSyncElapsedMs(context: Context): Long {
            val address = WatchDevicePreferences.device(context)?.address
            lastHealthSync
                ?.takeIf { it.address.equals(address, ignoreCase = true) }
                ?.let { return it.elapsedMs }
            return WatchBackgroundSyncPolicy.persistedElapsedMs(
                lastSuccessWallMs = WatchDevicePreferences.lastSuccessfulHealthSyncMs(context),
                nowWallMs = System.currentTimeMillis(),
                nowElapsedMs = SystemClock.elapsedRealtime(),
            )
        }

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
                !preferences.optBoolean("call_bridge", false) &&
                !preferences.optBoolean("alarm_bridge", false) &&
                !preferences.optBoolean("timer_bridge", false) &&
                !preferences.optBoolean("calendar_bridge", false) &&
                !preferences.optBoolean("coloros_live", false) &&
                !preferences.optBoolean("music_control", false) &&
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
            val preferences = WatchFeaturePreferences.read(app)
            if (!preferences.optBoolean("background_sync", false)) return
            if (!running) {
                start(app)
                return
            }
            if (WatchBackgroundSyncPolicy.shouldRefreshOnForeground(
                    lastHealthSyncElapsedMs(app),
                    SystemClock.elapsedRealtime(),
                )
            ) {
                syncNow(app)
            }
        }

        fun healthScheduleChanged(context: Context) {
            val app = context.applicationContext
            if (!running) return
            runCatching {
                app.startService(
                    Intent(app, WatchAutoSyncService::class.java)
                        .setAction(ACTION_HEALTH_SCHEDULE_CHANGED),
                )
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

        fun musicSettingsChanged(context: Context) {
            val app = context.applicationContext
            if (WatchFeaturePreferences.read(app).optBoolean("music_control", false)) start(app)
            if (running) {
                runCatching {
                    app.startService(
                        Intent(app, WatchAutoSyncService::class.java)
                            .setAction(ACTION_MUSIC_SETTINGS_CHANGED),
                    )
                }
            }
        }

        fun callSettingsChanged(context: Context) {
            val app = context.applicationContext
            if (WatchFeaturePreferences.read(app).optBoolean("call_bridge", false)) start(app)
            if (running) {
                runCatching {
                    app.startService(
                        Intent(app, WatchAutoSyncService::class.java)
                            .setAction(ACTION_CALL_SETTINGS_CHANGED),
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
    private val callMonitor by lazy { WatchCallMonitor(applicationContext) }

    @Volatile
    private var stopped = false

    @Volatile
    private var socket: BluetoothSocket? = null

    @Volatile
    private var realtimeListening = false

    @Volatile
    private var realtimeListenerWakeRequested = false

    @Volatile
    private var immediateRetry = false

    @Volatile
    private var listenRotationTask: ScheduledFuture<*>? = null

    @Volatile
    private var loopStarted = false

    @Volatile
    private var deviceSpaceRefreshOnly = false

    @Volatile
    private var lastRunCompletedHealth = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        running = true
        WatchDiagnosticsContext.attach(applicationContext)
        sleepInterruptor = { interruptRealtimeListener() }
        batteryAlertMonitor.start()
        wifiNetworkMonitor.start()
        callMonitor.start()
        WatchMediaLiveMonitor.refresh(applicationContext)
        WatchMusicControlBridge.refresh(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val command = when (intent?.action) {
            ACTION_START -> "start"
            ACTION_STOP -> "stop"
            ACTION_SYNC_NOW -> "sync_now"
            ACTION_HEALTH_SCHEDULE_CHANGED -> "health_schedule_changed"
            ACTION_PERIODIC_WAKEUP -> "periodic_wakeup"
            ACTION_DEVICE_SPACE_REFRESH -> "device_space_refresh"
            ACTION_BATTERY_SETTINGS_CHANGED -> "battery_settings_changed"
            ACTION_WIFI_SETTINGS_CHANGED -> "wifi_settings_changed"
            ACTION_SLEEP_SETTINGS_CHANGED -> "sleep_settings_changed"
            ACTION_MUSIC_SETTINGS_CHANGED -> "music_settings_changed"
            ACTION_CALL_SETTINGS_CHANGED -> "call_settings_changed"
            else -> "sticky_restart"
        }
        WatchDiagnosticLog.info(
            applicationContext,
            "sync",
            "service_command",
            mapOf("operation" to command),
        )
        if (intent?.action == ACTION_STOP) {
            cancelWakeup()
            WatchFeaturePreferences.set(applicationContext, "background_sync", false)
            statusText = "后台同步已停止"
            stopSelf()
            return START_NOT_STICKY
        }
        val hasBtPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        if (!hasBtPermission) {
            statusText = "缺少蓝牙权限，后台同步已暂停"
            WatchDiagnosticLog.warn(
                applicationContext,
                "sync",
                "missing_bluetooth_permission",
                mapOf("operation" to command),
            )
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
                interruptRealtimeListener()
                wake.release()
            }
            ACTION_MUSIC_SETTINGS_CHANGED -> {
                WatchMusicControlBridge.refresh(applicationContext)
                interruptRealtimeListener()
                wake.release()
            }
            ACTION_CALL_SETTINGS_CHANGED -> {
                callMonitor.reload()
                wake.release()
            }
            ACTION_SYNC_NOW -> wake.release()
            ACTION_HEALTH_SCHEDULE_CHANGED -> wake.release()
            ACTION_PERIODIC_WAKEUP -> wake.release()
            ACTION_DEVICE_SPACE_REFRESH -> {
                deviceSpaceRefreshOnly = true
                wake.release()
            }
        }
        return START_STICKY
    }

    private fun runLoop() {
        var consecutiveFailures = 0
        var routineRetryAt = 0L
        var interactiveOnly = false
        while (!stopped) {
            val previousAttemptInteractiveOnly = interactiveOnly
            interactiveOnly = false
            val succeeded = runCatching { syncOnce(allowHealth = !previousAttemptInteractiveOnly) }.getOrElse { error ->
                if (!stopped) {
                    val detail = error.message
                        ?.replace(Regex("\\s+"), " ")
                        ?.trim()
                        ?.take(160)
                        ?.takeIf { it.isNotEmpty() }
                        ?: error.javaClass.simpleName
                    val message = "后台同步异常：$detail"
                    WatchDevicePreferences.recordConnection(applicationContext, success = false)
                    updateStatus(message)
                }
                false
            }
            if (stopped) break
            if (immediateRetry) {
                immediateRetry = false
                cancelWakeup()
                wake.drainPermits()
                continue
            }
            if (!succeeded) {
                val failedAt = SystemClock.elapsedRealtime()
                if (!previousAttemptInteractiveOnly || routineRetryAt <= failedAt) {
                    consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(5)
                    routineRetryAt = failedAt + WatchBackgroundSyncPolicy.failureDelayMs(consecutiveFailures)
                }
                try {
                    // A new alarm or notification can try the socket before the background
                    // health retry, but it must not start another health transfer.
                    var interactiveWake = false
                    while (!stopped) {
                        val now = SystemClock.elapsedRealtime()
                        val hasCallWork = WatchCallQueue.bridge.hasWork()
                        val hasUrgentWork = hasCallWork ||
                            (interactiveWake && (WatchReminderQueue.hasWork() ||
                                WatchNotificationQueue.bridge.hasWork()))
                        if (now >= routineRetryAt) break
                        val retryGap = if (hasCallWork) {
                            WatchBackgroundSyncPolicy.CALL_RETRY_GAP_MS
                        } else {
                            WatchBackgroundSyncPolicy.INTERACTIVE_RETRY_GAP_MS
                        }
                        val retryAt = failedAt + retryGap
                        if (hasUrgentWork && now >= retryAt) {
                            interactiveOnly = true
                            break
                        }
                        val next = if (hasUrgentWork) minOf(routineRetryAt, retryAt) else routineRetryAt
                        scheduleWakeup(next - now)
                        if (wake.tryAcquire(next - now, TimeUnit.MILLISECONDS)) interactiveWake = true
                        wake.drainPermits()
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                continue
            }
            consecutiveFailures = 0
            val preferences = WatchFeaturePreferences.read(applicationContext)
            val background = preferences.optBoolean("background_sync", false)
            val periodicBatterySampling =
                WatchBatteryAlertPreferences.read(applicationContext).watchesNeedSampling
            if (background || periodicBatterySampling) {
                val now = SystemClock.elapsedRealtime()
                val waitMs = WatchBackgroundSyncPolicy.nextDelayMs(
                    lastSuccessfulHealthSyncElapsedMs = lastHealthSyncElapsedMs(applicationContext),
                    nowElapsedMs = now,
                    backgroundEnabled = background,
                    completedHealth = lastRunCompletedHealth,
                )
                try {
                    scheduleWakeup(waitMs)
                    wake.tryAcquire(waitMs, TimeUnit.MILLISECONDS)
                    wake.drainPermits()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            } else if (
                WatchCallQueue.bridge.hasWork() ||
                WatchNotificationQueue.bridge.hasWork() ||
                WatchReminderQueue.hasWork() ||
                WatchLiveWindowQueue.hasWork() ||
                WatchWifiSyncQueue.hasWork() ||
                WatchBatteryAlertEngine.hasPendingWatchAlerts()
            ) {
                try {
                    val waitMs = if (WatchCallQueue.bridge.hasWork()) {
                        WatchBackgroundSyncPolicy.CALL_RETRY_GAP_MS
                    } else {
                        DEFERRED_RETRY_INTERVAL_MS
                    }
                    scheduleWakeup(waitMs)
                    wake.tryAcquire(waitMs, TimeUnit.MILLISECONDS)
                    wake.drainPermits()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            } else if (WatchSleepLinkPreferences.read(applicationContext).anyEnabled ||
                preferences.optBoolean("music_control", false)
            ) {
                try {
                    scheduleWakeup(WatchBackgroundSyncPolicy.ROUTINE_INTERVAL_MS)
                    wake.tryAcquire(WatchBackgroundSyncPolicy.ROUTINE_INTERVAL_MS, TimeUnit.MILLISECONDS)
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
                    "call_bridge",
                    "alarm_bridge",
                    "timer_bridge",
                    "calendar_bridge",
                    "device_space",
                    "wifi_sync",
                    "sleep_link",
                    "music_control",
                ).any { features.optBoolean(it, false) } ||
                    WatchBatteryAlertPreferences.read(applicationContext).anyEnabled ||
                    WatchSleepLinkPreferences.read(applicationContext).anyEnabled
                if (!keepWaiting) {
                    cancelWakeup()
                    updateStatus("后台同步已停止")
                    stopSelf()
                    break
                }
                try {
                    cancelWakeup()
                    wake.acquire()
                    wake.drainPermits()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    private fun scheduleWakeup(delayMs: Long) {
        if (stopped || delayMs <= 0L) return
        val alarmManager = getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(applicationContext, WatchAutoSyncService::class.java)
            .setAction(ACTION_PERIODIC_WAKEUP)
        val pending = PendingIntent.getService(
            applicationContext,
            PERIODIC_WAKEUP_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(MIN_WAKEUP_DELAY_MS)
        runCatching {
            // A wakeup alarm continues counting while the CPU is suspended. The in-process
            // semaphore remains as an immediate wake path, but cannot be the sole scheduler.
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAt,
                pending,
            )
        }
    }

    private fun cancelWakeup() {
        val alarmManager = getSystemService(AlarmManager::class.java) ?: return
        val pending = PendingIntent.getService(
            applicationContext,
            PERIODIC_WAKEUP_REQUEST_CODE,
            Intent(applicationContext, WatchAutoSyncService::class.java)
                .setAction(ACTION_PERIODIC_WAKEUP),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return
        runCatching { alarmManager.cancel(pending) }
        pending.cancel()
    }

    private fun syncOnce(allowHealth: Boolean): Boolean {
        val app = applicationContext
        val batteryOnlyRefresh = deviceSpaceRefreshOnly
        deviceSpaceRefreshOnly = false
        lastRunCompletedHealth = false
        val preferences = WatchFeaturePreferences.read(app)
        val background = preferences.optBoolean("background_sync", false)
        val pullHealth = allowHealth && background && !batteryOnlyRefresh && WatchBackgroundSyncPolicy.healthPullDue(
            lastHealthSyncElapsedMs(app),
            SystemClock.elapsedRealtime(),
        )
        val notifications = preferences.optBoolean("notification_bridge", false)
        val callBridge = preferences.optBoolean("call_bridge", false)
        val reminderBridge = preferences.optBoolean("alarm_bridge", false) ||
            preferences.optBoolean("timer_bridge", false) ||
            preferences.optBoolean("calendar_bridge", false)
        val liveEnabled = preferences.optBoolean("coloros_live", false)
        val musicEnabled = preferences.optBoolean("music_control", false)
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
        if (!background && !notifications && !callBridge && !reminderBridge && !liveEnabled &&
            !gameFlashback && !musicEnabled &&
            !wifiEnabled && !sleepEnabled && !deviceSpace &&
            !batteryAlerts && !hasLiveWork && !hasWifiWork
        ) {
            updateStatus("后台同步已关闭")
            stopped = true
            stopSelf()
            return false
        }
        val hasCallWork = callBridge && WatchCallQueue.bridge.hasWork()
        val hasNotificationWork = notifications && WatchNotificationQueue.bridge.hasWork()
        val hasReminderWork = reminderBridge && WatchReminderQueue.hasWork()
        val pullHealthThisSession = pullHealth && !hasReminderWork && !hasCallWork
        val hasBatteryWork = batteryAlerts && WatchBatteryAlertEngine.hasPendingWatchAlerts()
        val interactionRequested = hasCallWork || hasNotificationWork || hasReminderWork || hasBatteryWork ||
            ((liveEnabled || gameFlashback) && hasLiveWork) || (wifiEnabled && hasWifiWork)
        fun failAttempt(message: String, error: Exception?) {
            failSync(message, error, healthAttempted = pullHealthThisSession, interactionRequested = interactionRequested)
        }
        if (!pullHealth && !hasCallWork && !hasNotificationWork && !hasReminderWork &&
            !((liveEnabled || gameFlashback) && hasLiveWork) &&
            !(wifiEnabled && hasWifiWork) && !sleepEnabled && !musicEnabled &&
            !batteryOnlyRefresh && !hasBatteryWork && !(periodicBatterySampling && !background)
        ) {
            return true
        }
        WatchDiagnosticLog.info(
            app,
            "sync",
            "sync_started",
            mapOf(
                "background" to background,
                "health_pull" to pullHealthThisSession,
                "notifications" to notifications,
                "reminders" to reminderBridge,
                "live_window" to liveEnabled,
                "device_space" to deviceSpace,
                "wifi_sync" to wifiEnabled,
                "sleep_link" to sleepEnabled,
                "music_control" to musicEnabled,
                "battery_alerts" to batteryAlerts,
            ),
        )
        val saved = WatchDevicePreferences.device(app)
        if (saved == null) {
            updateStatus("等待完成一次手动设备同步")
            return false
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            failAttempt("缺少附近设备权限", null)
            return false
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            failAttempt("蓝牙未开启，等待重连", null)
            return false
        }
        val device = try {
            adapter.getRemoteDevice(saved.address)
        } catch (error: IllegalArgumentException) {
            failAttempt("已保存的设备地址无效", error)
            return false
        }
        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            failAttempt("系统已没有 ${saved.name} 的配对记录", null)
            return false
        }
        var handledInteractiveWork = false
        var callDispatch = WatchCallDispatch()
        var reminderDispatch = WatchReminderDispatch()
        var reminderFailed = false
        fun handleCalls(
            session: xyz.orachen.health.panel.watch.WatchSession,
            waitForRinging: Boolean,
        ): List<String> {
            handledInteractiveWork = true
            val messages = ArrayList<String>()
            fun record(result: WatchCallDispatch) {
                if (result.status != WatchCallDispatchStatus.NO_WORK) callDispatch = result
                if (result.message.isNotBlank()) messages += result.message
            }
            try {
                record(WatchCallQueue.bridge.deliver(session))
                if (waitForRinging && WatchCallQueue.bridge.hasActiveRinging()) {
                    WatchCallQueue.bridge.waitWhileRinging(
                        transport = session,
                        onRejectRequested = { WatchCallMonitor.rejectActiveCall(app) },
                        onDispatch = ::record,
                        onHeartbeat = { socket?.let { armWatchdog(it, 60_000L) } },
                    )?.let(messages::add)
                }
            } catch (error: WatchProtocolException) {
                WatchDiagnosticLog.warn(app, "call", "call_failed", mapOf("code" to "protocol"))
                messages += "设备未完成来电交互"
            }
            return messages
        }
        fun handleReminders(session: xyz.orachen.health.panel.watch.WatchSession): List<String> {
            handledInteractiveWork = true
            val name = runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: saved.name
            val messages = ArrayList<String>()
            fun record(result: WatchReminderDispatch) {
                if (result.status != WatchReminderDispatchStatus.NO_WORK) reminderDispatch = result
                if (result.message.isNotBlank()) messages += result.message
            }
            try {
                record(WatchReminderQueue.deliver(session, name))
                WatchReminderQueue.openActionWait(
                    session,
                    name,
                    ::record,
                    onHeartbeat = { socket?.let { armWatchdog(it, 60_000L) } },
                )?.let(messages::add)
            } catch (error: WatchProtocolException) {
                reminderFailed = true
                WatchDiagnosticLog.warn(app, "reminder", "reminder_failed", mapOf("code" to "protocol"))
                messages += "设备未完成闹钟交互"
            }
            return messages
        }
        fun hasPendingInteractiveWork(): Boolean =
            (callBridge && WatchCallQueue.bridge.hasSendWork()) ||
                (notifications && WatchNotificationQueue.bridge.hasWork()) ||
                // An alert that remains open after a short wait is active, not failed work.
                (reminderBridge && WatchReminderQueue.hasSendWork()) ||
                (batteryAlerts && WatchBatteryAlertEngine.hasPendingWatchAlerts()) ||
                ((liveEnabled || gameFlashback) && WatchLiveWindowQueue.hasWork()) ||
                (wifiEnabled && WatchWifiSyncQueue.hasWork())
        if (!WatchSyncGate.tryAcquire()) {
            updateStatus("另一个设备同步正在进行，稍后重试")
            return false
        }
        var opened: BluetoothSocket? = null
        val syncWakeLock = runCatching {
            getSystemService(PowerManager::class.java)
                ?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "HealthPanel:WatchSync",
                )
                ?.apply {
                    setReferenceCounted(false)
                    acquire(90_000L)
                }
        }.getOrNull()
        val connectionStartedMonotonicMs = SystemClock.elapsedRealtime()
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
                    hasCallWork -> "已连接，正在同步来电提醒"
                    hasReminderWork -> "已连接，正在发送设备提醒"
                    hasBatteryWork -> "已连接，正在发送电量提醒"
                    hasWifiWork -> "已连接，正在发送保存的 Wi-Fi 网络"
                    hasLiveWork -> "已连接，正在发送实况窗"
                    pullHealthThisSession -> "已连接，正在同步健康数据"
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
                pullHealth = pullHealthThisSession,
                onHealthBoundary = { session ->
                    if (callBridge && WatchCallQueue.bridge.hasSendWork()) {
                        handleCalls(session, waitForRinging = false)
                    }
                    if (reminderBridge && WatchReminderQueue.hasSendWork()) handleReminders(session)
                },
                interact = if (callBridge || notifications || reminderBridge || batteryAlerts ||
                    liveEnabled || gameFlashback || wifiEnabled
                ) {
                    { session: xyz.orachen.health.panel.watch.WatchSession ->
                        val messages = ArrayList<String>()
                        var notificationChannelReady = false
                        if (callBridge && WatchCallQueue.bridge.hasWork()) {
                            messages += handleCalls(session, waitForRinging = true)
                            notificationChannelReady =
                                callDispatch.status != WatchCallDispatchStatus.SKIPPED_UNSUPPORTED
                        }
                        if (reminderBridge && WatchReminderQueue.hasWork()) {
                            messages += handleReminders(session)
                        }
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
                afterHealth = if (sleepEnabled || musicEnabled) {
                    { session ->
                        val listenSleep = sleepEnabled && session.supportsSleepStatus()
                        if (sleepEnabled && !listenSleep) {
                            WatchSleepLinkPreferences.recordEvent(
                                app,
                                "sleep-link:unsupported-device",
                            )
                        }
                        listenForRealtimeEvents(app, session, listenSleep, musicEnabled)
                    }
                } else {
                    null
                },
                allowNewBinding = false,
                connectionStartedMonotonicMs = connectionStartedMonotonicMs,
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
            val workSucceeded =
                !pendingInteractiveWork &&
                (!handledInteractiveWork || outcome.notificationCompleted) &&
                (!pullHealthThisSession || outcome.healthCompleted) &&
                (!hasCallWork || outcome.notificationCompleted) &&
                (!hasNotificationWork || outcome.notificationCompleted) &&
                (!hasReminderWork || outcome.notificationCompleted) &&
                (!hasBatteryWork || outcome.notificationCompleted) &&
                (!hasLiveWork || outcome.notificationCompleted) &&
                (!hasWifiWork || outcome.notificationCompleted)
            val continuingImmediately = pendingInteractiveWork && outcome.notificationCompleted
            val healthResult = WatchBackgroundSyncPolicy.healthResult(pullHealthThisSession, outcome.healthCompleted)
            if (healthResult != "not_requested") {
                WatchDevicePreferences.recordHealthSync(
                    app, if (outcome.healthCompleted) outcome.message else outcome.healthFailure,
                    success = outcome.healthCompleted,
                )
            }
            val interactionResult = when {
                !interactionRequested && !handledInteractiveWork -> "not_requested"
                reminderFailed -> "failed"
                reminderDispatch.status == WatchReminderDispatchStatus.SKIPPED_UNSUPPORTED -> "skipped"
                !outcome.notificationCompleted -> "failed"
                pendingInteractiveWork -> "pending"
                else -> "processed"
            }
            if (interactionResult != "not_requested") WatchDevicePreferences.recordInteraction(app, interactionResult)
            WatchDevicePreferences.recordConnection(app, success = true, battery = outcome.batteryPercent)
            WatchDeviceSpacePublisher.publishConnected(app, saved, outcome.batteryPercent, outcome.batteryCharging)
            HuaweiHealthDeviceImageResolver.refreshAsync(app, saved)
            val completedHealth = pullHealthThisSession && outcome.healthCompleted
            lastRunCompletedHealth = completedHealth
            if (completedHealth) recordHealthSyncSuccess(saved.address)
            val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date())
            WatchDiagnosticLog.info(
                app,
                "sync",
                "sync_finished",
                mapOf(
                    "success" to workSucceeded,
                    "background" to background,
                    "health_pull" to pullHealthThisSession,
                    "health_result" to healthResult,
                    "interaction_result" to interactionResult,
                    "connection_result" to "connected",
                    "history_pending" to outcome.healthFollowUp,
                    "notifications" to hasNotificationWork,
                    "reminders" to hasReminderWork,
                    "reminder_result" to reminderDispatch.status.code,
                    "live_window" to hasLiveWork,
                    "interactive" to handledInteractiveWork,
                    "wifi_sync" to hasWifiWork,
                    "device_space" to deviceSpace,
                ),
            )
            val label = when {
                callDispatch.status == WatchCallDispatchStatus.RINGING_SENT ->
                    "来电提醒已同步到 ${saved.name} · $time"
                callDispatch.status == WatchCallDispatchStatus.STOPPED ->
                    "手表来电提醒已停止 · $time"
                reminderDispatch.status == WatchReminderDispatchStatus.SKIPPED_UNSUPPORTED ->
                    reminderDispatch.message
                reminderDispatch.status == WatchReminderDispatchStatus.WRITTEN ->
                    "已通过蓝牙发送设备提醒 · $time"
                reminderDispatch.status == WatchReminderDispatchStatus.CLOSED ->
                    "已通过蓝牙撤回设备提醒 · $time"
                hasBatteryWork -> "电量提醒已同步到 ${saved.name} · $time"
                hasWifiWork -> "Wi-Fi 同步已处理并发送到 ${saved.name} · $time"
                hasLiveWork -> "实况窗已同步到 ${saved.name} · $time"
                handledInteractiveWork -> "穿戴设备交互已同步 · $time"
                batteryOnlyRefresh -> "设备空间电量已刷新 ${saved.name} · $time"
                !background && deviceSpace -> "设备空间已更新 ${saved.name} · $time"
                pullHealthThisSession -> "已同步 ${saved.name} · $time · 电量 ${outcome.batteryPercent}%"
                periodicBatterySampling -> "设备电量已检查 · ${outcome.batteryPercent}% · $time"
                else -> "通知已镜像到 ${saved.name} · $time"
            }
            updateStatus(
                if (workSucceeded) {
                    label
                } else if (continuingImmediately) {
                    "有剩余交互，稍后继续"
                } else {
                    outcome.failureMessage
                },
            )
            workSucceeded
        } catch (error: WatchProtocolException) {
            failAttempt("后台认证失败：${error.message ?: "设备未确认"}", error)
            false
        } catch (error: SecurityException) {
            failAttempt("附近设备权限不可用", error)
            false
        } catch (error: GeneralSecurityException) {
            failAttempt("本应用保存的设备绑定无法解密", error)
            false
        } catch (error: IOException) {
            if (stopped) {
                false
            } else if (realtimeListenerWakeRequested) {
                updateStatus("正在切换设备会话")
                false
            } else {
                failAttempt("经典蓝牙通道暂不可用，稍后重试", error)
                false
            }
        } finally {
            cancelWatchdog()
            listenRotationTask?.cancel(false)
            listenRotationTask = null
            realtimeListening = false
            realtimeListenerWakeRequested = false
            runCatching { opened?.close() }
            socket = null
            WatchSyncGate.release()
            if (syncWakeLock?.isHeld == true) {
                runCatching { syncWakeLock.release() }
            }
        }
    }

    private fun failSync(message: String, error: Exception?, healthAttempted: Boolean, interactionRequested: Boolean) {
        if (error != null) {
            android.util.Log.w("WatchAutoSync", message, error)
        }
        WatchDevicePreferences.recordConnection(applicationContext, success = false)
        if (healthAttempted) WatchDevicePreferences.recordHealthSync(applicationContext, message, success = false)
        if (interactionRequested) WatchDevicePreferences.recordInteraction(applicationContext, "connection_failed")
        WatchDeviceSpacePublisher.publishDisconnected(applicationContext)
        WatchDiagnosticLog.error(
            applicationContext,
            "sync",
            "sync_failed",
            error,
            mapOf(
                "success" to false, "connection_result" to "failed",
                "health_result" to WatchBackgroundSyncPolicy.healthResult(healthAttempted, false),
                "interaction_result" to if (interactionRequested) "connection_failed" else "not_requested",
            ),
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

    private fun interruptRealtimeListener() {
        if (!realtimeListening) return
        realtimeListenerWakeRequested = true
        immediateRetry = true
        runCatching { socket?.close() }
    }

    private fun listenForRealtimeEvents(
        app: android.content.Context,
        session: xyz.orachen.health.panel.watch.WatchSession,
        listenSleep: Boolean,
        listenMusic: Boolean,
    ): String {
        val activeSocket = socket ?: return "实时监听无法取得当前蓝牙会话"
        cancelWatchdog()
        realtimeListenerWakeRequested = false
        realtimeListening = true
        listenRotationTask?.cancel(false)
        listenRotationTask = watchdog.schedule(
            {
                if (socket === activeSocket && realtimeListening) {
                    realtimeListenerWakeRequested = true
                    immediateRetry = true
                    runCatching { activeSocket.close() }
                }
            },
            SLEEP_LISTEN_ROTATE_MS,
            TimeUnit.MILLISECONDS,
        )
        if (listenMusic) {
            WatchMusicControlBridge.attachSession(app, session)
        }
        updateStatus(
            when {
                listenMusic && listenSleep -> "已连接，手表音乐控制与睡眠联动监听中"
                listenMusic -> "已连接，手表音乐控制监听中"
                else -> "已连接，正在监听设备实时入睡与醒来状态"
            },
        )
        try {
            while (!stopped) {
                val musicActive = listenMusic && WatchFeaturePreferences.read(app)
                    .optBoolean("music_control", false)
                val sleepActive = listenSleep &&
                    WatchSleepLinkPreferences.read(app).anyEnabled
                if (!musicActive && !sleepActive) break
                val (service, command, payload) = session.readIncomingPayload()
                if (service == WatchCallProtocol.CALL_SERVICE &&
                    command == WatchCallProtocol.CALL_ACTION
                ) {
                    val action = WatchCallProtocol.parseCallAction(payload)
                    if (action == WatchCallAction.REJECT &&
                        WatchFeaturePreferences.read(app).optBoolean("call_bridge", false)
                    ) {
                        if (WatchCallMonitor.rejectActiveCall(app)) {
                            updateStatus("手表已拒接手机来电")
                        }
                    }
                    continue
                }
                if (service == WatchMusicProtocol.SERVICE) {
                    if (musicActive) {
                        when (command) {
                            WatchMusicProtocol.COMMAND_CONTROL -> {
                                val action = WatchMusicProtocol.parseControl(payload)
                                runCatching {
                                    session.write(
                                        WatchMusicProtocol.SERVICE,
                                        WatchMusicProtocol.COMMAND_CONTROL,
                                        WatchMusicProtocol.ackFields(),
                                    )
                                }
                                if (action != null) {
                                    WatchMusicControlBridge.handleControl(app, action)
                                    updateStatus(
                                        "手表音乐按键已响应：${action.button?.name ?: action.rawCode}",
                                    )
                                }
                            }
                            WatchMusicProtocol.COMMAND_STATUS -> {
                                runCatching {
                                    session.write(
                                        WatchMusicProtocol.SERVICE,
                                        WatchMusicProtocol.COMMAND_STATUS,
                                        WatchMusicProtocol.ackFields(),
                                    )
                                }
                                WatchMusicControlBridge.pushNowForWatch()
                            }
                            else -> Unit
                        }
                    }
                    continue
                }
                if (sleepActive &&
                    service == WatchSleepProtocol.SERVICE &&
                    command == WatchSleepProtocol.COMMAND
                ) {
                    val event = WatchSleepProtocol.parseAction(payload) ?: continue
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
            }
        } finally {
            if (listenMusic) {
                WatchMusicControlBridge.detachSession(session)
            }
            listenRotationTask?.cancel(false)
            listenRotationTask = null
            realtimeListening = false
        }
        return if (listenMusic) "手表音乐监听已结束" else "入睡监听已结束"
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
        val lastSuccessfulMs = WatchDevicePreferences.lastSuccessfulHealthSyncMs(this)
        val syncFailed = lastSyncMs > 0L && !WatchDevicePreferences.lastSyncSucceeded(this)
        val lastSyncLabel = if (lastSuccessfulMs > 0L) {
            java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date(lastSuccessfulMs))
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
        callMonitor.stop()
        WatchMediaLiveMonitor.detach()
        listenRotationTask?.cancel(false)
        listenRotationTask = null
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
