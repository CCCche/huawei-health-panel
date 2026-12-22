package xyz.orachen.health.panel.watch

import java.nio.charset.StandardCharsets

internal enum class WatchReminderOperation {
    SNOOZE,
    DISMISS,
}

internal data class WatchReminderAction(
    val id: Int,
    val operation: WatchReminderOperation,
)

internal interface WatchReminderTransport {
    fun reminderSupport(): WatchWifiSupport
    fun openReminder(id: Int, title: String, snoozeMinutes: Int)
    fun closeReminder(id: Int)
    fun receiveReminderAction(firstByteTimeoutMs: Int): WatchReminderAction?
}

/**
 * Cooperative phone reminder channel used by compatible Huawei wearables.
 *
 * Service 8/9 opens an alert, service 8/10 closes it or carries the watch action. The layout is
 * documented in docs/WATCH_PROTOCOL.md and reimplemented here with HP's own validation.
 */
internal object WatchReminderProtocol {
    const val SERVICE = 8
    const val OPEN = 9
    const val ACTION_OR_CLOSE = 10

    fun open(id: Int, title: String, snoozeMinutes: Int): WatchFields {
        require(id > 0) { "提醒编号无效" }
        val fields = integer(1, id)
        val trimmed = title.trim()
        if (trimmed.isNotEmpty()) {
            fields.put(2, utf8(trimmed, 127))
        }
        if (snoozeMinutes != 0) {
            require(snoozeMinutes in 1..255) { "延后分钟数无效" }
            fields.number(4, snoozeMinutes)
        }
        return fields
    }

    fun close(id: Int): WatchFields {
        require(id > 0) { "提醒编号无效" }
        return integer(1, id).number(2, 1)
    }

    fun parseAction(fields: WatchFields): WatchReminderAction? {
        if (!fields.has(1)) return null
        val id = fields.intValue(1, -1)
        if (id <= 0) return null
        val code = fields.bytesOrEmpty(2)
        if (code.size != 1) return null
        val operation = when (code[0].toInt() and 0xff) {
            1 -> WatchReminderOperation.SNOOZE
            2 -> WatchReminderOperation.DISMISS
            else -> return null
        }
        return WatchReminderAction(id, operation)
    }

    private fun integer(id: Int, value: Int): WatchFields = WatchFields().also {
        it.put(
            id,
            byteArrayOf(
                (value ushr 24).toByte(),
                (value ushr 16).toByte(),
                (value ushr 8).toByte(),
                value.toByte(),
            ),
        )
    }

    private fun utf8(value: String, budget: Int): ByteArray {
        val encoded = value.toByteArray(StandardCharsets.UTF_8)
        if (encoded.size <= budget) return encoded
        var end = budget
        while (end > 0 && encoded[end].toInt() and 0xc0 == 0x80) end--
        return encoded.copyOf(end)
    }
}
