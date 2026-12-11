package ceui.pixiv.qrlogin

import androidx.annotation.Keep
import ceui.pixiv.api.Client
import ceui.pixiv.safe.auth.SessionProvider
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.POST
import retrofit2.http.Tag

interface QrLoginApi {
    @POST("v2/auth/qr/create")
    suspend fun create(
        @Body body: QrCreateRequestDto,
    ): Response<QrCreateResponseDto>

    @POST("v2/auth/qr/poll")
    suspend fun poll(
        @Body body: QrPollRequestDto,
    ): Response<QrPollResponseDto>

    @POST("v2/auth/qr/cancel")
    suspend fun cancel(
        @Body body: QrPollRequestDto,
    ): Response<QrActionResponseDto>

    @POST("v2/auth/qr/scan")
    suspend fun scan(
        @Tag account: SessionProvider,
        @Body body: QrScanRequestDto,
    ): Response<QrScanResponseDto>

    @POST("v2/auth/qr/approve")
    suspend fun approve(
        @Tag account: SessionProvider,
        @Body body: QrApproveRequestDto,
    ): Response<QrActionResponseDto>

    @POST("v2/auth/qr/reject")
    suspend fun reject(
        @Tag account: SessionProvider,
        @Body body: QrRejectRequestDto,
    ): Response<QrActionResponseDto>
}

@Keep
data class QrCreateRequestDto(
    val platform: String = "android",
    val deviceName: String,
    val appVersion: String,
    val targetPublicKey: String,
)

@Keep
data class QrCreateResponseDto(
    val sessionId: String? = null,
    val pinCode: String? = null,
    val pollSecret: String? = null,
    val expiresAt: Long = 0L,
    val ttlSeconds: Int = 120,
    val pollIntervalMs: Int = 2000,
    val serverTime: Long = 0L,
)

@Keep
data class QrPollRequestDto(
    val sessionId: String,
    val pollSecret: String,
)

@Keep
data class QrScannerInfoDto(
    val uid: Long = 0L,
    val name: String? = null,
    val platform: String? = null,
    val deviceName: String? = null,
)

@Keep
data class QrPollResponseDto(
    val status: String? = null,
    val expiresAt: Long? = null,
    val serverTime: Long? = null,
    val scanner: QrScannerInfoDto? = null,
    val payload: EncryptedQrPayload? = null,
)

@Keep
data class QrScanRequestDto(
    val sessionId: String? = null,
    val pinCode: String? = null,
    val accountName: String,
    val platform: String = "android",
    val deviceName: String,
)

@Keep
data class QrScanResponseDto(
    val sessionId: String? = null,
    val status: String? = null,
    val targetPlatform: String? = null,
    val targetDeviceName: String? = null,
    val targetAppVersion: String? = null,
    val targetPublicKey: String? = null,
    val expiresAt: Long = 0L,
    val serverTime: Long = 0L,
)

@Keep
data class QrApproveRequestDto(
    val sessionId: String,
    val scannerPublicKey: String,
    val ciphertext: String,
    val iv: String,
    val tag: String,
)

@Keep
data class QrRejectRequestDto(
    val sessionId: String,
)

@Keep
data class QrActionResponseDto(
    val ok: Boolean = false,
    val status: String? = null,
    val serverTime: Long = 0L,
)

@Keep
internal data class QrErrorResponseDto(
    val error: String? = null,
)

@Module
@InstallIn(SingletonComponent::class)
object QrLoginModule {
    @Provides
    fun qrLoginApi(): QrLoginApi = Client.qrLogin
}
