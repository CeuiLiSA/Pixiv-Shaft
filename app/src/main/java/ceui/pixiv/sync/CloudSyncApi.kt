package ceui.pixiv.sync

import androidx.annotation.Keep
import ceui.pixiv.auth.AuthSessionManager
import ceui.pixiv.safe.auth.SessionProvider
import com.google.gson.JsonElement
import javax.inject.Inject
import javax.inject.Singleton
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Query
import retrofit2.http.Tag

/**
 * 跨端云同步 V2 Retrofit 契约（部署在主 API `https://pixshaft.com`）。
 * 详见 `docs/cloud-sync-v2.md`。
 */
interface CloudSyncApi {
    @GET("v2/sync/meta")
    suspend fun getMeta(
        @Tag account: SessionProvider,
    ): Response<CloudSyncMetaDto>

    @GET("v2/sync/changes")
    suspend fun getChanges(
        @Tag account: SessionProvider,
        @Query("collections") collections: String,
        @Query("after") after: Long,
        @Query("limit") limit: Int,
        @Query("generation") generation: String? = null,
    ): Response<CloudSyncChangesDto>

    @POST("v2/sync/mutations")
    suspend fun postMutations(
        @Tag account: SessionProvider,
        @Body body: CloudSyncMutationsRequestDto,
    ): Response<CloudSyncMutationsResponseDto>
}

@Keep
data class CloudSyncMetaDto(
    val enabled: Boolean = false,
    val generation: String? = null,
    val tombstoneRetentionDays: Int? = null,
    val maxBatchSize: Int? = null,
    val serverTime: Long? = null,
    val collections: Map<String, Long>? = null,
)

@Keep
data class CloudSyncRecordDto(
    val collection: String? = null,
    val entityKey: String? = null,
    val deleted: Boolean = false,
    val rev: Long = 0L,
    val seq: Long = 0L,
    val updatedAt: Long = 0L,
    val payload: JsonElement? = null,
) {
    fun toDomain(): SyncRecord? {
        val col = collection?.trim().orEmpty()
        val key = entityKey?.trim().orEmpty()
        if (col.isEmpty() || key.isEmpty()) return null
        val payloadJson = if (deleted || payload == null || payload.isJsonNull) {
            null
        } else {
            CloudSyncJson.gson.toJson(payload)
        }
        return SyncRecord(
            collection = col,
            entityKey = key,
            deleted = deleted,
            rev = rev,
            seq = seq,
            updatedAt = updatedAt,
            payloadJson = payloadJson,
        )
    }
}

@Keep
data class CloudSyncChangesDto(
    val generation: String? = null,
    val fromSeq: Long = 0L,
    val throughSeq: Long = 0L,
    val hasMore: Boolean = false,
    val resetRequired: Boolean = false,
    val serverTime: Long = 0L,
    val items: List<CloudSyncRecordDto>? = null,
)

@Keep
data class CloudSyncMutationItemDto(
    val opId: String,
    val collection: String,
    val entityKey: String,
    val deleted: Boolean,
    val clientUpdatedAt: Long,
    val baseRev: Long,
    val payload: JsonElement? = null,
)

@Keep
data class CloudSyncMutationsRequestDto(
    val deviceId: String,
    val clientTime: Long,
    val mutations: List<CloudSyncMutationItemDto>,
)

@Keep
data class CloudSyncMutationResultDto(
    val opId: String? = null,
    val collection: String? = null,
    val entityKey: String? = null,
    val status: String? = null,
    val rev: Long = 0L,
    val seq: Long = 0L,
    val item: CloudSyncRecordDto? = null,
)

@Keep
data class CloudSyncMutationsResponseDto(
    val generation: String? = null,
    val throughSeq: Long = 0L,
    val serverTime: Long = 0L,
    val results: List<CloudSyncMutationResultDto>? = null,
)

