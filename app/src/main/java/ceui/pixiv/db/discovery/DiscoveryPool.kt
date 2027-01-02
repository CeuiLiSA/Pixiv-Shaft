package ceui.pixiv.db.discovery

import android.os.SystemClock
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.pixiv.api.model.Illust
import ceui.pixiv.db.DiscoveryEntity
import ceui.pixiv.db.DiscoveryRank
import ceui.pixiv.session.SessionManager
import java.util.LinkedList
import java.util.Random
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ln
import kotlin.math.pow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 发现页候选池。进程级一份，由 Hilt 以 @Singleton 构造、经
 * [ceui.pixiv.services.ServicesProvider.discoveryPool] 取用；构造只订阅画像变化，不做 IO。
 */
@Singleton
class DiscoveryPool @Inject constructor(
    private val db: AppDatabase,
    private val profileManager: ProfileManager,
    private val metadata: DiscoveryMetadata,
) {

    companion object {
        private const val TAG = "Discovery/Pool"
        private const val MAX_POOL_SIZE = 2000
        private const val MAX_RECENT_IDS = 800
        private const val RESCORE_PAGE_SIZE = 32
    }

    init {
        // 画像变了就用新画像给未展示的候选重新打分（收藏传 2s 防抖，重建传 0）。
        profileManager.addOnProfileChanged { debounceMs -> rescorePool(debounceMs) }
    }

    // initialize、collect 和 rescore 串行执行，下列集合只在该协程调度器内访问。
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val pooledIds = mutableSetOf<Long>()
    private val legacySeenIds = mutableSetOf<Long>()
    private var accountSeenIds = emptySet<Long>()
    private var seenAccountUid: Long? = null
    private var initialized = false
    private var rescoreJob: Job? = null

    fun initialize() {
        Timber.d("$TAG initialize called")
        scope.launch {
            val t = System.currentTimeMillis()
            try {
                val dao = db.discoveryDao()

                pooledIds.addAll(dao.getUnshownIds(MAX_POOL_SIZE, 0))
                val total = dao.count()
                val unshown = dao.countUnshown()
                Timber.d("$TAG initialize pooledIds=${pooledIds.size}, db(total=$total, unshown=$unshown)")

                legacySeenIds.addAll(db.downloadDao().allViewHistoryIds)
                refreshAccountSeenIds(db)

                initialized = true
                Timber.d(
                    "$TAG initialize done in ${System.currentTimeMillis() - t}ms, " +
                        "seenLegacy=${legacySeenIds.size}, seenAccount=${accountSeenIds.size}"
                )
            } catch (e: Exception) {
                Timber.e(e, "$TAG initialize failed")
            }
        }
    }

    private fun refreshAccountSeenIds(db: AppDatabase) {
        val uid = SessionManager.loggedInUid
        if (uid == seenAccountUid) return
        try {
            accountSeenIds = db.localHistoryDao().viewedArtIds(uid).toHashSet()
            seenAccountUid = uid
        } catch (error: Exception) {
            accountSeenIds = emptySet()
            seenAccountUid = null
            Timber.w(error, "$TAG could not read viewed artwork IDs")
        }
    }

    fun collect(illusts: List<Illust>?, source: String) {
        if (illusts.isNullOrEmpty()) {
            Timber.d("$TAG collect [%s] empty input, skip", source)
            return
        }
        Timber.d("$TAG collect [%s] >>> %d illusts, initialized=%s", source, illusts.size, initialized)

        scope.launch {
            try {
                val profile = profileManager.cached()
                val coldStart = profile == null
                if (coldStart) {
                    Timber.d("$TAG collect [%s] COLD START mode", source)
                } else {
                    Timber.d(
                        "$TAG collect [%s] PROFILE mode: tags=%d authors=%d muted=%d/%d avoided=%d",
                        source,
                        profile!!.tagScores.size,
                        profile.authorScores.size,
                        profile.mutedTags.size,
                        profile.mutedAuthors.size,
                        profile.avoidedTags.size
                    )
                }

                val dao = db.discoveryDao()
                refreshAccountSeenIds(db)
                val gson = Shaft.sGson
                var accepted = 0
                var skipInvalid = 0
                var skipSeen = 0
                var skipPooled = 0
                var skipBookmarked = 0
                var skipMutedAuthor = 0
                var skipMutedTag = 0
                var skipAvoided = 0
                var skipLowQuality = 0
                val entities = mutableListOf<DiscoveryEntity>()
                val pendingIds = mutableSetOf<Long>()
                val fetchedAt = mutableMapOf<Long, Long>()

                for (illust in illusts) {
                    val illustId = illust.id
                    if (illustId <= 0) {
                        skipInvalid++
                        continue
                    }
                    if (illustId in legacySeenIds || illustId in accountSeenIds) {
                        skipSeen++
                        continue
                    }
                    if (illustId in pooledIds || illustId in pendingIds) {
                        skipPooled++
                        continue
                    }
                    if (illust.is_bookmarked == true) {
                        skipBookmarked++
                        continue
                    }

                    val userId = illust.user?.id ?: 0L

                    if (profile != null) {
                        if (userId in profile.mutedAuthors) {
                            skipMutedAuthor++
                            continue
                        }
                        val tags = illust.tags?.mapNotNull { it.name } ?: emptyList()
                        if (tags.any { it in profile.mutedTags }) {
                            skipMutedTag++
                            continue
                        }
                        if (tags.count { it in profile.avoidedTags } >= 2) {
                            skipAvoided++
                            continue
                        }

                        // 计算亲和度：tag/author 高匹配的内容不受 quality filter 限制
                        val affinity = quickAffinity(illust, profile)
                        val views = illust.total_view ?: 0
                        // 只对低亲和度内容执行质量过滤（降低门槛，让更多匹配口味的小众内容通过）
                        if (affinity < 1.5f) {
                            val qualityThreshold = minOf(profile.avgBookmarkRate * 0.15f, 0.01f)
                            if (views > 100 && (illust.total_bookmarks ?: 0).toFloat() / views < qualityThreshold) {
                                skipLowQuality++
                                continue
                            }
                        }
                    }

                    val score: Float
                    val detail: String
                    if (profile != null) {
                        val b = scoreDetailed(illust, profile)
                        score = b.total
                        detail = b.detail
                    } else {
                        score = scoreColdStart(illust)
                        detail = "cold(v=${illust.total_view},b=${illust.total_bookmarks})"
                    }

                    Timber.d(
                        "$TAG collect [%s] + id=%d '%s' by '%s' score=%.2f [%s]",
                        source,
                        illustId,
                        illust.title ?: "?",
                        illust.user?.name ?: "?",
                        score,
                        detail
                    )

                    entities.add(DiscoveryEntity(illustId, gson.toJson(illust), score, source, authorId = userId))
                    pendingIds.add(illustId)
                    if (illust.metadataFetchedAt > 0L) fetchedAt[illustId] = illust.metadataFetchedAt
                    accepted++
                }

                metadata.publish(entities, MAX_POOL_SIZE, fetchedAt)
                pooledIds.addAll(pendingIds)

                Timber.d(
                    "$TAG collect [%s] <<< accepted=%d skip(invalid=%d seen=%d pooled=%d bookmarked=%d mutedAuthor=%d mutedTag=%d avoided=%d lowQ=%d) pool(total=%d unshown=%d)",
                    source, accepted, skipInvalid, skipSeen, skipPooled, skipBookmarked,
                    skipMutedAuthor, skipMutedTag, skipAvoided, skipLowQuality, dao.count(), dao.countUnshown()
                )
            } catch (e: Exception) {
                Timber.e(e, "$TAG collect [%s] EXCEPTION", source)
            }
        }
    }

    /**
     * 快速计算亲和度，用于决定是否跳过 quality filter。
     * 不需要完整的 scoreDetailed，只看 tag 和 author 强信号。
     * 强偏好标签(lift>2) 贡献 1.0，中偏好标签(lift>1.5) 贡献 0.5，
     * 使多个中等匹配可以累积触发 bypass（如 3 个中偏好 tag → aff=1.5）。
     */
    private fun quickAffinity(illust: Illust, profile: UserProfile): Float {
        var aff = 0f
        illust.tags?.forEach { tag ->
            val name = tag.name ?: return@forEach
            profile.tagScores[name]?.let {
                if (it > 2f) {
                    aff += 1f
                } else if (it > 1.5f) {
                    aff += 0.5f
                }
            }
        }
        val userId = illust.user?.id ?: 0L
        profile.authorScores[userId]?.let { if (it >= 3f) aff += 2f }
        return aff
    }

    private data class ScoreBreakdown(val total: Float, val detail: String)

    private fun scoreDetailed(illust: Illust, profile: UserProfile): ScoreBreakdown {
        var tagScore = 0f
        var matched = 0
        val matchedLifts = mutableListOf<Float>()
        illust.tags?.forEach { tag ->
            val name = tag.name ?: return@forEach
            profile.tagScores[name]?.let {
                tagScore += it
                matched++
                matchedLifts.add(it)
            }
        }
        // 归一化：matched^0.3 更平缓，保留多标签匹配作品的优势
        if (matched > 1) tagScore /= matched.toDouble().pow(0.3).toFloat()
        // 标签协同加分：2+ 个偏好标签(lift>1.6)同时命中，说明口味高度吻合
        val highLiftCount = matchedLifts.count { it > 1.6f }
        val synergyBonus = if (highLiftCount >= 2) (highLiftCount - 1) * 1.5f else 0f

        // 画师亲和度：smoothstep 平滑过渡，消除 score=3 处的断崖
        var authorScore = 0f
        val authorRaw = profile.authorScores[illust.user?.id ?: 0L]
        if (authorRaw != null) {
            val t = ((authorRaw - 1f) / 3f).coerceIn(0f, 1f)
            val multiplier = 0.3f + 0.7f * t * t * (3f - 2f * t)
            authorScore = authorRaw * multiplier
        }

        // 质量分：bookmark rate 对数缩放，避免极端值主导
        var qualityScore = 0f
        val totalView = illust.total_view ?: 0
        val totalBookmarks = illust.total_bookmarks ?: 0
        if (totalView > 100) {
            val rate = totalBookmarks.toFloat() / totalView
            qualityScore = (ln((rate * 100).toDouble().coerceAtLeast(1.0)) * 3f).toFloat()
        }

        // 新鲜度：连续对数曲线替代阶梯函数，消除 500/2000/5000 处的跳变
        var freshScore = 0f
        if (totalBookmarks > 5) {
            val views = totalView.toFloat().coerceAtLeast(1f)
            freshScore = (3f * (1f - ln(views.toDouble().coerceAtLeast(1.0)) / ln(5000.0)))
                .toFloat().coerceIn(0f, 3f)
        }

        val total = tagScore + synergyBonus + authorScore + qualityScore + freshScore
        return ScoreBreakdown(total, "tag=%.1f(%d) syn=%.1f author=%.1f quality=%.1f fresh=%.1f".format(tagScore, matched, synergyBonus, authorScore, qualityScore, freshScore))
    }

    private fun scoreColdStart(illust: Illust): Float {
        var s = 0f
        val totalView = illust.total_view ?: 0
        val totalBookmarks = illust.total_bookmarks ?: 0
        if (totalView > 0) s += totalBookmarks.toFloat() / totalView * 100f
        if (totalBookmarks > 100) s += 5f
        return s
    }

    // 使用有界 LinkedList 替代 mutableSet + 全量清除，避免 cliff-drop 重复
    private val recentLock = Any()
    private val recentlyReturnedIds = LinkedList<Long>()
    private val recentlyReturnedSet = mutableSetOf<Long>()
    private val feedRandom = Random()

    private fun addRecentId(id: Long) {
        synchronized(recentLock) {
            if (recentlyReturnedSet.add(id)) {
                recentlyReturnedIds.addLast(id)
                while (recentlyReturnedIds.size > MAX_RECENT_IDS) {
                    val evicted = recentlyReturnedIds.removeFirst()
                    recentlyReturnedSet.remove(evicted)
                }
            }
        }
    }

    /**
     * 多样化推荐 feed：从候选池加权随机采样 + 画师去重，
     * 打破纯 score DESC 的信息茧房。
     */
    internal fun getDiscoveryFeedDiversified(limit: Int = 50): List<DiscoveryWork> = try {
        val started = SystemClock.elapsedRealtime()
        val snapshot = synchronized(recentLock) { recentlyReturnedSet.toSet() }
        val candidates = db.discoveryDao().unshownRanks(limit * 4).filter { it.illustId !in snapshot }
        val selected = if (candidates.size <= limit) candidates else weightedDiverseSample(candidates, limit)
        val ranked = SystemClock.elapsedRealtime()
        val result = metadata.readSelected(selected.map { it.illustId })
        result.forEach { addRecentId(it.row.illustId) }
        Timber.d(
            "%s diversifiedFeed: candidates=%d selected=%d hydrated=%d rankMs=%d hydrateMs=%d",
            TAG,
            candidates.size,
            selected.size,
            result.size,
            ranked - started,
            SystemClock.elapsedRealtime() - ranked,
        )
        result
    } catch (e: Exception) {
        Timber.e(e, "$TAG diversifiedFeed failed")
        emptyList()
    }

    private fun weightedDiverseSample(candidates: List<DiscoveryRank>, limit: Int): List<DiscoveryRank> {
        val result = mutableListOf<DiscoveryRank>()
        val authorCount = mutableMapOf<Long, Int>()
        val remaining = candidates.toMutableList()
        val maxPerAuthor = 2
        var retries = 0
        val maxRetries = limit * 2

        while (result.size < limit && remaining.isNotEmpty() && retries < maxRetries) {
            // score^0.85 适度软化：高分作品保持优势，中低分也有机会
            val weights = remaining.map { it.score.coerceAtLeast(0.1f).toDouble().pow(0.85) }
            val totalWeight = weights.sum()
            if (totalWeight <= 0) break

            var r = feedRandom.nextDouble() * totalWeight
            var pickedIdx = remaining.size - 1
            for (i in remaining.indices) {
                r -= weights[i]
                if (r <= 0) {
                    pickedIdx = i
                    break
                }
            }
            val picked = remaining.removeAt(pickedIdx)

            // 直接使用存储的 authorId，不再反序列化 JSON
            val authorId = picked.authorId

            if (authorId > 0 && (authorCount[authorId] ?: 0) >= maxPerAuthor) {
                retries++
                continue
            }
            if (authorId > 0) authorCount[authorId] = (authorCount[authorId] ?: 0) + 1
            result.add(picked)
        }

        return result
    }

    /**
     * 对池中未展示的作品重新打分。
     * @param debounceMs 防抖延迟。收藏等高频操作传 >0 值，避免连续收藏时重复全量打分；
     *                   buildProfile 等一次性调用传 0 立即执行。
     */
    fun rescorePool(debounceMs: Long = 0L) {
        rescoreJob?.cancel()
        rescoreJob = scope.launch {
            if (debounceMs > 0) delay(debounceMs)
            try {
                val profile = profileManager.cached() ?: return@launch
                val dao = db.discoveryDao()
                val pendingUpdates = mutableListOf<Pair<Long, Float>>()
                var after = 0L
                var checked = 0
                while (true) {
                    ensureActive()
                    val page = dao.unshownAfter(after, RESCORE_PAGE_SIZE)
                    if (page.isEmpty()) break
                    for ((row, illust) in metadata.materialize(page, forScoring = true)) {
                        val newScore = scoreDetailed(illust, profile).total
                        if (kotlin.math.abs(newScore - row.score) > 0.5f) {
                            pendingUpdates.add(row.illustId to newScore)
                        }
                    }
                    checked += page.size
                    after = page.last().illustId
                }
                ensureActive()

                if (pendingUpdates.isNotEmpty()) {
                    db.runInTransaction {
                        for ((id, score) in pendingUpdates) {
                            dao.updateScore(id, score)
                        }
                    }
                }
                Timber.d("$TAG rescorePool: checked=$checked, updated=${pendingUpdates.size}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Timber.e(e, "$TAG rescorePool failed")
            }
        }
    }

    fun markShown(illustId: Long) {
        scope.launch {
            try {
                db.discoveryDao().markShown(illustId)
                Timber.d("$TAG markShown $illustId")
            } catch (e: Exception) {
                Timber.e(e, "$TAG markShown failed $illustId")
            }
        }
    }

    /** 候选池在库总条数（含已展示的）。同步 Room 查询——调用方自己切 IO。 */
    fun totalCount(): Int = db.discoveryDao().count()

    fun getStats(): String = try {
        val dao = db.discoveryDao()
        "pool(total=${dao.count()}, unshown=${dao.countUnshown()}), " +
            "mem(pooled=${pooledIds.size}, seenLegacy=${legacySeenIds.size}, seenAccount=${accountSeenIds.size}), init=$initialized"
    } catch (e: Exception) {
        "error: ${e.message}"
    }
}
