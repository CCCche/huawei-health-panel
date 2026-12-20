package xyz.orachen.health.panel.watch

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Computes daytime RMSSD from a Huawei wearable's raw RRI sequence file.
 *
 * The watch does not produce a ready-made daytime HRV dictionary sample on current firmware. It
 * stores RRI/quality beat pairs instead. Calculations retain good-quality beats, reject
 * physiological and beat-to-beat outliers, and require at least 30 beats for one RMSSD value.
 */
internal object WatchRriHrvParser {
    const val DICTIONARY_CLASS = 700021

    private const val FILE_HEADER_BYTES = 32
    private const val ENTRY_HEADER_BYTES = 32
    private const val GOOD_QUALITY = 100
    private const val MIN_BEATS = 30
    private const val MAX_BEATS = 4096

    fun parse(data: ByteArray): List<WatchDictionarySample> {
        if (data.size < FILE_HEADER_BYTES + ENTRY_HEADER_BYTES) return emptyList()
        val header = ByteBuffer.wrap(data, 0, FILE_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        val declaredSize = header.int.toLong() and 0xffff_ffffL
        if (declaredSize != data.size.toLong()) {
            throw WatchProtocolException("心搏间期文件长度不匹配")
        }
        if (header.int != DICTIONARY_CLASS) {
            throw WatchProtocolException("心搏间期文件字典编号不匹配")
        }

        val samples = LinkedHashMap<Long, WatchDictionarySample>()
        var offset = FILE_HEADER_BYTES
        while (offset < data.size) {
            if (data.size - offset < ENTRY_HEADER_BYTES) {
                throw WatchProtocolException("心搏间期记录头不完整")
            }
            val entry = ByteBuffer.wrap(
                data,
                offset,
                ENTRY_HEADER_BYTES,
            ).order(ByteOrder.BIG_ENDIAN)
            val startSeconds = entry.int.toLong() and 0xffff_ffffL
            val endSeconds = entry.int.toLong() and 0xffff_ffffL
            entry.get()
            entry.get()
            val summaryBytes = entry.short.toInt() and 0xffff
            val detailBytes = entry.int
            val totalBytes = ENTRY_HEADER_BYTES.toLong() + summaryBytes + detailBytes
            if (startSeconds <= 0L ||
                endSeconds < startSeconds ||
                detailBytes < 8 ||
                summaryBytes < 0 ||
                totalBytes > data.size - offset
            ) {
                throw WatchProtocolException("心搏间期记录长度不合法")
            }

            val detailOffset = offset + ENTRY_HEADER_BYTES
            val values = ByteBuffer.wrap(data, detailOffset, detailBytes)
                .order(ByteOrder.LITTLE_ENDIAN)
            val count = values.int
            val innerStart = values.int.toLong() and 0xffff_ffffL
            if (count !in 1..MAX_BEATS ||
                innerStart != startSeconds ||
                detailBytes < 8 + count * 4
            ) {
                throw WatchProtocolException(
                    "心搏间期采样表不合法（count=$count, start=$startSeconds, " +
                        "inner=$innerStart, detail=$detailBytes）",
                )
            }

            val intervals = IntArray(count)
            var acceptedBeats = 0
            repeat(count) {
                val interval = values.short.toInt() and 0xffff
                val quality = values.short.toInt() and 0xffff
                if (quality == GOOD_QUALITY) intervals[acceptedBeats++] = interval
            }
            val rmssd = calculateRmssd(intervals, acceptedBeats)
            if (rmssd != null) {
                val startMs = startSeconds * 1000L
                samples[startMs] = WatchDictionarySample(
                    metric = WatchDictionaryMetric.HRV.kind,
                    startMs = startMs,
                    value = rmssd.toDouble(),
                )
            }
            offset += totalBytes.toInt()
        }
        return samples.values.toList()
    }

    private fun calculateRmssd(values: IntArray, count: Int): Int? {
        if (count < MIN_BEATS) return null
        val beats = values.copyOf(count)
        val rejected = BooleanArray(count)
        var retained = 0
        var sum = 0L
        for (index in 0 until count) {
            if (beats[index] <= 400 || beats[index] >= 1400) {
                rejected[index] = true
            } else {
                retained++
                sum += beats[index]
            }
        }
        if (retained == 0) return null
        val average = sum.toDouble() / retained
        for (index in 0 until count) {
            if (!rejected[index] &&
                (beats[index] <= average * 0.8 || beats[index] >= average * 1.2)
            ) {
                rejected[index] = true
            }
        }
        val first = rejected.indexOfFirst { !it }
        if (first < 0) return null
        var previous = beats[first]
        for (index in first + 1 until count) {
            if (!rejected[index] &&
                (beats[index] <= previous * 0.8 || beats[index] >= previous * 1.2)
            ) {
                rejected[index] = true
            }
            previous = beats[index]
        }

        var squareSum = 0L
        var pairs = 0
        var last = 0
        var haveLast = false
        for (index in first until count) {
            if (rejected[index]) continue
            if (haveLast) {
                val difference = (beats[index] - last).toLong()
                squareSum += difference * difference
                pairs++
            }
            last = beats[index]
            haveLast = true
        }
        if (pairs == 0) return null
        val rounded = sqrt(squareSum.toDouble() / pairs).roundToLong().toInt()
        return rounded.takeIf { it in 1..200 }
    }
}
