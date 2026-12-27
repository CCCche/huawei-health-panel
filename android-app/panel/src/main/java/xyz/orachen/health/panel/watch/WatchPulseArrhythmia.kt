package xyz.orachen.health.panel.watch

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class WatchPulseArrhythmiaRecord(
    val startMs: Long,
    val watchStartMs: Long,
    val intervalsMs: List<Int>,
    val waveClasses: List<Int>,
    val amplitudes: List<Int?>,
    val firstValley: Int?,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("start_ms", startMs)
        .put("watch_start_ms", watchStartMs)
        .put("intervals_ms", JSONArray(intervalsMs))
        .put("wave_classes", JSONArray(waveClasses))
        .put(
            "amplitudes",
            JSONArray().also { values ->
                for (amplitude in amplitudes) values.put(amplitude ?: JSONObject.NULL)
            },
        )
        .also { item ->
            firstValley?.let { item.put("first_valley", it) }
        }
}

internal data class WatchPulseArrhythmiaCapability(
    val state: String,
    val reasonCode: String,
    val message: String,
    val checkedAtMs: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("state", state)
        .put("reason_code", reasonCode)
        .put("message", message)
        .put("checked_at_ms", checkedAtMs)

    companion object {
        const val SUPPORTED = "supported"
        const val UNSUPPORTED = "unsupported"
        const val ERROR = "error"
        const val UNKNOWN = "unknown"

        fun supported(
            reasonCode: String = "ok",
            message: String = "已确认当前设备支持脉搏波心律失常原始记录。",
        ): WatchPulseArrhythmiaCapability = WatchPulseArrhythmiaCapability(
            state = SUPPORTED,
            reasonCode = reasonCode,
            message = message,
        )

        fun unsupported(
            resultCode: Int?,
            message: String? = null,
        ): WatchPulseArrhythmiaCapability = WatchPulseArrhythmiaCapability(
            state = UNSUPPORTED,
            reasonCode = if (resultCode == null) "file_not_offered" else "watch_result_$resultCode",
            message = message ?: if (resultCode == null) {
                "当前设备未向 Health Panel 提供脉搏波心律失常原始记录。"
            } else {
                "当前设备未向 Health Panel 提供脉搏波心律失常原始记录（手表返回码 $resultCode）。"
            },
        )

        fun failed(
            reasonCode: String,
            message: String,
        ): WatchPulseArrhythmiaCapability = WatchPulseArrhythmiaCapability(
            state = ERROR,
            reasonCode = reasonCode,
            message = message,
        )
    }
}

internal data class WatchPulseArrhythmiaPull(
    val records: List<WatchPulseArrhythmiaRecord>,
    val capability: WatchPulseArrhythmiaCapability?,
    val progress: WatchPulseArrhythmiaProgress? = null,
)

internal data class WatchPulseArrhythmiaProgress(
    val mode: String,
    val floorMs: Long,
    val resumeEndMs: Long,
    val historyComplete: Boolean,
    val windowStartMs: Long? = null,
    val windowEndMs: Long? = null,
    val backfillAttempted: Boolean = false,
    val backfill: WatchPulseArrhythmiaProgress? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("mode", mode)
        .put("floor_ms", floorMs)
        .put("resume_end_ms", resumeEndMs)
        .put("history_complete", historyComplete)
        .put("window_start_ms", windowStartMs)
        .put("window_end_ms", windowEndMs)
        .put("backfill_attempted", backfillAttempted)
        .put("backfill", backfill?.toJson())
}

