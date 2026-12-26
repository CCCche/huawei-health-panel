package xyz.orachen.health.panel.watch

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import kotlin.math.roundToLong

internal data class WatchDictionarySample(
    val metric: String,
    val startMs: Long,
    val value: Double,
)

internal data class WatchEmotionSample(
    val startMs: Long,
    val endMs: Long,
    val status: Int?,
    val valence: Double?,
    val arousal: Double?,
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
    ALTITUDE(72, 200003, 200003586, "altitude", "全天海拔"),
    RINGS(154, 300002, 0, "activity_rings", "健身圆环"),
    EMOTION(206, 500031, 500031195, "emotion_status", "情绪健康"),
    OSA(107, 500002, 500002847, "osa_level", "睡眠呼吸暂停"),
}

internal data class WatchDictionaryPage(
    val samples: List<WatchDictionarySample>,
    val watermark: Long,
    val entries: Int,
)

internal data class WatchDictionaryEmotionPage(
    val samples: List<WatchEmotionSample>,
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

    /**
     * Classifies a rejected P2P envelope without retaining endpoint names or payload bytes in
     * diagnostics. WATCH Air reuses this service for several internal routes; knowing whether a
     * frame was for another route or for this module separates "no data" from "filtered data".
     */
    fun rejectionReason(incoming: WatchFields): String {
        if (!same(incoming.bytesOrEmpty(3), WATCH)) return "foreign_source"
        val destination = incoming.bytesOrEmpty(4)
        if (!same(destination, DATA_SOURCE) && !same(destination, PING_SOURCE)) {
            return "foreign_destination"
        }
        val type = incoming.unsigned(1, -1)
        if (type != ACK && type != DATA && type != PING) return "type_$type"
        if (type == DATA &&
            incoming.has(6) &&
            !matchesFingerprint(incoming.bytesOrEmpty(6), LOCAL_FINGERPRINT)
        ) {
            return "fingerprint"
        }
        if (incoming.bytesOrEmpty(2).size != 2) return "sequence"
        if (incoming.bytesOrEmpty(7).size > 60 * 1024) return "oversized"
        return "unknown"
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
            .number(13, 1)
        return WatchCrypto.concat(byteArrayOf(1), range.encode())
    }

    internal fun compactInteger(value: Int): ByteArray {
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
    private const val MAX_POINTS = 4096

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
        val unique = LinkedHashMap<String, WatchDictionarySample>()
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
                for ((kind, value) in readValues(fields, metric)) {
                    unique["$kind:$whenMs"] = WatchDictionarySample(kind, whenMs, value)
                }
            }
        }
        return WatchDictionaryPage(unique.values.toList(), watermark, entries)
    }

    internal const val EMOTION_STATUS_TYPE = 500031195
    internal const val EMOTION_VALENCE_TYPE = 500031347
    internal const val EMOTION_AROUSAL_TYPE = 500031842

    private fun readValues(
        fields: List<WatchRecord>,
        metric: WatchDictionaryMetric,
    ): List<Pair<String, Double>> {
        val observed = LinkedHashMap<String, Double>()
        for (values in fields) {
            if (values.tag != 0x87) continue
            for (entry in WatchWire.records(values.value)) {
                if (entry.tag != 0x88) continue
                val item = WatchFields.parse(entry.value)
                val valueType = WatchDictionaryWire.integerValue(item.bytesOrEmpty(9))
                val kind = kindForValueType(metric, valueType) ?: continue
                val raw = item.bytesOrEmpty(10)
                val value = decodeNumericValue(raw, metric)
                if (!value.isFinite()) continue
                val normalized = normalizeValue(kind, value) ?: continue
                val existing = observed[kind]
                if (existing != null && existing != normalized) {
                    observed.remove(kind)
                    continue
                }
                observed[kind] = normalized
            }
        }
        return observed.entries.map { it.key to it.value }
    }

    fun readEmotion(
        payload: ByteArray,
        lowerMs: Long,
        upperMs: Long,
    ): WatchDictionaryEmotionPage {
        if (payload.size <= 1 || payload[0].toInt() != 1) {
            throw WatchProtocolException("情绪字典格式不支持")
        }
        val roots = WatchWire.records(payload.copyOfRange(1, payload.size))
        if (singleNumber(roots, 1) != 1 ||
            singleNumber(roots, 2) != WatchDictionaryMetric.EMOTION.dictionary
        ) {
            throw WatchProtocolException("情绪字典编号或操作不匹配")
        }
        val unique = LinkedHashMap<Long, WatchEmotionSample>()
        var entries = 0
        var watermark = 0L
        for (block in roots) {
            if (block.tag != 0x83) continue
            for (entry in WatchWire.records(block.value)) {
                if (entry.tag != 0x84) continue
                entries++
                if (entries > MAX_POINTS) throw WatchProtocolException("情绪字典记录过多")
                val fields = WatchWire.records(entry.value)
                val whenMs = timestamp(fields, 5)
                if (whenMs <= 0 || whenMs > upperMs) continue
                val endMs = timestamp(fields, 6)
                    .takeIf { it in whenMs..upperMs }
                    ?: whenMs
                val revisedMs = timestamp(fields, 0x0c)
                    .takeIf { it in whenMs..upperMs }
                    ?: whenMs
                watermark = maxOf(watermark, whenMs, endMs, revisedMs)
                if (whenMs < lowerMs) continue
                val values = readValues(fields, WatchDictionaryMetric.EMOTION)
                    .associate { it.first to it.second }
                val status = values["emotion_status"]
                    ?.takeIf { it == it.roundToLong().toDouble() }
                    ?.roundToLong()
                    ?.toInt()
                val valence = values["emotion_valence"]
                    ?.takeIf { it in 0.0..100.0 }
                    ?.let { kotlin.math.round(it * 1000.0) / 1000.0 }
                val arousal = values["emotion_arousal"]
                    ?.takeIf { it in 0.0..100.0 }
                    ?.let { kotlin.math.round(it * 1000.0) / 1000.0 }
                if (status == null && valence == null && arousal == null) continue
                unique[whenMs] = WatchEmotionSample(
                    startMs = whenMs,
                    endMs = endMs,
                    status = status,
                    valence = valence,
                    arousal = arousal,
                )
            }
        }
        return WatchDictionaryEmotionPage(
            samples = unique.values.toList(),
            watermark = watermark,
            entries = entries,
        )
    }

    internal fun kindForValueType(metric: WatchDictionaryMetric, valueType: Int): String? =
        when (metric) {
            WatchDictionaryMetric.EMOTION -> when (valueType) {
                EMOTION_STATUS_TYPE -> "emotion_status"
                EMOTION_VALENCE_TYPE -> "emotion_valence"
                EMOTION_AROUSAL_TYPE -> "emotion_arousal"
                else -> null
            }
            WatchDictionaryMetric.RINGS -> when (valueType) {
                300002578, 300002182 -> "moderate_high_min"
                300002094 -> "exercise_goal_min"
                300002360 -> "active_goal_hours"
                300002312, 300002748 -> "ring_active_hours"
                300002263, 300002125 -> "calorie_goal_mcal"
                300002058 -> "step_goal"
                else -> null
            }
            else -> if (valueType == metric.valueType) metric.kind else null
        }

    internal fun normalizeValue(kind: String, value: Double): Double? = when (kind) {
        "hrv" -> {
            if (value !in 1.0..200.0) null else value.roundToLong().toDouble()
        }
        "skin_temperature" -> {
            if (value !in 20.0..42.0) null else (value * 100.0).roundToLong() / 100.0
        }
        "body_temperature" -> {
            if (value !in 34.0..42.0) null else (value * 100.0).roundToLong() / 100.0
        }
        "altitude" -> {
            if (value !in -1000.0..10000.0) null else (value * 10.0).roundToLong() / 10.0
        }
        "emotion_status" -> {
            val rounded = value.roundToLong().toDouble()
            if (rounded !in 1.0..3.0) null else rounded
        }
        "emotion_valence", "emotion_arousal" -> {
            if (value !in 0.0..100.0) null else (value * 1000.0).roundToLong() / 1000.0
        }
        "osa_level" -> {
            val rounded = value.roundToLong().toDouble()
            if (rounded !in 0.0..10.0) null else rounded
        }
        "exercise_goal_min" -> value.takeIf { it in 1.0..1440.0 && it % 1 == 0.0 }
        "active_goal_hours" -> value.takeIf { it in 1.0..24.0 && it % 1 == 0.0 }
        "ring_active_hours" -> value.takeIf { it in 0.0..24.0 && it % 1 == 0.0 }
        "calorie_goal_mcal" -> value.takeIf { it in 1000.0..20_000_000.0 }
        "step_goal" -> value.takeIf { it in 1.0..200_000.0 && it % 1 == 0.0 }
        "moderate_high_min" -> {
            val rounded = value.roundToLong().toDouble()
            if (rounded !in 0.0..1440.0) null else rounded
        }
        else -> null
    }

    private fun decodeNumericValue(raw: ByteArray, metric: WatchDictionaryMetric): Double {
        if (raw.isEmpty()) return Double.NaN
        if (raw.size == 8) return ByteBuffer.wrap(raw).double
        if (raw.size == 4) {
            val bits = ByteBuffer.wrap(raw).int
            if (metric == WatchDictionaryMetric.ALTITUDE) {
                val exp = (bits ushr 23) and 0xff
                // Small signed integers (-1000..10000) have exponent 0x00 or 0xff
                // when viewed as IEEE-754 float, whereas valid float altitudes have
                // normal exponent bits (or exact zero).
                if (bits != 0 && (exp == 0 || exp == 0xff)) {
                    return bits.toDouble()
                }
            }
            return java.lang.Float.intBitsToFloat(bits).toDouble()
        }
        if (metric == WatchDictionaryMetric.ALTITUDE && raw.size in 1..3) {
            var signed = raw[0].toInt()
            for (i in 1 until raw.size) {
                signed = (signed shl 8) or (raw[i].toInt() and 0xff)
            }
            return signed.toDouble()
        }
        return Double.NaN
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

internal object WatchCompactDictionaryWire {
    const val SERVICE = 0x37
    const val COMMAND = 0x05
    const val CAPABILITY_BIT = 307

    fun read(
        metric: WatchDictionaryMetric,
        fromMs: Long,
        untilMs: Long,
    ): WatchFields = WatchFields()
        .integer(1, metric.dictionary)
        .put(3, ByteBuffer.allocate(8).putLong(fromMs).array())
        .put(4, ByteBuffer.allocate(8).putLong(untilMs).array())
}

internal object WatchCompactDictionaryParser {
    private const val MAX_POINTS = 8192

    fun read(
        clear: WatchFields,
        metric: WatchDictionaryMetric,
        lowerMs: Long,
        upperMs: Long,
    ): WatchDictionaryPage? {
        if (clear.has(127) && clear.resultCode() != 100000) {
            return null
        }
        val dictId = WatchDictionaryWire.integerValue(clear.bytesOrEmpty(1))
        if (dictId != metric.dictionary) {
            return null
        }
        val container = clear.bytesOrEmpty(0x82)
        if (container.isEmpty()) {
            return WatchDictionaryPage(emptyList(), 0L, 0)
        }
        val body = WatchFields.parse(container)
        val startMs = unsignedLong(body.bytesOrEmpty(3))
        val intervalSec = WatchDictionaryWire.integerValue(body.bytesOrEmpty(5))
        val keysRaw = body.bytesOrEmpty(6)
        val valuesRaw = body.bytesOrEmpty(7)
        if (startMs <= 0L || keysRaw.size < 4 || keysRaw.size % 4 != 0 || valuesRaw.size < 8 || valuesRaw.size % 8 != 0) {
            return WatchDictionaryPage(emptyList(), 0L, 0)
        }
        val keyCount = keysRaw.size / 4
        val valueCount = valuesRaw.size / 8
        if (valueCount == 0 || valueCount % keyCount != 0) {
            return WatchDictionaryPage(emptyList(), 0L, 0)
        }
        val dataNum = (valueCount / keyCount).coerceAtMost(MAX_POINTS)
        val keysBuf = ByteBuffer.wrap(keysRaw)
        val matchedKeys = ArrayList<Pair<Int, String>>()
        for (k in 0 until keyCount) {
            val kind = WatchDictionaryParser.kindForValueType(metric, keysBuf.int)
            if (kind != null) matchedKeys += k to kind
        }
        if (matchedKeys.isEmpty()) {
            return WatchDictionaryPage(emptyList(), 0L, 0)
        }
        val intervalMs = if (intervalSec > 0) intervalSec.toLong() * 1000L else 60_000L
        val valuesBuf = ByteBuffer.wrap(valuesRaw)
        val stride = valueCount / keyCount
        val unique = LinkedHashMap<String, WatchDictionarySample>()
        var watermark = 0L
        for (i in 0 until dataNum) {
            val whenMs = startMs + i.toLong() * intervalMs
            if (whenMs <= 0L || whenMs > upperMs) continue
            watermark = maxOf(watermark, whenMs)
            if (whenMs < lowerMs) continue
            for ((keyIndex, kind) in matchedKeys) {
                val value = valuesBuf.getDouble((keyIndex * stride + i) * 8)
                if (!value.isFinite()) continue
                val normalized = WatchDictionaryParser.normalizeValue(kind, value) ?: continue
                unique["$kind:$whenMs"] = WatchDictionarySample(kind, whenMs, normalized)
            }
        }
        return WatchDictionaryPage(unique.values.toList(), watermark, dataNum)
    }

    private fun unsignedLong(bytes: ByteArray): Long {
        if (bytes.isEmpty() || bytes.size > 8) return 0L
        var value = 0L
        for (b in bytes) value = (value shl 8) or (b.toLong() and 0xffL)
        return value
    }
}
