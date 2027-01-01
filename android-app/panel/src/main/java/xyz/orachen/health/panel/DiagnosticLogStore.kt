package xyz.orachen.health.panel

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class DiagnosticRecord(
    val timestampMs: Long,
    val level: String,
    val module: String,
    val event: String,
    val errorType: String? = null,
    val details: Map<String, Any> = emptyMap(),
)

internal data class DiagnosticLogSummary(
    val count: Int,
    val sizeBytes: Long,
    val oldestTimestampMs: Long?,
    val newestTimestampMs: Long?,
)

/**
 * A strict allowlist codec shared by local persistence and final export.
 *
 * No caller-provided message, notification title, package name, address or arbitrary path can
 * cross this boundary. Values are either booleans, bounded integers or short identifier codes.
 */
internal object DiagnosticLogCodec {
    private val identifier = Regex("^[A-Za-z0-9_-]{1,48}$")
    private val className = Regex("^[A-Za-z_$][A-Za-z0-9_$]{0,63}$")
    private val levels = setOf("INFO", "WARN", "ERROR")
    private val booleanKeys = setOf(
        "success",
        "enabled",
        "rebind",
        "root_fallback",
        "background",
        "health_pull",
        "history_pending",
        "notifications",
        "reminders",
        "live_window",
        "device_space",
        "wifi_sync",
        "sleep_link",
        "music_control",
        "battery_alerts",
        "watch_linked",
    )
    // Only per-stream row counts are exportable, never measurements or timestamps.
    val healthCounters = setOf(
        "activity", "heart_rate", "resting_hr", "spo2", "stress", "hrv_rmssd",
        "emotion_status", "emotion_valence", "emotion_arousal", "exercise_intensity",
        "exercise_ring_minutes", "skin_temperature", "body_temperature", "altitude",
        "osa_level", "daily_summary", "sleep_segments", "sleep_nights", "sleep_sessions",
        "exercise_goal_min", "active_goal_hours", "ring_active_hours", "calorie_goal_mcal", "step_goal",
        "workouts", "ecg", "pulse", "checkpoints", "osa_backfilled", "sleep_details",
        "workout_pace", "workout_cadence", "glance_reports", "glance_heart_rate",
        "glance_hrv", "glance_spo2", "glance_stress", "glance_blood_pressure",
        "glance_arrhythmia", "glance_sleep_apnea", "glance_heart_extra",
        "skin_temperature_baseline",
    )
    private val rowKeys = healthCounters.mapTo(mutableSetOf()) { "${it}_rows" }
    private val nonNegativeKeys = setOf(
        "duration_ms",
        "bytes_sent",
        "bytes_received",
    )
    private val numberKeys = setOf(
        "count",
        "protocol_version",
        "device_type",
        "android_api",
        "retry_count",
        "battery_bucket",
    )
    private val codeKeys = setOf(
        "stage",
        "code",
        "result",
        "reminder_result",
        "health_result",
        "connection_result",
        "interaction_result",
        "operation",
        "transport",
        "component",
        "phase",
        "feature",
    )
    private val allowedDetailKeys =
        booleanKeys + numberKeys + nonNegativeKeys + codeKeys + rowKeys + setOf("battery_percent", "device_code")
    private val fileInitEvents = setOf("sync_stage_failed", "file_init_result")
    private val fileOutcomeOnlyFeatures = setOf("stress", "true_sleep", "rri")

    fun sanitize(
        timestampMs: Long,
        level: String,
        module: String,
        event: String,
        details: Map<String, Any?> = emptyMap(),
        errorType: String? = null,
    ): DiagnosticRecord {
        val cleanDetails = linkedMapOf<String, Any>()
        val fileInit = module == "sync" && event in fileInitEvents && details["stage"] == "file_init"
        for (key in allowedDetailKeys.sorted()) {
            if (key == "device_code" && (!fileInit || (details["feature"] as? String) in fileOutcomeOnlyFeatures)) continue
            val value = details[key]?.let { sanitizeValue(key, it) } ?: continue
            cleanDetails[key] = value
        }
        return DiagnosticRecord(
            timestampMs = timestampMs.coerceAtLeast(0L),
            level = level.uppercase(Locale.US).takeIf { it in levels } ?: "INFO",
            module = sanitizeIdentifier(module) ?: "invalid_module",
            event = sanitizeIdentifier(event) ?: "invalid_event",
            errorType = errorType?.takeIf(className::matches),
            details = cleanDetails,
        )
    }