internal data class WatchPulseArrhythmiaSyncHint(
    val mode: String,
    val floorMs: Long,
    val startMs: Long,
    val endMs: Long,
    val windowEndMs: Long = endMs,
    val confirmedSupport: Boolean = mode == INCREMENTAL,
    val backfill: WatchPulseArrhythmiaSyncHint? = null,
) {
    val startSeconds: Int
        get() = (startMs / 1000L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    val endSeconds: Int
        get() = (endMs / 1000L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

    companion object {
        const val RECENT = "recent"
        const val HISTORY = "history"
        const val INCREMENTAL = "incremental"
        const val DEFERRED = "deferred"
    }
}

internal sealed interface WatchPulseFileRead {
    data class Success(val records: List<WatchPulseArrhythmiaRecord>) : WatchPulseFileRead
    data class Rejected(val resultCode: Int) : WatchPulseFileRead
    data class Failed(
        val message: String,
        val deviceSupported: Boolean = false,
    ) : WatchPulseFileRead
}

/**
 * Parser for Huawei's sequence-data dictionary 700004. The summary carries RR intervals and
 * beat classes; the fixed-size detail table carries five PPG amplitude values per timestamp.
 */
internal object WatchPulseArrhythmiaProtocol {
    const val DICTIONARY_CLASS = 700004
    const val RESULT_CLASS = 500007
    const val RESULT_VALUE_ID = 2200
    const val FILE_TYPE = 0x16
    const val MAX_FILE_BYTES = 16 * 1024 * 1024
    const val MAX_RECORDS = 512
    // Historical reads share a session with current data and have much less time left.
    const val SAFE_WINDOW_BYTES = 128 * 1024
    const val BACKFILL_WINDOW_BYTES = 24 * 1024
    const val MAX_WINDOW_SPLIT_DEPTH = 32
    val FILE_NAMES = listOf("sequence_data", "SampleSequence")

    fun requiresWindowSplit(fileSize: Int, backfill: Boolean = false): Boolean =
        fileSize > if (backfill) BACKFILL_WINDOW_BYTES else SAFE_WINDOW_BYTES

    private const val FILE_HEADER_BYTES = 32
    private const val ENTRY_HEADER_BYTES = 32
    private const val SUMMARY_CONTAINER_FIELD = 0x81
    private const val SUMMARY_RECORD_FIELD = 0x82
    private const val PROPERTY_ID_FIELD = 3
    private const val PROPERTY_VALUE_FIELD = 5
    private const val ID_WAVE_CLASS = 700004095
    private const val ID_RRI_ARRAY = 700004616
    private const val ID_RRI_ARRAY_LEN = 700004347
    private const val ID_FIRST_VALLEY = 700004809
    private const val MAX_INTERVALS = 512
    private const val PPG_PACKET_BYTES = 28
    private const val PPG_VALUES_PER_PACKET = 5
    private const val PPG_SAMPLE_SPACING_MS = 40L
    private const val MAX_PPG_PACKETS = 300
    private const val MIN_VALID_TIMESTAMP_MS = 946_684_800_000L
    private const val MAX_DETAIL_FUTURE_SKEW_MS = 5 * 60_000L

    fun parse(data: ByteArray): List<WatchPulseArrhythmiaRecord> {
        if (data.size < FILE_HEADER_BYTES + ENTRY_HEADER_BYTES) {
            throw WatchProtocolException("脉搏波心律失常文件不完整")
        }
        val header = ByteBuffer.wrap(data, 0, FILE_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        val declaredSize = header.int.toLong() and 0xffff_ffffL
        if (declaredSize != data.size.toLong()) {
            throw WatchProtocolException("脉搏波心律失常文件长度不匹配")
        }
        if (header.int != DICTIONARY_CLASS) {
            throw WatchProtocolException("脉搏波心律失常文件字典编号不匹配")
        }

        val records = ArrayList<WatchPulseArrhythmiaRecord>()
        var offset = FILE_HEADER_BYTES
        while (offset < data.size) {
            if (records.size >= MAX_RECORDS) {
                throw WatchProtocolException("脉搏波心律失常记录数量超过安全上限")
            }
            if (data.size - offset < ENTRY_HEADER_BYTES) {
                throw WatchProtocolException("脉搏波心律失常记录头不完整")
            }
            val entry = ByteBuffer.wrap(data, offset, ENTRY_HEADER_BYTES)
                .order(ByteOrder.BIG_ENDIAN)
            val headerStartSeconds = entry.int.toLong() and 0xffff_ffffL
            entry.int
            val dataVersion = entry.get().toInt() and 0xff
            entry.get()
            val summaryBytes = entry.short.toInt() and 0xffff
            val detailBytes = entry.int
            if (dataVersion != 1 || summaryBytes <= 0 || detailBytes < 0) {
                throw WatchProtocolException("脉搏波心律失常记录版本或长度不兼容")
            }
            val totalBytes = ENTRY_HEADER_BYTES.toLong() + summaryBytes + detailBytes
            if (totalBytes > data.size - offset) {
                throw WatchProtocolException("脉搏波心律失常记录越过文件边界")
            }
            val summaryOffset = offset + ENTRY_HEADER_BYTES
            val detailOffset = summaryOffset + summaryBytes
            val properties = parseSummary(data.copyOfRange(summaryOffset, detailOffset))
            val rriBytes = properties[ID_RRI_ARRAY]?.body ?: ByteArray(0)
            val waveBytes = properties[ID_WAVE_CLASS]?.body ?: ByteArray(0)
            val declaredCount = properties[ID_RRI_ARRAY_LEN]
                ?.body
                ?.let(::bigEndianInteger)
                ?: 0
            val available = rriBytes.size / 2
            val count = when {
                declaredCount in 1..minOf(available, MAX_INTERVALS) -> declaredCount
                declaredCount == 0 && available in 1..MAX_INTERVALS -> available
                else -> 0
            }
            if (count > 0) {
                val intervals = ArrayList<Int>(count)
                val classes = ArrayList<Int>(count)
                for (index in 0 until count) {
                    val byteOffset = index * 2
                    val interval = (rriBytes[byteOffset].toInt() and 0xff) or
                        ((rriBytes[byteOffset + 1].toInt() and 0xff) shl 8)
                    if (interval <= 0) continue
                    intervals += interval
                    classes += waveBytes.getOrNull(index)?.toInt()?.and(0xff) ?: 0
                }
                if (intervals.isNotEmpty()) {
                    val detail = data.copyOfRange(detailOffset, detailOffset + detailBytes)
                    val firstTimestampMs = detailTimestamp(detail, 0)
                    val headerStartMs = headerStartSeconds * 1000L
                    // The entry header stores the measurement start as a UTC epoch. Some
                    // WATCH Air files repeat the local wall clock in the PPG detail and
                    // therefore shift it by the timezone offset. The header is authoritative;
                    // only use the detail time as a fallback when the header is unavailable.
                    val startMs = when {
                        headerStartMs >= MIN_VALID_TIMESTAMP_MS -> headerStartMs
                        firstTimestampMs != null &&
                            firstTimestampMs in MIN_VALID_TIMESTAMP_MS..
                            (System.currentTimeMillis() + MAX_DETAIL_FUTURE_SKEW_MS) ->
                            firstTimestampMs
                        else -> 0L
                    }
                    if (startMs >= MIN_VALID_TIMESTAMP_MS) {
                        records += WatchPulseArrhythmiaRecord(
                            startMs = startMs,
                            watchStartMs = if (headerStartMs >= MIN_VALID_TIMESTAMP_MS) {
                                headerStartMs
                            } else {
                                startMs
                            },
                            intervalsMs = intervals,
                            waveClasses = classes,
                            amplitudes = ppgAmplitudes(detail, intervals),
                            firstValley = properties[ID_FIRST_VALLEY]?.body?.let(::bigEndianInteger),
                        )
                    }
                }
            }
            offset += totalBytes.toInt()
        }
        return records
    }

    private data class Property(val id: Int, val body: ByteArray)

    private fun parseSummary(summary: ByteArray): Map<Int, Property> {
        val outer = WatchFields.parse(summary)
        val container = outer.requireBytes(SUMMARY_CONTAINER_FIELD)
        val properties = LinkedHashMap<Int, Property>()
        for ((fieldId, value) in lengthDelimitedRecords(container)) {
            if (fieldId != SUMMARY_RECORD_FIELD) continue
            val fields = WatchFields.parse(value)
            val idBytes = fields.requireBytes(PROPERTY_ID_FIELD)
            if (idBytes.size !in 1..4) {
                throw WatchProtocolException("脉搏波心律失常属性编号无效")
            }
            val id = bigEndianInteger(idBytes)
            properties[id] = Property(id, fields.requireBytes(PROPERTY_VALUE_FIELD))
        }
        return properties
    }

    private fun lengthDelimitedRecords(data: ByteArray): List<Pair<Int, ByteArray>> {
        val records = ArrayList<Pair<Int, ByteArray>>()
        var cursor = 0
        while (cursor < data.size) {
            val id = data[cursor++].toInt() and 0xff
            var length = 0
            var octets = 0
            var part: Int
            do {
                if (cursor >= data.size || ++octets > 4 || length > 0x1fffff) {
                    throw WatchProtocolException("脉搏波心律失常摘要长度损坏")
                }
                part = data[cursor++].toInt() and 0xff
                length = (length shl 7) or (part and 0x7f)
            } while (part and 0x80 != 0)
            if (length < 0 || length > data.size - cursor) {
                throw WatchProtocolException("脉搏波心律失常摘要越过边界")
            }
            records += id to data.copyOfRange(cursor, cursor + length)
            cursor += length
        }
        return records
    }

    private fun bigEndianInteger(bytes: ByteArray): Int {
        if (bytes.isEmpty() || bytes.size > 4) return 0
        var value = 0
        for (byte in bytes) value = (value shl 8) or (byte.toInt() and 0xff)
        return value
    }

    private fun detailTimestamp(detail: ByteArray, packetIndex: Int): Long? {
        val offset = packetIndex * PPG_PACKET_BYTES
        if (detail.size - offset < PPG_PACKET_BYTES) return null
        val timestamp = ByteBuffer.wrap(detail, offset, 8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .long
        return timestamp.takeIf { it > 0 }
    }

    private fun ppgAmplitudes(detail: ByteArray, intervals: List<Int>): List<Int?> {
        if (detail.isEmpty() || detail.size % PPG_PACKET_BYTES != 0) {
            return List(intervals.size) { null }
        }
        val packetCount = minOf(detail.size / PPG_PACKET_BYTES, MAX_PPG_PACKETS)
        val origin = detailTimestamp(detail, 0) ?: return List(intervals.size) { null }
        val samples = ArrayList<Pair<Long, Int>>(packetCount * PPG_VALUES_PER_PACKET)
        for (packet in 0 until packetCount) {
            val offset = packet * PPG_PACKET_BYTES
            val timestamp = ByteBuffer.wrap(detail, offset, 8)
                .order(ByteOrder.LITTLE_ENDIAN)
                .long
            if (timestamp < origin) return List(intervals.size) { null }
            val relative = timestamp - origin
            val values = ByteBuffer.wrap(detail, offset + 8, 20).order(ByteOrder.LITTLE_ENDIAN)
            for (index in 0 until PPG_VALUES_PER_PACKET) {
                val value = values.int
                if (value > 0) {
                    samples += relative + index * PPG_SAMPLE_SPACING_MS to value
                }
            }
        }
        var boundary = 0L
        return intervals.map { interval ->
            val end = boundary + interval
            var minimum = Int.MAX_VALUE
            var maximum = Int.MIN_VALUE
            var count = 0
            for ((timestamp, value) in samples) {
                if (timestamp in boundary until end) {
                    minimum = minOf(minimum, value)
                    maximum = maxOf(maximum, value)
                    count++
                }
            }
            boundary = end
            if (count >= 3) maximum - minimum else null
        }
    }
}
