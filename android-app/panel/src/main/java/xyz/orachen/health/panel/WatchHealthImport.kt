package xyz.orachen.health.panel

import org.json.JSONObject
import xyz.orachen.health.panel.watch.WatchFitnessData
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

    fun intoPanel(context: android.content.Context, data: WatchFitnessData): String {
        if (data.isEmpty) return "手表未返回可保存到本应用的基础健康记录。"
        val database = File(context.noBackupFilesDir, "panel.sqlite")
        val raw = panelPython(context).callAttr(
            "import_watch_health",
            database.path,
            data.toPayloadJson(),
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
            parts += "腕温 ${result.optInt("wrist_temperature_samples")} 条"
        }
        if (result.optInt("body_temperature_samples", 0) > 0) {
            parts += "体温 ${result.optInt("body_temperature_samples")} 条"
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
        val range = when {
            result.isNull("date_min") || result.isNull("date_max") -> ""
            result.optString("date_min") == result.optString("date_max") ->
                "（${result.optString("date_min")}）"
            else -> "（${result.optString("date_min")} 至 ${result.optString("date_max")}）"
        }
        return if (parts.isEmpty()) {
            "手表记录已检查，未发现可保存到本应用的基础健康记录。"
        } else {
            "已保存到本应用：${parts.joinToString("、")}$range。"
        }
    }
}
