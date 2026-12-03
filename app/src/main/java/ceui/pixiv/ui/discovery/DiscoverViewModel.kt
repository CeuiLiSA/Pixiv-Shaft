package ceui.pixiv.ui.discovery

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ceui.lisa.activities.Shaft
import ceui.lisa.helper.IllustNovelFilter
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.lisa.network.ShaftApiV2
import ceui.lisa.network.ShaftApiV2Client
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.prime.CorpusTopicCursor
import ceui.pixiv.ui.prime.CorpusTopicMultiTagPager
import ceui.pixiv.ui.prime.CorpusTopicSupport
import ceui.pixiv.ui.prime.PersonalTopicSource
import ceui.pixiv.ui.prime.PrimeTagIndexItem
import ceui.pixiv.ui.prime.corpusMaxRestrict
import ceui.pixiv.shaftapi.CorpusTopicUpdates
import ceui.pixiv.shaftapi.CorpusTopicUpdatesQuery
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import ceui.pixiv.services.appServices
import android.app.Application

/**
 * 发现页(FragmentCenter)各内容货架的数据持有者。把侧边栏「发现」分组的内容直接铺进 tab:
 *   · [primeTags]   热度标签 —— 本地策展 asset(prime_index.json),离线秒开
 *   · [latest]      最新     —— getNewWorks(全站新投稿),见 [loadLatestRail]
 *   · [siteRecommend] 本月收藏 —— shaft-api-v2 周收藏榜(非 Lite)
 *   · [recentHot]   当前最热 —— shaft-api-v2 实时收藏流(非 Lite)
 *
 * 上面两条 shaft-api-v2 货架合并成一个 /discover 聚合请求([loadDiscover]),不再各打一枪两个来回。
 * 每条货架只拉一页、截断到 [RAIL_LIMIT] 张;点「查看全部」跳各自整页(仍走各自分页接口)。
 * 数据存这里而非 Fragment 字段:tab 来回切不重拉,配置变更后货架还在。
 */
class DiscoverViewModel(application: Application) : AndroidViewModel(application) {

    data class TopicUpdatesShelf(
        val source: PersonalTopicSource,
        val illusts: List<Illust>,
    )

    private val _primeTags = MutableLiveData<List<PrimeTagIndexItem>>()
    val primeTags: LiveData<List<PrimeTagIndexItem>> get() = _primeTags

    private val _topicUpdates = MutableLiveData<TopicUpdatesShelf?>()
    val topicUpdates: LiveData<TopicUpdatesShelf?> get() = _topicUpdates

    private val _latest = MutableLiveData<List<Illust>>()
    val latest: LiveData<List<Illust>> get() = _latest

    private val _siteRecommend = MutableLiveData<List<Illust>>()
    val siteRecommend: LiveData<List<Illust>> get() = _siteRecommend

    private val _recentHot = MutableLiveData<List<Illust>>()
    val recentHot: LiveData<List<Illust>> get() = _recentHot

    private var started = false
    private var topicResolveJob: Job? = null
    private var topicFetchJob: Job? = null
    private var loadedTopicKey: String? = null
    private var inFlightTopicKey: String? = null

    /** 首次可见时懒加载;加载过就跳过(tab 来回切不重拉)。 */
    fun start(includeServerShelves: Boolean) {
        if (started) return
        started = true
        reload(includeServerShelves)
    }

    /** 下拉刷新 / 双击 tab forceRefresh:重拉全部货架。 */
    fun reload(includeServerShelves: Boolean) {
        loadTags()
        loadLatestRail()
        // 本月收藏 / 当前最热 / 隐藏神作 三条 shaft-api-v2 货架合并成一个 /discover 请求;
        // 个人标签精选走 pixshaft-api 本地语料库快照。Lite 渠道均不展示。
        if (includeServerShelves) {
            loadDiscover()
            loadTopicUpdates(force = true)
        } else {
            clearTopicUpdatesState()
        }
    }

