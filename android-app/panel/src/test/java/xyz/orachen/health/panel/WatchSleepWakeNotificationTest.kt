package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchSleepWakeNotificationTest {
    @Test
    fun wakeNotificationFormatsHoursAndMinutesWithoutNoise() {
        assertEquals("7 小时 32 分钟", WatchSleepWakeNotification.durationLabel(7 * 60 * 60_000L + 32 * 60_000L))
        assertEquals("45 分钟", WatchSleepWakeNotification.durationLabel(45 * 60_000L))
        assertEquals("1 小时", WatchSleepWakeNotification.durationLabel(60 * 60_000L))
        assertEquals("1 分钟", WatchSleepWakeNotification.durationLabel(60_000L))
    }

    @Test
    fun invalidOrUnusualDurationFallsBackToGenericWakeMessage() {
        assertNull(WatchSleepWakeNotification.durationLabel(null))
        assertNull(WatchSleepWakeNotification.durationLabel(-1L))
        assertNull(WatchSleepWakeNotification.durationLabel(30_000L))
        assertNull(WatchSleepWakeNotification.durationLabel(25 * 60 * 60_000L))
    }

    @Test
    fun wakeNotificationEnablesRealtimeSleepListenerByItself() {
        assertTrue(WatchSleepLinkSettings(wakeUpNotifyDuration = true).anyEnabled)
    }
}
