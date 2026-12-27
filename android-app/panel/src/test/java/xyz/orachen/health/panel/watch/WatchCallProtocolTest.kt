package xyz.orachen.health.panel.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class WatchCallProtocolTest {
    @Test
    fun encodesSystemIncomingWithNumberAndHfpCount() {
        val fields = WatchCallProtocol.encodeSystemIncoming(
            serial = 11,
            displayName = "张三",
            phoneNumber = "13800138000",
            includeIncomingNumber = true,
            incomingNumberMaxBytes = 30,
            hfpConnectedCount = 2,
        )
        assertEquals(11, fields.bytesOrEmpty(1)[1].toInt() and 0xff)
        assertEquals(WatchCallProtocol.TYPE_INCOMING_CALL, fields.unsigned(2, -1))
        assertEquals(1, fields.unsigned(3, -1))
        assertEquals(2, fields.unsigned(28, -1))

        val textList = WatchFields.parse(fields.requireBytes(0x84)).requireBytes(0x8c)
        val items = WatchWire.records(textList).map { WatchFields.parse(it.value) }
        assertEquals(2, items.size)
        assertEquals(WatchCallProtocol.TEXT_BODY, items[0].unsigned(14, -1))
        assertEquals("张三", items[0].requireBytes(16).toString(Charsets.UTF_8))
        assertEquals(WatchCallProtocol.TEXT_INCOMING_NUMBER, items[1].unsigned(14, -1))
        assertEquals("13800138000", items[1].requireBytes(16).toString(Charsets.UTF_8))
    }

    @Test
    fun omitsIncomingNumberAndHfpCountWhenUnsupported() {
        val fields = WatchCallProtocol.encodeSystemIncoming(
            serial = 3,
            displayName = "",
            phoneNumber = "",
            includeIncomingNumber = false,
            hfpConnectedCount = null,
        )
        assertFalse(fields.has(28))
        val textList = WatchFields.parse(fields.requireBytes(0x84)).requireBytes(0x8c)
        val items = WatchWire.records(textList).map { WatchFields.parse(it.value) }
        assertEquals(1, items.size)
        assertEquals("来电", items[0].requireBytes(16).toString(Charsets.UTF_8))
    }

    @Test
    fun encodesSplitAnswerAndStopCallPackets() {
        val answeredSplit = WatchCallProtocol.encodeSystemStop(
            serial = 4,
            answered = true,
            supportsSplitAnswer = true,
        )
        assertEquals(WatchCallProtocol.TYPE_ANSWER_CALL, answeredSplit.unsigned(2, -1))
        assertEquals(0, answeredSplit.unsigned(3, -1))

        val answeredLegacy = WatchCallProtocol.encodeSystemStop(
            serial = 5,
            answered = true,
            supportsSplitAnswer = false,
        )
        assertEquals(WatchCallProtocol.TYPE_STOP_CALL, answeredLegacy.unsigned(2, -1))

        val hungUp = WatchCallProtocol.encodeSystemStop(
            serial = 6,
            answered = false,
            supportsSplitAnswer = true,
        )
        assertEquals(WatchCallProtocol.TYPE_STOP_CALL, hungUp.unsigned(2, -1))
    }

    @Test
    fun encodesWechatIncomingAndDeletionUsingWechatCallProtocol() {
        val posted = WatchCallProtocol.encodeWechatIncoming(
            wireKey = "hp-call-abc",
            serial = 9,
            packageName = "com.tencent.mm",
            channel = "voip_norify_channel_silent123",
            id = 4096,
            postedMs = 1_800_000_000_000L,
            whenMs = 1_800_000_000_123L,
            title = "李四",
            body = "邀请你语音通话",
        )
        assertEquals(WatchCallProtocol.TYPE_WECHAT, posted.unsigned(2, -1))
        assertEquals(1, posted.unsigned(3, -1))
        assertEquals("com.tencent.mm", posted.requireBytes(17).toString(Charsets.UTF_8))
        assertEquals("call", posted.requireBytes(18).toString(Charsets.UTF_8))
        assertEquals(15, posted.bytesOrEmpty(19)[1].toInt() and 0xff)
        assertEquals("hp-call-abc", posted.requireBytes(25).toString(Charsets.UTF_8))
        assertEquals(4096, posted.intValue(26, -1))
        assertEquals(1_800_000_000_123L, ByteBuffer.wrap(posted.requireBytes(50)).long)

        val textList = WatchFields.parse(posted.requireBytes(0x84)).requireBytes(0x8c)
        val items = WatchWire.records(textList).map { WatchFields.parse(it.value) }
        assertEquals(2, items.size)
        assertEquals(WatchCallProtocol.TEXT_SENDER, items[0].unsigned(14, -1))
        assertEquals("李四", items[0].requireBytes(16).toString(Charsets.UTF_8))
        assertEquals(WatchCallProtocol.TEXT_BODY, items[1].unsigned(14, -1))
        assertEquals("邀请你语音通话", items[1].requireBytes(16).toString(Charsets.UTF_8))

        val deleted = WatchCallProtocol.encodeWechatDeletion(
            wireKey = "hp-call-abc",
            packageName = "com.tencent.mm",
            channel = "voip_norify_channel_silent123",
            id = 4096,
        )
        assertEquals(WatchCallProtocol.TYPE_WECHAT, deleted.unsigned(1, -1))
        assertEquals("com.tencent.mm", deleted.requireBytes(2).toString(Charsets.UTF_8))
        assertEquals("hp-call-abc", deleted.requireBytes(3).toString(Charsets.UTF_8))
        assertEquals(4096, deleted.intValue(4, -1))
        assertEquals("call", deleted.requireBytes(6).toString(Charsets.UTF_8))
    }

    @Test
    fun parsesCallActionsAndIncomingNumberConstraints() {
        assertEquals(
            WatchCallAction.REJECT,
            WatchCallProtocol.parseCallAction(WatchFields().number(1, 1).encode()),
        )
        assertEquals(
            WatchCallAction.ACCEPT,
            WatchCallProtocol.parseCallAction(WatchFields().number(1, 2).encode()),
        )
        assertNull(WatchCallProtocol.parseCallAction(WatchFields().number(1, 9).encode()))

        val entry1 = WatchFields().put(
            0x91,
            WatchFields().number(0x12, 1).number(0x13, 2).number(0x14, 240).encode(),
        ).encode()
        val entry7 = WatchFields().put(
            0x91,
            WatchFields().number(0x12, 7).number(0x13, 2).number(0x14, 42).encode(),
        ).encode()
        val payload = WatchFields().put(
            0x81,
            WatchFields().put(
                0x82,
                WatchFields().put(0x90, WatchCrypto.concat(entry1, entry7)).encode(),
            ).encode(),
        ).encode()

        val parsed = WatchCallProtocol.parseConstraints(payload)
        assertTrue(parsed.supportsIncomingNumber)
        assertEquals(42, parsed.incomingNumberMaxBytes)

        val withoutIncoming = WatchCallProtocol.parseConstraints(
            WatchFields().put(
                0x81,
                WatchFields().put(0x82, WatchFields().put(0x90, entry1).encode()).encode(),
            ).encode(),
        )
        assertFalse(withoutIncoming.supportsIncomingNumber)
    }
}
