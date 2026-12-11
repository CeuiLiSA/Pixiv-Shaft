package ceui.pixiv.qrlogin

import androidx.annotation.Keep
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import okio.ByteString

@Keep
data class QrPortableUser(
    val id: Long,
    val name: String? = null,
    val account: String? = null,
    val is_premium: Boolean? = null,
    val x_restrict: Int? = null,
    val mail_address: String? = null,
    val is_login: Boolean = true,
    val lastTokenTime: Long = 0L,
)

/**
 * 与 iOS `PortablePixivAccount` 完全同构的跨端账号载体：只含最小登录态字段，
 * 不含本地密码/设备临时字段。
 */
@Keep
data class QrPortableAccount(
    val access_token: String,
    val refresh_token: String,
    val expires_in: Int,
    val token_type: String,
    val scope: String,
    val user: QrPortableUser,
) {
    fun toAccountResponse(
        expectedUid: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): AccountResponse? {
        val accessToken = access_token.trim()
        val refreshToken = refresh_token.trim()
        if (user.id <= 0L || accessToken.isEmpty() || refreshToken.isEmpty()) return null
        if (expectedUid != null && expectedUid > 0L && user.id != expectedUid) return null
        val tokenTime = user.lastTokenTime.takeIf { it > 0L } ?: nowMs
        return AccountResponse(
            access_token = accessToken,
            refresh_token = refreshToken,
            expires_in = expires_in.coerceAtLeast(0),
            token_type = token_type.takeIf { it.isNotBlank() } ?: "bearer",
            scope = scope,
            user = User(
                id = user.id,
                user_id = user.id,
                name = user.name.orEmpty(),
                account = user.account.orEmpty(),
                is_premium = user.is_premium,
                x_restrict = user.x_restrict,
                mail_address = user.mail_address,
                is_login = true,
                lastTokenTime = tokenTime,
            ),
        )
    }

    companion object {
        fun fromAccountResponse(
            account: AccountResponse,
            nowMs: Long = System.currentTimeMillis(),
        ): QrPortableAccount? {
            val user = account.user ?: return null
            val accessToken = account.access_token?.trim().orEmpty()
            val refreshToken = account.refresh_token?.trim().orEmpty()
            if (user.id <= 0L || accessToken.isEmpty() || refreshToken.isEmpty()) return null
            val tokenTime = user.lastTokenTime.takeIf { it > 0L } ?: nowMs
            return QrPortableAccount(
                access_token = accessToken,
                refresh_token = refreshToken,
                expires_in = (account.expires_in ?: 3600).coerceAtLeast(0),
                token_type = account.token_type?.takeIf { it.isNotBlank() } ?: "bearer",
                scope = account.scope.orEmpty(),
                user = QrPortableUser(
                    id = user.id,
                    name = user.name,
                    account = user.account,
                    is_premium = user.is_premium,
                    x_restrict = user.x_restrict,
                    mail_address = user.mail_address,
                    is_login = true,
                    lastTokenTime = tokenTime,
                ),
            )
        }
    }
}

@Keep
data class QrLoginPayload(
    val v: Int = 1,
    val account: QrPortableAccount,
    val autoCloudSync: Boolean = true,
    val cloudSyncPending: Boolean = false,
    val sourcePlatform: String = "android",
    val sourceDeviceName: String = "",
)

@Keep
data class EncryptedQrPayload(
    val scannerPublicKey: String,
    val ciphertext: String,
    val iv: String,
    val tag: String,
)

/**
 * 扫码 / PIN 登录端到端加密（NIST P-256 ECDH + RFC 5869 HKDF-SHA256 + AES-256-GCM）。
 *
 * - 公钥编码：65 字节 X9.63 非压缩点（`0x04 || X(32) || Y(32)`）无填充 Base64URL。
 * - 密钥派生：`salt = SHA-256("shaft-qr-login:1:" + sessionId)`，
 *   `info = UTF-8("shaft-qr-login:1:payload:") || targetPubRaw(65) || scannerPubRaw(65)`。
 * - AAD：`UTF-8("shaft-qr-login:1:" + sessionId)`，IV 为 12 字节随机值，Auth Tag 为 16 字节。
 *
 * 与 iOS CryptoKit (`P256.KeyAgreement` + `HKDF<SHA256>` + `AES.GCM.SealedBox`) 字节级互通。
 */
object QrLoginCrypto {
    private const val CURVE_NAME = "secp256r1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val UNCOMPRESSED_PUBKEY_BYTES = 65
    private const val COORDINATE_BYTES = 32
    private const val AES_KEY_BYTES = 32
    private const val IV_BYTES = 12
    private const val TAG_BYTES = 16
    private const val TAG_BITS = TAG_BYTES * 8

    private val secureRandom = SecureRandom()
    internal val gson: Gson = GsonBuilder().disableHtmlEscaping().create()

