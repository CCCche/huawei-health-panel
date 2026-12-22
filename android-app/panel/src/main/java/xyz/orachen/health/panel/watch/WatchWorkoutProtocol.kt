package xyz.orachen.health.panel.watch

import java.nio.ByteBuffer

internal data class WatchWorkoutSummary(
    val startMs: Long,
    val endMs: Long,
    val sportTypeId: Int,
    val durationSeconds: Long,
    val distanceM: Long,
    val caloriesKcal: Long,
    val steps: Int,
    val heartRates: List<WatchWorkoutHeartRate> = emptyList(),
    val gpsPoints: List<WatchWorkoutGpsPoint> = emptyList(),
    val heartRatesComplete: Boolean = false,
)

internal data class WatchWorkoutHeartRate(
    val startMs: Long,
    val bpm: Int,
)

internal object WatchWorkoutProtocol {
    const val SERVICE = 0x17
    const val COUNT = 0x07
    const val TOTALS = 0x08
    const val DATA = 0x0A
    const val MAX_SAMPLES_PER_WORKOUT = 4096
    const val MAX_DATA_PAGES = 32

    data class WorkoutId(
        val number: Int,
        val dataCount: Int,
        val paceCount: Int = 0,
        val hasTrajectory: Boolean = false,
    )

    fun countRequest(startSeconds: Int, endSeconds: Int): WatchFields {
        val range = WatchFields()
            .integer(3, startSeconds)
            .integer(4, endSeconds)
        return WatchFields().put(0x81, range.encode())
    }

    fun totalsRequest(number: Int): WatchFields =
        WatchFields().put(
            0x81,
            WatchFields().put(
                2,
                ByteBuffer.allocate(2).putShort((number and 0xffff).toShort()).array(),
            ).encode(),
        )

    fun dataRequest(number: Int, page: Int): WatchFields =
        WatchFields().put(
            0x81,
            WatchFields()
                .put(
                    2,
                    ByteBuffer.allocate(2).putShort((number and 0xffff).toShort()).array(),
                )
                .put(
                    3,
                    ByteBuffer.allocate(2).putShort((page and 0xffff).toShort()).array(),
                )
                .put(7)
                .encode(),
        )

    fun count(response: WatchFields): List<WorkoutId> {
        if (response.has(127)) throw WatchProtocolException("运动记录列表未确认")
        val result = ArrayList<WorkoutId>()
        for (record in WatchWire.records(response.requireBytes(0x81))) {
            if (record.tag != 0x85) continue
            val item = WatchFields.parse(record.value)
            val number = item.unsigned(6, -1)
            val dataCount = item.unsigned(7, -1)
            if (number > 0 && dataCount >= 0) {
                result += WorkoutId(
                    number = number,
                    dataCount = dataCount,
                    paceCount = item.unsigned(8, 0),
                    hasTrajectory = item.unsigned(0x0e, 0) == 1,
                )
            }
        }
        return result
    }

    fun totals(response: WatchFields, expectedNumber: Int): WatchWorkoutSummary {
        if (response.has(127)) throw WatchProtocolException("运动摘要未确认")
        val fields = LinkedHashMap<Int, ByteArray>()
        for (record in WatchWire.records(response.requireBytes(0x81))) {
            fields.putIfAbsent(record.tag, record.value)
        }
        val number = unsigned(fields, 2, -1)
        if (number != expectedNumber) throw WatchProtocolException("运动摘要编号不匹配")
        val startSeconds = signed(fields, 4, -1)
        val endSeconds = signed(fields, 5, -1)
        if (number <= 0 || startSeconds <= 0 || endSeconds <= startSeconds) {
            throw WatchProtocolException("运动摘要时间无效")
        }
        val start = startSeconds.toLong() * 1000L
        val end = endSeconds.toLong() * 1000L
        if (end - start > 2L * 86400_000L) throw WatchProtocolException("运动摘要时长异常")
        val elapsedSeconds = (end - start) / 1000L
        var duration = signed(fields, 0x12, 0).toLong()
        if (duration <= 0) duration = signed(fields, 9, 0).toLong()
        if (duration <= 0 || duration > elapsedSeconds) duration = elapsedSeconds
        val distance = maxOf(0, signed(fields, 7, 0)).toLong()
        val calories = maxOf(0, signed(fields, 6, 0)).toLong()
        val steps = maxOf(0, signed(fields, 8, 0)).coerceAtMost(200000)
        val rawType = unsigned(fields, 0x14, 255)
        return WatchWorkoutSummary(
            startMs = start,
            endMs = end,
            sportTypeId = sourceType(rawType),
            durationSeconds = duration,
            distanceM = distance,
            caloriesKcal = calories,
            steps = steps,
        )
    }