    fun encode(record: DiagnosticRecord): String {
        val clean = sanitize(
            record.timestampMs,
            record.level,
            record.module,
            record.event,
            record.details,
            record.errorType,
        )
        val json = JSONObject()
            .put("timestamp_ms", clean.timestampMs)
            .put("level", clean.level)
            .put("module", clean.module)
            .put("event", clean.event)
        clean.errorType?.let { json.put("error_type", it) }
        if (clean.details.isNotEmpty()) {
            val values = JSONObject()
            for ((key, value) in clean.details) values.put(key, value)
            json.put("details", values)
        }
        return json.toString()
    }

    fun decode(raw: String): DiagnosticRecord? {
        if (raw.isBlank() || raw.toByteArray(Charsets.UTF_8).size > 2_048) return null
        return runCatching {
            val json = JSONObject(raw)
            val details = json.optJSONObject("details")
            val values = linkedMapOf<String, Any?>()
            if (details != null) {
                val iterator = details.keys()
                while (iterator.hasNext()) {
                    val key = iterator.next()
                    if (key in allowedDetailKeys) values[key] = details.opt(key)
                }
            }
            sanitize(
                timestampMs = json.optLong("timestamp_ms", 0L),
                level = json.optString("level", "INFO"),
                module = json.optString("module", "invalid_module"),
                event = json.optString("event", "invalid_event"),
                details = values,
                errorType = json.optString("error_type").takeIf { it.isNotBlank() },
            )
        }.getOrNull()
    }

    private fun sanitizeIdentifier(value: String): String? =
        value.trim().takeIf(identifier::matches)

    private fun sanitizeValue(key: String, value: Any?): Any? = when {
        key in booleanKeys && value is Boolean -> value
        key in rowKeys && value is Number -> value.toLong().takeIf { it in 0L..1_000_000L }
        key == "battery_percent" && value is Number ->
            value.toLong().takeIf { it in 0L..100L }
        key == "device_code" && (value is Int || value is Long) ->
            (value as Number).toLong().takeIf { it in 0L..Int.MAX_VALUE.toLong() }
        key in nonNegativeKeys && value is Number ->
            value.toLong().takeIf { it in 0L..9_000_000_000_000_000L }
        key in numberKeys && value is Number -> value.toLong()
            .takeIf { it in -9_000_000_000_000_000L..9_000_000_000_000_000L }
        key in codeKeys && value is String -> sanitizeIdentifier(value)
        else -> null
    }
}

