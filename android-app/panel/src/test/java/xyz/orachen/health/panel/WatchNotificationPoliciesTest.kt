package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchNotificationPoliciesTest {
    @Test
    fun fourQuietRulesAreIndependentAndCallsAndAlarmsStayLoud() {
        val settings = WatchNotificationManagementSettings(
            silentOnDnd = true,
            silentOnPhoneSilent = false,
            silentOnFocus = true,
            silentOnGame = true,
        )
        assertEquals(
            WatchNotificationQuietReason.DND,
            WatchNotificationSilenceRules.quietReason(
                settings,
                phoneDndActive = true,
                phoneNotificationSilent = true,
                focusOrZenSpaceActive = true,
                gameForeground = true,
                packageName = "com.example.chat",
                category = "msg",
            ),
        )
        assertEquals(
            WatchNotificationQuietReason.FOCUS_OR_ZEN_SPACE,
            WatchNotificationSilenceRules.quietReason(
                settings,
                phoneDndActive = false,
                phoneNotificationSilent = false,
                focusOrZenSpaceActive = true,
                gameForeground = false,
                packageName = "com.example.chat",
                category = "msg",
            ),
        )
        assertEquals(
            WatchNotificationQuietReason.GAME_FOREGROUND,
            WatchNotificationSilenceRules.quietReason(
                settings,
                phoneDndActive = false,
                phoneNotificationSilent = false,
                focusOrZenSpaceActive = false,
                gameForeground = true,
                packageName = "com.example.chat",
                category = "msg",
            ),
        )
        assertNull(
            WatchNotificationSilenceRules.quietReason(
                settings.copy(silentOnDnd = false, silentOnFocus = false, silentOnGame = false),
                phoneDndActive = true,
                phoneNotificationSilent = false,
                focusOrZenSpaceActive = true,
                gameForeground = true,
                packageName = "com.example.chat",
                category = "msg",
            ),
        )
        assertNull(
            WatchNotificationSilenceRules.quietReason(
                settings,
                phoneDndActive = true,
                phoneNotificationSilent = true,
                focusOrZenSpaceActive = true,
                gameForeground = true,
                packageName = "com.example.chat",
                category = "call",
            ),
        )
    }

    @Test
    fun burstThrottleSilencesSameAppInsideWindowAndRearmsAfterIt() {
        val policy = WatchNotificationBurstPolicy()
        val first = policy.plan(
            enabled = true,
            windowSec = 10,
            packageName = "com.example.chat",
            alreadyQuiet = false,
            exempt = false,
            nowElapsedMs = 1_000,
        )
        assertFalse(first.mute)
        policy.committed(first, 1_000)
        assertTrue(
            policy.plan(
                enabled = true,
                windowSec = 10,
                packageName = "com.example.chat",
                alreadyQuiet = false,
                exempt = false,
                nowElapsedMs = 10_999,
            ).mute,
        )
        assertFalse(
            policy.plan(
                enabled = true,
                windowSec = 10,
                packageName = "com.example.chat",
                alreadyQuiet = false,
                exempt = false,
                nowElapsedMs = 11_000,
            ).mute,
        )
        assertFalse(
            policy.plan(
                enabled = true,
                windowSec = 10,
                packageName = "com.example.news",
                alreadyQuiet = false,
                exempt = false,
                nowElapsedMs = 1_500,
            ).mute,
        )
    }

    @Test
    fun quietAndExemptNotificationsNeverArmBurstWindow() {
        val policy = WatchNotificationBurstPolicy()
        val quietPlan = policy.plan(
            enabled = true,
            windowSec = 10,
            packageName = "com.example.chat",
            alreadyQuiet = true,
            exempt = false,
            nowElapsedMs = 1_000,
        )
        policy.committed(quietPlan, 1_000)
        assertFalse(
            policy.plan(
                enabled = true,
                windowSec = 10,
                packageName = "com.example.chat",
                alreadyQuiet = false,
                exempt = false,
                nowElapsedMs = 2_000,
            ).mute,
        )
        val exemptPlan = policy.plan(
            enabled = true,
            windowSec = 10,
            packageName = "com.example.clock",
            alreadyQuiet = false,
            exempt = true,
            nowElapsedMs = 1_000,
        )
        assertNotNull(exemptPlan)
        assertNull(exemptPlan.packageName)
        policy.committed(exemptPlan, 1_000)
        assertFalse(
            policy.plan(
                enabled = true,
                windowSec = 10,
                packageName = "com.example.clock",
                alreadyQuiet = false,
                exempt = true,
                nowElapsedMs = 2_000,
            ).mute,
        )
    }
}
