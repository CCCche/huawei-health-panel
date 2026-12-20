package xyz.orachen.health.panel.watch

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface WatchIdentity {
    fun phoneIdentifier(): ByteArray
    fun binding(): ByteArray?
    fun saveBinding(value: ByteArray)
}

/**
 * Health Panel's own watch identity. It uses a separate key alias and preference file from
 * WatchLink and never reads Huawei Health's database or signing material.
 */
internal class WatchBindingStore(
    context: Context,
    deviceAddress: String,
) : WatchIdentity {
    private companion object {
        const val PREFERENCES = "health_panel_watch_bindings"
        const val KEY_ALIAS = "HealthPanel.Watch.Binding.v1"
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
    }

    private val preferences =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val recordName: String
    private val secretKey: SecretKey

    init {
        val normalizedAddress = deviceAddress.trim().uppercase(Locale.ROOT)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalizedAddress.toByteArray(StandardCharsets.UTF_8))
        recordName = WatchCrypto.hex(digest)
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(KEY_ALIAS)) {
            val generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                "AndroidKeyStore",
            )
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            generator.generateKey()
        }
        secretKey = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            ?: throw WatchProtocolException("无法打开本应用的手表绑定密钥")
    }

    @Synchronized
    override fun phoneIdentifier(): ByteArray {
        val stored = preferences.getString("$recordName.phone", null)
            ?: WatchCrypto.hex(WatchCrypto.random(16)).also { created ->
                if (!preferences.edit().putString("$recordName.phone", created).commit()) {
                    throw WatchProtocolException("无法保存本应用的手表身份标识")
                }
            }
        // The protocol carries the 32-character hexadecimal display form, not its 16 decoded bytes.
        return stored.toByteArray(StandardCharsets.UTF_8)
    }

    @Synchronized
    override fun binding(): ByteArray? {
        val encoded = preferences.getString(recordName, null) ?: return null
        val encrypted = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            throw WatchAuthenticationException("本应用的手表绑定记录已损坏")
        }
        if (encrypted.size < IV_BYTES + TAG_BYTES + 16) {
            throw WatchAuthenticationException("本应用的手表绑定记录不完整")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            secretKey,
            GCMParameterSpec(128, encrypted, 0, IV_BYTES),
        )
        cipher.updateAAD(recordName.toByteArray(StandardCharsets.UTF_8))
        return try {
            cipher.doFinal(encrypted, IV_BYTES, encrypted.size - IV_BYTES)
        } catch (_: GeneralSecurityException) {
            throw WatchAuthenticationException("本应用的手表绑定记录无法解密")
        }
    }

    @Synchronized
    override fun saveBinding(value: ByteArray) {
        if (value.size !in setOf(16, 32)) {
            throw WatchProtocolException("手表返回了不支持的绑定数据长度")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        cipher.updateAAD(recordName.toByteArray(StandardCharsets.UTF_8))
        val encrypted = WatchCrypto.concat(cipher.iv, cipher.doFinal(value))
        val encoded = Base64.getEncoder().withoutPadding().encodeToString(encrypted)
        if (!preferences.edit().putString(recordName, encoded).commit()) {
            throw WatchProtocolException("无法保存本应用的手表绑定记录")
        }
    }

    /**
     * Forgets only HP's local pairing record and rotates HP's local peer identifier.
     * The watch, Huawei Health accounts and other applications' data are left untouched.
     */
    @Synchronized
    fun clearForRebind() {
        if (!preferences.edit()
                .remove(recordName)
                .remove("$recordName.phone")
                .commit()
        ) {
            throw WatchProtocolException("无法清除本应用保存的旧手表绑定")
        }
    }
}
