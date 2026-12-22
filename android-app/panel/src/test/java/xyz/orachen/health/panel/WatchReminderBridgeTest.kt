package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.orachen.health.panel.watch.WatchReminderAction
import xyz.orachen.health.panel.watch.WatchReminderOperation
import xyz.orachen.health.panel.watch.WatchReminderTransport
import xyz.orachen.health.panel.watch.WatchWifiSupport

class WatchReminderBridgeTest {
    @Test
    fun verifiedAirWritesTheAlarmEvenWhenItsCommandTableWouldRejectIt() = queuedAlarm {
        val device = ReminderTransport(WatchWifiSupport.UNSUPPORTED)
        val sent = WatchReminderQueue.deliver(device, "HUAWEI WATCH Air-80A")
        assertEquals(WatchReminderDispatchStatus.WRITTEN, sent.status)
        assertEquals(0, device.capabilityQueries)
        assertEquals(listOf("晨跑提醒" to 5), device.opened)
        assertEquals(true, WatchReminderQueue.needsActionWait())
        WatchReminderQueue.removed("fixture-alarm", 100L)
        val closed = WatchReminderQueue.deliver(device, "HUAWEI WATCH Air-80A")
        assertEquals(WatchReminderDispatchStatus.CLOSED, closed.status)
        assertEquals(1, device.closed)
    }

    @Test
    fun otherWearablesHonorAnExplicitNegativeCapabilityReply() = queuedAlarm {
        val device = ReminderTransport(WatchWifiSupport.UNSUPPORTED)
        val skipped = WatchReminderQueue.deliver(device, "HUAWEI WATCH GT 5 Air Edition")
        assertEquals(WatchReminderDispatchStatus.SKIPPED_UNSUPPORTED, skipped.status)
        assertEquals(1, device.capabilityQueries)
        assertEquals(emptyList<Pair<String, Int>>(), device.opened)
        assertEquals(false, WatchReminderQueue.hasWork())
    }

    @Test
    fun otherWearablesContinueToUseADeclaredReminderRoute() = queuedAlarm {
        val device = ReminderTransport(WatchWifiSupport.SUPPORTED)
        assertEquals(
            WatchReminderDispatchStatus.WRITTEN,
            WatchReminderQueue.deliver(device, "HUAWEI Band 11").status,
        )
        assertEquals(1, device.capabilityQueries)
        assertEquals(listOf("晨跑提醒" to 5), device.opened)
    }

    @Test
    fun phoneDismissalClosesTheWatchAlarmWithoutWaitingForAWatchReply() = queuedAlarm {
        val device = ReminderTransport(WatchWifiSupport.SUPPORTED)
        WatchReminderQueue.deliver(device, "HUAWEI WATCH Air-80A")
        device.onReceive = { WatchReminderQueue.removed("fixture-alarm", 100L) }
        val updates = ArrayList<WatchReminderDispatchStatus>()
        WatchReminderQueue.openActionWait(
            device,
            "HUAWEI WATCH Air-80A",
            onDispatch = { updates += it.status },
        )
        assertEquals(listOf(WatchReminderDispatchStatus.CLOSED), updates)
        assertEquals(1, device.closed)
        assertEquals(false, WatchReminderQueue.hasWork())
    }

    @Test
    fun timedOutActionWaitKeepsTheWatchAlarmUntilThePhoneStopsIt() = queuedAlarm {
        val device = ReminderTransport(WatchWifiSupport.SUPPORTED)
        WatchReminderQueue.deliver(device, "HUAWEI WATCH Air-80A")
        WatchReminderQueue.openActionWait(
            device,
            "HUAWEI WATCH Air-80A",
            waitTimeoutMs = 15L,
        )
        assertTrue(WatchReminderQueue.needsActionWait())
        assertEquals(0, device.closed)
        WatchReminderQueue.removed("fixture-alarm", 100L)
        assertEquals(
            WatchReminderDispatchStatus.CLOSED,
            WatchReminderQueue.deliver(device, "HUAWEI WATCH Air-80A").status,
        )
        assertEquals(1, device.closed)
        assertEquals(false, WatchReminderQueue.hasWork())
    }

    private fun queuedAlarm(check: () -> Unit) {
        WatchReminderQueue.clear()
        try {
            WatchReminderQueue.enqueue("fixture-alarm", 100L, WatchReminderKind.ALARM, "晨跑提醒", 5)
            check()
        } finally {
            WatchReminderQueue.clear()
        }
    }

    private class ReminderTransport(private val support: WatchWifiSupport) : WatchReminderTransport {
        var capabilityQueries = 0
        val opened = mutableListOf<Pair<String, Int>>()
        var closed = 0
        var onReceive: () -> Unit = {}

        override fun reminderSupport(): WatchWifiSupport {
            capabilityQueries++
            return support
        }

        override fun openReminder(id: Int, title: String, snoozeMinutes: Int) {
            opened += title to snoozeMinutes
        }

        override fun closeReminder(id: Int) {
            closed++
        }

        override fun receiveReminderAction(firstByteTimeoutMs: Int): WatchReminderAction? {
            onReceive()
            return null
        }
    }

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
