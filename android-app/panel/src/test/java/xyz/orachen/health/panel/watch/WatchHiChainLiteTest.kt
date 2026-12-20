package xyz.orachen.health.panel.watch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

class WatchHiChainLiteTest {
    private val pin = ByteArray(16) { it.toByte() }
    private val nonce = ByteArray(32) { (0xa0 + it).toByte() }
    private val binding = ByteArray(16) { (0x31 + it).toByte() }
    private val serverNonce = ByteArray(16) { (0x81 + it).toByte() }
    private val phoneIdentifier = "00112233445566778899AABBCCDDEEFF".toByteArray()

    @Test
    fun digestMatchesIndependentProtocolVectors() {
        val vectors = listOf(
            Vector(
                1, 0,
                "5CCC94EF4DC3F71960909B40FBE63632AB963DAD039CE1B07B2E085226013822" +
                    "36D7706A20253E82B05A0AB84DDD73928140F0EA6107B28254F2284E74F63B19",
                "77E322606B7C18173B8228931C71D563200AB44263C3E12F9C9CC4D87FA371EE" +
                    "F1F2F943EC475E3D48759C263CA5FB545EEB02BD505E283F4BE36848CC184FEA",
            ),
            Vector(
                1, 1,
                "318C02D802793770E749392F9867E004AF6AB20AC67833FCD5D4793F51C10E6A" +
                    "23A87B258E033523281F01A158129204B9993FB1625A78B88D5477E2EF34CB2A",
                "85433F9CF39ECAA4821135C55A5B11A57489C5B15B9A72FD27853918CD4E5FBB" +
                    "C2E96CFEC793CAD8ED602C6CA5DFA3DD4A92B9876BE2777EC0765D00968AA940",
            ),
            Vector(
                3, 0,
                "F23B38C6F0AC6D472E4E20D3453CE58CF3A27A66A8C593AED6D01E6B8BE8DD24" +
                    "01F86EC29106B9E0AFD29B9410BC880717092A4D30D64508DCBE70850244BEF9",
                "18CA8910515EE6B52169AF77B11B07B313C9B5C904931CE80108D34C46D373D3" +
                    "EB1CEC7CE06685BC4161FCE72309A275CE047CA0152AB047B74CB6A922D5E527",
            ),
            Vector(
                3, 1,
                "9B516D4FF20CC700C9AC3F520B43C462C415B7CC881AC5B2CA0D47DC29F93A38" +
                    "5BA0C28DF4AA089751FEC5336C589EB2C116AF6A2D56956E9379EA06208C8485",
                "58E5D65BE806D1C22E5DEE8C7BC0BD23615BC30DD8DC740BC493175B6437ED78" +
                    "53EBC2106FDA4734B032C01F46F1CC04D99E1702B7F896F0DA2B73BCB7301ED0",
            ),
        )
        for (vector in vectors) {
            assertEquals(
                vector.challenge,
                WatchCrypto.hex(
                    WatchHiChainLiteCrypto.challenge(
                        vector.version,
                        vector.algorithm,
                        pin,
                        nonce,
                    ),
                ),
            )
            assertEquals(
                vector.response,
                WatchCrypto.hex(
                    WatchHiChainLiteCrypto.response(
                        vector.version,
                        vector.algorithm,
                        pin,
                        nonce,
                    ),
                ),
            )
        }
        assertArrayEquals(
            WatchHiChainLiteCrypto.challenge(1, 0, pin, nonce),
            WatchHiChainLiteCrypto.challenge(4, 0, pin, nonce),
        )
    }

    @Test
    fun negotiationSelectsOnlyTheFamiliesDeclaredByTheWatch() {
        assertEquals(
            WatchAuthenticationProtocol.HICHAIN,
            WatchAuthenticationNegotiation.resolve(
                WatchFields().number(1, 2).number(2, 5),
            ),
        )
        assertEquals(
            WatchAuthenticationProtocol.HICHAIN,
            WatchAuthenticationNegotiation.resolve(WatchFields().number(1, 1)),
        )
        assertEquals(
            WatchAuthenticationProtocol.HICHAIN,
            WatchAuthenticationNegotiation.resolve(
                WatchFields().number(1, 4).number(2, 2),
            ),
        )
        assertEquals(
            WatchAuthenticationProtocol.HICHAIN_LITE,
            WatchAuthenticationNegotiation.resolve(
                WatchFields().number(1, 2).number(2, 1),
            ),
        )
        assertEquals(
            WatchAuthenticationProtocol.HICHAIN_LITE,
            WatchAuthenticationNegotiation.resolve(
                WatchFields().number(1, 3).number(2, 2),
            ),
        )
    }

