package xyz.orachen.health.panel.watch

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

internal class WatchWifiNetwork(
    val ssid: String,
    val password: String,
    val encodeType: Int,
    val capabilities: String,
    val hidden: Boolean,
    val lastConnectedMs: Long,
) {
    val supportedByProtocol: Boolean
        get() {
            val ssidBytes = ssid.toByteArray(StandardCharsets.UTF_8)
            val passwordBytes = password.toByteArray(StandardCharsets.UTF_8)
            if (ssidBytes.isEmpty() || ssidBytes.size > WatchWifiProtocol.MAX_SSID_BYTES) {
                return false
            }
            if (passwordBytes.size > WatchWifiProtocol.MAX_PASSWORD_BYTES) return false
            return when (encodeType) {
                WatchWifiProtocol.TYPE_OPEN -> passwordBytes.isEmpty()
                WatchWifiProtocol.TYPE_WEP,
                WatchWifiProtocol.TYPE_PSK,
                WatchWifiProtocol.TYPE_SAE,
                -> passwordBytes.isNotEmpty()
                else -> false
            }
        }

    val securityLabel: String
        get() = when (encodeType) {
            WatchWifiProtocol.TYPE_OPEN -> "开放网络"
            WatchWifiProtocol.TYPE_WEP -> "WEP"
            WatchWifiProtocol.TYPE_PSK -> if (capabilities.contains("SAE")) "WPA2 / WPA3" else "WPA2"
            WatchWifiProtocol.TYPE_SAE -> "WPA3"
            WatchWifiProtocol.TYPE_EAP -> "企业认证（暂不支持）"
            else -> "未知安全类型"
        }

    /**
     * Never include credentials in an unexpected data-class/log representation.
     */
    override fun toString(): String =
        "WatchWifiNetwork(encodeType=$encodeType, supported=$supportedByProtocol)"
}

internal data class WatchWifiAcknowledgement(
    val valid: Boolean,
    val success: Boolean,
    val code: Int,
)

internal enum class WatchWifiSupport {
    SUPPORTED,
    UNSUPPORTED,
    UNKNOWN,
}

/**
 * Huawei device-command TLV for service 1 / command 47.
 *
 * This is a device command rather than a workout or health record. Capability tag 4 is emitted
 * only when the watch declares extended capability bit 241. No credentials are persisted here.
 */
internal object WatchWifiProtocol {
    const val SERVICE = 1
    const val COMMAND = 0x2f
    const val SUCCESS = 100_000

    const val TYPE_OPEN = 0
    const val TYPE_WEP = 1
    const val TYPE_PSK = 2
    const val TYPE_EAP = 3
    const val TYPE_SAE = 7

    const val MAX_SSID_BYTES = 32
    const val MAX_PASSWORD_BYTES = 127
    const val MAX_CAPABILITIES_BYTES = 127

    private const val TAG_SSID = 1
    private const val TAG_PASSWORD = 2
    private const val TAG_ENCODING = 3
    private const val TAG_CAPABILITIES = 4

    fun encode(
        network: WatchWifiNetwork,
        includeCapabilities: Boolean,
    ): ByteArray {
        require(network.supportedByProtocol) { "不支持发送该 Wi-Fi 网络" }
        val ssid = network.ssid.toByteArray(StandardCharsets.UTF_8)
        val password = network.password.toByteArray(StandardCharsets.UTF_8)
        val result = ByteArrayOutputStream(ssid.size + password.size + 64)
        appendTlv(result, TAG_SSID, ssid)
        appendTlv(result, TAG_PASSWORD, password)
        appendTlv(result, TAG_ENCODING, byteArrayOf(network.encodeType.toByte()))
        if (includeCapabilities) {
            val capabilities = normalizeCapabilities(
                network.capabilities,
                network.encodeType,
            ).toByteArray(StandardCharsets.UTF_8)
            require(capabilities.isNotEmpty() && capabilities.size <= MAX_CAPABILITIES_BYTES)
            appendTlv(result, TAG_CAPABILITIES, capabilities)
        }
        return result.toByteArray()
    }

    fun decodeAcknowledgement(bytes: ByteArray): WatchWifiAcknowledgement {
        val payload = if (
            bytes.size > 2 &&
            (bytes[0].toInt() and 0xff) == SERVICE &&
            (bytes[1].toInt() and 0xff) == COMMAND
        ) {
            bytes.copyOfRange(2, bytes.size)
        } else {
            bytes
        }
        var cursor = 0
        while (cursor < payload.size) {
            cursor++ // acknowledgement tag is transport metadata; the first value is authoritative
            var length = 0
            var octets = 0
            var value = 0
            do {
                if (cursor >= payload.size || ++octets > 3) return INVALID_ACK
                value = payload[cursor++].toInt() and 0xff
                length = (length shl 7) or (value and 0x7f)
            } while (value and 0x80 != 0)
            if (length !in 1..4 || length > payload.size - cursor) return INVALID_ACK
            var status = 0
            repeat(length) {
                status = (status shl 8) or (payload[cursor++].toInt() and 0xff)
            }
            return WatchWifiAcknowledgement(
                valid = true,
                success = status == SUCCESS,
                code = status,
            )
        }
        return INVALID_ACK
    }

    fun normalizeCapabilities(raw: String, encodeType: Int): String {
        val value = raw.trim()
        if (value.toByteArray(StandardCharsets.UTF_8).size in 1..MAX_CAPABILITIES_BYTES) {
            return value
        }
        return defaultCapabilities(encodeType, raw.contains("SAE", ignoreCase = true))
    }

    fun defaultCapabilities(encodeType: Int, wpa3Transition: Boolean = false): String =
        when (encodeType) {
            TYPE_WEP -> "[WEP][ESS]"
            TYPE_PSK -> if (wpa3Transition) {
                "[WPA2-PSK-CCMP][RSN-SAE-CCMP][ESS]"
            } else {
                "[WPA2-PSK-CCMP][ESS]"
            }
            TYPE_SAE -> "[RSN-SAE-CCMP][ESS]"
            TYPE_EAP -> "[WPA2-EAP-CCMP][ESS]"
            else -> "[ESS]"
        }

    fun supportsNewCapabilities(raw: ByteArray?): Boolean {
        if (raw == null || raw.size <= 30) return false
        return raw[30].toInt() and 0x02 != 0
    }

    private fun appendTlv(output: ByteArrayOutputStream, tag: Int, value: ByteArray) {
        require(value.size in 0..127)
        output.write(tag)
        output.write(value.size)
        output.write(value)
    }

    private val INVALID_ACK = WatchWifiAcknowledgement(false, false, -1)
}
