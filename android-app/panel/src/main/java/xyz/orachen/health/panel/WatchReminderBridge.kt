package xyz.orachen.health.panel

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.StatusBarNotification
import xyz.orachen.health.panel.watch.WatchReminderAction
import xyz.orachen.health.panel.watch.WatchReminderOperation
import xyz.orachen.health.panel.watch.WatchReminderTransport
import xyz.orachen.health.panel.watch.WatchSession
import xyz.orachen.health.panel.watch.WatchWifiSupport
import xyz.orachen.health.panel.xposed.WatchReminderBridgeContract

internal enum class WatchReminderKind(
    val label: String,
    val preference: String,
    val hostPackage: String,
) {
    ALARM("手机闹钟", "alarm_bridge", "com.coloros.alarmclock"),
    TIMER("计时器", "timer_bridge", "com.coloros.alarmclock"),
    CALENDAR("日程提醒", "calendar_bridge", "com.coloros.calendar"),
}

internal data class WatchReminderItem(
    val id: Int,
    val key: String,
    val postedMs: Long,
    val kind: WatchReminderKind,
    val title: String,
    val snoozeMinutes: Int,
    val bridgeToken: String? = null,
)

internal data class WatchReminderHandleResult(
    val handled: Boolean,
    val keepWaiting: Boolean,
    val message: String,
)

internal enum class WatchReminderDispatchStatus(val code: String) {
    NO_WORK("no_work"),
    WRITTEN("written"),
    CLOSED("closed"),
    SKIPPED_UNSUPPORTED("skipped_unsupported"),
}

internal data class WatchReminderDispatch(
    val status: WatchReminderDispatchStatus = WatchReminderDispatchStatus.NO_WORK,
    val message: String = "",
)

internal object WatchReminderCompatibility {
    // Verified with this model's native alert and Stop/Snooze replies. WATCH Air can
    // report 8/9 as absent from its command table, although the authenticated route works.
    private val watchAirName = Regex(
        """(?:HUAWEI\s+WATCH\s+AIR(?:-[0-9A-F]{3,4})?|KTA-B19)""",
        RegexOption.IGNORE_CASE,
    )

    fun usesVerifiedRoute(bluetoothName: String?) =
        bluetoothName?.trim()?.let(watchAirName::matches) == true
}

internal object WatchReminderAlerts {
    private val clockPackages = setOf("com.coloros.alarmclock", "com.android.deskclock")

    fun kind(
        packageName: String,
        category: String?,
        channel: String?,
        ongoing: Boolean,
        flags: Int,
        actionCount: Int,
    ): WatchReminderKind? {
        if (packageName == "com.coloros.calendar") {
            return if (category == Notification.CATEGORY_ALARM) WatchReminderKind.CALENDAR else null
        }
        if (packageName !in clockPackages) return null
        if (category == Notification.CATEGORY_ALARM) return WatchReminderKind.ALARM
        if (category == Notification.CATEGORY_PROGRESS) return WatchReminderKind.TIMER
        val id = channel.orEmpty().lowercase()
        if (id.contains("timer_notification") || id.contains("timer_alert")) {
            return WatchReminderKind.TIMER
        }
        if (id.contains("alarm_notification") || id.contains("clock_alarm")) {
            return WatchReminderKind.ALARM
        }
        val alertChannel = id.contains("timer_notification") ||
            id.contains("alarm_notification") ||
            id.contains("clock_alarm") ||
            id.contains("timer_alert")
        return if (
            alertChannel &&
            !ongoing &&
            actionCount > 0 &&
            flags and Notification.FLAG_ONLY_ALERT_ONCE != 0
        ) {
            if (id.contains("timer")) WatchReminderKind.TIMER else WatchReminderKind.ALARM
        } else {
            null
        }
    }

    fun isSystemReminder(packageName: String): Boolean =
        packageName == "com.coloros.calendar" || packageName in clockPackages

    fun isEnabled(context: Context, kind: WatchReminderKind): Boolean =
        WatchFeaturePreferences.read(context.applicationContext)
            .optBoolean(kind.preference, false)
}