    @Test(expected = WatchProtocolException::class)
    fun negotiationRejectsAnUnknownFamilyInsteadOfTryingEveryHandshake() {
        WatchAuthenticationNegotiation.resolve(
            WatchFields().number(1, 2).number(2, 3),
        )
    }

    @Test
    fun pinDecryptionSupportsLegacyCbcAndGcmRecords() {
        for (method in 0..1) {
            val iv = ByteArray(16) { (0x40 + it).toByte() }
            val ciphertext = WatchCrypto.aes(
                encrypt = true,
                gcm = method == 1,
                key = WatchProtocolConstants.DIGEST_SECRET_V3,
                iv = iv,
                additionalData = null,
                input = pin,
            )
            val clear = WatchHiChainLiteCrypto.decryptPin(
                WatchFields().put(1, ciphertext).put(2, iv),
                authVersion = 3,
                encryptMethod = method,
            )
            assertArrayEquals(pin, clear)
        }
    }

    @Test
    fun firstUseBindsAHpGeneratedKeyWithoutReadingAnotherApp() {
        val exchange = FakeLegacyWatch(expectedBinding = null, initialCounter = 41)
        val result = WatchHiChainLite(
            exchange = exchange,
            savedBinding = null,
            phoneIdentifier = phoneIdentifier,
            serverNonce = serverNonce,
            authVersion = 3,
            authAlgorithm = 0,
            encryptMethod = 0,
            ivGenerator = WatchIvGenerator(2, 0L, sequenceRandom()),
            random = sequenceRandom(),
        ).run()

        assertTrue(result.createdBinding)
        assertEquals(4, exchange.calls)
        assertArrayEquals(result.sessionKey, exchange.boundSessionKey)
        assertEquals(42L, exchange.bondCounter)
        assertTrue(exchange.bondAddress.matches(Regex("^FF:FF:FF(:[0-9A-F]{2}){3}$")))
        assertEquals(6, exchange.bondSerial.size)
    }

    @Test
    fun reconnectReusesOnlyHpSavedKey() {
        val exchange = FakeLegacyWatch(
            expectedBinding = binding,
            initialCounter = 7,
            encryptMethod = 1,
        )
        val result = WatchHiChainLite(
            exchange = exchange,
            savedBinding = binding,
            phoneIdentifier = phoneIdentifier,
            serverNonce = serverNonce,
            authVersion = 3,
            authAlgorithm = 0,
            encryptMethod = 1,
            ivGenerator = WatchIvGenerator(2, 0L, sequenceRandom()),
            random = sequenceRandom(),
        ).run()

        assertFalse(result.createdBinding)
        assertArrayEquals(binding, result.sessionKey)
        assertArrayEquals(binding, exchange.boundSessionKey)
    }

    @Test(expected = WatchAuthenticationException::class)
    fun invalidChallengeResponseFailsBeforeSubmittingABond() {
        val exchange = FakeLegacyWatch(
            expectedBinding = binding,
            initialCounter = 7,
            corruptResponse = true,
        )
        WatchHiChainLite(
            exchange = exchange,
            savedBinding = binding,
            phoneIdentifier = phoneIdentifier,
            serverNonce = serverNonce,
            authVersion = 3,
            authAlgorithm = 0,
            encryptMethod = 0,
            ivGenerator = WatchIvGenerator(2, 0L, sequenceRandom()),
            random = sequenceRandom(),
        ).run()
    }

