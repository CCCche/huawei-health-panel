package xyz.orachen.health.panel

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.view.KeyEvent
import java.util.concurrent.TimeUnit
import xyz.orachen.health.panel.watch.WatchSleepEvent

internal object WatchSleepLinkController {
    fun hasPolicyAccess(context: Context): Boolean =
        context.applicationContext.getSystemService(NotificationManager::class.java)
            ?.isNotificationPolicyAccessGranted == true

    @Synchronized
    fun handle(context: Context, event: WatchSleepEvent) {
        val app = context.applicationContext
        val settings = WatchSleepLinkPreferences.read(app)
        if (!settings.anyEnabled) return
        watchLog(app, "sleep-action:${event.name.lowercase()}")
        val nowMs = System.currentTimeMillis()
        if (event == WatchSleepEvent.FALL_ASLEEP) {
            WatchSleepLinkPreferences.recordSleepStarted(app, nowMs)
        }
        val sleepStartedAtMs = if (event == WatchSleepEvent.WAKE_UP) {
            WatchSleepLinkPreferences.consumeSleepStartedAtMs(app)
        } else {
            0L
        }
        applyDnd(app, settings, event)
        if (event == WatchSleepEvent.WAKE_UP) {
            if (settings.wakeUpNotifyDuration) {
                applyWakeNotification(app, sleepStartedAtMs, nowMs)
            }
            return
        }
        applyVideoStop(app, settings)
        applyMediaPause(app, settings)
    }

    private fun applyWakeNotification(app: Context, startedAtMs: Long, endedAtMs: Long) {
        val shown = WatchSleepWakeNotification.show(app, startedAtMs, endedAtMs)
        watchLog(
            app,
            if (shown) "wake-notification:shown" else "wake-notification:failed",
        )
    }

    private fun applyDnd(
        app: Context,
        settings: WatchSleepLinkSettings,
        event: WatchSleepEvent,
    ) {
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        val active = manager.currentInterruptionFilter !=
            NotificationManager.INTERRUPTION_FILTER_ALL
        val owned = WatchSleepLinkPreferences.dndOwned(app)
        when (WatchSleepLinkPolicy.dndDecision(settings, event, active, owned)) {
            WatchSleepDndDecision.ENABLE -> {
                if (!manager.isNotificationPolicyAccessGranted) {
                    watchLog(app, "sleep-dnd:no-policy-access")
                    return
                }
                runCatching {
                    manager.setInterruptionFilter(
                        NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                    )
                }.onSuccess {
                    WatchSleepLinkPreferences.setDndOwned(app, true)
                    watchLog(app, "sleep-dnd:enabled")
                }.onFailure { watchLog(app, "sleep-dnd:failed") }
            }
            WatchSleepDndDecision.DISABLE -> {
                runCatching {
                    manager.setInterruptionFilter(
                        NotificationManager.INTERRUPTION_FILTER_ALL,
                    )
                }.onSuccess {
                    WatchSleepLinkPreferences.setDndOwned(app, false)
                    watchLog(app, "sleep-dnd:disabled")
                }.onFailure { watchLog(app, "sleep-dnd:failed") }
            }
            WatchSleepDndDecision.SKIP -> {
                if (event == WatchSleepEvent.WAKE_UP && owned && !active) {
                    WatchSleepLinkPreferences.setDndOwned(app, false)
                }
                watchLog(app, "sleep-dnd:skipped")
            }
            WatchSleepDndDecision.NONE -> Unit
        }
    }

