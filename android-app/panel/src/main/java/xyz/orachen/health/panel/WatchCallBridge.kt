package xyz.orachen.health.panel

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import xyz.orachen.health.panel.watch.WatchCallAction
import xyz.orachen.health.panel.watch.WatchCallProtocol
import xyz.orachen.health.panel.watch.WatchCallTransport
import xyz.orachen.health.panel.watch.WatchCrypto
import java.util.Locale

internal enum class WatchCallNoticeKind {
    INCOMING,
    ONGOING,
    IGNORE,
}

/**
 * Cross-ROM package and notification classification for system phone calls and WeChat VoIP calls.
 */
internal object WatchCallPackages {
    const val WECHAT_PACKAGE = "com.tencent.mm"

    // Covers AOSP, Pixel, ColorOS/OxygenOS/Realme UI, HyperOS/MIUI, OriginOS/FuntouchOS,
    // One UI, HarmonyOS/EMUI/MagicOS, Flyme, ASUS, Nubia, and HTC dialer/InCallUI stacks.
    internal val SYSTEM_CALL_PACKAGES = setOf(
        "com.android.incallui",
        "com.android.dialer",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.contacts",
        "com.google.android.dialer",
        "com.samsung.android.incallui",
        "com.samsung.android.dialer",
        "com.samsung.android.contacts",
        "com.oplus.dialer",
        "com.oneplus.dialer",
        "com.miui.incallui",
        "com.miui.voip",
        "com.vivo.dialer",
        "com.vivo.incallui",
        "com.huawei.contacts",
        "com.hihonor.contacts",
        "com.asus.asusincallui",
        "com.meizu.dialer",
        "cn.nubia.contacts",
        "com.qiku.android.contacts",
        "com.htc.contacts",
    )

    private val rejectKeywords = listOf(
        "挂断", "拒绝", "拒接", "忽略", "结束",
        "decline", "reject", "hang up", "hangup", "end call", "dismiss",
    )
    private val answerKeywords = listOf(
        "接听", "接受", "应答", "语音接听", "视频接听",
        "answer", "accept",
    )
    private val wechatOngoingKeywords = listOf(
        "正在语音通话", "正在视频通话", "通话中", "轻触以返回", "点击返回",
        "点击恢复", "悬浮窗", "ongoing call", "in call", "tap to return",
    )
    private val wechatIncomingKeywords = listOf(
        "邀请你", "语音通话", "视频通话", "来电", "呼叫",
        "voice call", "video call", "incoming", "calling",
    )
    private val genericPlaceholderTitles = setOf(
        "来电", "通话", "电话", "正在通话", "来电中", "微信", "wechat",
        "incoming call", "call", "phone", "ongoing call",
    )

    fun isSystemCallPackage(packageName: String, defaultDialerPackage: String? = null): Boolean {
        if (packageName.isBlank()) return false
        if (packageName in SYSTEM_CALL_PACKAGES) return true
        if (!defaultDialerPackage.isNullOrBlank() && packageName == defaultDialerPackage) {
            return true
        }
        val lower = packageName.lowercase(Locale.ROOT)
        return lower.endsWith(".incallui") || lower.contains("incallui")
    }

    fun isMissedCallNotification(
        packageName: String,
        tag: String?,
        channelId: String?,
        defaultDialerPackage: String? = null,
    ): Boolean {
        if (!isSystemCallPackage(packageName, defaultDialerPackage)) return false
        val upperTag = tag.orEmpty().uppercase(Locale.ENGLISH)
        val upperChannel = channelId.orEmpty().uppercase(Locale.ENGLISH)
        return upperTag.contains("MISSEDCALL") ||
            upperTag.contains("MISSED_CALL") ||
            upperChannel.contains("MISSEDCALL") ||
            upperChannel.contains("MISSED_CALL") ||
            upperChannel.contains("PHONE_MISS")
    }

