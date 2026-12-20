package xyz.orachen.health.panel.watch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchWifiProtocolTest {
    @Test
    fun encodesAnOpenNetworkAsThreeTlvFields() {
        val network = network("Cafe", "", WatchWifiProtocol.TYPE_OPEN)

        val encoded = WatchWifiProtocol.encode(network, includeCapabilities = false)

        assertArrayEquals(
            byteArrayOf(
                0x01, 0x04, 'C'.code.toByte(), 'a'.code.toByte(),
                'f'.code.toByte(), 'e'.code.toByte(),
                0x02, 0x00,
                0x03, 0x01, 0x00,
            ),
            encoded,
        )
    }

    @Test
    fun encodesPskAndOptionalCapabilityWithoutLeakingItInDiagnostics() {
        val network = network(
            "Home",
            "p@ss",
            WatchWifiProtocol.TYPE_PSK,
            "[WPA2-PSK-CCMP][ESS]",
        )

        val encoded = WatchWifiProtocol.encode(network, includeCapabilities = true)
        val decoded = WatchFields.parse(encoded)

        assertEquals("Home", String(decoded.requireBytes(1), Charsets.UTF_8))
        assertEquals("p@ss", String(decoded.requireBytes(2), Charsets.UTF_8))
        assertEquals(WatchWifiProtocol.TYPE_PSK, decoded.unsigned(3, -1))
        assertEquals(
            "[WPA2-PSK-CCMP][ESS]",
            String(decoded.requireBytes(4), Charsets.UTF_8),
        )
        assertFalse(network.toString().contains("p@ss"))
    }

    @Test
    fun rejectsUnsupportedEnterpriseAndOversizedRecords() {
        val enterprise = network("Work", "identity", WatchWifiProtocol.TYPE_EAP)
        val longSsid = network("x".repeat(33), "", WatchWifiProtocol.TYPE_OPEN)
        val missingPassword = network("Locked", "", WatchWifiProtocol.TYPE_PSK)

        assertFalse(enterprise.supportedByProtocol)
        assertFalse(longSsid.supportedByProtocol)
        assertFalse(missingPassword.supportedByProtocol)
    }

    @Test
    fun decodesSuccessAndFailureAcknowledgementsWithOrWithoutHeader() {
        val success = byteArrayOf(
            0x7f, 0x04, 0x00, 0x01, 0x86.toByte(), 0xa0.toByte(),
        )
        val successWithHeader = byteArrayOf(0x01, 0x2f) + success
        val failure = byteArrayOf(
            0x7f, 0x04, 0x00, 0x01, 0x86.toByte(), 0xa1.toByte(),
        )

        val ok = WatchWifiProtocol.decodeAcknowledgement(success)
        assertTrue(ok.valid)
        assertTrue(ok.success)
        assertEquals(100_000, ok.code)
        assertTrue(WatchWifiProtocol.decodeAcknowledgement(successWithHeader).success)

        val denied = WatchWifiProtocol.decodeAcknowledgement(failure)
        assertTrue(denied.valid)
        assertFalse(denied.success)
        assertEquals(100_001, denied.code)
        assertFalse(WatchWifiProtocol.decodeAcknowledgement(byteArrayOf(0x7f)).valid)
    }

    @Test
    fun detectsExtendedWifiCapabilityBit241() {
        val bytes = ByteArray(31)
        assertFalse(WatchWifiProtocol.supportsNewCapabilities(bytes))
        bytes[30] = 0x02
        assertTrue(WatchWifiProtocol.supportsNewCapabilities(bytes))
    }

    private fun network(
        ssid: String,
        password: String,
        type: Int,
        capabilities: String = WatchWifiProtocol.defaultCapabilities(type),
    ) = WatchWifiNetwork(
        ssid = ssid,
        password = password,
        encodeType = type,
        capabilities = capabilities,
        hidden = false,
        lastConnectedMs = 0L,
    )
}
