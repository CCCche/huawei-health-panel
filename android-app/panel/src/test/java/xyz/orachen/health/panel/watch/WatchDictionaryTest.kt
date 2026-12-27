package xyz.orachen.health.panel.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

class WatchDictionaryTest {
    @Test
    fun parsesHrvDictionaryPageAndWatermark() {
        val whenMs = 1_800_000_000_000L
        val payload = dictionaryPage(
            metric = WatchDictionaryMetric.HRV,
            timestamp = whenMs,
            revised = whenMs + 5000,
            valueBytes = ByteBuffer.allocate(8).putDouble(54.0).array(),
        )
        assertEquals(500044, WatchDictionaryParser.replyDictionary(payload))
        val page = WatchDictionaryParser.read(
            payload,
            WatchDictionaryMetric.HRV,
            lowerMs = whenMs - 1000,
            upperMs = whenMs + 10_000,
        )
        assertEquals(1, page.entries)
        assertEquals(whenMs + 5000, page.watermark)
        assertEquals("hrv", page.samples.single().metric)
        assertEquals(54.0, page.samples.single().value, 0.0)
    }

    @Test
    fun parsesWristTemperatureAndRejectsWrongDictionaryClass() {
        val whenMs = 1_800_000_000_000L
        val payload = dictionaryPage(
            metric = WatchDictionaryMetric.WRIST_TEMPERATURE,
            timestamp = whenMs,
            revised = whenMs,
            valueBytes = ByteBuffer.allocate(4).putFloat(32.1f).array(),
        )
        val page = WatchDictionaryParser.read(
            payload,
            WatchDictionaryMetric.WRIST_TEMPERATURE,
            lowerMs = whenMs - 1000,
            upperMs = whenMs + 1000,
        )
        assertEquals(32.1, page.samples.single().value, 0.01)
        org.junit.Assert.assertThrows(WatchProtocolException::class.java) {
            WatchDictionaryParser.read(
                payload,
                WatchDictionaryMetric.HRV,
                lowerMs = whenMs - 1000,
                upperMs = whenMs + 1000,
            )
        }
    }

    @Test
    fun parsesFixedEndpointAcknowledgement() {
        val fields = WatchFields()
            .number(1, WatchDictionaryWire.ACK)
            .put(2, byteArrayOf(0, 1))
            .put(3, "hw.watch.health.filesync".toByteArray(StandardCharsets.UTF_8))
            .put(
                4,
                "com.huawei.health".toByteArray(StandardCharsets.UTF_8),
            )
            .integer(8, WatchDictionaryWire.AVAILABLE)
        val reply = WatchDictionaryWire.parse(fields)
        assertNotNull(reply)
        assertEquals(WatchDictionaryWire.ACK, reply!!.type)
        assertEquals(1, reply.sequence)
        assertEquals(WatchDictionaryWire.AVAILABLE, reply.code)
    }

    @Test
    fun rejectedDictionaryEnvelopesAreClassifiedWithoutIncludingTheirPayloads() {
        fun envelope(
            source: String = "hw.watch.health.filesync",
            destination: String = "hw.unitedevice.datadictionarysync",
            type: Int = WatchDictionaryWire.DATA,
        ) = WatchFields()
            .number(1, type)
            .put(2, byteArrayOf(0, 1))
            .put(3, source.toByteArray(StandardCharsets.UTF_8))
            .put(4, destination.toByteArray(StandardCharsets.UTF_8))
            .put(6, "DifferentModule".toByteArray(StandardCharsets.UTF_8))

        assertEquals("fingerprint", WatchDictionaryWire.rejectionReason(envelope()))
        assertEquals(
            "foreign_source",
            WatchDictionaryWire.rejectionReason(envelope(source = "other.module")),
        )
        assertEquals(
            "foreign_destination",
            WatchDictionaryWire.rejectionReason(envelope(destination = "other.module")),
        )
        assertEquals(
            "type_4",
            WatchDictionaryWire.rejectionReason(
                envelope(type = 4).put(6, "UniteDeviceManagement".toByteArray(StandardCharsets.UTF_8)),
            ),
        )
    }