    private val p256Params: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec(CURVE_NAME))
        }.getParameterSpec(ECParameterSpec::class.java)
    }

    fun generateP256KeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(CURVE_NAME), secureRandom)
        return generator.generateKeyPair()
    }

    fun encodePublicKeyX963(publicKey: ECPublicKey): ByteArray {
        val w = publicKey.w
        val x = toUnsigned32Bytes(w.affineX)
        val y = toUnsigned32Bytes(w.affineY)
        val out = ByteArray(UNCOMPRESSED_PUBKEY_BYTES)
        out[0] = 0x04
        System.arraycopy(x, 0, out, 1, COORDINATE_BYTES)
        System.arraycopy(y, 0, out, 1 + COORDINATE_BYTES, COORDINATE_BYTES)
        return out
    }

    fun decodePublicKeyX963(raw: ByteArray): ECPublicKey {
        require(raw.size == UNCOMPRESSED_PUBKEY_BYTES && raw[0] == 0x04.toByte()) {
            "Invalid P-256 uncompressed public key"
        }
        val x = BigInteger(1, raw.copyOfRange(1, 1 + COORDINATE_BYTES))
        val y = BigInteger(1, raw.copyOfRange(1 + COORDINATE_BYTES, UNCOMPRESSED_PUBKEY_BYTES))
        validatePointOnP256(x, y)
        val keyFactory = KeyFactory.getInstance("EC")
        return keyFactory.generatePublic(ECPublicKeySpec(ECPoint(x, y), p256Params)) as ECPublicKey
    }

    fun decodePublicKeyBase64Url(encoded: String): Pair<ByteArray, ECPublicKey> {
        val raw = QrLoginCode.decodeBase64UrlExact(encoded, UNCOMPRESSED_PUBKEY_BYTES)?.toByteArray()
            ?: throw IllegalArgumentException("Invalid P-256 public key encoding")
        return raw to decodePublicKeyX963(raw)
    }

    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun verifyTargetPublicKeyHash(targetPublicKeyBase64Url: String, expectedHash: ByteString): Boolean {
        val raw = QrLoginCode.decodeBase64UrlExact(targetPublicKeyBase64Url, UNCOMPRESSED_PUBKEY_BYTES)?.toByteArray()
            ?: return false
        return MessageDigest.isEqual(sha256(raw), expectedHash.toByteArray())
    }

    fun aadFor(sessionId: String): ByteArray =
        "${QrLoginCode.PROTOCOL}:$sessionId".toByteArray(StandardCharsets.UTF_8)

    fun encryptPayloadForTarget(
        sessionId: String,
        targetPublicKeyBase64Url: String,
        payload: QrLoginPayload,
        scannerKeyPairOverride: KeyPair? = null,
        ivOverride: ByteArray? = null,
    ): EncryptedQrPayload {
        val jsonBytes = gson.toJson(payload).toByteArray(StandardCharsets.UTF_8)
        return encryptForTarget(
            sessionId = sessionId,
            targetPublicKeyBase64Url = targetPublicKeyBase64Url,
            plaintext = jsonBytes,
            scannerKeyPairOverride = scannerKeyPairOverride,
            ivOverride = ivOverride,
        )
    }

    fun encryptForTarget(
        sessionId: String,
        targetPublicKeyBase64Url: String,
        plaintext: ByteArray,
        scannerKeyPairOverride: KeyPair? = null,
        ivOverride: ByteArray? = null,
    ): EncryptedQrPayload {
        val (targetPubRaw, targetPubKey) = decodePublicKeyBase64Url(targetPublicKeyBase64Url)
        val scannerPair = scannerKeyPairOverride ?: generateP256KeyPair()
        val scannerPubRaw = encodePublicKeyX963(scannerPair.public as ECPublicKey)
        val sharedSecret = computeEcdhSecret(scannerPair.private, targetPubKey)
        val aesKey = deriveAesKey(sessionId, sharedSecret, targetPubRaw, scannerPubRaw)

        val iv = ivOverride?.also { require(it.size == IV_BYTES) { "Invalid IV size" } }
            ?: ByteArray(IV_BYTES).apply { secureRandom.nextBytes(this) }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(aesKey, "AES"),
            GCMParameterSpec(TAG_BITS, iv),
        )
        cipher.updateAAD(aadFor(sessionId))
        val sealed = cipher.doFinal(plaintext)
        require(sealed.size > TAG_BYTES) { "Ciphertext shorter than GCM tag" }
        val bodyLen = sealed.size - TAG_BYTES
        val ciphertext = sealed.copyOfRange(0, bodyLen)
        val tag = sealed.copyOfRange(bodyLen, sealed.size)

        return EncryptedQrPayload(
            scannerPublicKey = QrLoginCode.encodeBase64Url(scannerPubRaw),
            ciphertext = QrLoginCode.encodeBase64Url(ciphertext),
            iv = QrLoginCode.encodeBase64Url(iv),
            tag = QrLoginCode.encodeBase64Url(tag),
        )
    }

    fun decryptPayloadOnTarget(
        sessionId: String,
        targetKeyPair: KeyPair,
        encrypted: EncryptedQrPayload,
    ): QrLoginPayload {
        val plain = decryptOnTarget(sessionId, targetKeyPair, encrypted)
        return gson.fromJson(String(plain, StandardCharsets.UTF_8), QrLoginPayload::class.java)
    }

    fun decryptOnTarget(
        sessionId: String,
        targetKeyPair: KeyPair,
        encrypted: EncryptedQrPayload,
    ): ByteArray {
        val targetPubRaw = encodePublicKeyX963(targetKeyPair.public as ECPublicKey)
        val (scannerPubRaw, scannerPubKey) = decodePublicKeyBase64Url(encrypted.scannerPublicKey)
        val sharedSecret = computeEcdhSecret(targetKeyPair.private, scannerPubKey)
        val aesKey = deriveAesKey(sessionId, sharedSecret, targetPubRaw, scannerPubRaw)

        val iv = QrLoginCode.decodeBase64UrlExact(encrypted.iv, IV_BYTES)?.toByteArray()
            ?: throw IllegalArgumentException("Invalid IV")
        val tag = QrLoginCode.decodeBase64UrlExact(encrypted.tag, TAG_BYTES)?.toByteArray()
            ?: throw IllegalArgumentException("Invalid GCM tag")
        val ciphertext = QrLoginCode.decodeBase64Url(encrypted.ciphertext)?.toByteArray()
            ?: throw IllegalArgumentException("Invalid ciphertext")

        val combined = ByteArray(ciphertext.size + tag.size)
        System.arraycopy(ciphertext, 0, combined, 0, ciphertext.size)
        System.arraycopy(tag, 0, combined, ciphertext.size, tag.size)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(aesKey, "AES"),
            GCMParameterSpec(TAG_BITS, iv),
        )
        cipher.updateAAD(aadFor(sessionId))
        return cipher.doFinal(combined)
    }

    internal fun deriveAesKey(
        sessionId: String,
        sharedSecret: ByteArray,
        targetPubRaw: ByteArray,
        scannerPubRaw: ByteArray,
    ): ByteArray {
        val salt = sha256(aadFor(sessionId))
        val prefix = "${QrLoginCode.PROTOCOL}:payload:".toByteArray(StandardCharsets.UTF_8)
        val info = ByteArray(prefix.size + targetPubRaw.size + scannerPubRaw.size)
        System.arraycopy(prefix, 0, info, 0, prefix.size)
        System.arraycopy(targetPubRaw, 0, info, prefix.size, targetPubRaw.size)
        System.arraycopy(scannerPubRaw, 0, info, prefix.size + targetPubRaw.size, scannerPubRaw.size)
        return hkdfSha256SingleBlock(ikm = sharedSecret, salt = salt, info = info)
    }

    private fun computeEcdhSecret(privateKey: PrivateKey, peerPublicKey: ECPublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peerPublicKey, true)
        val secret = agreement.generateSecret()
        require(secret.size == COORDINATE_BYTES) { "Unexpected ECDH secret size: ${secret.size}" }
        return secret
    }

    /** RFC 5869 HKDF-SHA256 for L = 32 bytes (single HMAC block). */
    private fun hkdfSha256SingleBlock(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmacSha256(salt, ikm)
        val expandInput = ByteArray(info.size + 1)
        System.arraycopy(info, 0, expandInput, 0, info.size)
        expandInput[info.size] = 0x01
        val okm = hmacSha256(prk, expandInput)
        require(okm.size == AES_KEY_BYTES) { "Unexpected HKDF output size" }
        return okm
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun toUnsigned32Bytes(value: BigInteger): ByteArray {
        require(value.signum() >= 0) { "Negative EC coordinate" }
        val raw = value.toByteArray()
        val out = ByteArray(COORDINATE_BYTES)
        when {
            raw.size == COORDINATE_BYTES -> System.arraycopy(raw, 0, out, 0, COORDINATE_BYTES)
            raw.size == COORDINATE_BYTES + 1 && raw[0] == 0.toByte() ->
                System.arraycopy(raw, 1, out, 0, COORDINATE_BYTES)
            raw.size < COORDINATE_BYTES ->
                System.arraycopy(raw, 0, out, COORDINATE_BYTES - raw.size, raw.size)
            else -> throw IllegalArgumentException("EC coordinate exceeds 32 bytes")
        }
        return out
    }

    private fun validatePointOnP256(x: BigInteger, y: BigInteger) {
        val curve = p256Params.curve
        val p = (curve.field as ECFieldFp).p
        require(x.signum() >= 0 && x < p && y.signum() >= 0 && y < p) {
            "EC point coordinates out of range"
        }
        val lhs = y.multiply(y).mod(p)
        val rhs = x.modPow(BigInteger.valueOf(3), p)
            .add(curve.a.multiply(x))
            .add(curve.b)
            .mod(p)
        require(lhs == rhs) { "EC point is not on P-256 curve" }
    }
}
