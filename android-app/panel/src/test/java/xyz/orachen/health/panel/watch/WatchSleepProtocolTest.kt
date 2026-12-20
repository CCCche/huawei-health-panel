package xyz.orachen.health.panel.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchSleepProtocolTest {
    @Test
    fun parsesFallAsleepAndWakeActionsFromTlvFieldOne() {
        assertEquals(
            WatchSleepEvent.FALL_ASLEEP,
            WatchSleepProtocol.parseAction(byteArrayOf(0x01, 0x01, 0x10)),
        )
        assertEquals(
            WatchSleepEvent.WAKE_UP,
            WatchSleepProtocol.parseAction(byteArrayOf(0x01, 0x01, 0x04)),
        )
    }

    @Test
    fun acceptsReportsWithOrWithoutTheServiceCommandHeader() {
        assertEquals(
            WatchSleepEvent.FALL_ASLEEP,
            WatchSleepProtocol.parseAction(
                byteArrayOf(0x07, 0x0f, 0x01, 0x01, 0x10),
            ),
        )
        assertEquals(
            WatchSleepEvent.WAKE_UP,
            WatchSleepProtocol.parseAction(
                byteArrayOf(0x02, 0x01, 0x42, 0x01, 0x01, 0x04),
            ),
        )
    }

    @Test
    fun rejectsUnknownTruncatedAndUnrelatedValues() {
        assertNull(WatchSleepProtocol.parseAction(byteArrayOf()))
        assertNull(WatchSleepProtocol.parseAction(byteArrayOf(0x01, 0x01, 0x63)))
        assertNull(WatchSleepProtocol.parseAction(byteArrayOf(0x01, 0x04, 0x00)))
        assertNull(WatchSleepProtocol.parseAction(byteArrayOf(0x02, 0x01, 0x10)))
        assertNull(
            WatchSleepProtocol.parseAction(byteArrayOf(0x01, 0x01, 0x00, 0x10)),
        )
    }
}
