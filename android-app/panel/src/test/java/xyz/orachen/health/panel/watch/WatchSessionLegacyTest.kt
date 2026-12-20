package xyz.orachen.health.panel.watch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WatchSessionLegacyTest {
    private val savedKey = ByteArray(16) { (0x31 + it).toByte() }

    @Test
    fun firstUseSelectsHiChainLiteSavesOnlyHpBindingAndInspectsTheWatch() {
        val identity = MemoryIdentity(null)
        val server = LegacyWatchServer()
        val summary = runSession(identity, server)

        assertEquals(WatchAuthenticationProtocol.HICHAIN_LITE, summary.authenticationProtocol)
        assertTrue(summary.createdBinding)
        assertEquals(75, summary.battery.percent)
        assertEquals(2, summary.deviceType)
        assertEquals(1, identity.saveCount)
        assertArrayEquals(server.sessionKey, identity.saved)
        assertTrue(summary.message().contains("HiChain Lite"))
        assertTrue(summary.message().contains("本应用"))
    }

    @Test
    fun reconnectReusesTheSavedKeyWithoutAJsonGroupHandshake() {
        val identity = MemoryIdentity(savedKey)
        val server = LegacyWatchServer()
        val summary = runSession(identity, server)

        assertEquals(WatchAuthenticationProtocol.HICHAIN_LITE, summary.authenticationProtocol)
        assertFalse(summary.createdBinding)
        assertEquals(0, identity.saveCount)
        assertArrayEquals(savedKey, server.sessionKey)
        assertEquals(75, summary.battery.percent)
    }

    private fun runSession(
        identity: WatchIdentity,
        server: LegacyWatchServer,
    ): WatchSessionSummary {
        val clientToServer = PipedOutputStream()
        val serverInput = PipedInputStream(clientToServer)
        val serverToClient = PipedOutputStream()
        val clientInput = PipedInputStream(serverToClient)
        val executor = Executors.newSingleThreadExecutor()
        val task = executor.submit {
            try {
                server.serve(serverInput, serverToClient)
            } finally {
                runCatching { serverToClient.close() }
            }
        }
        var failure: Throwable? = null
        var summary: WatchSessionSummary? = null
        try {
            try {
                val session = WatchSession(
                    clientInput,
                    clientToServer,
                    random = deterministicRandom(),
                    requestId = 424242L,
                )
                summary = session.authenticateAndInspect(identity, "HP Test Phone")
            } catch (error: Throwable) {
                failure = error
            }
            try {
                task.get(5, TimeUnit.SECONDS)
            } catch (error: ExecutionException) {
                val cause = error.cause ?: error
                failure?.addSuppressed(cause)
                throw cause
            }
            failure?.let { throw it }
            return requireNotNull(summary)
        } finally {
            runCatching { clientToServer.close() }
            runCatching { serverToClient.close() }
            executor.shutdownNow()
        }
    }

    private fun deterministicRandom(): WatchRandomSource {
        var value = 1
        return { size ->
            ByteArray(size) { (value++ and 0xff).toByte() }
        }
    }

    private class MemoryIdentity(initialBinding: ByteArray?) : WatchIdentity {
        var saved: ByteArray? = initialBinding?.copyOf()
        var saveCount = 0

        override fun phoneIdentifier(): ByteArray =
            "00112233445566778899AABBCCDDEEFF".toByteArray(StandardCharsets.UTF_8)

        override fun binding(): ByteArray? = saved?.copyOf()

        override fun saveBinding(value: ByteArray) {
            saveCount++
            saved = value.copyOf()
        }
    }

    private class LegacyWatchServer {
        private val input by lazy { DataInputStream(inputStream) }
        private lateinit var inputStream: InputStream
        private lateinit var output: OutputStream
        private val serverNonce = ByteArray(16) { (0x81 + it).toByte() }
        private val pin = ByteArray(16) { it.toByte() }
        private var firstKey = ByteArray(0)
        var sessionKey = ByteArray(0)
            private set
        private var replyCounter = 0

        fun serve(input: InputStream, output: OutputStream) {
            inputStream = input
            this.output = output
            negotiate()
            authenticate()
            inspect()
        }

        private fun negotiate() {
            expect(1, 1)
            rawReply(
                1,
                1,
                WatchFields()
                    .number(1, 1)
                    .number(2, 244)
                    .put(5, WatchCrypto.concat(byteArrayOf(0, 3), serverNonce))
                    .number(7, 2)
                    .number(8, 0)
                    .number(12, 0),
            )
            expect(1, 0x16)
            rawReply(1, 0x16, WatchFields().number(1, 0))
            val parameters = expect(1, 0x33)
            assertEquals(2, parameters.unsigned(1, -1))
            rawReply(1, 0x33, WatchFields().number(1, 2).number(2, 1))
        }

        private fun authenticate() {
            expect(1, 0x2c)
            val pinIv = ByteArray(16) { (0x40 + it).toByte() }
            val encryptedPin = WatchCrypto.aes(
                true,
                false,
                WatchProtocolConstants.DIGEST_SECRET_V3,
                pinIv,
                null,
                pin,
            )
            rawReply(1, 0x2c, WatchFields().put(1, encryptedPin).put(2, pinIv))

            val challenge = expect(1, 0x13)
            val versionAndNonce = challenge.requireBytes(2)
            assertEquals(3, ByteBuffer.wrap(versionAndNonce, 0, 2).short.toInt())
            val doubleNonce = WatchCrypto.concat(
                serverNonce,
                versionAndNonce.copyOfRange(2, 18),
            )
            val expected = WatchHiChainLiteCrypto.challenge(3, 0, pin, doubleNonce)
            assertArrayEquals(expected.copyOfRange(0, 32), challenge.requireBytes(1))
            firstKey = expected.copyOfRange(32, 48)
            rawReply(
                1,
                0x13,
                WatchFields().put(
                    1,
                    WatchHiChainLiteCrypto.response(3, 0, pin, doubleNonce)
                        .copyOfRange(0, 32),
                ),
            )

            val parameters = expect(1, 0x0f)
            assertEquals(2, parameters.unsigned(4, -1))
            assertTrue(String(parameters.requireBytes(7), StandardCharsets.UTF_8)
                .matches(Regex("^FF:FF:FF(:[0-9A-F]{2}){3}$")))
            rawReply(
                1,
                0x0f,
                WatchFields().number(1, 1).integer(9, 10),
            )

            val bond = expect(1, 0x0e)
            val bondIv = bond.requireBytes(7)
            assertEquals(11, ByteBuffer.wrap(bondIv, 12, 4).int)
            val clear = WatchCrypto.aes(
                false,
                false,
                firstKey,
                bondIv,
                null,
                bond.requireBytes(6),
            )
            assertEquals(16, clear.size)
            sessionKey = clear
            rawReply(1, 0x0e, WatchFields().integer(127, 100000))
        }

        private fun inspect() {
            decryptRequest(expect(1, 0x37), 12)
            val capabilities = ByteArray(32)
            capabilities[84 / 8] = (1 shl (84 % 8)).toByte()
            rawReply(1, 0x37, encryptedReply(WatchFields().put(1, capabilities)))

            decryptRequest(expect(1, 3), 13)
            rawReply(1, 3, encryptedReply(WatchFields()))

            decryptRequest(expect(1, 8), 14)
            rawReply(1, 8, encryptedReply(WatchFields().number(1, 75).number(3, 0)))
        }

        private fun expect(service: Int, command: Int): WatchFields {
            val packet = WatchWire.read(input)
            assertEquals(service, packet[0].toInt() and 0xff)
            assertEquals(command, packet[1].toInt() and 0xff)
            return WatchFields.parse(packet.copyOfRange(2, packet.size))
        }

        private fun decryptRequest(fields: WatchFields, expectedCounter: Int): WatchFields {
            assertEquals(1, fields.unsigned(124, -1))
            val iv = fields.requireBytes(125)
            assertEquals(expectedCounter, ByteBuffer.wrap(iv, 12, 4).int)
            return WatchFields.parse(
                WatchCrypto.aes(
                    false,
                    false,
                    sessionKey,
                    iv,
                    null,
                    fields.requireBytes(126),
                ),
            )
        }

        private fun encryptedReply(fields: WatchFields): WatchFields {
            val iv = ByteArray(16) { ((0x60 + replyCounter++) and 0xff).toByte() }
            ByteBuffer.wrap(iv).putInt(12, ++replyCounter)
            return WatchFields()
                .number(124, 1)
                .put(125, iv)
                .put(
                    126,
                    WatchCrypto.aes(
                        true,
                        false,
                        sessionKey,
                        iv,
                        null,
                        fields.encode(),
                    ),
                )
        }

        private fun rawReply(service: Int, command: Int, fields: WatchFields) {
            WatchWire.write(
                output,
                244,
                WatchCrypto.concat(
                    byteArrayOf(service.toByte(), command.toByte()),
                    fields.encode(),
                ),
            )
        }
    }
}