    fun classifySystemCallNotification(
        category: String?,
        callStyleType: Int?,
        actionLabels: List<String>,
        telephonyRinging: Boolean,
    ): WatchCallNoticeKind {
        if (callStyleType != null) {
            return when (callStyleType) {
                Notification.CallStyle.CALL_TYPE_INCOMING,
                Notification.CallStyle.CALL_TYPE_SCREENING,
                -> WatchCallNoticeKind.INCOMING
                Notification.CallStyle.CALL_TYPE_ONGOING -> WatchCallNoticeKind.ONGOING
                else -> WatchCallNoticeKind.IGNORE
            }
        }
        if (category != Notification.CATEGORY_CALL) return WatchCallNoticeKind.IGNORE
        val hasAnswer = actionLabels.any(::isAnswerActionLabel)
        val hasReject = actionLabels.any(::isRejectActionLabel)
        if (hasAnswer && hasReject) return WatchCallNoticeKind.INCOMING
        if (hasReject && !hasAnswer && actionLabels.size == 1) {
            return if (telephonyRinging) WatchCallNoticeKind.INCOMING else WatchCallNoticeKind.ONGOING
        }
        return if (telephonyRinging) WatchCallNoticeKind.INCOMING else WatchCallNoticeKind.IGNORE
    }

    fun classifyWechatNotification(
        category: String?,
        channelId: String?,
        ongoing: Boolean,
        flags: Int,
        callStyleType: Int?,
        actionLabels: List<String>,
        title: String,
        body: String,
    ): WatchCallNoticeKind {
        val isCallCategory = category == Notification.CATEGORY_CALL
        val isVoipChannel = channelId.orEmpty().lowercase(Locale.ROOT).contains("voip")
        if (!isCallCategory && !isVoipChannel) return WatchCallNoticeKind.IGNORE

        val combined = "${title.lowercase(Locale.ROOT)} ${body.lowercase(Locale.ROOT)}"
        if (callStyleType == Notification.CallStyle.CALL_TYPE_ONGOING) {
            return WatchCallNoticeKind.ONGOING
        }
        if (wechatOngoingKeywords.any(combined::contains)) {
            return WatchCallNoticeKind.ONGOING
        }
        val hasAnswer = actionLabels.any(::isAnswerActionLabel)
        val hasReject = actionLabels.any(::isRejectActionLabel)
        if (callStyleType == Notification.CallStyle.CALL_TYPE_INCOMING ||
            callStyleType == Notification.CallStyle.CALL_TYPE_SCREENING
        ) {
            return WatchCallNoticeKind.INCOMING
        }
        if (hasAnswer && hasReject) return WatchCallNoticeKind.INCOMING
        if (hasReject && !hasAnswer && actionLabels.size == 1) {
            return WatchCallNoticeKind.ONGOING
        }
        val isActiveBanner = ongoing ||
            flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE) != 0
        if (isCallCategory && (isActiveBanner || wechatIncomingKeywords.any(combined::contains))) {
            return WatchCallNoticeKind.INCOMING
        }
        if (isVoipChannel && isActiveBanner && wechatIncomingKeywords.any(combined::contains)) {
            return WatchCallNoticeKind.INCOMING
        }
        return WatchCallNoticeKind.IGNORE
    }

    fun isRejectActionLabel(label: String): Boolean {
        val text = label.trim().lowercase(Locale.ROOT)
        return text.isNotEmpty() && rejectKeywords.any(text::contains)
    }

    fun isAnswerActionLabel(label: String): Boolean {
        val text = label.trim().lowercase(Locale.ROOT)
        return text.isNotEmpty() && answerKeywords.any(text::contains)
    }

    fun isMeaningfulCallerName(value: String): Boolean {
        val clean = value.trim()
        if (clean.isEmpty()) return false
        return clean.lowercase(Locale.ROOT) !in genericPlaceholderTitles
    }

    fun looksLikePhoneNumber(value: String): Boolean {
        val clean = value.trim()
        if (clean.length < 3 || clean.length > 32) return false
        var digits = 0
        for (ch in clean) {
            when {
                ch.isDigit() -> digits++
                ch in setOf('+', '-', ' ', '(', ')', '.') -> Unit
                else -> return false
            }
        }
        return digits >= 3
    }

    fun isHuaweiOrHonorRom(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
    ): Boolean {
        val m = manufacturer.lowercase(Locale.ROOT)
        val b = brand.lowercase(Locale.ROOT)
        return m.contains("huawei") || b.contains("huawei") ||
            m.contains("honor") || b.contains("honor")
    }
}

