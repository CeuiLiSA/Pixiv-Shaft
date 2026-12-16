package ceui.pixiv.ui.history

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.Keep
import ceui.pixiv.auth.AccountSessionProvider
import ceui.pixiv.auth.HistoryV2Credentials
import ceui.pixiv.db.HistoryViewer
import ceui.pixiv.safe.auth.SessionProvider
import ceui.pixiv.session.SessionManager
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import java.io.IOException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.Response

data class HistoryDeviceCapabilities(
    val pairing: Boolean = false,
    val recovery: Boolean = false,
    val emailRecovery: Boolean = false,
)

@Keep
internal data class HistoryDeviceChallengeRequest(
    val purpose: String,
    @SerializedName("public_key") val publicKey: String,
)

@Keep
internal data class HistoryDeviceChallenge(
    val nonce: String,
    val message: String,
    @SerializedName("expires_at") val expiresAt: Long,
)

@Keep
internal data class HistoryDeviceClaim(val nonce: String, val signature: String)

@Keep
internal data class HistoryPairCode(val code: String, @SerializedName("expires_at") val expiresAt: Long)

@Keep
internal data class HistoryPairClaim(val nonce: String, val signature: String, val code: String)

@Keep
internal data class HistoryRecoveryWindow(
    @SerializedName("expires_at") val expiresAt: Long?,
    @SerializedName("can_claim") val canClaim: Boolean,
    @SerializedName("email_available") val emailAvailable: Boolean? = null,
    @SerializedName("email_state") val emailState: String? = null,
)

internal fun maskedHistoryRecoveryEmail(viewer: HistoryViewer): String? {
    if (viewer.uid <= 0L || viewer.uid != SessionManager.loggedInUid) return null
    val email = SessionManager.mailAddress?.trim() ?: return null
    val domain = email.substringAfter('@', "")
    return email.firstOrNull()?.takeIf { domain.isNotEmpty() && it != '@' }?.let { "$it***@$domain" }
}

@Keep
internal class HistoryRecoveryDestination(@SerializedName("masked_email") val maskedEmail: String?)

@Keep
internal class HistoryRecoveryEmailConfirm(
    val code: String,
    val nonce: String,
    val signature: String,
    val receipt: String,
)

@Keep
internal data class HistoryRecoveryCode(@SerializedName("recovery_code") val code: String)

@Keep
internal data class HistoryRecoveryClaim(
    val nonce: String,
    val signature: String,
    @SerializedName("recovery_code") val recoveryCode: String? = null,
    val code: String? = null,
)

internal class HistoryDeviceException(val status: Int, val reason: String? = null) : IOException("History device HTTP $status")

private enum class HistoryContinuityAction(val wireValue: String) {
    Pair("pair"),
    RecoveryEmailStart("recovery_email_start"),
    RecoveryEmailConfirm("recovery_email_confirm"),
}

@Singleton
class HistoryDeviceKey internal constructor(private val keyNamespace: String) {
    @Inject constructor() : this("pixshaft-history-device-v2")

    @Synchronized
    internal fun existing(uid: Long): KeyPair? {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val entry = store.getEntry("$keyNamespace-$uid", null) as? KeyStore.PrivateKeyEntry ?: return null
        return KeyPair(entry.certificate.publicKey, entry.privateKey)
    }

    @Synchronized
    internal fun get(uid: Long): KeyPair {
        existing(uid)?.let { return it }
        val alias = "$keyNamespace-$uid"
        return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build(),
            )
        }.generateKeyPair()
    }
}

