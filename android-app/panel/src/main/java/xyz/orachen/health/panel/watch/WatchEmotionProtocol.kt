package xyz.orachen.health.panel.watch

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * Huawei DataSync config command used to let a compatible watch record emotional state.
 * This is independent from automatic stress measurement.
 */
internal object WatchEmotionProtocol {
    const val SERVICE = 0x37
    const val COMMAND = 0x01
    const val CONFIG_ID = 900500028

    private val SOURCE_PACKAGE = "hw.health.emotion".toByteArray(StandardCharsets.UTF_8)
    private val WATCH_PACKAGE = "hw.watch.health.emotion".toByteArray(StandardCharsets.UTF_8)

    fun enableRequest(): WatchFields {
        val config = WatchFields()
            .put(5, WatchDictionaryWire.compactInteger(CONFIG_ID))
            .number(6, 1)
            .put(7, WatchFields().number(1, 1).encode())
            .encode()
        val configList = WatchFields().put(0x84, config).encode()
        return WatchFields()
            .put(1, SOURCE_PACKAGE)
            .put(2, WATCH_PACKAGE)
            .put(0x83, configList)
    }
}

internal data class WatchGlanceReport(
    val emotions: List<WatchEmotionSample> = emptyList(),
    val temperatures: List<WatchDictionarySample> = emptyList(),
    val fieldsPresent: Set<String> = emptySet(),
)

/** Temperatures use the report start, while emotion has its own timestamp. */
internal object WatchGlanceProtocol {
    const val DICTIONARY = 700017
    private const val STATUS = 700017197
    private const val TIMESTAMP = 700017203

    private const val SKIN = 700017287
    private const val BODY = 700017542
    private val keys = mapOf(
        STATUS to "emotionStatus", TIMESTAMP to "emotionTimestamp",
        SKIN to "skinTemperature", BODY to "bodyTemperature",
    )

    fun parse(file: ByteArray, nowMs: Long): WatchGlanceReport {
        val input = ByteBuffer.wrap(file)
        if (file.size < 32 || input.int != file.size || input.int != DICTIONARY) {
            throw WatchProtocolException("微体检报告头不匹配")
        }
        input.position(32)
        val result = linkedMapOf<Long, WatchEmotionSample>()
        val temperatures = linkedMapOf<Pair<String, Long>, WatchDictionarySample>()
        val present = mutableSetOf<String>()
        var entries = 0
        while (input.hasRemaining()) {
            if (input.remaining() < 32 || ++entries > 512) throw WatchProtocolException("微体检报告条目异常")
            val startMs = (input.int.toLong() and 0xffffffffL) * 1000L
            input.int // report end
            val version = input.get().toInt()
            val format = input.get().toInt()
            val size = input.short.toInt() and 0xffff
            val detail = input.int
            input.position(input.position() + 16)
            if (detail < 0 || size + detail.toLong() > input.remaining()) {
                throw WatchProtocolException("微体检报告长度越界")
            }
            val summary = ByteArray(size)
            input.get(summary)
            input.position(input.position() + detail)
            if (version != 1 || format !in 1..2 || size == 0) continue
            val fields = mutableMapOf<Int, Double>()
            if (format == 1) {
                val json = runCatching { org.json.JSONObject(String(summary, Charsets.UTF_8)) }.getOrNull()
                    ?: throw WatchProtocolException("微体检摘要格式异常")
                for ((id, key) in keys) {
                    json.opt(key)?.toString()?.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { fields[id] = it }
                }
            } else for (container in WatchWire.records(summary)) {
                if (container.tag and 0x80 == 0) continue
                for (item in WatchWire.records(container.value)) {
                    if (item.tag and 0x80 == 0) continue
                    val value = WatchFields.parse(item.value)
                    val id = value.intValue(3, -1)
                    if (id !in keys) continue
                    val raw = value.bytesOrEmpty(5)
                    if (raw.size !in 1..8) continue
                    val number = when (value.unsigned(4, -1)) {
                        1, 2, 3, 4 -> raw.fold(0L) { n, b -> (n shl 8) or (b.toLong() and 255) }.toDouble()
                        6 -> if (raw.size == 8) ByteBuffer.wrap(raw).double.takeIf { it.isFinite() } else null
                        else -> null
                    } ?: continue
                    fields[id] = number
                }
            }
            fun temperature(id: Int, metric: WatchDictionaryMetric, minimum: Double) {
                // Only the 700017 summary uses tenths of a degree.
                val celsius = (fields[id] ?: return) / 10.0
                present += metric.kind
                if (startMs in 946684800000L..nowMs && celsius in minimum..42.0) {
                    temperatures[metric.kind to startMs] = WatchDictionarySample(metric.kind, startMs, celsius)
                }
            }
            temperature(SKIN, WatchDictionaryMetric.WRIST_TEMPERATURE, 20.0)
            temperature(BODY, WatchDictionaryMetric.BODY_TEMPERATURE, 34.0)
            if (STATUS in fields) present += "emotion"
            val timestamp = fields[TIMESTAMP]?.takeIf { it % 1.0 == 0.0 }?.toLong() ?: continue
            val ms = if (timestamp in 946684800L..(nowMs / 1000)) timestamp * 1000 else timestamp
            val status = fields[STATUS]
            if (status == null || status !in 1.0..3.0 || status % 1.0 != 0.0 || ms !in 946684800000L..nowMs) continue
            result[ms] = WatchEmotionSample(ms, ms, status.toInt(), null, null)
        }
        return WatchGlanceReport(result.values.toList(), temperatures.values.toList(), present)
    }
}