@Singleton
class CloudSyncTransport internal constructor(
    private val apiProvider: () -> CloudSyncApi,
    private val sessionProviderForUid: (Long) -> SessionProvider,
) : SyncTransport {
    @Inject
    constructor(
        api: CloudSyncApi,
        authSessionManager: AuthSessionManager,
    ) : this(
        apiProvider = { api },
        sessionProviderForUid = { uid -> authSessionManager.forAccount(uid) },
    )

    override suspend fun fetchMeta(uid: Long): SyncMeta {
        val response = apiProvider().getMeta(sessionProviderForUid(uid))
        if (response.code() == 404 || response.code() == 501) {
            response.errorBody()?.close()
            return SyncMeta(enabled = false, generation = "")
        }
        val body = requireBody(response)
        return SyncMeta(
            enabled = body.enabled,
            generation = body.generation.orEmpty(),
            tombstoneRetentionDays = (body.tombstoneRetentionDays ?: 90).coerceIn(1, 3650),
            maxBatchSize = (body.maxBatchSize ?: 50).coerceIn(1, 100),
            serverTime = body.serverTime ?: 0L,
            collections = body.collections.orEmpty(),
        )
    }

    override suspend fun fetchChanges(
        uid: Long,
        collections: Set<String>,
        afterSeq: Long,
        limit: Int,
        generation: String?,
    ): SyncChangesPage {
        val response = apiProvider().getChanges(
            account = sessionProviderForUid(uid),
            collections = collections.sorted().joinToString(","),
            after = afterSeq,
            limit = limit,
            generation = generation?.takeIf { it.isNotBlank() },
        )
        val body = requireBody(response)
        return SyncChangesPage(
            generation = body.generation.orEmpty(),
            fromSeq = body.fromSeq,
            throughSeq = body.throughSeq,
            hasMore = body.hasMore,
            resetRequired = body.resetRequired,
            serverTime = body.serverTime,
            items = body.items.orEmpty().mapNotNull { it.toDomain() },
        )
    }

    override suspend fun pushMutations(
        uid: Long,
        deviceId: String,
        clientTimeMs: Long,
        mutations: List<SyncMutationInput>,
    ): SyncMutationBatchResponse {
        val request = CloudSyncMutationsRequestDto(
            deviceId = deviceId,
            clientTime = clientTimeMs,
            mutations = mutations.map { item ->
                CloudSyncMutationItemDto(
                    opId = item.opId,
                    collection = item.collection,
                    entityKey = item.entityKey,
                    deleted = item.deleted,
                    clientUpdatedAt = item.clientUpdatedAt,
                    baseRev = item.baseRev,
                    payload = if (item.deleted) null else CloudSyncJson.toJsonElementOrNull(item.payloadJson),
                )
            },
        )
        val response = apiProvider().postMutations(
            account = sessionProviderForUid(uid),
            body = request,
        )
        val body = requireBody(response)
        val results = body.results.orEmpty().mapNotNull { dto ->
            val col = dto.collection?.trim().orEmpty()
            val key = dto.entityKey?.trim().orEmpty()
            val status = parseStatus(dto.status) ?: return@mapNotNull null
            if (col.isEmpty() || key.isEmpty()) return@mapNotNull null
            SyncMutationResult(
                opId = dto.opId.orEmpty(),
                collection = col,
                entityKey = key,
                status = status,
                rev = dto.rev,
                seq = dto.seq,
                authoritativeItem = dto.item?.toDomain(),
            )
        }
        return SyncMutationBatchResponse(
            generation = body.generation.orEmpty(),
            throughSeq = body.throughSeq,
            serverTime = body.serverTime,
            results = results,
        )
    }

    private fun <T> requireBody(response: Response<T>): T {
        if (!response.isSuccessful) {
            val retryAfter = response.headers()["Retry-After"]?.toLongOrNull()
            response.errorBody()?.close()
            throw SyncHttpException(
                statusCode = response.code(),
                retryAfterSeconds = retryAfter,
                message = "Sync HTTP ${response.code()}",
            )
        }
        return response.body() ?: throw SyncHttpException(
            statusCode = response.code(),
            message = "Empty sync response body",
        )
    }

    private fun parseStatus(raw: String?): SyncMutationStatus? = when (raw?.trim()?.lowercase()) {
        "applied" -> SyncMutationStatus.APPLIED
        "merged" -> SyncMutationStatus.MERGED
        "stale_ignored" -> SyncMutationStatus.STALE_IGNORED
        "invalid" -> SyncMutationStatus.INVALID
        else -> null
    }
}
