package xyz.orachen.health.panel.watch

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

internal enum class WatchCallAction {
    REJECT,
    ACCEPT,
}

internal data class WatchCallConstraints(
    val supportsIncomingNumber: Boolean = false,
    val incomingNumberMaxBytes: Int = 30,
)

internal interface WatchCallTransport {
    fun enableCallChannel(): Boolean
    fun supportsSplitCallAnswer(): Boolean
    fun supportsHfpConnectCount(): Boolean
    fun supportsWechatCallPush(): Boolean
    fun supportsIncomingNumber(): Boolean
    fun incomingNumberMaxBytes(): Int
    fun writeCallPacket(service: Int, command: Int, fields: WatchFields)
    fun receiveCallAction(firstByteTimeoutMs: Int): WatchCallAction?
}

/**
 * Huawei wearable call and WeChat VoIP notification wire codec.
 *
 * Uses standard Huawei notification service (2/1 post, 2/6 delete, 2/2 constraints) and call
 * control service (4/1 watch-originated reject/accept actions).
 */
internal object WatchCallProtocol {
    const val NOTIFICATION_SERVICE = 2
    const val NOTIFICATION_POST = 1
    const val NOTIFICATION_CONSTRAINTS = 2
    const val NOTIFICATION_DELETE = 6

    const val CALL_SERVICE = 4
    const val CALL_ACTION = 1

    const val TYPE_INCOMING_CALL = 1
    const val TYPE_WECHAT = 3
    const val TYPE_STOP_CALL = 12
    const val TYPE_ANSWER_CALL = 13
    const val TYPE_MISSED_CALL = 14

    const val TEXT_BODY = 1
    const val TEXT_SENDER = 2
    const val TEXT_TITLE = 3
    const val TEXT_INCOMING_NUMBER = 7

    const val CAPABILITY_SPLIT_CALL_ANSWER = 74
    const val CAPABILITY_HFP_CONNECT_COUNT = 126
    const val CAPABILITY_WECHAT_CALL_PUSH = 130
    const val CAPABILITY_IM_CALL_PUSH = 152
    const val CAPABILITY_VOIP_TYPE = 185

    fun encodeSystemIncoming(
        serial: Int,
        displayName: String,
        phoneNumber: String,
        includeIncomingNumber: Boolean,
        incomingNumberMaxBytes: Int = 30,
        hfpConnectedCount: Int? = null,
    ): WatchFields {
        val label = limitUtf8(displayName.trim().ifEmpty { phoneNumber.trim().ifEmpty { "来电" } }, 96)
        val parts = ArrayList<ByteArray>(2)
        parts += textElement(TEXT_BODY, label)
        val cleanNumber = phoneNumber.trim()
        if (includeIncomingNumber && cleanNumber.isNotEmpty()) {
            parts += textElement(
                TEXT_INCOMING_NUMBER,
                limitUtf8(cleanNumber, incomingNumberMaxBytes.coerceIn(12, 64)),
            )
        }
        val elements = WatchCrypto.concat(*parts.toTypedArray())
        val fields = WatchFields()
            .put(1, byteArrayOf(0, (serial and 0xff).toByte()))
            .number(2, TYPE_INCOMING_CALL)
            .number(3, 1)
            .put(0x84, WatchFields().put(0x8c, elements).encode())
        if (hfpConnectedCount != null) {
            fields.number(28, hfpConnectedCount.coerceIn(0, 255))
        }
        return fields
    }

    fun encodeSystemStop(
        serial: Int,
        answered: Boolean,
        supportsSplitAnswer: Boolean,
    ): WatchFields {
        val msgType = if (answered && supportsSplitAnswer) TYPE_ANSWER_CALL else TYPE_STOP_CALL
        val elements = textElement(TEXT_BODY, "")
        return WatchFields()
            .put(1, byteArrayOf(0, (serial and 0xff).toByte()))
            .number(2, msgType)
            .number(3, 0)
            .put(0x84, WatchFields().put(0x8c, elements).encode())
    }

