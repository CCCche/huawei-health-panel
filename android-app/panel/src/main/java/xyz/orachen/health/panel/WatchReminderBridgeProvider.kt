package xyz.orachen.health.panel

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import xyz.orachen.health.panel.xposed.WatchReminderBridgeContract
import xyz.orachen.health.panel.watch.WatchLiveCard
import xyz.orachen.health.panel.watch.WatchLiveOperation

/**
 * Receives ring events from HP's optional LSPosed hooks inside ColorOS Clock and Calendar.
 *
 * The provider is callable because the hooks run under the host app's UID. It only accepts the
 * installed Clock and Calendar packages and never exposes reminder labels through query APIs.
 */
class WatchReminderBridgeProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val app = context?.applicationContext ?: return null
        val caller = getCallingPackage()
        if (caller != CLOCK_PACKAGE && caller != CALENDAR_PACKAGE &&
            caller != UMS_PACKAGE
        ) {
            return null
        }
        WatchDiagnosticsContext.attach(app)
        if (method == WatchReminderBridgeContract.METHOD_LIVE_SYNC ||
            method == WatchReminderBridgeContract.METHOD_LIVE_UPSERT
        ) {
            if (caller != UMS_PACKAGE) return null
            val accepted = if (method == WatchReminderBridgeContract.METHOD_LIVE_UPSERT) {
                onLiveUpsert(app, extras ?: return null)
            } else {
                onLiveSync(app, extras ?: return null)
            }
            return Bundle().apply { putBoolean("accepted", accepted) }
        }
        if (caller != CLOCK_PACKAGE && caller != CALENDAR_PACKAGE) return null
        val bridge = extras ?: return null
        val key = bridge.getString(WatchReminderBridgeContract.EXTRA_KEY).orEmpty()
        val postedMs = bridge.getLong(WatchReminderBridgeContract.EXTRA_POSTED, 0L)
        val token = bridge.getString(WatchReminderBridgeContract.EXTRA_TOKEN).orEmpty()
        if (key.isBlank() || postedMs <= 0L || token.length < 32) return null

        val accepted = when (method) {
            WatchReminderBridgeContract.METHOD_RING -> onRing(caller, bridge, key, postedMs, token)
            WatchReminderBridgeContract.METHOD_CLOSE -> onClose(key, postedMs)
            else -> false
        }
        return Bundle().apply { putBoolean("accepted", accepted) }
    }

    @Suppress("DEPRECATION")
    private fun onLiveSync(app: android.content.Context, bridge: Bundle): Boolean {
        val raw = bridge.getParcelableArrayList<Bundle>(
            WatchReminderBridgeContract.EXTRA_LIVE_CARDS,
        ).orEmpty()
        val featurePreferences = WatchFeaturePreferences.read(app)
        val liveEnabled = featurePreferences.optBoolean("coloros_live", false)
        val gameFlashbackEnabled = featurePreferences.optBoolean("game_flashback", false)
        val snapshot = if (!liveEnabled && !gameFlashbackEnabled) {
            emptyList()
        } else {
            raw.mapNotNull { item ->
                val key = item.getString(WatchReminderBridgeContract.EXTRA_LIVE_KEY).orEmpty()
                val title = item.getString(WatchReminderBridgeContract.EXTRA_LIVE_TITLE).orEmpty()
                val text = item.getString(WatchReminderBridgeContract.EXTRA_LIVE_TEXT).orEmpty()
                if (key.isBlank() || (title.isBlank() && text.isBlank())) return@mapNotNull null
                val gameFlashback = WatchGameFlashbackCoordinator.isGameFlashbackKey(key)
                if ((gameFlashback && !gameFlashbackEnabled) ||
                    (!gameFlashback && !liveEnabled)
                ) {
                    return@mapNotNull null
                }
                WatchLiveCard(
                    key = key,
                    packageName = item.getString(
                        WatchReminderBridgeContract.EXTRA_LIVE_PACKAGE,
                    ).orEmpty(),
                    title = title,
                    text = text,
                    capsuleTitle = item.getString(
                        WatchReminderBridgeContract.EXTRA_LIVE_CAPSULE_TITLE,
                    ).orEmpty(),
                    capsuleContent = item.getString(
                        WatchReminderBridgeContract.EXTRA_LIVE_CAPSULE_CONTENT,
                    ).orEmpty(),
                    eventType = item.getString(
                        WatchReminderBridgeContract.EXTRA_LIVE_EVENT,
                    ).orEmpty(),
                    progress = item.getInt(
                        WatchReminderBridgeContract.EXTRA_LIVE_PROGRESS,
                        -1,
                    ),
                    operation = WatchLiveOperation.CREATE,
                )
            }
        }
        val changed = WatchLiveWindowQueue.sync(snapshot)
        val gameChanged = WatchGameFlashbackManager.onSnapshot(app, snapshot)
        WatchLiveWindowQueue.recordSnapshot(snapshot.size, changed)
        if (changed || gameChanged) WatchAutoSyncService.syncNow(app)
        return true
    }

    @Suppress("DEPRECATION")
    private fun onLiveUpsert(app: android.content.Context, bridge: Bundle): Boolean {
        if (!WatchFeaturePreferences.read(app).optBoolean("coloros_live", false)) return false
        val raw = bridge.getParcelableArrayList<Bundle>(
            WatchReminderBridgeContract.EXTRA_LIVE_CARDS,
        ).orEmpty()
        val item = raw.firstOrNull() ?: return false
        val key = item.getString(WatchReminderBridgeContract.EXTRA_LIVE_KEY).orEmpty()
        val title = item.getString(WatchReminderBridgeContract.EXTRA_LIVE_TITLE).orEmpty()
        val text = item.getString(WatchReminderBridgeContract.EXTRA_LIVE_TEXT).orEmpty()
        if (key.isBlank() || (title.isBlank() && text.isBlank())) return false
        if (WatchGameFlashbackCoordinator.isGameFlashbackKey(key)) return false
        val card = WatchLiveCard(
            key = key,
            packageName = item.getString(
                WatchReminderBridgeContract.EXTRA_LIVE_PACKAGE,
            ).orEmpty(),
            title = title,
            text = text,
            capsuleTitle = item.getString(
                WatchReminderBridgeContract.EXTRA_LIVE_CAPSULE_TITLE,
            ).orEmpty(),
            capsuleContent = item.getString(
                WatchReminderBridgeContract.EXTRA_LIVE_CAPSULE_CONTENT,
            ).orEmpty(),
            eventType = item.getString(
                WatchReminderBridgeContract.EXTRA_LIVE_EVENT,
            ).orEmpty(),
            progress = item.getInt(
                WatchReminderBridgeContract.EXTRA_LIVE_PROGRESS,
                -1,
            ),
            operation = WatchLiveOperation.CREATE,
        )
        val changed = WatchLiveWindowQueue.upsertFromPush(card)
        if (changed) WatchAutoSyncService.syncNow(app)
        return true
    }

    private fun onRing(
        caller: String?,
        bridge: Bundle,
        key: String,
        postedMs: Long,
        token: String,
    ): Boolean {
        val app = context?.applicationContext ?: return false
        val kind = when (bridge.getString(WatchReminderBridgeContract.EXTRA_KIND)) {
            WatchReminderBridgeContract.KIND_ALARM -> WatchReminderKind.ALARM
            WatchReminderBridgeContract.KIND_TIMER -> WatchReminderKind.TIMER
            WatchReminderBridgeContract.KIND_CALENDAR -> WatchReminderKind.CALENDAR
            else -> return false
        }
        if (caller != kind.hostPackage) return false
        if (!WatchReminderAlerts.isEnabled(app, kind)) {
            WatchReminderDiagnostics.record("xposed-disabled")
            return false
        }
        val title = bridge.getString(WatchReminderBridgeContract.EXTRA_TITLE)
            .orEmpty()
            .ifBlank { kind.label }
        val snoozeMinutes = bridge.getInt(
            WatchReminderBridgeContract.EXTRA_SNOOZE_MINUTES,
            0,
        ).coerceIn(0, 255)
        val accepted = WatchReminderQueue.enqueue(
            key = key,
            postedMs = postedMs,
            kind = kind,
            title = title,
            snoozeMinutes = snoozeMinutes,
            bridgeToken = token,
        )
        WatchReminderDiagnostics.record(
            if (accepted) "xposed-ring:${kind.name.lowercase()}" else
                "xposed-ring-duplicate",
        )
        if (accepted) WatchAutoSyncService.syncNow(app)
        return accepted
    }

    private fun onClose(key: String, postedMs: Long): Boolean {
        val app = context?.applicationContext ?: return false
        val changed = WatchReminderQueue.removed(key, postedMs)
        WatchReminderDiagnostics.record(if (changed) "xposed-close" else "xposed-close-stale")
        if (changed) WatchAutoSyncService.syncNow(app)
        return changed
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    private companion object {
        const val CLOCK_PACKAGE = "com.coloros.alarmclock"
        const val CALENDAR_PACKAGE = "com.coloros.calendar"
        const val UMS_PACKAGE = "com.oplus.pantanal.ums"
    }
}
