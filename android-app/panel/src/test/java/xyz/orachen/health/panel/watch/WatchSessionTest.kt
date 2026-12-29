package xyz.orachen.health.panel.watch

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import xyz.orachen.health.panel.WatchNoticeItem
import xyz.orachen.health.panel.WatchNoticeSink
import xyz.orachen.health.panel.WatchNotificationBridge
import xyz.orachen.health.panel.WatchNotificationEncoding

class WatchSessionTest {
    private val phoneId = ByteArray(32) { (0x11 + it).toByte() }
    private val watchId = ByteArray(16) { (0x61 + it).toByte() }
    private val watchSalt = ByteArray(16) { (0x81 + it).toByte() }
    private val savedBinding = ByteArray(32) { (0x31 + it).toByte() }
    private val issuedBinding = ByteArray(32) { (0x51 + it).toByte() }

    @Test
    fun reconnectAuthenticatesQueriesCapabilitiesAndReadsBattery() {
        val identity = MemoryIdentity(phoneId, savedBinding)
        val run = runSession(identity, createBinding = false) { server ->
            server.serveReconnect(savedBinding)
        }
        val result = run.summary
        assertFalse(result.createdBinding)
        assertEquals(75, result.battery.percent)
        assertFalse(result.battery.charging)
        assertTrue(result.capabilities.supports(56))
        assertTrue(result.capabilities.supports(235))
        assertTrue(result.capabilities.supports(29))
        assertTrue(result.capabilities.supports(226))
        assertTrue(result.healthCapabilities!!.supports(0x07, 0x0a))
        assertTrue(result.healthCapabilities!!.supports(0x34, 0x01))
        assertEquals(WatchAuthenticationProtocol.HICHAIN, result.authenticationProtocol)
        assertEquals(3, result.authenticationVersion)
        assertEquals(244, result.fragmentSize)
        assertEquals(0, identity.saveCount)
        assertTrue(result.message().contains("本应用保存在本机的绑定"))
        assertTrue(result.message().contains("75%"))
        assertTrue(result.message().contains("体征字典"))
    }

    @Test
    fun firstUseCreatesAndSavesAnIndependentBindingBeforeReconnectProof() {
        val identity = MemoryIdentity(phoneId, null)
        val run = runSession(identity, createBinding = true) { server ->
            server.serveFirstBinding()
        }
        val result = run.summary
        assertTrue(result.createdBinding)
        assertEquals(1, identity.saveCount)
        assertArrayEquals(issuedBinding, identity.saved)
        assertEquals(75, result.battery.percent)
        assertTrue(result.capabilities.supports(56))
        assertTrue(result.message().contains("已在设备确认"))
    }

    @Test
    fun reconnectPullsFitnessPagesAndDailyTotalsForTheHpImporter() {
        val identity = MemoryIdentity(phoneId, savedBinding)
        val run = runSession(
            identity,
            createBinding = false,
            pullFitness = true,
        ) { server ->
            server.serveReconnect(savedBinding, includeFitness = true)
        }
        val data = requireNotNull(run.fitness)
        assertEquals(listOf(68, 70), data.samples.map { it.heartRate })
        assertTrue(WatchHealthStream.ACTIVITY_BACKFILL_OLDEST in data.historyCheckpoints)
        val sample = data.samples.last()
        assertEquals(100, sample.steps)
        assertEquals(70, sample.heartRate)
        assertEquals(98, sample.oxygen)
        assertEquals(57, sample.restingHeartRate)
        assertEquals(1, sample.exerciseIntensity)
        assertEquals(1, data.sleepSegments.size)
        assertEquals("deep", data.sleepSegments.single().stage)
        assertEquals(4321, data.dailyTotals!!.steps)
        assertEquals(320, data.dailyTotals!!.distanceM)
        assertEquals(123, data.dailyTotals!!.calories)
        assertEquals(1, data.trueSleepNights.size)
        assertEquals("light", data.trueSleepNights.single().stages.single().stage)
        assertEquals(1, data.stressSamples.size)
        assertEquals(55, data.stressSamples.single().score)
        assertEquals(run.stages.joinToString(), 4, data.dictionarySamples.size)
        val dictionary = data.dictionarySamples.associateBy { it.metric }
        assertEquals(17.0, dictionary.getValue("moderate_high_min").value, 0.0)
        assertTrue(WatchHealthStream.RINGS in data.historyCheckpoints)
        assertEquals(54.0, dictionary.getValue("hrv").value, 0.0)
        assertEquals(32.1, dictionary.getValue("skin_temperature").value, 0.01)
        assertEquals(36.8, dictionary.getValue("body_temperature").value, 0.01)
        assertEquals(3, data.emotionSamples.single().status)
        assertEquals(76.5, data.emotionSamples.single().valence!!, 0.001)
        assertEquals(41.25, data.emotionSamples.single().arousal!!, 0.001)
        assertEquals(1, data.workouts.size)
        assertEquals(257, data.workouts.single().sportTypeId)
        assertEquals(600, data.workouts.single().durationSeconds)
        assertEquals(3200, data.workouts.single().distanceM)
        assertEquals(listOf(70, 71), data.workouts.single().heartRates.map { it.bpm })
        assertEquals(2, data.workouts.single().gpsPoints.size)
        assertEquals(31.0, data.workouts.single().gpsPoints.first().latitude, 0.01)
        assertEquals(1, data.ecgRecords.size)
        assertEquals(72, data.ecgRecords.single().averageHeartRate)
        assertEquals(1_000, data.ecgRecords.single().waveformMicrovolts.first())
    }

    @Test
    fun negotiatesNotificationChannelAndDeliversPostAndDeletion() {
        val identity = MemoryIdentity(phoneId, savedBinding)
        val queue = WatchNotificationBridge { size -> ByteArray(size) { 0x5a } }
        val run = runSession(
            identity,
            createBinding = false,
            interaction = { session ->
                check(session.enableNotifications())
                queue.enqueue(
                    WatchNoticeItem(
                        key = "notice-1",
                        packageName = "com.example.chat",
                        channel = "messages",
                        category = "msg",
                        id = 7,
                        postedMs = 1_800_000_000_000L,
                        title = "HP 通知测试",
                        body = "普通消息",
                        quiet = false,
                    ),
                )
                queue.deliver(
                    object : WatchNoticeSink {
                        override fun post(fields: WatchFields) = session.write(2, 1, fields)
                        override fun remove(fields: WatchFields) = session.write(2, 6, fields)
                    },
                )
                queue.removed("notice-1", 1_800_000_001_000L)
                queue.deliver(
                    object : WatchNoticeSink {
                        override fun post(fields: WatchFields) = session.write(2, 1, fields)
                        override fun remove(fields: WatchFields) = session.write(2, 6, fields)
                    },
                )
            },
        ) { server ->
            server.serveReconnect(savedBinding, includeNotifications = true)
        }
        assertTrue(run.summary.battery.percent == 75)
    }