internal enum class WatchCallDispatchStatus(val code: String) {
    NO_WORK("no_work"),
    RINGING_SENT("ringing_sent"),
    STOPPED("stopped"),
    SKIPPED_UNSUPPORTED("skipped_unsupported"),
}

internal data class WatchCallDispatch(
    val status: WatchCallDispatchStatus = WatchCallDispatchStatus.NO_WORK,
    val message: String = "",
)

/**
 * Pure, testable call queue and state machine for both system calls and WeChat VoIP calls.
 *
 * Unlike ordinary notifications, call alerts are strictly real-time: a call that ended before
 * connecting to the watch is dropped without vibrating, while an active ringing call stays on
 * the open RFCOMM session so phone hang-ups stop watch vibration immediately and watch-side
 * rejects can end the phone call.
 */
internal class WatchCallBridge(
    private val elapsedNow: () -> Long = { SystemClock.elapsedRealtime() },
    private val random: (Int) -> ByteArray = WatchCrypto.random,
) {
    internal data class SystemPending(
        val displayName: String,
        val phoneNumber: String,
        val hfpCount: Int?,
        val updatedAtMs: Long,
    )

    internal data class SystemActive(
        val displayName: String,
        val phoneNumber: String,
        val sentAtMs: Long,
    )

    internal data class WechatPending(
        val key: String,
        val packageName: String,
        val channel: String,
        val id: Int,
        val postedMs: Long,
        val whenMs: Long,
        val title: String,
        val body: String,
    )

    internal data class WechatActive(
        val key: String,
        val wireKey: String,
        val packageName: String,
        val channel: String,
        val id: Int,
        val usedNativeWechatType: Boolean,
        val sentAtMs: Long,
    )

    private var pendingSystem: SystemPending? = null
    private var activeSystem: SystemActive? = null
    private var pendingSystemStopAnswered: Boolean? = null

    private var pendingWechat: WechatPending? = null
    private var activeWechat: WechatActive? = null
    private var closingWechat: WechatActive? = null

    private var nextSerial = (random(1)[0].toInt() and 0xff).coerceAtLeast(1)

    @Synchronized
    fun onSystemIncoming(
        displayName: String,
        phoneNumber: String,
        hfpCount: Int?,
    ): Boolean {
        val cleanName = displayName.trim()
        val cleanNumber = phoneNumber.trim()
        val existingActive = activeSystem
        if (existingActive != null) {
            val activeWasGeneric = !WatchCallPackages.isMeaningfulCallerName(existingActive.displayName) &&
                existingActive.phoneNumber.isEmpty()
            val hasBetterInfo = (WatchCallPackages.isMeaningfulCallerName(cleanName) &&
                cleanName != existingActive.displayName) ||
                (cleanNumber.isNotEmpty() && existingActive.phoneNumber.isEmpty())
            if (!activeWasGeneric || !hasBetterInfo) return false
        }
        val existingPending = pendingSystem
        if (existingPending != null &&
            existingPending.displayName == cleanName &&
            existingPending.phoneNumber == cleanNumber
        ) {
            return false
        }
        pendingSystemStopAnswered = null
        pendingSystem = SystemPending(
            displayName = cleanName,
            phoneNumber = cleanNumber,
            hfpCount = hfpCount,
            updatedAtMs = elapsedNow(),
        )
        return true
    }

    @Synchronized
    fun onSystemEnded(answered: Boolean): Boolean {
        var changed = false
        if (pendingSystem != null) {
            pendingSystem = null
            changed = true
        }
        if (activeSystem != null) {
            pendingSystemStopAnswered = answered
            changed = true
        }
        return changed
    }

    @Synchronized
    fun onWechatIncoming(
        key: String,
        packageName: String,
        channel: String,
        id: Int,
        postedMs: Long,
        whenMs: Long,
        title: String,
        body: String,
    ): Boolean {
        if (key.isBlank()) return false
        val current = activeWechat
        if (current != null && current.key == key) {
            return false
        }
        val waiting = pendingWechat
        if (waiting != null && waiting.key == key && waiting.title == title && waiting.body == body) {
            return false
        }
        closingWechat = null
        pendingWechat = WechatPending(
            key = key,
            packageName = packageName,
            channel = channel,
            id = id,
            postedMs = postedMs,
            whenMs = whenMs,
            title = title,
            body = body,
        )
        return true
    }

    @Synchronized
    fun onWechatEnded(key: String? = null): Boolean {
        var changed = false
        val waiting = pendingWechat
        if (waiting != null && (key == null || waiting.key == key)) {
            pendingWechat = null
            changed = true
        }
        val active = activeWechat
        if (active != null && (key == null || active.key == key)) {
            activeWechat = null
            closingWechat = active
            changed = true
        }
        return changed
    }

    @Synchronized
    fun hasSendWork(): Boolean =
        pendingSystem != null ||
            pendingSystemStopAnswered != null ||
            pendingWechat != null ||
            closingWechat != null

    @Synchronized
    fun hasActiveRinging(): Boolean = activeSystem != null || activeWechat != null

    @Synchronized
    fun hasWork(): Boolean = hasSendWork() || hasActiveRinging()

    @Synchronized
    fun clear() {
        pendingSystem = null
        activeSystem = null
        pendingSystemStopAnswered = null
        pendingWechat = null
        activeWechat = null
        closingWechat = null
    }

    @Synchronized
    fun deliver(transport: WatchCallTransport): WatchCallDispatch {
        if (!hasSendWork()) return WatchCallDispatch()
        if (!transport.enableCallChannel()) {
            clear()
            return WatchCallDispatch(
                WatchCallDispatchStatus.SKIPPED_UNSUPPORTED,
                "设备未开放通知与来电通道，本次未发送",
            )
        }
        var status = WatchCallDispatchStatus.NO_WORK
        val messages = ArrayList<String>(2)

        val stopAnswered = pendingSystemStopAnswered
        if (stopAnswered != null) {
            nextSerial = nextSerial % 255 + 1
            transport.writeCallPacket(
                WatchCallProtocol.NOTIFICATION_SERVICE,
                WatchCallProtocol.NOTIFICATION_POST,
                WatchCallProtocol.encodeSystemStop(
                    serial = nextSerial,
                    answered = stopAnswered,
                    supportsSplitAnswer = transport.supportsSplitCallAnswer(),
                ),
            )
            pendingSystemStopAnswered = null
            activeSystem = null
            status = WatchCallDispatchStatus.STOPPED
            messages += if (stopAnswered) "手机已接听，手表来电提醒已同步停止" else "手机已挂断，手表来电提醒已停止"
        }

        val closeWechat = closingWechat
        if (closeWechat != null) {
            if (closeWechat.usedNativeWechatType) {
                transport.writeCallPacket(
                    WatchCallProtocol.NOTIFICATION_SERVICE,
                    WatchCallProtocol.NOTIFICATION_DELETE,
                    WatchCallProtocol.encodeWechatDeletion(
                        wireKey = closeWechat.wireKey,
                        packageName = closeWechat.packageName,
                        channel = closeWechat.channel,
                        id = closeWechat.id,
                    ),
                )
            } else {
                nextSerial = nextSerial % 255 + 1
                transport.writeCallPacket(
                    WatchCallProtocol.NOTIFICATION_SERVICE,
                    WatchCallProtocol.NOTIFICATION_POST,
                    WatchCallProtocol.encodeSystemStop(
                        serial = nextSerial,
                        answered = false,
                        supportsSplitAnswer = false,
                    ),
                )
            }
            closingWechat = null
            status = WatchCallDispatchStatus.STOPPED
            messages += "微信通话提醒已从手表撤回"
        }

        val nextSystem = pendingSystem
        if (nextSystem != null) {
            nextSerial = nextSerial % 255 + 1
            transport.writeCallPacket(
                WatchCallProtocol.NOTIFICATION_SERVICE,
                WatchCallProtocol.NOTIFICATION_POST,
                WatchCallProtocol.encodeSystemIncoming(
                    serial = nextSerial,
                    displayName = nextSystem.displayName,
                    phoneNumber = nextSystem.phoneNumber,
                    includeIncomingNumber = transport.supportsIncomingNumber(),
                    incomingNumberMaxBytes = transport.incomingNumberMaxBytes(),
                    hfpConnectedCount = if (transport.supportsHfpConnectCount()) {
                        nextSystem.hfpCount
                    } else {
                        null
                    },
                ),
            )
            activeSystem = SystemActive(
                displayName = nextSystem.displayName,
                phoneNumber = nextSystem.phoneNumber,
                sentAtMs = elapsedNow(),
            )
            pendingSystem = null
            status = WatchCallDispatchStatus.RINGING_SENT
            messages += "系统来电已同步到手表"
        }

        val nextWechat = pendingWechat
        if (nextWechat != null) {
            nextSerial = nextSerial % 255 + 1
            val useNative = transport.supportsWechatCallPush()
            val wireKey = "hp-call-" + WatchCrypto.hex(random(10))
            if (useNative) {
                transport.writeCallPacket(
                    WatchCallProtocol.NOTIFICATION_SERVICE,
                    WatchCallProtocol.NOTIFICATION_POST,
                    WatchCallProtocol.encodeWechatIncoming(
                        wireKey = wireKey,
                        serial = nextSerial,
                        packageName = nextWechat.packageName,
                        channel = nextWechat.channel,
                        id = nextWechat.id,
                        postedMs = nextWechat.postedMs,
                        whenMs = nextWechat.whenMs,
                        title = nextWechat.title,
                        body = nextWechat.body,
                    ),
                )
            } else {
                val label = buildString {
                    append("微信通话")
                    if (nextWechat.title.isNotBlank()) {
                        append(" · ")
                        append(nextWechat.title)
                    }
                }
                transport.writeCallPacket(
                    WatchCallProtocol.NOTIFICATION_SERVICE,
                    WatchCallProtocol.NOTIFICATION_POST,
                    WatchCallProtocol.encodeSystemIncoming(
                        serial = nextSerial,
                        displayName = label,
                        phoneNumber = "",
                        includeIncomingNumber = false,
                        hfpConnectedCount = null,
                    ),
                )
            }
            activeWechat = WechatActive(
                key = nextWechat.key,
                wireKey = wireKey,
                packageName = nextWechat.packageName,
                channel = nextWechat.channel,
                id = nextWechat.id,
                usedNativeWechatType = useNative,
                sentAtMs = elapsedNow(),
            )
            pendingWechat = null
            status = WatchCallDispatchStatus.RINGING_SENT
            messages += "微信通话已同步到手表"
        }

        return WatchCallDispatch(status, messages.joinToString("；"))
    }

    /**
     * Holds the authenticated RFCOMM link briefly while a call is ringing so that:
     * 1) phone-side answer/hang-up stops watch ringing immediately on the existing socket;
     * 2) watch-side reject (service 4 / command 1) triggers phone hang-up immediately.
     */
    fun waitWhileRinging(
        transport: WatchCallTransport,
        onRejectRequested: () -> Boolean,
        onDispatch: (WatchCallDispatch) -> Unit = {},
        waitTimeoutMs: Long = 75_000L,
        onHeartbeat: () -> Unit = {},
    ): String? {
        val deadline = System.nanoTime() + waitTimeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (System.nanoTime() < deadline) {
            onHeartbeat()
            if (hasSendWork()) {
                onDispatch(deliver(transport))
            }
            if (!hasActiveRinging()) return null
            val action = transport.receiveCallAction(250) ?: continue
            if (action == WatchCallAction.REJECT) {
                val ended = runCatching { onRejectRequested() }.getOrDefault(false)
                if (ended) {
                    onSystemEnded(answered = false)
                    onWechatEnded()
                    if (hasSendWork()) onDispatch(deliver(transport))
                    return "手表已拒接来电"
                }
                return "收到手表拒接指令，但手机端缺少挂断权限"
            }
        }
        if (hasSendWork()) {
            onDispatch(deliver(transport))
        }
        return null
    }
}

