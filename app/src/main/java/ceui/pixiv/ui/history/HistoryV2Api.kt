package ceui.pixiv.ui.history

import android.os.SystemClock
import androidx.annotation.Keep
import ceui.lisa.BuildConfig
import ceui.pixiv.api.Client
import ceui.pixiv.auth.AccountSessionProvider
import ceui.pixiv.auth.AuthSessionManager
import ceui.pixiv.auth.HistoryV2Credentials
import ceui.pixiv.auth.LogoutRequest
import ceui.pixiv.auth.RefreshSessionRequest
import ceui.pixiv.db.HistoryViewer
import ceui.pixiv.safe.auth.SessionProvider
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import javax.inject.Inject
import javax.inject.Singleton
import retrofit2.Call
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Query
import retrofit2.http.Tag

internal interface HistoryV2Api {
    @POST("v2/history/auth/device/challenge")
    suspend fun deviceChallenge(
        @Tag account: SessionProvider,
        @Body request: HistoryDeviceChallengeRequest,
    ): Response<HistoryDeviceChallenge>

    @POST("v2/history/auth/device/continuity/challenge")
    suspend fun continuityChallenge(
        @Tag account: SessionProvider,
        @Body request: HistoryContinuityChallengeRequest,
    ): Response<HistoryDeviceChallenge>

    @POST("v2/history/auth/device/continuity/register")
    suspend fun registerContinuity(
        @Tag account: SessionProvider,
        @Body request: HistoryContinuityRegistration,
    ): Response<HistoryContinuityReceipt>

    @POST("v2/history/auth/first/claim")
    suspend fun claimFirstDevice(
        @Tag account: SessionProvider,
        @Body request: HistoryDeviceClaim,
    ): Response<HistoryV2Token>

    @POST("v2/history/auth/legacy-upgrade/claim")
    suspend fun claimLegacyUpgrade(
        @Tag account: SessionProvider,
        @Body request: HistoryDeviceClaim,
    ): Response<HistoryV2Token>

    @POST("v2/history/auth/resume/claim")
    suspend fun resumeDevice(
        @Tag account: SessionProvider,
        @Body request: HistoryDeviceClaim,
    ): Response<HistoryV2Token>

    @POST("v2/history/auth/pair/start")
    suspend fun startPair(
        @Tag account: SessionProvider,
        @Body request: HistoryContinuityProof,
    ): Response<HistoryPairCode>

    @POST("v2/history/auth/pair/claim")
    suspend fun claimPair(
        @Tag account: SessionProvider,
        @Body request: HistoryPairClaim,
    ): Response<HistoryV2Token>

    @GET("v2/history/auth/recovery/email/destination")
    suspend fun recoveryEmailDestination(@Tag account: SessionProvider): Response<HistoryRecoveryDestination>

    @GET("v2/history/auth/recovery/email/status")
    suspend fun recoveryEmailSetupStatus(@Tag account: SessionProvider): Response<HistoryRecoveryWindow>

    @POST("v2/history/auth/recovery/email/start")
    suspend fun startRecoveryEmail(
        @Tag account: SessionProvider,
        @Body request: HistoryContinuityProof,
    ): Response<HistoryRecoveryWindow>

    @POST("v2/history/auth/recovery/email/confirm")
    suspend fun confirmRecoveryEmail(
        @Tag account: SessionProvider,
        @Body request: HistoryRecoveryEmailConfirm,
    ): Response<HistoryRecoveryCode>

    @GET("v2/history/auth/recovery/status")
    suspend fun recoveryEmailStatus(@Tag account: SessionProvider): Response<HistoryRecoveryWindow>

    @POST("v2/history/auth/recovery/start")
    suspend fun startRecovery(
        @Tag account: SessionProvider,
        @Body request: JsonObject,
    ): Response<HistoryRecoveryWindow>

    @POST("v2/history/auth/recovery/claim")
    suspend fun claimRecovery(
        @Tag account: SessionProvider,
        @Body request: HistoryRecoveryClaim,
    ): Response<HistoryV2Token>

    @POST("v2/history/auth/token")
    fun refresh(
        @Header("Idempotency-Key") attempt: String,
        @Body body: RefreshSessionRequest,
    ): Call<HistoryV2Token>

    @POST("v2/history/auth/logout")
    suspend fun logout(@Body body: LogoutRequest): Response<Unit>

    @GET("v2/history/changes")
    suspend fun changes(
        @Tag account: SessionProvider,
        @Query("after") after: String?,
    ): Response<HistoryV2Changes>

    @GET("v2/history/windows")
    suspend fun windows(
        @Tag account: SessionProvider,
        @Query("types") types: String,
        @Query("before") before: String?,
    ): Response<HistoryV2Window>

    @POST("v2/history/search")
    suspend fun search(
        @Tag account: SessionProvider,
        @Body request: HistoryV2SearchRequest,
    ): Response<HistoryV2Window>

    @POST("v2/history/details")
    suspend fun details(
        @Tag account: SessionProvider,
        @Body body: HistoryV2DetailRequest,
    ): Response<HistoryV2Details>

