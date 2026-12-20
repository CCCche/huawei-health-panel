package xyz.orachen.health.panel.watch

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal typealias WatchRandomSource = (Int) -> ByteArray

internal object WatchCrypto {
    private val secureRandom = SecureRandom()
    private val hexDigits = "0123456789ABCDEF".toCharArray()

    val random: WatchRandomSource = { size ->
        require(size >= 0)
        ByteArray(size).also(secureRandom::nextBytes)
    }

    fun hex(bytes: ByteArray): String {
        val result = CharArray(bytes.size * 2)
        for (index in bytes.indices) {
            val value = bytes[index].toInt() and 0xff
            result[index * 2] = hexDigits[value ushr 4]
            result[index * 2 + 1] = hexDigits[value and 0x0f]
        }
        return String(result)
    }

    fun decodeHex(text: String): ByteArray {
        if (text.isEmpty() || text.length > 2048 || text.length % 2 != 0) {
            throw WatchProtocolException("认证数据的十六进制长度异常")
        }
        val result = ByteArray(text.length / 2)
        for (index in result.indices) {
            val high = text[index * 2].digitToIntOrNull(16)
            val low = text[index * 2 + 1].digitToIntOrNull(16)
            if (high == null || low == null) {
                throw WatchProtocolException("认证数据不是有效的十六进制")
            }
            result[index] = ((high shl 4) or low).toByte()
        }
        return result
    }

    fun concat(vararg values: ByteArray): ByteArray {
        val result = ByteArray(values.sumOf { it.size })
        var offset = 0
        for (value in values) {
            value.copyInto(result, offset)
            offset += value.size
        }
        return result
    }

    fun sha256(vararg data: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in data) digest.update(part)
        return digest.digest()
    }

    fun hmacSha256(key: ByteArray, vararg data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        for (part in data) mac.update(part)
        return mac.doFinal()
    }

    fun pbkdf2Sha256(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        outputBits: Int,
    ): ByteArray {
        val spec = PBEKeySpec(
            String(password, StandardCharsets.UTF_8).toCharArray(),
            salt,
            iterations,
            outputBits,
        )
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec)
                .encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun deriveKey(key: ByteArray, salt: ByteArray, label: String): ByteArray {
        val extracted = hmacSha256(salt, key)
        return hmacSha256(
            extracted,
            label.toByteArray(StandardCharsets.UTF_8),
            byteArrayOf(1),
        )
    }

    fun aes(
        encrypt: Boolean,
        gcm: Boolean,
        key: ByteArray,
        iv: ByteArray,
        additionalData: ByteArray?,
        input: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance(
            if (gcm) "AES/GCM/NoPadding" else "AES/CBC/PKCS5Padding",
        )
        val mode = if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE
        val secret = SecretKeySpec(key, "AES")
        if (gcm) {
            cipher.init(mode, secret, GCMParameterSpec(128, iv))
        } else {
            cipher.init(mode, secret, IvParameterSpec(iv))
        }
        if (additionalData != null) cipher.updateAAD(additionalData)
        return cipher.doFinal(input)
    }

    fun pairingSecret(
        pin: WatchFields,
        version: Int,
        useGcm: Boolean,
    ): ByteArray {
        val key = when (version) {
            1, 4 -> WatchProtocolConstants.DIGEST_SECRET_V1
            2 -> WatchProtocolConstants.DIGEST_SECRET_V2
            3 -> WatchProtocolConstants.DIGEST_SECRET_V3
            else -> throw WatchProtocolException("不支持的认证版本 $version")
        }
        val clear = aes(
            encrypt = false,
            gcm = useGcm,
            key = key,
            iv = pin.requireBytes(2),
            additionalData = null,
            input = pin.requireBytes(1),
        )
        if (clear.isEmpty()) throw WatchProtocolException("手表未提供配对确认数据")
        return MessageDigest.getInstance("SHA-256")
            .digest(hex(clear).toByteArray(StandardCharsets.UTF_8))
    }

    fun same(left: ByteArray, right: ByteArray): Boolean =
        MessageDigest.isEqual(left, right)
}

internal object WatchProtocolConstants {
    val HUAWEI_RFCOMM_UUID: java.util.UUID =
        java.util.UUID.fromString("82ff3820-8411-400c-b85a-55bdb32cf060")
    const val GROUP_ID = "7B0BC0CBCE474F6C238D9661C63400B797B166EA7849B3A370FC73A9A236E989"

    val DIGEST_SECRET_V1 = byteArrayOf(
        0x70, 0xfb.toByte(), 0x6c, 0x24,
        0x03, 0x5f, 0xdb.toByte(), 0x55,
        0x2f, 0x38, 0x89.toByte(), 0x8a.toByte(),
        0xee.toByte(), 0xde.toByte(), 0x3f, 0x69,
    )
    val DIGEST_SECRET_V2 = byteArrayOf(
        0x93.toByte(), 0xac.toByte(), 0xde.toByte(), 0xf7.toByte(),
        0x6a, 0xcb.toByte(), 0x09, 0x85.toByte(),
        0x7d, 0xbf.toByte(), 0xe5.toByte(), 0x26,
        0x1a, 0xab.toByte(), 0xcd.toByte(), 0x78,
    )
    val DIGEST_SECRET_V3 = byteArrayOf(
        0x9c.toByte(), 0x27, 0x63, 0xa9.toByte(),
        0xcc.toByte(), 0xe1.toByte(), 0x34, 0x76,
        0x6d, 0xe3.toByte(), 0xff.toByte(), 0x61,
        0x18, 0x20, 0x05, 0x53,
    )
}
