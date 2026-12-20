package xyz.orachen.health.panel.watch

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

internal enum class WatchLiveOperation(val wireValue: Int) {
    CREATE(0),
    UPDATE(1),
    CLOSE(2),
}

/**
 * One SmartEdge live-window update sent to a compatible Huawei wearable over RFCOMM.
 *
 * The JSON envelope matches the wire shape verified on a capable Huawei wearable. Keeping the
 * legacy `watchlink-live` notification-key tag is intentional: it is an opaque deduplication tag
 * in the established watch format, not a dependency on WatchLink.
 */
internal data class WatchLiveCard(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val capsuleTitle: String,
    val capsuleContent: String,
    val eventType: String,
    val progress: Int = -1,
    val operation: WatchLiveOperation = WatchLiveOperation.CREATE,
    val capsuleRemind: Boolean = false,
    /** Delivery deadline for transient reminder overlays; base cards use the default. */
    val expiresAtElapsedMs: Long = Long.MAX_VALUE,
) {
    init {
        require(key.isNotBlank()) { "实况窗键不能为空" }
    }

    val notificationId: Int
        get() {
            val hash = MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray(StandardCharsets.UTF_8))
            return 0x40000000 or
                ((hash[0].toInt() and 0x3f) shl 24) or
                ((hash[1].toInt() and 0xff) shl 16) or
                ((hash[2].toInt() and 0xff) shl 8) or
                (hash[3].toInt() and 0xff)
        }

    fun withOperation(value: WatchLiveOperation): WatchLiveCard = copy(operation = value)

    fun sameContent(other: WatchLiveCard): Boolean =
        packageName == other.packageName &&
            title == other.title &&
            text == other.text &&
            capsuleTitle == other.capsuleTitle &&
            capsuleContent == other.capsuleContent &&
            eventType == other.eventType &&
            progress == other.progress &&
            capsuleRemind == other.capsuleRemind

    fun toSmartEdgeJson(): String {
        val displayText = if (text == title) "" else text
        val displayCapsuleTitle = if (capsuleTitle == capsuleContent) "" else capsuleTitle
        val hasProgress = progress >= 0
        val liveType = if (hasProgress) 3 else 1
        val nativeId = notificationId
        val notificationKey = "0|$packageName|$nativeId|watchlink-live|0"
        return buildString(384) {
            append('{')
            stringField("packageName", packageName)
            append(',')
            intField("notificationId", nativeId)
            append(',')
            stringField("notificationKey", notificationKey)
            append(',')
            stringField("title", title)
            append(',')
            stringField("text", displayText)
            append(',')
            intField("notification.live.operation", operation.wireValue)
            append(',')
            longField("notification.live.keepTime", 0L)
            append(',')
            intField("notification.live.type", liveType)
            append(',')
            stringField("notification.live.event", eventType)
            append(',')
            stringField("notification.live.titleOverlay", title)
            append(',')
            stringField("notification.live.contentOverlay", displayText)
            append(',')
            boolField("notification.live.externalEnable", false)
            append(',')
            stringField("notification.live.externalTitle", "")
            append(',')
            stringField("notification.live.externalBody", "")
            append(',')
            quoted("notification.live.feature")
            append(":{")
            if (hasProgress) {
                intField("notification.live.feature.progressType", 0)
                append(',')
                intField("notification.live.feature.indicatorType", 1)
                append(',')
                intField("notification.live.feature.progress", progress)
                append(',')
                intField("notification.live.feature.progressColor", PROGRESS_COLOR)
                append(',')
                intField("notification.live.feature.progressBgColor", PROGRESS_BACKGROUND)
            } else {
                stringField("notification.live.feature.titleText", displayCapsuleTitle)
                append(',')
                stringField("notification.live.feature.contentText", capsuleContent)
            }
            append("},")
            quoted("notification.live.capsule")
            append(":{")
            intField(
                "notification.live.capsuleStatus",
                if (operation == WatchLiveOperation.CLOSE) 0 else 1,
            )
            append(',')
            intField("notification.live.capsuleType", 1)
            append(',')
            stringField("notification.live.capsuleTitle", displayCapsuleTitle)
            append(',')
            stringField("notification.live.capsuleContent", capsuleContent)
            append(',')
            boolField("notification.live.capsuleRemind", capsuleRemind)
            append("}}")
        }
    }

    private fun StringBuilder.stringField(key: String, value: String) {
        quoted(key)
        append(':')
        quoted(value)
    }

    private fun StringBuilder.intField(key: String, value: Int) {
        quoted(key)
        append(':').append(value)
    }

    private fun StringBuilder.longField(key: String, value: Long) {
        quoted(key)
        append(':').append(value)
    }

    private fun StringBuilder.boolField(key: String, value: Boolean) {
        quoted(key)
        append(':').append(if (value) "true" else "false")
    }

    private fun StringBuilder.quoted(value: String) {
        append('"')
        for (char in value) {
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000c' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char.code < 0x20) {
                    append("\\u")
                    append(char.code.toString(16).padStart(4, '0'))
                } else {
                    append(char)
                }
            }
        }
        append('"')
    }

    companion object {
        const val EVENT_DELIVERY = "DELIVERY"
        const val EVENT_TAXI = "TAXI"
        const val EVENT_PICK_UP = "PICK_UP"
        const val EVENT_QUEUE = "QUEUE"

        private const val PROGRESS_COLOR = -13534473 // 0xff317af7
        private const val PROGRESS_BACKGROUND = 0x19000000
    }
}