    @POST("v2/history/work-meta/check")
    suspend fun checkWorkMeta(
        @Tag account: SessionProvider,
        @Body request: HistoryWorkMetaCheck,
    ): Response<HistoryWorkMetaCheckResult>

    @POST("v2/history/work-meta/submit")
    suspend fun submitWorkMeta(
        @Tag account: SessionProvider,
        @Body request: HistoryWorkMetaSubmit,
    ): Response<HistoryWorkMetaSubmitResult>

    @POST("v2/history/mutations")
    suspend fun mutate(
        @Tag account: SessionProvider,
        @Body mutation: HistoryV2Mutation,
    ): Response<HistoryV2Receipt>
}

@Keep
internal data class HistoryContinuityChallengeRequest(
    val action: String,
    @SerializedName("public_key") val publicKey: String? = null,
    @SerializedName("action_hash") val actionHash: String? = null,
)

@Keep
internal data class HistoryContinuityRegistration(val nonce: String, val signature: String)

@Keep
internal class HistoryContinuityReceipt(val receipt: String?)

@Keep
internal class HistoryContinuityProof(val nonce: String, val signature: String, val receipt: String)

@Keep
internal data class HistoryV2SearchRequest(val types: List<String>, val q: String, val before: String?)

@Keep
internal data class HistoryV2DetailRequest(val keys: List<HistoryV2Key>)

@Keep
internal data class HistoryV2Token(
    val scope: String = "",
    val uid: Long = 0,
    val generation: Long = 0,
    @SerializedName("token_type") val tokenType: String = "",
    @SerializedName("session_id") val sessionId: String = "",
    @SerializedName("access_token") val accessToken: String = "",
    @SerializedName("refresh_token") val refreshToken: String = "",
    @SerializedName("access_expires_at") val accessExpiresAt: Long = 0,
    @SerializedName("refresh_expires_at") val refreshExpiresAt: Long = 0,
)

@Keep
data class HistoryV2Key(
    @SerializedName("target_type") val targetType: String,
    @SerializedName("target_id") val targetId: String,
)

@Keep
data class HistoryV2Item(
    @SerializedName("target_type") val targetType: String,
    @SerializedName("target_id") val targetId: String,
    @SerializedName("viewed_at") val viewedAt: String? = null,
    @SerializedName("thumb_url") val thumbUrl: String? = null,
    val rowVersion: String? = null,
    val title: String? = null,
    val name: String? = null,
    val status: String? = null,
    val payload: JsonObject? = null,
)

@Keep
data class HistoryV2Change(
    val seq: String,
    val op: String,
    val targetType: String? = null,
    val targetId: String? = null,
    val viewedAt: String? = null,
    val enabled: Boolean? = null,
)

@Keep
data class HistoryV2Changes(
    val generation: String,
    val from: String?,
    val through: String,
    val base: String,
    val observedThrough: String,
    val hasMore: Boolean,
    val resetRequired: Boolean,
    val changes: List<HistoryV2Change>,
)

@Keep
data class HistoryV2Window(
    val generation: String,
    val status: String,
    val observedThrough: String,
    val before: String?,
    val nextCursor: String?,
    val items: List<HistoryV2Item>,
)

@Keep
data class HistoryV2Details(
    val generation: String,
    val status: String,
    val observedThrough: String,
    val items: List<HistoryV2Item>,
)

@Keep
internal data class HistoryWorkMetaHint(
    @SerializedName("x_restrict") val xRestrict: Long?,
    val digest: String?,
)

@Keep
internal data class HistoryWorkMetaCheck(
    val targetType: String,
    val targetId: String,
    val hint: HistoryWorkMetaHint?,
)

@Keep
internal data class HistoryWorkMetaCheckResult(
    val ok: Boolean?,
    val needMeta: Boolean?,
)

@Keep
internal data class HistoryWorkMetaSubmit(
    val targetType: String,
    val targetId: String,
    val payload: JsonObject,
)

@Keep
internal data class HistoryWorkMetaSubmitResult(val ok: Boolean?)

@Keep
data class HistoryV2Mutation(
    val operationId: String,
    val base: String,
    val op: String,
    val targetType: String? = null,
    val targetId: String? = null,
    val viewedAt: String? = null,
    val payload: JsonObject? = null,
    val enabled: Boolean? = null,
    val payloadMode: String? = null,
)

@Keep
data class HistoryV2Receipt(
    val operationId: String? = null,
    val generation: String? = null,
    val through: String? = null,
    val observedThrough: String? = null,
    val status: String? = null,
    val error: String? = null,
    val resetRequired: Boolean = false,
)

fun Response<HistoryV2Receipt>.historyReceipt(): HistoryV2Receipt? =
    body() ?: errorBody()?.use { source ->
        runCatching { Gson().fromJson(source.charStream(), HistoryV2Receipt::class.java) }.getOrNull()
    }

