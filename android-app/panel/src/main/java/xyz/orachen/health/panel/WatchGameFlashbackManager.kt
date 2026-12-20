package xyz.orachen.health.panel

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import xyz.orachen.health.panel.watch.WatchLiveCard

/**
 * Owns wake-up timers for Game Flashback and hands ready cards to HP's independent live queue.
 *
 * Timers live in HP's application process. The foreground watch service keeps that process alive
 * when a feature is enabled, while queue delivery still reconnects through HP's saved binding.
 */
internal object WatchGameFlashbackManager {
    private const val STANDALONE_CLOSE_MS = 3_500L
    private const val IN_PLACE_DELIVERY_WINDOW_MS = 10_000L

    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "hp-game-flashback").apply { isDaemon = true }
        }
    private val coordinator = WatchGameFlashbackCoordinator()
    private val timers = HashMap<String, ScheduledFuture<*>>()
    private val closeTimers = HashMap<String, ScheduledFuture<*>>()

    @Synchronized
    fun onSnapshot(context: Context, cards: List<WatchLiveCard>): Boolean {
        val app = context.applicationContext
        if (!WatchFeaturePreferences.read(app).optBoolean("game_flashback", false)) {
            return false
        }
        val gameCards = cards.filter(WatchGameFlashbackCoordinator::isGameFlashback)
        val now = android.os.SystemClock.elapsedRealtime()
        val plan = coordinator.onSnapshot(
            gameCards,
            now,
            WatchGameFlashbackPreferences.read(app).leadSeconds,
        )
        return applyPlan(app, plan, now)
    }

    @Synchronized
    fun onLeadSecondsChanged(context: Context) {
        val app = context.applicationContext
        if (!WatchFeaturePreferences.read(app).optBoolean("game_flashback", false)) return
        val now = android.os.SystemClock.elapsedRealtime()
        val plan = coordinator.onLeadSecondsChanged(
            now,
            WatchGameFlashbackPreferences.read(app).leadSeconds,
        )
        if (applyPlan(app, plan, now)) WatchAutoSyncService.syncNow(app)
    }

    @Synchronized
    fun onFeatureChanged(context: Context, enabled: Boolean) {
        if (enabled) return
        val app = context.applicationContext
        cancelAllTimers()
        coordinator.clear()
        if (WatchLiveWindowQueue.clearGameFlashback()) WatchAutoSyncService.syncNow(app)
    }

    private fun applyPlan(
        app: Context,
        plan: WatchGameFlashbackPlan,
        nowElapsedMs: Long,
    ): Boolean {
        for (key in plan.cancelKeys) {
            timers.remove(key)?.cancel(false)
        }
        for (request in plan.timers) {
            timers.remove(request.key)?.cancel(false)
            val delayMs = (request.fireAtElapsedMs - nowElapsedMs).coerceAtLeast(0L)
            timers[request.key] = scheduler.schedule(
                { fireTimer(app, request.key, request.generation) },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
        }

        var queued = false
        for (reminder in plan.reminders) {
            WatchLiveWindowQueue.alert(reminderForDelivery(reminder, nowElapsedMs), reminder.standalone)
            queued = true
            if (reminder.standalone) scheduleStandaloneClose(app, reminder.card.key)
        }
        if (queued) WatchAutoSyncService.syncNow(app)
        return queued
    }

    private fun fireTimer(app: Context, key: String, generation: Long) {
        synchronized(this) {
            timers.remove(key)
            if (!WatchFeaturePreferences.read(app).optBoolean("game_flashback", false)) {
                return
            }
            val now = android.os.SystemClock.elapsedRealtime()
            val reminder = coordinator.onTimer(
                key,
                generation,
                now,
                WatchGameFlashbackPreferences.read(app).leadSeconds,
            ) ?: return
            WatchLiveWindowQueue.alert(reminderForDelivery(reminder, now), reminder.standalone)
            if (reminder.standalone) scheduleStandaloneClose(app, reminder.card.key)
            WatchAutoSyncService.syncNow(app)
        }
    }

    private fun scheduleStandaloneClose(app: Context, key: String) {
        closeTimers.remove(key)?.cancel(false)
        closeTimers[key] = scheduler.schedule(
            {
                synchronized(this) {
                    closeTimers.remove(key)
                    if (WatchLiveWindowQueue.closeAlert(key)) {
                        WatchAutoSyncService.syncNow(app)
                    }
                }
            },
            STANDALONE_CLOSE_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun reminderForDelivery(
        reminder: WatchGameFlashbackReminder,
        nowElapsedMs: Long,
    ): WatchLiveCard {
        val lifetimeMs = if (reminder.standalone) {
            STANDALONE_CLOSE_MS
        } else {
            minOf(
                IN_PLACE_DELIVERY_WINDOW_MS,
                reminder.remainingSeconds.coerceAtLeast(1) * 1_000L,
            )
        }
        return reminder.card.copy(expiresAtElapsedMs = nowElapsedMs + lifetimeMs)
    }

    private fun cancelAllTimers() {
        timers.values.forEach { it.cancel(false) }
        timers.clear()
        closeTimers.values.forEach { it.cancel(false) }
        closeTimers.clear()
    }
}