    /** 回到发现页时检查用户的置顶/常搜标签或 R-18 档位有无变化；无变化且上次已成功时不重发请求。 */
    fun refreshTopicUpdatesIfNeeded(includeServerShelves: Boolean) {
        if (!started) return
        if (!includeServerShelves) {
            clearTopicUpdatesState()
            return
        }
        loadTopicUpdates(force = false)
    }

    private fun clearTopicUpdatesState() {
        topicResolveJob?.cancel()
        topicFetchJob?.cancel()
        topicResolveJob = null
        topicFetchJob = null
        loadedTopicKey = null
        inFlightTopicKey = null
        _topicUpdates.value = null
    }

    private fun loadTopicUpdates(force: Boolean) {
        topicResolveJob?.cancel()
        topicResolveJob = viewModelScope.launch {
            val source = CorpusTopicSupport.resolvePersonalTopicSource(getApplication())
            val r18 = corpusMaxRestrict()
            val deleteAi = Shaft.sSettings?.isDeleteAIIllust == true
            val excludeAi = CorpusTopicSupport.shouldExcludeAiOnServerForRail()
            val key = source?.let { "${it.signature}|r18=$r18|delAi=$deleteAi|srvAi=$excludeAi" }
            if (source == null || source.tags.isEmpty()) {
                topicFetchJob?.cancel()
                topicFetchJob = null
                inFlightTopicKey = null
                loadedTopicKey = null
                _topicUpdates.value = null
                return@launch
            }
            if (!force && (key == loadedTopicKey || (key == inFlightTopicKey && topicFetchJob?.isActive == true))) {
                return@launch
            }
            topicFetchJob?.cancel()
            inFlightTopicKey = key
            topicFetchJob = viewModelScope.launch {
                try {
                    fun emitIfChanged(illusts: List<Illust>) {
                        val current = _topicUpdates.value
                        if (illusts.isEmpty()) {
                            if (current != null) {
                                _topicUpdates.value = null
                            }
                            return
                        }
                        if (current != null &&
                            current.source.signature == source.signature &&
                            current.illusts.size == illusts.size &&
                            current.illusts.zip(illusts).all { (a, b) -> a.id == b.id }
                        ) {
                            return
                        }
                        _topicUpdates.value = TopicUpdatesShelf(source, illusts)
                    }

                    var page = fetchTopicUpdatesPage(source.tags, r18, excludeAi)
                    var rawUpdates = page?.illusts.orEmpty()
                    var filtered = filterTopicRailIllusts(rawUpdates).take(TOPIC_RAIL_LIMIT)

                    // 部分冷标签仍在服务端构建且当前未凑满货架：先立刻展示已有内容，再短等补拉一轮。
                    if (page?.pending == true && filtered.size < TOPIC_RAIL_LIMIT) {
                        if (filtered.isNotEmpty()) {
                            emitIfChanged(filtered)
                        }
                        delay(TOPIC_PENDING_RETRY_MS)
                        val retried = fetchTopicUpdatesPage(source.tags, r18, excludeAi)
                        if (retried != null) {
                            page = retried
                            rawUpdates = retried.illusts
                            filtered = filterTopicRailIllusts(rawUpdates).take(TOPIC_RAIL_LIMIT)
                        }
                    }

                    // 精选条数不足时，用同批置顶标签从 /v1/corpus/works（tag → keyword）并发补满货架。
                    var backfillSucceeded = false
                    if (filtered.size < TOPIC_RAIL_LIMIT) {
                        val seenIds = LinkedHashSet<Long>(rawUpdates.size).apply {
                            for (illust in rawUpdates) {
                                if (illust.id > 0L) add(illust.id)
                            }
                        }
                        val extra = try {
                            CorpusTopicMultiTagPager.collectFiltered(
                                startCursor = CorpusTopicCursor.initial(source.tags, seenIds),
                                r18 = r18,
                                excludeAi = excludeAi,
                                targetCount = TOPIC_RAIL_LIMIT - filtered.size,
                                maxRounds = TOPIC_RAIL_BACKFILL_ROUNDS,
                                transform = { batch -> filterTopicRailIllusts(batch) },
                            ).first.also { backfillSucceeded = true }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            Timber.tag("Discover").d(t, "topic updates rail backfill skipped")
                            emptyList()
                        }
                        if (extra.isNotEmpty()) {
                            val merged = LinkedHashMap<Long, Illust>(TOPIC_RAIL_LIMIT)
                            for (illust in filtered) merged[illust.id] = illust
                            for (illust in extra) {
                                if (merged.size >= TOPIC_RAIL_LIMIT) break
                                merged.putIfAbsent(illust.id, illust)
                            }
                            filtered = merged.values.toList()
                        }
                    }

                    // 仅当 topic-updates 自身完整返回时锁定 loadedTopicKey；
                    // 若仍有标签 pending 或本次依赖兜底，则下次回到发现页允许无缝升级为完整精选。
                    val topicComplete = page != null && !page.pending && !page.incomplete
                    val previousLoadedKey = loadedTopicKey
                    if (topicComplete) {
                        loadedTopicKey = key
                    }

                    if (filtered.isNotEmpty()) {
                        emitIfChanged(filtered)
                    } else if (page != null || backfillSucceeded) {
                        // 服务端或补量已给出明确空结果（例如更换了无收录的置顶标签），必须立即收起旧货架。
                        emitIfChanged(emptyList())
                    } else if (previousLoadedKey != key) {
                        _topicUpdates.value = null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    // 临时网络失败不写入 loadedTopicKey，下次回到发现页自动重试。
                    Timber.tag("Discover").d(t, "topic updates shelf skipped")
                    if (loadedTopicKey != key) {
                        _topicUpdates.value = null
                    }
                } finally {
                    if (inFlightTopicKey == key) {
                        inFlightTopicKey = null
                    }
                }
            }
        }
    }

    private suspend fun fetchTopicUpdatesPage(
        tags: List<String>,
        r18: Int,
        excludeAi: Boolean,
    ): CorpusTopicUpdates? = try {
        Client.pixshaft.corpusTopicUpdates(
            CorpusTopicUpdatesQuery(
                tags = tags,
                r18 = r18,
                limit = TOPIC_UPDATES_REQUEST_LIMIT,
                excludeAi = excludeAi.takeIf { it },
            ),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Timber.tag("Discover").d(t, "topic updates request failed, will try corpus works backfill")
        null
    }

    private suspend fun filterTopicRailIllusts(illusts: List<Illust>): List<Illust> {
        if (illusts.isEmpty()) return emptyList()
        return withContext(Dispatchers.Default) {
            illusts
                .filter { illust ->
                    illust.user != null &&
                        IllustFeedItem.passesContentFilters(
                            illust,
                            skipR18Filter = false,
                        ) &&
                        !IllustNovelFilter.judgeID(illust) &&
                        !IllustNovelFilter.shouldBlurAi(illust)
                }
                .map { it.withBookmarked(false) }
        }
    }

    /**
     * 一个 /discover 聚合请求,填两条 shaft-api-v2 货架(替掉之前 2 个独立请求)。
     * 失败整体静默塌陷:两条都发空 → 收起货架,不弹 toast(后台货架不打扰前台)。
     * 每条 bean 的收藏态清成 false(payload 里是上报者的态,跟当前用户无关),user==null
     * 的脏数据剔掉(RAdapter 直取 user.name / 头像,null 会 NPE)。
     */
    private fun loadDiscover() {
        viewModelScope.launch {
            val resp = withContext(Dispatchers.IO) {
                try {
                    ShaftApiV2Client.service.discover()
                } catch (e: Throwable) {
                    Timber.tag("Discover").w(e, "discover aggregate failed")
                    null
                }
            }
            _siteRecommend.value = parseShelf(resp?.site?.items) { it.score.toFloat() }
            _recentHot.value = parseShelf(resp?.recent?.items) { it.bookmark_count.toFloat() }
        }
    }

    /**
     * 把一条 shelf 的 item 列表解析成可渲染的 [Illust]:bean JSON → Gson,热度值由
     * [scoreOf] 决定(本月收藏取加权 score、当前最热/隐藏神作取 bookmark_count),露左上角 pill。
     */
    private fun parseShelf(
        items: List<ShaftApiV2.TrendingWorkItem>?,
        scoreOf: (ShaftApiV2.TrendingWorkItem) -> Float,
    ): List<Illust> {
        if (items.isNullOrEmpty()) return emptyList()
        val gson = Shaft.sGson
        return items.mapNotNull { item ->
            item.bean?.let { json ->
                try {
                    gson.fromJson(json, Illust::class.java)
                        .withTrendingScore(scoreOf(item))
                        .withBookmarked(false)
                } catch (e: Throwable) {
                    null
                }
            }
        }.filter { it.user != null }.take(RAIL_LIMIT)
    }

    /** 「最新」货架：全站新投稿首页;过滤前整页喂发现页画像采集,再套 feeds 同款内容过滤截到 [RAIL_LIMIT]。 */
    private fun loadLatestRail() {
        val pool = getApplication<Application>().appServices().discoveryPool
        viewModelScope.launch {
            val list = try {
                val illusts = Client.appApi.getNewWorks("illust").illusts.orEmpty()
                Timber.d("Discovery/Repo latest got ${illusts.size} items")
                pool.collect(illusts, "latest:illust")
                withContext(Dispatchers.Default) {
                    val filtered = illusts.filter { illust ->
                        // 过滤 user==null 的脏数据:RAdapter 直接取 user.name / 头像,null 会 NPE 崩。
                        // 货架卡片画不出遮罩 / 模糊层,「屏蔽此作品」与模糊级 AI 也一并滤掉(对齐旧 Mapper)。
                        illust.user != null &&
                                IllustFeedItem.passesContentFilters(
                                    illust,
                                    skipR18Filter = false
                                ) &&
                                !IllustNovelFilter.judgeID(illust) &&
                                !IllustNovelFilter.shouldBlurAi(illust)
                    }.take(RAIL_LIMIT)
                    // 入池：货架点击进 VActivity/ArtworkV3 是按 id 读池的，不入池首屏就得先转圈拉
                    // illust/detail（对齐旧 Mapper 与 feeds 侧 IllustFeedSync 的做法）。后台线程调用安全。
                    // 批量事务单次加锁合池，自动执行作者去重。
                    ObjectPool.updateIllusts(filtered)
                    filtered
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 失败静默塌陷(不走 ErrorCtrl,避免对后台货架弹 toast);发空→收起该货架。
                Timber.w(e, "Discovery/Repo latest rail failed")
                emptyList()
            }
            _latest.value = list
        }
    }

    private fun loadTags() {
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) {
                try {
                    val json = getApplication<Application>().assets.open(INDEX_FILE)
                        .bufferedReader().use { it.readText() }
                    val type = object : TypeToken<List<PrimeTagIndexItem>>() {}.type
                    Gson().fromJson<List<PrimeTagIndexItem>>(json, type) ?: emptyList()
                } catch (e: Exception) {
                    emptyList()
                }
            }
            // 随机展示:每次真正构建 fragment(新 VM)重新洗牌,不再永远头三个「超电磁炮/对魔忍…」。
            // tab 来回切 VM 不重建、started 门控住,所以不会一切换就换一批(符合用户要的口径)。
            _primeTags.value = items.shuffled().take(TAG_LIMIT)
        }
    }

    companion object {
        private const val INDEX_FILE = "pixiv_prime/prime_index.json"
        private const val RAIL_LIMIT = 12
        private const val TOPIC_RAIL_LIMIT = 24
        private const val TOPIC_UPDATES_REQUEST_LIMIT = 60
        private const val TOPIC_PENDING_RETRY_MS = 1500L
        private const val TOPIC_RAIL_BACKFILL_ROUNDS = 2
        private const val TAG_LIMIT = 15
    }
}