    @Test
    fun pointDictionaryRequestsCarryTheRealtimeMarkerForTemperatureToo() {
        val request = WatchDictionaryWire.read(
            7,
            WatchDictionaryMetric.WRIST_TEMPERATURE,
            1_800_000_000_000L,
            1_800_086_400_000L,
        )
        val body = request.requireBytes(7)
        assertEquals(1, body[0].toInt())
        val range = WatchWire.records(body.copyOfRange(1, body.size))
        val dictionary = range.single { it.tag == 2 }.value.fold(0) { value, byte ->
            (value shl 8) or (byte.toInt() and 0xff)
        }
        assertEquals(WatchDictionaryMetric.WRIST_TEMPERATURE.dictionary, dictionary)
        assertEquals(1, range.single { it.tag == 0x0d }.value.single().toInt())
    }

    @Test
    fun ringsUseActualMinutesNotTheExerciseGoal() {
        val metric = WatchDictionaryMetric.RINGS
        val at = 1_797_000_000_000L
        fun parse(id: Int): List<WatchDictionarySample> {
            val page = dictionaryPage(metric, at, at, ByteBuffer.allocate(8).putDouble(17.0).array(), id)
            return WatchDictionaryParser.read(page, metric, at - 1, at + 1).samples
        }
        assertEquals("exercise_goal_min", parse(300002094).single().metric)
        assertEquals("ring_active_hours", parse(300002312).single().metric)
        assertEquals("active_goal_hours", parse(300002360).single().metric)
        assertEquals("moderate_high_min", parse(300002578).single().metric)
        assertEquals(0, parse(300002242).size)
        assertEquals(17.0, parse(300002578).single().value, 0.0)
    }

    @Test
    fun parsesCompactDictionaryAltitudePage() {
        val startMs = 1_798_090_000_000L
        val keys = ByteBuffer.allocate(4).putInt(WatchDictionaryMetric.ALTITUDE.valueType).array()
        val values = ByteBuffer.allocate(16).putDouble(18.5).putDouble(21.2).array()
        val body = WatchFields()
            .put(3, ByteBuffer.allocate(8).putLong(startMs).array())
            .integer(5, 60)
            .put(6, keys)
            .put(7, values)
            .encode()
        val response = WatchFields()
            .integer(1, WatchDictionaryMetric.ALTITUDE.dictionary)
            .put(0x82, body)
        val page = WatchCompactDictionaryParser.read(
            response,
            WatchDictionaryMetric.ALTITUDE,
            startMs - 60_000L,
            startMs + 300_000L,
        )
        assertNotNull(page)
        assertEquals(2, page!!.entries)
        assertEquals(2, page.samples.size)
        assertEquals("altitude", page.samples[0].metric)
        assertEquals(startMs, page.samples[0].startMs)
        assertEquals(18.5, page.samples[0].value, 0.01)
        assertEquals(startMs + 60_000L, page.samples[1].startMs)
        assertEquals(21.2, page.samples[1].value, 0.01)
        assertEquals(startMs + 60_000L, page.watermark)
    }

    private fun dictionaryPage(
        metric: WatchDictionaryMetric,
        timestamp: Long,
        revised: Long,
        valueBytes: ByteArray,
        valueType: Int = metric.valueType,
    ): ByteArray {
        val valueItem = WatchFields()
            .put(9, ByteBuffer.allocate(4).putInt(valueType).array())
            .put(10, valueBytes)
            .encode()
        val values = ByteArrayOutputStream().also {
            record(it, 0x88, valueItem)
        }.toByteArray()
        val entry = ByteArrayOutputStream().also {
            record(it, 0x05, ByteBuffer.allocate(8).putLong(timestamp).array())
            record(it, 0x06, ByteBuffer.allocate(8).putLong(timestamp).array())
            record(it, 0x0c, ByteBuffer.allocate(8).putLong(revised).array())
            record(it, 0x87, values)
        }.toByteArray()
        val block = ByteArrayOutputStream().also {
            record(it, 0x84, entry)
        }.toByteArray()
        val body = ByteArrayOutputStream().also {
            record(it, 0x01, byteArrayOf(1))
            record(it, 0x02, compact(metric.dictionary))
            record(it, 0x83, block)
        }.toByteArray()
        return byteArrayOf(1) + body
    }

    private fun compact(value: Int): ByteArray {
        val bytes = ByteBuffer.allocate(4).putInt(value).array()
        var offset = 0
        while (offset < bytes.size - 1 && bytes[offset].toInt() == 0) offset++
        return bytes.copyOfRange(offset, bytes.size)
    }

    private fun record(output: ByteArrayOutputStream, tag: Int, value: ByteArray) {
        output.write(tag)
        output.write(value.size and 0x7f)
        output.write(value)
    }
}
