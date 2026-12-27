package xyz.orachen.health.panel.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

class WatchEmotionProtocolTest {
    @Test
    fun glanceRequiresBothAnIndependentStatusAndItsMeasurementTime() {
        val now = 1_797_000_000_000L
        fun report(status: Int?, time: Long): ByteArray {
            val fields = ByteArrayOutputStream()
            fun field(id: Int, type: Int, bytes: ByteArray) {
                record(fields, 0x82, WatchFields().integer(3, id).number(4, type).put(5, bytes).encode())
            }
            field(700017363, 1, byteArrayOf(3)) // pressure, even when it happens to be in 1..3
            if (status != null) field(700017197, 1, byteArrayOf(status.toByte()))
            field(700017203, 3, ByteBuffer.allocate(8).putLong(time).array())
            val summary = WatchFields().put(0x81, fields.toByteArray()).encode()
            val file = ByteBuffer.allocate(64 + summary.size)
            file.putInt(file.capacity()).putInt(700017)
            file.position(40)
            file.put(1).put(2).putShort(summary.size.toShort())
            file.position(64)
            return file.put(summary).array()
        }
        val seconds = now / 1000 - 300
        assertEquals(0, WatchGlanceProtocol.parse(report(null, seconds), now).emotions.size)
        assertEquals(0, WatchGlanceProtocol.parse(report(2, 0), now).emotions.size)
        assertEquals(0, WatchGlanceProtocol.parse(report(9, seconds), now).emotions.size)
        val sample = WatchGlanceProtocol.parse(report(2, seconds), now).emotions.single()
        assertEquals(2, sample.status)
        assertEquals(seconds * 1000, sample.startMs)
        assertEquals(sample, WatchGlanceProtocol.parse(report(2, seconds * 1000), now).emotions.single())
    }

    @Test
    fun reportTemperaturesUseTenthsAndDoNotRequireEmotion() {
        val seconds = 1_800_000_000
        fun report(format: Int, summary: ByteArray) = ByteBuffer.allocate(64 + summary.size).apply {
            putInt(capacity()).putInt(700017)
            position(32)
            putInt(seconds).putInt(seconds + 20).put(1).put(format.toByte()).putShort(summary.size.toShort())
            position(64)
            put(summary)
        }.array()
        val fields = ByteArrayOutputStream()
        record(fields, 0x82, WatchFields().integer(3, 700017287).number(4, 4).integer(5, 317).encode())
        record(fields, 0x82, WatchFields().integer(3, 700017542).number(4, 6)
            .put(5, ByteBuffer.allocate(8).putDouble(365.0).array()).encode())
        val tlv = report(2, WatchFields().put(0x81, fields.toByteArray()).encode())
        val start = seconds * 1000L
        val readings = WatchGlanceProtocol.parse(tlv, start + 60_000).temperatures
        assertEquals(listOf(WatchDictionarySample("skin_temperature", start, 31.7),
            WatchDictionarySample("body_temperature", start, 36.5)), readings)
        val json = report(1, """{"skinTemperature":317,"bodyTemperature":0,"emotionStatus":1}""".toByteArray())
        val partial = WatchGlanceProtocol.parse(json, start + 60_000)
        assertEquals(readings.first(), partial.temperatures.single())
        assertEquals(0, partial.emotions.size)
        assertEquals(0, WatchGlanceProtocol.parse(json, start - 1).temperatures.size)
    }

    @Test
    fun enablesOnlyTheHuaweiEmotionDataSyncPackage() {
        val request = WatchEmotionProtocol.enableRequest()
        assertEquals(
            "hw.health.emotion",
            String(request.requireBytes(1), StandardCharsets.UTF_8),
        )
        assertEquals(
            "hw.watch.health.emotion",
            String(request.requireBytes(2), StandardCharsets.UTF_8),
        )
        val list = WatchWire.records(request.requireBytes(0x83))
        val config = WatchFields.parse(list.single { it.tag == 0x84 }.value)
        assertEquals(
            WatchEmotionProtocol.CONFIG_ID,
            WatchDictionaryWire.integerValue(config.bytesOrEmpty(5)),
        )
        assertEquals(1, config.unsigned(6, -1))
        assertEquals(1, WatchFields.parse(config.requireBytes(7)).unsigned(1, -1))
    }

