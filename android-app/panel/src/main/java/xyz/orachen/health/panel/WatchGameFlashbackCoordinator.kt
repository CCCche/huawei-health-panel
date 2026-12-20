package xyz.orachen.health.panel

import java.util.Locale
import xyz.orachen.health.panel.watch.WatchLiveCard
import xyz.orachen.health.panel.watch.WatchLiveOperation

internal data class WatchGameFlashbackReminder(
    val card: WatchLiveCard,
    val standalone: Boolean,
    val remainingSeconds: Int,
    val completion: Boolean,
)

internal data class WatchGameFlashbackTimer(
    val key: String,
    val generation: Long,
    val fireAtElapsedMs: Long,
)

internal data class WatchGameFlashbackPlan(
    val reminders: List<WatchGameFlashbackReminder> = emptyList(),
    val timers: List<WatchGameFlashbackTimer> = emptyList(),
    val cancelKeys: Set<String> = emptySet(),
)

/**
 * Independent state machine for ColorOS game revival/takeoff cards.
 *
 * The state machine only schedules reminders. Transport, watch connectivity and foreground
 * lifetime remain owned by HP. Each countdown can produce one alert, early disappearance cancels
 * the timer, and completion may be emitted as a short standalone "done" card.
 */
internal class WatchGameFlashbackCoordinator(
    private val elapsedNow: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private data class Session(
        val key: String,
        val packageName: String,
        val eventType: String,
        val action: String,
        var lastRemainingSeconds: Int,
        var estimatedEndElapsedMs: Long,
        var generation: Long = 0L,
        var alerted: Boolean = false,
    )

    private data class Decision(
        val reminder: WatchGameFlashbackReminder? = null,
        val timer: WatchGameFlashbackTimer? = null,
        val cancelKey: String? = null,
    )

    private val sessions = LinkedHashMap<String, Session>()
    private var nextGeneration = 0L

    @Synchronized
    fun trackedCount(): Int = sessions.size

    @Synchronized
    fun hasPendingAlert(nowElapsedMs: Long = elapsedNow()): Boolean =
        sessions.values.any {
            !it.alerted && nowElapsedMs <= it.estimatedEndElapsedMs + REMOVAL_LATE_GRACE_MS
        }

    @Synchronized
    fun onSnapshot(
        cards: List<WatchLiveCard>,
        nowElapsedMs: Long,
        rawLeadSeconds: Int,
    ): WatchGameFlashbackPlan {
        val incoming = LinkedHashMap<String, WatchLiveCard>()
        for (card in cards) {
            if (card.operation != WatchLiveOperation.CLOSE && isGameFlashback(card)) {
                incoming.putIfAbsent(card.key, card)
            }
        }

        val reminders = ArrayList<WatchGameFlashbackReminder>()
        val timers = ArrayList<WatchGameFlashbackTimer>()
        val cancels = LinkedHashSet<String>()

        for (key in sessions.keys.toList()) {
            if (incoming.containsKey(key)) continue
            val removed = removeSession(key, nowElapsedMs, rawLeadSeconds)
            removed.reminder?.let(reminders::add)
            cancels += key
        }

        for (card in incoming.values) {
            val decision = onUpsert(card, nowElapsedMs, rawLeadSeconds)
            decision.reminder?.let(reminders::add)
            decision.timer?.let(timers::add)
            decision.cancelKey?.let(cancels::add)
        }
        return WatchGameFlashbackPlan(reminders, timers, cancels)
    }

    /**
     * Re-evaluates every countdown that has not alerted yet after the lead-time preference changes.
     */
    @Synchronized
    fun onLeadSecondsChanged(
        nowElapsedMs: Long,
        rawLeadSeconds: Int,
    ): WatchGameFlashbackPlan {
        val leadSeconds = clampLeadSeconds(rawLeadSeconds)
        val reminders = ArrayList<WatchGameFlashbackReminder>()
        val timers = ArrayList<WatchGameFlashbackTimer>()
        val cancels = LinkedHashSet<String>()
        for (session in sessions.values) {
            cancels += session.key
            if (session.alerted) continue
            val remainingMs = (session.estimatedEndElapsedMs - nowElapsedMs).coerceAtLeast(0L)
            val remainingSeconds = ((remainingMs + 999L) / 1_000L).toInt()
            when {
                leadSeconds > 0 && remainingSeconds in 1..leadSeconds -> {
                    session.alerted = true
                    session.generation = ++nextGeneration
                    reminders += upcomingReminder(session, remainingSeconds)
                }
                else -> {
                    session.generation = ++nextGeneration
                    timers += WatchGameFlashbackTimer(
                        key = session.key,
                        generation = session.generation,
                        fireAtElapsedMs = maxOf(
                            nowElapsedMs,
                            session.estimatedEndElapsedMs - leadSeconds * 1_000L,
                        ),
                    )
                }
            }
        }
        return WatchGameFlashbackPlan(reminders, timers, cancels)
    }

    @Synchronized
    fun onTimer(
        key: String,
        generation: Long,
        nowElapsedMs: Long,
        rawLeadSeconds: Int,
    ): WatchGameFlashbackReminder? {
        val session = sessions[key] ?: return null
        if (session.generation != generation || session.alerted) return null
        val leadSeconds = clampLeadSeconds(rawLeadSeconds)
        val remainingMs = (session.estimatedEndElapsedMs - nowElapsedMs).coerceAtLeast(0L)
        val reminder = if (leadSeconds == 0) {
            session.alerted = true
            completionReminder(session)
        } else {
            session.alerted = true
            upcomingReminder(
                session,
                maxOf(1, ((remainingMs + 500L) / 1_000L).toInt()),
            )
        }
        return reminder
    }

    @Synchronized
    fun clear() {
        sessions.clear()
    }

    private fun onUpsert(
        card: WatchLiveCard,
        nowElapsedMs: Long,
        rawLeadSeconds: Int,
    ): Decision {
        val leadSeconds = clampLeadSeconds(rawLeadSeconds)
        val remainingSeconds = parseRemainingSeconds(
            card.text,
            card.title,
            card.capsuleContent,
        )
        val completed = isCompletionText(card.capsuleContent, card.text, card.title)
        val action = inferAction(card.title, card.text, card.capsuleTitle, card.capsuleContent)

        var session = sessions[card.key]
        if (session != null &&
            remainingSeconds > 0 &&
            (!action.equals(session.action, ignoreCase = false) ||
                (session.alerted &&
                    nowElapsedMs >= session.estimatedEndElapsedMs &&
                    (remainingSeconds > session.lastRemainingSeconds ||
                        nowElapsedMs > session.estimatedEndElapsedMs + REUSE_GRACE_MS)))
        ) {
            session = null
        }

        if (session == null) {
            if (remainingSeconds <= 0) return Decision()
            val created = Session(
                key = card.key,
                packageName = card.packageName,
                eventType = card.eventType,
                action = action,
                lastRemainingSeconds = remainingSeconds,
                estimatedEndElapsedMs = nowElapsedMs + remainingSeconds * 1_000L,
            )
            sessions[card.key] = created
            if (leadSeconds > 0 && remainingSeconds <= leadSeconds) {
                created.alerted = true
                created.generation = ++nextGeneration
                return Decision(
                    reminder = upcomingReminder(created, remainingSeconds),
                    cancelKey = created.key,
                )
            }
            return schedule(created, nowElapsedMs, leadSeconds)
        }

        if (session.alerted) {
            if (remainingSeconds >= 0) {
                session.lastRemainingSeconds = remainingSeconds
                session.estimatedEndElapsedMs = nowElapsedMs + remainingSeconds * 1_000L
            }
            return Decision()
        }

        if (completed ||
            (remainingSeconds == 0 && session.lastRemainingSeconds > 0)
        ) {
            session.lastRemainingSeconds = 0
            session.alerted = true
            session.generation = ++nextGeneration
            return Decision(
                reminder = completionReminder(session),
                cancelKey = session.key,
            )
        }

        if (remainingSeconds > 0) {
            session.lastRemainingSeconds = remainingSeconds
            session.estimatedEndElapsedMs = nowElapsedMs + remainingSeconds * 1_000L
            if (leadSeconds > 0 && remainingSeconds <= leadSeconds) {
                session.alerted = true
                session.generation = ++nextGeneration
                return Decision(
                    reminder = upcomingReminder(session, remainingSeconds),
                    cancelKey = session.key,
                )
            }
            return schedule(session, nowElapsedMs, leadSeconds)
        }
        return Decision()
    }

    private fun schedule(
        session: Session,
        nowElapsedMs: Long,
        leadSeconds: Int,
    ): Decision {
        if (session.alerted) return Decision()
        session.generation = ++nextGeneration
        return Decision(
            timer = WatchGameFlashbackTimer(
                key = session.key,
                generation = session.generation,
                fireAtElapsedMs = maxOf(
                    nowElapsedMs,
                    session.estimatedEndElapsedMs - leadSeconds * 1_000L,
                ),
            ),
            cancelKey = session.key,
        )
    }

    private fun removeSession(
        key: String,
        nowElapsedMs: Long,
        rawLeadSeconds: Int,
    ): Decision {
        val session = sessions.remove(key) ?: return Decision()
        if (session.alerted || session.estimatedEndElapsedMs <= 0L) {
            return Decision(cancelKey = key)
        }
        val leadSeconds = clampLeadSeconds(rawLeadSeconds)
        val withinCompletionEdge =
            nowElapsedMs >= session.estimatedEndElapsedMs - REMOVAL_EARLY_GRACE_MS &&
                nowElapsedMs <= session.estimatedEndElapsedMs + REMOVAL_LATE_GRACE_MS
        if (leadSeconds == 0 && withinCompletionEdge) {
            session.alerted = true
            return Decision(
                reminder = completionReminder(session),
                cancelKey = key,
            )
        }
        return Decision(cancelKey = key)
    }

    private fun upcomingReminder(
        session: Session,
        remainingSeconds: Int,
    ): WatchGameFlashbackReminder {
        val seconds = remainingSeconds.coerceAtLeast(1)
        return WatchGameFlashbackReminder(
            card = buildCard(
                session = session,
                key = session.key,
                title = "即将${session.action} ${seconds}秒",
                text = "还有${seconds}秒${session.action}",
                capsuleTitle = "即将${session.action}",
                capsuleContent = "${seconds}秒",
                capsuleRemind = true,
            ),
            standalone = false,
            remainingSeconds = seconds,
            completion = false,
        )
    }

    private fun completionReminder(session: Session): WatchGameFlashbackReminder {
        val takeoff = session.action == "起飞"
        return WatchGameFlashbackReminder(
            card = buildCard(
                session = session,
                key = "${session.key}:done",
                title = if (takeoff) "已起飞" else "已复活",
                text = if (takeoff) "准备起飞" else "已复活 准备进场",
                capsuleTitle = if (takeoff) "已起飞" else "已复活",
                capsuleContent = "准备进场",
                capsuleRemind = true,
            ),
            standalone = true,
            remainingSeconds = 0,
            completion = true,
        )
    }

    private fun buildCard(
        session: Session,
        key: String,
        title: String,
        text: String,
        capsuleTitle: String,
        capsuleContent: String,
        capsuleRemind: Boolean,
    ) = WatchLiveCard(
        key = key,
        packageName = session.packageName,
        title = title,
        text = text,
        capsuleTitle = capsuleTitle,
        capsuleContent = capsuleContent,
        eventType = session.eventType,
        progress = -1,
        operation = WatchLiveOperation.CREATE,
        capsuleRemind = capsuleRemind,
    )

    companion object {
        const val MIN_LEAD_SECONDS = 0
        const val MAX_LEAD_SECONDS = 300
        const val DEFAULT_LEAD_SECONDS = 5
        const val MAX_COUNTDOWN_SECONDS = 600

        private const val PLAYING_PREFIX = "game-fb:"
        private const val REMOVAL_EARLY_GRACE_MS = 2_500L
        private const val REMOVAL_LATE_GRACE_MS = 2_000L
        private const val REUSE_GRACE_MS = 2_500L

        private val MIXED_COUNTDOWN = Regex(
            """(?<!\d)(\d{1,2})\s*分(?:钟)?\s*(\d{1,2})\s*秒""",
        )
        private val SECOND_COUNTDOWN = Regex(
            """(?<!\d)(\d{1,3})\s*(?:秒|s|sec)(?![A-Za-z0-9])""",
            RegexOption.IGNORE_CASE,
        )
        private val CLOCK_COUNTDOWN = Regex("""(?<!\d)(\d{1,2}):(\d{2})(?!\d)""")

        fun clampLeadSeconds(value: Int): Int =
            value.coerceIn(MIN_LEAD_SECONDS, MAX_LEAD_SECONDS)

        fun parseRemainingSeconds(vararg candidates: String?): Int {
            for (raw in candidates) {
                val value = raw?.trim().orEmpty()
                if (value.isEmpty()) continue
                val mixed = MIXED_COUNTDOWN.find(value)
                if (mixed != null) {
                    val minutes = mixed.groupValues[1].toIntOrNull()
                    val seconds = mixed.groupValues[2].toIntOrNull()
                    if (minutes == null || seconds == null) continue
                    val total = minutes * 60 + seconds
                    if (seconds < 60 && total <= MAX_COUNTDOWN_SECONDS) return total
                    continue
                }
                val second = SECOND_COUNTDOWN.find(value)
                if (second != null) {
                    val seconds = second.groupValues[1].toIntOrNull() ?: continue
                    if (seconds <= MAX_COUNTDOWN_SECONDS) return seconds
                    continue
                }
                val clock = CLOCK_COUNTDOWN.find(value)
                if (clock != null) {
                    val minutes = clock.groupValues[1].toIntOrNull() ?: continue
                    val seconds = clock.groupValues[2].toIntOrNull() ?: continue
                    if (seconds < 60 && minutes <= 10) return minutes * 60 + seconds
                }
            }
            return -1
        }

        fun isCompletionText(vararg candidates: String?): Boolean {
            for (raw in candidates) {
                val value = raw?.lowercase(Locale.ROOT).orEmpty()
                if (value.contains("已复活") ||
                    value.contains("复活完成") ||
                    value.contains("立刻复活") ||
                    value.contains("准备起飞") ||
                    value.contains("已起飞") ||
                    value.contains("立即进场") ||
                    value.contains("revived")
                ) {
                    return true
                }
            }
            return false
        }

        fun inferAction(vararg candidates: String?): String {
            for (raw in candidates) {
                val value = raw.orEmpty()
                if (value.contains("复活")) return "复活"
                if (value.contains("起飞") ||
                    value.contains("跳伞") ||
                    value.contains("航线")
                ) {
                    return "起飞"
                }
            }
            return "复活"
        }

        fun isGameFlashback(card: WatchLiveCard): Boolean =
            isGameFlashbackKey(card.key)

        fun isGameFlashbackKey(key: String): Boolean =
            key.startsWith(PLAYING_PREFIX)
    }
}
