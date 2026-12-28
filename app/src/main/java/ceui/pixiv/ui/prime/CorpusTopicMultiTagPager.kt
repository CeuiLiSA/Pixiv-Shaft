package ceui.pixiv.ui.prime

import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.shaftapi.CorpusWorkPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import timber.log.Timber

/**
 * 单个置顶/偏好标签在 `/v1/corpus/works` 上的多阶段游标状态：
 * 先按精确标签取高收藏精选（[TAG_POPULAR]），若命中稀疏则切到搜索词收录（[KEYWORD_POPULAR]），
 * 随后再补充按时间倒序的 [TAG_NEW] / [KEYWORD_NEW]，确保中文/英文别名与长尾标签也能翻出全部语料。
 *
 * 状态严格单调递增（0 -> 1 -> 2 -> 3 -> 4），不会出现循环游标。
 */
internal enum class CorpusLaneStage {
    TAG_POPULAR,
    KEYWORD_POPULAR,
    TAG_NEW,
    KEYWORD_NEW,
    EXHAUSTED,
}

internal data class CorpusTagLane(
    val tag: String,
    val stage: CorpusLaneStage = CorpusLaneStage.TAG_POPULAR,
    val cursor: String? = null,
    val tagWorksSeen: Int = 0,
    val keywordWorksSeen: Int = 0,
) {
    val isExhausted: Boolean get() = stage == CorpusLaneStage.EXHAUSTED
}

/**
 * 多标签语料库分页的不可变游标快照。
 * 每次翻页返回全新实例，因此 append 失败后点击重试会从完全一致的位置恢复。
 */
internal data class CorpusTopicCursor(
    val lanes: List<CorpusTagLane>,
    val nextLaneIndex: Int = 0,
    val seenIds: Set<Long> = emptySet(),
) {
    val hasMore: Boolean get() = lanes.any { !it.isExhausted }

    companion object {
        fun initial(
            tags: List<String>,
            seenIds: Set<Long> = emptySet(),
            startLaneIndex: Int = 0,
        ): CorpusTopicCursor {
            val normalizedStart = if (tags.isEmpty()) {
                0
            } else {
                ((startLaneIndex % tags.size) + tags.size) % tags.size
            }
            return CorpusTopicCursor(
                lanes = tags.map { CorpusTagLane(it) },
                nextLaneIndex = normalizedStart,
                seenIds = seenIds,
            )
        }
    }
}

internal data class CorpusTopicWorksRequest(
    val tag: String? = null,
    val keyword: String? = null,
    val sort: String,
    val cursor: String? = null,
    val limit: Int,
    val r18: Int,
    val ai: String? = null,
)

internal data class CorpusTopicBatchResult(
    val illusts: List<Illust>,
    val nextCursor: CorpusTopicCursor,
)

/**
 * 发现页货架与「置顶标签精选」详情页共用的多标签语料库分页与补齐器。
 *
 * - 每批最多并发拉取 [MAX_LANES_PER_BATCH] 个标签，按环形指针轮转覆盖全部置顶标签；
 * - 不同标签的结果轮转交错混排，并按作品 ID 去重；
 * - 单标签在 [CorpusLaneStage.TAG_POPULAR] 返回空页时，同回合立即切到 [CorpusLaneStage.KEYWORD_POPULAR]，
 *   避免中文译名或别名白白空转一页。
 */
internal object CorpusTopicMultiTagPager {

    private const val MAX_LANES_PER_BATCH = 3
    private const val TARGET_RAW_PER_BATCH = 45
    private const val MIN_PER_LANE_LIMIT = 15
    private const val MAX_PER_LANE_LIMIT = 30
    private const val KEYWORD_FALLBACK_THRESHOLD = 30

    suspend fun defaultFetchWorks(request: CorpusTopicWorksRequest): CorpusWorkPage =
        Client.pixshaft.corpusWorks(
            limit = request.limit,
            cursor = request.cursor,
            r18 = request.r18,
            tag = request.tag,
            keyword = request.keyword,
            sort = request.sort,
            ai = request.ai,
        )

