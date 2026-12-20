package xyz.orachen.health.panel

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log
import xyz.orachen.health.panel.watch.WatchLiveCard
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.Locale

internal data class WatchMediaSnapshot(
    val packageName: String,
    val sessionId: String,
    val appLabel: String,
    val title: String,
    val subtitle: String,
    val playing: Boolean,
    val buffering: Boolean,
)

internal object WatchMediaCardPolicy {
    fun card(snapshot: WatchMediaSnapshot): WatchLiveCard? {
        if (!snapshot.playing) return null
        val packageName = snapshot.packageName.trim()
        val title = clean(snapshot.title, 160)
        if (packageName.isEmpty() || title.isEmpty()) return null
        val subtitle = clean(snapshot.subtitle, 256).ifEmpty {
            if (snapshot.buffering) "正在缓冲" else "正在播放"
        }
        val appLabel = clean(snapshot.appLabel, 64).ifEmpty { packageName }
        val sessionId = snapshot.sessionId
            .trim()
            .lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() }
            .take(16)
            .ifEmpty { "0" }
        return WatchLiveCard(
            key = "hp-media:$packageName:$sessionId",
            packageName = packageName,
            title = title,
            text = subtitle,
            capsuleTitle = appLabel,
            capsuleContent = if (snapshot.buffering) "正在缓冲" else "正在播放",
            eventType = WatchLiveCard.EVENT_QUEUE,
        )
    }

    private fun clean(raw: String?, maximum: Int): String {
        if (raw.isNullOrBlank()) return ""
        val result = StringBuilder(minOf(raw.length, maximum))
        var previousSpace = false
        for (character in raw) {
            val value = when {
                character == '\r' || character == '\n' || character == '\t' -> ' '
                character.code < 0x20 || character.code == 0x7f -> continue
                else -> character
            }
            if (value == ' ') {
                if (result.isEmpty() || previousSpace) continue
                previousSpace = true
            } else {
                previousSpace = false
            }
            result.append(value)
            if (result.length >= maximum) break
        }
        return result.toString().trim()
    }
}

/**
 * Mirrors the active media session as a SmartEdge live card without hooking SystemUI.
 *
 * ColorOS renders its music capsule from SystemUI's notification pipeline. HP already owns a
 * notification listener, which grants read-only access to active MediaController sessions on the
 * public Android API. Watching those sessions therefore covers music, podcasts and audiobooks
 * without another LSPosed scope or a dependency on a specific music application.
 */
internal object WatchMediaLiveMonitor {
    private const val TAG = "WatchMediaLive"

    private data class Binding(
        val controller: MediaController,
        val callback: MediaController.Callback,
    )

    private val lock = Any()
    private val bindings = LinkedHashMap<String, Binding>()
    private val published = LinkedHashSet<String>()

    private var app: Context? = null
    private var manager: MediaSessionManager? = null
    private var handler: Handler? = null
    private var activeListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private var started = false

    fun refresh(context: Context) {
        if (WatchFeaturePreferences.read(context.applicationContext)
                .optBoolean("coloros_live", false)
        ) {
            start(context)
        } else {
            stopAndClose(context)
        }
    }

    fun onFeatureChanged(context: Context, enabled: Boolean) {
        if (enabled) start(context) else stopAndClose(context)
    }

    fun detach() {
        synchronized(lock) {
            detachLocked(closeCards = true)
        }
    }