    @Test
    fun versionTwoRequiresASharedKeyAndIsRejectedBeforeAnyPinRequest() {
        val exchange = FakeLegacyWatch(expectedBinding = binding, initialCounter = 7)
        val error = runCatching {
            WatchHiChainLite(
                exchange = exchange,
                savedBinding = null,
                phoneIdentifier = phoneIdentifier,
                serverNonce = serverNonce,
                authVersion = 2,
                authAlgorithm = 0,
                encryptMethod = 0,
                ivGenerator = WatchIvGenerator(2, 0L, sequenceRandom()),
                random = sequenceRandom(),
            ).run()
        }.exceptionOrNull()

        assertTrue(error is WatchProtocolException)
        assertEquals(0, exchange.calls)
    }

    private data class Vector(
        val version: Int,
        val algorithm: Int,
        val challenge: String,
        val response: String,
    )

    private class FakeLegacyWatch(
        private val expectedBinding: ByteArray?,
        private val initialCounter: Int,
        private val corruptResponse: Boolean = false,
        private val encryptMethod: Int = 0,
    ) : WatchExchange {
        var calls = 0
        var bondCounter = -1L
        var bondAddress = ""
        var bondSerial = ByteArray(0)
        var boundSessionKey: ByteArray? = null
        private var firstKey = ByteArray(0)

        override fun call(command: Int, fields: WatchFields, stage: String): WatchFields {
            calls++
            return when (command) {
                0x2c -> pinReply()
                0x13 -> challengeReply(fields)
                0x0f -> bondParameters(fields)
                0x0e -> bond(fields)
                else -> throw WatchProtocolException("unexpected command $command")
            }
        }

        private fun pinReply(): WatchFields {
            val iv = ByteArray(16) { (0x20 + it).toByte() }
            val ciphertext = WatchCrypto.aes(
                true,
                encryptMethod == 1,
                WatchProtocolConstants.DIGEST_SECRET_V3,
                iv,
                null,
                ByteArray(16) { it.toByte() },
            )
            return WatchFields().put(1, ciphertext).put(2, iv)
        }

        private fun challengeReply(fields: WatchFields): WatchFields {
            val clientNonce = fields.requireBytes(2).copyOfRange(2, 18)
            val doubleNonce = WatchCrypto.concat(
                ByteArray(16) { (0x81 + it).toByte() },
                clientNonce,
            )
            val expected = WatchHiChainLiteCrypto.challenge(
                3,
                0,
                ByteArray(16) { it.toByte() },
                doubleNonce,
            )
            assertArrayEquals(expected.copyOfRange(0, 32), fields.requireBytes(1))
            firstKey = expected.copyOfRange(32, 48)
            val response = WatchHiChainLiteCrypto.response(
                3,
                0,
                ByteArray(16) { it.toByte() },
                doubleNonce,
            ).copyOfRange(0, 32)
            if (corruptResponse) response[0] = (response[0].toInt() xor 1).toByte()
            return WatchFields().put(1, response)
        }

        private fun bondParameters(fields: WatchFields): WatchFields {
            assertEquals(2, fields.unsigned(4, -1))
            bondSerial = fields.requireBytes(3)
            bondAddress = String(fields.requireBytes(7), StandardCharsets.UTF_8)
            return WatchFields()
                .number(1, 1)
                .integer(9, initialCounter)
        }

        private fun bond(fields: WatchFields): WatchFields {
            val iv = fields.requireBytes(7)
            val expectedIv = ByteArray(iv.size)
            System.arraycopy(iv, 0, expectedIv, 0, 12)
            ByteBuffer.wrap(expectedIv).putInt(12, initialCounter + 1)
            assertArrayEquals(expectedIv, iv)
            bondCounter = ByteBuffer.wrap(iv).getInt(12).toLong() and 0xffffffffL
            boundSessionKey = WatchCrypto.aes(
                encrypt = false,
                gcm = encryptMethod == 1,
                key = firstKey,
                iv = iv,
                additionalData = null,
                input = fields.requireBytes(6),
            )
            val captured = requireNotNull(boundSessionKey)
            if (expectedBinding == null) {
                assertEquals(16, captured.size)
            } else {
                assertArrayEquals(expectedBinding, captured)
            }
            assertArrayEquals(bondSerial, fields.requireBytes(5))
            return WatchFields().integer(127, 100000)
        }
    }

    private fun sequenceRandom(): WatchRandomSource {
        var value = 1
        return { size ->
            ByteArray(size) { (value++ and 0xff).toByte() }
        }
    }
}
