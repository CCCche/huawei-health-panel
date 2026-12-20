package xyz.orachen.health.panel.watch

import org.json.JSONException
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

internal fun interface WatchExchange {
    fun call(command: Int, fields: WatchFields, stage: String): WatchFields
}

/**
 * Mutual authentication used after negotiation of the Huawei watch session.
 *
 * On first use the watch returns the binding secret. On reconnects that saved secret is used only
 * to authenticate a fresh session key; the binding itself never travels over Bluetooth again.
 */
internal class WatchHiChain(
    private val exchange: WatchExchange,
    private val localIdentity: ByteArray,
    private val creatingBinding: Boolean,
    private val random: WatchRandomSource = WatchCrypto.random,
    private val requestId: Long = System.currentTimeMillis(),
) {
    fun run(savedSecret: ByteArray): ByteArray {
        val operation = if (creatingBinding) 1 else 2
        val localSalt = random(16)
        val seed = random(32)
        val zero = ByteArray(4)
        val start = JSONObject()
            .put("isoSalt", WatchCrypto.hex(localSalt))
            .put("peerAuthId", WatchCrypto.hex(localIdentity))
            .put("operationCode", operation)
            .put("seed", WatchCrypto.hex(seed))
            .put("peerUserType", 0)
        if (!creatingBinding) {
            start.put("pkgName", "com.huawei.devicegroupmanage")
                .put("serviceType", WatchProtocolConstants.GROUP_ID)
                .put("keyLength", 32)
        }

        val firstReply = step(1, start, last = false)
            ?: throw WatchProtocolException("设备没有返回认证数据")
        val peerIdentity = WatchCrypto.decodeHex(firstReply.getString("peerAuthId"))
        val peerSalt = WatchCrypto.decodeHex(firstReply.getString("isoSalt"))
        if (peerSalt.size != 16) {
            throw WatchProtocolException("设备返回的认证随机数长度异常")
        }
        val pairingKey = WatchCrypto.hmacSha256(savedSecret, seed)
        val peerProof = WatchCrypto.hmacSha256(
            pairingKey,
            peerSalt,
            localSalt,
            localIdentity,
            peerIdentity,
        )
        if (!WatchCrypto.same(
                peerProof,
                WatchCrypto.decodeHex(firstReply.getString("token")),
            )
        ) {
            throw WatchAuthenticationException("设备身份校验失败，请检查本应用保存的绑定")
        }

        val secondReply = step(
            2,
            JSONObject()
                .put("peerAuthId", WatchCrypto.hex(localIdentity))
                .put(
                    "token",
                    WatchCrypto.hex(
                        WatchCrypto.hmacSha256(
                            pairingKey,
                            localSalt,
                            peerSalt,
                            peerIdentity,
                            localIdentity,
                        ),
                    ),
                ),
            last = false,
        ) ?: throw WatchProtocolException("设备没有返回认证回执")
        if (!WatchCrypto.same(
                WatchCrypto.hmacSha256(pairingKey, zero),
                WatchCrypto.decodeHex(secondReply.getString("returnCodeMac")),
            )
        ) {
            throw WatchAuthenticationException("设备配对回执校验失败")
        }

        val salts = WatchCrypto.concat(localSalt, peerSalt)
        val sessionKey = WatchCrypto.deriveKey(
            pairingKey,
            salts,
            "hichain_iso_session_key",
        )
        val result: ByteArray
        if (creatingBinding) {
            val challenge = random(16)
            val iv = random(12)
            val encryptedChallenge = WatchCrypto.aes(
                encrypt = true,
                gcm = true,
                key = sessionKey,
                iv = iv,
                additionalData = "hichain_iso_exchange".toByteArray(StandardCharsets.UTF_8),
                input = challenge,
            )
            val thirdReply = step(
                3,
                JSONObject()
                    .put("nonce", WatchCrypto.hex(iv))
                    .put("encData", WatchCrypto.hex(encryptedChallenge)),
                last = false,
            ) ?: throw WatchProtocolException("设备没有返回绑定数据")
            result = WatchCrypto.aes(
                encrypt = false,
                gcm = true,
                key = sessionKey,
                iv = WatchCrypto.decodeHex(thirdReply.getString("nonce")),
                additionalData = challenge,
                input = WatchCrypto.decodeHex(thirdReply.getString("encAuthToken")),
            )
            if (result.size != 32 && result.size != 16) {
                throw WatchProtocolException("设备返回了不支持的绑定数据长度")
            }
        } else {
            result = WatchCrypto.deriveKey(
                sessionKey,
                salts,
                "hichain_return_key",
            )
        }

        val iv = random(12)
        val encryptedResult = WatchCrypto.aes(
            encrypt = true,
            gcm = true,
            key = sessionKey,
            iv = iv,
            additionalData = "hichain_iso_result".toByteArray(StandardCharsets.UTF_8),
            input = zero,
        )
        step(
            if (creatingBinding) 4 else 3,
            JSONObject()
                .put("nonce", WatchCrypto.hex(iv))
                .put("operationCode", operation)
                .put("encResult", WatchCrypto.hex(encryptedResult)),
            last = true,
        )
        return result
    }

    private fun step(number: Int, payload: JSONObject, last: Boolean): JSONObject? {
        val operation = if (creatingBinding) 1 else 2
        val message = if (creatingBinding) number else number or 16
        payload.put(
            "version",
            JSONObject()
                .put("minVersion", "1.0.0")
                .put("currentVersion", "2.0.16"),
        )
        val body = JSONObject()
            .put("authForm", 0)
            .put("payload", payload)
            .put("groupAndModuleVersion", "2.0.1")
            .put("message", message)
        if (creatingBinding) {
            val identity = String(localIdentity, StandardCharsets.UTF_8)
            body.put("requestId", requestId.toString())
                .put("groupId", WatchProtocolConstants.GROUP_ID)
                .put("groupName", "health_group_name")
                .put("groupOp", 2)
                .put("groupType", 256)
                .put("peerDeviceId", identity)
                .put("connDeviceId", identity)
                .put("appId", "com.huawei.health")
                .put("ownerName", "")
        } else if (!last) {
            body.put("isDeviceLevel", false)
        }

        val request = WatchFields()
            .put(1, body.toString().toByteArray(StandardCharsets.UTF_8))
            .number(2, operation)
            .put(3, ByteBuffer.allocate(8).putLong(requestId).array())
        val stageName = if (creatingBinding) {
            "首次绑定第 $number 步"
        } else {
            "会话认证第 $number 步"
        }
        val response = exchange.call(
            0x28,
            request,
            (if (creatingBinding) "首次配对，请在设备上确认 " else "会话认证 ") + number,
        )
        val responseType = response.unsigned(4, -1)
        if (last) {
            if (responseType <= 0) {
                throw WatchProtocolException("设备没有确认认证完成（类型 $responseType）")
            }
            return null
        }
        if (responseType != 0) {
            throw WatchProtocolException("设备认证应答类型异常：$responseType")
        }
        try {
            val root = JSONObject(String(response.requireBytes(1), StandardCharsets.UTF_8))
            val reply = root.optJSONObject("payload")
                ?: throw WatchProtocolException("设备认证应答缺少 payload")
            val errorCode = reply.optInt("errorCode", 0)
            if (errorCode != 0) {
                throw WatchAuthenticationException(
                    "设备拒绝 $stageName，错误码 $errorCode",
                )
            }
            return reply
        } catch (error: JSONException) {
            throw WatchProtocolException("设备认证应答不是有效 JSON")
        }
    }
}
