package xyz.orachen.health.panel

import xyz.orachen.health.panel.watch.WatchSleepEvent

internal enum class WatchSleepDndDecision {
    ENABLE,
    DISABLE,
    SKIP,
    NONE,
}

internal enum class WatchSleepMediaDecision {
    PAUSE,
    SKIP,
    NONE,
}

internal object WatchSleepLinkPolicy {
    const val MEDIA_PAUSE_COOLDOWN_MS = 30_000L

    fun canRequestScreenOff(pauseRequestsAccepted: Int): Boolean =
        pauseRequestsAccepted > 0

    fun dndDecision(
        settings: WatchSleepLinkSettings,
        event: WatchSleepEvent,
        dndActive: Boolean,
        ownedByHp: Boolean,
    ): WatchSleepDndDecision = when (event) {
        WatchSleepEvent.FALL_ASLEEP -> when {
            !settings.fallAsleepEnableDnd -> WatchSleepDndDecision.NONE
            dndActive -> WatchSleepDndDecision.SKIP
            else -> WatchSleepDndDecision.ENABLE
        }
        WatchSleepEvent.WAKE_UP -> when {
            !settings.wakeUpExitDnd -> WatchSleepDndDecision.NONE
            !ownedByHp -> WatchSleepDndDecision.SKIP
            !dndActive -> WatchSleepDndDecision.SKIP
            else -> WatchSleepDndDecision.DISABLE
        }
    }

    fun mediaDecision(
        settings: WatchSleepLinkSettings,
        event: WatchSleepEvent,
        musicActive: Boolean,
        inCall: Boolean,
        nowElapsedMs: Long,
        lastPairedElapsedMs: Long,
    ): WatchSleepMediaDecision {
        if (event != WatchSleepEvent.FALL_ASLEEP || !settings.fallAsleepPauseMedia) {
            return WatchSleepMediaDecision.NONE
        }
        if (inCall || !musicActive) return WatchSleepMediaDecision.SKIP
        if (lastPairedElapsedMs > 0L && nowElapsedMs >= lastPairedElapsedMs &&
            nowElapsedMs - lastPairedElapsedMs < MEDIA_PAUSE_COOLDOWN_MS
        ) {
            return WatchSleepMediaDecision.SKIP
        }
        return WatchSleepMediaDecision.PAUSE
    }
}