internal object WatchCallQueue {
    val bridge = WatchCallBridge()
}

internal object WatchCallRejectActions {
    private var systemRejectIntent: PendingIntent? = null
    private var systemRejectKey: String? = null
    private var wechatRejectIntent: PendingIntent? = null
    private var wechatRejectKey: String? = null

    @Synchronized
    fun registerSystem(key: String, actions: Array<Notification.Action>?) {
        val intent = findRejectIntent(actions)
        if (intent != null) {
            systemRejectKey = key
            systemRejectIntent = intent
        }
    }

    @Synchronized
    fun clearSystem(key: String? = null) {
        if (key == null || systemRejectKey == key) {
            systemRejectKey = null
            systemRejectIntent = null
        }
    }

    @Synchronized
    fun registerWechat(key: String, actions: Array<Notification.Action>?) {
        val intent = findRejectIntent(actions)
        if (intent != null) {
            wechatRejectKey = key
            wechatRejectIntent = intent
        }
    }

    @Synchronized
    fun clearWechat(key: String? = null) {
        if (key == null || wechatRejectKey == key) {
            wechatRejectKey = null
            wechatRejectIntent = null
        }
    }

    fun triggerSystemReject(): Boolean {
        val target = synchronized(this) { systemRejectIntent } ?: return false
        return runCatching {
            target.send()
            true
        }.getOrDefault(false)
    }

