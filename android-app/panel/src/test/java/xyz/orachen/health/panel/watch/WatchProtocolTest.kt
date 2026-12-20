package xyz.orachen.health.panel.watch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException

class WatchProtocolTest {
    @Test
    fun framesAndChecksumMatchKnownProtocolVector() {
        val output = ByteArrayOutputStream()
        WatchWire.write(
            output,
            244,
            WatchCrypto.decodeHex("01010100020003000400"),
        )
        assertEquals(
            "5A000B0001010100020003000400F13B",
            WatchCrypto.hex(output.toByteArray()),
        )
        val damaged = output.toByteArray()
        damaged[8] = (damaged[8].toInt() xor 1).toByte()
        assertThrows(WatchProtocolException::class.java) {
            WatchWire.read(DataInputStream(ByteArrayInputStream(damaged)))
        }
    }

    @Test
    fun longFieldsRoundTripThroughFragmentationAndRejectLostParts() {
        val payload = ByteArray(2600) { ((it * 37 + 11) and 0xff).toByte() }
        val packet = WatchCrypto.concat(
            byteArrayOf(1, 40),
            WatchFields().put(1, payload).encode(),
        )
        val output = ByteArrayOutputStream()
        WatchWire.write(output, 1022, packet)
        val encoded = output.toByteArray()
        val decoded = WatchWire.read(DataInputStream(ByteArrayInputStream(encoded)))
        assertArrayEquals(
            payload,
            WatchFields.parse(decoded.copyOfRange(2, decoded.size)).requireBytes(1),
        )

        val missingMiddle = WatchCrypto.concat(
            encoded.copyOfRange(0, 1022),
            encoded.copyOfRange(2044, encoded.size),
        )
        assertThrows(WatchProtocolException::class.java) {
            WatchWire.read(DataInputStream(ByteArrayInputStream(missingMiddle)))
        }
        assertThrows(EOFException::class.java) {
            WatchWire.read(
                DataInputStream(
                    ByteArrayInputStream(encoded.copyOfRange(0, encoded.size - 1)),
                ),
            )
        }
    }

    @Test
    fun taggedFieldsUseVariableLengthEncodingAndFailClosed() {
        val fields = WatchFields()
            .put(1, ByteArray(127) { it.toByte() })
            .put(2, ByteArray(128) { (it * 3).toByte() })
            .put(3, ByteArray(16384) { (it * 5).toByte() })
            .put(4)
        val encoded = fields.encode()
        val decoded = WatchFields.parse(encoded)
        assertArrayEquals(encoded, decoded.encode())
        assertEquals(0, decoded.bytesOrEmpty(4).size)
        assertFalse(decoded.has(5))

        assertThrows(WatchProtocolException::class.java) {
            WatchFields.parse(byteArrayOf(1, 1, 0x55, 1, 1, 0x66))
        }
        assertThrows(WatchProtocolException::class.java) {
            WatchFields.parse(byteArrayOf(1, 0x7f, 0x00))
        }
    }

    @Test
    fun batteryAndCapabilitiesRejectAmbiguousOrWrongSizedAnswers() {
        assertEquals(
            WatchBattery(75, true),
            WatchSession.parseBattery(WatchFields().number(1, 75).number(3, 1)),
        )
        assertEquals(
            WatchBattery(0, false),
            WatchSession.parseBattery(
                WatchFields().number(1, 0).integer(127, 100000),
            ),
        )
        assertThrows(WatchProtocolException::class.java) {
            WatchSession.parseBattery(
                WatchFields().number(1, 0).integer(127, 100004),
            )
        }
        assertThrows(WatchProtocolException::class.java) {
            WatchSession.parseBattery(WatchFields().number(1, 101))
        }

        val bits = ByteArray(32).also {
            for (index in listOf(56, 235, 29, 226)) {
                it[index / 8] = (it[index / 8].toInt() or (1 shl (index % 8))).toByte()
            }
        }
        val capabilities = WatchCapabilities(bits)
        assertTrue(capabilities.supports(56))
        assertTrue(capabilities.supports(235))
        assertFalse(capabilities.supports(142))
        val summary = capabilities.supportedSummary()
        assertTrue(summary.contains("双通道"))
        assertTrue(summary.contains("日间 HRV"))
        assertTrue(summary.contains("腕温"))
        assertTrue(summary.contains("心电图扩展"))
    }

    @Test
    fun nestedRecordsKeepBoundaries() {
        val encoded = WatchFields()
            .put(0x81, WatchFields().number(2, 1).number(3, 0x35).encode())
            .encode()
        val records = WatchWire.records(encoded)
        assertEquals(1, records.size)
        assertEquals(0x81, records[0].tag)
        assertEquals(1, WatchFields.parse(records[0].value).unsigned(2, -1))
    }
}
