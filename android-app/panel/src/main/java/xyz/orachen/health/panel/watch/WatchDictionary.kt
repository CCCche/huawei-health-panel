package xyz.orachen.health.panel.watch

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import kotlin.math.roundToLong

internal data class WatchDictionarySample(
    val metric: String,
    val startMs: Long,
    val value: Double,
)

internal data class WatchDictionaryData(
    val samples: List<WatchDictionarySample>,
)

internal enum class WatchDictionaryMetric(
    val capabilityBit: Int,
    val dictionary: Int,
    val valueType: Int,
    val kind: String,
    val label: String,
) {
    HRV(235, 500044, 500044831, "hrv", "日间 HRV"),
    WRIST_TEMPERATURE(29, 400012, 400012430, "skin_temperature", "腕温"),
    BODY_TEMPERATURE(29, 400011, 400011975, "body_temperature", "推测体温"),
}

internal data class WatchDictionaryPage(
    val samples: List<WatchDictionarySample>,
    val watermark: Long,
    val entries: Int,
)

internal data class WatchDictionaryReply(
    val type: Int,
    val sequence: Int,
    val code: Int,
    val payload: ByteArray,
)

internal object WatchDictionaryWire {
    const val SERVICE = 0x34
    const val COMMAND = 0x01
    const val PING = 1
    const val DATA = 2
    const val ACK = 3
    const val AVAILABLE = 0xca
    const val RECEIVED = 0xcf

    private val PING_SOURCE = "com.huawei.health".toByteArray(StandardCharsets.UTF_8)
    private val DATA_SOURCE = "hw.unitedevice.datadictionarysync".toByteArray(StandardCharsets.UTF_8)
    private val WATCH = "hw.watch.health.filesync".toByteArray(StandardCharsets.UTF_8)
    private val LOCAL_FINGERPRINT = "UniteDeviceManagement".toByteArray(StandardCharsets.UTF_8)
    private val WATCH_ENDPOINT = "SystemApp".toByteArray(StandardCharsets.UTF_8)

    fun ping(sequence: Int): WatchFields =
        endpoint(PING, sequence, PING_SOURCE)

    fun read(
        sequence: Int,
        metric: WatchDictionaryMetric,
        fromMs: Long,
        untilMs: Long,
    ): WatchFields = endpoint(DATA, sequence, DATA_SOURCE)
        .put(5, LOCAL_FINGERPRINT)
        .put(6, WATCH_ENDPOINT)
        .put(7, metricRequest(metric, fromMs, untilMs))

    fun acknowledge(sequence: Int): WatchFields =
        endpoint(ACK, sequence, DATA_SOURCE).integer(8, RECEIVED)

    fun parse(incoming: WatchFields): WatchDictionaryReply? {
        if (!same(incoming.bytesOrEmpty(3), WATCH)) return null
        val destination = incoming.bytesOrEmpty(4)
        if (!same(destination, DATA_SOURCE) && !same(destination, PING_SOURCE)) return null
        val type = incoming.unsigned(1, -1)
        if (type != ACK && type != DATA) return null
        if (type == DATA &&
            incoming.has(6) &&
            !matchesFingerprint(incoming.bytesOrEmpty(6), LOCAL_FINGERPRINT)
        ) {
            return null
        }
        val sequence = incoming.bytesOrEmpty(2)
        if (sequence.size != 2) {
            throw WatchProtocolException("体征同步序号无效")
        }
        val payload = incoming.bytesOrEmpty(7)
        if (payload.size > 60 * 1024) {
            throw WatchProtocolException("体征数据页过大")
        }
        val code = if (incoming.has(8)) {
            integerValue(incoming.bytesOrEmpty(8))
        } else {
            0
        }
        return WatchDictionaryReply(
            type = type,
            sequence = ((sequence[0].toInt() and 0xff) shl 8) or
                (sequence[1].toInt() and 0xff),
            code = code,
            payload = payload,
        )
    }

    private fun endpoint(type: Int, sequence: Int, source: ByteArray): WatchFields =
        WatchFields()
            .number(1, type)
            .put(2, ByteBuffer.allocate(2).putShort((sequence and 0xffff).toShort()).array())
            .put(3, source)
            .put(4, WATCH)

    private fun metricRequest(
        metric: WatchDictionaryMetric,
        fromMs: Long,
        untilMs: Long,
    ): ByteArray {
        val range = WatchFields()
            .number(1, 1)
            .put(2, compactInteger(metric.dictionary))
            .put(5, ByteBuffer.allocate(8).putLong(fromMs).array())
            .put(6, ByteBuffer.allocate(8).putLong(untilMs).array())
        return WatchCrypto.concat(byteArrayOf(1), range.encode())
    }

    private fun compactInteger(value: Int): ByteArray {
        val full = ByteBuffer.allocate(4).putInt(value).array()
        var offset = 0
        while (offset < full.size - 1 && full[offset].toInt() == 0) offset++
        return full.copyOfRange(offset, full.size)
    }

