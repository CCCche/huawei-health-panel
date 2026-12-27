package xyz.orachen.health.panel

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Multi-ROM system call monitor owned by [WatchAutoSyncService].
 *
 * Combines TelephonyCallback (Android 12+), dynamic ACTION_PHONE_STATE_CHANGED broadcast
 * (carries incoming number when READ_CALL_LOG is granted), and system InCallUI notifications
 * from [WatchCallInbox] so incoming calls work reliably across ColorOS, HyperOS/MIUI, OriginOS,
 * One UI, HarmonyOS/EMUI, and AOSP/Pixel even when some optional permissions are declined.
 */
internal class WatchCallMonitor(context: Context) {
    companion object {
        private const val EMPTY_NUMBER_GRACE_MS = 650L

        private val lock = Any()
        private val scheduler: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "watch-call-monitor").apply { isDaemon = true }
            }

        @Volatile
        private var telephonyState: Int = TelephonyManager.CALL_STATE_IDLE

        @Volatile
        private var pendingEmptyRingTask: ScheduledFuture<*>? = null

        @Volatile
        private var ringSentForCurrentCall: Boolean = false

        @Volatile
        private var notificationOnlyCallActive: Boolean = false

        @Volatile
        private var cachedHfpCount: Int? = null

        @Volatile
        private var appContext: Context? = null

        fun isTelephonyRinging(): Boolean = telephonyState == TelephonyManager.CALL_STATE_RINGING

        fun permissionStateJson(context: Context): String {
            val app = context.applicationContext
            val phoneState = hasPermission(app, Manifest.permission.READ_PHONE_STATE)
            val callLog = hasPermission(app, Manifest.permission.READ_CALL_LOG)
            val contacts = hasPermission(app, Manifest.permission.READ_CONTACTS)
            val answerCalls = hasPermission(app, Manifest.permission.ANSWER_PHONE_CALLS)
            val notificationAccess = WatchNotificationListener.isAccessGranted(app)
            return JSONObject()
                .put("read_phone_state", phoneState)
                .put("read_call_log", callLog)
                .put("read_contacts", contacts)
                .put("answer_phone_calls", answerCalls)
                .put("notification_access", notificationAccess)
                .toString()
        }

        fun hasPermission(context: Context, permission: String): Boolean =
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

        fun onSystemCallNotificationIncoming(
            context: Context,
            callerName: String,
            phoneNumber: String,
        ): Boolean {
            val app = context.applicationContext
            appContext = app
            if (!WatchCallInbox.isEnabled(app)) return false
            val resolvedName = callerName.ifBlank {
                if (phoneNumber.isNotBlank()) lookupContactName(app, phoneNumber) else ""
            }
            synchronized(lock) {
                cancelPendingEmptyRingLocked()
                if (telephonyState != TelephonyManager.CALL_STATE_RINGING) {
                    notificationOnlyCallActive = true
                }
                ringSentForCurrentCall = true
            }
            val queued = WatchCallQueue.bridge.onSystemIncoming(
                displayName = resolvedName.ifBlank { phoneNumber.ifBlank { "来电" } },
                phoneNumber = phoneNumber,
                hfpCount = hfpConnectCountForWatch(),
            )
            if (queued) {
                WatchDiagnosticLog.info(
                    app,
                    "call",
                    "system_call_incoming",
                    mapOf(
                        "source" to "notification",
                        "has_name" to resolvedName.isNotBlank(),
                        "has_number" to phoneNumber.isNotBlank(),
                    ),
                )
            }
            return queued
        }

        fun onSystemCallNotificationAnswered(context: Context): Boolean {
            val app = context.applicationContext
            val shouldStop = synchronized(lock) {
                cancelPendingEmptyRingLocked()
                val hadCall = notificationOnlyCallActive || ringSentForCurrentCall
                notificationOnlyCallActive = false
                ringSentForCurrentCall = false
                hadCall
            }
            if (!shouldStop) return false
            val changed = WatchCallQueue.bridge.onSystemEnded(answered = true)
            if (changed) {
                WatchDiagnosticLog.info(app, "call", "system_call_ended", mapOf("source" to "notification_answered"))
            }
            return changed
        }

        fun onSystemCallNotificationRemoved(context: Context): Boolean {
            val app = context.applicationContext
            val shouldStop = synchronized(lock) {
                if (telephonyState == TelephonyManager.CALL_STATE_RINGING) {
                    // Telephony still reports ringing (e.g., ROM switched heads-up to full-screen).
                    return false
                }
                cancelPendingEmptyRingLocked()
                val hadCall = notificationOnlyCallActive || ringSentForCurrentCall
                notificationOnlyCallActive = false
                ringSentForCurrentCall = false
                hadCall
            }
            if (!shouldStop) return false
            val changed = WatchCallQueue.bridge.onSystemEnded(answered = false)
            if (changed) {
                WatchDiagnosticLog.info(app, "call", "system_call_ended", mapOf("source" to "notification_removed"))
            }
            return changed
        }

        fun rejectActiveCall(context: Context): Boolean {
            val app = context.applicationContext
            if (WatchCallQueue.bridge.hasActiveRinging() &&
                WatchCallRejectActions.triggerWechatReject()
            ) {
                WatchDiagnosticLog.info(app, "call", "watch_reject_applied", mapOf("method" to "wechat_action"))
                return true
            }
            if (hasPermission(app, Manifest.permission.ANSWER_PHONE_CALLS)) {
                val telecom = app.getSystemService(TelecomManager::class.java)
                val ended = runCatching {
                    @Suppress("DEPRECATION")
                    telecom?.endCall() == true
                }.getOrDefault(false)
                if (ended) {
                    WatchDiagnosticLog.info(app, "call", "watch_reject_applied", mapOf("method" to "telecom_end_call"))
                    return true
                }
            }
            if (WatchCallRejectActions.triggerSystemReject()) {
                WatchDiagnosticLog.info(app, "call", "watch_reject_applied", mapOf("method" to "notification_action"))
                return true
            }
            WatchDiagnosticLog.warn(app, "call", "watch_reject_unavailable", mapOf("code" to "no_permission_or_action"))
            return false
        }

        private fun handleTelephonyTransition(
            app: Context,
            state: Int,
            incomingNumber: String?,
            source: String,
        ) {
            if (!WatchCallInbox.isEnabled(app)) return
            val cleanNumber = incomingNumber?.trim().orEmpty()
            when (state) {
                TelephonyManager.CALL_STATE_RINGING -> {
                    val previousState = telephonyState
                    telephonyState = TelephonyManager.CALL_STATE_RINGING
                    notificationOnlyCallActive = false
                    if (cleanNumber.isNotEmpty()) {
                        synchronized(lock) {
                            cancelPendingEmptyRingLocked()
                            ringSentForCurrentCall = true
                        }
                        val contactName = lookupContactName(app, cleanNumber)
                        val queued = WatchCallQueue.bridge.onSystemIncoming(
                            displayName = contactName.ifBlank { cleanNumber },
                            phoneNumber = cleanNumber,
                            hfpCount = hfpConnectCountForWatch(),
                        )
                        if (queued) {
                            WatchDiagnosticLog.info(
                                app,
                                "call",
                                "system_call_incoming",
                                mapOf(
                                    "source" to source,
                                    "has_name" to contactName.isNotBlank(),
                                    "has_number" to true,
                                ),
                            )
                            WatchAutoSyncService.syncNow(app)
                        }
                    } else if (previousState != TelephonyManager.CALL_STATE_RINGING) {
                        // On Android 9+, PHONE_STATE fires twice (first with null number, second
                        // with the real number if READ_CALL_LOG is granted), and TelephonyCallback
                        // never carries a number. Wait briefly for the numbered broadcast or
                        // InCallUI notification before falling back to a generic ring alert.
                        synchronized(lock) {
                            if (ringSentForCurrentCall || pendingEmptyRingTask != null) return
                            pendingEmptyRingTask = scheduler.schedule(
                                {
                                    val shouldSend = synchronized(lock) {
                                        pendingEmptyRingTask = null
                                        if (telephonyState != TelephonyManager.CALL_STATE_RINGING ||
                                            ringSentForCurrentCall
                                        ) {
                                            false
                                        } else {
                                            ringSentForCurrentCall = true
                                            true
                                        }
                                    }
                                    if (shouldSend && WatchCallInbox.isEnabled(app)) {
                                        val queued = WatchCallQueue.bridge.onSystemIncoming(
                                            displayName = "来电",
                                            phoneNumber = "",
                                            hfpCount = hfpConnectCountForWatch(),
                                        )
                                        if (queued) {
                                            WatchDiagnosticLog.info(
                                                app,
                                                "call",
                                                "system_call_incoming",
                                                mapOf(
                                                    "source" to "${source}_fallback",
                                                    "has_name" to false,
                                                    "has_number" to false,
                                                ),
                                            )
                                            WatchAutoSyncService.syncNow(app)
                                        }
                                    }
                                },
                                EMPTY_NUMBER_GRACE_MS,
                                TimeUnit.MILLISECONDS,
                            )
                        }
                    }
                }
                TelephonyManager.CALL_STATE_OFFHOOK -> {
                    val wasRinging = synchronized(lock) {
                        val prev = telephonyState == TelephonyManager.CALL_STATE_RINGING ||
                            ringSentForCurrentCall
                        telephonyState = TelephonyManager.CALL_STATE_OFFHOOK
                        notificationOnlyCallActive = false
                        ringSentForCurrentCall = false
                        cancelPendingEmptyRingLocked()
                        prev
                    }
                    WatchCallRejectActions.clearSystem()
                    if (wasRinging && WatchCallQueue.bridge.onSystemEnded(answered = true)) {
                        WatchDiagnosticLog.info(app, "call", "system_call_ended", mapOf("source" to "${source}_offhook"))
                        WatchAutoSyncService.syncNow(app)
                    }
                }
                TelephonyManager.CALL_STATE_IDLE -> {
                    val wasActive = synchronized(lock) {
                        val prev = telephonyState != TelephonyManager.CALL_STATE_IDLE ||
                            ringSentForCurrentCall ||
                            notificationOnlyCallActive
                        telephonyState = TelephonyManager.CALL_STATE_IDLE
                        notificationOnlyCallActive = false
                        ringSentForCurrentCall = false
                        cancelPendingEmptyRingLocked()
                        prev
                    }
                    WatchCallRejectActions.clearSystem()
                    if (wasActive && WatchCallQueue.bridge.onSystemEnded(answered = false)) {
                        WatchDiagnosticLog.info(app, "call", "system_call_ended", mapOf("source" to "${source}_idle"))
                        WatchAutoSyncService.syncNow(app)
                    }
                }
            }
        }

        private fun cancelPendingEmptyRingLocked() {
            pendingEmptyRingTask?.cancel(false)
            pendingEmptyRingTask = null
        }

        private fun hfpConnectCountForWatch(): Int? {
            if (WatchCallPackages.isHuaweiOrHonorRom()) return null
            return cachedHfpCount ?: 1
        }

        private fun lookupContactName(context: Context, number: String): String {
            if (!hasPermission(context, Manifest.permission.READ_CONTACTS)) return ""
            val clean = number.trim()
            if (clean.isEmpty()) return ""
            return runCatching {
                val uri = Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    Uri.encode(clean),
                )
                context.contentResolver.query(
                    uri,
                    arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0)?.trim().orEmpty() else ""
                }.orEmpty()
            }.getOrDefault("")
        }
    }

    private val app = context.applicationContext
    private var receiverRegistered = false
    private var telephonyCallback: TelephonyCallback? = null
    private var headsetProxy: BluetoothProfile? = null

    private val phoneStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
            val rawState = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
            val state = when (rawState) {
                TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
                TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
                TelephonyManager.EXTRA_STATE_IDLE -> TelephonyManager.CALL_STATE_IDLE
                else -> return
            }
            @Suppress("DEPRECATION")
            val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            refreshHfpCount()
            handleTelephonyTransition(app, state, number, source = "broadcast")
        }
    }

    private val headsetListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
            if (profile != BluetoothProfile.HEADSET) return
            headsetProxy = proxy
            refreshHfpCount()
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HEADSET) {
                headsetProxy = null
            }
        }
    }

    fun start() {
        appContext = app
        reload()
    }

    fun reload() {
        val enabled = WatchCallInbox.isEnabled(app)
        if (!enabled) {
            unregisterTelephony()
            closeHeadsetProxy()
            synchronized(lock) {
                cancelPendingEmptyRingLocked()
                telephonyState = TelephonyManager.CALL_STATE_IDLE
                ringSentForCurrentCall = false
                notificationOnlyCallActive = false
            }
            WatchCallRejectActions.clearSystem()
            WatchCallRejectActions.clearWechat()
            WatchCallQueue.bridge.clear()
            return
        }
        registerHeadsetProxy()
        registerTelephony()
    }

    fun stop() {
        unregisterTelephony()
        closeHeadsetProxy()
        synchronized(lock) {
            cancelPendingEmptyRingLocked()
        }
    }

    private fun registerTelephony() {
        if (!receiverRegistered) {
            val filter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    app.registerReceiver(phoneStateReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    app.registerReceiver(phoneStateReceiver, filter)
                }
                receiverRegistered = true
            }
        }
        if (telephonyCallback == null &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            hasPermission(app, Manifest.permission.READ_PHONE_STATE)
        ) {
            val manager = app.getSystemService(TelephonyManager::class.java) ?: return
            val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    refreshHfpCount()
                    handleTelephonyTransition(app, state, incomingNumber = null, source = "callback")
                }
            }
            runCatching {
                manager.registerTelephonyCallback(scheduler, callback)
                telephonyCallback = callback
            }.onFailure { error ->
                WatchDiagnosticLog.warn(
                    app,
                    "call",
                    "telephony_callback_failed",
                    mapOf("error" to (error.javaClass.simpleName)),
                )
            }
        }
    }

    private fun unregisterTelephony() {
        if (receiverRegistered) {
            runCatching { app.unregisterReceiver(phoneStateReceiver) }
            receiverRegistered = false
        }
        val callback = telephonyCallback ?: return
        telephonyCallback = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                app.getSystemService(TelephonyManager::class.java)
                    ?.unregisterTelephonyCallback(callback)
            }
        }
    }

    private fun registerHeadsetProxy() {
        if (headsetProxy != null || WatchCallPackages.isHuaweiOrHonorRom()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !hasPermission(app, Manifest.permission.BLUETOOTH_CONNECT)
        ) {
            return
        }
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        runCatching {
            adapter.getProfileProxy(app, headsetListener, BluetoothProfile.HEADSET)
        }
    }

    private fun refreshHfpCount() {
        if (WatchCallPackages.isHuaweiOrHonorRom()) {
            cachedHfpCount = null
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !hasPermission(app, Manifest.permission.BLUETOOTH_CONNECT)
        ) {
            return
        }
        val proxy = headsetProxy ?: return
        runCatching {
            cachedHfpCount = proxy.connectedDevices.size
        }
    }

    private fun closeHeadsetProxy() {
        val proxy = headsetProxy ?: return
        headsetProxy = null
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        runCatching { adapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy) }
    }
}
