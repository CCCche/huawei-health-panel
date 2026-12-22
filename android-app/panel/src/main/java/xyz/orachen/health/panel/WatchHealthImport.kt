package xyz.orachen.health.panel

import org.json.JSONObject
import xyz.orachen.health.panel.watch.WatchFitnessData
import xyz.orachen.health.panel.watch.WatchPulseArrhythmiaSyncHint
import java.io.File

internal object WatchHealthImport {
    fun latestEcgEndMs(context: android.content.Context): Long {
        val database = File(context.noBackupFilesDir, "panel.sqlite")
        if (!database.isFile) return 0L
        return panelPython(context).callAttr(
            "latest_watch_ecg_end_ms",
            database.path,
        ).toLong()
    }

    fun pulseArrhythmiaSyncHint(
        context: android.content.Context,
    ): WatchPulseArrhythmiaSyncHint {
        val nowMs = System.currentTimeMillis()
        val database = File(context.noBackupFilesDir, "panel.sqlite")
        val fallbackFloor = (nowMs - 30L * 86_400_000L).coerceAtLeast(946_684_800_000L)
        if (!database.isFile) {
            return WatchPulseArrhythmiaSyncHint(
                mode = WatchPulseArrhythmiaSyncHint.HISTORY,
                floorMs = fallbackFloor,
                startMs = fallbackFloor,
                endMs = nowMs,
            )
        }
        return runCatching {
            val json = JSONObject(
                panelPython(context).callAttr(
                    "watch_pulse_arrhythmia_sync_hint",
                    database.path,
                    nowMs,
                ).toString(),
            )
            WatchPulseArrhythmiaSyncHint(
                mode = json.optString("mode", WatchPulseArrhythmiaSyncHint.HISTORY),
                floorMs = json.optLong("floor_ms", fallbackFloor),
                startMs = json.optLong("start_ms", fallbackFloor),
                endMs = json.optLong("end_ms", nowMs),
            )
        }.getOrElse {
            WatchPulseArrhythmiaSyncHint(
                mode = WatchPulseArrhythmiaSyncHint.HISTORY,
                floorMs = fallbackFloor,
                startMs = fallbackFloor,
                endMs = nowMs,
            )
        }
    }

    fun intoPanel(context: android.content.Context, data: WatchFitnessData): String {
        if (data.isEmpty) return "手表未返回可保存到本应用的基础健康记录。"
        val database = File(context.noBackupFilesDir, "panel.sqlite")
        val payload = JSONObject(data.toPayloadJson())
        WatchDevicePreferences.device(context)
            ?.name
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { payload.put("watch_device_name", it.take(80)) }
        val raw = panelPython(context).callAttr(
            "import_watch_health",
            database.path,
            payload.toString(),
        ).toString()
        val result = JSONObject(raw)
        val counts = result.optJSONObject("counts")
        val parts = ArrayList<String>()
        if ((counts?.optInt("daily_summary", 0) ?: 0) > 0) {
            parts += "每日汇总 ${counts!!.optInt("daily_summary")} 天"
        }
        if (result.optInt("heart_samples", 0) > 0) {
            parts += "心率 ${result.optInt("heart_samples")} 条"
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
        if (result.optInt("hrv_samples", 0) > 0) {
            parts += "HRV ${result.optInt("hrv_samples")} 条"
        }
        if (result.optInt("wrist_temperature_samples", 0) > 0) {
            parts += "皮肤温度 ${result.optInt("wrist_temperature_samples")} 条"
        }
        if (result.optInt("body_temperature_samples", 0) > 0) {
            parts += "推测体温 ${result.optInt("body_temperature_samples")} 条"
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
