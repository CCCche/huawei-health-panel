package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchNotificationReminderModeTest {
    @Test
    fun simultaneousReminderAlwaysMirrorsOrdinaryNotifications() {
        assertTrue(
            WatchNotificationReminderPolicy.shouldMirror(
                WatchNotificationReminderMode.SIMULTANEOUS,
                screenInteractive = true,
                keyguardLocked = false,
            ),
        )
        assertTrue(
            WatchNotificationReminderPolicy.shouldMirror(
                WatchNotificationReminderMode.SIMULTANEOUS,
                screenInteractive = false,
                keyguardLocked = true,
            ),
        )
    }

    @Test
    fun singleDeviceSuppressesOnlyWhileScreenIsAwakeAndUnlocked() {
        assertFalse(
            WatchNotificationReminderPolicy.shouldMirror(
                WatchNotificationReminderMode.SINGLE_DEVICE,
                screenInteractive = true,
                keyguardLocked = false,
            ),
        )
        assertTrue(
            WatchNotificationReminderPolicy.shouldMirror(
                WatchNotificationReminderMode.SINGLE_DEVICE,
                screenInteractive = true,
                keyguardLocked = true,
            ),
        )
        assertTrue(
            WatchNotificationReminderPolicy.shouldMirror(
                WatchNotificationReminderMode.SINGLE_DEVICE,
                screenInteractive = false,
                keyguardLocked = false,
            ),
        )
        assertTrue(
            WatchNotificationReminderPolicy.shouldMirror(
                WatchNotificationReminderMode.SINGLE_DEVICE,
                screenInteractive = false,
                keyguardLocked = true,
            ),
        )
    }

    @Test
    fun parsesKnownWireValuesAndFallsBackToSimultaneous() {
        assertEquals(
            WatchNotificationReminderMode.SIMULTANEOUS,
            WatchNotificationReminderMode.fromWire("simultaneous"),
        )
        assertEquals(
            WatchNotificationReminderMode.SINGLE_DEVICE,
            WatchNotificationReminderMode.fromWire("single_device"),
        )
        assertEquals(
            WatchNotificationReminderMode.SIMULTANEOUS,
            WatchNotificationReminderMode.fromWire("unknown"),
        )
        assertEquals(
            WatchNotificationReminderMode.SIMULTANEOUS,
            WatchNotificationReminderMode.fromWire(null),
        )
        assertNull(WatchNotificationReminderMode.fromWireOrNull("unknown"))
    }
}