    @Test
    fun ackOnlyNotificationCapabilityStillDeliversPostAndDeletion() {
        val identity = MemoryIdentity(phoneId, savedBinding)
        val queue = WatchNotificationBridge { size -> ByteArray(size) { 0x5a } }
        val run = runSession(
            identity,
            createBinding = false,
            interaction = { session ->
                check(session.enableNotifications())
                queue.enqueue(
                    WatchNoticeItem(
                        key = "ack-only",
                        packageName = "com.android.shell",
                        channel = "shell_cmd",
                        category = "",
                        id = 2020,
                        postedMs = 1_800_000_000_000L,
                        title = "HP 通知镜像测试",
                        body = "只有成功确认，没有能力表。",
                        quiet = false,
                    ),
                )
                val sink = object : WatchNoticeSink {
                    override fun post(fields: WatchFields) = session.write(2, 1, fields)
                    override fun remove(fields: WatchFields) = session.write(2, 6, fields)
                }
                assertEquals(1, queue.deliver(sink))
                queue.removed("ack-only", 1_800_000_001_000L)
                assertEquals(1, queue.deliver(sink))
            },
        ) { server ->
            server.serveReconnect(
                savedBinding,
                includeNotifications = true,
                notificationCommandTable = false,
            )
        }
        assertEquals(75, run.summary.battery.percent)
    }

    @Test
    fun wifiCredentialsUseRawService1Command47TlvAndReadTheWatchAck() {
        val identity = MemoryIdentity(phoneId, savedBinding)
        var acknowledged = false
        val network = WatchWifiNetwork(
            ssid = "Lab Network",
            password = "correct horse",
            encodeType = WatchWifiProtocol.TYPE_PSK,
            capabilities = WatchWifiProtocol.defaultCapabilities(WatchWifiProtocol.TYPE_PSK),
            hidden = false,
            lastConnectedMs = 1L,
        )
        val run = runSession(
            identity,
            createBinding = false,
            interaction = { session ->
                assertEquals(WatchWifiSupport.SUPPORTED, session.wifiSyncSupport())
                val ack = session.sendWifiNetwork(network)
                assertTrue(ack.valid)
                assertTrue(ack.success)
                assertEquals(WatchWifiProtocol.SUCCESS, ack.code)
                acknowledged = true
            },
        ) { server ->
            server.serveReconnect(savedBinding, includeWifi = true)
        }
        assertTrue(acknowledged)
        assertEquals(75, run.summary.battery.percent)
    }

    @Test
    fun receivesAnUnsolicitedEncryptedSleepStatusReport() {
        val identity = MemoryIdentity(phoneId, savedBinding)
        var received = false
        val run = runSession(
            identity,
            createBinding = false,
            interaction = { session ->
                assertEquals(WatchSleepEvent.FALL_ASLEEP, session.receiveSleepAction())
                received = true
            },
        ) { server ->
            server.serveReconnect(
                savedBinding,
                sleepAction = WatchSleepEvent.FALL_ASLEEP,
                sleepEncrypted = true,
            )
        }

        assertTrue(received)
        assertEquals(75, run.summary.battery.percent)
    }

    private fun runSession(
        identity: MemoryIdentity,
        createBinding: Boolean,
        pullFitness: Boolean = false,
        interaction: ((WatchSession) -> Unit)? = null,
        serving: (MockWatchServer) -> Unit,
    ): SessionRun {
        val clientOutput = PipedOutputStream()
        val serverInput = PipedInputStream(clientOutput)
        val serverOutput = PipedOutputStream()
        val clientInput = PipedInputStream(serverOutput)
        val server = MockWatchServer(
            serverInput,
            serverOutput,
            phoneId,
            watchId,
            watchSalt,
            issuedBinding,
            createBinding,
        )
        val executor = Executors.newSingleThreadExecutor()
        val task = executor.submit {
            try {
                serving(server)
            } finally {
                runCatching { serverOutput.close() }
            }
        }
        val stages = ArrayList<String>()
        var summary: WatchSessionSummary? = null
        var fitness: WatchFitnessData? = null
        var clientFailure: Throwable? = null
        try {
            try {
                val session = WatchSession(
                    input = clientInput,
                    output = clientOutput,
                    progress = stages::add,
                    random = deterministicRandom(),
                    requestId = 424242L,
                )
                summary = session.authenticateAndInspect(identity, "HP Test Phone")
                interaction?.invoke(session)
                if (pullFitness) fitness = session.pullFitnessData()
            } catch (error: Throwable) {
                clientFailure = error
            }
            try {
                task.get(5, TimeUnit.SECONDS)
            } catch (error: ExecutionException) {
                val cause = error.cause ?: error
                clientFailure?.addSuppressed(cause)
                throw cause
            } catch (error: TimeoutException) {
                throw AssertionError(
                    "mock watch did not finish: ${stages.joinToString()}; client=$clientFailure",
                    error,
                )
            }
            clientFailure?.let { throw it }
            return SessionRun(requireNotNull(summary), fitness, stages)
        } finally {
            runCatching { clientOutput.close() }
            runCatching { serverOutput.close() }
            executor.shutdownNow()
        }
    }

    private data class SessionRun(
        val summary: WatchSessionSummary,
        val fitness: WatchFitnessData?,
        val stages: List<String>,
    )

    private fun deterministicRandom(): WatchRandomSource {
        var next = 1
        return { size ->
            ByteArray(size) { ((next++ * 31 + 13) and 0xff).toByte() }
        }
    }

    private class MemoryIdentity(
        private val phoneId: ByteArray,
        initialBinding: ByteArray?,
    ) : WatchIdentity {
        var saved: ByteArray? = initialBinding?.copyOf()
        var saveCount = 0

        override fun phoneIdentifier(): ByteArray = phoneId.copyOf()
        override fun binding(): ByteArray? = saved?.copyOf()
        override fun saveBinding(value: ByteArray) {
            saveCount++
            saved = value.copyOf()
        }
    }