    fun triggerWechatReject(): Boolean {
        val target = synchronized(this) { wechatRejectIntent } ?: return false
        return runCatching {
            target.send()
            true
        }.getOrDefault(false)
    }

    private fun findRejectIntent(actions: Array<Notification.Action>?): PendingIntent? {
        if (actions.isNullOrEmpty()) return null
        for (action in actions) {
            val label = action?.title?.toString().orEmpty()
            if (WatchCallPackages.isRejectActionLabel(label) && action.actionIntent != null) {
                return action.actionIntent
            }
        }
        return null
    }
}

internal object WatchCallInbox {
    private const val ACTIVE_SYSTEM_KEY_NONE = ""

    @Volatile
    private var activeSystemNotificationKey: String = ACTIVE_SYSTEM_KEY_NONE

    @Volatile
    private var activeWechatNotificationKey: String = ACTIVE_SYSTEM_KEY_NONE

    fun isEnabled(context: Context): Boolean =
        WatchFeaturePreferences.read(context.applicationContext)
            .optBoolean("call_bridge", false)

    /**
     * Returns true if this notification belongs to the call bridge and must NOT be passed through
     * to the ordinary notification mirror (preventing duplicate alerts or missed call drops).
     */
    fun onPosted(context: Context, sbn: StatusBarNotification): Boolean {
        val app = context.applicationContext
        val notification = sbn.notification ?: return false
        val packageName = sbn.packageName.orEmpty()
        val defaultDialer = defaultDialerPackage(app)

        if (packageName == WatchCallPackages.WECHAT_PACKAGE) {
            return handleWechatPosted(app, sbn, notification)
        }
        if (WatchCallPackages.isSystemCallPackage(packageName, defaultDialer)) {
            if (WatchCallPackages.isMissedCallNotification(
                    packageName,
                    sbn.tag,
                    notification.channelId,
                    defaultDialer,
                )
            ) {
                // Missed call alerts can be mirrored as regular notifications when enabled.
                return false
            }
            return handleSystemCallPosted(app, sbn, notification)
        }
        return false
    }

