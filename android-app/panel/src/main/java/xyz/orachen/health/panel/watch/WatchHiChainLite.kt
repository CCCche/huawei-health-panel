package xyz.orachen.health.panel.watch

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException

internal enum class WatchAuthenticationProtocol(
    val id: String,
    val label: String,
) {
    HICHAIN("hichain", "HiChain"),
    HICHAIN_LITE("hichain_lite", "HiChain Lite"),
}

/**
 * Chooses the authentication family only from the watch's explicit 0x33 reply.
 *
 * Device type 4 uses an XOR mask in its reply. Other families report the selected family in
 * field 2 (or select HiChain by returning field 1 = 1 without field 2).
 */
internal object WatchAuthenticationNegotiation {
    fun resolve(reply: WatchFields): WatchAuthenticationProtocol {
        if (reply.resultCode() >= 0) {
            throw WatchProtocolException("设备拒绝认证协商（返回码 ${reply.resultCode()}）")
        }
        val mode = reply.unsigned(1, -1)
        var selected = if (mode == 1) 100000 else -1
        val mask = if (mode == 4) 4 else 0
        if (reply.has(2)) {
            val reported = reply.unsigned(2, -1)
            selected = if (mask == 0) reported else reported xor mask
        }
        return when {
            selected == 100000 ||
                (selected xor 1) == 4 ||
                (selected xor 2) == 4 -> WatchAuthenticationProtocol.HICHAIN

            selected == 1 || selected == 2 -> WatchAuthenticationProtocol.HICHAIN_LITE
            else -> throw WatchProtocolException(
                "设备要求尚未适配的认证方式（模式 $mode，认证类型 $selected）",
            )
        }
    }
}

internal data class WatchSyntheticLegacyAddress(
    val text: String,
    val serial: ByteArray,
)

internal fun syntheticLegacyAddress(phoneIdentifier: ByteArray): WatchSyntheticLegacyAddress {
    val suffix = WatchCrypto.hex(WatchCrypto.sha256(phoneIdentifier)).takeLast(6)
    return WatchSyntheticLegacyAddress(
        text = "FF:FF:FF:${suffix.substring(0, 2)}:${suffix.substring(2, 4)}:" +
            suffix.substring(4, 6),
        serial = suffix.toByteArray(StandardCharsets.UTF_8),
    )
}

/**
 * Generates the IVs used after authentication. Legacy devices keep the counter supplied by the
 * BondParams exchange and advance it for Bond and every encrypted command.
 */
internal class WatchIvGenerator(
    private val deviceType: Int,
    initialCounter: Long,
    private val random: WatchRandomSource,
) {
    private var counter = initialCounter and 0xffffffffL

    fun resetCounter(value: Long) {
        counter = value and 0xffffffffL
    }

    fun next(): ByteArray {
        val iv = random(16)
        if (iv.size != 16) throw WatchProtocolException("无法生成会话加密随机数")
        if (deviceType != 4) {
            counter = if (counter == 0xffffffffL) 1L else (counter + 1L) and 0xffffffffL
            ByteBuffer.wrap(iv).putInt(12, counter.toInt())
        }
        return iv
    }
}

internal object WatchHiChainLiteCrypto {
    private val challengeMessage = byteArrayOf(0x01, 0x00)
    private val responseMessage = byteArrayOf(0x01, 0x10)

    fun decryptPin(
        response: WatchFields,
        authVersion: Int,
        encryptMethod: Int,
    ): ByteArray {
        val encrypted = response.requireBytes(1)
        val iv = response.requireBytes(2)
        if (iv.size != 16) throw WatchProtocolException("设备返回的配对数据 IV 长度异常")
        val clear = try {
            WatchCrypto.aes(
                encrypt = false,
                gcm = encryptMethod == 1,
                key = digestSecret(authVersion),
                iv = iv,
                additionalData = null,
                input = encrypted,
            )
        } catch (_: GeneralSecurityException) {
            throw WatchAuthenticationException("无法验证设备返回的配对数据")
        }
        if (clear.isEmpty()) throw WatchProtocolException("设备没有提供配对确认数据")
        return clear
    }

    fun challenge(
        authVersion: Int,
        authAlgorithm: Int,
        pairingKey: ByteArray,
        nonce: ByteArray,
    ): ByteArray = digest(
        authVersion,
        authAlgorithm,
        pairingKey,
        challengeMessage,
        nonce,
    )

    fun response(
        authVersion: Int,
        authAlgorithm: Int,
        pairingKey: ByteArray,
        nonce: ByteArray,
    ): ByteArray = digest(
        authVersion,
        authAlgorithm,
        pairingKey,
        responseMessage,
        nonce,
    )

    private fun digest(
        authVersion: Int,
        authAlgorithm: Int,
        pairingKey: ByteArray,
        message: ByteArray,
        nonce: ByteArray,
    ): ByteArray {
        val keyHash = WatchCrypto.sha256(
            WatchCrypto.hex(pairingKey).toByteArray(StandardCharsets.UTF_8),
        )
        val secret = digestSecret(authVersion)
        for (index in secret.indices) {
            secret[index] = (secret[index].toInt() xor keyHash[index].toInt()).toByte()
        }
        val material = WatchCrypto.concat(secret, message)
        val step = if (authAlgorithm == 1) {
            WatchCrypto.pbkdf2Sha256(
                password = WatchCrypto.hex(material).toByteArray(StandardCharsets.UTF_8),
                salt = WatchCrypto.hex(nonce).toByteArray(StandardCharsets.UTF_8),
                iterations = 1000,
                outputBits = 256,
            )
        } else {
            WatchCrypto.hmacSha256(material, nonce)
        }
        return WatchCrypto.concat(WatchCrypto.hmacSha256(step, nonce), step)
    }

