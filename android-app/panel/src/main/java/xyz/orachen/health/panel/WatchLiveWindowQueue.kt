package xyz.orachen.health.panel

import android.content.Context
import xyz.orachen.health.panel.watch.WatchLiveCard
import xyz.orachen.health.panel.watch.WatchLiveOperation
import xyz.orachen.health.panel.watch.WatchSession

/**
 * Reconciles ColorOS UMS snapshots into ordered SmartEdge create/update/close operations.
 *
 * UMS is a snapshot source, while the watch transport is event based. Keeping the latest desired
 * card and a separate pending map lets disconnected watches catch up without replaying stale
 * intermediate progress values.
 */
internal object WatchLiveWindowQueue {
    private const val PREFERENCES = "watch_live_window_diagnostics"
    private const val LAST_EVENT = "last_event"
    private const val LAST_EVENT_MS = "last_event_ms"
    private const val MAX_ACTIVE = 32
    private const val GAME_FLASHBACK_PREFIX = "game-fb:"

    private val active = LinkedHashMap<String, WatchLiveCard>()
    private val transientActive = LinkedHashMap<String, WatchLiveCard>()
    private val pending = LinkedHashMap<String, WatchLiveCard>()
    private val pushOwned = HashSet<String>()
    private val externalOwned = HashSet<String>()

    @Synchronized
    fun sync(snapshot: List<WatchLiveCard>): Boolean {
        val incoming = LinkedHashMap<String, WatchLiveCard>()
        for (card in snapshot) {
            if (incoming.size >= MAX_ACTIVE) break
            incoming[card.key] = card.copy(operation = WatchLiveOperation.CREATE)
        }
        var changed = false

        for (key in active.keys.toList()) {
            if (externalOwned.contains(key)) continue
            if (incoming.containsKey(key)) continue
            val removed = active.remove(key) ?: continue
            pushOwned.remove(key)
            pending[key] = removed.withOperation(WatchLiveOperation.CLOSE)
            record("queued:${removed.key}:close")
            changed = true
        }

        for (card in incoming.values) {
            if (externalOwned.contains(card.key)) continue
            if (pushOwned.contains(card.key)) continue
            val previous = active[card.key]
            when {
                previous == null -> {
                    active[card.key] = card
                    pending[card.key] = card.withOperation(WatchLiveOperation.CREATE)
                    record("queued:${card.key}:create")
                    changed = true
                }
                !previous.sameContent(card) -> {
                    active[card.key] = card
                    pending[card.key] = card.withOperation(WatchLiveOperation.UPDATE)
                    record("queued:${card.key}:update")
                    changed = true
                }
            }
        }
        return changed
    }

    @Synchronized
    fun upsertFromPush(card: WatchLiveCard): Boolean {
        pushOwned += card.key
        val previous = active[card.key]
        if (previous != null && previous.sameContent(card)) return false
        active[card.key] = card.copy(operation = WatchLiveOperation.CREATE)
        val operation = if (previous == null) {
            WatchLiveOperation.CREATE
        } else {
            WatchLiveOperation.UPDATE
        }
        pending[card.key] = card.withOperation(operation)
        record("queued:${card.key}:${operation.name.lowercase()}-push")
        return true
    }

    /** Adds a card produced inside HP (for example an active media session). */
    @Synchronized
    fun upsertExternal(card: WatchLiveCard): Boolean {
        externalOwned += card.key
        val previous = active[card.key]
        if (previous != null && previous.sameContent(card)) return false
        active[card.key] = card.copy(operation = WatchLiveOperation.CREATE)
        val operation = if (previous == null) {
            WatchLiveOperation.CREATE
        } else {
            WatchLiveOperation.UPDATE
        }
        pending[card.key] = card.withOperation(operation)
        record("queued:${card.key}:${operation.name.lowercase()}-external")
        return true
    }

    @Synchronized
    fun closeExternal(key: String): Boolean {
        if (!externalOwned.remove(key)) return false
        val removed = active.remove(key) ?: return false
        pending[key] = removed.withOperation(WatchLiveOperation.CLOSE)
        record("queued:$key:close-external")
        return true
    }

    @Synchronized
    fun hasWork(): Boolean = pending.isNotEmpty()

