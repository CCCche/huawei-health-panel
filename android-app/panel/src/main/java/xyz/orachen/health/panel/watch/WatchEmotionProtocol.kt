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
    val records: List<WatchGlanceRecord> = emptyList(),
    val unavailable: Set<String> = emptySet(),
)

internal data class WatchGlanceRecord(
    val startMs: Long,
    val fields: Map<String, Double>,
    val timestamps: Map<String, Long> = emptyMap(),
)

/** Temperatures use the report start, while emotion has its own timestamp. */
internal object WatchGlanceProtocol {
    const val DICTIONARY = 700017
    private const val STATUS = 700017197
    private const val TIMESTAMP = 700017203

    private const val AVERAGE_HEART_RATE = 700017999
    private const val HRV = 700017706
    private const val HRV_TIMESTAMP = 700017530
    private const val BLOOD_OXYGEN = 700017750
    private const val SKIN = 700017287
    private const val BODY = 700017542
    private const val PRESSURE = 700017363
    private const val HEART_TYPE = 700017360
    private const val HEART_RESULT = 700017869
    private const val ARRHYTHMIA_TOTAL = 700017115
    private const val ARRHYTHMIA_RULE = 700017189
    private const val ARRHYTHMIA_AF_PREM = 700017186
    private const val ARRHYTHMIA_AF_ATRIAL = 700017175
    private const val SLEEP_APNEA_GRADE = 700017509
    private const val SLEEP_APNEA_TIMESTAMP = 700017928
    private const val SYSTOLIC = 700017237
    private const val DIASTOLIC = 700017713
    private const val BP_HEART_RATE = 700017288
    private val keys = mapOf(
        STATUS to "emotionStatus", TIMESTAMP to "emotionTimestamp",
        SKIN to "skinTemperature", BODY to "bodyTemperature",
        AVERAGE_HEART_RATE to "averageHeartRate",
        HRV to "heartRateVariability",
        HRV_TIMESTAMP to "hrvTimestamp",
        BLOOD_OXYGEN to "bloodOxygen",
        PRESSURE to "pressure",
        HEART_TYPE to "heartType",
        HEART_RESULT to "heartResult",
        ARRHYTHMIA_TOTAL to "arrhythmiaTotal",
        ARRHYTHMIA_RULE to "arrhythmiaRule",
        ARRHYTHMIA_AF_PREM to "arrhythmiaAfPrem",
        ARRHYTHMIA_AF_ATRIAL to "arrhythmiaAfAtrial",
        SLEEP_APNEA_GRADE to "sleepApneaGrade",
        SLEEP_APNEA_TIMESTAMP to "sleepApneaTimestamp",
        SYSTOLIC to "systolicPressure",
        DIASTOLIC to "diastolicPressure",
        BP_HEART_RATE to "bpheartRate",
    )

    fun parse(file: ByteArray, nowMs: Long): WatchGlanceReport {
        val input = ByteBuffer.wrap(file)
        if (file.size < 32 || input.int != file.size || input.int != DICTIONARY) {
            throw WatchProtocolException("微体检报告头不匹配")
        }
        input.position(32)
        val result = linkedMapOf<Long, WatchEmotionSample>()
        val temperatures = linkedMapOf<Pair<String, Long>, WatchDictionarySample>()
        val records = ArrayList<WatchGlanceRecord>()
        val present = mutableSetOf<String>()
        val unavailable = mutableSetOf<String>()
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
            fun value(
                id: Int,
                name: String,
                range: ClosedFloatingPointRange<Double>,
                integer: Boolean = false,
            ): Double? {
                if (id !in fields) return null
                present += name
                val raw = fields[id] ?: return null
                if (raw < 0.0) {
                    unavailable += name
                    return null
                }
                return raw.takeIf {
                    it.isFinite() && it in range && (!integer || it % 1.0 == 0.0)
                }
            }
            fun timestamp(id: Int, name: String): Long? {
                if (id !in fields) return null
                present += name
                val raw = fields[id] ?: return null
                if (raw % 1.0 != 0.0) return null
                val number = raw.toLong()
                return when {
                    number in 946_684_800L..(nowMs / 1000) -> number * 1000
                    number in 946_684_800_000L..nowMs -> number
                    else -> null
                }
            }
            val normalized = linkedMapOf<String, Double>()
            value(AVERAGE_HEART_RATE, "averageHeartRate", 1.0..250.0, true)
                ?.let { normalized["averageHeartRate"] = it }
            value(HRV, "heartRateVariability", 1.0..1000.0, true)
                ?.let { normalized["heartRateVariability"] = it }
            value(BLOOD_OXYGEN, "bloodOxygen", 50.0..100.0, true)
                ?.let { normalized["bloodOxygen"] = it }
            value(PRESSURE, "pressure", 0.0..100.0, true)
                ?.let { normalized["pressure"] = it }
            value(HEART_TYPE, "heartType", 0.0..100_000.0, true)
                ?.let { normalized["heartType"] = it }
            value(HEART_RESULT, "heartResult", 0.0..100_000.0, true)
                ?.let { normalized["heartResult"] = it }
            value(ARRHYTHMIA_TOTAL, "arrhythmiaTotal", 0.0..100_000.0, true)
                ?.let { normalized["arrhythmiaTotal"] = it }
            value(ARRHYTHMIA_RULE, "arrhythmiaRule", 0.0..100_000.0, true)
                ?.let { normalized["arrhythmiaRule"] = it }
            value(ARRHYTHMIA_AF_PREM, "arrhythmiaAfPrem", 0.0..100_000.0, true)
                ?.let { normalized["arrhythmiaAfPrem"] = it }
            value(ARRHYTHMIA_AF_ATRIAL, "arrhythmiaAfAtrial", 0.0..100_000.0, true)
                ?.let { normalized["arrhythmiaAfAtrial"] = it }
            value(SLEEP_APNEA_GRADE, "sleepApneaGrade", 0.0..1000.0, true)
                ?.let { normalized["sleepApneaGrade"] = it }
            // The Industry SDK exports these two fields as doubles.
            value(SYSTOLIC, "systolicPressure", 50.0..260.0)
                ?.let { normalized["systolicPressure"] = it }
            value(DIASTOLIC, "diastolicPressure", 30.0..180.0)
                ?.let { normalized["diastolicPressure"] = it }
            value(BP_HEART_RATE, "bpheartRate", 1.0..250.0, true)
                ?.let { normalized["bpheartRate"] = it }
            val normalizedTimes = linkedMapOf<String, Long>()
            timestamp(HRV_TIMESTAMP, "hrvTimestamp")?.let { normalizedTimes["hrvTimestamp"] = it }
            timestamp(SLEEP_APNEA_TIMESTAMP, "sleepApneaTimestamp")
                ?.let { normalizedTimes["sleepApneaTimestamp"] = it }
            if (
                startMs in 946_684_800_000L..nowMs &&
                (normalized.isNotEmpty() || normalizedTimes.isNotEmpty())
            ) {
                records += WatchGlanceRecord(startMs, normalized, normalizedTimes)
            }
            if (STATUS in fields) present += "emotion"
            val ms = timestamp(TIMESTAMP, "emotionTimestamp") ?: continue
            val status = fields[STATUS]
            if (status == null || status !in 1.0..3.0 || status % 1.0 != 0.0 || ms !in 946684800000L..nowMs) continue
            result[ms] = WatchEmotionSample(ms, ms, status.toInt(), null, null)
        }
        return WatchGlanceReport(
            result.values.toList(),
            temperatures.values.toList(),
            present,
            records.distinctBy { it.startMs },
            unavailable,
        )
    }
}
