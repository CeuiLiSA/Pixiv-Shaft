package ceui.pixiv.qrlogin

import android.os.Build
import android.os.SystemClock
import ceui.lisa.BuildConfig
import ceui.lisa.utils.Local
import ceui.pixiv.auth.AuthSessionManager
import ceui.pixiv.session.SessionManager
import ceui.pixiv.sync.CloudSyncManager
import ceui.pixiv.sync.QrSyncHandoffResult
import java.io.IOException
import java.security.KeyPair
import java.security.interfaces.ECPublicKey
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.ByteString
import okio.ByteString.Companion.toByteString
import retrofit2.Response
import timber.log.Timber

enum class QrLoginErrorKind {
    NOT_LOGGED_IN,
    INVALID_CODE,
    INVALID_PIN,
    EXPIRED,
    ALREADY_SCANNED,
    RATE_LIMITED,
    SERVER_UNAVAILABLE,
    UNAUTHORIZED,
    DECRYPT_FAILED,
    NETWORK,
}

class QrLoginException(val kind: QrLoginErrorKind, message: String? = null) : IOException(message ?: kind.name)

data class ScannedTargetSession(
    val sessionId: String,
    val targetPublicKey: String,
    val targetPlatform: String,
    val targetDeviceName: String,
    val targetAppVersion: String,
    val expiresAt: Long,
    val syncMismatchOwnerUid: Long?,
    val viaPin: Boolean,
)

data class QrLoginApproveOutcome(
    val autoCloudSync: Boolean,
    val handoffResult: QrSyncHandoffResult,
)

data class CreatedQrTargetSession(
    val sessionId: String,
    val pinCode: String,
    val pollSecret: String,
    val keyPair: KeyPair,
    val qrText: String,
    val expiresAtRealtimeMs: Long,
    val pollIntervalMs: Long,
)

sealed interface QrPollOutcome {
    data object Pending : QrPollOutcome
    data class Scanned(
        val scannerName: String,
        val scannerDevice: String,
        val expiresAtRealtimeMs: Long?,
    ) : QrPollOutcome
    data class Approved(
        val scannerUid: Long?,
        val payload: EncryptedQrPayload,
    ) : QrPollOutcome
    data object Rejected : QrPollOutcome
    data object Expired : QrPollOutcome
}