internal object WatchReminderActions {
    private val targets = object : LinkedHashMap<String, Map<WatchReminderOperation, PendingIntent>>(
        16,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Map<WatchReminderOperation, PendingIntent>>?,
        ): Boolean = size > 32
    }

    @Synchronized
    fun register(key: String, actions: Array<Notification.Action>?) {
        if (actions == null) return
        val registered = linkedMapOf<WatchReminderOperation, PendingIntent>()
        for (action in actions) {
            val intent = action.actionIntent ?: continue
            val operation = classify(action.title?.toString().orEmpty()) ?: continue
            registered.putIfAbsent(operation, intent)
        }
        if (registered.isEmpty()) targets.remove(key) else targets[key] = registered
    }

    @Synchronized
    fun supports(key: String, operation: WatchReminderOperation): Boolean =
        targets[key]?.containsKey(operation) == true

    fun perform(key: String, operation: WatchReminderOperation): Boolean {
        val target = synchronized(this) { targets[key]?.get(operation) } ?: return false
        return runCatching {
            target.send()
            true
        }.getOrDefault(false)
    }

    @Synchronized
    fun clear(key: String) {
        targets.remove(key)
    }

    fun classify(label: String): WatchReminderOperation? {
        val text = label.trim().lowercase()
        if (
            text.contains("延后") ||
            text.contains("稍后") ||
            text.contains("贪睡") ||
            text.contains("重新") ||
            text.contains("再次") ||
            text.contains("再计时") ||
            text.contains("snooze") ||
            text.contains("restart")
        ) {
            return WatchReminderOperation.SNOOZE
        }
        if (
            text.contains("停止") ||
            text.contains("关闭") ||
            text.contains("结束") ||
            text.contains("dismiss") ||
            text.contains("stop")
        ) {
            return WatchReminderOperation.DISMISS
        }
        return null
    }
}

internal object WatchReminderQueue {
    private val pending = LinkedHashMap<String, WatchReminderItem>()
    private val active = LinkedHashMap<String, WatchReminderItem>()
    private val closing = LinkedHashMap<String, WatchReminderItem>()
    private var nextId = 0x4f000000

    @Synchronized
    fun enqueue(
        key: String,
        postedMs: Long,
        kind: WatchReminderKind,
        title: String,
        snoozeMinutes: Int,
        bridgeToken: String? = null,
    ): Boolean {
        if (key.isBlank()) return false
        val currentActive = active[key]
        if (currentActive?.postedMs == postedMs) return false
        val existing = pending[key]
        val id = existing?.id ?: nextReminderId()
        pending[key] = WatchReminderItem(
            id = id,
            key = key,
            postedMs = postedMs,
            kind = kind,
            title = WatchNotificationEncoding.limit(title.ifBlank { kind.label }, 127),
            snoozeMinutes = snoozeMinutes.coerceIn(0, 255),
            bridgeToken = bridgeToken?.takeIf { it.length >= 32 },
        )
        closing.remove(key)
        WatchReminderDiagnostics.record("queued:${kind.name.lowercase()}:$id")
        return true
    }

    @Synchronized
    fun removed(key: String, postedMs: Long): Boolean {
        var changed = false
        val waiting = pending[key]
        if (waiting != null && waiting.postedMs <= postedMs) {
            pending.remove(key)
            WatchReminderActions.clear(key)
            WatchReminderDiagnostics.record("pending-removed:${waiting.id}")
            changed = true
        }
        val current = active[key]
        if (current != null && current.postedMs <= postedMs) {
            active.remove(key)
            closing[key] = current
            WatchReminderActions.clear(key)
            WatchReminderDiagnostics.record("close-queued:${current.id}")
            changed = true
        }
        return changed
    }

    @Synchronized
    fun hasWork(): Boolean = pending.isNotEmpty() || active.isNotEmpty() || closing.isNotEmpty()

    @Synchronized
    fun hasSendWork(): Boolean = pending.isNotEmpty() || closing.isNotEmpty()

    @Synchronized
    fun needsActionWait(): Boolean = active.isNotEmpty()

    @Synchronized
    fun deliver(session: WatchReminderTransport, bluetoothName: String?): WatchReminderDispatch {
        if (!hasWork()) return WatchReminderDispatch()
        if (WatchReminderCompatibility.usesVerifiedRoute(bluetoothName)) {
            WatchReminderDiagnostics.record("verified-route")
        } else if (session.reminderSupport() == WatchWifiSupport.UNSUPPORTED) {
            clear()
            WatchReminderDiagnostics.record("unsupported-device")
            return WatchReminderDispatch(
                WatchReminderDispatchStatus.SKIPPED_UNSUPPORTED,
                "设备未声明原生提醒能力，本次未发送",
            )
        }
        val messages = ArrayList<String>()
        var status = WatchReminderDispatchStatus.NO_WORK
        val closingIterator = closing.entries.iterator()
        while (closingIterator.hasNext()) {
            val item = closingIterator.next().value
            session.closeReminder(item.id)
            closingIterator.remove()
            status = WatchReminderDispatchStatus.CLOSED
            messages += "手机已结束提醒，手表提示已关闭"
            WatchReminderDiagnostics.record("closed:${item.id}")
        }

        if (pending.isNotEmpty()) {
            val activeIterator = active.entries.iterator()
            while (activeIterator.hasNext()) {
                val item = activeIterator.next().value
                session.closeReminder(item.id)
                activeIterator.remove()
            }
            val next = pending.values.maxByOrNull { it.postedMs }
            if (next != null) {
                WatchReminderActions.clear(next.key)
                WatchReminderActions.register(
                    next.key,
                    WatchReminderActionSnapshot.take(next.key),
                )
                session.openReminder(next.id, next.title, next.snoozeMinutes)
                active[next.key] = next
                pending.remove(next.key)
                status = WatchReminderDispatchStatus.WRITTEN
                messages += "已通过蓝牙发送原生提醒" +
                    if (next.snoozeMinutes > 0) "，支持延后 ${next.snoozeMinutes} 分钟" else ""
                WatchReminderDiagnostics.record("opened:${next.id}")
            }
        } else if (active.isNotEmpty()) {
            for (item in active.values.toList()) {
                session.openReminder(item.id, item.title, item.snoozeMinutes)
                WatchReminderDiagnostics.record("reopened:${item.id}")
            }
            status = WatchReminderDispatchStatus.WRITTEN
            messages += "手表提醒通道已重新连接"
        }
        return WatchReminderDispatch(status, messages.joinToString("；"))
    }

