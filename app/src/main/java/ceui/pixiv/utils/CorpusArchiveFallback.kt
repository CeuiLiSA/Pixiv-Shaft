package ceui.pixiv.utils

import ceui.lisa.models.ObjectSpec
import ceui.lisa.models.ProfileBean
import ceui.lisa.models.UserDetailResponse
import ceui.lisa.models.WorkspaceBean
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.cache.withoutViewerState
import ceui.pixiv.shaftapi.ArtistHubItem
import ceui.pixiv.ui.prime.CorpusTopicSupport
import ceui.pixiv.ui.prime.corpusMaxRestrict
import ceui.pixiv.ui.usage.MembershipTier
import com.google.gson.Gson
import com.google.gson.JsonElement
import java.util.Collections
import java.util.LinkedHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException
import timber.log.Timber

/**
 * PixShaft 归档冷热兜底（`GET /v1/corpus/work` 与 `GET /v1/artists/{uid}`）。
 *
 * **严格串行兜底原则**：
 * - 绝不与 Pixiv 官方接口并发调用；
 * - 仅在 Pixiv 官方接口返回 404 / 已删除 / 受限不可见（或 400/403/404 HTTP 错误）之后触发一次；
 * - 断网 / 超时 / 429 / 5xx 等传输层错误绝不误打归档接口，避免错误态被掩盖。
 */
object CorpusArchiveFallback {

    private const val FALLBACK_TIMEOUT_MS = 2_500L
    private const val MAX_TRACKED_IDS = 256