@Singleton
class QrLoginRepository @Inject constructor(
    private val api: QrLoginApi,
    private val authSessionManager: AuthSessionManager,
    private val sessionManager: SessionManager,
    private val cloudSyncManager: CloudSyncManager,
) {
    suspend fun claimByQrCode(code: QrLoginCode): ScannedTargetSession =
        claimInternal(
            sessionId = code.sessionId,
            pinCode = null,
            expectedKeyHash = code.targetKeyHash,
            viaPin = false,
        )

    suspend fun claimByPinCode(rawPin: String): ScannedTargetSession {
        val normalized = QrLoginCode.normalizePinCode(rawPin)
            ?: throw QrLoginException(QrLoginErrorKind.INVALID_PIN)
        return claimInternal(
            sessionId = null,
            pinCode = normalized,
            expectedKeyHash = null,
            viaPin = true,
        )
    }

    private suspend fun claimInternal(
        sessionId: String?,
        pinCode: String?,
        expectedKeyHash: ByteString?,
        viaPin: Boolean,
    ): ScannedTargetSession = withContext(Dispatchers.IO) {
        val account = sessionManager.loggedInAccount.value
        val uid = account?.user?.id ?: 0L
        if (uid <= 0L || !sessionManager.isLoggedIn) {
            throw QrLoginException(QrLoginErrorKind.NOT_LOGGED_IN)
        }
        val accountName = account?.user?.name?.takeIf { it.isNotBlank() }
            ?: account?.user?.account.orEmpty()
        val response = try {
            api.scan(
                account = authSessionManager.forAccount(uid),
                body = QrScanRequestDto(
                    sessionId = sessionId,
                    pinCode = pinCode,
                    accountName = accountName,
                    platform = "android",
                    deviceName = friendlyDeviceName(),
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.w(e, "qr/pin login claim request failed")
            throw QrLoginException(QrLoginErrorKind.NETWORK, e.message)
        }

        val dto = requireSuccess(response, viaPin = viaPin)
        val resolvedSessionId = dto.sessionId?.takeIf { QrLoginCode.isValidSessionId(it) }
            ?: throw QrLoginException(QrLoginErrorKind.NETWORK, "missing_session_id")
        val targetPublicKey = dto.targetPublicKey.orEmpty()
        if (targetPublicKey.isEmpty()) {
            throw QrLoginException(QrLoginErrorKind.NETWORK, "missing_public_key")
        }
        if (expectedKeyHash != null &&
            !QrLoginCrypto.verifyTargetPublicKeyHash(targetPublicKey, expectedKeyHash)
        ) {
            Timber.w("QR login target public key fingerprint mismatch; aborting")
            throw QrLoginException(QrLoginErrorKind.INVALID_CODE, "pubkey_mismatch")
        }
        // 提前验证曲线点合法性，避免到授权页才失败。
        runCatching { QrLoginCrypto.decodePublicKeyBase64Url(targetPublicKey) }.getOrElse {
            throw QrLoginException(QrLoginErrorKind.INVALID_CODE, "invalid_public_key")
        }

        val mismatchOwner = cloudSyncManager.getMismatchedOwnerUid(uid)
        ScannedTargetSession(
            sessionId = resolvedSessionId,
            targetPublicKey = targetPublicKey,
            targetPlatform = dto.targetPlatform.orEmpty().ifBlank { "unknown" },
            targetDeviceName = dto.targetDeviceName.orEmpty(),
            targetAppVersion = dto.targetAppVersion.orEmpty(),
            expiresAt = dto.expiresAt,
            syncMismatchOwnerUid = mismatchOwner,
            viaPin = viaPin,
        )
    }

    suspend fun approveSession(
        session: ScannedTargetSession,
        syncCloudData: Boolean,
    ): QrLoginApproveOutcome = withContext(Dispatchers.IO) {
        val account = sessionManager.loggedInAccount.value
            ?: throw QrLoginException(QrLoginErrorKind.NOT_LOGGED_IN)
        val uid = account.user?.id ?: 0L
        if (uid <= 0L || !sessionManager.isLoggedIn) {
            throw QrLoginException(QrLoginErrorKind.NOT_LOGGED_IN)
        }
        val portable = QrPortableAccount.fromAccountResponse(account)
            ?: throw QrLoginException(QrLoginErrorKind.NOT_LOGGED_IN)

        val handoff = if (syncCloudData) {
            runCatching { cloudSyncManager.prepareForQrLoginHandoff(uid) }
                .onFailure { Timber.w(it, "cloud sync handoff before qr approve failed; continuing login") }
                .getOrDefault(QrSyncHandoffResult.SKIPPED)
        } else {
            QrSyncHandoffResult.SKIPPED
        }

        // 若本机在同步期间已退出或切号，绝不把旧凭证发给新设备。
        if (sessionManager.loggedInUid != uid || !sessionManager.isLoggedIn) {
            throw QrLoginException(QrLoginErrorKind.NOT_LOGGED_IN)
        }

        val payload = QrLoginPayload(
            v = 1,
            account = portable,
            autoCloudSync = syncCloudData,
            cloudSyncPending = handoff == QrSyncHandoffResult.IN_PROGRESS,
            sourcePlatform = "android",
            sourceDeviceName = friendlyDeviceName(),
        )
        val encrypted = QrLoginCrypto.encryptPayloadForTarget(
            sessionId = session.sessionId,
            targetPublicKeyBase64Url = session.targetPublicKey,
            payload = payload,
        )

        val response = try {
            api.approve(
                account = authSessionManager.forAccount(uid),
                body = QrApproveRequestDto(
                    sessionId = session.sessionId,
                    scannerPublicKey = encrypted.scannerPublicKey,
                    ciphertext = encrypted.ciphertext,
                    iv = encrypted.iv,
                    tag = encrypted.tag,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.w(e, "qr login approve request failed")
            throw QrLoginException(QrLoginErrorKind.NETWORK, e.message)
        }

        requireSuccess(response, viaPin = session.viaPin)
        QrLoginApproveOutcome(
            autoCloudSync = syncCloudData,
            handoffResult = handoff,
        )
    }

    suspend fun rejectSession(sessionId: String) = withContext(Dispatchers.IO) {
        val uid = sessionManager.loggedInUid
        if (uid <= 0L || !sessionManager.isLoggedIn) return@withContext
        runCatching {
            api.reject(
                account = authSessionManager.forAccount(uid),
                body = QrRejectRequestDto(sessionId = sessionId),
            )
        }.onFailure {
            Timber.d(it, "best-effort qr login reject failed")
        }
    }

    suspend fun createTargetSession(): CreatedQrTargetSession = withContext(Dispatchers.IO) {
        val keyPair = QrLoginCrypto.generateP256KeyPair()
        val pubRaw = QrLoginCrypto.encodePublicKeyX963(keyPair.public as ECPublicKey)
        val pubB64 = QrLoginCode.encodeBase64Url(pubRaw)
        val pubHash = QrLoginCrypto.sha256(pubRaw).toByteString()

        val response = try {
            api.create(
                QrCreateRequestDto(
                    platform = "android",
                    deviceName = friendlyDeviceName(),
                    appVersion = BuildConfig.VERSION_NAME.take(32),
                    targetPublicKey = pubB64,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.w(e, "qr login create request failed")
            throw QrLoginException(QrLoginErrorKind.NETWORK, e.message)
        }

        val dto = requireSuccess(response, viaPin = false)
        val sessionId = dto.sessionId?.takeIf { QrLoginCode.isValidSessionId(it) }
            ?: throw QrLoginException(QrLoginErrorKind.NETWORK, "missing_session_id")
        val pinCode = QrLoginCode.normalizePinCode(dto.pinCode.orEmpty())
            ?: throw QrLoginException(QrLoginErrorKind.NETWORK, "missing_pin_code")
        val pollSecret = dto.pollSecret?.takeIf { it.length >= 32 }
            ?: throw QrLoginException(QrLoginErrorKind.NETWORK, "missing_poll_secret")

        val remainingMs = if (dto.expiresAt > dto.serverTime && dto.serverTime > 0L) {
            (dto.expiresAt - dto.serverTime).coerceAtLeast(5_000L)
        } else {
            (dto.ttlSeconds.coerceIn(10, 300) * 1000L)
        }
        val pollIntervalMs = dto.pollIntervalMs.toLong().coerceIn(800L, 5_000L)
        val qrText = QrLoginCode(sessionId = sessionId, targetKeyHash = pubHash).encode()

        CreatedQrTargetSession(
            sessionId = sessionId,
            pinCode = pinCode,
            pollSecret = pollSecret,
            keyPair = keyPair,
            qrText = qrText,
            expiresAtRealtimeMs = SystemClock.elapsedRealtime() + remainingMs,
            pollIntervalMs = pollIntervalMs,
        )
    }

    suspend fun pollTargetSession(session: CreatedQrTargetSession): QrPollOutcome = withContext(Dispatchers.IO) {
        val response = try {
            api.poll(QrPollRequestDto(sessionId = session.sessionId, pollSecret = session.pollSecret))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            throw QrLoginException(QrLoginErrorKind.NETWORK, e.message)
        }
        if (response.code() == 404 || response.code() == 410) {
            return@withContext QrPollOutcome.Expired
        }
        val dto = requireSuccess(response, viaPin = false)
        when (dto.status) {
            "pending" -> QrPollOutcome.Pending
            "scanned" -> {
                val exp = dto.expiresAt
                val now = dto.serverTime
                val nextExpiry = if (exp != null && now != null && exp > now) {
                    SystemClock.elapsedRealtime() + (exp - now)
                } else {
                    null
                }
                QrPollOutcome.Scanned(
                    scannerName = dto.scanner?.name.orEmpty(),
                    scannerDevice = dto.scanner?.deviceName.orEmpty(),
                    expiresAtRealtimeMs = nextExpiry,
                )
            }
            "approved" -> {
                val encrypted = dto.payload
                    ?: throw QrLoginException(QrLoginErrorKind.DECRYPT_FAILED, "missing_payload")
                QrPollOutcome.Approved(
                    scannerUid = dto.scanner?.uid?.takeIf { it > 0L },
                    payload = encrypted,
                )
            }
            "rejected" -> QrPollOutcome.Rejected
            else -> QrPollOutcome.Expired
        }
    }

    suspend fun cancelTargetSession(sessionId: String, pollSecret: String) = withContext(Dispatchers.IO) {
        runCatching {
            api.cancel(QrPollRequestDto(sessionId = sessionId, pollSecret = pollSecret))
        }.onFailure {
            Timber.d(it, "best-effort qr login cancel failed")
        }
    }

    suspend fun completeTargetLogin(
        session: CreatedQrTargetSession,
        scannerUid: Long?,
        encrypted: EncryptedQrPayload,
    ): Long = withContext(Dispatchers.IO) {
        val payload = runCatching {
            QrLoginCrypto.decryptPayloadOnTarget(
                sessionId = session.sessionId,
                targetKeyPair = session.keyPair,
                encrypted = encrypted,
            )
        }.getOrElse { e ->
            Timber.w(e, "qr login decrypt failed")
            throw QrLoginException(QrLoginErrorKind.DECRYPT_FAILED, e.message)
        }
        if (payload.v != 1) {
            throw QrLoginException(QrLoginErrorKind.DECRYPT_FAILED, "unsupported_version")
        }
        val accountResponse = payload.account.toAccountResponse(expectedUid = scannerUid)
            ?: throw QrLoginException(QrLoginErrorKind.DECRYPT_FAILED, "invalid_account_payload")
        val uid = accountResponse.user?.id ?: 0L
        if (uid <= 0L) {
            throw QrLoginException(QrLoginErrorKind.DECRYPT_FAILED, "invalid_uid")
        }
        Local.persistLoggedInUser(accountResponse)
        // Local.persistLoggedInUser 内部走 LiveData.postValue（异步投递主线程），此处同步推上主线程，
        // 避免紧接着的静默云同步与 MainActivity 启动读到旧 loggedInUid == 0L 而跳过首次拉取。
        withContext(Dispatchers.Main.immediate) {
            sessionManager.updateSession(accountResponse)
        }
        if (payload.autoCloudSync) {
            cloudSyncManager.enableAndPullAfterQrLogin(
                uid = uid,
                followUpSyncPending = payload.cloudSyncPending,
            )
        }
        uid
    }

    private fun <T> requireSuccess(response: Response<T>, viaPin: Boolean): T {
        val body = response.body()
        if (response.isSuccessful && body != null) {
            return body
        }
        val errorBody = runCatching { response.errorBody()?.string() }.getOrNull()
        val serverError = runCatching {
            if (errorBody.isNullOrBlank()) null
            else QrLoginCrypto.gson.fromJson(errorBody, QrErrorResponseDto::class.java)?.error
        }.getOrNull()

        val kind = when (response.code()) {
            400 -> if (serverError == "invalid_pin") QrLoginErrorKind.INVALID_PIN else QrLoginErrorKind.INVALID_CODE
            401, 403 -> QrLoginErrorKind.UNAUTHORIZED
            404 -> if (viaPin || serverError == "pin_invalid") QrLoginErrorKind.INVALID_PIN else QrLoginErrorKind.EXPIRED
            410 -> QrLoginErrorKind.EXPIRED
            409 -> when (serverError) {
                "already_scanned" -> QrLoginErrorKind.ALREADY_SCANNED
                else -> QrLoginErrorKind.EXPIRED
            }
            429 -> QrLoginErrorKind.RATE_LIMITED
            501, 503 -> QrLoginErrorKind.SERVER_UNAVAILABLE
            else -> QrLoginErrorKind.NETWORK
        }
        throw QrLoginException(kind, serverError ?: "HTTP ${response.code()}")
    }

    internal fun friendlyDeviceName(): String {
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        val combined = when {
            model.isEmpty() -> manufacturer
            manufacturer.isEmpty() -> model
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }
        return combined.ifBlank { "Android" }.take(64)
    }
}