    @Test
    fun parsesWhitelistedGlanceMeasurementsWithIndependentTimestamps() {
        val seconds = 1_800_000_000
        val summary = """
            {
              "averageHeartRate":72,
              "heartRateVariability":44,
              "hrvTimestamp":${seconds - 60},
              "bloodOxygen":98,
              "pressure":31,
              "heartType":2,
              "heartResult":1,
              "arrhythmiaTotal":3,
              "arrhythmiaRule":1,
              "arrhythmiaAfPrem":0,
              "arrhythmiaAfAtrial":0,
              "sleepApneaGrade":2,
              "sleepApneaTimestamp":${seconds - 120},
              "systolicPressure":120.5,
              "diastolicPressure":80,
              "bpheartRate":71,
              "emotionStatus":2,
              "emotionTimestamp":${seconds - 30}
            }
        """.trimIndent().toByteArray()
        val file = ByteBuffer.allocate(64 + summary.size).apply {
            putInt(capacity()).putInt(700017)
            position(32)
            putInt(seconds).putInt(seconds + 20).put(1).put(1).putShort(summary.size.toShort())
            position(64)
            put(summary)
        }.array()
        val parsed = WatchGlanceProtocol.parse(file, seconds * 1000L + 60_000)
        val record = parsed.records.single()
        assertEquals(72.0, record.fields["averageHeartRate"]!!, 0.0)
        assertEquals(44.0, record.fields["heartRateVariability"]!!, 0.0)
        assertEquals(98.0, record.fields["bloodOxygen"]!!, 0.0)
        assertEquals(31.0, record.fields["pressure"]!!, 0.0)
        assertEquals(120.5, record.fields["systolicPressure"]!!, 0.0)
        assertEquals(80.0, record.fields["diastolicPressure"]!!, 0.0)
        assertEquals(3.0, record.fields["arrhythmiaTotal"]!!, 0.0)
        assertEquals((seconds - 60) * 1000L, record.timestamps["hrvTimestamp"])
        assertEquals((seconds - 120) * 1000L, record.timestamps["sleepApneaTimestamp"])
        assertEquals((seconds - 30) * 1000L, parsed.emotions.single().startMs)

        val negative = """{"systolicPressure":-1,"diastolicPressure":-1}""".toByteArray()
        val negativeFile = ByteBuffer.allocate(64 + negative.size).apply {
            putInt(capacity()).putInt(700017)
            position(32)
            putInt(seconds).putInt(seconds + 20).put(1).put(1).putShort(negative.size.toShort())
            position(64)
            put(negative)
        }.array()
        val unavailable = WatchGlanceProtocol.parse(negativeFile, seconds * 1000L + 60_000)
        assertTrue("systolicPressure" in unavailable.unavailable)
        assertTrue("diastolicPressure" in unavailable.unavailable)
        assertTrue(unavailable.records.isEmpty())
    }

    @Test
    fun readsIndependentEmotionStatusValenceAndArousalFields() {
        val start = 1_797_000_000_000L
        val end = start + 300_000L
        val payload = WatchCrypto.concat(byteArrayOf(1), emotionBody(start, end))
        val page = WatchDictionaryParser.readEmotion(payload, start - 1, end + 1)
        val sample = page.samples.single()
        assertNotNull(sample)
        assertEquals(start, sample.startMs)
        assertEquals(end, sample.endMs)
        assertEquals(3, sample.status)
        assertEquals(76.5, sample.valence!!, 0.001)
        assertEquals(41.25, sample.arousal!!, 0.001)
    }

    @Test
    fun leavesUnknownEmotionCategoriesEmptyInsteadOfInventingOne() {
        val start = 1_797_000_000_000L
        val end = start + 300_000L
        val payload = WatchCrypto.concat(byteArrayOf(1), emotionBody(start, end, status = 9.0))
        val sample = WatchDictionaryParser.readEmotion(payload, start - 1, end + 1).samples.single()
        assertNull(sample.status)
        assertEquals(76.5, sample.valence!!, 0.001)
    }

    private fun emotionBody(start: Long, end: Long, status: Double = 3.0): ByteArray {
        val values = ByteArrayOutputStream()
        listOf(
            500031195 to status,
            500031347 to 76.5,
            500031842 to 41.25,
        ).forEach { (type, value) ->
            val item = WatchFields()
                .put(9, compact(type))
                .put(10, ByteBuffer.allocate(8).putDouble(value).array())
                .encode()
            record(values, 0x88, item)
        }
        val entry = ByteArrayOutputStream().also {
            record(it, 0x05, ByteBuffer.allocate(8).putLong(start).array())
            record(it, 0x06, ByteBuffer.allocate(8).putLong(end).array())
            record(it, 0x0c, ByteBuffer.allocate(8).putLong(end).array())
            record(it, 0x87, values.toByteArray())
        }.toByteArray()
        val block = ByteArrayOutputStream().also { record(it, 0x84, entry) }.toByteArray()
        return ByteArrayOutputStream().also {
            record(it, 0x01, byteArrayOf(1))
            record(it, 0x02, compact(500031))
            record(it, 0x83, block)
        }.toByteArray()
    }

    private fun compact(value: Int): ByteArray {
        val bytes = ByteBuffer.allocate(4).putInt(value).array()
        var offset = 0
        while (offset < bytes.size - 1 && bytes[offset].toInt() == 0) offset++
        return bytes.copyOfRange(offset, bytes.size)
    }

    private fun record(output: ByteArrayOutputStream, tag: Int, value: ByteArray) {
        output.write(tag)
        var length = value.size
        val prefix = ArrayList<Int>()
        if (length >= 128) {
            prefix += 0x80 or ((length ushr 7) and 0x7f)
            length = length and 0x7f
        }
        prefix.forEach(output::write)
        output.write(length)
        output.write(value)
    }
}