@Singleton
class HistoryDeviceAccess @Inject constructor(
    private val origin: HistoryV2Origin,
    private val credentials: HistoryV2Credentials,
    private val keys: HistoryDeviceKey,
    private val sync: HistorySync,
) {
    private val privilegedOperations = Mutex()
    private val receiptFormat = Regex("[A-Za-z0-9_-]{43}")

    internal suspend fun capabilities(viewer: HistoryViewer): HistoryDeviceCapabilities = withContext(Dispatchers.IO) {
        credentials.requireCurrent(viewer)
        origin.deviceEnrollment(viewer.uid).also { credentials.requireCurrent(viewer) }
    }

    internal suspend fun firstDeviceEnrollmentEnabled(viewer: HistoryViewer, mayRequest: () -> Boolean): Boolean =
        withContext(Dispatchers.IO) {
            credentials.requireCurrent(viewer)
            if (!mayRequest()) return@withContext false
            origin.firstDeviceEnrollment(viewer.uid).also { credentials.requireCurrent(viewer) }
        }

    internal suspend fun prepareFirstDevice(
        viewer: HistoryViewer,
        mayRequest: () -> Boolean,
    ): HistoryDeviceClaim? = withContext(Dispatchers.IO) {
        credentials.requireCurrent(viewer)
        if (!mayRequest()) return@withContext null
        val key = keys.get(viewer.uid)
        if (!mayRequest()) return@withContext null
        val challenge = deviceChallenge(viewer, "first", key)
        HistoryDeviceClaim(challenge.nonce, sign(key, challenge))
    }

    internal suspend fun claimFirstDevice(
        viewer: HistoryViewer,
        attempt: HistoryDeviceClaim,
        mayRequest: () -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        credentials.requireCurrent(viewer)
        val account = ordinary(viewer)
        if (!mayRequest()) return@withContext false
        val token = request(viewer) { claimFirstDevice(account, attempt) }
        // The server may have committed first enrollment while consent was changing in this process.
        // Keep the receipt for the current viewer. HistorySync separately gates consent and queue writes.
        acceptClaim(viewer, account, token, onlyIfAbsent = true)
        true
    }

    internal suspend fun upgradeLegacyDevice(viewer: HistoryViewer, mayRequest: () -> Boolean): Boolean =
        withContext(Dispatchers.IO) {
            if (!mayRequest() || !origin.legacyUpgradeEnabled(viewer.uid) || !mayRequest()) return@withContext false
            val key = keys.get(viewer.uid)
            if (!mayRequest() || !origin.refreshForLegacyUpgrade(viewer.uid, key.public.encoded.toBase64Url())) {
                return@withContext false
            }
            if (!mayRequest()) return@withContext false

            try {
                val challenge = deviceChallenge(viewer, "legacy_upgrade", key)
                val proof = HistoryDeviceClaim(challenge.nonce, sign(key, challenge))
                if (!mayRequest()) return@withContext false
                val account = ordinary(viewer)
                val token = request(viewer) { claimLegacyUpgrade(account, proof) }
                acceptClaim(viewer, account, token, onlyIfAbsent = true)
                true
            } catch (failure: HistoryDeviceException) {
                if (failure.status != 403 || failure.reason != "history_legacy_upgrade_ineligible") throw failure
                false
            }
        }

    internal suspend fun resumeDevice(viewer: HistoryViewer, mayRequest: () -> Boolean): Boolean =
        withContext(Dispatchers.IO) {
            credentials.requireCurrent(viewer)
            val key = keys.existing(viewer.uid) ?: return@withContext false
            repeat(2) {
                if (!mayRequest()) return@withContext false
                try {
                    val challenge = deviceChallenge(viewer, "resume", key)
                    val proof = HistoryDeviceClaim(challenge.nonce, sign(key, challenge))
                    if (!mayRequest()) return@withContext false
                    val account = ordinary(viewer)
                    val token = request(viewer) { resumeDevice(account, proof) }
                    acceptClaim(viewer, account, token, onlyIfAbsent = true)
                    return@withContext true
                } catch (failure: HistoryDeviceException) {
                    when {
                        failure.reason == "history_device_trust_expired" ||
                            failure.status == 404 ||
                            (failure.status == 400 && failure.reason == "invalid_request") -> return@withContext false
                        failure.reason == "history_device_proof_invalid" || failure.status == 410 -> Unit
                        else -> throw failure
                    }
                }
            }
            false
        }

    internal suspend fun hasCredentials(viewer: HistoryViewer): Boolean = withContext(Dispatchers.IO) {
        credentials.hasCredentials(viewer)
    }

    internal suspend fun registerRetainedDevice(viewer: HistoryViewer): Unit = withContext(Dispatchers.IO) {
        privilegedOperations.withLock {
            val scope = credentials.continuity(viewer) ?: return@withLock
            if (scope.receipt != null) return@withLock
            val key = keys.existing(viewer.uid) ?: return@withLock
            val account = credentials.forAccount(viewer, scope.id)
            register(viewer, scope.id, account, key)
        }
    }

    internal suspend fun startPair(viewer: HistoryViewer): HistoryPairCode =
        privileged(viewer, HistoryContinuityAction.Pair) { account, proof -> startPair(account, proof) }

    internal suspend fun preparePair(viewer: HistoryViewer, code: String): HistoryPairClaim =
        signChallenge(viewer, "pair") { nonce, signature -> HistoryPairClaim(nonce, signature, code) }

    internal suspend fun claimPair(viewer: HistoryViewer, attempt: HistoryPairClaim) =
        claim(viewer) { claimPair(it, attempt) }

    internal suspend fun recoveryEmailDestination(viewer: HistoryViewer): String = withContext(Dispatchers.IO) {
        val scope = credentials.continuity(viewer) ?: throw HistoryDeviceException(403)
        val account = credentials.forAccount(viewer, scope.id)
        val destination = request(viewer) { recoveryEmailDestination(account) }
        if (credentials.continuity(viewer)?.id != scope.id) throw HistoryDeviceException(403)
        destination.maskedEmail?.takeIf { it.isNotBlank() } ?: throw HistoryDeviceException(403)
    }

    internal suspend fun recoveryEmailSetupStatus(viewer: HistoryViewer): HistoryRecoveryWindow =
        withContext(Dispatchers.IO) {
            val scope = credentials.continuity(viewer) ?: throw HistoryDeviceException(403)
            val account = credentials.forAccount(viewer, scope.id)
            val status = request(viewer) { recoveryEmailSetupStatus(account) }
            if (credentials.continuity(viewer)?.id != scope.id) throw HistoryDeviceException(403)
            status
        }

    internal suspend fun startRecoveryEmail(viewer: HistoryViewer): HistoryRecoveryWindow =
        privileged(viewer, HistoryContinuityAction.RecoveryEmailStart) { account, proof ->
            startRecoveryEmail(account, proof).withActiveRecoveryWindow()
        }

    internal suspend fun confirmRecoveryEmail(viewer: HistoryViewer, code: String): HistoryRecoveryCode {
        val otp = code.trim()
        return privileged(viewer, HistoryContinuityAction.RecoveryEmailConfirm, code = otp) { account, proof ->
            confirmRecoveryEmail(
                account,
                HistoryRecoveryEmailConfirm(otp, proof.nonce, proof.signature, proof.receipt),
            )
        }
    }

    internal suspend fun recoveryEmailStatus(viewer: HistoryViewer): HistoryRecoveryWindow =
        withContext(Dispatchers.IO) {
            request(viewer) { recoveryEmailStatus(ordinary(viewer)) }
        }

    internal suspend fun startRecovery(viewer: HistoryViewer): HistoryRecoveryWindow =
        withContext(Dispatchers.IO) {
            request(viewer) { startRecovery(ordinary(viewer), JsonObject()).withActiveRecoveryWindow() }
        }

    internal suspend fun prepareSavedRecovery(viewer: HistoryViewer, recoveryCode: String): HistoryRecoveryClaim =
        signChallenge(viewer, "recover") { nonce, signature ->
            HistoryRecoveryClaim(nonce, signature, recoveryCode = recoveryCode)
        }

    internal suspend fun prepareEmailRecovery(viewer: HistoryViewer, code: String): HistoryRecoveryClaim =
        signChallenge(viewer, "recover") { nonce, signature ->
            HistoryRecoveryClaim(nonce, signature, code = code)
        }

    internal suspend fun claimRecovery(viewer: HistoryViewer, attempt: HistoryRecoveryClaim) =
        claim(viewer) { claimRecovery(it, attempt) }

    private suspend fun <T> privileged(
        viewer: HistoryViewer,
        action: HistoryContinuityAction,
        code: String = "",
        call: suspend HistoryV2Api.(SessionProvider, HistoryContinuityProof) -> Response<T>,
    ): T = withContext(Dispatchers.IO) {
        privilegedOperations.withLock {
            val scope = credentials.continuity(viewer) ?: throw HistoryDeviceException(403)
            val key = keys.existing(viewer.uid)
                ?: if (scope.receipt == null) keys.get(viewer.uid) else throw HistoryDeviceException(403)
            val account = credentials.forAccount(viewer, scope.id)
            val message = listOf(action.wireValue, "", code).joinToString("\n")
            val hash = MessageDigest.getInstance("SHA-256").digest(message.toByteArray(Charsets.UTF_8)).toBase64Url()

            suspend fun submit(receipt: String): T {
                val challenge = request(viewer) {
                    continuityChallenge(account, HistoryContinuityChallengeRequest(action.wireValue, actionHash = hash))
                }
                val proof = HistoryContinuityProof(challenge.nonce, sign(key, challenge), receipt)
                return request(viewer) { call(account, proof) }
            }

            val receipt = scope.receipt ?: register(viewer, scope.id, account, key)
            val result = try {
                submit(receipt)
            } catch (error: HistoryDeviceException) {
                if (error.status != 403 || error.reason != "history_device_receipt_invalid") throw error
                submit(register(viewer, scope.id, account, key))
            }
            if (credentials.continuity(viewer)?.id != scope.id) throw HistoryDeviceException(403)
            result
        }
    }

    private suspend fun register(
        viewer: HistoryViewer,
        sessionId: String,
        account: SessionProvider,
        key: KeyPair,
    ): String {
        val challenge = request(viewer) {
            continuityChallenge(
                account,
                HistoryContinuityChallengeRequest("register", publicKey = key.public.encoded.toBase64Url()),
            )
        }
        val registration = HistoryContinuityRegistration(challenge.nonce, sign(key, challenge))
        val receipt = request(viewer) { registerContinuity(account, registration) }.receipt
        if (receipt == null || !receiptFormat.matches(receipt) ||
            Base64.decode(receipt, Base64.URL_SAFE).toBase64Url() != receipt ||
            !credentials.saveContinuity(viewer, sessionId, receipt)
        ) {
            throw HistoryDeviceException(503)
        }
        return receipt
    }

    private suspend fun <T> signChallenge(
        viewer: HistoryViewer,
        purpose: String,
        attempt: (String, String) -> T,
    ): T = withContext(Dispatchers.IO) {
        credentials.requireCurrent(viewer)
        val key = keys.get(viewer.uid)
        val challenge = deviceChallenge(viewer, purpose, key)
        val signature = sign(key, challenge)
        credentials.requireCurrent(viewer)
        attempt(challenge.nonce, signature)
    }

    private suspend fun deviceChallenge(viewer: HistoryViewer, purpose: String, key: KeyPair): HistoryDeviceChallenge =
        request(viewer) {
            deviceChallenge(ordinary(viewer), HistoryDeviceChallengeRequest(purpose, key.public.encoded.toBase64Url()))
        }

    private fun sign(key: KeyPair, challenge: HistoryDeviceChallenge): String {
        if (challenge.nonce.isBlank() || challenge.message.isBlank() || challenge.expiresAt <= System.currentTimeMillis()) {
            throw HistoryDeviceException(410)
        }
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(key.private)
            update(challenge.message.toByteArray(Charsets.UTF_8))
            sign().toBase64Url()
        }
    }

    private suspend fun claim(
        viewer: HistoryViewer,
        call: suspend HistoryV2Api.(SessionProvider) -> Response<HistoryV2Token>,
    ): Unit = withContext(Dispatchers.IO) {
        val account = ordinary(viewer)
        val token = request(viewer) { call(account) }
        acceptClaim(viewer, account, token)
        sync.wakeQueue(viewer)
    }

    private fun acceptClaim(
        viewer: HistoryViewer,
        account: AccountSessionProvider,
        token: HistoryV2Token,
        onlyIfAbsent: Boolean = false,
    ) {
        val deviceId = account.requestDeviceId ?: throw HistoryDeviceException(503)
        if (!credentials.accept(viewer, token, deviceId, onlyIfAbsent)) throw HistoryDeviceException(503)
    }

    private fun ordinary(viewer: HistoryViewer): AccountSessionProvider {
        val session = origin.ordinaryAccount(viewer.uid)
        return object : AccountSessionProvider {
            override val requestDeviceId: String?
                get() = session.requestDeviceId.takeIf { credentials.isCurrent(viewer) }

            override fun currentAccessToken(): String? =
                if (credentials.isCurrent(viewer)) session.currentAccessToken() else null

            override fun accessTokenOrBootstrap(): String? =
                if (credentials.isCurrent(viewer)) session.accessTokenOrBootstrap() else null

            override fun refreshAfter401(staleAccessToken: String): String? =
                if (credentials.isCurrent(viewer)) session.refreshAfter401(staleAccessToken) else null

            override fun clearCurrentSession() {
                if (credentials.isCurrent(viewer)) session.clearCurrentSession()
            }
        }
    }

    private suspend fun <T> request(viewer: HistoryViewer, call: suspend HistoryV2Api.() -> Response<T>): T {
        credentials.requireCurrent(viewer)
        val response = origin.api().call()
        val reason = response.errorBody()?.use { body ->
            if (response.code() != 403 && response.code() != 400 && response.code() != 503) {
                null
            } else {
                runCatching { JsonParser.parseReader(body.charStream()).asJsonObject["error"].asString }.getOrNull()
            }
        }
        credentials.requireCurrent(viewer)
        return response.body()?.takeIf { response.isSuccessful } ?: throw HistoryDeviceException(response.code(), reason)
    }

    private fun Response<HistoryRecoveryWindow>.withActiveRecoveryWindow(): Response<HistoryRecoveryWindow> {
        if (code() != 409) return this
        val window = errorBody()?.use { body ->
            runCatching {
                val error = JsonParser.parseReader(body.charStream()).asJsonObject
                if (error["error"]?.asString == "history_recovery_code_active") {
                    HistoryRecoveryWindow(error["expires_at"].asLong, error["can_claim"].asBoolean)
                } else {
                    null
                }
            }.getOrNull()
        }
        return if (window == null) this else Response.success(window)
    }

    private fun ByteArray.toBase64Url(): String = Base64.encodeToString(this, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
}
