package xyz.orachen.health.panel

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import xyz.orachen.health.panel.watch.WatchBindingStore
import xyz.orachen.health.panel.watch.WatchHealthFileSync
import xyz.orachen.health.panel.watch.WatchHealthHistory
import xyz.orachen.health.panel.watch.WatchProtocolException
import xyz.orachen.health.panel.watch.WatchSession
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal object WatchSyncGate {
    private val busy = AtomicBoolean(false)

    fun tryAcquire(): Boolean = busy.compareAndSet(false, true)

    fun isBusy(): Boolean = busy.get()

    fun release() {
        busy.set(false)
    }
}

internal enum class WatchHealthSyncResult(val code: String, val stored: Boolean = false) {
    NOT_REQUESTED("not_requested"), COMPLETED("completed", true), PARTIAL("partial", true), FAILED("failed"),
}

internal data class WatchSyncOutcome(
    val message: String,
    val batteryPercent: Int,
    val batteryCharging: Boolean,
    val wroteHealthData: Boolean,
    val healthResult: WatchHealthSyncResult,
    val healthMessage: String,
    val healthFollowUp: Boolean,
    val deliveredNotifications: Boolean,
    val notificationCompleted: Boolean,
    val failureMessage: String,
    val healthFailure: String,
    val interactionFailure: String,
)

/** Counts application payload bytes read from and written to the Bluetooth link. */
internal class WatchTrafficCounter {
    private val sent = AtomicLong()
    private val received = AtomicLong()

    val bytesSent: Long get() = sent.get()
    val bytesReceived: Long get() = received.get()

    fun trackInput(input: InputStream): InputStream {
        val source = input
        return object : FilterInputStream(source) {
            override fun read(): Int = source.read().also {
                if (it >= 0) received.incrementAndGet()
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                source.read(buffer, offset, length).also {
                    if (it > 0) received.addAndGet(it.toLong())
                }
        }
    }

    fun trackOutput(output: OutputStream): OutputStream {
        val target = output
        return object : FilterOutputStream(target) {
            override fun write(value: Int) {
                target.write(value)
                sent.incrementAndGet()
            }

            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                target.write(buffer, offset, length)
                sent.addAndGet(length.toLong())
            }
        }
    }
}

internal object WatchSyncRunner {
    fun run(
        context: Context,
        address: String,
        link: WatchTransport,
        progress: (String) -> Unit,
        pullHealth: Boolean = true,
        interact: ((WatchSession) -> String)? = null,
        onHealthBoundary: ((WatchSession) -> Unit)? = null,
        afterHealth: ((WatchSession) -> String)? = null,
        allowNewBinding: Boolean = true,
        createNewBinding: Boolean = false,
        pulseResumeOnly: Boolean = false,
        manualRefresh: Boolean = false,
        operation: WatchSyncOperation = WatchSyncOperation.BACKGROUND,
        connectionStartedMonotonicMs: Long = SystemClock.elapsedRealtime(),
    ): WatchSyncOutcome {
        val traffic = WatchTrafficCounter()
        var batteryPercent: Int? = null
        var sessionCompleted = false
        var healthResult = if (pullHealth) WatchHealthSyncResult.FAILED else WatchHealthSyncResult.NOT_REQUESTED
        val diagnostics = WatchSyncDiagnostics(
            operation,
            link.kind,
            emit = { WatchDiagnosticLog.warn(context.applicationContext, "sync", "sync_stage_failed", it) },
            emitFileResult = { WatchDiagnosticLog.info(context.applicationContext, "sync", "file_init_result", it) },
        )
        try {
            val outcome = diagnostics.at {
                runTracked(
                    context = context,
                    address = address,
                    input = traffic.trackInput(link.inputStream),
                    output = traffic.trackOutput(link.outputStream),
                    maxFrameBytes = link.maxFrameBytes,
                    transportKind = link.kind,
                    diagnostics = diagnostics,
                    progress = progress,
                    pullHealth = pullHealth,
                    interact = interact,
                    onHealthBoundary = onHealthBoundary,
                    afterHealth = afterHealth,
                    allowNewBinding = allowNewBinding,
                    createNewBinding = createNewBinding,
                    pulseResumeOnly = pulseResumeOnly,
                    manualRefresh = manualRefresh,
                    batteryObserved = { batteryPercent = it },
                    onHealthStored = { healthResult = it },
                )
            }
            batteryPercent = outcome.batteryPercent
            sessionCompleted = true
            healthResult = outcome.healthResult
            return outcome
        } finally {
            val durationMs =
                (SystemClock.elapsedRealtime() - connectionStartedMonotonicMs).coerceAtLeast(0L)
            val details = linkedMapOf<String, Any>(
                "success" to sessionCompleted,
                "transport" to link.kind.code,
                "operation" to operation.code,
                "health_result" to healthResult.code,
                "duration_ms" to durationMs,
                "bytes_sent" to traffic.bytesSent,
                "bytes_received" to traffic.bytesReceived,
            )
            batteryPercent?.takeIf { it in 0..100 }?.let {
                details["battery_percent"] = it
            }
            WatchDiagnosticLog.info(
                context.applicationContext,
                "sync",
                "watch_session",
                details,
            )
        }
    }