    private fun matchesFingerprint(left: ByteArray, right: ByteArray): Boolean =
        left.size == right.size &&
            String(left, StandardCharsets.US_ASCII)
                .equals(String(right, StandardCharsets.US_ASCII), ignoreCase = true)

    private fun same(left: ByteArray, right: ByteArray): Boolean =
        left.contentEquals(right)

    internal fun integerValue(bytes: ByteArray): Int {
        if (bytes.isEmpty() || bytes.size > 4) return -1
        var value = 0
        for (byte in bytes) value = (value shl 8) or (byte.toInt() and 0xff)
        return value
    }
}

internal object WatchDictionaryParser {
    private const val MAX_POINTS = 2048

    fun replyDictionary(payload: ByteArray): Int {
        if (payload.size < 2 || payload[0].toInt() != 1) return -1
        val records = WatchWire.records(payload.copyOfRange(1, payload.size))
        return singleNumber(records, 1).takeIf { it == 1 }
            ?.let { singleNumber(records, 2) }
            ?: -1
    }

    fun read(
        payload: ByteArray,
        metric: WatchDictionaryMetric,
        lowerMs: Long,
        upperMs: Long,
    ): WatchDictionaryPage {
        if (payload.size <= 1 || payload[0].toInt() != 1) {
            throw WatchProtocolException("体征字典格式不支持")
        }
        val roots = WatchWire.records(payload.copyOfRange(1, payload.size))
        if (singleNumber(roots, 1) != 1 || singleNumber(roots, 2) != metric.dictionary) {
            throw WatchProtocolException("体征字典编号或操作不匹配")
        }
        val unique = LinkedHashMap<Long, WatchDictionarySample>()
        var entries = 0
        var watermark = 0L
        for (block in roots) {
            if (block.tag != 0x83) continue
            for (entry in WatchWire.records(block.value)) {
                if (entry.tag != 0x84) continue
                entries++
                if (entries > MAX_POINTS) throw WatchProtocolException("体征字典记录过多")
                val fields = WatchWire.records(entry.value)
                val whenMs = timestamp(fields, 5)
                val endMs = timestamp(fields, 6)
                val revisedMs = timestamp(fields, 0x0c)
                if (whenMs <= 0 || whenMs > upperMs) continue
                var cursor = whenMs
                if (endMs in whenMs..upperMs) cursor = maxOf(cursor, endMs)
                if (revisedMs in whenMs..upperMs) cursor = maxOf(cursor, revisedMs)
                watermark = maxOf(watermark, cursor)
                if (whenMs < lowerMs) continue
                val value = readValue(fields, metric) ?: continue
                unique[whenMs] = WatchDictionarySample(metric.kind, whenMs, value)
            }
        }
        return WatchDictionaryPage(unique.values.toList(), watermark, entries)
    }

    private fun readValue(
        fields: List<WatchRecord>,
        metric: WatchDictionaryMetric,
    ): Double? {
        var observed: Double? = null
        for (values in fields) {
            if (values.tag != 0x87) continue
            for (entry in WatchWire.records(values.value)) {
                if (entry.tag != 0x88) continue
                val item = WatchFields.parse(entry.value)
                if (WatchDictionaryWire.integerValue(item.bytesOrEmpty(9)) != metric.valueType) {
                    continue
                }
                val raw = item.bytesOrEmpty(10)
                val value = when (raw.size) {
                    4 -> ByteBuffer.wrap(raw).float.toDouble()
                    8 -> ByteBuffer.wrap(raw).double
                    else -> Double.NaN
                }
                if (!value.isFinite()) continue
                val normalized = when (metric) {
                    WatchDictionaryMetric.HRV -> {
                        if (value !in 1.0..200.0) continue
                        value.roundToLong().toDouble()
                    }
                    WatchDictionaryMetric.WRIST_TEMPERATURE -> {
                        if (value !in 20.0..42.0) continue
                        (value * 100.0).roundToLong() / 100.0
                    }
                    WatchDictionaryMetric.BODY_TEMPERATURE -> {
                        if (value !in 34.0..42.0) continue
                        (value * 100.0).roundToLong() / 100.0
                    }
                }
                if (observed != null && observed != normalized) return null
                observed = normalized
            }
        }
        return observed
    }

    private fun timestamp(fields: List<WatchRecord>, tag: Int): Long {
        var found = 0L
        for (field in fields) {
            if (field.tag != tag) continue
            if (found != 0L || field.value.size != 8) return 0L
            found = ByteBuffer.wrap(field.value).long
            if (found <= 0) return 0L
        }
        return found
    }

    private fun singleNumber(records: List<WatchRecord>, tag: Int): Int {
        var result = -1
        for (record in records) {
            if (record.tag != tag) continue
            if (result != -1) return -1
            result = WatchDictionaryWire.integerValue(record.value)
            if (result < 0) return -1
        }
        return result
    }
}