@Singleton
class HistoryV2Origin internal constructor(
    internal val api: () -> HistoryV2Api,
    internal val capability: suspend (Long) -> Boolean,
    internal val ordinaryAccount: (Long) -> AccountSessionProvider = AuthSessionManager::forAccount,
    internal val deviceEnrollment: suspend (Long) -> HistoryDeviceCapabilities = { HistoryDeviceCapabilities() },
    internal val firstDeviceEnrollment: suspend (Long) -> Boolean = { false },
    internal val legacyUpgradeEnabled: suspend (Long) -> Boolean = { false },
    internal val refreshForLegacyUpgrade: (Long, String) -> Boolean = { _, _ -> false },
) {
    @Inject constructor() : this(
        { Client.historyV2 },
        { uid -> Client.pixshaft.appConfig(uid, BuildConfig.FLAVOR).historyV2Enabled == true },
        deviceEnrollment = { uid ->
            val config = Client.pixshaft.appConfig(uid, BuildConfig.FLAVOR)
            HistoryDeviceCapabilities(
                pairing = config.historyDeviceEnrollmentEnabled == true,
                // Servers predating independent recovery omit the email capability.
                recovery = config.historyRecoveryEnabled == true && config.historyRecoveryEmailEnabled != null,
                emailRecovery = config.historyRecoveryEmailEnabled == true,
            )
        },
        firstDeviceEnrollment = { uid ->
            val config = Client.pixshaft.appConfig(uid, BuildConfig.FLAVOR)
            config.historyV2Enabled == true && config.historyFirstDeviceEnrollmentEnabled == true
        },
        legacyUpgradeEnabled = { uid ->
            Client.pixshaft.appConfig(uid, BuildConfig.FLAVOR).historyLegacyUpgradeEnabled == true
        },
        refreshForLegacyUpgrade = AuthSessionManager::refreshForLegacyHistoryUpgrade,
    )
}

@Singleton
class HistoryV2Transport @Inject constructor(
    private val credentials: HistoryV2Credentials,
    private val origin: HistoryV2Origin,
) {
    private val api get() = origin.api()

    private data class Capability(val viewer: HistoryViewer, val enabled: Boolean, val expiresAt: Long)

    @Volatile private var cachedCapability: Capability? = null

    internal fun knownCapability(viewer: HistoryViewer): Boolean? =
        cachedCapability?.takeIf { it.viewer == viewer && it.expiresAt > SystemClock.elapsedRealtime() }?.enabled

    suspend fun capability(viewer: HistoryViewer): Boolean {
        credentials.requireCurrent(viewer)
        knownCapability(viewer)?.let { return it }
        val enabled = origin.capability(viewer.uid)
        credentials.requireCurrent(viewer)
        cachedCapability = Capability(viewer, enabled, SystemClock.elapsedRealtime() + 60_000)
        return enabled
    }

    fun hasCredentials(viewer: HistoryViewer): Boolean = credentials.hasCredentials(viewer)

    suspend fun changes(viewer: HistoryViewer, after: String?): Response<HistoryV2Changes> = authorized(viewer) { account ->
        api.changes(account, after)
    }

    suspend fun windows(
        viewer: HistoryViewer,
        types: List<String>,
        before: String?,
    ): Response<HistoryV2Window> = authorized(viewer) { account ->
        api.windows(account, types.joinToString(","), before)
    }

    internal suspend fun search(
        viewer: HistoryViewer,
        types: List<String>,
        query: String,
        before: String?,
    ): Response<HistoryV2Window> = authorized(viewer) { account ->
        api.search(account, HistoryV2SearchRequest(types, query, before))
    }

    suspend fun details(viewer: HistoryViewer, keys: List<HistoryV2Key>): Response<HistoryV2Details> = authorized(viewer) { account ->
        api.details(account, HistoryV2DetailRequest(keys))
    }

    internal suspend fun checkWorkMeta(viewer: HistoryViewer, request: HistoryWorkMetaCheck) =
        authorized(viewer) { account -> api.checkWorkMeta(account, request) }

    internal suspend fun submitWorkMeta(viewer: HistoryViewer, request: HistoryWorkMetaSubmit) =
        authorized(viewer) { account -> api.submitWorkMeta(account, request) }

    suspend fun mutate(viewer: HistoryViewer, mutation: HistoryV2Mutation): Response<HistoryV2Receipt> = authorized(viewer) { account ->
        api.mutate(account, mutation)
    }

    private suspend fun <T> authorized(
        viewer: HistoryViewer,
        request: suspend (SessionProvider) -> Response<T>,
    ): Response<T> {
        val account = credentials.forAccount(viewer)
        return bound(viewer) { request(account) }.also { response ->
            if (response.hasTerminalHistoryAuthorizationError()) account.clearCurrentSession()
        }
    }

    private fun Response<*>.hasTerminalHistoryAuthorizationError(): Boolean {
        val reason = headers()["X-Pixshaft-Auth-Error"]
        return when (code()) {
            401 -> reason == "session_revoked" || reason == "session_expired"
            403 -> reason == "history_verification_required"
            else -> false
        }
    }

    private suspend fun <T> bound(viewer: HistoryViewer, request: suspend () -> Response<T>): Response<T> {
        credentials.requireCurrent(viewer)
        val response = request()
        if (!credentials.isCurrent(viewer)) {
            response.errorBody()?.close()
            credentials.requireCurrent(viewer)
        }
        return response
    }
}
