package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import xyz.orachen.health.panel.watch.WatchReminderOperation

class WatchReminderBridgeTest {
    @Test
    fun recognizesAlarmTimerAndCalendarButIgnoresRoutineClockUpdates() {
        assertEquals(
            WatchReminderKind.ALARM,
            WatchReminderAlerts.kind(
                "com.coloros.alarmclock",
                "alarm",
                "alarm_notification",
                ongoing = true,
                flags = 0,
                actionCount = 2,
            ),
        )
        assertEquals(
            WatchReminderKind.TIMER,
            WatchReminderAlerts.kind(
                "com.coloros.alarmclock",
                null,
                "timer_notification_primary",
                ongoing = false,
                flags = 8,
                actionCount = 2,
            ),
        )
        assertEquals(
            WatchReminderKind.CALENDAR,
            WatchReminderAlerts.kind(
                "com.coloros.calendar",
                "alarm",
                "calendar_reminder",
                ongoing = false,
                flags = 0,
                actionCount = 1,
            ),
        )
        assertNull(
            WatchReminderAlerts.kind(
                "com.coloros.alarmclock",
                "status",
                "next_alarm",
                ongoing = true,
                flags = 0,
                actionCount = 0,
            ),
        )
        assertNull(
            WatchReminderAlerts.kind(
                "com.coloros.calendar",
                "reminder",
                "agenda",
                ongoing = false,
                flags = 0,
                actionCount = 2,
            ),
        )
    }

    @Test
    fun mapsColorOsAndEnglishActionLabels() {
        assertEquals(
            WatchReminderOperation.SNOOZE,
            WatchReminderActions.classify("延后 5 分钟"),
        )
        assertEquals(
            WatchReminderOperation.SNOOZE,
            WatchReminderActions.classify("Restart"),
        )
        assertEquals(
            WatchReminderOperation.DISMISS,
            WatchReminderActions.classify("停止闹钟"),
        )
        assertEquals(
            WatchReminderOperation.DISMISS,
            WatchReminderActions.classify("Dismiss"),
        )
        assertNull(WatchReminderActions.classify("打开设置"))
    }

    @Test
    fun routesWatchActionsToTheOwningColorOsPackage() {
        assertEquals("com.coloros.alarmclock", WatchReminderKind.ALARM.hostPackage)
        assertEquals("com.coloros.alarmclock", WatchReminderKind.TIMER.hostPackage)
        assertEquals("com.coloros.calendar", WatchReminderKind.CALENDAR.hostPackage)
    }
}
