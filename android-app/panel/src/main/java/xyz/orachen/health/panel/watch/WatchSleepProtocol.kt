package xyz.orachen.health.panel.watch

internal enum class WatchSleepEvent(val wireAction: Int) {
    WAKE_UP(4),
    FALL_ASLEEP(16);

    companion object {
        fun fromWireAction(value: Int): WatchSleepEvent? =
            entries.firstOrNull { it.wireAction == value }
    }
}

/**
 * Real-time device report sent as service 7 / command 15.
 *
 * Huawei Health's independent layer-data parser removes the two-byte service/command header and
 * extracts the first TLV whose type is 1. The value is a big-endian action code: 16 means the
 * watch detected sleep and 4 means wake-up.
 */
internal object WatchSleepProtocol {
    const val SERVICE = 7
    const val COMMAND = 0x0f

    fun parseAction(bytes: ByteArray): WatchSleepEvent? {
        if (bytes.isEmpty() || bytes.size > MAX_REPORT_BYTES) return null
        val payload = if (
            bytes.size >= 3 &&
            (bytes[0].toInt() and 0xff) == SERVICE &&
            (bytes[1].toInt() and 0xff) == COMMAND
        ) {
            bytes.copyOfRange(2, bytes.size)
        } else {
            bytes
        }
        var cursor = 0
        while (cursor < payload.size) {
            val tag = payload[cursor++].toInt() and 0xff
            var length = 0
            var octets = 0
            var part: Int
            do {
                if (cursor >= payload.size || ++octets > 3 ||
                    length > MAX_REPORT_BYTES
                ) {
                    return null
                }
                part = payload[cursor++].toInt() and 0xff
                length = (length shl 7) or (part and 0x7f)
            } while (part and 0x80 != 0)
            if (length < 0 || length > payload.size - cursor) return null
            if (tag == 1) {
                if (length !in 1..4) return null
                var action = 0
                repeat(length) {
                    action = (action shl 8) or (payload[cursor++].toInt() and 0xff)
                }
                return WatchSleepEvent.fromWireAction(action)
            }
            cursor += length
        }
        return null
    }

    private const val MAX_REPORT_BYTES = 16 * 1024
}