    @Synchronized
    fun handle(action: WatchReminderAction, session: WatchReminderTransport): WatchReminderHandleResult {
        val item = active.values.firstOrNull { it.id == action.id }
            ?: return WatchReminderHandleResult(false, false, "")
        if (
            action.operation == WatchReminderOperation.SNOOZE &&
            item.snoozeMinutes == 0
        ) {
            WatchReminderDiagnostics.record("ignored-snooze:${item.id}")
            return WatchReminderHandleResult(true, true, "该提醒没有开放延后操作")
        }
        val applied = if (item.bridgeToken != null) {
            performExternal(item, action.operation)
        } else {
            WatchReminderActions.perform(item.key, action.operation)
        }
        if (!applied) {
            WatchReminderDiagnostics.record("action-unavailable:${item.id}")
            return WatchReminderHandleResult(true, true, "手表动作已收到，但手机端无法执行")
        }
        active.remove(item.key)
        WatchReminderActions.clear(item.key)
        if (action.operation == WatchReminderOperation.DISMISS) {
            runCatching { session.closeReminder(item.id) }
        }
        val label = if (action.operation == WatchReminderOperation.SNOOZE) "延后" else "停止"
        WatchReminderDiagnostics.record(
            "handled:${action.operation.name.lowercase()}:${item.id}",
        )
        return WatchReminderHandleResult(true, false, "手表已${label}${item.kind.label}")
    }

    private fun performExternal(
        item: WatchReminderItem,
        operation: WatchReminderOperation,
    ): Boolean {
        val context = WatchDiagnosticsContext.application ?: return false
        val intent = Intent(
            WatchReminderBridgeContract.action(context.packageName),
        )
            .setPackage(item.kind.hostPackage)
            .putExtra(WatchReminderBridgeContract.EXTRA_TOKEN, item.bridgeToken)
            .putExtra(WatchReminderBridgeContract.EXTRA_KEY, item.key)
            .putExtra(
                WatchReminderBridgeContract.EXTRA_OPERATION,
                operation.name,
            )
        return runCatching {
            context.sendBroadcast(intent)
            true
        }.getOrDefault(false)
    }

    fun openActionWait(
        session: WatchReminderTransport,
        bluetoothName: String?,
        onDispatch: (WatchReminderDispatch) -> Unit = {},
        waitTimeoutMs: Long = 10 * 60_000L,
        onHeartbeat: () -> Unit = {},
    ): String? {
        val deadline = System.nanoTime() + waitTimeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (System.nanoTime() < deadline) {
            onHeartbeat()
            // Phone-side Stop or a newer alarm can arrive without a packet from the watch.
            if (hasSendWork()) onDispatch(deliver(session, bluetoothName))
            if (!needsActionWait()) return null
            val action = session.receiveReminderAction(350) ?: continue
            val result = handle(action, session)
            if (!result.handled) continue
            if (result.keepWaiting) {
                WatchReminderDiagnostics.record("waiting-after-action:${action.id}")
                continue
            }
            return result.message
        }
        // A bounded socket wait must not dismiss the alert. It stays active until the phone or
        // watch actually stops or snoozes it, so a later session can still close it cleanly.
        if (hasSendWork()) onDispatch(deliver(session, bluetoothName))
        return null
    }

    @Synchronized
    fun clear() {
        for (key in pending.keys) WatchReminderActions.clear(key)
        for (key in active.keys) WatchReminderActions.clear(key)
        for (key in closing.keys) WatchReminderActions.clear(key)
        pending.clear()
        active.clear()
        closing.clear()
        WatchReminderDiagnostics.record("cleared")
    }