    suspend fun loadNextBatch(
        cursor: CorpusTopicCursor,
        r18: Int,
        excludeAi: Boolean,
        fetchWorks: suspend (CorpusTopicWorksRequest) -> CorpusWorkPage = ::defaultFetchWorks,
    ): CorpusTopicBatchResult {
        if (cursor.lanes.isEmpty() || !cursor.hasMore) {
            return CorpusTopicBatchResult(emptyList(), cursor)
        }
        val pickedIndices = pickActiveLaneIndices(cursor)
        if (pickedIndices.isEmpty()) {
            return CorpusTopicBatchResult(emptyList(), cursor)
        }
        val perLaneLimit = (TARGET_RAW_PER_BATCH / pickedIndices.size)
            .coerceIn(MIN_PER_LANE_LIMIT, MAX_PER_LANE_LIMIT)
        val aiParam = CorpusTopicSupport.corpusAiQueryParam(excludeAi)

        val outcomes = coroutineScope {
            pickedIndices.map { idx ->
                val lane = cursor.lanes[idx]
                async {
                    idx to runCatchingNonFatal {
                        stepLane(lane, perLaneLimit, r18, aiParam, fetchWorks)
                    }
                }
            }.awaitAll()
        }

        val firstFailure = outcomes.firstNotNullOfOrNull { it.second.exceptionOrNull() }
        val succeeded = outcomes.filter { it.second.isSuccess }
        if (succeeded.isEmpty() && firstFailure != null) {
            throw firstFailure
        }

        val updatedLanes = cursor.lanes.toMutableList()
        val laneOutputs = ArrayList<List<Illust>>(succeeded.size)
        for ((idx, outcome) in outcomes) {
            val pair = outcome.getOrNull()
            if (pair != null) {
                updatedLanes[idx] = pair.first
                if (pair.second.isNotEmpty()) {
                    laneOutputs += pair.second
                }
            } else {
                Timber.d(outcome.exceptionOrNull(), "CorpusTopicMultiTagPager lane=%s skipped", cursor.lanes[idx].tag)
            }
        }

        val seen = LinkedHashSet<Long>(cursor.seenIds.size + TARGET_RAW_PER_BATCH).apply {
            addAll(cursor.seenIds)
        }
        val interleaved = interleaveUnique(laneOutputs, seen)
        val nextIndex = (pickedIndices.last() + 1) % cursor.lanes.size
        return CorpusTopicBatchResult(
            illusts = interleaved,
            nextCursor = CorpusTopicCursor(
                lanes = updatedLanes,
                nextLaneIndex = nextIndex,
                seenIds = seen,
            ),
        )
    }

    /**
     * 连续拉取至多 [maxRounds] 批并应用调用方的过滤映射，直到攒够 [targetCount] 条或所有标签耗尽。
     * 用于首屏补量与发现页横向货架补满。
     */
    suspend fun <T> collectFiltered(
        startCursor: CorpusTopicCursor,
        r18: Int,
        excludeAi: Boolean,
        targetCount: Int,
        maxRounds: Int,
        transform: suspend (List<Illust>) -> List<T>,
        fetchWorks: suspend (CorpusTopicWorksRequest) -> CorpusWorkPage = ::defaultFetchWorks,
    ): Pair<List<T>, CorpusTopicCursor> {
        var cursor = startCursor
        val collected = mutableListOf<T>()
        var rounds = 0
        while (collected.size < targetCount && cursor.hasMore && rounds < maxRounds) {
            val batch = try {
                loadNextBatch(cursor, r18, excludeAi, fetchWorks)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (collected.isNotEmpty()) {
                    Timber.d(t, "CorpusTopicMultiTagPager round=%d failed after collecting %d items", rounds, collected.size)
                    break
                }
                throw t
            }
            cursor = batch.nextCursor
            if (batch.illusts.isNotEmpty()) {
                collected += transform(batch.illusts)
            }
            rounds++
        }
        return collected to cursor
    }

    private fun pickActiveLaneIndices(cursor: CorpusTopicCursor): List<Int> {
        val total = cursor.lanes.size
        val start = cursor.nextLaneIndex.coerceIn(0, total - 1)
        val picked = ArrayList<Int>(MAX_LANES_PER_BATCH.coerceAtMost(total))
        for (offset in 0 until total) {
            val idx = (start + offset) % total
            if (!cursor.lanes[idx].isExhausted) {
                picked += idx
                if (picked.size >= MAX_LANES_PER_BATCH) break
            }
        }
        return picked
    }

    private suspend fun stepLane(
        lane: CorpusTagLane,
        limit: Int,
        r18: Int,
        ai: String?,
        fetchWorks: suspend (CorpusTopicWorksRequest) -> CorpusWorkPage,
    ): Pair<CorpusTagLane, List<Illust>> {
        var current = lane
        for (attempt in 0 until 2) {
            val request = requestFor(current, limit, r18, ai) ?: return current to emptyList()
            val page = fetchWorks(request)
            val works = page.illusts
            val next = advanceLane(current, page)
            val immediateKeywordFallback = works.isEmpty() &&
                current.stage == CorpusLaneStage.TAG_POPULAR &&
                next.stage == CorpusLaneStage.KEYWORD_POPULAR
            if (!immediateKeywordFallback) {
                return next to works
            }
            current = next
        }
        return current to emptyList()
    }

