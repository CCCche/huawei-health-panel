package xyz.orachen.health.panel

import org.json.JSONObject
import xyz.orachen.health.panel.watch.WatchFitnessData
import xyz.orachen.health.panel.watch.WatchHealthHistory
import xyz.orachen.health.panel.watch.WatchHealthStream
import xyz.orachen.health.panel.watch.WatchPulseArrhythmiaSyncHint
import xyz.orachen.health.panel.watch.WatchWorkoutWindow
import xyz.orachen.health.panel.watch.WatchWorkoutBacklog
import java.io.File
import java.security.MessageDigest
import java.util.Locale

internal object WatchHealthImport {
    internal fun checkpointKey(address: String): String = MessageDigest.getInstance("SHA-256")
        .digest(address.uppercase(Locale.ROOT).toByteArray(Charsets.US_ASCII))
        .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }

    fun healthHistory(
        context: android.content.Context,
        address: String,
        lookbackMs: Long = WatchHealthHistory.DEFAULT_LOOKBACK_MS,
    ): WatchHealthHistory {
        val now = System.currentTimeMillis()
        val database = File(context.noBackupFilesDir, "panel.sqlite")
        if (!database.isFile) return WatchHealthHistory(now)
        val state = JSONObject(
            panelPython(context).callAttr("watch_health_sync_state", database.path, checkpointKey(address), now)
                .toString(),
        )
        val checks = state.optJSONObject("checks")
        val backlog = state.optJSONArray("workout_backlog")
        fun savedWorkouts(field: String): Set<WatchWorkoutWindow> {
            val saved = state.optJSONArray(field)
            return (0 until (saved?.length() ?: 0)).mapNotNull { index ->
                val pair = saved?.optJSONArray(index) ?: return@mapNotNull null
                val start = pair.optLong(0, 0L)
                val end = pair.optLong(1, 0L)
                if (start > 0 && end > start) WatchWorkoutWindow(start, end) else null
            }.toSet()
        }
        return WatchHealthHistory(
            nowMs = now,
            previous = WatchHealthStream.entries.mapNotNull { stream ->
                val timestamp = checks?.optLong(stream.key, 0L) ?: 0L
                if (timestamp > 0) stream to timestamp else null
            }.toMap(),
            savedGps = savedWorkouts("saved_gps"),
            savedWorkoutHeart = savedWorkouts("saved_workout_heart"),
            workoutBacklog = (0 until (backlog?.length() ?: 0)).mapNotNull { index ->
                val item = backlog?.optJSONObject(index) ?: return@mapNotNull null
                val start = item.optLong("start_ms", 0)
                val end = item.optLong("end_ms", 0)
                val number = item.optInt("number", -1)
                val count = item.optInt("page_count", 0)
                val page = item.optInt("next_page", 0)
                if (start <= 0 || end <= start || number !in 0..65535 || count !in 0..32 ||
                    page !in 0..count
                ) return@mapNotNull null
                WatchWorkoutBacklog(
                    WatchWorkoutWindow(start, end), number, count, page, item.optBoolean("needs_gps"),
                    item.optLong("retry_at_ms", 0), item.optInt("failures", 0).coerceIn(0, 8),
                )
            },
            lookbackMs = lookbackMs,
        )
    }

    fun pulseArrhythmiaSyncHint(
        context: android.content.Context,
        address: String,
    ): WatchPulseArrhythmiaSyncHint {
        val nowMs = System.currentTimeMillis()
        val database = File(context.noBackupFilesDir, "panel.sqlite")
        val fallbackFloor = (nowMs - 30L * 86_400_000L).coerceAtLeast(946_684_800_000L)
        return runCatching {
            val json = JSONObject(
                panelPython(context).callAttr(
                    "watch_pulse_arrhythmia_sync_hint",
                    database.path,
                    nowMs,
                    checkpointKey(address),
                ).toString(),
            )
            val lo = json.optLong("backfill_start_ms")
            val hi = json.optLong("backfill_end_ms")
            WatchPulseArrhythmiaSyncHint(
                mode = json.getString("mode"),
                confirmedSupport = json.optBoolean("confirmed_support"),
                backfill = if (lo > 0 && hi in lo until json.getLong("start_ms")) {
                    WatchPulseArrhythmiaSyncHint(
                        WatchPulseArrhythmiaSyncHint.HISTORY, fallbackFloor, lo, hi, confirmedSupport = true,
                    )
                } else null,
                floorMs = json.optLong("floor_ms", fallbackFloor),
                startMs = json.optLong("start_ms", fallbackFloor),
                endMs = json.optLong("end_ms", nowMs),
                windowEndMs = json.optLong("window_end_ms", json.getLong("end_ms")),
            )
        }.getOrElse {
            WatchPulseArrhythmiaSyncHint(
                mode = WatchPulseArrhythmiaSyncHint.DEFERRED,
                floorMs = fallbackFloor,
                startMs = nowMs,
                endMs = nowMs,
            )
        }
    }

    internal fun receivedRows(data: WatchFitnessData): Map<String, Int> {
        val rows = linkedMapOf(
            "activity" to data.samples.count { it.steps != null || it.calories != null || it.distanceM != null },
            "heart_rate" to data.samples.count { it.heartRate != null },
            "resting_hr" to data.samples.count { it.restingHeartRate != null },
            "spo2" to data.samples.count { it.oxygen != null },
            "exercise_intensity" to data.samples.count { it.exerciseIntensity != null },
            "stress" to data.stressSamples.size,
            "emotion_status" to data.emotionSamples.count { it.status != null },
            "emotion_valence" to data.emotionSamples.count { it.valence != null },
            "emotion_arousal" to data.emotionSamples.count { it.arousal != null },
            "sleep_segments" to data.sleepSegments.size,
            "sleep_nights" to data.trueSleepNights.size,
            "sleep_details" to data.trueSleepNights.count { it.details.isNotEmpty() },
            "workouts" to data.workouts.size,
            "workout_pace" to data.workouts.count { it.splits.isNotEmpty() },
            "workout_cadence" to data.workouts.count { it.cadences.isNotEmpty() },
            "glance_reports" to data.glanceReports.size,
            "glance_heart_rate" to data.glanceReports.count { "averageHeartRate" in it.fields },
            "glance_hrv" to data.glanceReports.count { "heartRateVariability" in it.fields },
            "glance_spo2" to data.glanceReports.count { "bloodOxygen" in it.fields },
            "glance_stress" to data.glanceReports.count { "pressure" in it.fields },
            "glance_blood_pressure" to data.glanceReports.count {
                "systolicPressure" in it.fields || "diastolicPressure" in it.fields
            },
            "glance_arrhythmia" to data.glanceReports.count { "arrhythmiaTotal" in it.fields },
            "glance_sleep_apnea" to data.glanceReports.count { "sleepApneaGrade" in it.fields },
            "glance_heart_extra" to data.glanceReports.count {
                "heartType" in it.fields || "heartResult" in it.fields
            },
            "ecg" to data.ecgRecords.size,
            "pulse" to data.pulseArrhythmiaRecords.size,
            "checkpoints" to data.historyCheckpoints.size,
        )
        for (sample in data.dictionarySamples) {
            val key = when (sample.metric) {
                "hrv" -> "hrv_rmssd"
                "moderate_high_min" -> "exercise_ring_minutes"
                else -> sample.metric
            }
            if (key in DiagnosticLogCodec.healthCounters) rows[key] = (rows[key] ?: 0) + 1
        }
        return rows.filterValues { it > 0 }
    }

    fun intoPanel(context: android.content.Context, address: String, data: WatchFitnessData): String {
        val received = receivedRows(data)
        WatchDiagnosticLog.info(context, "sync", "health_received", received.mapKeys { "${it.key}_rows" })
        if (data.isEmpty && data.historyCheckpoints.isEmpty()) {
            WatchDiagnosticLog.info(context, "sync", "health_import", mapOf("result" to "empty"))
            return "手表未返回可保存到本应用的基础健康记录。"
        }
        val database = File(context.noBackupFilesDir, "panel.sqlite")
        val payload = JSONObject(data.toPayloadJson())
        payload.put("watch_checkpoint_key", checkpointKey(address))
        if (data.historyCheckpoints.isNotEmpty()) {
            payload.put("watch_history_checks", JSONObject().apply {
                data.historyCheckpoints.forEach { (stream, until) -> put(stream.key, until) }
            })
        }
        WatchDevicePreferences.device(context)
            ?.name
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { payload.put("watch_device_name", it.take(80)) }
        val result = try {
            JSONObject(panelPython(context).callAttr(
                "import_watch_health",
                database.path,
                payload.toString(),
            ).toString())
        } catch (error: Exception) {
            WatchDiagnosticLog.error(context, "sync", "health_import", error, mapOf("result" to "failed"))
            throw error
        }
        val stored = result.optJSONObject("upserted")
        val details = mutableMapOf<String, Any>("result" to if (stored == null) "counts_unavailable" else "upserted")
        if (stored != null) {
            for (metric in DiagnosticLogCodec.healthCounters) {
                if (metric == "sleep_segments" || metric == "sleep_nights") continue
                val count = stored.optInt(metric)
                if (count > 0 || metric in received ||
                    (metric == "sleep_sessions" && ("sleep_segments" in received || "sleep_nights" in received))
                ) details["${metric}_rows"] = count
            }
        }
        WatchDiagnosticLog.info(context, "sync", "health_import", details)
        val counts = result.optJSONObject("counts")
        val parts = ArrayList<String>()
        if ((counts?.optInt("daily_summary", 0) ?: 0) > 0) {
            parts += "每日汇总 ${counts!!.optInt("daily_summary")} 天"
        }
        if (result.optInt("heart_samples", 0) > 0) {
            parts += "心率 ${result.optInt("heart_samples")} 条"
        }
        if (result.optInt("resting_samples") > 0) {
            parts += "静息心率 ${result.optInt("resting_samples")} 条"
        }
        if (result.optInt("ring_days") > 0) {
            parts += "中高强度活动 ${result.optInt("ring_days")} 天"
        }
        if (result.optInt("oxygen_samples", 0) > 0) {
            parts += "血氧 ${result.optInt("oxygen_samples")} 条"
        }
        if (result.optInt("activity_samples", 0) > 0) {
            parts += "活动分钟 ${result.optInt("activity_samples")} 条"
        }
        if (result.optInt("sleep_sessions", 0) > 0) {
            parts += "睡眠 ${result.optInt("sleep_sessions")} 次"
        }
        if (result.optInt("stress_samples", 0) > 0) {
            parts += "压力 ${result.optInt("stress_samples")} 条"
        }
        if (result.optInt("emotion_samples", 0) > 0) {
            parts += "情绪状态 ${result.optInt("emotion_samples")} 条"
        }
        if (result.optInt("hrv_samples", 0) > 0) {
            parts += "HRV ${result.optInt("hrv_samples")} 条"
        }
        if (result.optInt("wrist_temperature_samples", 0) > 0) {
            parts += "皮肤温度 ${result.optInt("wrist_temperature_samples")} 条"
        }
        if (result.optInt("body_temperature_samples", 0) > 0) {
            parts += "体温 ${result.optInt("body_temperature_samples")} 条"
        }
        if (result.optInt("altitude_samples", 0) > 0) {
            parts += "全天海拔 ${result.optInt("altitude_samples")} 条"
        }
        if (result.optInt("emotion_samples", 0) > 0) {
            parts += "情绪 ${result.optInt("emotion_samples")} 条"
        }
        if (result.optInt("osa_samples", 0) > 0) {
            parts += "呼吸暂停 ${result.optInt("osa_samples")} 条"
        }
        if (result.optInt("workouts", 0) > 0) {
            parts += "运动 ${result.optInt("workouts")} 次"
        }
        if (result.optInt("workout_heart_rate_samples", 0) > 0) {
            parts += "运动心率 ${result.optInt("workout_heart_rate_samples")} 条"
        }
        if (result.optInt("workout_gps_points", 0) > 0) {
            parts += "运动 GPS ${result.optInt("workout_gps_points")} 个点"
        }
        if (result.optInt("workout_cadence_samples", 0) > 0) {
            parts += "运动步频 ${result.optInt("workout_cadence_samples")} 组"
        }
        if (result.optInt("glance_reports", 0) > 0) {
            parts += "微体检报告 ${result.optInt("glance_reports")} 份"
        }
        if (result.optInt("ecg_records", 0) > 0) {
            parts += "心电图 ${result.optInt("ecg_records")} 条"
        }
        if (result.optInt("pulse_arrhythmia_records", 0) > 0) {
            parts += "脉搏波心律失常 ${result.optInt("pulse_arrhythmia_records")} 条"
        }
        val pulseCapability = result.optJSONObject("pulse_arrhythmia_capability")
        val pulseUnavailable = pulseCapability?.optString("state") in
            setOf("unsupported", "error")
        val range = when {
            result.isNull("date_min") || result.isNull("date_max") -> ""
            result.optString("date_min") == result.optString("date_max") ->
                "（${result.optString("date_min")}）"
            else -> "（${result.optString("date_min")} 至 ${result.optString("date_max")}）"
        }
        return if (parts.isEmpty()) {
            if (pulseUnavailable) {
                pulseCapability?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: "当前设备未提供可保存的脉搏波心律失常原始记录。"
            } else {
                "手表记录已检查，未发现可保存到本应用的基础健康记录。"
            }
        } else {
            "已保存到本应用：${parts.joinToString("、")}$range。" +
                if (pulseUnavailable) {
                    "\n" + (pulseCapability?.optString("message") ?: "")
                } else {
                    ""
                }
        }
    }
}
