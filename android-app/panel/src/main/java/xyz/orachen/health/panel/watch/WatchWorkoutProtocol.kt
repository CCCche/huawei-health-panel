package xyz.orachen.health.panel.watch

import java.nio.ByteBuffer
import kotlin.math.roundToInt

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
    val cadenceAvgSpm: Int? = null,
    val cadenceBestSpm: Int? = null,
    val cadences: List<WatchWorkoutCadence> = emptyList(),
    val maxSkippingTimes: Int? = null,
    val stumblingRope: Int? = null,
    val trainingLoad: Int? = null,
    val aerobicTe: Double? = null,
    val anaerobicTe: Double? = null,
    val recoveryTimeMin: Int? = null,
    val vo2max: Double? = null,
    val recoveryHeartRates: List<WatchWorkoutHeartRate> = emptyList(),
)

internal data class WatchWorkoutHeartRate(
    val startMs: Long,
    val bpm: Int,
)

internal data class WatchWorkoutCadence(
    val startMs: Long,
    val spm: Int,
)

internal data class WatchWorkoutDetailPage(
    val heartRates: List<WatchWorkoutHeartRate> = emptyList(),
    val cadences: List<WatchWorkoutCadence> = emptyList(),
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
        val sportTypeId = sourceType(rawType)
        val cadenceAvgSpm = if (sportTypeId == 283 && steps > 0 && duration > 0) {
            (steps * 60.0 / duration).roundToInt().takeIf { it in 1..400 }
        } else {
            null
        }
        val maxSkippingTimes = unsignedInt(fields, 0x5b)?.takeIf { it in 1..200_000 }
        val stumblingRope = unsignedInt(fields, 0x5c)?.takeIf { it in 0..100_000 }
        val trainingLoad = unsignedInt(fields, 0x0d)?.takeIf { it in 1..10_000 }
        val aerobicTe = unsignedInt(fields, 0x0e)?.takeIf { it in 1..100 }?.let { it / 10.0 }
        val anaerobicTe = unsignedInt(fields, 0x20)?.takeIf { it in 1..100 }?.let { it / 10.0 }
        val recoveryTimeMin = unsignedInt(fields, 0x11)?.takeIf { it in 1..20_000 }
        val vo2max = unsignedInt(fields, 0x10)?.takeIf { it > 0 }?.let { raw ->
            val v = (raw / 65536.0 * 3.5 * 10.0).roundToInt() / 10.0
            v.takeIf { it in 10.0..100.0 }
        }
        val recoveryHeartRates = fields[0x66]?.let { bytes ->
            ArrayList<WatchWorkoutHeartRate>(bytes.size).also { out ->
                for (i in bytes.indices) {
                    val bpm = bytes[i].toInt() and 0xff
                    if (bpm in 1..250) {
                        out += WatchWorkoutHeartRate(end + i.toLong() * 5000L, bpm)
                    }
                }
            }
        } ?: emptyList()
        return WatchWorkoutSummary(
            startMs = start,
            endMs = end,
            sportTypeId = sportTypeId,
            durationSeconds = duration,
            distanceM = distance,
            caloriesKcal = calories,
            steps = steps,
            cadenceAvgSpm = cadenceAvgSpm,
            maxSkippingTimes = maxSkippingTimes,
            stumblingRope = stumblingRope,
            trainingLoad = trainingLoad,
            aerobicTe = aerobicTe,
            anaerobicTe = anaerobicTe,
            recoveryTimeMin = recoveryTimeMin,
            vo2max = vo2max,
            recoveryHeartRates = recoveryHeartRates,
        )
    }

    fun heartRatePage(
        response: WatchFields,
        expectedNumber: Int,
        expectedPage: Int,
        summary: WatchWorkoutSummary,
    ): List<WatchWorkoutHeartRate> =
        detailPage(response, expectedNumber, expectedPage, summary).heartRates

    fun detailPage(
        response: WatchFields,
        expectedNumber: Int,
        expectedPage: Int,
        summary: WatchWorkoutSummary,
    ): WatchWorkoutDetailPage {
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
            return WatchWorkoutDetailPage()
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
        val hasHeart = (columns and 0x01) != 0
        val layout = resolveColumnOffsets(columns, width)
        val freqOffset = layout?.get(8)
        val stepRateOffset = layout?.get(2)
        val useFreq = freqOffset != null
        val useStepRate = !useFreq && stepRateOffset != null
        if (!hasHeart && !useFreq && !useStepRate) return WatchWorkoutDetailPage()
        val heartRates = if (hasHeart) ArrayList<WatchWorkoutHeartRate>(count) else emptyList()
        val cadences = if (useFreq || useStepRate) ArrayList<WatchWorkoutCadence>(count) else emptyList()
        for (index in 0 until count) {
            val timeMs = (firstSeconds + index.toLong() * intervalSeconds) * 1000L
            if (timeMs !in summary.startMs..summary.endMs) continue
            val rowOffset = index * width
            if (hasHeart) {
                val bpm = data[rowOffset].toInt() and 0xff
                if (bpm in 1..250) {
                    (heartRates as ArrayList).add(WatchWorkoutHeartRate(timeMs, bpm))
                }
            }
            if (useFreq) {
                val spm = ((data[rowOffset + freqOffset!!].toInt() and 0xff) shl 8) or
                    (data[rowOffset + freqOffset + 1].toInt() and 0xff)
                if (spm in 1..400) {
                    (cadences as ArrayList).add(WatchWorkoutCadence(timeMs, spm))
                }
            } else if (useStepRate) {
                val spm = data[rowOffset + stepRateOffset!!].toInt() and 0xff
                if (spm in 1..300) {
                    (cadences as ArrayList).add(WatchWorkoutCadence(timeMs, spm))
                }
            }
        }
        return WatchWorkoutDetailPage(heartRates = heartRates, cadences = cadences)
    }

    // Standard Huawei 0x17/0x0A 16-bit column bitmap byte widths (bit 0..15):
    // 0:HR(1), 1:Speed(2), 2:StepRate(1), 3:Swolf(2), 4:SwimRate(2), 5:Altitude(4),
    // 6:RunPosture(13), 7:Calories(1), 8:Frequency/SkipSpeed(2), 9:RidePower(2), 10..15:Ext(1)
    private val COLUMN_WIDTHS = intArrayOf(1, 2, 1, 2, 2, 4, 13, 1, 2, 2, 1, 1, 1, 1, 1, 1)

    private fun resolveColumnOffsets(columns: Int, declaredWidth: Int): Map<Int, Int>? {
        val offsets = LinkedHashMap<Int, Int>()
        var offset = 0
        for (bit in 0 until 16) {
            if ((columns and (1 shl bit)) != 0) {
                offsets[bit] = offset
                offset += COLUMN_WIDTHS[bit]
            }
        }
        return if (offset == declaredWidth) offsets else null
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

    private fun unsignedInt(fields: Map<Int, ByteArray>, tag: Int): Int? {
        val bytes = fields[tag] ?: return null
        if (bytes.isEmpty() || bytes.size > 4) return null
        var value = 0
        for (b in bytes) {
            value = (value shl 8) or (b.toInt() and 0xff)
        }
        return if (value >= 0) value else null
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
