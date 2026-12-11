package ceui.pixiv.qrlogin

import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import javax.crypto.AEADBadTagException
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrLoginCryptoAndCodeTest {

    @Test
    fun `qr code encode and decode validates strict format and rejects foreign QR`() {
        val targetPair = QrLoginCrypto.generateP256KeyPair()
        val pubRaw = QrLoginCrypto.encodePublicKeyX963(targetPair.public as ECPublicKey)
        val pubHash = QrLoginCrypto.sha256(pubRaw).toByteString()
        val code = QrLoginCode(sessionId = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdef", targetKeyHash = pubHash)

        val encoded = code.encode()
        assertTrue(encoded.startsWith("shaft-qr-login:1/"))
        val decoded = QrLoginCode.decode(encoded)
        assertEquals(code, decoded)
        assertTrue(QrLoginCrypto.verifyTargetPublicKeyHash(QrLoginCode.encodeBase64Url(pubRaw), decoded!!.targetKeyHash))

        // Foreign / malformed QR strings rejected
        assertNull(QrLoginCode.decode("https://pixshaft.com"))
        assertNull(QrLoginCode.decode("shaft-transfer:2/192.168.1.1/1234/aaa/bbb"))
        assertNull(QrLoginCode.decode("shaft-qr-login:1/short/${code.targetKeyHashBase64Url}"))
        assertNull(QrLoginCode.decode("shaft-qr-login:1/${code.sessionId}/badhash"))
    }

    @Test
    fun `pin normalization accepts spaces and hyphens and rejects malformed inputs`() {
        assertEquals("12345678", QrLoginCode.normalizePinCode("12345678"))
        assertEquals("12345678", QrLoginCode.normalizePinCode("1234 5678"))
        assertEquals("00129988", QrLoginCode.normalizePinCode(" 0012-9988 "))
        assertNull(QrLoginCode.normalizePinCode("1234567"))
        assertNull(QrLoginCode.normalizePinCode("123456789"))
        assertNull(QrLoginCode.normalizePinCode("1234abcd"))
    }

    @Test
    fun `ecdh p256 hkdf aes256gcm round-trip and tamper detection`() {
        val targetPair = QrLoginCrypto.generateP256KeyPair()
        val targetPub = QrLoginCode.encodeBase64Url(
            QrLoginCrypto.encodePublicKeyX963(targetPair.public as ECPublicKey),
        )
        val sessionId = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdef"
        val account = AccountResponse(
            access_token = "pixiv_access_123",
            refresh_token = "pixiv_refresh_456",
            expires_in = 3600,
            token_type = "bearer",
            scope = "",
            user = User(
                id = 987654L,
                name = "Alice",
                account = "alice_px",
                is_premium = true,
                x_restrict = 2,
                mail_address = "alice@example.com",
            ),
        )
        val portable = QrPortableAccount.fromAccountResponse(account, nowMs = 1_765_425_000_000L)
        assertNotNull(portable)
        assertEquals(1_765_425_000_000L, portable!!.user.lastTokenTime)

        val payload = QrLoginPayload(
            v = 1,
            account = portable,
            autoCloudSync = true,
            cloudSyncPending = false,
            sourcePlatform = "android",
            sourceDeviceName = "Pixel 9",
        )
        val encrypted = QrLoginCrypto.encryptPayloadForTarget(sessionId, targetPub, payload)
        val decrypted = QrLoginCrypto.decryptPayloadOnTarget(sessionId, targetPair, encrypted)
        assertEquals(payload, decrypted)

        // Wrong sessionId (AAD + salt mismatch) must fail authentication
        var failedOnWrongSession = false
        try {
            QrLoginCrypto.decryptPayloadOnTarget("fedcbaZYXWVUTSRQPONMLKJIHGFEDCBA", targetPair, encrypted)
        } catch (_: AEADBadTagException) {
            failedOnWrongSession = true
        }
        assertTrue("Wrong sessionId must fail GCM verification", failedOnWrongSession)

        // Wrong target pubkey fingerprint must fail verification
        val otherPair = QrLoginCrypto.generateP256KeyPair()
        val otherPub = QrLoginCode.encodeBase64Url(
            QrLoginCrypto.encodePublicKeyX963(otherPair.public as ECPublicKey),
        )
        val expectedHash = QrLoginCrypto.sha256(
            QrLoginCrypto.encodePublicKeyX963(targetPair.public as ECPublicKey),
        ).toByteString()
        assertFalse(QrLoginCrypto.verifyTargetPublicKeyHash(otherPub, expectedHash))
    }

    @Test
    fun `matches deterministic cross-platform Node and Swift CryptoKit test vector`() {
        val sessionId = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdef"
        val targetPubB64u = "BAIX5hfwtkQ5KCePlpmeaaI6TywVK99tbN9m5bgCgtTtGUp968uXcS0t2jyoWqh2Wlb0X8dYWZZS8ol8ZTBuV5Q"
        val targetPubSha256B64u = "K60P1hDZnq5EPpMqJhQryh5fqZW0UYRSgn547x8xf_A"
        val scannerPubB64u = "BNZak5d8qj0bCBhS_1ennkZfFmBXcwS66tUF3TpIWJzzUBheiVNy32Ih6joTdVfkc_3bZ1XwW9UHw8Uz_OnJEoU"
        val ivB64u = "AAECAwQFBgcICQoL"
        val expectedCiphertextB64u =
            "W2tW-82aJJwSdARtw3iSnRwGB0_iGYg4lJ_B6Q5ruXrbI68VBey2Ksf4Htz3GHsseB1buNKeftztVeerQWpqqveyEL0SR9U2zNdSUfQrCkvgB_csOUs2icBTMU_XMcFKbDu4jGgvt4lR-gubQ-t9T1UeEGgwgdGqD-N2pMLvmkxSYbmX_hZv-NN5jpxJfRkfRLcPYmekBdcMWR1GEnlXai33KbqgC7bi6tk2DrsH0d3fdQmSULUlSmF1G3GmVAf01hE7H41i7prZgmr8wvcurlIg9N9llUOcPa2T3zz3k6kLCskxZLwSq7jUCy9Ys1fRUEZcfmAzZgKNTTyhqgCVLrwYj2QeqUBtgjIWFR68CbdHIIVeQrJJ5uZi16hYXACmmTks2CYhjPI-ceyOHgDBx-HKjwICh1GdIZFqPZiMMo00Q8rCl-QnYtELLNgi4YmAg0wpKsYM8r5PBh4-iIY62IwHh-TqNcqETGKtbbHJ6wXpMyCW73tVivc"
        val expectedTagB64u = "IYs3D4xacHOIadzmtb_HIQ"

        // Verify QR code parsing & fingerprint match
        val qr = QrLoginCode.decode("shaft-qr-login:1/$sessionId/$targetPubSha256B64u")!!
        assertTrue(QrLoginCrypto.verifyTargetPublicKeyHash(targetPubB64u, qr.targetKeyHash))

        // Reconstruct deterministic scanner & target KeyPairs from raw 32-byte scalars
        val ecParams = AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
        val kf = KeyFactory.getInstance("EC")
        val targetPriv = kf.generatePrivate(
            ECPrivateKeySpec(BigInteger(1, ByteArray(32) { 0x11 }), ecParams),
        )
        val scannerPriv = kf.generatePrivate(
            ECPrivateKeySpec(BigInteger(1, ByteArray(32) { 0x22 }), ecParams),
        )
        val targetPair = KeyPair(QrLoginCrypto.decodePublicKeyBase64Url(targetPubB64u).second, targetPriv)
        val scannerPair = KeyPair(QrLoginCrypto.decodePublicKeyBase64Url(scannerPubB64u).second, scannerPriv)

        val plainJson =
            """{"v":1,"account":{"access_token":"at_123","refresh_token":"rt_456","expires_in":3600,"token_type":"bearer","scope":"","user":{"id":123456,"name":"Alice","account":"alice","is_premium":true,"x_restrict":1,"mail_address":"a@b.c","is_login":true,"lastTokenTime":1765425000000}},"autoCloudSync":true,"cloudSyncPending":false,"sourcePlatform":"android","sourceDeviceName":"Pixel 9"}"""
        val iv = ByteArray(12) { it.toByte() }

        val encrypted = QrLoginCrypto.encryptForTarget(
            sessionId = sessionId,
            targetPublicKeyBase64Url = targetPubB64u,
            plaintext = plainJson.toByteArray(StandardCharsets.UTF_8),
            scannerKeyPairOverride = scannerPair,
            ivOverride = iv,
        )
        assertEquals(scannerPubB64u, encrypted.scannerPublicKey)
        assertEquals(ivB64u, encrypted.iv)
        assertEquals(expectedCiphertextB64u, encrypted.ciphertext)
        assertEquals(expectedTagB64u, encrypted.tag)

        val decrypted = QrLoginCrypto.decryptPayloadOnTarget(sessionId, targetPair, encrypted)
        assertEquals(123456L, decrypted.account.user.id)
        assertEquals("rt_456", decrypted.account.refresh_token)
        assertTrue(decrypted.autoCloudSync)

        // Verify target-side AccountResponse reconstruction & expectedUid enforcement
        val restored = decrypted.account.toAccountResponse(expectedUid = 123456L)
        assertNotNull(restored)
        assertEquals(123456L, restored!!.user?.id)
        assertEquals("at_123", restored.access_token)
        assertEquals("rt_456", restored.refresh_token)
        assertNull(decrypted.account.toAccountResponse(expectedUid = 999999L))
        assertEquals("1234 5678", QrLoginCode.formatPin("12345678"))
    }
}
