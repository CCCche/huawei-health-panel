package xyz.orachen.health.panel

/**
 * Converts the session's human-readable stages into a stable, monotonic progress value.
 *
 * A connection does not know in advance which optional health streams a wearable supports, so
 * the percentage is a stage-weighted progress rather than a byte-complete estimate. It only
 * reaches 100% after the connection and sync have both succeeded.
 */
internal object WatchConnectProgress {
    const val PERMISSION = 5
    const val CHOOSE = 10
    const val PREPARING = 16
    const val CONNECTING = 22
    const val RUNNING_MAX = 96

    private val fractionPattern = Regex("""(\d+)\s*/\s*(\d+)""")
    private val percentPattern = Regex("""(\d+(?:\.\d+)?)\s*%""")

    fun forStage(stage: String, previous: Int = CONNECTING): Int {
        val text = stage.trim()
        val prior = previous.coerceIn(CONNECTING, RUNNING_MAX)
        if (text.isEmpty()) return prior

        val fraction = fractionPattern.findAll(text).lastOrNull()?.let { match ->
            val numerator = match.groupValues[1].toDoubleOrNull() ?: return@let null
            val denominator = match.groupValues[2].toDoubleOrNull() ?: return@let null
            if (denominator > 0.0) (numerator / denominator).coerceIn(0.0, 1.0) else null
        }
        val transferPercent = percentPattern.find(text)?.groupValues?.getOrNull(1)
            ?.toDoubleOrNull()
            ?.div(100.0)
            ?.coerceIn(0.0, 1.0)

        val target = when {
            text.contains("经典蓝牙已连接") -> 27
            text.contains("通信参数") -> 29
            text.contains("等待设备确认配对") || text.contains("新的配对") ->
                inRange(32, 37, fraction)
            text.contains("绑定") -> 39
            text.contains("认证方式") || text.contains("协商认证") -> 42
            text.contains("已完成设备认证") -> 45
            text.contains("连接状态") ||
                text.contains("设备版本") ||
                text.contains("设备时间") -> 48
            text.contains("健康服务能力") ||
                text.contains("扩展能力") ||
                text.contains("服务能力") ||
                text.contains("设置能力") ||
                text.contains("账号") -> 51
            text.contains("读取设备电量") || text.contains("设备电量") -> 54
            text.contains("步数、心率与血氧") ||
                text.contains("步数分页") ||
                text.contains("历史活动补读") ||
                text.contains("活动补读") -> inRange(56, 61, fraction)
            text.contains("基础睡眠") || text.contains("睡眠分页") ->
                inRange(62, 66, fraction)
            text.contains("当日活动") -> 67
            text.contains("压力") -> inRange(68, 69, transferPercent)
            text.contains("运动摘要") || text.contains("运动记录") ||
                text.contains("运动 GPS") || text.contains("GPS") ->
                inRange(69, 74, fraction ?: transferPercent)
            text.contains("真睡眠") -> inRange(75, 76, transferPercent)
            text.contains("HRV") -> inRange(77, 78, transferPercent)
            text.contains("体征字典") ||
                text.contains("紧凑体征") ||
                text.contains("腕温") ||
                text.contains("体温") ||
                text.contains("情绪") -> inRange(79, 83, transferPercent ?: fraction)
            text.contains("微体检") || text.contains("sequence_data") -> 84
            text.contains("心电图") -> inRange(85, 87, transferPercent)
            text.contains("强度") ||
                text.contains("活动目标") ||
                text.contains("活动圆环") -> 87
            text.contains("脉搏波") ->
                inRange(88, 92, transferPercent ?: fraction)
            text.contains("通知") -> 93
            text.contains("天气") -> 94
            text.contains("解析") ||
                text.contains("导入") ||
                text.contains("写入") ||
                text.contains("保存") -> 95
            else -> null
        }
        return maxOf(prior, target ?: prior).coerceAtMost(RUNNING_MAX)
    }

    private fun inRange(start: Int, end: Int, ratio: Double?): Int {
        val bounded = (ratio ?: 0.0).coerceIn(0.0, 1.0)
        return (start + (end - start) * bounded).toInt().coerceIn(start, end)
    }
}
