package xyz.orachen.health.panel

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class LegacyDiagnosticEvent(
    val level: String,
    val event: String,
    val details: Map<String, Any?> = emptyMap(),
)

internal object WatchDiagnosticLegacyMapper {
    fun map(module: String, raw: String): LegacyDiagnosticEvent {
        val prefix = raw.substringBefore(':')
        val rest = raw.substringAfter(':', "")
        return when (module) {
            "notification" -> mapNotification(prefix, rest)
            "reminder" -> mapReminder(prefix, rest, raw)
            "live" -> mapLive(prefix, rest)
            "sleep" -> mapSleep(prefix, rest)
            else -> LegacyDiagnosticEvent("INFO", "event")
        }
    }

    private fun mapNotification(prefix: String, rest: String): LegacyDiagnosticEvent =
        when (prefix) {
            "connected" -> LegacyDiagnosticEvent("INFO", "listener_connected")
            "post-ignored" -> LegacyDiagnosticEvent(
                "INFO",
                "notification_ignored",
                mapOf(
                    "code" to if (rest.startsWith("single-device-")) {
                        "single_device"
                    } else {
                        rest.substringBefore(':')
                    },
                ),
            )
            "post-queued" -> LegacyDiagnosticEvent("INFO", "notification_queued")
            "post-rejected" -> LegacyDiagnosticEvent("WARN", "notification_rejected")
            "remove-queued" -> LegacyDiagnosticEvent("INFO", "notification_removed")
            else -> LegacyDiagnosticEvent("INFO", "notification_event")
        }

    private fun mapReminder(
        prefix: String,
        rest: String,
        raw: String,
    ): LegacyDiagnosticEvent {
        val details = linkedMapOf<String, Any?>()
        when (prefix) {
            "queued", "disabled" -> {
                val kind = rest.substringBefore(':')
                if (kind in setOf("alarm", "timer", "calendar")) {
                    details["component"] = kind
                }
            }
            "handled" -> {
                val operation = rest.substringBefore(':')
                if (operation in setOf("dismiss", "snooze")) {
                    details["operation"] = operation
                }
            }
        }
        val eventPrefix = if (":" in raw) prefix else raw
        return LegacyDiagnosticEvent(
            level = if (prefix in setOf("unsupported-device", "action-unavailable")) {
                "WARN"
            } else {
                "INFO"
            },
            event = "reminder_${eventPrefix.replace('-', '_').replace('.', '_')}",
            details = details,
        )
    }

    private fun mapLive(prefix: String, rest: String): LegacyDiagnosticEvent {
        val details = linkedMapOf<String, Any?>()
        when (prefix) {
            "queued" -> {
                val operation = rest.substringAfterLast(':', "")
                if (
                    operation in setOf(
                        "close",
                        "create",
                        "update",
                        "create-external",
                        "update-external",
                        "close-external",
                        "alert",
                        "remind",
                        "alert-close",
                    )
                ) {
                    details["operation"] = operation
                }
            }
            "snapshot" -> rest.substringBefore(':').toLongOrNull()?.let {
                details["count"] = it
            }
            "expired", "delivered" -> {
                val operation = rest.substringAfterLast(':', "")
                if (operation in setOf("create", "update", "close")) {
                    details["operation"] = operation
                }
            }
        }
        return LegacyDiagnosticEvent("INFO", "live_${prefix.replace('-', '_')}", details)
    }

    private fun mapSleep(prefix: String, rest: String): LegacyDiagnosticEvent =
        LegacyDiagnosticEvent(
            level = if (rest.contains("failed") || rest.contains("no-")) "WARN" else "INFO",
            event = prefix.replace('-', '_'),
            details = mapOf("code" to rest.replace('-', '_')),
        )
}