    private fun applyMediaPause(app: Context, settings: WatchSleepLinkSettings) {
        if (!settings.fallAsleepPauseMedia) return
        val audio = app.getSystemService(AudioManager::class.java)
        val inCall = audio?.mode == AudioManager.MODE_IN_CALL ||
            audio?.mode == AudioManager.MODE_IN_COMMUNICATION
        val controllers = activeControllers(app)
        val playing = controllers.filter(::isPlaying)
        val musicActive = playing.isNotEmpty() || audio?.isMusicActive == true
        val now = SystemClock.elapsedRealtime()
        val lastWall = WatchSleepLinkPreferences.lastMediaPauseMs(app)
        val lastElapsed = if (lastWall > 0) {
            maxOf(0L, now - (System.currentTimeMillis() - lastWall))
        } else {
            0L
        }
        when (
            WatchSleepLinkPolicy.mediaDecision(
                settings = settings,
                event = WatchSleepEvent.FALL_ASLEEP,
                musicActive = musicActive,
                inCall = inCall,
                nowElapsedMs = now,
                lastPairedElapsedMs = lastElapsed,
            )
        ) {
            WatchSleepMediaDecision.PAUSE -> {
                var paused = false
                for (controller in playing) {
                    runCatching { controller.transportControls.pause() }
                        .onSuccess { paused = true }
                }
                if (!paused && playing.isEmpty()) {
                    paused = runCatching {
                        audio?.dispatchMediaKeyEvent(
                            android.view.KeyEvent(
                                android.view.KeyEvent.ACTION_DOWN,
                                KeyEvent.KEYCODE_MEDIA_PAUSE,
                            ),
                        )
                        audio?.dispatchMediaKeyEvent(
                            android.view.KeyEvent(
                                android.view.KeyEvent.ACTION_UP,
                                KeyEvent.KEYCODE_MEDIA_PAUSE,
                            ),
                        )
                        true
                    }.getOrDefault(false)
                }
                if (paused) {
                    WatchSleepLinkPreferences.recordMediaPause(app, System.currentTimeMillis())
                    watchLog(app, "sleep-media:paused")
                }
            }
            WatchSleepMediaDecision.SKIP -> watchLog(app, "sleep-media:skipped")
            WatchSleepMediaDecision.NONE -> Unit
        }
    }

    private fun applyVideoStop(app: Context, settings: WatchSleepLinkSettings) {
        if (!settings.fallAsleepStopVideo) return
        if (!WatchNotificationListener.isAccessGranted(app)) {
            watchLog(app, "sleep-video:no-media-access")
            return
        }
        val targets = WatchSleepVideoApps.targetPackages(settings.customVideoPackages)
        if (targets.isEmpty()) return
        val matched = activeControllers(app).filter {
            it.packageName in targets && isPlaying(it)
        }
        if (matched.isEmpty()) {
            watchLog(app, "sleep-video:no-active-target")
            return
        }
        var pauseRequestsAccepted = 0
        for (controller in matched) {
            runCatching { controller.transportControls.pause() }
                .onSuccess { pauseRequestsAccepted++ }
                .onFailure { watchLog(app, "sleep-video:pause-request-failed") }
        }
        if (!WatchSleepLinkPolicy.canRequestScreenOff(pauseRequestsAccepted)) {
            watchLog(app, "sleep-video:pause-failed")
            return
        }
        val screenResult = runCatching {
            val process = ProcessBuilder(
                "su",
                "-M",
                "-c",
                "input keyevent KEYCODE_HOME; input keyevent KEYCODE_SLEEP",
            ).redirectErrorStream(true).start()
            val finished = process.waitFor(2, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            process.inputStream.close()
            finished && process.exitValue() == 0
        }.getOrDefault(false)
        watchLog(
            app,
            if (screenResult) "sleep-video:stopped-home-sleep" else "sleep-video:paused-screen-failed",
        )
    }

    private fun activeControllers(app: Context): List<MediaController> {
        val manager = app.getSystemService(MediaSessionManager::class.java) ?: return emptyList()
        return runCatching {
            manager.getActiveSessions(
                ComponentName(app, WatchNotificationListener::class.java),
            )
        }.getOrDefault(emptyList())
    }

    private fun isPlaying(controller: MediaController): Boolean {
        val state = controller.playbackState?.state ?: return false
        return state == PlaybackState.STATE_PLAYING ||
            state == PlaybackState.STATE_BUFFERING ||
            state == PlaybackState.STATE_CONNECTING
    }

    private fun watchLog(context: Context, event: String) {
        WatchSleepLinkPreferences.recordEvent(context, event)
    }
}