    private fun start(context: Context) {
        val application = context.applicationContext
        if (!WatchNotificationListener.isAccessGranted(application)) {
            Log.d(TAG, "media monitor waiting for notification-listener access")
            return
        }
        synchronized(lock) {
            if (started) {
                requestReconcileLocked()
                return
            }
            val sessionManager = application.getSystemService(MediaSessionManager::class.java)
                ?: return
            val mainHandler = Handler(Looper.getMainLooper())
            val listener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
                reconcile(controllers.orEmpty())
            }
            try {
                sessionManager.addOnActiveSessionsChangedListener(
                    listener,
                    ComponentName(application, WatchNotificationListener::class.java),
                    mainHandler,
                )
            } catch (error: SecurityException) {
                Log.w(TAG, "active media sessions unavailable", error)
                return
            } catch (error: RuntimeException) {
                Log.w(TAG, "active media sessions unavailable", error)
                return
            }
            app = application
            manager = sessionManager
            handler = mainHandler
            activeListener = listener
            started = true
            Log.i(TAG, "media monitor started")
            requestReconcileLocked()
        }
    }

    private fun stopAndClose(context: Context) {
        var changed = false
        synchronized(lock) {
            changed = detachLocked(closeCards = true)
        }
        if (changed) WatchAutoSyncService.syncNow(context.applicationContext)
    }

    private fun requestReconcileLocked() {
        val application = app ?: return
        val sessionManager = manager ?: return
        val mainHandler = handler ?: return
        val component = ComponentName(application, WatchNotificationListener::class.java)
        mainHandler.post {
            val controllers = runCatching {
                sessionManager.getActiveSessions(component)
            }.onFailure {
                Log.w(TAG, "active media session query failed", it)
            }.getOrNull() ?: return@post
            reconcile(controllers)
        }
    }

    private fun detachLocked(closeCards: Boolean): Boolean {
        var changed = false
        val application = app
        val sessionManager = manager
        val listener = activeListener
        if (sessionManager != null && listener != null) {
            runCatching { sessionManager.removeOnActiveSessionsChangedListener(listener) }
        }
        for (binding in bindings.values) {
            runCatching { binding.controller.unregisterCallback(binding.callback) }
        }
        bindings.clear()
        if (closeCards) {
            for (key in published.toList()) {
                if (WatchLiveWindowQueue.closeExternal(key)) changed = true
            }
        }
        published.clear()
        activeListener = null
        manager = null
        handler = null
        app = null
        started = false
        return changed
    }

    private fun reconcile(controllers: List<MediaController>) {
        var changed = false
        val application: Context = synchronized(lock) {
            if (!started) return
            val application = app ?: return
            val mainHandler = handler ?: return
            val activeKeys = HashSet<String>()
            for (controller in controllers) {
                val packageName = controller.packageName ?: continue
                if (packageName == application.packageName ||
                    packageName == "com.android.systemui"
                ) {
                    continue
                }
                val key = keyFor(controller)
                activeKeys += key
                var binding = bindings[key]
                if (binding == null) {
                    val callback = object : MediaController.Callback() {
                        override fun onPlaybackStateChanged(state: PlaybackState?) {
                            publish(controller)
                        }

                        override fun onMetadataChanged(metadata: MediaMetadata?) {
                            publish(controller)
                        }

                        override fun onSessionDestroyed() {
                            removeController(controller)
                        }
                    }
                    binding = Binding(controller, callback)
                    val registered = runCatching {
                        controller.registerCallback(callback, mainHandler)
                    }.isSuccess
                    if (!registered) {
                        bindings.remove(key)
                        continue
                    }
                    bindings[key] = binding
                }
            }
            for (key in bindings.keys.toList()) {
                if (key in activeKeys) continue
                val binding = bindings.remove(key) ?: continue
                runCatching { binding.controller.unregisterCallback(binding.callback) }
                if (WatchLiveWindowQueue.closeExternal(key)) changed = true
                published.remove(key)
            }
            application
        }
        for (controller in controllers) {
            publish(controller)
        }
        if (changed) WatchAutoSyncService.syncNow(application)
    }

    private fun publish(controller: MediaController) {
        val application: Context
        synchronized(lock) {
            if (!started) return
            application = app ?: return
        }
        if (!WatchFeaturePreferences.read(application).optBoolean("coloros_live", false)) {
            close(controller)
            return
        }
        val packageName = controller.packageName ?: return
        if (packageName == application.packageName ||
            packageName == "com.android.systemui"
        ) {
            close(controller)
            return
        }
        val key = keyFor(controller)
        val state = controller.playbackState?.state
        val buffering = state == PlaybackState.STATE_BUFFERING ||
            state == PlaybackState.STATE_CONNECTING
        val playing = state == PlaybackState.STATE_PLAYING || buffering
        val metadata = controller.metadata
        val snapshot = WatchMediaSnapshot(
            packageName = packageName,
            sessionId = sessionId(controller),
            appLabel = appLabel(application, packageName),
            title = mediaText(metadata, MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                .ifEmpty { mediaText(metadata, MediaMetadata.METADATA_KEY_TITLE) },
            subtitle = mediaText(metadata, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                .ifEmpty { mediaText(metadata, MediaMetadata.METADATA_KEY_ARTIST) }
                .ifEmpty { mediaText(metadata, MediaMetadata.METADATA_KEY_ALBUM_ARTIST) }
                .ifEmpty { mediaText(metadata, MediaMetadata.METADATA_KEY_ALBUM) }
                .ifEmpty { mediaText(metadata, MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION) },
            playing = playing,
            buffering = buffering,
        )
        val card = WatchMediaCardPolicy.card(snapshot)
        var changed = false
        synchronized(lock) {
            if (!started) return
            if (card == null) {
                if (WatchLiveWindowQueue.closeExternal(key)) changed = true
                published.remove(key)
            } else {
                if (WatchLiveWindowQueue.upsertExternal(card)) {
                    published += key
                    changed = true
                }
            }
        }
        if (changed) WatchAutoSyncService.syncNow(application)
    }

    private fun close(controller: MediaController) {
        val key = keyFor(controller)
        var changed = false
        synchronized(lock) {
            if (WatchLiveWindowQueue.closeExternal(key)) changed = true
            published.remove(key)
        }
        if (changed) {
            app?.let(WatchAutoSyncService::syncNow)
        }
    }

    private fun removeController(controller: MediaController) {
        val key = keyFor(controller)
        var changed = false
        synchronized(lock) {
            val binding = bindings.remove(key)
            if (binding != null) {
                runCatching { binding.controller.unregisterCallback(binding.callback) }
            }
            if (WatchLiveWindowQueue.closeExternal(key)) changed = true
            published.remove(key)
        }
        if (changed) {
            app?.let(WatchAutoSyncService::syncNow)
        }
    }

    private fun keyFor(controller: MediaController): String =
        "hp-media:${controller.packageName.orEmpty()}:${sessionId(controller)}"

    private fun sessionId(controller: MediaController): String =
        Integer.toHexString(controller.sessionToken.hashCode())

    private fun mediaText(metadata: MediaMetadata?, key: String): String {
        if (metadata == null) return ""
        return runCatching {
            metadata.getText(key)?.toString()?.trim().orEmpty()
                .ifEmpty { metadata.getString(key)?.trim().orEmpty() }
        }.getOrDefault("")
    }

    private fun appLabel(context: Context, packageName: String): String = runCatching {
        val info = context.packageManager.getApplicationInfo(packageName, 0)
        context.packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(packageName)
}