    @Synchronized
    fun activeCount(): Int = active.size

    /**
     * Queues a vibration-bearing overlay without replacing the desired base-card snapshot.
     *
     * Pre-alert updates keep the countdown key. Completion cards use a separate `:done` key and
     * are tracked as transient until their explicit close operation is queued.
     */
    @Synchronized
    fun alert(card: WatchLiveCard, standalone: Boolean): Boolean {
        val reminder = card.copy(capsuleRemind = true)
        if (standalone) {
            val previous = transientActive[reminder.key]
            transientActive[reminder.key] = reminder
            pending[reminder.key] = reminder.copy(
                operation = if (previous == null) {
                    WatchLiveOperation.CREATE
                } else {
                    WatchLiveOperation.UPDATE
                },
            )
            record("queued:${reminder.key}:alert")
            return true
        }

        val queued = pending[reminder.key]
        val operation = when {
            transientActive.containsKey(reminder.key) -> WatchLiveOperation.UPDATE
            queued?.operation == WatchLiveOperation.CREATE -> WatchLiveOperation.CREATE
            queued?.operation == WatchLiveOperation.CLOSE -> WatchLiveOperation.CREATE
            active.containsKey(reminder.key) -> WatchLiveOperation.UPDATE
            else -> WatchLiveOperation.CREATE
        }
        pending[reminder.key] = reminder.withOperation(operation)
        record("queued:${reminder.key}:remind")
        return true
    }

    @Synchronized
    fun closeAlert(key: String): Boolean {
        val card = transientActive.remove(key) ?: return false
        pending[key] = card.withOperation(WatchLiveOperation.CLOSE)
        record("queued:$key:alert-close")
        return true
    }

    /**
     * Removes only Game Flashback base and standalone cards from the desired transport state.
     */
    @Synchronized
    fun clearGameFlashback(): Boolean {
        var changed = false
        for (key in active.keys.toList()) {
            if (!key.startsWith(GAME_FLASHBACK_PREFIX)) continue
            val removed = active.remove(key) ?: continue
            pending[key] = removed.withOperation(WatchLiveOperation.CLOSE)
            changed = true
        }
        for (key in transientActive.keys.toList()) {
            if (!key.startsWith(GAME_FLASHBACK_PREFIX)) continue
            val removed = transientActive.remove(key) ?: continue
            pending[key] = removed.withOperation(WatchLiveOperation.CLOSE)
            changed = true
        }
        if (changed) record("cleared:game-flashback")
        return changed
    }

    @Synchronized
    internal fun pendingSnapshot(): List<WatchLiveCard> = pending.values.toList()

    internal fun shouldSkipPending(card: WatchLiveCard, nowElapsedMs: Long): Boolean =
        card.operation != WatchLiveOperation.CLOSE &&
            card.expiresAtElapsedMs < Long.MAX_VALUE &&
            nowElapsedMs > card.expiresAtElapsedMs

    fun recordSnapshot(size: Int, changed: Boolean) {
        record("snapshot:$size:changed=$changed")
    }

    @Synchronized
    fun deliver(session: WatchSession): Int {
        var delivered = 0
        val iterator = pending.entries.iterator()
        val nowElapsedMs = android.os.SystemClock.elapsedRealtime()
        while (iterator.hasNext()) {
            val card = iterator.next().value
            if (shouldSkipPending(card, nowElapsedMs)) {
                iterator.remove()
                transientActive.remove(card.key)
                record("expired:${card.key}:${card.operation.wireValue}")
                continue
            }
            session.sendLiveCard(card)
            iterator.remove()
            delivered++
            record("delivered:${card.key}:${card.operation.wireValue}")
        }
        return delivered
    }

    @Synchronized
    fun clear() {
        active.clear()
        transientActive.clear()
        pending.clear()
        pushOwned.clear()
        externalOwned.clear()
        record("cleared")
    }

    private fun record(event: String) {
        val context = WatchDiagnosticsContext.application ?: return
        WatchDiagnosticLog.legacy(context, "live", event)
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(LAST_EVENT, event.take(180))
            .putLong(LAST_EVENT_MS, System.currentTimeMillis())
            .commit()
    }
}