    fun onRemoved(context: Context, sbn: StatusBarNotification): Boolean {
        val app = context.applicationContext
        val packageName = sbn.packageName.orEmpty()
        val key = sbn.key.orEmpty()

        if (packageName == WatchCallPackages.WECHAT_PACKAGE) {
            val wasActive = key.isNotEmpty() && key == activeWechatNotificationKey
            val isCallLike = sbn.notification?.category == Notification.CATEGORY_CALL ||
                sbn.notification?.channelId.orEmpty().lowercase(Locale.ROOT).contains("voip")
            if (wasActive || isCallLike) {
                if (wasActive) activeWechatNotificationKey = ACTIVE_SYSTEM_KEY_NONE
                WatchCallRejectActions.clearWechat(key)
                if (WatchCallQueue.bridge.onWechatEnded(key)) {
                    WatchDiagnosticLog.info(app, "call", "wechat_call_ended", mapOf("source" to "notification_removed"))
                    WatchAutoSyncService.syncNow(app)
                }
                return true
            }
            return false
        }

        val defaultDialer = defaultDialerPackage(app)
        if (WatchCallPackages.isSystemCallPackage(packageName, defaultDialer)) {
            val wasActive = key.isNotEmpty() && key == activeSystemNotificationKey
            if (wasActive) {
                activeSystemNotificationKey = ACTIVE_SYSTEM_KEY_NONE
                WatchCallRejectActions.clearSystem(key)
                if (WatchCallMonitor.onSystemCallNotificationRemoved(app)) {
                    WatchAutoSyncService.syncNow(app)
                }
                return true
            }
        }
        return false
    }

