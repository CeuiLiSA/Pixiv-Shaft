package ceui.pixiv.auth

import ceui.lisa.BuildConfig
import ceui.lisa.activities.Shaft
import ceui.lisa.http.CfPreferredDns
import ceui.lisa.http.FirstPartyCronetInterceptor
import ceui.pixiv.api.ClientManager
import ceui.pixiv.safe.auth.AuthSession
import ceui.pixiv.shaftapi.ShaftHmac
import com.google.gson.annotations.SerializedName
import java.util.concurrent.TimeUnit
import okhttp3.Authenticator
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okio.Buffer
import retrofit2.Call
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST

internal interface AuthApi {

    @POST("v1/auth/session")
    fun createSession(
        @Body body: CreateSessionRequest,
        @Header("Authorization") activation: String? = null,
    ): Call<TokenResponse>

    @POST("v1/auth/token")
    fun refreshSession(
        @Header("Idempotency-Key") attemptId: String,
        @Body body: RefreshSessionRequest,
    ): Call<TokenResponse>

    @POST("v1/auth/logout")
    fun logout(@Body body: LogoutRequest): Call<Unit>

    @POST("v1/auth/debug/activate")
    suspend fun activateDebug(
        @Header("Idempotency-Key") attemptId: String,
        @Body body: DebugActivationRequest,
    ): retrofit2.Response<DebugActivationResponse>

    @GET("v1/auth/debug/status")
    suspend fun debugStatus(@Header("Authorization") activation: String): retrofit2.Response<DebugActivationResponse>

    @DELETE("v1/auth/debug/activation")
    suspend fun revokeDebug(
        @Header("Authorization") activation: String,
    ): retrofit2.Response<Unit>
}

internal class DebugActivationRequest(
    @SerializedName("key") val key: String,
    @SerializedName("device_id") val deviceId: String,
)

internal class DebugActivationResponse(
    @SerializedName("activation") val activation: String?,
    @SerializedName("uid") val boundUid: Long?,
    @SerializedName("expires_at") val expiresAt: Long,
    @SerializedName("server_time") val serverTime: Long,
    @SerializedName("state") val state: String?,
)

internal data class CreateSessionRequest(
    @SerializedName("grant_type") val grantType: String = "app_hmac",
    @SerializedName("uid") val uid: Long,
    @SerializedName("device_id") val deviceId: String,
)

internal data class RefreshSessionRequest(
    @SerializedName("grant_type") val grantType: String = "refresh_token",
    @SerializedName("refresh_token") val refreshToken: String,
    @SerializedName("device_id") val deviceId: String,
    @SerializedName("history_legacy_public_key") val historyLegacyPublicKey: String? = null,
)

internal data class LogoutRequest(
    @SerializedName("refresh_token") val refreshToken: String,
    @SerializedName("device_id") val deviceId: String,
)

internal data class TokenResponse(
    @SerializedName("token_type") val tokenType: String = "",
    @SerializedName("access_token") val accessToken: String = "",
    @SerializedName("access_expires_at") val accessExpiresAt: Long = 0L,
    @SerializedName("refresh_token") val refreshToken: String = "",
    @SerializedName("refresh_expires_at") val refreshExpiresAt: Long = 0L,
    @SerializedName("session_id") val sessionId: String = "",
    @SerializedName("uid") val uid: Long = 0L,
    @SerializedName("generation") val generation: Long = 0L,
    @SerializedName("history_legacy_upgrade") val historyLegacyUpgrade: String? = null,
)

internal fun TokenResponse.toSession(
    expectedUid: Long,
    expectedDeviceId: String,
    authorizationId: String? = null,
): AuthSession? {
    if (tokenType != "Bearer" || uid != expectedUid || uid <= 0L) return null
    if (sessionId.isBlank() || expectedDeviceId.isBlank()) return null
    if (!accessToken.startsWith("ps_at_") || !refreshToken.startsWith("ps_rt_")) return null
    val debug = authorizationId != null
    if (debug != accessToken.startsWith("ps_at_dbg_") || debug != refreshToken.startsWith("ps_rt_dbg_")) return null
    if (accessExpiresAt <= 0L || refreshExpiresAt < accessExpiresAt ||
        (!debug && refreshExpiresAt == accessExpiresAt) || generation <= 0L
    ) {
        return null
    }
    return AuthSession(
        uid = uid,
        sessionId = sessionId,
        deviceId = expectedDeviceId,
        accessToken = accessToken,
        accessExpiresAt = accessExpiresAt,
        refreshToken = refreshToken,
        refreshExpiresAt = refreshExpiresAt,
        generation = generation,
        authorizationId = authorizationId,
    )
}

/**
 * Naked auth client. It must never inherit the main client's authenticator: a 401 from the token
 * endpoint cannot be allowed to recursively refresh itself.
 */
internal object AuthNetwork {
    val api: AuthApi by lazy { createApi(ClientManager.PIXSHAFT_API_HOST) }
    val mediaApi: AuthApi by lazy { createApi(ClientManager.MEDIA_API_HOST) }

    private fun createApi(baseUrl: String): AuthApi {
        val client =
            (
                if (baseUrl == ClientManager.MEDIA_API_HOST) {
                    ceui.pixiv.shaftapi.MediaHttpTransport.apiClient.newBuilder().apply {
                        interceptors().removeAll { it is FirstPartyCronetInterceptor }
                    }
                } else {
                    OkHttpClient.Builder().addInterceptor(ceui.pixiv.shaftapi.ClientVersionInterceptor())
                }
                )
                .dns(CfPreferredDns)
                .connectTimeout(6, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .authenticator(Authenticator.NONE)
                .followRedirects(!BuildConfig.DEBUG)
                // Bootstrap is authenticated with the existing native app secret.
                // Pixiv OAuth credentials never enter this first-party client.
                .addInterceptor { chain ->
                    val request = chain.request()
                    val body = request.body
                    if (
                        !request.url.encodedPath.endsWith("/v1/auth/session") ||
                        body == null ||
                        request.header("Authorization") != null ||
                        !ShaftHmac.isConfigured
                    ) {
                        chain.proceed(request)
                    } else {
                        val raw = Buffer().also { body.writeTo(it) }.readUtf8()
                        chain.proceed(
                            request
                                .newBuilder()
                                .header("X-Shaft-Sign", ShaftHmac.signHex(raw))
                                .build()
                        )
                    }
                }
                .apply {
                    FirstPartyCronetInterceptor.installOn(
                        this,
                        Shaft.getContext(),
                        followRedirects = !BuildConfig.DEBUG,
                        retryOnConnectionFailure = true,
                    )
                }
                .build()

        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .addConverterFactory(GsonConverterFactory.create())
            .client(client)
            .build()
            .create(AuthApi::class.java)
    }
}
