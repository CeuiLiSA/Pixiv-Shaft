package ceui.pixiv.ui.publish

import android.content.Context
import ceui.lisa.R
import ceui.pixiv.api.API
import ceui.pixiv.api.model.ErrorResp
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.session.SessionManager
import com.google.gson.Gson
import com.tencent.mmkv.MMKV
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.net.SocketTimeoutException
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import retrofit2.HttpException
import timber.log.Timber

interface PublishDraftStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun remove(key: String)
}

internal class MmkvPublishDraftStore(private val mmkv: MMKV) : PublishDraftStore {
    override fun getString(key: String): String? = mmkv.decodeString(key)
    override fun putString(key: String, value: String) {
        mmkv.encode(key, value)
    }

    override fun getBoolean(key: String, default: Boolean): Boolean = mmkv.decodeBool(key, default)
    override fun putBoolean(key: String, value: Boolean) {
        mmkv.encode(key, value)
    }

    override fun remove(key: String) {
        mmkv.removeValueForKey(key)
    }
}

@Singleton
class PublishRepository internal constructor(
    private val apiProvider: Provider<API>,
    private val mediaGateway: PublishMediaGateway,
    private val draftStore: PublishDraftStore,
    private val objectPool: ObjectPool?,
    private val currentUidProvider: () -> Long,
    private val errorMessageResolver: (PublishErrorKind, String?) -> String,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val maxPollAttempts: Int = DEFAULT_MAX_POLL_ATTEMPTS,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        apiProvider: Provider<API>,
        mediaPreparer: PublishMediaPreparer,
        mmkv: MMKV,
        objectPool: ObjectPool,
        sessionManager: SessionManager,
    ) : this(
        apiProvider = apiProvider,
        mediaGateway = mediaPreparer,
        draftStore = MmkvPublishDraftStore(mmkv),
        objectPool = objectPool,
        currentUidProvider = { sessionManager.loggedInUid },
        errorMessageResolver = { kind, detail -> defaultErrorMessage(context, kind, detail) },
    )

    suspend fun inspectMedia(uriString: String): PublishMediaItem =
        mediaGateway.inspectUri(uriString)

    suspend fun fetchRecommendedTags(): List<PublishTagItem> =
        try {
            PublishTagParser.parse(apiProvider.get().getUploadRecommendedTags())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.tag(TAG).w(e, "fetchRecommendedTags failed")
            emptyList()
        }

    suspend fun suggestTags(word: String): List<PublishTagItem> {
        val clean = PublishTagNormalizer.normalize(word)
        if (clean.isEmpty()) return emptyList()
        return try {
            PublishTagParser.parse(apiProvider.get().getUploadTagSuggestions(clean))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.tag(TAG).w(e, "suggestTags failed for word=%s", clean)
            emptyList()
        }
    }

    /**
     * 完整投稿流水线：
     * 1. 准备与校验媒体负载（必要时自动转码 WebP/HEIC 为 JPG/PNG）；
     * 2. 调用 `POST /v2/upload/illust` 流式上传并汇报字节进度；
     * 3. 拿到 `convert_key` 后轮询 `POST /v1/upload/status` 直到 `COMPLETE`；
     * 4. 拉取新作品详情（`GET /v1/illust/detail`）写入 `ObjectPool`，清理本地草稿。
     */
    suspend fun publishIllust(
        draft: PublishDraftData,
        onStage: (PublishStage) -> Unit,
    ): PublishStage {
        var payload: PreparedUploadPayload? = null
        return try {
            onStage(PublishStage.Preparing(1, draft.media.size.coerceAtLeast(1)))
            payload = mediaGateway.prepareUpload(
                draft = draft,
                onPreparing = { idx, total ->
                    onStage(PublishStage.Preparing(idx, total))
                },
                onUploadProgress = { sent, total, percent ->
                    onStage(PublishStage.Uploading(sent, total, percent))
                },
            )

            onStage(PublishStage.Uploading(0L, payload.totalFileBytes, 0))
            val uploadResp = apiProvider.get().uploadIllust(payload.parts)
            val convertKey = uploadResp.convert_key?.trim().orEmpty()
            if (convertKey.isEmpty()) {
                return PublishStage.Failed(
                    errorMessageResolver(PublishErrorKind.MISSING_CONVERT_KEY, null),
                ).also(onStage)
            }

            val processingStartedAtMs = System.currentTimeMillis()
            var transientErrors = 0
            for (attempt in 1..maxPollAttempts) {
                val elapsedSec = ((System.currentTimeMillis() - processingStartedAtMs) / 1000L).toInt().coerceAtLeast(0)
                onStage(PublishStage.Processing(convertKey, attempt, elapsedSec))
                if (pollIntervalMs > 0L) {
                    delay(pollIntervalMs)
                }
                val statusResp = try {
                    apiProvider.get().getUploadStatus(convertKey).also {
                        transientErrors = 0
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    transientErrors++
                    Timber.tag(TAG).w(e, "status poll attempt=%d transient=%d", attempt, transientErrors)
                    if (transientErrors >= MAX_TRANSIENT_POLL_ERRORS) {
                        throw e
                    }
                    continue
                }

                val status = statusResp.status?.trim()?.uppercase().orEmpty()
                when {
                    status == "COMPLETE" || status == "SUCCESS" -> {
                        val illustId = statusResp.illust_id
                        val illust = if (illustId > 0L) {
                            try {
                                apiProvider.get().getIllust(illustId).illust
                                    ?.also { fetched -> objectPool?.update(fetched) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                Timber.tag(TAG).w(e, "post-publish getIllust(%d) failed", illustId)
                                null
                            }
                        } else {
                            null
                        }
                        clearDraft()
                        markGuidelinesAcknowledged()
                        return PublishStage.Succeeded(illustId, illust).also(onStage)
                    }
                    status == "RUNNING" || status == "PROCESSING" || status == "PENDING" || status.isEmpty() -> {
                        // 继续等待服务端转码完成
                    }
                    else -> {
                        val detail = statusResp.error_message?.takeIf { it.isNotBlank() }
                        return PublishStage.Failed(
                            errorMessageResolver(PublishErrorKind.SERVER_CONVERT_FAILED, detail),
                        ).also(onStage)
                    }
                }
            }

            PublishStage.Failed(
                errorMessageResolver(PublishErrorKind.POLL_TIMEOUT, null),
            ).also(onStage)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.tag(TAG).e(e, "publishIllust failed")
            PublishStage.Failed(resolveThrowableMessage(e)).also(onStage)
        } finally {
            payload?.cleanup?.invoke()
        }
    }

    fun hasSavedDraft(): Boolean {
        val raw = draftStore.getString(draftKey()) ?: return false
        return PublishDraftCodec.decode(raw)?.hasMeaningfulContent == true
    }

    fun loadSavedDraft(): PublishDraftData? {
        val raw = draftStore.getString(draftKey()) ?: return null
        return PublishDraftCodec.decode(raw)?.takeIf { it.hasMeaningfulContent }
    }

    fun saveDraft(draft: PublishDraftData) {
        if (!draft.hasMeaningfulContent) {
            clearDraft()
            return
        }
        draftStore.putString(draftKey(), PublishDraftCodec.encode(draft))
    }

    fun clearDraft() {
        draftStore.remove(draftKey())
    }

    fun isGuidelinesAcknowledged(): Boolean =
        draftStore.getBoolean(guidelinesKey(), false)

    fun markGuidelinesAcknowledged() {
        draftStore.putBoolean(guidelinesKey(), true)
    }

    private fun draftKey(): String = "publish_illust_draft_v1_${currentUidProvider()}"
    private fun guidelinesKey(): String = "publish_illust_guidelines_ack_v1_${currentUidProvider()}"

    internal fun resolveThrowableMessage(t: Throwable): String {
        if (t is HttpException) {
            val serverMessage = extractPixivHttpError(t)
            if (!serverMessage.isNullOrBlank()) {
                return serverMessage
            }
            return errorMessageResolver(PublishErrorKind.HTTP_ERROR, t.code().toString())
        }
        if (t is SocketTimeoutException) {
            return errorMessageResolver(PublishErrorKind.NETWORK_TIMEOUT, null)
        }
        if (t is IOException) {
            return errorMessageResolver(PublishErrorKind.NETWORK_IO, t.localizedMessage)
        }
        return errorMessageResolver(PublishErrorKind.UNKNOWN, t.localizedMessage)
    }

    enum class PublishErrorKind {
        MISSING_CONVERT_KEY,
        SERVER_CONVERT_FAILED,
        POLL_TIMEOUT,
        HTTP_ERROR,
        NETWORK_TIMEOUT,
        NETWORK_IO,
        UNKNOWN,
    }

    companion object {
        private const val TAG = "PublishRepository"
        private const val DEFAULT_POLL_INTERVAL_MS = 2_500L
        private const val DEFAULT_MAX_POLL_ATTEMPTS = 48
        private const val MAX_TRANSIENT_POLL_ERRORS = 3
        private val gson = Gson()

        internal fun extractPixivHttpError(exception: HttpException): String? {
            val raw = runCatching { exception.response()?.errorBody()?.string() }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: return null
            val parsed = runCatching { gson.fromJson(raw, ErrorResp::class.java) }.getOrNull()
            val err = parsed?.error
            return listOfNotNull(err?.user_message, err?.message, err?.reason)
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
        }

        private fun defaultErrorMessage(
            context: Context,
            kind: PublishErrorKind,
            detail: String?,
        ): String = when (kind) {
            PublishErrorKind.MISSING_CONVERT_KEY -> context.getString(R.string.publish_error_missing_key)
            PublishErrorKind.SERVER_CONVERT_FAILED ->
                detail ?: context.getString(R.string.publish_error_server_convert_failed)
            PublishErrorKind.POLL_TIMEOUT -> context.getString(R.string.publish_error_poll_timeout)
            PublishErrorKind.HTTP_ERROR -> context.getString(R.string.publish_error_http_code, detail.orEmpty())
            PublishErrorKind.NETWORK_TIMEOUT -> context.getString(R.string.publish_error_timeout)
            PublishErrorKind.NETWORK_IO -> context.getString(R.string.publish_error_network)
            PublishErrorKind.UNKNOWN -> detail?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.publish_error_unknown)
        }
    }
}
