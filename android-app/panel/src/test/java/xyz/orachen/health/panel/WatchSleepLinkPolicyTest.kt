package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.orachen.health.panel.watch.WatchSleepEvent

class WatchSleepLinkPolicyTest {
    @Test
    fun builtInAndCustomVideoAppsShareOneExplicitTargetSet() {
        val builtIns = WatchSleepVideoApps.builtIn
        assertEquals(9, builtIns.size)
        assertTrue(
            builtIns.any {
                it.packageName == "com.ss.android.ugc.aweme" && it.label == "抖音"
            },
        )
        assertTrue(
            builtIns.any {
                it.packageName == "tv.danmaku.bili" && it.label == "哔哩哔哩"
            },
        )
        val targets = WatchSleepVideoApps.targetPackages(setOf("com.example.video"))
        assertTrue("com.example.video" in targets)
        assertTrue("com.ss.android.article.video" in targets)
        assertEquals(builtIns.size + 1, targets.size)
    }

    @Test
    fun screenOffIsOnlyRequestedAfterAtLeastOnePauseWasAccepted() {
        assertFalse(WatchSleepLinkPolicy.canRequestScreenOff(0))
        assertTrue(WatchSleepLinkPolicy.canRequestScreenOff(1))
    }

    @Test
    fun dndOnlyEnablesWhenRequestedAndOnlyDisablesHpOwnedState() {
        val dndOn = WatchSleepLinkSettings(fallAsleepEnableDnd = true)
        val dndBoth = dndOn.copy(wakeUpExitDnd = true)

        assertEquals(
            WatchSleepDndDecision.ENABLE,
            WatchSleepLinkPolicy.dndDecision(
                dndOn,
                WatchSleepEvent.FALL_ASLEEP,
                dndActive = false,
                ownedByHp = false,
            ),
        )
        assertEquals(
            WatchSleepDndDecision.SKIP,
            WatchSleepLinkPolicy.dndDecision(
                dndOn,
                WatchSleepEvent.FALL_ASLEEP,
                dndActive = true,
                ownedByHp = false,
            ),
        )
        assertEquals(
            WatchSleepDndDecision.DISABLE,
            WatchSleepLinkPolicy.dndDecision(
                dndBoth,
                WatchSleepEvent.WAKE_UP,
                dndActive = true,
                ownedByHp = true,
            ),
        )
        assertEquals(
            WatchSleepDndDecision.SKIP,
            WatchSleepLinkPolicy.dndDecision(
                dndBoth,
                WatchSleepEvent.WAKE_UP,
                dndActive = true,
                ownedByHp = false,
            ),
        )
    }

    @Test
    fun mediaPauseNeverRunsDuringACallAndHonorsTheCooldown() {
        val settings = WatchSleepLinkSettings(fallAsleepPauseMedia = true)

        assertEquals(
            WatchSleepMediaDecision.SKIP,
            WatchSleepLinkPolicy.mediaDecision(
                settings,
                WatchSleepEvent.FALL_ASLEEP,
                musicActive = true,
                inCall = true,
                nowElapsedMs = 100_000L,
                lastPairedElapsedMs = 0L,
            ),
        )
        assertEquals(
            WatchSleepMediaDecision.PAUSE,
            WatchSleepLinkPolicy.mediaDecision(
                settings,
                WatchSleepEvent.FALL_ASLEEP,
                musicActive = true,
                inCall = false,
                nowElapsedMs = 100_000L,
                lastPairedElapsedMs = 0L,
            ),
        )
        assertEquals(
            WatchSleepMediaDecision.SKIP,
            WatchSleepLinkPolicy.mediaDecision(
                settings,
                WatchSleepEvent.FALL_ASLEEP,
                musicActive = true,
                inCall = false,
                nowElapsedMs = 110_000L,
                lastPairedElapsedMs = 100_000L,
            ),
        )
        assertEquals(
            WatchSleepMediaDecision.PAUSE,
            WatchSleepLinkPolicy.mediaDecision(
                settings,
                WatchSleepEvent.FALL_ASLEEP,
                musicActive = true,
                inCall = false,
                nowElapsedMs = 131_000L,
                lastPairedElapsedMs = 100_000L,
            ),
        )
        assertEquals(
            WatchSleepMediaDecision.NONE,
            WatchSleepLinkPolicy.mediaDecision(
                settings,
                WatchSleepEvent.WAKE_UP,
                musicActive = true,
                inCall = false,
                nowElapsedMs = 200_000L,
                lastPairedElapsedMs = 0L,
            ),
        )
    }
}
