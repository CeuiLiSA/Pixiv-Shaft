package ceui.pixiv.ui.discovery

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asFlow
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import ceui.lisa.R
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.network.ShaftApiV2
import ceui.lisa.network.ShaftApiV2Client
import ceui.pixiv.api.API
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.db.discovery.DiscoveryPool
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.CorpusTopicUpdates
import ceui.pixiv.shaftapi.CorpusTopicUpdatesQuery
import ceui.pixiv.shaftapi.DiscoverRankCoversResponse
import ceui.pixiv.shaftapi.PixshaftApi
import ceui.pixiv.ui.artlist.Artlist
import ceui.pixiv.ui.artlist.ArtlistApi
import ceui.pixiv.ui.artlist.ArtlistDiscoverStats
import ceui.pixiv.ui.artlist.ArtlistRepository
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.observeR18FilterChanges
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.prime.CorpusTopicCursor
import ceui.pixiv.ui.prime.CorpusTopicMultiTagPager
import ceui.pixiv.ui.prime.CorpusTopicSupport
import ceui.pixiv.ui.prime.FirstPartyApiSupport
import ceui.pixiv.ui.prime.PersonalTopicSource
import ceui.pixiv.ui.prime.PrimeTagIndexItem
import ceui.pixiv.ui.prime.corpusMaxRestrict
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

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
@HiltViewModel
class DiscoverViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val discoveryPool: DiscoveryPool,
    private val settingsProvider: SettingsProvider,
    private val apiProvider: Provider<API>,
    private val pixshaftApiProvider: Provider<PixshaftApi>,
    private val artlistApiProvider: Provider<ArtlistApi>,
    private val objectPool: ObjectPool,
) : ViewModel() {

    private val gson = Gson()

    data class TopicUpdatesShelf(
        val source: PersonalTopicSource,
        val illusts: List<Illust>,
    )

    data class ArtlistShowcaseState(
        val loading: Boolean = true,
        val error: String? = null,
        val stats: ArtlistDiscoverStats = ArtlistDiscoverStats(),
        val featured: List<Artlist> = emptyList(),
        val recommended: List<Artlist> = emptyList(),
        val fresh: List<Artlist> = emptyList(),
        val savingIds: Set<Long> = emptySet(),
    ) {
        val hasAnyContent: Boolean
            get() = featured.isNotEmpty() || recommended.isNotEmpty() || fresh.isNotEmpty()
    }

    private sealed interface TopicUpdatesEvent {
        data object Unset : TopicUpdatesEvent
        data class Loaded(val shelf: TopicUpdatesShelf?) : TopicUpdatesEvent
    }

    private val _primeTags = MutableStateFlow<List<PrimeTagIndexItem>?>(null)
    val primeTags: StateFlow<List<PrimeTagIndexItem>?> = _primeTags.asStateFlow()

    private val _topicUpdates = MutableStateFlow<TopicUpdatesShelf?>(null)
    val topicUpdates: StateFlow<TopicUpdatesShelf?> = _topicUpdates.asStateFlow()
    private val topicUpdatesEvent = MutableStateFlow<TopicUpdatesEvent>(TopicUpdatesEvent.Unset)

    private val _latest = MutableStateFlow<List<Illust>?>(null)
    val latest: StateFlow<List<Illust>?> = _latest.asStateFlow()

    private val _siteRecommend = MutableStateFlow<List<Illust>?>(null)
    val siteRecommend: StateFlow<List<Illust>?> = _siteRecommend.asStateFlow()

    private val _recentHot = MutableStateFlow<List<Illust>?>(null)
    val recentHot: StateFlow<List<Illust>?> = _recentHot.asStateFlow()

    private val _rankCovers = MutableStateFlow<Map<TemplateRoute, List<RankCoverCandidate>>>(emptyMap())
    val rankCovers: StateFlow<Map<TemplateRoute, List<RankCoverCandidate>>> = _rankCovers.asStateFlow()

    private val _artlistShowcase = MutableStateFlow<ArtlistShowcaseState?>(null)
    val artlistShowcase: StateFlow<ArtlistShowcaseState?> = _artlistShowcase.asStateFlow()

    private val _artlistNotice = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val artlistNotice: SharedFlow<String> = _artlistNotice.asSharedFlow()

    private fun publishTopicUpdates(shelf: TopicUpdatesShelf?) {
        _topicUpdates.value = shelf
        topicUpdatesEvent.value = TopicUpdatesEvent.Loaded(shelf)
    }

    /**
     * Java Fragment 友好的统一订阅入口，生命周期自动对齐 STARTED。
     *
     * 在 `repeatOnLifecycle` 之外按引用去重：从详情页返回（STOPPED → STARTED）时
     * `StateFlow` 会重放同一份未变列表，若重复回调会触发 `crossfadeSwap` 闪烁并丢掉横向滚动位置。
     */
    fun observeShelves(
        owner: LifecycleOwner,
        onTopicUpdates: (TopicUpdatesShelf?) -> Unit,
        onPrimeTags: (List<PrimeTagIndexItem>) -> Unit,
        onLatest: (List<Illust>) -> Unit,
        onSiteRecommend: (List<Illust>) -> Unit,
        onRecentHot: (List<Illust>) -> Unit,
    ) {
        var lastTopicEvent: TopicUpdatesEvent = TopicUpdatesEvent.Unset
        var lastPrimeTags: List<PrimeTagIndexItem>? = null
        var lastLatest: List<Illust>? = null
        var lastSiteRecommend: List<Illust>? = null
        var lastRecentHot: List<Illust>? = null

        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    topicUpdatesEvent.collect { event ->
                        if (event is TopicUpdatesEvent.Loaded && event !== lastTopicEvent) {
                            lastTopicEvent = event
                            onTopicUpdates(event.shelf)
                        }
                    }
                }
                launch {
                    primeTags.filterNotNull().collect { tags ->
                        if (tags !== lastPrimeTags) {
                            lastPrimeTags = tags
                            onPrimeTags(tags)
                        }
                    }
                }
                launch {
                    latest.filterNotNull().collect { list ->
                        if (list !== lastLatest) {
                            lastLatest = list
                            onLatest(list)
                        }
                    }
                }
                launch {
                    siteRecommend.filterNotNull().collect { list ->
                        if (list !== lastSiteRecommend) {
                            lastSiteRecommend = list
                            onSiteRecommend(list)
                        }
                    }
                }
                launch {
                    recentHot.filterNotNull().collect { list ->
                        if (list !== lastRecentHot) {
                            lastRecentHot = list
                            onRecentHot(list)
                        }
                    }
                }
            }
        }
    }

    private var started = false
    private var rankCoversJob: Job? = null
    private var rankCoversGeneration = 0L
    private var topicResolveJob: Job? = null
    private var topicFetchJob: Job? = null
    private var loadedTopicKey: String? = null
    private var inFlightTopicKey: String? = null
    private var topicRoamSeed: Int? = null
    private data class ArtlistViewer(val uid: Long, val r18: Int)
    private data class ArtlistLoadKey(val viewer: ArtlistViewer, val revision: Long)

    private var artlistEnabled = true
    private var artlistViewer: ArtlistViewer? = null
    private var artlistFetchJob: Job? = null
    private var loadedArtlistKey: ArtlistLoadKey? = null
    private var artlistLoadedAtMs = 0L
    private var inFlightArtlistKey: ArtlistLoadKey? = null
    private val pendingArtlistSaves = mutableSetOf<Pair<Long, Long>>()
    private var completedArtlistSaveBumps = 0L

    /** Java Fragment 友好的 Shaft 榜单 square_medium 封面候选订阅入口，生命周期对齐 STARTED 且按引用去重。 */
    fun observeRankCovers(
        owner: LifecycleOwner,
        onCovers: (Map<TemplateRoute, List<RankCoverCandidate>>) -> Unit,
    ) {
        var lastCovers: Map<TemplateRoute, List<RankCoverCandidate>>? = null
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                rankCovers.collect { covers ->
                    if (covers.isNotEmpty() && covers !== lastCovers) {
                        lastCovers = covers
                        onCovers(covers)
                    }
                }
            }
        }
    }

    /**
     * Java Fragment 友好的画单专区状态与一次性提示订阅入口，自动对齐 STARTED 且按引用去重。
     */
    fun observeArtlistShowcase(
        owner: LifecycleOwner,
        onState: (ArtlistShowcaseState) -> Unit,
        onNotice: (String) -> Unit,
    ) {
        var lastState: ArtlistShowcaseState? = null
        owner.observeR18FilterChanges(appContext, ::refreshArtlistShowcaseIfNeeded)
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                refreshArtlistShowcaseIfNeeded()
                launch {
                    SessionManager.loggedInAccount.asFlow().collect {
                        refreshArtlistShowcaseIfNeeded()
                    }
                }
                launch {
                    artlistShowcase.filterNotNull().collect { state ->
                        if (state !== lastState) {
                            lastState = state
                            onState(state)
                        }
                    }
                }
                launch {
                    artlistNotice.collect { msg ->
                        onNotice(msg)
                    }
                }
                launch {
                    ArtlistRepository.revision.collect { rev ->
                        if (pendingArtlistSaves.isEmpty() && loadedArtlistKey?.revision != rev) {
                            refreshArtlistShowcaseIfNeeded()
                        }
                    }
                }
            }
        }
    }

    /** 首次可见时懒加载;加载过就跳过(tab 来回切不重拉)。 */
    @JvmOverloads
    fun start(
        includeServerShelves: Boolean,
        includeTopicUpdates: Boolean = includeServerShelves,
        includeArtlists: Boolean = true,
    ) {
        if (started) return
        started = true
        reload(includeServerShelves, includeTopicUpdates, includeArtlists)
    }

    /** 下拉刷新 / 双击 tab forceRefresh:重拉全部货架。 */
    @JvmOverloads
    fun reload(
        includeServerShelves: Boolean,
        includeTopicUpdates: Boolean = includeServerShelves,
        includeArtlists: Boolean = true,
    ) {
        artlistEnabled = includeArtlists
        loadTags()
        loadLatestRail()
        if (includeArtlists) {
            loadArtlistShowcase(force = true)
        } else {
            clearArtlistShowcaseState()
        }
        // 本月收藏 / 当前最热 / 隐藏神作 三条 shaft-api-v2 货架合并成一个 /discover 请求;
        // 个人标签精选走 pixshaft-api 本地语料库快照（需 MAX 会员）。Lite 渠道均不展示。
        if (includeServerShelves) {
            loadDiscover()
            loadRankCovers()
        } else {
            rankCoversJob?.cancel()
            rankCoversJob = null
            _rankCovers.value = emptyMap()
        }
        if (includeServerShelves && includeTopicUpdates) {
            loadTopicUpdates(force = true)
        } else {
            clearTopicUpdatesState()
        }
    }

    /** 同账号和分级下短时间切回发现页时复用当前画单。 */
    fun refreshArtlistShowcaseIfNeeded() {
        if (!started || !artlistEnabled) return
        loadArtlistShowcase(force = false)
    }

    fun retryArtlistShowcase() {
        if (!artlistEnabled) return
        loadArtlistShowcase(force = true)
    }

    private fun clearArtlistShowcaseState() {
        artlistFetchJob?.cancel()
        artlistFetchJob = null
        inFlightArtlistKey = null
        loadedArtlistKey = null
        artlistViewer = null
        artlistLoadedAtMs = 0L
        completedArtlistSaveBumps = 0L
        _artlistShowcase.value = null
    }

    fun toggleArtlistSave(item: Artlist) {
        if (!artlistEnabled) return
        val viewer = currentArtlistViewer()
        if (viewer.uid <= 0L || artlistViewer != viewer) return
        val current = _artlistShowcase.value ?: return
        val entry = current.findArtlist(item.id) ?: return
        val saveKey = viewer.uid to entry.id
        if (entry.uid == viewer.uid || !pendingArtlistSaves.add(saveKey)) return

        _artlistShowcase.value = current.copy(savingIds = current.savingIds + entry.id)
        viewModelScope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    ArtlistRepository.save(viewer.uid, entry.id, !entry.saved, artlistApiProvider.get())
                }
                if (viewer.uid != SessionManager.loggedInUid || artlistViewer?.uid != viewer.uid) return@launch
                if (artlistViewer == viewer && artlistFetchJob?.isActive != true) {
                    completedArtlistSaveBumps++
                }
                _artlistShowcase.update { state ->
                    if (state == null) return@update null
                    fun patchLane(lane: List<Artlist>): List<Artlist> = lane.map { list ->
                        if (list.id == updated.id) list.copy(saved = updated.saved, saveCount = updated.saveCount) else list
                    }
                    val previous = state.findArtlist(updated.id)
                    // A concurrent discover response may already include the write. Legacy responses have no totals.
                    val delta = if (state.stats.totalArtlists > 0 && previous != null && previous.saved != updated.saved) {
                        if (updated.saved) 1 else -1
                    } else 0
                    state.copy(
                        stats = state.stats.copy(
                            viewerSavedCount = (state.stats.viewerSavedCount + delta).coerceAtLeast(0),
                        ),
                        featured = patchLane(state.featured),
                        recommended = patchLane(state.recommended),
                        fresh = patchLane(state.fresh),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (viewer == currentArtlistViewer()) {
                    _artlistNotice.tryEmit(e.message?.takeIf { it.isNotBlank() }
                        ?: appContext.getString(R.string.artlist_network_error))
                }
            } finally {
                pendingArtlistSaves.remove(saveKey)
                if (artlistViewer?.uid == viewer.uid) {
                    _artlistShowcase.update { state ->
                        state?.copy(savingIds = state.savingIds - entry.id)
                    }
                }
                if (pendingArtlistSaves.isEmpty()) {
                    val bumps = completedArtlistSaveBumps
                    completedArtlistSaveBumps = 0L
                    val loaded = loadedArtlistKey
                    val currentRev = ArtlistRepository.revision.value
                    if (bumps > 0L &&
                        artlistFetchJob?.isActive != true &&
                        loaded != null &&
                        loaded.viewer == artlistViewer &&
                        currentRev == loaded.revision + bumps
                    ) {
                        // Absorb only revision bumps caused by our own in-place saves so
                        // observeArtlistShowcase does not trigger redundant full discover reloads.
                        loadedArtlistKey = loaded.copy(revision = currentRev)
                    }
                    if (loadedArtlistKey?.revision != currentRev) {
                        refreshArtlistShowcaseIfNeeded()
                    }
                }
            }
        }
    }

    private fun ArtlistShowcaseState.findArtlist(id: Long): Artlist? =
        sequenceOf(featured, recommended, fresh).flatten().firstOrNull { it.id == id }

    private fun currentArtlistViewer() = ArtlistViewer(SessionManager.loggedInUid, ArtlistRepository.r18)

    private fun savingArtlistIds(viewer: ArtlistViewer): Set<Long> =
        pendingArtlistSaves.filter { it.first == viewer.uid }.mapTo(mutableSetOf()) { it.second }

    private fun loadArtlistShowcase(force: Boolean) {
        val viewer = currentArtlistViewer()
        if (viewer != artlistViewer) {
            artlistViewer = viewer
            loadedArtlistKey = null
            completedArtlistSaveBumps = 0L
            _artlistShowcase.value = ArtlistShowcaseState(savingIds = savingArtlistIds(viewer))
        }
        val key = ArtlistLoadKey(viewer, ArtlistRepository.revision.value)
        val fresh = key == loadedArtlistKey &&
            SystemClock.elapsedRealtime() - artlistLoadedAtMs < ARTLIST_DISCOVER_TTL_MS
        if (!force && (fresh || (key == inFlightArtlistKey && artlistFetchJob?.isActive == true))) {
            return
        }
        artlistFetchJob?.cancel()
        inFlightArtlistKey = key
        val existing = _artlistShowcase.value
        if (existing == null || !existing.hasAnyContent) {
            _artlistShowcase.value = ArtlistShowcaseState(savingIds = savingArtlistIds(viewer))
        }
        artlistFetchJob = viewModelScope.launch {
            try {
                val payload = withContext(Dispatchers.IO) {
                    ArtlistRepository.discover(
                        viewer.uid, ARTLIST_DISCOVER_LIMIT, artlistApiProvider.get(), maxR18 = viewer.r18,
                    )
                }
                if (viewer != currentArtlistViewer() || key.revision != ArtlistRepository.revision.value) {
                    loadArtlistShowcase(force = false)
                    return@launch
                }
                loadedArtlistKey = key
                artlistLoadedAtMs = SystemClock.elapsedRealtime()
                _artlistShowcase.value = ArtlistShowcaseState(
                    loading = false,
                    error = null,
                    stats = payload.stats,
                    featured = payload.featured,
                    recommended = payload.recommended,
                    fresh = payload.fresh,
                    savingIds = savingArtlistIds(viewer),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (viewer != currentArtlistViewer()) {
                    loadArtlistShowcase(force = false)
                    return@launch
                }
                Timber.tag("Discover").d(e, "artlist showcase load failed")
                val prev = _artlistShowcase.value
                if (prev != null && prev.hasAnyContent) {
                    _artlistShowcase.value = prev.copy(loading = false, error = null)
                } else {
                    _artlistShowcase.value = ArtlistShowcaseState(
                        loading = false,
                        error = appContext.getString(R.string.artlist_network_error),
                        savingIds = savingArtlistIds(viewer),
                    )
                }
            }
        }
    }

    /** 回到发现页或权益变化时检查标签精选是否可用；无权限或 Lite 立即收起，有变化才重拉。 */
    fun refreshTopicUpdatesIfNeeded(includeTopicUpdates: Boolean) {
        if (!started) return
        if (!includeTopicUpdates) {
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
        topicRoamSeed = null
        publishTopicUpdates(null)
    }

    private fun loadTopicUpdates(force: Boolean) {
        topicResolveJob?.cancel()
        topicResolveJob = viewModelScope.launch {
            val source = CorpusTopicSupport.resolvePersonalTopicSource(appContext)
            val r18 = corpusMaxRestrict()
            val deleteAi = settingsProvider.current()?.isDeleteAIIllust == true
            val excludeAi = CorpusTopicSupport.shouldExcludeAiOnServerForRail()
            val key = source?.let { "${it.signature}|r18=$r18|delAi=$deleteAi|srvAi=$excludeAi" }
            if (source == null || source.tags.isEmpty()) {
                topicFetchJob?.cancel()
                topicFetchJob = null
                inFlightTopicKey = null
                loadedTopicKey = null
                publishTopicUpdates(null)
                return@launch
            }
            if (!force && (key == loadedTopicKey || (key == inFlightTopicKey && topicFetchJob?.isActive == true))) {
                return@launch
            }
            val currentSeed = topicRoamSeed
            val roamSeed = if (force || currentSeed == null) {
                FirstPartyApiSupport.nextRoamSeed(currentSeed).also { topicRoamSeed = it }
            } else {
                currentSeed
            }
            topicFetchJob?.cancel()
            inFlightTopicKey = key
            topicFetchJob = viewModelScope.launch {
                try {
                    fun emitIfChanged(illusts: List<Illust>) {
                        val current = _topicUpdates.value
                        if (illusts.isEmpty()) {
                            if (current != null || topicUpdatesEvent.value is TopicUpdatesEvent.Unset) {
                                publishTopicUpdates(null)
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
                        publishTopicUpdates(TopicUpdatesShelf(source, illusts))
                    }

                    var page = fetchTopicUpdatesPage(source.tags, r18, excludeAi, roamSeed)
                    var rawUpdates = page?.illusts.orEmpty()
                    var filtered = filterTopicRailIllusts(rawUpdates).take(TOPIC_RAIL_LIMIT)

                    // 部分冷标签仍在服务端构建且当前未凑满货架：先立刻展示已有内容，再短等补拉一轮。
                    if (page?.pending == true && filtered.size < TOPIC_RAIL_LIMIT) {
                        if (filtered.isNotEmpty()) {
                            emitIfChanged(filtered)
                        }
                        delay(TOPIC_PENDING_RETRY_MS)
                        val retried = fetchTopicUpdatesPage(source.tags, r18, excludeAi, roamSeed)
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
                                startCursor = CorpusTopicCursor.initial(
                                    source.tags,
                                    seenIds,
                                    startLaneIndex = roamSeed,
                                ),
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
                        publishTopicUpdates(null)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    // 临时网络失败不写入 loadedTopicKey，下次回到发现页自动重试。
                    Timber.tag("Discover").d(t, "topic updates shelf skipped")
                    if (loadedTopicKey != key) {
                        publishTopicUpdates(null)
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
        seed: Int,
    ): CorpusTopicUpdates? = try {
        pixshaftApiProvider.get().corpusTopicUpdates(
            CorpusTopicUpdatesQuery(
                tags = tags,
                r18 = r18,
                limit = TOPIC_UPDATES_REQUEST_LIMIT,
                excludeAi = excludeAi.takeIf { it },
                seed = seed,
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
                } catch (e: CancellationException) {
                    throw e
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
     * 并行拉取 pixshaft-api（6 榜）与 shaft-api-v2（10 榜）的 SFW `square_medium` 封面候选聚合。
     * 两侧各自独立到达即增量合入，单侧失败或旧服务端尚未上线时静默回退到矢量占位图，不弹 toast。
     */
    private fun loadRankCovers() {
        val gen = ++rankCoversGeneration
        rankCoversJob?.cancel()
        rankCoversJob = viewModelScope.launch {
            launch {
                val parsed = fetchRankCovers("pixshaft") {
                    pixshaftApiProvider.get().discoverRankCovers()
                }
                if (gen == rankCoversGeneration && parsed.isNotEmpty()) {
                    _rankCovers.update { it + parsed }
                }
            }
            launch {
                val parsed = fetchRankCovers("v2") {
                    ShaftApiV2Client.service.discoverRankCovers()
                }
                if (gen == rankCoversGeneration && parsed.isNotEmpty()) {
                    _rankCovers.update { it + parsed }
                }
            }
        }
    }

    private suspend fun fetchRankCovers(
        source: String,
        call: suspend () -> DiscoverRankCoversResponse,
    ): Map<TemplateRoute, List<RankCoverCandidate>> = withContext(Dispatchers.IO) {
        try {
            parseRankCovers(call())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.tag("Discover").d(t, "rank covers ($source) fetch skipped")
            emptyMap()
        }
    }

    private fun parseRankCovers(
        resp: DiscoverRankCoversResponse?,
    ): Map<TemplateRoute, List<RankCoverCandidate>> {
        val raw = resp?.covers ?: return emptyMap()
        val parsed = LinkedHashMap<TemplateRoute, List<RankCoverCandidate>>(raw.size)
        raw.forEach { (key, list) ->
            val route = DiscoverRankingsCatalog.routeForCoverKey(key) ?: return@forEach
            val clean = list.orEmpty().mapNotNull { item ->
                if (item == null) return@mapNotNull null
                val url = item.square_medium?.trim()
                if (!DiscoverRankingsCatalog.isValidSquareCoverUrl(url)) return@mapNotNull null
                RankCoverCandidate(
                    id = item.id,
                    userId = item.user_id,
                    squareMedium = url!!,
                    aiType = item.ai_type,
                )
            }
            if (clean.isNotEmpty()) {
                parsed[route] = clean
            }
        }
        return parsed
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
        viewModelScope.launch {
            val list = try {
                val illusts = apiProvider.get().getNewWorks("illust").illusts.orEmpty()
                Timber.d("Discovery/Repo latest got ${illusts.size} items")
                discoveryPool.collect(illusts, "latest:illust")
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
                    objectPool.updateIllusts(filtered)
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
                    val json = appContext.assets.open(INDEX_FILE)
                        .bufferedReader().use { it.readText() }
                    val type = object : TypeToken<List<PrimeTagIndexItem>>() {}.type
                    gson.fromJson<List<PrimeTagIndexItem>>(json, type) ?: emptyList()
                } catch (e: CancellationException) {
                    throw e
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
        private const val ARTLIST_DISCOVER_LIMIT = 8
        private const val ARTLIST_DISCOVER_TTL_MS = 60_000L
    }
}
