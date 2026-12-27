package xyz.orachen.health.panel.watch

import java.io.ByteArrayOutputStream

/**
 * Service-level command flags returned by the watch for the health data families HP can import.
 *
 * The request describes only the services and commands HP asks about. A true flag means the watch
 * declares that command; it does not by itself prove a particular record format or schema.
 */
internal object WatchHealthCapabilities {
    private data class Profile(
        val service: Int,
        val label: String,
        val commands: ByteArray,
    )

    private val fitness = Profile(
        0x07,
        "基础健康",
        byteArrayOf(
            0x01, 0x03, 0x05, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x10,
            0x13, 0x16, 0x15, 0x17, 0x18, 0x1b, 0x1c, 0x1d, 0x1e, 0x21, 0x22, 0x23,
            0x24, 0x25, 0x28, 0x29, 0x06, 0x1f, (0x2a).toByte(), 0x20,
        ),
    )
    private val workout = Profile(
        0x17,
        "运动记录",
        byteArrayOf(0x01, 0x04, 0x06, 0x07, 0x0b, 0x0c, 0x10, 0x12, 0x15, 0x17),
    )
    private val stress = Profile(
        0x20,
        "压力",
        byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x09, 0x0a),
    )
    private val breathing = Profile(0x2d, "睡眠呼吸", byteArrayOf(0x01))
    private val dictionary = Profile(0x34, "体征字典", byteArrayOf(0x01))
    private val profiles = listOf(fitness, workout, stress, breathing, dictionary)

    fun query(): WatchFields {
        val nested = ByteArrayOutputStream()
        for (profile in profiles) {
            record(nested, 0x02, byteArrayOf(profile.service.toByte()))
            record(nested, 0x03, profile.commands)
        }
        return WatchFields().put(0x81, nested.toByteArray())
    }

    fun parse(response: WatchFields): Report? {
        if (response.has(127) || !response.has(0x81)) return null
        val flags = LinkedHashMap<Int, ByteArray>()
        var service = -1
        for (record in WatchWire.records(response.requireBytes(0x81))) {
            when (record.tag) {
                0x02 -> {
                    if (record.value.size != 1) return null
                    service = record.value[0].toInt() and 0xff
                }
                0x04 -> {
                    val profile = profiles.firstOrNull { it.service == service } ?: return null
                    if (flags.containsKey(service) ||
                        record.value.size != profile.commands.size ||
                        record.value.any { it.toInt() and 0xff !in 0..1 }
                    ) {
                        return null
                    }
                    flags[service] = record.value.copyOf()
                }
                else -> return null
            }
        }
        return if (flags.isEmpty()) null else Report(flags)
    }

    private fun record(output: ByteArrayOutputStream, tag: Int, value: ByteArray) {
        output.write(tag)
        val length = value.size
        if (length >= 16384) output.write(0x80 or (length ushr 14))
        if (length >= 128) output.write(0x80 or ((length ushr 7) and 0x7f))
        output.write(length and 0x7f)
        output.write(value)
    }

    class Report internal constructor(raw: Map<Int, ByteArray>) {
        private val flags = raw.mapValues { it.value.copyOf() }

        fun supports(service: Int, command: Int): Boolean {
            val profile = profiles.firstOrNull { it.service == service } ?: return false
            val values = flags[service] ?: return false
            val index = profile.commands.indexOfFirst { it.toInt() and 0xff == command }
            return index >= 0 && values[index].toInt() == 1
        }

        private fun fitnessPages(): Boolean =
            supports(0x07, 0x0a) &&
                supports(0x07, 0x0b) &&
                supports(0x07, 0x0c) &&
                supports(0x07, 0x0d)

        private fun totals(): Boolean = supports(0x07, 0x03)

        private fun trueSleep(): Boolean = supports(0x07, 0x16)

        private fun automaticHeartAndOxygen(): Boolean =
            supports(0x07, 0x17) || supports(0x07, 0x24)

        private fun workouts(): Boolean = supports(0x17, 0x01)

        private fun automaticStress(): Boolean = supports(0x20, 0x09)

        private fun sleepBreathing(): Boolean = supports(0x2d, 0x01)

        private fun continuousSkinTemperature(): Boolean = supports(0x07, 0x2a)

        fun supportedSummary(): String {
            val parts = ArrayList<String>()
            if (fitnessPages()) parts += "步数/基础睡眠"
            if (totals()) parts += "当日活动汇总"
            if (trueSleep()) parts += "真睡眠"
            if (automaticHeartAndOxygen()) parts += "自动心率/血氧"
            if (supports(7, 0x23)) parts += "静息心率"
            if (supports(7, 0x1f) && supports(7, 0x20)) parts += "中高强度活动"
            if (workouts()) parts += "运动记录"
            if (automaticStress()) parts += "自动压力"
            if (sleepBreathing()) parts += "睡眠呼吸"
            if (continuousSkinTemperature()) parts += "连续腕温采集"
            if (supports(0x34, 0x01)) parts += "体征字典（HRV/腕温）"
            return if (parts.isEmpty()) "未声明此版本已识别的健康服务"
            else parts.joinToString("、")
        }
    }
}