    private val archiveGson: Gson by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Gson()
    }

    private val recoveredIllustIds: MutableMap<Long, Boolean> = Collections.synchronizedMap(
        object : LinkedHashMap<Long, Boolean>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?): Boolean =
                size > MAX_TRACKED_IDS
        },
    )

    private val recoveredNovelIds: MutableMap<Long, Boolean> = Collections.synchronizedMap(
        object : LinkedHashMap<Long, Boolean>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?): Boolean =
                size > MAX_TRACKED_IDS
        },
    )

    fun isArchivedIllust(id: Long): Boolean = recoveredIllustIds.containsKey(id)

    fun isArchivedNovel(id: Long): Boolean = recoveredNovelIds.containsKey(id)

    fun clearArchivedIllust(id: Long) {
        recoveredIllustIds.remove(id)
    }

    fun clearArchivedNovel(id: Long) {
        recoveredNovelIds.remove(id)
    }

    /**
     * 只有「Pixiv 明确回复不可见/删除」才允许触发归档兜底：
     * - `error == null`（例如 app-api 返回 `visible=false` 且 web-api 也无此作）；
     * - HTTP 400 / 403 / 404（Pixiv 已删除或限制查看）。
     * 断网（IOException）、429 限流、5xx 服务端异常一律返回 false。
     */
    fun isEligibleError(error: Throwable?): Boolean {
        if (error == null) return true
        if (error is HttpException) {
            return error.code() in ELIGIBLE_HTTP_CODES
        }
        return false
    }

    suspend fun fetchArchivedIllust(
        illustId: Long,
        r18: Int = corpusMaxRestrict(),
        updatePool: Boolean = true,
        hasProAccess: Boolean = CorpusTopicSupport.hasTierAccess(MembershipTier.PRO),
    ): Illust? {
        if (illustId <= 0L || !hasProAccess) return null
        return withContext(Dispatchers.IO) {
            try {
                val resp = withTimeoutOrNull(FALLBACK_TIMEOUT_MS) {
                    Client.pixshaft.corpusWork(kind = "illust", id = illustId, r18 = r18)
                } ?: return@withContext null
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body() ?: return@withContext null
                if (!body.ok) return@withContext null
                val illust = parseArchivedIllust(body.work, expectedId = illustId, gson = archiveGson)
                    ?: return@withContext null
                recoveredIllustIds[illustId] = true
                if (updatePool) {
                    ObjectPool.seedUntrusted(illust)
                }
                Timber.d("Recovered illust=%d from PixShaft archive (source=%s)", illustId, body.source)
                illust
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                Timber.d(e, "Archive fallback skipped for illust=%d", illustId)
                null
            }
        }
    }

    suspend fun fetchArchivedNovel(
        novelId: Long,
        r18: Int = corpusMaxRestrict(),
        hasProAccess: Boolean = CorpusTopicSupport.hasTierAccess(MembershipTier.PRO),
    ): Novel? {
        if (novelId <= 0L || !hasProAccess) return null
        return withContext(Dispatchers.IO) {
            try {
                val resp = withTimeoutOrNull(FALLBACK_TIMEOUT_MS) {
                    Client.pixshaft.corpusWork(kind = "novel", id = novelId, r18 = r18)
                } ?: return@withContext null
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body() ?: return@withContext null
                if (!body.ok) return@withContext null
                val novel = parseArchivedNovel(body.work, expectedId = novelId, gson = archiveGson)
                    ?: return@withContext null
                recoveredNovelIds[novelId] = true
                seedUntrustedNovel(novel)
                Timber.d("Recovered novel=%d from PixShaft archive (source=%s)", novelId, body.source)
                novel
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                Timber.d(e, "Archive fallback skipped for novel=%d", novelId)
                null
            }
        }
    }

    suspend fun fetchArchivedArtistDetail(
        userId: Long,
        r18: Int = corpusMaxRestrict(),
        hasMaxAccess: Boolean = CorpusTopicSupport.hasTierAccess(MembershipTier.MAX),
    ): UserDetailResponse? {
        if (userId <= 0L || !hasMaxAccess) return null
        return withContext(Dispatchers.IO) {
            try {
                val resp = withTimeoutOrNull(FALLBACK_TIMEOUT_MS) {
                    Client.pixshaft.artistDetail(uid = userId, r18 = r18)
                } ?: return@withContext null
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body() ?: return@withContext null
                val item = body.artist?.takeIf { body.ok } ?: return@withContext null
                val detail = mapArtistArchiveToUserDetail(item, expectedUserId = userId)
                    ?: return@withContext null
                Timber.d("Recovered artist=%d from PixShaft archive (source=%s)", userId, body.source)
                detail
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                Timber.d(e, "Archive fallback skipped for artist=%d", userId)
                null
            }
        }
    }

    internal fun seedUntrustedNovel(novel: Novel) {
        val sanitized = novel.copy(is_bookmarked = null, user = novel.user?.withoutViewerState())
        val authorId = sanitized.user?.id ?: 0L
        val authorAbsent =
            authorId > 0L &&
                ObjectPool.current<User>(authorId) == null &&
                ObjectPool.currentUserFollowed(authorId) == null
        ObjectPool.markViewerStateUntrusted(sanitized.id, ObjectSpec.KNovel)
        ObjectPool.update(sanitized)
        sanitized.user?.let { ObjectPool.update(it) }
        if (authorAbsent) {
            ObjectPool.markViewerStateUntrusted(authorId, ObjectSpec.KUser)
        }
    }

    internal fun parseArchivedIllust(
        raw: JsonElement?,
        expectedId: Long,
        gson: Gson = Gson(),
    ): Illust? {
        if (raw == null || !raw.isJsonObject) return null
        val parsed = runCatching { gson.fromJson(raw, Illust::class.java) }.getOrNull() ?: return null
        if (parsed.id != expectedId || parsed.id <= 0L) return null
        val hasAnyImage = !parsed.image_urls?.large.isNullOrBlank() ||
            !parsed.image_urls?.medium.isNullOrBlank() ||
            !parsed.image_urls?.square_medium.isNullOrBlank()
        if (!hasAnyImage) return null
        return parsed.withoutViewerState().copy(visible = true)
    }

    internal fun parseArchivedNovel(
        raw: JsonElement?,
        expectedId: Long,
        gson: Gson = Gson(),
    ): Novel? {
        if (raw == null || !raw.isJsonObject) return null
        val parsed = runCatching { gson.fromJson(raw, Novel::class.java) }.getOrNull() ?: return null
        if (parsed.id != expectedId || parsed.id <= 0L) return null
        return parsed.copy(
            visible = true,
            is_bookmarked = null,
            user = parsed.user?.withoutViewerState(),
        )
    }

    internal fun mapArtistArchiveToUserDetail(
        item: ArtistHubItem,
        expectedUserId: Long,
    ): UserDetailResponse? {
        val rawUser = item.user ?: return null
        if (rawUser.id != expectedUserId || rawUser.id <= 0L) return null

        val profileMeta = item.profile
        val stats = item.stats
        val user = rawUser.withoutViewerState().copy(
            is_accept_request = profileMeta?.is_accept_request ?: rawUser.is_accept_request,
            is_premium = profileMeta?.is_premium ?: rawUser.is_premium,
            comment = rawUser.comment?.takeIf { it.isNotBlank() } ?: profileMeta?.comment_snippet,
        )

        val profileBean = ProfileBean().apply {
            background_image_url = profileMeta?.background_image_url
            twitter_url = profileMeta?.twitter_url
            webpage = profileMeta?.webpage
            total_illusts = (profileMeta?.total_illusts ?: 0).coerceAtLeast(stats?.corpus_illusts ?: 0)
            total_manga = profileMeta?.total_manga ?: 0
            total_novels = (profileMeta?.total_novels ?: 0).coerceAtLeast(stats?.corpus_novels ?: 0)
            total_follow_users = profileMeta?.total_follow_users ?: 0
            total_illust_series = profileMeta?.illust_series ?: 0
            total_novel_series = profileMeta?.novel_series ?: 0
            isIs_premium = profileMeta?.is_premium ?: false
        }

        val wsMap = item.workspace
        val workspaceBean = WorkspaceBean().apply {
            pc = wsMap?.get("pc")
            monitor = wsMap?.get("monitor")
            tool = wsMap?.get("tool") ?: profileMeta?.tool
            scanner = wsMap?.get("scanner")
            tablet = wsMap?.get("tablet") ?: profileMeta?.tablet
            mouse = wsMap?.get("mouse")
            printer = wsMap?.get("printer")
            desktop = wsMap?.get("desktop")
            music = wsMap?.get("music")
            desk = wsMap?.get("desk")
            chair = wsMap?.get("chair")
            comment = wsMap?.get("comment")
        }

        return UserDetailResponse().apply {
            this.user = user
            this.profile = profileBean
            this.workspace = workspaceBean
        }
    }

    private val ELIGIBLE_HTTP_CODES = setOf(400, 403, 404)
}
