package xyz.orachen.health.panel.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class WatchReminderProtocolTest {
    @Test
    fun opensReminderWithTitleAndOptionalSnoozeWindow() {
        val fields = WatchReminderProtocol.open(0x4f000123, "手机闹钟", 5)
        assertEquals(0x4f000123, fields.intValue(1, -1))
        assertEquals(
            "手机闹钟",
            String(fields.bytesOrEmpty(2), StandardCharsets.UTF_8),
        )
        assertEquals(5, fields.unsigned(4, -1))
    }

    @Test
    fun omitsSnoozeWhenPhoneHasNoSnoozeAction() {
        val fields = WatchReminderProtocol.open(1, "日程提醒", 0)
        assertFalse(fields.has(4))
    }

    @Test
    fun parsesWatchSnoozeDismissAndCloseEcho() {
        val snooze = WatchReminderProtocol.parseAction(
            WatchFields().put(1, intBytes(42)).number(2, 1),
        )
        assertEquals(WatchReminderAction(42, WatchReminderOperation.SNOOZE), snooze)
        val dismiss = WatchReminderProtocol.parseAction(
            WatchFields().put(1, intBytes(43)).number(2, 2),
        )
        assertEquals(WatchReminderAction(43, WatchReminderOperation.DISMISS), dismiss)
        assertNull(
            WatchReminderProtocol.parseAction(
                WatchFields().put(1, intBytes(44)).number(2, 9),
            ),
        )
        val close = WatchReminderProtocol.close(42)
        assertEquals(42, close.intValue(1, -1))
        assertEquals(1, close.unsigned(2, -1))
    }

    @Test
    fun truncatesMultibyteTitleWithoutSplittingUtf8Sequence() {
        val fields = WatchReminderProtocol.open(7, "闹".repeat(60), 0)
        val raw = fields.bytesOrEmpty(2)
        assertTrue(raw.size <= 127)
        val decoded = String(raw, StandardCharsets.UTF_8)
        assertTrue(decoded.isNotEmpty())
        assertEquals("闹".repeat(decoded.length), decoded)
    }

    private fun intBytes(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte(),
    )
}