    private fun handleWechatPosted(
        app: Context,
        sbn: StatusBarNotification,
        notification: Notification,
    ): Boolean {
        val extras = notification.extras
        val title = extractCallerText(extras, Notification.EXTRA_TITLE)
        val body = extractText(extras, Notification.EXTRA_BIG_TEXT)
            .ifBlank { extractText(extras, Notification.EXTRA_TEXT) }
        val actionLabels = notification.actions?.mapNotNull { it?.title?.toString() }.orEmpty()
        val callStyleType = callStyleType(extras)
        val kind = WatchCallPackages.classifyWechatNotification(
            category = notification.category,
            channelId = notification.channelId,
            ongoing = sbn.isOngoing,
            flags = notification.flags,
            callStyleType = callStyleType,
            actionLabels = actionLabels,
            title = title,
            body = body,
        )
        if (kind == WatchCallNoticeKind.IGNORE) return false
        if (!isEnabled(app)) return true

        val key = sbn.key.orEmpty()
        if (kind == WatchCallNoticeKind.ONGOING) {
            if (activeWechatNotificationKey == key || activeWechatNotificationKey.isNotEmpty()) {
                val previousKey = activeWechatNotificationKey
                activeWechatNotificationKey = ACTIVE_SYSTEM_KEY_NONE
                WatchCallRejectActions.clearWechat(previousKey)
                if (WatchCallQueue.bridge.onWechatEnded(previousKey.ifEmpty { null })) {
                    WatchDiagnosticLog.info(app, "call", "wechat_call_ended", mapOf("source" to "ongoing_transition"))
                    WatchAutoSyncService.syncNow(app)
                }
            }
            return true
        }

        val callerName = extractCallPersonName(extras)
            .ifBlank { title }
            .ifBlank { "微信通话" }
        activeWechatNotificationKey = key
        WatchCallRejectActions.registerWechat(key, notification.actions)
        val queued = WatchCallQueue.bridge.onWechatIncoming(
            key = key,
            packageName = sbn.packageName,
            channel = notification.channelId.orEmpty(),
            id = sbn.id,
            postedMs = sbn.postTime,
            whenMs = notification.`when`,
            title = callerName,
            body = body.ifBlank { "邀请你语音通话" },
        )
        if (queued) {
            WatchDiagnosticLog.info(
                app,
                "call",
                "wechat_call_incoming",
                mapOf(
                    "channel" to notification.channelId.orEmpty().take(48),
                    "actions" to actionLabels.size,
                ),
            )
            WatchAutoSyncService.syncNow(app)
        }
        return true
    }

