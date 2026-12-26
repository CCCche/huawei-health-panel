package xyz.orachen.health.panel.watch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream

class WatchMusicProtocolTest {
    @Test
    fun parsesGadgetbridgeControlButtonFrames() {
        assertEquals(
            WatchMusicProtocol.Button.PLAY,
            parseFrame("5a 00 06 00 25 03 01 01 01 e6 85").button,
        )
        assertEquals(
            WatchMusicProtocol.Button.PREVIOUS,
            parseFrame("5a 00 06 00 25 03 01 01 03 c6 c7").button,
        )
        assertEquals(
            WatchMusicProtocol.Button.NEXT,
            parseFrame("5a 00 06 00 25 03 01 01 04 b6 20").button,
        )
        val unknown = parseFrame("5a 00 06 00 25 03 01 01 ff e8 54")
        assertNull(unknown.button)
        assertEquals(255, unknown.rawCode)
    }

    @Test
    fun handlesVolumeAndEmptyFramesLikeReferenceClient() {
        val combined = parseFrame("5a 00 09 00 25 03 01 01 01 02 01 42 95 9a")
        assertEquals(WatchMusicProtocol.Button.PLAY, combined.button)
        assertEquals(0x42, combined.volume)

        val volumeFrame = WatchWire.read(
            DataInputStream(ByteArrayInputStream(hex("5a 00 06 00 25 03 02 01 42 c7 72"))),
        )
        val volumeOnly = WatchFields.parse(volumeFrame.copyOfRange(2, volumeFrame.size))
        assertNull(WatchMusicProtocol.parseControl(volumeOnly.encode()))
        assertNull(WatchMusicProtocol.parseControl(byteArrayOf(0x25, 0x03)))
    }

    @Test
    fun encodesAckMatchingReferenceTlvAndWireCrc() {
        val ack = WatchMusicProtocol.ackFields().encode()
        assertArrayEquals(hex("7f 04 00 01 86 a0"), ack)

        val expectedRaw = hex("5a 00 09 00 25 03 7f 04 00 01 86 a0")
        val crc = WatchWire.crc16(expectedRaw)
        val output = ByteArrayOutputStream()
        WatchWire.write(
            output,
            244,
            byteArrayOf(0x25, 0x03) + ack,
        )
        val expectedFrame = expectedRaw + byteArrayOf((crc ushr 8).toByte(), crc.toByte())
        assertArrayEquals(expectedFrame, output.toByteArray())
    }

    @Test
    fun readsReferenceStatusAndMusicInfoAckFrames() {
        for (hexFrame in listOf(
            "5a 00 09 00 25 01 7f 04 00 01 86 a0 63 96",
            "5a 00 09 00 25 02 7f 04 00 01 86 a0 bb 14",
        )) {
            val frame = WatchWire.read(DataInputStream(ByteArrayInputStream(hex(hexFrame))))
            assertEquals(0x25, frame[0].toInt() and 0xff)
            val fields = WatchFields.parse(frame.copyOfRange(2, frame.size))
            assertEquals(WatchMusicProtocol.SUCCESS_CODE, fields.resultCode())
        }
    }

    @Test
    fun buildsMusicInfoFieldsInReferenceOrder() {
        val fields = WatchMusicProtocol.musicInfoFields("周杰伦", "晴天\n", 3, 15, 7)
        val encoded = fields.encode()
        val expectedPrefix = byteArrayOf(1) +
            byteArrayOf(9) + "周杰伦".toByteArray(Charsets.UTF_8)
        assertEquals(0x02, encoded[expectedPrefix.size].toInt() and 0xff)
        val reparsed = WatchFields.parse(encoded)
        assertEquals("周杰伦", String(reparsed.bytesOrEmpty(1), Charsets.UTF_8))
        assertEquals("晴天", String(reparsed.bytesOrEmpty(2), Charsets.UTF_8).trim())
        assertEquals(3, reparsed.unsigned(3, -1))
        assertEquals(15, reparsed.unsigned(4, -1))
        assertEquals(7, reparsed.unsigned(5, -1))
        assertNotNull(reparsed.has(1))
    }

    private fun parseFrame(value: String): WatchMusicProtocol.ControlAction {
        val frame = WatchWire.read(DataInputStream(ByteArrayInputStream(hex(value))))
        assertEquals(WatchMusicProtocol.SERVICE, frame[0].toInt() and 0xff)
        assertEquals(WatchMusicProtocol.COMMAND_CONTROL, frame[1].toInt() and 0xff)
        return WatchMusicProtocol.parseControl(frame.copyOfRange(2, frame.size))!!
    }

    private fun hex(value: String): ByteArray {
        val clean = value.replace(" ", "")
        return ByteArray(clean.length / 2) { index ->
            clean.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }
}