    fun heartRatePage(
        response: WatchFields,
        expectedNumber: Int,
        expectedPage: Int,
        summary: WatchWorkoutSummary,
    ): List<WatchWorkoutHeartRate> {
        if (response.has(127)) throw WatchProtocolException("运动心率回包未确认")
        val fields = WatchFields.parse(response.requireBytes(0x81))
        if (
            fields.unsigned(2, -1) != expectedNumber ||
            fields.unsigned(3, -1) != expectedPage
        ) {
            throw WatchProtocolException("运动明细编号不匹配")
        }
        val header = fields.requireBytes(4)
        if (header.size != 14 || !fields.has(5)) {
            throw WatchProtocolException("运动明细表头异常")
        }
        val data = fields.bytesOrEmpty(5)
        val input = ByteBuffer.wrap(header)
        val workout = input.short.toInt() and 0xffff
        val page = input.short.toInt() and 0xffff
        if (workout != expectedNumber || page != expectedPage) {
            throw WatchProtocolException("运动明细表头编号不匹配")
        }
        val firstSeconds = Integer.toUnsignedLong(input.int)
        val intervalSeconds = input.get().toInt() and 0xff
        val count = input.short.toInt() and 0xffff
        val width = input.get().toInt() and 0xff
        val columns = input.short.toInt() and 0xffff
        if (count == 0) {
            if (data.isNotEmpty()) throw WatchProtocolException("空运动明细长度异常")
            return emptyList()
        }
        if (
            firstSeconds <= 0 ||
            intervalSeconds <= 0 ||
            width <= 0 ||
            count > MAX_SAMPLES_PER_WORKOUT ||
            data.size != width * count
        ) {
            throw WatchProtocolException("运动明细长度或采样间隔异常")
        }
        if (columns and 1 == 0) return emptyList()
        val result = ArrayList<WatchWorkoutHeartRate>(count)
        for (index in 0 until count) {
            val timeMs = (firstSeconds + index.toLong() * intervalSeconds) * 1000L
            val bpm = data[index * width].toInt() and 0xff
            if (timeMs !in summary.startMs..summary.endMs || bpm !in 1..250) continue
            result += WatchWorkoutHeartRate(timeMs, bpm)
        }
        return result
    }

    private fun sourceType(raw: Int): Int = when (raw and 0xff) {
        1 -> 258
        2 -> 257
        3 -> 259
        4 -> 260
        5 -> 264
        6 -> 262
        7 -> 265
        8 -> 266
        11 -> 280
        13 -> 281
        14 -> 282
        21 -> 283
        128 -> 128
        129 -> 129
        130 -> 130
        132 -> 271
        133 -> 133
        134 -> 273
        135 -> 274
        137 -> 137
        138 -> 138
        140 -> 140
        141 -> 141
        255 -> 279
        else -> if (raw < 0 || raw > 100000) 279 else raw
    }

    private fun signed(fields: Map<Int, ByteArray>, tag: Int, fallback: Int): Int {
        val bytes = fields[tag]
        if (bytes == null || bytes.size != 4) return fallback
        return ByteBuffer.wrap(bytes).int
    }

    private fun unsigned(fields: Map<Int, ByteArray>, tag: Int, fallback: Int): Int {
        val bytes = fields[tag]
        if (bytes == null || bytes.size !in 1..2) return fallback
        return if (bytes.size == 1) {
            bytes[0].toInt() and 0xff
        } else {
            ((bytes[0].toInt() and 0xff) shl 8) or (bytes[1].toInt() and 0xff)
        }
    }
}