    fun encodeWechatIncoming(
        wireKey: String,
        serial: Int,
        packageName: String,
        channel: String,
        id: Int,
        postedMs: Long,
        whenMs: Long,
        title: String,
        body: String,
    ): WatchFields {
        val cleanTitle = limitUtf8(title.trim().ifEmpty { "微信通话" }, 96)
        val cleanBody = limitUtf8(body.trim().ifEmpty { "邀请你语音通话" }, 240)
        // WeChat type 3 uses textType 2 (sender) for title and 1 (body) for content.
        val elements = WatchCrypto.concat(
            textElement(TEXT_SENDER, cleanTitle),
            textElement(TEXT_BODY, cleanBody),
        )
        val fields = WatchFields()
            .put(1, byteArrayOf(0, (serial and 0xff).toByte()))
            .number(2, TYPE_WECHAT)
            .number(3, 1)
            .put(0x84, WatchFields().put(0x8c, elements).encode())
            .put(17, packageName.toByteArray(StandardCharsets.UTF_8))
            .put(18, "call".toByteArray(StandardCharsets.UTF_8))
            .put(19, byteArrayOf(0, 15))
            .integer(21, (postedMs / 1000L).toInt())
            .put(25, wireKey.toByteArray(StandardCharsets.UTF_8))
            .integer(26, id)
            .put(27, channel.toByteArray(StandardCharsets.UTF_8))
        if (whenMs > 0L) {
            fields.put(50, ByteBuffer.allocate(8).putLong(whenMs).array())
        }
        return fields
    }

    fun encodeWechatDeletion(
        wireKey: String,
        packageName: String,
        channel: String,
        id: Int,
    ): WatchFields = WatchFields()
        .number(1, TYPE_WECHAT)
        .put(2, packageName.toByteArray(StandardCharsets.UTF_8))
        .put(3, wireKey.toByteArray(StandardCharsets.UTF_8))
        .integer(4, id)
        .put(5, channel.toByteArray(StandardCharsets.UTF_8))
        .put(6, "call".toByteArray(StandardCharsets.UTF_8))

    fun parseCallAction(payload: ByteArray): WatchCallAction? {
        val fields = runCatching { WatchFields.parse(payload) }.getOrNull() ?: return null
        return parseCallAction(fields)
    }

    fun parseCallAction(fields: WatchFields): WatchCallAction? {
        if (!fields.has(1)) return null
        return when (fields.unsigned(1, -1)) {
            1 -> WatchCallAction.REJECT
            2 -> WatchCallAction.ACCEPT
            else -> null
        }
    }

    fun parseConstraints(rawPayload: ByteArray): WatchCallConstraints {
        val top = runCatching { WatchWire.records(rawPayload) }.getOrNull()
            ?: return WatchCallConstraints()
        val entries = ArrayList<List<WatchRecord>>()
        collectConstraintEntries(top, depth = 0, out = entries)
        for (entry in entries) {
            val kind = entry.firstOrNull { it.tag == 0x12 }?.value?.let(::unsignedValue) ?: continue
            if (kind == TEXT_INCOMING_NUMBER) {
                val maxLen = entry.firstOrNull { it.tag == 0x14 }?.value?.let(::unsignedValue)
                    ?.takeIf { it > 0 }
                    ?: 30
                return WatchCallConstraints(
                    supportsIncomingNumber = true,
                    incomingNumberMaxBytes = maxLen.coerceIn(12, 128),
                )
            }
        }
        return WatchCallConstraints()
    }

    private fun collectConstraintEntries(
        records: List<WatchRecord>,
        depth: Int,
        out: MutableList<List<WatchRecord>>,
    ) {
        if (depth > 5) return
        for (record in records) {
            when (record.tag) {
                0x81, 0x82, 0x90 -> {
                    val nested = runCatching { WatchWire.records(record.value) }.getOrNull()
                        ?: continue
                    collectConstraintEntries(nested, depth + 1, out)
                }
                0x91 -> {
                    val nested = runCatching { WatchWire.records(record.value) }.getOrNull()
                        ?: continue
                    out += nested
                }
            }
        }
    }

    private fun unsignedValue(bytes: ByteArray): Int {
        var result = 0
        for (b in bytes) {
            result = (result shl 8) or (b.toInt() and 0xff)
        }
        return result
    }

    private fun textElement(type: Int, value: String): ByteArray {
        val item = WatchFields().number(14, type).number(15, 2)
        if (value.isNotEmpty()) {
            item.put(16, value.toByteArray(StandardCharsets.UTF_8))
        }
        return WatchFields().put(0x8d, item.encode()).encode()
    }

    internal fun limitUtf8(value: String, budget: Int): String {
        var cursor = 0
        var used = 0
        while (cursor < value.length) {
            val codePoint = value.codePointAt(cursor)
            val bytes = when {
                codePoint < 128 -> 1
                codePoint < 2048 -> 2
                codePoint < 65536 -> 3
                else -> 4
            }
            if (used + bytes > budget) break
            used += bytes
            cursor += Character.charCount(codePoint)
        }
        return value.substring(0, cursor)
    }
}