    private fun handleSystemCallPosted(
        app: Context,
        sbn: StatusBarNotification,
        notification: Notification,
    ): Boolean {
        val extras = notification.extras
        val actionLabels = notification.actions?.mapNotNull { it?.title?.toString() }.orEmpty()
        val callStyleType = callStyleType(extras)
        val kind = WatchCallPackages.classifySystemCallNotification(
            category = notification.category,
            callStyleType = callStyleType,
            actionLabels = actionLabels,
            telephonyRinging = WatchCallMonitor.isTelephonyRinging(),
        )
        if (kind == WatchCallNoticeKind.IGNORE) {
            // Suppress non-missed-call telecom/incallui ongoing banners from ordinary mirroring.
            return notification.category == Notification.CATEGORY_CALL || sbn.isOngoing
        }
        if (!isEnabled(app)) return true

        val key = sbn.key.orEmpty()
        if (kind == WatchCallNoticeKind.ONGOING) {
            if (activeSystemNotificationKey == key || activeSystemNotificationKey.isNotEmpty()) {
                activeSystemNotificationKey = ACTIVE_SYSTEM_KEY_NONE
                WatchCallRejectActions.clearSystem(key)
                if (WatchCallMonitor.onSystemCallNotificationAnswered(app)) {
                    WatchAutoSyncService.syncNow(app)
                }
            }
            return true
        }

        activeSystemNotificationKey = key
        WatchCallRejectActions.registerSystem(key, notification.actions)
        val personName = extractCallPersonName(extras)
        val title = extractText(extras, Notification.EXTRA_TITLE)
        val text = extractText(extras, Notification.EXTRA_TEXT)
        val callerName = listOf(personName, title, text)
            .firstOrNull { WatchCallPackages.isMeaningfulCallerName(it) }
            .orEmpty()
        val phoneNumber = listOf(text, title, personName)
            .firstOrNull { WatchCallPackages.looksLikePhoneNumber(it) }
            .orEmpty()
        if (WatchCallMonitor.onSystemCallNotificationIncoming(app, callerName, phoneNumber)) {
            WatchAutoSyncService.syncNow(app)
        }
        return true
    }

    private fun defaultDialerPackage(context: Context): String? = runCatching {
        context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
    }.getOrNull()

    private fun callStyleType(extras: Bundle?): Int? {
        if (extras == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        if (!extras.containsKey(Notification.EXTRA_CALL_TYPE)) return null
        return extras.getInt(Notification.EXTRA_CALL_TYPE, -1).takeIf { it >= 0 }
    }

    private fun extractCallPersonName(extras: Bundle?): String {
        if (extras == null) return ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val callPerson = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    extras.getParcelable(Notification.EXTRA_CALL_PERSON, Person::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    extras.getParcelable<Person>(Notification.EXTRA_CALL_PERSON)
                }
            }.getOrNull()
            val name = callPerson?.name?.toString()?.trim().orEmpty()
            if (name.isNotEmpty()) return name
        }
        val people = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, Person::class.java)
            } else {
                @Suppress("DEPRECATION")
                extras.getParcelableArrayList<Person>(Notification.EXTRA_PEOPLE_LIST)
            }
        }.getOrNull()
        val firstPerson = people?.firstOrNull()?.name?.toString()?.trim().orEmpty()
        if (firstPerson.isNotEmpty()) return firstPerson
        return ""
    }

    private fun extractCallerText(extras: Bundle?, key: String): String =
        extractCallPersonName(extras).ifBlank { extractText(extras, key) }

    private fun extractText(extras: Bundle?, key: String): String =
        extras?.getCharSequence(key)?.toString()?.trim().orEmpty()
}