    private fun digestSecret(authVersion: Int): ByteArray = when (authVersion) {
        1, 4 -> WatchProtocolConstants.DIGEST_SECRET_V1.copyOf()
        3 -> WatchProtocolConstants.DIGEST_SECRET_V3.copyOf()
        else -> throw WatchProtocolException("尚未适配 HiChain Lite 认证版本 $authVersion")
    }
}

internal data class WatchHiChainLiteSession(
    val sessionKey: ByteArray,
    val createdBinding: Boolean,
)

/**
 * Independent implementation of the legacy Huawei challenge-response flow used by HiChain Lite.
 * It never imports an auth key or pairing record from Huawei Health or another application.
 */
internal class WatchHiChainLite(
    private val exchange: WatchExchange,
    private val savedBinding: ByteArray?,
    private val phoneIdentifier: ByteArray,
    private val serverNonce: ByteArray,
    private val authVersion: Int,
    private val authAlgorithm: Int,
    private val encryptMethod: Int,
    private val ivGenerator: WatchIvGenerator,
    private val random: WatchRandomSource,
) {
    fun run(): WatchHiChainLiteSession {
        if (authVersion !in setOf(1, 3, 4)) {
            throw WatchProtocolException("尚未适配 HiChain Lite 认证版本 $authVersion")
        }
        if (authAlgorithm !in setOf(0, 1)) {
            throw WatchProtocolException("尚未适配 HiChain Lite 摘要算法 $authAlgorithm")
        }
        if (encryptMethod !in setOf(0, 1)) {
            throw WatchProtocolException("尚未适配 HiChain Lite 加密方式 $encryptMethod")
        }
        if (serverNonce.size != 16) {
            throw WatchProtocolException("HiChain Lite 握手缺少 16 字节随机数")
        }
        if (savedBinding != null && savedBinding.size !in setOf(16, 32)) {
            throw WatchAuthenticationException("本应用保存的旧设备绑定记录长度异常")
        }

        val pinReply = exchange.call(
            0x2c,
            WatchFields().put(1),
            "等待设备确认配对（如设备出现提示，请在设备上确认）",
        )
        val pairingKey = WatchHiChainLiteCrypto.decryptPin(
            pinReply,
            authVersion,
            encryptMethod,
        )
        val createdBinding = savedBinding == null
        val sessionKey = savedBinding?.copyOf() ?: random(16).also {
            if (it.size != 16) throw WatchProtocolException("无法生成本应用的设备绑定密钥")
        }
        val clientNonce = random(16).also {
            if (it.size != 16) throw WatchProtocolException("无法生成认证随机数")
        }
        val nonce = WatchCrypto.concat(serverNonce, clientNonce)
        val digest = WatchHiChainLiteCrypto.challenge(
            authVersion,
            authAlgorithm,
            pairingKey,
            nonce,
        )
        val versionAndNonce = ByteBuffer.allocate(2 + clientNonce.size)
            .putShort(authVersion.toShort())
            .put(clientNonce)
            .array()
        val challengeReply = exchange.call(
            0x13,
            WatchFields()
                .put(1, digest.copyOfRange(0, 32))
                .put(2, versionAndNonce)
                .number(3, authAlgorithm),
            "旧设备挑战认证",
        )
        val expected = WatchHiChainLiteCrypto.response(
            authVersion,
            authAlgorithm,
            pairingKey,
            nonce,
        ).copyOfRange(0, 32)
        if (!WatchCrypto.same(expected, challengeReply.bytesOrEmpty(1))) {
            throw WatchAuthenticationException("设备挑战应答校验失败")
        }

        val address = syntheticLegacyAddress(phoneIdentifier)
        val bondParameters = exchange.call(
            0x0f,
            WatchFields()
                .put(1)
                .put(3, address.serial)
                .number(4, 2)
                .put(5)
                .put(7, address.text.toByteArray(StandardCharsets.UTF_8))
                .put(9),
            "读取旧设备绑定参数",
        )
        ivGenerator.resetCounter(unsignedCounter(bondParameters))
        val bondIv = ivGenerator.next()
        val encryptedSessionKey = try {
            WatchCrypto.aes(
                encrypt = true,
                gcm = encryptMethod == 1,
                key = digest.copyOfRange(32, 48),
                iv = bondIv,
                additionalData = null,
                input = sessionKey,
            )
        } catch (_: GeneralSecurityException) {
            throw WatchAuthenticationException("无法加密本应用保存的旧设备绑定")
        }
        val bondReply = exchange.call(
            0x0e,
            WatchFields()
                .put(1)
                .number(3, 0)
                .put(5, address.serial)
                .put(6, encryptedSessionKey)
                .put(7, bondIv),
            "提交本应用的旧设备独立绑定",
        )
        if (bondReply.has(127) && bondReply.resultCode() != 100000) {
            throw WatchAuthenticationException(
                "设备未接受本应用的独立绑定（返回码 ${bondReply.resultCode()}）",
            )
        }
        return WatchHiChainLiteSession(
            sessionKey = sessionKey,
            createdBinding = createdBinding,
        )
    }

    private fun unsignedCounter(fields: WatchFields): Long {
        val raw = fields.bytesOrEmpty(9)
        if (raw.isEmpty()) return 0L
        if (raw.size != 4) throw WatchProtocolException("旧设备返回的加密计数器长度异常")
        return ByteBuffer.wrap(raw).int.toLong() and 0xffffffffL
    }
}