    private fun runTracked(
        context: Context,
        address: String,
        input: InputStream,
        output: OutputStream,
        maxFrameBytes: Int,
        transportKind: WatchTransportKind,
        diagnostics: WatchSyncDiagnostics,
        progress: (String) -> Unit,
        pullHealth: Boolean,
        interact: ((WatchSession) -> String)?,
        onHealthBoundary: ((WatchSession) -> Unit)?,
        afterHealth: ((WatchSession) -> String)?,
        allowNewBinding: Boolean,
        createNewBinding: Boolean,
        pulseResumeOnly: Boolean,
        manualRefresh: Boolean,
        batteryObserved: (Int) -> Unit,
        onHealthStored: (WatchHealthSyncResult) -> Unit,
    ): WatchSyncOutcome {
        val identity = diagnostics.at("binding", WatchSyncStage.AUTH) {
            WatchBindingStore(context.applicationContext, address).also {
                if (createNewBinding) {
                    progress("正在清除本应用保存的旧绑定，随后请在设备上确认新的配对请求")
                    it.clearForRebind()
                } else if (!allowNewBinding && it.binding() == null) {
                    throw WatchProtocolException(
                        "本应用还没有保存的设备绑定，或旧绑定已被清除。请在本应用中点击“重新绑定并同步”",
                    )
                }
            }
        }
        val session = WatchSession(
            input = input,
            output = output,
            maxFrameBytes = maxFrameBytes,
            diagnostics = diagnostics,
            appVersion = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode.toInt(),
            progress = progress,
            accountId = WatchDevicePreferences.accountId(context.applicationContext),
            report = { feature, result, count ->
                WatchDiagnosticLog.info(context.applicationContext, "sync", "health_stream",
                    mapOf("feature" to feature, "result" to result, "count" to count,
                        "operation" to diagnostics.operationCode, "transport" to transportKind.code))
            },
        )
        val summary = diagnostics.at("binding", WatchSyncStage.AUTH) {
            session.authenticateAndInspect(identity, Build.MODEL.orEmpty())
        }
        WatchDevicePreferences.confirmTransport(context, address, transportKind)
        batteryObserved(summary.battery.percent)
        WatchDevicePreferences.recordCompatibility(
            context.applicationContext,
            WatchCompatibilityProfile.from(summary).toJson(),
        )
        var notificationCompleted = interact == null
        val notificationMessage = if (interact != null) {
            try {
                val result = diagnostics.at("notifications", WatchSyncStage.INTERACTION) { interact(session) }
                notificationCompleted = true
                result
            } catch (error: WatchProtocolException) {
                Log.w("WatchNotify", "watch interaction failed", error)
                "设备交互未完成：${error.message ?: "设备未确认指令能力"}"
            }
        } else {
            ""
        }
        var healthResult = if (pullHealth) WatchHealthSyncResult.FAILED else WatchHealthSyncResult.NOT_REQUESTED
        var healthFollowUp = false
        val healthMessage = if (pullHealth) {
            try {
                val pulseArrhythmiaHint = runCatching {
                    WatchHealthImport.pulseArrhythmiaSyncHint(context.applicationContext, address)
                }.getOrNull()
                val history = runCatching {
                    diagnostics.at("health", WatchSyncStage.CURSOR) {
                        WatchHealthImport.healthHistory(
                            context.applicationContext,
                            address,
                            lookbackMs = if (manualRefresh) WatchHealthHistory.DEFAULT_LOOKBACK_MS
                            else WatchHealthHistory.BACKGROUND_INCREMENTAL_LOOKBACK_MS,
                        )
                    }
                }.getOrElse {
                    WatchHealthHistory(
                        System.currentTimeMillis(),
                        lookbackMs = if (manualRefresh) WatchHealthHistory.DEFAULT_LOOKBACK_MS
                        else WatchHealthHistory.BACKGROUND_INCREMENTAL_LOOKBACK_MS,
                    )
                }
                val fileSync = WatchHealthFileSync(
                    history.nowMs, manualRefresh, WatchDevicePreferences.healthFileRetries(context, address),
                )
                val data = diagnostics.at("health", WatchSyncStage.SYNC) {
                    session.runHealthWork(onHealthBoundary?.let { handle -> { handle(session) } }) {
                        session.pullFitnessData(
                            pulseArrhythmiaHint = pulseArrhythmiaHint,
                            pulseOnly = pulseResumeOnly,
                            manualRefresh = manualRefresh,
                            history = history,
                            fileSync = fileSync,
                        )
                    }
                }
                healthFollowUp = data.pulseArrhythmiaProgress?.historyComplete == false
                val message = diagnostics.at("health", WatchSyncStage.IMPORT) {
                    WatchHealthImport.intoPanel(context.applicationContext, address, data)
                }
                WatchDevicePreferences.recordHealthFileRetries(context, address, fileSync.updates())
                val pending = fileSync.pending
                healthResult = if (pending.isEmpty()) WatchHealthSyncResult.COMPLETED else WatchHealthSyncResult.PARTIAL
                onHealthStored(healthResult)
                if (pending.isEmpty()) message else {
                    "健康同步部分完成：${pending.joinToString("、") { it.label }}待重试。\n$message"
                }
            } catch (error: WatchProtocolException) {
                "基础健康同步未完成：${error.message ?: "设备返回了无法识别的数据"}"
            } catch (error: IOException) {
                Log.w("WatchHealthImport", "watch health connection interrupted", error)
                "基础健康同步未完成：蓝牙连接已中断，请保持手机与设备靠近后重试。"
            } catch (error: Exception) {
                Log.w("WatchHealthImport", "watch health import failed", error)
                "基础健康同步未完成：无法保存到本应用本地数据库。"
            }
        } else {
            ""
        }
        var lateInteractionFailure = ""
        if (healthResult.stored && onHealthBoundary != null) {
            try {
                // An alarm may have arrived during the last completed file or during import.
                diagnostics.at("notifications", WatchSyncStage.INTERACTION) { onHealthBoundary(session) }
            } catch (error: IOException) {
                Log.w("WatchNotify", "watch interaction after health failed", error)
                notificationCompleted = false
                lateInteractionFailure = "健康数据已保存，但设备提醒连接中断。"
            }
        }
        if (healthResult.stored && !pulseResumeOnly) {
            session.runHealthWork(onHealthBoundary?.let { handle -> { handle(session) } }) {
                diagnostics.at("weather", WatchSyncStage.QUERY) {
                    WatchWeatherSync.sync(context.applicationContext, session, address, manualRefresh)
                }
            }
        }
        val afterHealthMessage = if (afterHealth != null) {
            try {
                afterHealth(session)
            } catch (error: WatchProtocolException) {
                Log.w("WatchSleep", "watch sleep listener failed", error)
                "入睡监听完结：${error.message ?: "设备返回了无法识别的指令"}"
            }
        } else {
            ""
        }
        val details = listOf(
            notificationMessage,
            healthMessage,
            afterHealthMessage,
        ).filter { it.isNotBlank() }
        val interactionFailure = lateInteractionFailure.ifBlank {
            notificationMessage.takeIf { !notificationCompleted }.orEmpty()
        }
        val healthFailure = healthMessage.takeIf { healthResult == WatchHealthSyncResult.FAILED }.orEmpty()
        val failureMessage = listOfNotNull(
            interactionFailure.takeIf { it.isNotBlank() },
            healthFailure.takeIf { it.isNotBlank() },
        ).map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("；")
            .ifBlank { "设备同步未完成，请保持手机亮屏并确认设备靠近手机后重试。" }
        return WatchSyncOutcome(
            message = summary.message() + if (details.isEmpty()) "" else "\n\n" + details.joinToString("\n"),
            batteryPercent = summary.battery.percent,
            batteryCharging = summary.battery.charging,
            wroteHealthData = healthMessage.lineSequence().any { it.startsWith("已保存到本应用") },
            healthResult = healthResult,
            healthMessage = healthMessage,
            healthFollowUp = healthFollowUp,
            deliveredNotifications = notificationMessage.startsWith("通知与撤回"),
            notificationCompleted = notificationCompleted,
            failureMessage = failureMessage,
            healthFailure = healthFailure,
            interactionFailure = interactionFailure,
        )
    }
}
