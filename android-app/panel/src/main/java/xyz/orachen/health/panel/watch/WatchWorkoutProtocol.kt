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
    val splits: List<WatchPaceSplit> = emptyList(),
    val cadenceSamples: List<WatchWorkoutCadence> = emptyList(),
    val cadenceComplete: Boolean = false,
    val elevationGain: Double? = null,
    val elevationLoss: Double? = null,
    val minAltitude: Double? = null,
    val maxAltitude: Double? = null,
)

internal data class WatchPaceSplit(
    val paceSeconds: Int,
    val distanceCm: Int,
    val correctionWeight: Int,
)

internal data class WatchWorkoutHeartRate(
    val startMs: Long,
    val bpm: Int,
)

internal data class WatchWorkoutCadence(
    val startMs: Long,
    val spm: Int,
)

internal data class WatchWorkoutSample(
    val startMs: Long,
    val bpm: Int?,
    val cadenceSpm: Int?,
)

internal object WatchWorkoutProtocol {
    const val SERVICE = 0x17
    const val COUNT = 0x07
    const val TOTALS = 0x08
    const val DATA = 0x0A
    const val PACE = 0x0C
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

    fun paceRequest(number: Int, page: Int): WatchFields = WatchFields().put(
        0x81, WatchFields().put(2, ByteBuffer.allocate(2).putShort(number.toShort()).array())
            .put(8, ByteBuffer.allocate(2).putShort(page.toShort()).array()).encode(),
    )

    fun pacePage(response: WatchFields, number: Int, page: Int): List<WatchPaceSplit> {
        if (response.has(127)) throw WatchProtocolException("运动配速未确认")
        val records = WatchWire.records(response.requireBytes(0x81))
        fun id(tag: Int) = records.singleOrNull { it.tag == tag && it.value.size == 2 }
            ?.let { WatchDictionaryWire.integerValue(it.value) }
        if (id(2) != number || id(8) != page) throw WatchProtocolException("配速页编号不匹配")
        return records.filter { it.tag == 0x83 }.mapNotNull { record ->
            val fields = WatchFields.parse(record.value)
            // A page can include both mile and kilometre splits. Only use metric rows.
            if (fields.unsigned(5, -1) != 0) return@mapNotNull null
            val pace = fields.intValue(6, -1)
            val wholeKm = fields.unsigned(4, -1)
            val correction = fields.unsigned(9, 0)
            if (pace !in 1..7200 || wholeKm !in 0..1000 || correction !in 0..10000) {
                return@mapNotNull null
            }
            // Tag 04 is whole kilometres. Correction 09 is both the fractional
            // distance in 1/10000 km and the pace-average weighting used by
            // Huawei's own workout decoder.
            val distanceCm = wholeKm * 100_000 + correction * 10
            if (distanceCm <= 0) return@mapNotNull null
            WatchPaceSplit(
                paceSeconds = pace,
                distanceCm = distanceCm,
                correctionWeight = correction.takeIf { it > 0 } ?: 10_000,
            )
        }
    }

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
            elevationGain = tenths(fields, 0x0b, 0..500_000),
            elevationLoss = tenths(fields, 0x1b, 0..500_000),
            minAltitude = tenths(fields, 0x1d, -5_000..90_000),
            maxAltitude = tenths(fields, 0x1c, -5_000..90_000),
        )
    }

    fun heartRatePage(
        response: WatchFields,
        expectedNumber: Int,
        expectedPage: Int,
        summary: WatchWorkoutSummary,
    ): List<WatchWorkoutHeartRate> =
        dataPage(response, expectedNumber, expectedPage, summary)
            .mapNotNull { sample -> sample.bpm?.let { WatchWorkoutHeartRate(sample.startMs, it) } }

    fun dataPage(
        response: WatchFields,
        expectedNumber: Int,
        expectedPage: Int,
        summary: WatchWorkoutSummary,
    ): List<WatchWorkoutSample> {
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
        val innerLength = fields.unsigned(8, 0)
        val innerBitmap = fields.unsigned(9, 0)
        if (columns and 0x3ff.inv() != 0) throw WatchProtocolException("运动明细列位图不受支持")
        val outerLengths = intArrayOf(1, 2, 1, 2, 2, 4, 0, 2, 2, 2)
        var expectedWidth = 0
        for (bit in outerLengths.indices) {
            if (columns and (1 shl bit) != 0) {
                expectedWidth += if (bit == 6) innerLength else outerLengths[bit]
            }
        }
        if (expectedWidth != width) throw WatchProtocolException("运动明细列长度不匹配")
        if ((columns and 0x40 != 0) && innerBitmap and 1 != 0 && innerLength < 2) {
            throw WatchProtocolException("运动步频列长度异常")
        }
        val result = ArrayList<WatchWorkoutSample>(count)
        for (index in 0 until count) {
            val timeMs = (firstSeconds + index.toLong() * intervalSeconds) * 1000L
            val row = index * width
            var offset = 0
            var bpm: Int? = null
            var directCadence: Int? = null
            var innerCadence: Int? = null
            for (bit in outerLengths.indices) {
                if (columns and (1 shl bit) == 0) continue
                when (bit) {
                    0 -> {
                        bpm = (data[row + offset].toInt() and 0xff).takeIf { it in 1..250 }
                        offset += 1
                    }
                    2 -> {
                        directCadence = (data[row + offset].toInt() and 0xff).takeIf { it in 1..250 }
                        offset += 1
                    }
                    6 -> {
                        if (innerBitmap and 1 != 0 && innerLength >= 2) {
                            innerCadence = (
                                ((data[row + offset].toInt() and 0xff) shl 8) or
                                    (data[row + offset + 1].toInt() and 0xff)
                                ).takeIf { it in 1..250 }
                        }
                        offset += innerLength
                    }
                    else -> offset += outerLengths[bit]
                }
            }
            val cadence = directCadence ?: innerCadence
            if (timeMs !in summary.startMs..summary.endMs || (bpm == null && cadence == null)) continue
            result += WatchWorkoutSample(timeMs, bpm, cadence)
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

    private fun tenths(
        fields: Map<Int, ByteArray>,
        tag: Int,
        valid: IntRange,
    ): Double? = signed(fields, tag, Int.MIN_VALUE).takeIf { it in valid }?.div(10.0)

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