    private fun requestFor(
        lane: CorpusTagLane,
        limit: Int,
        r18: Int,
        ai: String?,
    ): CorpusTopicWorksRequest? = when (lane.stage) {
        CorpusLaneStage.TAG_POPULAR -> CorpusTopicWorksRequest(
            tag = lane.tag,
            sort = "popular",
            cursor = lane.cursor,
            limit = limit,
            r18 = r18,
            ai = ai,
        )
        CorpusLaneStage.KEYWORD_POPULAR -> CorpusTopicWorksRequest(
            keyword = lane.tag,
            sort = "popular",
            cursor = lane.cursor,
            limit = limit,
            r18 = r18,
            ai = ai,
        )
        CorpusLaneStage.TAG_NEW -> CorpusTopicWorksRequest(
            tag = lane.tag,
            sort = "new",
            cursor = lane.cursor,
            limit = limit,
            r18 = r18,
            ai = ai,
        )
        CorpusLaneStage.KEYWORD_NEW -> CorpusTopicWorksRequest(
            keyword = lane.tag,
            sort = "new",
            cursor = lane.cursor,
            limit = limit,
            r18 = r18,
            ai = ai,
        )
        CorpusLaneStage.EXHAUSTED -> null
    }

    private fun advanceLane(lane: CorpusTagLane, page: CorpusWorkPage): CorpusTagLane {
        val fetched = page.illusts.size
        val nextCursor = page.next_cursor
        val hasNextPage = !nextCursor.isNullOrEmpty() && nextCursor != lane.cursor && fetched > 0
        return when (lane.stage) {
            CorpusLaneStage.TAG_POPULAR -> {
                val tagSeen = lane.tagWorksSeen + fetched
                when {
                    hasNextPage -> lane.copy(cursor = nextCursor, tagWorksSeen = tagSeen)
                    tagSeen < KEYWORD_FALLBACK_THRESHOLD ->
                        lane.copy(stage = CorpusLaneStage.KEYWORD_POPULAR, cursor = null, tagWorksSeen = tagSeen)
                    else ->
                        lane.copy(stage = CorpusLaneStage.TAG_NEW, cursor = null, tagWorksSeen = tagSeen)
                }
            }
            CorpusLaneStage.KEYWORD_POPULAR -> {
                val kwSeen = lane.keywordWorksSeen + fetched
                when {
                    hasNextPage -> lane.copy(cursor = nextCursor, keywordWorksSeen = kwSeen)
                    lane.tagWorksSeen > 0 ->
                        lane.copy(stage = CorpusLaneStage.TAG_NEW, cursor = null, keywordWorksSeen = kwSeen)
                    kwSeen > 0 ->
                        lane.copy(stage = CorpusLaneStage.KEYWORD_NEW, cursor = null, keywordWorksSeen = kwSeen)
                    else ->
                        lane.copy(stage = CorpusLaneStage.EXHAUSTED, cursor = null, keywordWorksSeen = kwSeen)
                }
            }
            CorpusLaneStage.TAG_NEW -> {
                val tagSeen = lane.tagWorksSeen + fetched
                when {
                    hasNextPage -> lane.copy(cursor = nextCursor, tagWorksSeen = tagSeen)
                    lane.keywordWorksSeen > 0 ->
                        lane.copy(stage = CorpusLaneStage.KEYWORD_NEW, cursor = null, tagWorksSeen = tagSeen)
                    else ->
                        lane.copy(stage = CorpusLaneStage.EXHAUSTED, cursor = null, tagWorksSeen = tagSeen)
                }
            }
            CorpusLaneStage.KEYWORD_NEW -> {
                val kwSeen = lane.keywordWorksSeen + fetched
                if (hasNextPage) {
                    lane.copy(cursor = nextCursor, keywordWorksSeen = kwSeen)
                } else {
                    lane.copy(stage = CorpusLaneStage.EXHAUSTED, cursor = null, keywordWorksSeen = kwSeen)
                }
            }
            CorpusLaneStage.EXHAUSTED -> lane
        }
    }

    private fun interleaveUnique(
        lists: List<List<Illust>>,
        seenIds: MutableSet<Long>,
    ): List<Illust> {
        if (lists.isEmpty()) return emptyList()
        val indices = IntArray(lists.size)
        val result = ArrayList<Illust>(lists.sumOf { it.size })
        var progress = true
        while (progress) {
            progress = false
            for (lane in lists.indices) {
                val list = lists[lane]
                var idx = indices[lane]
                while (idx < list.size) {
                    val illust = list[idx++]
                    if (illust.id > 0L && seenIds.add(illust.id)) {
                        result += illust
                        progress = true
                        break
                    }
                }
                indices[lane] = idx
            }
        }
        return result
    }

    private inline fun <T> runCatchingNonFatal(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Result.failure(t)
    }
}
