package xyz.orachen.health.panel

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log
import xyz.orachen.health.panel.watch.WatchFields
import xyz.orachen.health.panel.watch.WatchMusicProtocol
import xyz.orachen.health.panel.watch.WatchSession
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal object WatchMusicControlBridge {
    private const val TAG = "WatchMusicBridge"
    private const val PUSH_DEBOUNCE_MS = 350L

    private data class Binding(
        val controller: MediaController,
        val callback: MediaController.Callback,
        var updatedAt: Long = 0L,
    )

    private data class NowPlaying(
        val artist: String,
        val title: String,
        val playState: Int,
        val maxVolume: Int,
        val currentVolume: Int,
    ) {
        fun signature(): String = "$artist|$title|$playState|$maxVolume|$currentVolume"
        fun fields(): WatchFields = WatchMusicProtocol.musicInfoFields(
            artist = artist,
            title = title,
            playState = playState,
            maxVolume = maxVolume,
            currentVolume = currentVolume,
        )
    }

    private val lock = Any()
    private val bindings = LinkedHashMap<String, Binding>()
    private val pushExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "watch-music-push").apply { isDaemon = true }
    }

    private var app: Context? = null
    private var manager: MediaSessionManager? = null
    private var handler: Handler? = null
    private var activeListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private var started = false
    private var activeWatchSession: WatchSession? = null
    private var pendingPush: ScheduledFuture<*>? = null
    private var lastSignature: String? = null

    fun refresh(context: Context) {
        val application = context.applicationContext
        if (WatchFeaturePreferences.read(application).optBoolean("music_control", false)) {
            start(application)
        } else {
            stopMonitor()
        }
    }

    fun onFeatureChanged(context: Context, enabled: Boolean) {
        if (enabled) start(context.applicationContext) else stopMonitor()
    }

    fun attachSession(context: Context, session: WatchSession) {
        val application = context.applicationContext
        synchronized(lock) {
            activeWatchSession = session
            lastSignature = null
        }
        start(application)
        schedulePush(250L, force = true)
    }

    fun pushNowForWatch() {
        synchronized(lock) {
            lastSignature = null
        }
        schedulePush(80L, force = true)
    }

    fun detachSession(session: WatchSession) {
        synchronized(lock) {
            if (activeWatchSession === session) {
                activeWatchSession = null
                pendingPush?.cancel(false)
                pendingPush = null
                lastSignature = null
            }
        }
    }

    fun handleControl(context: Context, action: WatchMusicProtocol.ControlAction) {
        val application = context.applicationContext
        when (action.button) {
            WatchMusicProtocol.Button.VOLUME_UP -> {
                adjustVolume(application, AudioManager.ADJUST_RAISE)
                schedulePush(350L, force = true)
                return
            }
            WatchMusicProtocol.Button.VOLUME_DOWN -> {
                adjustVolume(application, AudioManager.ADJUST_LOWER)
                schedulePush(350L, force = true)
                return
            }
            else -> Unit
        }
        val handled = executeTransport(application, action)
        if (!handled) {
            rootKeyFallback(action)
        }
        schedulePush(500L, force = true)
    }

    private fun executeTransport(application: Context, action: WatchMusicProtocol.ControlAction): Boolean {
        val controllers = synchronized(lock) {
            bindings.values.map { it.controller }
        }.ifEmpty {
            queryControllers(application)
        }
        if (controllers.isEmpty()) return false
        val target = pickController(controllers, action.button) ?: return false
        return runCatching {
            val transport = target.transportControls
            when (action.button) {
                WatchMusicProtocol.Button.PLAY -> transport.play()
                WatchMusicProtocol.Button.PAUSE -> transport.pause()
                WatchMusicProtocol.Button.PREVIOUS -> transport.skipToPrevious()
                WatchMusicProtocol.Button.NEXT -> transport.skipToNext()
                else -> return false
            }
            Log.i(TAG, "transport ${action.button} sent to ${target.packageName}")
            true
        }.onFailure {
            Log.w(TAG, "transport control failed", it)
        }.getOrDefault(false)
    }

    private fun pickController(
        controllers: List<MediaController>,
        button: WatchMusicProtocol.Button?,
    ): MediaController? {
        val usable = controllers.filter {
            it.packageName != "com.android.systemui"
        }
        if (usable.isEmpty()) return null
        val playing = usable.firstOrNull { controller ->
            val state = controller.playbackState?.state
            state == PlaybackState.STATE_PLAYING ||
                state == PlaybackState.STATE_BUFFERING ||
                state == PlaybackState.STATE_CONNECTING
        }
        return when (button) {
            WatchMusicProtocol.Button.PAUSE,
            WatchMusicProtocol.Button.NEXT,
            WatchMusicProtocol.Button.PREVIOUS -> playing ?: usable.firstOrNull()
            WatchMusicProtocol.Button.PLAY ->
                playing ?: usable.firstOrNull {
                    it.playbackState?.state == PlaybackState.STATE_PAUSED
                } ?: usable.firstOrNull()
            else -> playing ?: usable.firstOrNull()
        }
    }

    private fun rootKeyFallback(action: WatchMusicProtocol.ControlAction) {
        val keyCode = when (action.button) {
            WatchMusicProtocol.Button.PLAY -> 126
            WatchMusicProtocol.Button.PAUSE -> 127
            WatchMusicProtocol.Button.PREVIOUS -> 88
            WatchMusicProtocol.Button.NEXT -> 87
            else -> return
        }
        runCatching {
            val process = ProcessBuilder("su", "-M", "-c", "input keyevent $keyCode")
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(2, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            process.inputStream.close()
            Log.i(TAG, "root keyevent $keyCode finished=$finished")
        }.onFailure {
            Log.w(TAG, "root keyevent fallback failed", it)
        }
    }

    private fun adjustVolume(application: Context, direction: Int) {
        runCatching {
            val audio = application.getSystemService(AudioManager::class.java) ?: return
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
        }
    }

    private fun start(application: Context) {
        if (!WatchFeaturePreferences.read(application).optBoolean("music_control", false)) return
        if (!WatchNotificationListener.isAccessGranted(application)) {
            Log.d(TAG, "music control waiting for notification-listener access")
            return
        }
        synchronized(lock) {
            if (started) return
            val sessionManager = application.getSystemService(MediaSessionManager::class.java) ?: return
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
            requestReconcileLocked()
        }
    }

    private fun stopMonitor() {
        synchronized(lock) {
            pendingPush?.cancel(false)
            pendingPush = null
            lastSignature = null
            detachLocked()
        }
    }

    private fun detachLocked() {
        val sessionManager = manager
        val listener = activeListener
        if (sessionManager != null && listener != null) {
            runCatching { sessionManager.removeOnActiveSessionsChangedListener(listener) }
        }
        for (binding in bindings.values) {
            runCatching { binding.controller.unregisterCallback(binding.callback) }
        }
        bindings.clear()
        activeListener = null
        manager = null
        handler = null
        app = null
        started = false
    }

    private fun requestReconcileLocked() {
        val application = app ?: return
        val sessionManager = manager ?: return
        val mainHandler = handler ?: return
        val component = ComponentName(application, WatchNotificationListener::class.java)
        mainHandler.post {
            val controllers = runCatching { sessionManager.getActiveSessions(component) }
                .getOrElse {
                    Log.w(TAG, "active media session query failed", it)
                    null
                } ?: return@post
            reconcile(controllers)
        }
    }

    private fun queryControllers(application: Context): List<MediaController> {
        val sessionManager = application.getSystemService(MediaSessionManager::class.java)
            ?: return emptyList()
        return runCatching {
            sessionManager.getActiveSessions(
                ComponentName(application, WatchNotificationListener::class.java),
            ).orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun reconcile(controllers: List<MediaController>) {
        synchronized(lock) {
            if (!started) return
            val application = app ?: return
            val mainHandler = handler ?: return
            val activeKeys = HashSet<String>()
            for (controller in controllers) {
                val packageName = controller.packageName ?: continue
                if (packageName == application.packageName || packageName == "com.android.systemui") {
                    continue
                }
                val key = keyFor(controller)
                activeKeys += key
                var binding = bindings[key]
                if (binding == null) {
                    val callback = object : MediaController.Callback() {
                        override fun onPlaybackStateChanged(state: PlaybackState?) {
                            onSessionUpdated(key)
                        }

                        override fun onMetadataChanged(metadata: MediaMetadata?) {
                            onSessionUpdated(key)
                        }

                        override fun onSessionDestroyed() {
                            schedulePush(200L)
                        }
                    }
                    binding = Binding(controller, callback)
                    if (!runCatching { controller.registerCallback(callback, mainHandler) }.isSuccess) {
                        continue
                    }
                    binding.updatedAt = System.currentTimeMillis()
                    bindings[key] = binding
                }
            }
            for (key in bindings.keys.toList()) {
                if (key !in activeKeys) {
                    val binding = bindings.remove(key)
                    if (binding != null) {
                        runCatching { binding.controller.unregisterCallback(binding.callback) }
                    }
                }
            }
        }
        schedulePush(PUSH_DEBOUNCE_MS)
    }

    private fun onSessionUpdated(key: String) {
        synchronized(lock) {
            if (!started) return
            bindings[key]?.updatedAt = System.currentTimeMillis()
        }
        schedulePush(PUSH_DEBOUNCE_MS)
    }

    private fun schedulePush(delayMs: Long, force: Boolean = false) {
        synchronized(lock) {
            if (activeWatchSession == null) return
            if (force) lastSignature = null
            pendingPush?.cancel(false)
            pendingPush = pushExecutor.schedule({ pushNow() }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun pushNow() {
        val (session, snapshot) = synchronized(lock) {
            val current = activeWatchSession ?: return
            current to snapshotLocked()
        }
        val fields = (snapshot ?: NowPlaying("", "", PlaybackState.STATE_NONE, 0, 0)).fields()
        val signature = snapshot?.signature() ?: "empty"
        synchronized(lock) {
            if (activeWatchSession !== session || lastSignature == signature) return
            lastSignature = signature
        }
        runCatching {
            session.write(WatchMusicProtocol.SERVICE, WatchMusicProtocol.COMMAND_INFO, fields)
        }.onFailure {
            Log.w(TAG, "MusicInfo push failed", it)
        }
    }

    private fun snapshotLocked(): NowPlaying? {
        val application = app ?: return null
        val controllers = bindings.values.toList()
            .sortedByDescending { it.updatedAt }
            .map { it.controller }
        val target = pickController(controllers, WatchMusicProtocol.Button.NEXT)
        val metadata = target?.metadata
        val audio = application.getSystemService(AudioManager::class.java)
        val maxVolume = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
        val currentVolume = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        if (target == null || metadata == null) {
            return NowPlaying("", "", PlaybackState.STATE_NONE, maxVolume, currentVolume)
        }
        val artist = firstNonBlank(
            metadata.getString(MediaMetadata.METADATA_KEY_ARTIST),
            metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
            metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
        )
        val title = firstNonBlank(
            metadata.getString(MediaMetadata.METADATA_KEY_TITLE),
            metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
        )
        return NowPlaying(
            artist = artist,
            title = title,
            playState = target.playbackState?.state ?: PlaybackState.STATE_NONE,
            maxVolume = maxVolume,
            currentVolume = currentVolume,
        )
    }

    private fun firstNonBlank(vararg values: String?): String =
        values.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()

    private fun keyFor(controller: MediaController): String =
        "${controller.packageName}:${controller.sessionToken.hashCode()}"
}