internal object WatchDiagnosticLog {
    private const val IGNORED_NOTIFICATION_INTERVAL_MS = 10_000L
    private val storeLock = Any()
    private val legacyThrottleLock = Any()
    private val legacyLastAt = object : LinkedHashMap<String, Long>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > 64
    }

    @Volatile
    private var store: DiagnosticLogStore? = null

    fun attach(context: Context) {
        storeFor(context).prune()
    }

    fun info(
        context: Context,
        module: String,
        event: String,
        details: Map<String, Any?> = emptyMap(),
    ) = append(context, "INFO", module, event, details)

    fun warn(
        context: Context,
        module: String,
        event: String,
        details: Map<String, Any?> = emptyMap(),
    ) = append(context, "WARN", module, event, details)

    fun error(
        context: Context,
        module: String,
        event: String,
        error: Throwable? = null,
        details: Map<String, Any?> = emptyMap(),
    ) = storeFor(context).append(
        "ERROR",
        module,
        event,
        details,
        error?.javaClass?.simpleName,
    )

    fun legacy(context: Context, module: String, raw: String) {
        if (module !in setOf("notification", "reminder", "live", "sleep")) return
        val mapped = WatchDiagnosticLegacyMapper.map(module, raw)
        if (mapped.event == "notification_ignored") {
            val now = System.currentTimeMillis()
            val key = "$module|${mapped.event}|${mapped.details}"
            synchronized(legacyThrottleLock) {
                val previous = legacyLastAt[key]
                if (previous != null && now - previous < IGNORED_NOTIFICATION_INTERVAL_MS) return
                legacyLastAt[key] = now
            }
        }
        append(context, mapped.level, module, mapped.event, mapped.details)
    }

    fun summaryJson(context: Context): String {
        val summary = storeFor(context).summary()
        return JSONObject()
            .put("count", summary.count)
            .put("size_bytes", summary.sizeBytes)
            .put("max_bytes", DiagnosticLogStore.MAX_FILE_BYTES)
            .put("retention_days", DiagnosticLogStore.RETENTION_MS / (24L * 60L * 60L * 1_000L))
            .put("oldest_ms", summary.oldestTimestampMs ?: JSONObject.NULL)
            .put("newest_ms", summary.newestTimestampMs ?: JSONObject.NULL)
            .toString()
    }

    fun exportText(context: Context): String {
        val app = context.applicationContext
        val records = storeFor(app).exportRecords()
        val summary = storeFor(app).summary()
        val capabilities = WatchPlatformCapabilityDetector.read(app)
        val featurePreferences = WatchFeaturePreferences.read(app)
        val packageInfo = runCatching {
            val manager = app.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.getPackageInfo(
                    app.packageName,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                manager.getPackageInfo(app.packageName, 0)
            }
        }.getOrNull()
        val now = System.currentTimeMillis()
        val exportedAt = SimpleDateFormat(
            "yyyy-MM-dd HH:mm:ss Z",
            Locale.US,
        ).format(Date(now))
        val header = listOf(
            "Health Panel 手表诊断日志",
            "导出时间: $exportedAt",
            "应用版本: ${packageInfo?.versionName ?: "unknown"} (${packageInfo?.longVersionCode ?: 0})",
            "Android API: ${Build.VERSION.SDK_INT}",
            "系统能力: ColorOS=${capabilities.colorOs}, " +
                "live_window=${capabilities.liveWindow}, " +
                "device_space=${capabilities.deviceSpace}, " +
                "clock=${capabilities.clock}, calendar=${capabilities.calendar}",
            "手表绑定: ${if (WatchDevicePreferences.device(app) != null) "yes" else "no"}",
            "后台同步: ${if (featurePreferences.optBoolean("background_sync", false)) "on" else "off"}",
            "日志窗口: 最近 ${DiagnosticLogStore.RETENTION_MS / (24L * 60L * 60L * 1_000L)} 天，" +
                "本地与导出上限 ${DiagnosticLogStore.MAX_FILE_BYTES / (1024 * 1024)} MB",
            "当前记录: ${summary.count} 条，${summary.sizeBytes} 字节",
            "隐私处理: 仅字段白名单和状态代码；不包含通知标题或正文、应用列表、" +
                "账号、蓝牙地址、IP、路径、配对密钥或健康数值",
            "字段发生丢弃或替换时不会保留原始值",
        )
        return DiagnosticLogFormatter.render(header, records)
    }

    fun suggestedFileName(timestampMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            .format(Date(timestampMs))
        return "HealthPanel-watch-diagnostics-$stamp.txt"
    }

    private fun append(
        context: Context,
        level: String,
        module: String,
        event: String,
        details: Map<String, Any?>,
    ) = storeFor(context).append(level, module, event, details)

    private fun storeFor(context: Context): DiagnosticLogStore {
        store?.let { return it }
        synchronized(storeLock) {
            store?.let { return it }
            val directory = File(context.applicationContext.filesDir, "watch-diagnostics")
            return DiagnosticLogStore(directory).also { store = it }
        }
    }
}
