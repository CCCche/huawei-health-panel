package xyz.orachen.health.panel.watch

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class WatchHiChainTest {
    private val clientIdentity = ByteArray(32) { (0x10 + it).toByte() }
    private val watchIdentity = ByteArray(16) { (0x70 + it).toByte() }
    private val savedSecret = ByteArray(32) { (0x40 + it).toByte() }
    private val watchSalt = ByteArray(16) { (0x90 + it).toByte() }

    @Test
    fun pairingSecretMatchesIndependentCbcVector() {
        val plain = "pair-confirm-01!".toByteArray(StandardCharsets.UTF_8)
        assertEquals(16, plain.size)
        val encrypted = WatchCrypto.decodeHex(
            "AE0A3C94353C49DE58F7E6E717869DC09D6069A2A56BDBA7A111CEC908D140DA",
        )
        val pin = WatchFields()
            .put(1, encrypted)
            .put(2, ByteArray(16) { it.toByte() })
        val derived = WatchCrypto.pairingSecret(pin, version = 3, useGcm = false)
        assertEquals(
            "E65C09FE905677AD773EB38C25A3C5C596FB674B87A3AC518838F415EA44DA77",
            WatchCrypto.hex(derived),
        )
    }

    @Test
    fun pairingSecretMatchesIndependentGcmVector() {
        val encrypted = WatchCrypto.decodeHex(
            "1CDF2ABB127EDF5FFDD14C958947C1939C93575F3219DC7A7EAA01F6A32C9292",
        )
        val pin = WatchFields()
            .put(1, encrypted)
            .put(2, ByteArray(12) { it.toByte() })
        val derived = WatchCrypto.pairingSecret(pin, version = 1, useGcm = true)
        assertEquals(
            "B68F0BBE49363F653B090AB9752E0255E07765FF27CE9E82FFC504A69A75712E",
            WatchCrypto.hex(derived),
        )
    }

    @Test
    fun reconnectDerivesTheSameSessionKeyAndRejectsTamperedWatchProof() {
        val peer = TestWatchPeer(
            clientIdentity,
            watchIdentity,
            watchSalt,
            savedSecret,
            creatingBinding = false,
        )
        val result = WatchHiChain(
            peer,
            clientIdentity,
            creatingBinding = false,
            random = deterministicRandom(),
            requestId = 123456789L,
        ).run(savedSecret)
        assertArrayEquals(peer.expectedReturnKey(), result)
        assertEquals(3, peer.calls)
        assertTrue(peer.finalResultVerified)

        val tampered = object : WatchExchange {
            var calls = 0
            override fun call(
                command: Int,
                fields: WatchFields,
                stage: String,
            ): WatchFields {
                calls++
                val payload = JSONObject()
                    .put("peerAuthId", WatchCrypto.hex(watchIdentity))
                    .put("isoSalt", WatchCrypto.hex(watchSalt))
                    .put("token", WatchCrypto.hex(ByteArray(32)))
                return WatchFields()
                    .number(4, 0)
                    .put(
                        1,
                        JSONObject().put("payload", payload)
                            .toString().toByteArray(StandardCharsets.UTF_8),
                    )
            }
        }
        val failure = assertThrows(WatchProtocolException::class.java) {
            WatchHiChain(
                tampered,
                clientIdentity,
                creatingBinding = false,
                random = deterministicRandom(),
                requestId = 123456789L,
            ).run(savedSecret)
        }
        assertTrue(failure.message.orEmpty().contains("身份校验失败"))
        assertEquals(1, tampered.calls)
    }

    @Test
    fun firstBindingReturnsWatchIssuedSecretAfterMutualProof() {
        val peer = TestWatchPeer(
            clientIdentity,
            watchIdentity,
            watchSalt,
            savedSecret,
            creatingBinding = true,
        )
        val issued = WatchHiChain(
            peer,
            clientIdentity,
            creatingBinding = true,
            random = deterministicRandom(),
            requestId = 987654321L,
        ).run(savedSecret)
        assertArrayEquals(peer.issuedBinding, issued)
        assertEquals(4, peer.calls)
        assertTrue(peer.finalResultVerified)
    }

    @Test
    fun rejectedSessionAuthIsClassifiedForRebind() {
        val exchange = object : WatchExchange {
            override fun call(
                command: Int,
                fields: WatchFields,
                stage: String,
            ): WatchFields = WatchFields()
                .number(4, 0)
                .put(
                    1,
                    JSONObject()
                        .put("payload", JSONObject().put("errorCode", -1))
                        .toString()
                        .toByteArray(StandardCharsets.UTF_8),
                )
        }
        val failure = assertThrows(WatchAuthenticationException::class.java) {
            WatchHiChain(
                exchange,
                clientIdentity,
                creatingBinding = false,
                random = deterministicRandom(),
                requestId = 123456789L,
            ).run(savedSecret)
        }
        assertTrue(failure.message.orEmpty().contains("会话认证第 1 步"))
    }

    private fun deterministicRandom(): WatchRandomSource {
        var next = 1
        return { size ->
            ByteArray(size) { ((next++ * 29 + 7) and 0xff).toByte() }
        }
    }

    private class TestWatchPeer(
        private val clientIdentity: ByteArray,
        private val watchIdentity: ByteArray,
        private val watchSalt: ByteArray,
        private val savedSecret: ByteArray,
        private val creatingBinding: Boolean,
    ) : WatchExchange {
        var calls = 0
        var finalResultVerified = false
        val issuedBinding = ByteArray(32) { (0xa0 + it).toByte() }
        private var clientSalt = ByteArray(0)
        private var pairingKey = ByteArray(0)
        private var sessionKey = ByteArray(0)
        private var expectedFinalMessage = 0

        override fun call(
            command: Int,
            fields: WatchFields,
            stage: String,
        ): WatchFields {
            assertEquals(0x28, command)
            calls++
            val body = JSONObject(String(fields.requireBytes(1), StandardCharsets.UTF_8))
            val message = body.getInt("message")
            val payload = body.getJSONObject("payload")
            assertEquals("1.0.0", payload.getJSONObject("version").getString("minVersion"))
            assertEquals("2.0.16", payload.getJSONObject("version").getString("currentVersion"))
            return when {
                calls == 1 -> first(message, payload)
                calls == 2 -> second(message, payload)
                creatingBinding && calls == 3 -> third(message, payload)
                else -> final(message, payload)
            }
        }

        fun expectedReturnKey(): ByteArray {
            val salts = WatchCrypto.concat(clientSalt, watchSalt)
            return WatchCrypto.deriveKey(sessionKey, salts, "hichain_return_key")
        }

        private fun first(message: Int, payload: JSONObject): WatchFields {
            assertEquals(if (creatingBinding) 1 else 17, message)
            clientSalt = WatchCrypto.decodeHex(payload.getString("isoSalt"))
            pairingKey = WatchCrypto.hmacSha256(
                savedSecret,
                WatchCrypto.decodeHex(payload.getString("seed")),
            )
            val proof = WatchCrypto.hmacSha256(
                pairingKey,
                watchSalt,
                clientSalt,
                clientIdentity,
                watchIdentity,
            )
            val reply = JSONObject()
                .put("peerAuthId", WatchCrypto.hex(watchIdentity))
                .put("isoSalt", WatchCrypto.hex(watchSalt))
                .put("token", WatchCrypto.hex(proof))
            return response(reply)
        }

        private fun second(message: Int, payload: JSONObject): WatchFields {
            assertEquals(if (creatingBinding) 2 else 18, message)
            val expected = WatchCrypto.hmacSha256(
                pairingKey,
                clientSalt,
                watchSalt,
                watchIdentity,
                clientIdentity,
            )
            assertArrayEquals(expected, WatchCrypto.decodeHex(payload.getString("token")))
            val salts = WatchCrypto.concat(clientSalt, watchSalt)
            sessionKey = WatchCrypto.deriveKey(
                pairingKey,
                salts,
                "hichain_iso_session_key",
            )
            return response(
                JSONObject().put(
                    "returnCodeMac",
                    WatchCrypto.hex(WatchCrypto.hmacSha256(pairingKey, ByteArray(4))),
                ),
            )
        }

        private fun third(message: Int, payload: JSONObject): WatchFields {
            assertEquals(3, message)
            val clientNonce = WatchCrypto.decodeHex(payload.getString("nonce"))
            val challenge = WatchCrypto.aes(
                false,
                true,
                sessionKey,
                clientNonce,
                "hichain_iso_exchange".toByteArray(StandardCharsets.UTF_8),
                WatchCrypto.decodeHex(payload.getString("encData")),
            )
            val watchNonce = ByteArray(12) { (0xc0 + it).toByte() }
            val encryptedBinding = WatchCrypto.aes(
                true,
                true,
                sessionKey,
                watchNonce,
                challenge,
                issuedBinding,
            )
            expectedFinalMessage = 4
            return response(
                JSONObject()
                    .put("nonce", WatchCrypto.hex(watchNonce))
                    .put("encAuthToken", WatchCrypto.hex(encryptedBinding)),
            )
        }

        private fun final(message: Int, payload: JSONObject): WatchFields {
            assertEquals(if (creatingBinding) 4 else 19, message)
            val clear = WatchCrypto.aes(
                false,
                true,
                sessionKey,
                WatchCrypto.decodeHex(payload.getString("nonce")),
                "hichain_iso_result".toByteArray(StandardCharsets.UTF_8),
                WatchCrypto.decodeHex(payload.getString("encResult")),
            )
            assertArrayEquals(ByteArray(4), clear)
            finalResultVerified = true
            return WatchFields().number(4, 1)
        }

        private fun response(payload: JSONObject): WatchFields = WatchFields()
            .number(4, 0)
            .put(
                1,
                JSONObject().put("payload", payload)
                    .toString().toByteArray(StandardCharsets.UTF_8),
            )
    }
}