    @Synchronized
    fun clearKind(kind: WatchReminderKind) {
        val removedPending = pending.entries
            .filter { it.value.kind == kind }
            .map { it.key }
        for (key in removedPending) {
            pending.remove(key)
            WatchReminderActions.clear(key)
        }
        val movedActive = active.entries
            .filter { it.value.kind == kind }
            .map { it.key }
        for (key in movedActive) {
            val item = active.remove(key) ?: continue
            closing[key] = item
            WatchReminderActions.clear(key)
        }
        WatchReminderDiagnostics.record("disabled:${kind.name.lowercase()}")
    }

    private fun nextReminderId(): Int {
        do {
            nextId = (nextId + 1) and 0x7fffffff
        } while (nextId == 0)
        return nextId
    }
}

/**
 * The listener registers PendingIntents as it receives an alert; the queue keeps a separate
 * identity map so reconnecting or reopening the watch alert does not lose the original token.
 */
private object WatchReminderActionSnapshot {
    private val actions = LinkedHashMap<String, Array<Notification.Action>?>()

    @Synchronized
    fun put(key: String, value: Array<Notification.Action>?) {
        if (actions.size >= 32) actions.remove(actions.keys.first())
        actions[key] = value
    }

    @Synchronized
    fun take(key: String): Array<Notification.Action>? = actions[key]
}

internal object WatchReminderInbox {
    fun onPosted(context: Context, sbn: StatusBarNotification): Boolean {
        WatchDiagnosticsContext.attach(context)
        val notification = sbn.notification ?: return false
        val actionCount = notification.actions?.size ?: 0
        val kind = WatchReminderAlerts.kind(
            packageName = sbn.packageName,
            category = notification.category,
            channel = notification.channelId,
            ongoing = sbn.isOngoing,
            flags = notification.flags,
            actionCount = actionCount,
        )
        if (WatchReminderAlerts.isSystemReminder(sbn.packageName)) {
            WatchReminderDiagnostics.record(
                "seen:${kind?.name?.lowercase() ?: "ignored"}:" +
                    "${notification.channelId.orEmpty().take(48)}:" +
                    "${notification.category.orEmpty()}:" +
                    "ongoing=${sbn.isOngoing}:flags=${notification.flags}:actions=$actionCount",
            )
        }
        if (kind == null) return WatchReminderAlerts.isSystemReminder(sbn.packageName)
        if (!WatchReminderAlerts.isEnabled(context, kind)) {
            WatchReminderDiagnostics.record("disabled:${kind.name.lowercase()}")
            return true
        }
        if (notification.visibility == Notification.VISIBILITY_SECRET ||
            notification.flags and (
                Notification.FLAG_GROUP_SUMMARY or
                    Notification.FLAG_LOCAL_ONLY
                ) != 0
        ) {
            return true
        }
        val actions = notification.actions
        WatchReminderActions.register(sbn.key, actions)
        WatchReminderActionSnapshot.put(sbn.key, actions)
        val title = reminderTitle(notification.extras, kind)
        val snoozeMinutes = if (
            WatchReminderActions.supports(sbn.key, WatchReminderOperation.SNOOZE)
        ) {
            5
        } else {
            0
        }
        if (
            WatchReminderQueue.enqueue(
                key = sbn.key,
                postedMs = sbn.postTime,
                kind = kind,
                title = title,
                snoozeMinutes = snoozeMinutes,
            )
        ) {
            WatchAutoSyncService.syncNow(context)
        }
        return true
    }

    fun onRemoved(context: Context, sbn: StatusBarNotification): Boolean {
        WatchDiagnosticsContext.attach(context)
        if (!WatchReminderAlerts.isSystemReminder(sbn.packageName)) return false
        WatchReminderDiagnostics.record("removed:${sbn.packageName}:${sbn.postTime}")
        WatchReminderActions.clear(sbn.key)
        WatchReminderActionSnapshot.put(sbn.key, null)
        if (WatchReminderQueue.removed(sbn.key, sbn.postTime)) {
            WatchAutoSyncService.syncNow(context)
        }
        return true
    }

    private fun reminderTitle(extras: Bundle?, kind: WatchReminderKind): String {
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        if (title.isNotEmpty()) return title
        val text = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) return text
        return kind.label
    }
}

internal object WatchReminderDiagnostics {
    private const val PREFERENCES = "watch_reminder_diagnostics"
    private const val LAST_EVENT = "last_event"
    private const val LAST_EVENT_MS = "last_event_ms"

    fun record(event: String) {
        val context = WatchDiagnosticsContext.application
        if (context != null) {
            WatchDiagnosticLog.legacy(context, "reminder", event)
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                .putString(LAST_EVENT, event.take(160))
                .putLong(LAST_EVENT_MS, System.currentTimeMillis())
                .commit()
        }
    }
}

internal object WatchDiagnosticsContext {
    @Volatile
    var application: Context? = null

    fun attach(context: Context) {
        application = context.applicationContext
    }
}