    private class MockWatchServer(
        inputStream: InputStream,
        private val output: OutputStream,
        private val phoneId: ByteArray,
        private val watchId: ByteArray,
        private val watchSalt: ByteArray,
        private val issuedBinding: ByteArray,
        private val createBinding: Boolean,
    ) {
        private val input = DataInputStream(inputStream)
        private var sessionKey = ByteArray(0)
        private var handshakeKey = ByteArray(0)
        private var handshakeSalts = ByteArray(0)
        private var serverCounter = 0
        private var serverRandom = 1

        fun serveReconnect(
            savedBinding: ByteArray,
            includeFitness: Boolean = false,
            includeNotifications: Boolean = false,
            includeWifi: Boolean = false,
            sleepAction: WatchSleepEvent? = null,
            sleepEncrypted: Boolean = false,
            notificationCommandTable: Boolean = true,
        ) {
            negotiate()
            reconnectHandshake(savedBinding)
            inspectSession()
            if (includeFitness) serveFitness()
            if (includeNotifications) serveNotifications(notificationCommandTable)
            if (includeWifi) serveWifi()
            if (sleepAction != null) {
                val payload = WatchFields().number(1, sleepAction.wireAction)
                rawReply(
                    WatchSleepProtocol.SERVICE,
                    WatchSleepProtocol.COMMAND,
                    if (sleepEncrypted) encryptedReply(payload) else payload,
                )
            }
        }

        fun serveFirstBinding(includeFitness: Boolean = false) {
            negotiate()
            val pinReply = expect(1, 0x2c)
            assertTrue(pinReply.has(1))
            val pinIv = ByteArray(16) { it.toByte() }
            val plain = "pair-confirm-01!".toByteArray(StandardCharsets.UTF_8)
            val encryptedPin = WatchCrypto.aes(
                encrypt = true,
                gcm = false,
                key = WatchProtocolConstants.DIGEST_SECRET_V3,
                iv = pinIv,
                additionalData = null,
                input = plain,
            )
            rawReply(
                1,
                0x2c,
                WatchFields().put(1, encryptedPin).put(2, pinIv),
            )
            val pairingSecret = WatchCrypto.pairingSecret(
                WatchFields().put(1, encryptedPin).put(2, pinIv),
                version = 3,
                useGcm = false,
            )
            pairingHandshake(pairingSecret, issuedBinding)
            reconnectHandshake(issuedBinding)
            inspectSession()
            if (includeFitness) serveFitness()
        }

        private fun negotiate() {
            expect(1, 1)
            rawReply(
                1,
                1,
                WatchFields()
                    .number(1, 1)
                    .number(2, 244)
                    .put(5, byteArrayOf(0, 3))
                    .number(7, 3)
                    .number(12, 0),
            )
            expect(1, 0x16)
            rawReply(1, 0x16, WatchFields().number(1, 0))
            val parameters = expect(1, 0x33)
            assertArrayEquals(phoneId, parameters.requireBytes(5))
            assertEquals(2, parameters.unsigned(1, -1))
            rawReply(1, 0x33, WatchFields().number(1, 2).number(2, 5))
        }

        private fun pairingHandshake(secret: ByteArray, binding: ByteArray) {
            mutualProofSteps(secret, operation = 1)
            val step3 = expect(1, 0x28)
            val root3 = JSONObject(String(step3.requireBytes(1), StandardCharsets.UTF_8))
            assertEquals(3, root3.getInt("message"))
            val payload3 = root3.getJSONObject("payload")
            val challenge = WatchCrypto.aes(
                false,
                true,
                handshakeKey,
                WatchCrypto.decodeHex(payload3.getString("nonce")),
                "hichain_iso_exchange".toByteArray(StandardCharsets.UTF_8),
                WatchCrypto.decodeHex(payload3.getString("encData")),
            )
            val watchNonce = ByteArray(12) { (0xc0 + it).toByte() }
            val encryptedBinding = WatchCrypto.aes(
                true,
                true,
                handshakeKey,
                watchNonce,
                challenge,
                binding,
            )
            rawReply(
                1,
                0x28,
                handshakeReply(
                    JSONObject()
                        .put("nonce", WatchCrypto.hex(watchNonce))
                        .put("encAuthToken", WatchCrypto.hex(encryptedBinding)),
                ),
            )
            val finalStep = expect(1, 0x28)
            val finalRoot = JSONObject(String(finalStep.requireBytes(1), StandardCharsets.UTF_8))
            assertEquals(4, finalRoot.getInt("message"))
            val finalPayload = finalRoot.getJSONObject("payload")
            assertArrayEquals(
                ByteArray(4),
                WatchCrypto.aes(
                    false,
                    true,
                    handshakeKey,
                    WatchCrypto.decodeHex(finalPayload.getString("nonce")),
                    "hichain_iso_result".toByteArray(StandardCharsets.UTF_8),
                    WatchCrypto.decodeHex(finalPayload.getString("encResult")),
                ),
            )
            rawReply(1, 0x28, WatchFields().number(4, 1))
        }

        private fun reconnectHandshake(binding: ByteArray) {
            mutualProofSteps(binding, operation = 2)
            sessionKey = WatchCrypto.deriveKey(
                handshakeKey,
                handshakeSalts,
                "hichain_return_key",
            )
            val finalStep = expect(1, 0x28)
            val root = JSONObject(String(finalStep.requireBytes(1), StandardCharsets.UTF_8))
            assertEquals(19, root.getInt("message"))
            val payload = root.getJSONObject("payload")
            assertArrayEquals(
                ByteArray(4),
                WatchCrypto.aes(
                    false,
                    true,
                    handshakeKey,
                    WatchCrypto.decodeHex(payload.getString("nonce")),
                    "hichain_iso_result".toByteArray(StandardCharsets.UTF_8),
                    WatchCrypto.decodeHex(payload.getString("encResult")),
                ),
            )
            rawReply(1, 0x28, WatchFields().number(4, 1))
        }

        private fun mutualProofSteps(secret: ByteArray, operation: Int) {
            val firstFields = expect(1, 0x28)
            val firstRoot = JSONObject(String(firstFields.requireBytes(1), StandardCharsets.UTF_8))
            val firstPayload = firstRoot.getJSONObject("payload")
            assertEquals("1.0.0", firstPayload.getJSONObject("version").getString("minVersion"))
            assertEquals("2.0.16", firstPayload.getJSONObject("version").getString("currentVersion"))
            assertEquals(operation, firstPayload.getInt("operationCode"))
            assertEquals(operation, firstFields.unsigned(2, -1))
            assertEquals(if (operation == 1) 1 else 17, firstRoot.getInt("message"))
            val clientSalt = WatchCrypto.decodeHex(firstPayload.getString("isoSalt"))
            val pairingKey = WatchCrypto.hmacSha256(
                secret,
                WatchCrypto.decodeHex(firstPayload.getString("seed")),
            )
            val clientIdentity = WatchCrypto.decodeHex(firstPayload.getString("peerAuthId"))
            assertArrayEquals(phoneId, clientIdentity)
            val proof = WatchCrypto.hmacSha256(
                pairingKey,
                watchSalt,
                clientSalt,
                clientIdentity,
                watchId,
            )
            rawReply(
                1,
                0x28,
                handshakeReply(
                    JSONObject()
                        .put("peerAuthId", WatchCrypto.hex(watchId))
                        .put("isoSalt", WatchCrypto.hex(watchSalt))
                        .put("token", WatchCrypto.hex(proof)),
                ),
            )

            val secondFields = expect(1, 0x28)
            val secondRoot = JSONObject(String(secondFields.requireBytes(1), StandardCharsets.UTF_8))
            val secondPayload = secondRoot.getJSONObject("payload")
            assertEquals(if (operation == 1) 2 else 18, secondRoot.getInt("message"))
            assertArrayEquals(
                WatchCrypto.hmacSha256(
                    pairingKey,
                    clientSalt,
                    watchSalt,
                    watchId,
                    clientIdentity,
                ),
                WatchCrypto.decodeHex(secondPayload.getString("token")),
            )
            val salts = WatchCrypto.concat(clientSalt, watchSalt)
            handshakeKey = WatchCrypto.deriveKey(
                pairingKey,
                salts,
                "hichain_iso_session_key",
            )
            handshakeSalts = salts
            rawReply(
                1,
                0x28,
                handshakeReply(
                    JSONObject().put(
                        "returnCodeMac",
                        WatchCrypto.hex(
                            WatchCrypto.hmacSha256(pairingKey, ByteArray(4)),
                        ),
                    ),
                ),
            )
        }

        private fun inspectSession() {
            val capabilityRequest = decryptRequest(expect(1, 0x37), expectedCounter = 1)
            assertTrue(capabilityRequest.has(1))
            val capabilityBits = ByteArray(32).also {
                for (index in listOf(56, 83, 154, 206, 235, 29, 226)) {
                    it[index / 8] =
                        (it[index / 8].toInt() or (1 shl (index % 8))).toByte()
                }
            }
            rawReply(
                1,
                0x37,
                encryptedReply(WatchFields().put(1, capabilityBits)),
            )

            val healthRequest = decryptRequest(expect(1, 3), expectedCounter = 2)
            val healthQuery = WatchWire.records(healthRequest.requireBytes(0x81))
            val healthReply = ByteArrayOutputStream()
            for (record in healthQuery) {
                if (record.tag == 0x02) {
                    record(healthReply, 0x02, record.value)
                } else if (record.tag == 0x03) {
                    record(healthReply, 0x04, ByteArray(record.value.size) { 1 })
                }
            }
            rawReply(
                1,
                3,
                encryptedReply(WatchFields().put(0x81, healthReply.toByteArray())),
            )

            val batteryRequest = decryptRequest(expect(1, 8), expectedCounter = 3)
            assertTrue(batteryRequest.has(1))
            rawReply(
                1,
                8,
                encryptedReply(WatchFields().number(1, 75).number(3, 0)),
            )
        }

        private fun serveFitness() {
            val deviceQuery = decryptRequest(expect(1, 3), expectedCounter = 4)
            assertEquals(0x35, WatchFields.parse(deviceQuery.requireBytes(0x81)).unsigned(3, -1))
            rawReply(1, 3, encryptedReply(WatchFields().put(0x81, WatchFields().number(2, 1).number(4, 1).encode())))
            assertEquals(1, decryptRequest(expect(1, 0x35), expectedCounter = 5).unsigned(1, -1))
            val rest = decryptRequest(expect(7, 0x23), expectedCounter = 6)
            assertEquals(1, rest.unsigned(1, -1))
            rawReply(7, 0x23, encryptedReply(WatchFields().integer(127, 100000)))
            decryptRequest(expect(7, 0x0a), expectedCounter = 7)
            rawReply(7, 0x0a, encryptedReply(pageCountReply(1)))

            decryptRequest(expect(7, 0x0b), expectedCounter = 8)
            val baseSeconds = (System.currentTimeMillis() / 1000L - 3600L).toInt()
            val stepBytes = byteArrayOf(
                0xce.toByte(),
                0x03,
                0x00, 0x64,
                0x00, 0x05,
                0x00, 0x50,
                70,
                98, 57,
            )
            val row = WatchFields().number(5, 5).put(6, stepBytes).number(9, 1).encode()
            val stepNested = ByteArrayOutputStream().also {
                record(it, 0x03, ByteBuffer.allocate(4).putInt(baseSeconds).array())
                record(it, 0x84, row)
            }.toByteArray()
            rawReply(
                7,
                0x0b,
                encryptedReply(WatchFields().put(0x81, stepNested)),
            )

            val filter = WatchFields.parse(decryptRequest(expect(7, 0x0a), expectedCounter = 9).requireBytes(0x81))
            val historyStart = filter.intValue(3, -1)
            val historyEnd = filter.intValue(4, -1)
            assertEquals(6 * 3600, historyEnd - historyStart)
            assertTrue(historyEnd < baseSeconds)
            rawReply(7, 0x0a, encryptedReply(pageCountReply(1)))
            val historyPage = decryptRequest(expect(7, 0x0b), expectedCounter = 10)
            assertEquals(0, WatchFields.parse(historyPage.requireBytes(0x81)).unsigned(2, -1))
            val prior = stepBytes.copyOf().apply { this[8] = 68 }
            val olderPage = ByteArrayOutputStream().also {
                record(it, 0x03, ByteBuffer.allocate(4).putInt(historyStart).array())
                record(it, 0x84, WatchFields().number(5, 5).put(6, prior).encode())
            }.toByteArray()
            rawReply(7, 0x0b, encryptedReply(WatchFields().put(0x81, olderPage)))

            decryptRequest(expect(7, 0x0c), expectedCounter = 11)
            rawReply(7, 0x0c, encryptedReply(pageCountReply(1)))

            decryptRequest(expect(7, 0x0d), expectedCounter = 12)
            val stamp = ByteBuffer.allocate(6).putInt(baseSeconds - 1800).putShort(30).array()
            val sleepRow = WatchFields().number(4, 7).put(5, stamp).encode()
            val sleepNested = ByteArrayOutputStream().also {
                record(it, 0x83, sleepRow)
            }.toByteArray()
            rawReply(
                7,
                0x0d,
                encryptedReply(WatchFields().put(0x81, sleepNested)),
            )

            decryptRequest(expect(7, 0x03), expectedCounter = 13)
            val totalRow = WatchFields()
                .put(5, ByteBuffer.allocate(4).putInt(4321).array())
                .put(6, ByteBuffer.allocate(2).putShort(123).array())
                .put(7, ByteBuffer.allocate(4).putInt(320).array())
                .encode()
            val totalNested = ByteArrayOutputStream().also {
                record(it, 0x83, totalRow)
            }.toByteArray()
            rawReply(
                7,
                0x03,
                encryptedReply(WatchFields().put(0x81, totalNested)),
            )

            serveFile("rrisqi_data.bin", 0x10, stressFile(), firstCounter = 14)

            decryptRequest(expect(0x17, 0x07), expectedCounter = 18)
            val workoutList = ByteArrayOutputStream().also {
                record(
                    it,
                    0x85,
                    WatchFields()
                        .number(6, 1)
                        .number(7, 1)
                        .number(8, 0)
                        .number(0x0e, 1)
                        .encode(),
                )
            }.toByteArray()
            rawReply(
                0x17,
                0x07,
                encryptedReply(WatchFields().put(0x81, workoutList)),
            )

            decryptRequest(expect(0x17, 0x08), expectedCounter = 19)
            val workoutStart = (System.currentTimeMillis() / 1000L - 7200L).toInt()
            val workoutTotals = ByteArrayOutputStream().also {
                record(it, 0x02, ByteBuffer.allocate(2).putShort(1).array())
                record(it, 0x04, ByteBuffer.allocate(4).putInt(workoutStart).array())
                record(it, 0x05, ByteBuffer.allocate(4).putInt(workoutStart + 600).array())
                record(it, 0x06, ByteBuffer.allocate(4).putInt(123).array())
                record(it, 0x07, ByteBuffer.allocate(4).putInt(3200).array())
                record(it, 0x08, ByteBuffer.allocate(4).putInt(4321).array())
                record(it, 0x12, ByteBuffer.allocate(4).putInt(600).array())
                record(it, 0x14, byteArrayOf(2))
            }.toByteArray()
            rawReply(
                0x17,
                0x08,
                encryptedReply(WatchFields().put(0x81, workoutTotals)),
            )

            decryptRequest(expect(0x17, 0x0a), expectedCounter = 20)
            val workoutDetailHeader = ByteBuffer.allocate(14)
                .putShort(1)
                .putShort(0)
                .putInt(workoutStart + 10)
                .put(5)
                .putShort(2)
                .put(1)
                .putShort(1)
                .array()
            val workoutDetail = WatchFields()
                .number(2, 1)
                .number(3, 0)
                .put(4, workoutDetailHeader)
                .put(5, byteArrayOf(70, 71))
                .encode()
            rawReply(
                0x17,
                0x0a,
                encryptedReply(WatchFields().put(0x81, workoutDetail)),
            )

            val gpsSettings = decryptRequest(expect(1, 0x31), expectedCounter = 21)
            assertTrue(gpsSettings.has(2))
            rawReply(1, 0x31, encryptedReply(WatchFields().number(2, 8)))

            val gpsFile = workoutGpsFile(workoutStart)
            val gpsInit = decryptRequest(expect(0x2c, 0x01), expectedCounter = 22)
            assertEquals("1_gps.bin", String(gpsInit.requireBytes(1), StandardCharsets.UTF_8))
            assertEquals(WatchWorkoutGps.FILE_TYPE, gpsInit.unsigned(2, -1))
            assertEquals(0, gpsInit.intValue(5, -1))
            assertEquals(0, gpsInit.intValue(6, -1))
            rawReply(
                0x2c,
                0x01,
                encryptedReply(
                    WatchFields()
                        .put(1, "1_gps.bin".toByteArray(StandardCharsets.UTF_8))
                        .number(2, WatchWorkoutGps.FILE_TYPE)
                        .number(3, 2)
                        .integer(4, gpsFile.size),
                ),
            )
            decryptRequest(expect(0x2c, 0x03), expectedCounter = 23)
            rawReply(
                0x2c,
                0x03,
                encryptedReply(
                    WatchFields()
                        .number(1, 2)
                        .number(2, 30)
                        .integer(4, 1024)
                        .number(5, 0),
                ),
            )
            decryptRequest(expect(0x2c, 0x04), expectedCounter = 24)
            val gpsRawBlock = ByteBuffer.allocate(6 + gpsFile.size)
                .put(2)
                .putInt(0)
                .put(0)
                .put(gpsFile)
                .array()
            rawReply(0x2c, 0x05, encryptedRawReply(gpsRawBlock))
            decryptRequest(expect(0x2c, 0x06), expectedCounter = 25)
            rawReply(
                0x2c,
                0x06,
                encryptedReply(WatchFields().integer(127, 100000)),
            )

            serveFile("sequence_data", 0x16, trueSleepFile(), firstCounter = 26)
            serveEmptyFile(
                "sequence_data",
                0x16,
                WatchRriHrvParser.DICTIONARY_CLASS,
                firstCounter = 30,
            )
            serveDictionary(firstCounter = 31)
            val ecgStart = (System.currentTimeMillis() / 1000L - 3600L).toInt()
            serveFile(
                "ecg_analysis_data.bin",
                WatchEcgFileParser.FILE_TYPE,
                ecgFile(ecgStart),
                firstCounter = 49,
                maxBlock = 65_535,
            )
            val range = decryptRequest(expect(7, 0x1f), expectedCounter = 53)
            assertTrue(range.intValue(2, 0) < range.intValue(3, 0))
            rawReply(7, 0x1f, encryptedReply(WatchFields().number(1, 0)))
            // The watch advertises both paths, but the interval service returned zero pages.
            val ping = serveDictionaryPing(54)
            for (page in 0..1) {
                val request = decryptRequest(expect(0x34, 1), expectedCounter = 55 + page * 2)
                assertEquals(ping.unsigned(2, 0) + 1 + page, request.unsigned(2, 0))
                assertEquals(300002, WatchDictionaryParser.replyDictionary(request.requireBytes(7)))
                val reply = dictionaryDataReply(700 + page, WatchDictionaryMetric.RINGS, 17.0, page == 0)
                rawReply(0x34, 1, encryptedReply(reply))
                val ack = decryptRequest(expect(0x34, 1), expectedCounter = 56 + page * 2)
                assertEquals(700 + page, ack.unsigned(2, 0))
            }
        }

        private fun serveWifi() {
            val capabilityRequest = decryptRequest(expect(1, 3), expectedCounter = 4)
            val query = WatchFields.parse(capabilityRequest.requireBytes(0x81))
            assertEquals(1, query.unsigned(2, -1))
            assertEquals(
                WatchWifiProtocol.COMMAND,
                query.requireBytes(3).single().toInt() and 0xff,
            )
            rawReply(
                1,
                3,
                encryptedReply(
                    WatchFields().put(
                        0x81,
                        WatchFields().number(2, 1).put(4, byteArrayOf(1)).encode(),
                    ),
                ),
            )
            val encrypted = expect(WatchWifiProtocol.SERVICE, WatchWifiProtocol.COMMAND)
            val clear = decryptRawRequest(encrypted, expectedCounter = 5)
            val fields = WatchFields.parse(clear)
            assertEquals("Lab Network", String(fields.requireBytes(1), StandardCharsets.UTF_8))
            assertEquals("correct horse", String(fields.requireBytes(2), StandardCharsets.UTF_8))
            assertEquals(WatchWifiProtocol.TYPE_PSK, fields.unsigned(3, -1))
            assertFalse(fields.has(4))
            rawReply(
                WatchWifiProtocol.SERVICE,
                WatchWifiProtocol.COMMAND,
                encryptedReply(WatchFields().integer(127, WatchWifiProtocol.SUCCESS)),
            )
        }

        private fun serveNotifications(withCommandTable: Boolean) {
            val deviceQuery = decryptRequest(expect(1, 3), expectedCounter = 4)
            val requestedCommands = WatchWire.records(deviceQuery.requireBytes(0x81))
                .single { it.tag == 3 }
                .value
                .joinToString(",") { (it.toInt() and 0xff).toString() }
            assertEquals("8,53,47", requestedCommands)
            rawReply(
                1,
                3,
                encryptedReply(
                    WatchFields().put(
                        0x81,
                        WatchFields()
                            .number(2, 1)
                            .put(4, byteArrayOf(1, 1, 1))
                            .encode(),
                    ),
                ),
            )
            val connected = decryptRequest(expect(1, 0x35), expectedCounter = 5)
            assertEquals(1, connected.unsigned(1, -1))

            decryptRequest(expect(2, 3), expectedCounter = 6)
            var nextCounter = 7
            rawReply(2, 3, encryptedReply(if (withCommandTable) {
                WatchFields().put(
                    0x81,
                    WatchFields()
                        .number(2, 2)
                        .put(4, byteArrayOf(1, 1, 1, 1, 1))
                        .encode(),
                )
            } else {
                WatchFields().integer(127, 100000)
            }))
            if (withCommandTable) {
                decryptRequest(expect(2, 4), expectedCounter = nextCounter++)
                decryptRequest(expect(2, 5), expectedCounter = nextCounter++)
                decryptRequest(expect(2, 2), expectedCounter = nextCounter++)
            }
            val post = decryptRequest(expect(2, 1), expectedCounter = nextCounter++)
            assertEquals(
                if (withCommandTable) "com.example.chat" else "com.android.shell",
                String(post.bytesOrEmpty(17), StandardCharsets.UTF_8),
            )
            assertTrue(post.bytesOrEmpty(25).isNotEmpty())
            val deletion = decryptRequest(expect(2, 6), expectedCounter = nextCounter)
            assertEquals(127, deletion.unsigned(1, -1))
            assertEquals(
                if (withCommandTable) "com.example.chat" else "com.android.shell",
                String(deletion.bytesOrEmpty(2), StandardCharsets.UTF_8),
            )
        }

        private fun serveFile(
            fileName: String,
            fileType: Int,
            file: ByteArray,
            firstCounter: Int,
            maxBlock: Int = 1024,
        ) {
            decryptRequest(expect(0x2c, 0x01), expectedCounter = firstCounter)
            rawReply(
                0x2c,
                0x01,
                encryptedReply(
                    WatchFields()
                        .put(1, fileName.toByteArray(StandardCharsets.UTF_8))
                        .number(2, fileType)
                        .number(3, 1)
                        .integer(4, file.size),
                ),
            )
            decryptRequest(expect(0x2c, 0x03), expectedCounter = firstCounter + 1)
            rawReply(
                0x2c,
                0x03,
                encryptedReply(
                    WatchFields()
                        .number(1, 1)
                        .number(2, 30)
                        .integer(4, maxBlock)
                        .number(5, 0),
                ),
            )
            val blockRequest = decryptRequest(
                expect(0x2c, 0x04),
                expectedCounter = firstCounter + 2,
            )
            assertEquals(1, blockRequest.unsigned(1, -1))
            assertEquals(0, blockRequest.intValue(2, -1))
            val rawBlock = ByteBuffer.allocate(6 + file.size)
                .put(1)
                .putInt(0)
                .put(0)
                .put(file)
                .array()
            rawReply(0x2c, 0x05, encryptedRawReply(rawBlock))

            decryptRequest(expect(0x2c, 0x06), expectedCounter = firstCounter + 3)
            rawReply(
                0x2c,
                0x06,
                encryptedReply(WatchFields().integer(127, 100000)),
            )
        }

        private fun serveEmptyFile(
            fileName: String,
            fileType: Int,
            dictionaryClass: Int,
            firstCounter: Int,
        ) {
            val request = decryptRequest(expect(0x2c, 0x01), expectedCounter = firstCounter)
            assertEquals(fileName, String(request.requireBytes(1), StandardCharsets.UTF_8))
            assertEquals(fileType, request.unsigned(2, -1))
            assertEquals(dictionaryClass, request.intValue(12, -1))
            rawReply(
                0x2c,
                0x01,
                encryptedReply(
                    WatchFields()
                        .put(1, fileName.toByteArray(StandardCharsets.UTF_8))
                        .number(2, fileType)
                        .number(3, 1)
                        .integer(4, 0),
                ),
            )
        }

        private fun pageCountReply(count: Int): WatchFields = WatchFields().put(
            0x81,
            WatchFields().put(2, ByteBuffer.allocate(2).putShort(count.toShort()).array())
                .encode(),
        )

        private fun expect(service: Int, command: Int): WatchFields {
            val packet = WatchWire.read(input)
            assertEquals(service, packet[0].toInt() and 0xff)
            assertEquals(command, packet[1].toInt() and 0xff)
            return WatchFields.parse(packet.copyOfRange(2, packet.size))
        }

        private fun decryptRequest(fields: WatchFields, expectedCounter: Int): WatchFields {
            return WatchFields.parse(decryptRawRequest(fields, expectedCounter))
        }

        private fun decryptRawRequest(fields: WatchFields, expectedCounter: Int): ByteArray {
            assertEquals(1, fields.unsigned(124, -1))
            val iv = fields.requireBytes(125)
            assertEquals(expectedCounter, ByteBuffer.wrap(iv, 12, 4).int)
            val clear = WatchCrypto.aes(
                false,
                false,
                sessionKey,
                iv,
                null,
                fields.requireBytes(126),
            )
            return clear
        }

        private fun encryptedReply(fields: WatchFields): WatchFields {
            return encryptedRawReply(fields.encode())
        }

        private fun encryptedRawReply(clear: ByteArray): WatchFields {
            val iv = ByteArray(16) { ((serverRandom++ * 17) and 0xff).toByte() }
            ByteBuffer.wrap(iv).putInt(12, ++serverCounter)
            val cipher = WatchCrypto.aes(
                true,
                false,
                sessionKey,
                iv,
                null,
                clear,
            )
            return WatchFields().number(124, 1).put(125, iv).put(126, cipher)
        }

        private fun trueSleepFile(): ByteArray {
            val startSeconds = (System.currentTimeMillis() / 1000L - 7200L).toInt()
            val details = ByteBuffer.allocate(8)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putInt(1800)
                .put(1)
                .put(byteArrayOf(0, 0, 0))
                .array()
            val sequenceLength = 32 + details.size
            return ByteBuffer.allocate(32 + sequenceLength)
                .putInt(32 + sequenceLength)
                .putInt(WatchTrueSleepParser.DICTIONARY_CLASS)
                .putShort(0)
                .putShort(1)
                .put(ByteArray(20))
                .putInt(startSeconds)
                .putInt(startSeconds + 1800)
                .put(1)
                .put(0)
                .putShort(0)
                .putInt(details.size)
                .put(ByteArray(16))
                .put(details)
                .array()
        }

        private fun workoutGpsFile(workoutStartSeconds: Int): ByteArray {
            val buffer = ByteBuffer.allocate(62 + 15 * 2)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            buffer.position(32)
            buffer.put(0)
            buffer.putInt(workoutStartSeconds)
            buffer.putDouble(121.0)
            buffer.putDouble(31.0)
            buffer.position(62)
            repeat(2) {
                val start = buffer.position()
                buffer.putShort(5)
                buffer.putShort(0)
                buffer.putFloat(0f)
                buffer.putFloat(0f)
                buffer.position(start + 14)
                buffer.put(0)
                buffer.position(start + 15)
            }
            return buffer.array()
        }

        private fun ecgFile(startSeconds: Int): ByteArray {
            val packageName = "hw.health.ecganalysis".toByteArray(StandardCharsets.UTF_8)
            val sampleCount = WatchEcgFileParser.SAMPLE_COUNT
            val recordSize = WatchEcgFileParser.RECORD_HEADER_BYTES + sampleCount * 4
            val total = WatchEcgFileParser.FILE_HEADER_BYTES +
                packageName.size + 1 + recordSize
            val output = ByteBuffer.allocate(total)
                .putInt(total)
                .putShort(WatchEcgFileParser.FILE_TYPE.toShort())
                .putShort(0)
                .put((packageName.size + 1).toByte())
                .put(ByteArray(23))
                .put(packageName)
                .put(0)
                .putInt(startSeconds)
                .putInt(startSeconds + WatchEcgFileParser.DURATION_SECONDS)
                .putInt(sampleCount * 4)
                .put(ByteArray(32).also { "1.2.3".toByteArray().copyInto(it) })
                .putInt(1)
                .putShort(72)
                .putShort(0)
                .putInt(0)
            repeat(sampleCount) { index ->
                output.putFloat(
                    when (index) {
                        0 -> 1_000_000f
                        1 -> -1_000_000f
                        else -> 0f
                    },
                )
            }
            return output.array()
        }

        private fun stressFile(): ByteArray {
            val start = (System.currentTimeMillis() / 1000L - 3600L).toInt()
            return ByteBuffer.allocate(48 + 66)
                .putLong((48 + 66).toLong())
                .putShort(0)
                .putShort(3)
                .put(ByteArray(36))
                .putInt(start)
                .putInt(start + 60)
                .putInt(0)
                .put(55)
                .put(ByteArray(5))
                .put(ByteArray(12 * 4))
                .array()
        }

        private fun serveDictionaryPing(firstCounter: Int): WatchFields {
            val ping = decryptRequest(expect(0x34, 0x01), expectedCounter = firstCounter)
            rawReply(
                0x34,
                0x01,
                encryptedReply(
                    WatchFields()
                        .number(1, WatchDictionaryWire.ACK)
                        .put(2, ping.requireBytes(2))
                        .put(3, DICTIONARY_WATCH)
                        .put(4, DICTIONARY_PING_SOURCE)
                        .integer(8, WatchDictionaryWire.AVAILABLE),
                ),
            )
            return ping
        }

        private fun serveDictionary(firstCounter: Int) {
            val ping = serveDictionaryPing(firstCounter)
            val config = decryptRequest(expect(0x37, 0x01), expectedCounter = firstCounter + 1)
            assertEquals("hw.health.emotion", String(config.requireBytes(1), StandardCharsets.UTF_8))
            assertEquals(
                "hw.watch.health.emotion",
                String(config.requireBytes(2), StandardCharsets.UTF_8),
            )
            var counter = firstCounter + 2
            var sequence = ping.unsigned(2, 0) + 1
            decryptRequest(expect(0x34, 0x01), expectedCounter = counter)
            rawReply(
                0x34,
                0x01,
                encryptedReply(WatchFields().number(1, WatchDictionaryWire.ACK)
                    .put(2, ByteBuffer.allocate(2).putShort(sequence.toShort()).array())
                    .put(3, DICTIONARY_WATCH).put(4, DICTIONARY_DATA_SOURCE)
                    .integer(8, WatchDictionaryWire.RECEIVED)),
            )
            // Earlier dictionary requests can leave acknowledgements queued ahead of the
            // asynchronous emotion page. They must not exhaust the page wait budget.
            repeat(8) { index ->
                rawReply(
                    0x34,
                    0x01,
                    encryptedReply(
                        WatchFields().number(1, WatchDictionaryWire.ACK)
                            .put(
                                2,
                                ByteBuffer.allocate(2).putShort((600 + index).toShort()).array(),
                            )
                            .put(3, DICTIONARY_WATCH)
                            .put(4, DICTIONARY_DATA_SOURCE)
                            .integer(8, WatchDictionaryWire.RECEIVED),
                    ),
                )
            }
            rawReply(0x34, 1, encryptedReply(dictionaryDataReply(501, WatchDictionaryMetric.EMOTION, 0.0)))
            counter++
            val ack = decryptRequest(expect(0x34, 0x01), expectedCounter = counter)
            assertEquals(501, ByteBuffer.wrap(ack.requireBytes(2)).short.toInt())
            counter++
            sequence++
            decryptRequest(expect(0x34, 0x01), expectedCounter = counter)
            rawReply(
                0x34,
                0x01,
                encryptedReply(
                    dictionaryDataReply(
                        sequence,
                        WatchDictionaryMetric.EMOTION,
                        0.0,
                        includeEntry = false,
                    ),
                ),
            )
            counter++
            decryptRequest(expect(0x34, 0x01), expectedCounter = counter)
            counter++
            sequence++
            for ((metric, value) in listOf(
                WatchDictionaryMetric.HRV to 54.0,
                WatchDictionaryMetric.WRIST_TEMPERATURE to 32.1,
                WatchDictionaryMetric.BODY_TEMPERATURE to 36.8,
            )) {
                decryptRequest(expect(0x34, 0x01), expectedCounter = counter)
                rawReply(
                    0x34,
                    0x01,
                    encryptedReply(dictionaryDataReply(sequence, metric, value)),
                )
                counter++
                decryptRequest(expect(0x34, 0x01), expectedCounter = counter)
                counter++
                sequence++
                decryptRequest(expect(0x34, 0x01), expectedCounter = counter)
                rawReply(
                    0x34,
                    0x01,
                    encryptedReply(
                        dictionaryDataReply(
                            sequence,
                            metric,
                            value,
                            includeEntry = false,
                        ),
                    ),
                )
                counter++
                decryptRequest(expect(0x34, 0x01), expectedCounter = counter)
                counter++
                sequence++
            }
        }

        private fun dictionaryDataReply(
            sequence: Int,
            metric: WatchDictionaryMetric,
            value: Double,
            includeEntry: Boolean = true,
        ): WatchFields {
            val now = System.currentTimeMillis() - 60_000L
            val values = ByteArrayOutputStream().also {
                val fields = if (metric == WatchDictionaryMetric.EMOTION) {
                    listOf(
                        500031195 to 3.0,
                        500031347 to 76.5,
                        500031842 to 41.25,
                    )
                } else if (metric == WatchDictionaryMetric.RINGS) {
                    listOf(300002578 to value)
                } else {
                    listOf(metric.valueType to value)
                }
                for ((type, raw) in fields) {
                    val rawValue = if (
                        metric == WatchDictionaryMetric.WRIST_TEMPERATURE ||
                        (metric == WatchDictionaryMetric.EMOTION && type == 500031347)
                    ) {
                        ByteBuffer.allocate(4).putFloat(raw.toFloat()).array()
                    } else {
                        ByteBuffer.allocate(8).putDouble(raw).array()
                    }
                    val valueItem = WatchFields()
                        .put(9, ByteBuffer.allocate(4).putInt(type).array())
                        .put(10, rawValue)
                        .encode()
                    record(it, 0x88, valueItem)
                }
            }.toByteArray()
            val entry = ByteArrayOutputStream().also {
                record(it, 0x05, ByteBuffer.allocate(8).putLong(now).array())
                record(it, 0x06, ByteBuffer.allocate(8).putLong(now).array())
                record(it, 0x0c, ByteBuffer.allocate(8).putLong(now).array())
                record(it, 0x87, values)
            }.toByteArray()
            val body = ByteArrayOutputStream().also {
                record(it, 0x01, byteArrayOf(1))
                record(it, 0x02, compactDictionary(metric.dictionary))
                if (includeEntry) {
                    val block = ByteArrayOutputStream().also {
                        record(it, 0x84, entry)
                    }.toByteArray()
                    record(it, 0x83, block)
                }
            }.toByteArray()
            return WatchFields()
                .number(1, WatchDictionaryWire.DATA)
                .put(2, ByteBuffer.allocate(2).putShort(sequence.toShort()).array())
                .put(3, DICTIONARY_WATCH)
                .put(4, DICTIONARY_DATA_SOURCE)
                .put(7, byteArrayOf(1) + body)
        }

        private fun compactDictionary(value: Int): ByteArray {
            val bytes = ByteBuffer.allocate(4).putInt(value).array()
            var offset = 0
            while (offset < bytes.size - 1 && bytes[offset].toInt() == 0) offset++
            return bytes.copyOfRange(offset, bytes.size)
        }

        private companion object {
            val DICTIONARY_WATCH = "hw.watch.health.filesync".toByteArray(StandardCharsets.UTF_8)
            val DICTIONARY_PING_SOURCE = "com.huawei.health".toByteArray(StandardCharsets.UTF_8)
            val DICTIONARY_DATA_SOURCE =
                "hw.unitedevice.datadictionarysync".toByteArray(StandardCharsets.UTF_8)
        }

        private fun rawReply(service: Int, command: Int, fields: WatchFields) {
            val packet = WatchCrypto.concat(
                byteArrayOf((service and 0xff).toByte(), (command and 0xff).toByte()),
                fields.encode(),
            )
            WatchWire.write(output, 244, packet)
        }

        private fun record(output: ByteArrayOutputStream, tag: Int, value: ByteArray) {
            output.write(tag)
            val length = value.size
            if (length >= 16384) output.write(0x80 or (length ushr 14))
            if (length >= 128) output.write(0x80 or ((length ushr 7) and 0x7f))
            output.write(length and 0x7f)
            output.write(value)
        }

        private fun handshakeReply(payload: JSONObject): WatchFields = WatchFields()
            .number(4, 0)
            .put(
                1,
                JSONObject().put("payload", payload)
                    .toString().toByteArray(StandardCharsets.UTF_8),
            )
    }
}