/** Size- and age-bounded JSON-lines storage with atomic compaction. */
internal class DiagnosticLogStore(
    directory: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxBytes: Int = MAX_FILE_BYTES,
    private val retentionMs: Long = RETENTION_MS,
) {
    private val directory = directory
    private val file = File(directory, "watch-diagnostics.jsonl")
    private val temporary = File(directory, "watch-diagnostics.jsonl.tmp")
    private var lastCompactAtMs = 0L

    @Synchronized
    fun append(
        level: String,
        module: String,
        event: String,
        details: Map<String, Any?> = emptyMap(),
        errorType: String? = null,
    ) {
        val now = clock()
        val record = DiagnosticLogCodec.sanitize(
            now,
            level,
            module,
            event,
            details,
            errorType,
        )
        val line = DiagnosticLogCodec.encode(record) + "\n"
        val lineBytes = line.toByteArray(Charsets.UTF_8).size
        if (lineBytes > MAX_LINE_BYTES) return
        ensureDirectory()
        val cutoff = now - retentionMs
        val firstTimestamp = firstTimestamp()
        val needsCompact =
            lastCompactAtMs <= 0L ||
                now < lastCompactAtMs ||
                file.length() + lineBytes > maxBytes ||
                now - lastCompactAtMs >= COMPACT_INTERVAL_MS ||
                (firstTimestamp != null && firstTimestamp < cutoff)
        if (needsCompact) {
            compactLocked(now, maxOf(lineBytes + 1, maxBytes / 256))
        }
        if (file.length() + lineBytes <= maxBytes) {
            FileOutputStream(file, true).use { output ->
                output.write(line.toByteArray(Charsets.UTF_8))
            }
        }
    }

    @Synchronized
    fun prune(): DiagnosticLogSummary {
        val now = clock()
        ensureDirectory()
        compactLocked(now, maxBytes / 256)
        return summaryLocked(file)
    }

    @Synchronized
    fun exportRecords(): List<DiagnosticRecord> {
        val now = clock()
        ensureDirectory()
        compactLocked(now, maxBytes / 256)
        return readValidRecords(file, now)
    }

    @Synchronized
    fun summary(): DiagnosticLogSummary {
        val now = clock()
        ensureDirectory()
        return summaryLocked(file, now)
    }

    private fun ensureDirectory() {
        if (!directory.exists()) directory.mkdirs()
    }

    private fun firstTimestamp(): Long? {
        if (!file.isFile) return null
        return runCatching {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                repeat(16) {
                    val line = reader.readLine() ?: return@use null
                    val parsed = DiagnosticLogCodec.decode(line)
                    if (parsed != null) return@use parsed.timestampMs
                }
                null
            }
        }.getOrNull()
    }

    private fun compactLocked(now: Long, reserveBytes: Int) {
        val cutoff = now - retentionMs
        val futureLimit = now + MAX_FUTURE_SKEW_MS
        val budget = (maxBytes - reserveBytes.coerceAtLeast(0)).coerceAtLeast(0)
        val records = if (file.isFile) {
            readValidRecords(file, now).filter {
                it.timestampMs >= cutoff && it.timestampMs <= futureLimit
            }.sortedBy { it.timestampMs }
        } else {
            emptyList()
        }
        val keptLines = ArrayDeque<Pair<String, Int>>()
        var totalBytes = 0
        for (record in records) {
            val line = DiagnosticLogCodec.encode(record) + "\n"
            val bytes = line.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_LINE_BYTES || bytes > budget) continue
            while (keptLines.isNotEmpty() && totalBytes + bytes > budget) {
                totalBytes -= keptLines.removeFirst().second
            }
            keptLines.addLast(line to bytes)
            totalBytes += bytes
        }
        writeLinesLocked(keptLines)
        lastCompactAtMs = now
    }

    private fun readValidRecords(file: File, now: Long): List<DiagnosticRecord> {
        if (!file.isFile) return emptyList()
        val oldestAllowed = now - retentionMs
        val newestAllowed = now + MAX_FUTURE_SKEW_MS
        return runCatching {
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.mapNotNull(DiagnosticLogCodec::decode)
                    .filter { it.timestampMs in oldestAllowed..newestAllowed }
                    .toList()
            }
        }.getOrDefault(emptyList())
    }

    private fun writeLinesLocked(lines: Collection<Pair<String, Int>>) {
        val bytes = buildString {
            for ((line, _) in lines) append(line)
        }.toByteArray(Charsets.UTF_8)
        Files.write(temporary.toPath(), bytes)
        try {
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
        if (temporary.exists()) temporary.delete()
    }

    private fun summaryLocked(file: File, now: Long = clock()): DiagnosticLogSummary {
        val records = readValidRecords(file, now)
        return DiagnosticLogSummary(
            count = records.size,
            sizeBytes = if (file.isFile) file.length() else 0L,
            oldestTimestampMs = records.minOfOrNull { it.timestampMs },
            newestTimestampMs = records.maxOfOrNull { it.timestampMs },
        )
    }

    companion object {
        const val MAX_FILE_BYTES = 2 * 1024 * 1024
        const val RETENTION_MS = 7L * 24L * 60L * 60L * 1_000L
        const val MAX_LINE_BYTES = 2_048
        private const val COMPACT_INTERVAL_MS = 60L * 60L * 1_000L
        private const val MAX_FUTURE_SKEW_MS = 24L * 60L * 60L * 1_000L
    }
}

internal object DiagnosticLogFormatter {
    fun render(
        headerLines: List<String>,
        records: List<DiagnosticRecord>,
        timeZone: TimeZone = TimeZone.getDefault(),
        maxBytes: Int = DiagnosticLogStore.MAX_FILE_BYTES,
    ): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).apply {
            this.timeZone = timeZone
        }
        val prefix = buildString {
            for (line in headerLines) append("# ").append(line).append('\n')
            append("# --- 事件 ---\n")
        }
        val lines = records.map { record ->
            buildString {
                append(stamp.format(Date(record.timestampMs)))
                append(' ').append(record.level)
                append(" [").append(record.module).append("] ")
                append(record.event)
                record.errorType?.let { append(" error_type=").append(it) }
                for ((key, value) in record.details.toSortedMap()) {
                    append(' ').append(key).append('=').append(value)
                }
                append('\n')
            }
        }
        val budget = maxBytes - prefix.toByteArray(Charsets.UTF_8).size
        val chosen = ArrayDeque<String>()
        var used = 0
        for (line in lines.asReversed()) {
            val bytes = line.toByteArray(Charsets.UTF_8).size
            if (used + bytes > budget) break
            chosen.addFirst(line)
            used += bytes
        }
        return prefix + chosen.joinToString(separator = "")
    }
}
