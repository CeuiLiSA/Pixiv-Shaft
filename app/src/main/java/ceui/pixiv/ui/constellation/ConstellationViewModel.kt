package ceui.pixiv.ui.constellation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.lisa.helper.IllustNovelFilter
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.prime.CorpusChannelStore
import ceui.pixiv.ui.prime.corpusMaxRestrict
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

@HiltViewModel
class ConstellationViewModel @Inject constructor(
    private val repository: ConstellationTasteRepository,
    private val channelStore: CorpusChannelStore,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ConstellationUiState())
    val uiState: StateFlow<ConstellationUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<ConstellationEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<ConstellationEvent> = _events.asSharedFlow()

    private var tasteSnapshot: ConstellationTasteRepository.LocalTasteSnapshot? = null
    private val sessionDiscoveredKeys = HashSet<String>()
    private var initialized = false
    private var currentR18: Int = 0
    private var activeLoadJob: Job? = null
    private var crossEdgeJob: Job? = null
    private var searchJob: Job? = null
    private var fusionJob: Job? = null
    private var fusionLoadMoreJob: Job? = null
    private var activeFusionCursor: ConstellationTasteRepository.FusionPaginationCursor? = null

    fun initialize(initialTag: String?) {
        if (initialized) return
        initialized = true
        currentR18 = corpusMaxRestrict()
        val uid = SessionManager.loggedInUid
        viewModelScope.launch {
            _uiState.update { it.copy(status = ConstellationLoadStatus.LOADING, errorMessage = null) }
            val taste = repository.loadLocalTasteSnapshot(uid)
            tasteSnapshot = taste
            _uiState.update {
                it.copy(
                    soulTags = taste.soulTags,
                    totalDiscoveredAllTime = taste.persistedDiscoveredCount,
                )
            }

            val seedTag = initialTag?.trim()?.takeIf { it.isNotEmpty() }
                ?: taste.soulTags.firstOrNull()?.tag
                ?: repository.fetchDefaultFallbackStar(currentR18).first

            val soulMatch = taste.soulTags.firstOrNull { it.tag.equals(seedTag, ignoreCase = true) }
            loadStarInternal(
                tag = seedTag,
                knownPreviewUrl = soulMatch?.previewUrl,
                knownTranslation = soulMatch?.translatedName,
                appendTrail = true,
                clearFogIfNeeded = false,
            )
        }
    }

    fun refreshForRestrictChange() {
        val nextR18 = corpusMaxRestrict()
        if (nextR18 == currentR18) return
        currentR18 = nextR18
        val currentCore = _uiState.value.graph?.core ?: return
        loadStarInternal(
            tag = currentCore.tag,
            knownPreviewUrl = currentCore.primaryPreviewUrl,
            knownTranslation = currentCore.translatedName,
            appendTrail = false,
            clearFogIfNeeded = false,
        )
    }

    fun retry() {
        val target = _uiState.value.graph?.core?.tag
            ?: _uiState.value.warpTrail.lastOrNull()?.tag
            ?: _uiState.value.soulTags.firstOrNull()?.tag
            ?: "初音ミク"
        loadStarInternal(
            tag = target,
            knownPreviewUrl = null,
            knownTranslation = null,
            appendTrail = false,
            clearFogIfNeeded = false,
        )
    }

    fun selectNode(tag: String?) {
        _uiState.update { state ->
            val resolved = tag?.takeIf { state.graph?.findNode(it) != null }
            state.copy(focusedTag = resolved)
        }
    }

    fun warpToTag(
        tag: String,
        knownPreviewUrl: String? = null,
        knownTranslation: String? = null,
    ) {
        val clean = tag.trim()
        if (clean.isEmpty()) return
        val existingNode = _uiState.value.graph?.findNode(clean)
        val preview = knownPreviewUrl ?: existingNode?.primaryPreviewUrl
        val translation = knownTranslation ?: existingNode?.translatedName
        val wasFog = existingNode != null && !existingNode.isExplored

        loadStarInternal(
            tag = clean,
            knownPreviewUrl = preview,
            knownTranslation = translation,
            appendTrail = true,
            clearFogIfNeeded = wasFog,
        )
    }

    fun warpToTrailIndex(index: Int) {
        val trail = _uiState.value.warpTrail
        if (index !in trail.indices) return
        val target = trail[index]
        _uiState.update { it.copy(warpTrail = trail.take(index + 1)) }
        loadStarInternal(
            tag = target.tag,
            knownPreviewUrl = target.previewUrl,
            knownTranslation = target.displayTitle.takeIf { it != target.tag },
            appendTrail = false,
            clearFogIfNeeded = false,
        )
    }

    fun warpToPrimarySoulTag() {
        val primary = _uiState.value.soulTags.firstOrNull() ?: return
        warpToTag(
            tag = primary.tag,
            knownPreviewUrl = primary.previewUrl,
            knownTranslation = primary.translatedName,
        )
    }

    fun toggleFogHighlight() {
        _uiState.update { it.copy(fogHighlightActive = !it.fogHighlightActive) }
    }

    fun onSearchQueryChanged(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        searchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            _uiState.update { it.copy(searchSuggestions = emptyList(), isSearching = false) }
            return
        }
        searchJob = viewModelScope.launch {
            _uiState.update { it.copy(isSearching = true) }
            delay(180L)
            val items = repository.searchTags(trimmed, currentR18)
            _uiState.update { it.copy(searchSuggestions = items, isSearching = false) }
        }
    }

    fun fuseStars(tagA: String, tagB: String) {
        val graph = _uiState.value.graph ?: return
        val nodeA = graph.findNode(tagA) ?: return
        val nodeB = graph.findNode(tagB) ?: return
        if (nodeA.tag.equals(nodeB.tag, ignoreCase = true)) return

        // Fusing an unexplored fog star also clears its fog without shifting the camera!
        markDiscoveredIfFog(nodeA, focusCamera = false)
        markDiscoveredIfFog(nodeB, focusCamera = false)

        val pair = FusionPair(starA = nodeA, starB = nodeB)
        _events.tryEmit(ConstellationEvent.FusionTriggered(nodeA, nodeB))

        fusionJob?.cancel()
        fusionLoadMoreJob?.cancel()
        activeFusionCursor = null
        fusionJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    fusionState = FusionFeedState.Loading(pair),
                    fusionPresentation = FusionPresentation.CARD_REVEAL,
                )
            }
            val excludeAi = try {
                IllustNovelFilter.isAiFilterEnabled()
            } catch (_: Throwable) {
                false
            }
            try {
                val result = repository.fetchFusionWorks(
                    starA = nodeA,
                    starB = nodeB,
                    r18 = currentR18,
                    excludeAi = excludeAi,
                )
                activeFusionCursor = result.nextCursor
                val nextState = if (result.illusts.isEmpty()) {
                    FusionFeedState.Empty(pair)
                } else {
                    FusionFeedState.Ready(
                        pair = pair,
                        illusts = result.illusts,
                        exactMatchCount = result.exactMatchCount,
                        sourceKind = result.sourceKind,
                        hasMore = result.hasMore,
                        isLoadingMore = false,
                    )
                }
                _uiState.update { it.copy(fusionState = nextState) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "constellation fusion failed")
                _uiState.update {
                    it.copy(fusionState = FusionFeedState.Error(pair, t.message ?: "load_failed"))
                }
            }
        }
    }

    fun loadMoreFusionWorks() {
        val current = _uiState.value.fusionState as? FusionFeedState.Ready ?: return
        if (current.isLoadingMore || !current.hasMore) return
        val cursor = activeFusionCursor ?: return

        _uiState.update { state ->
            val ready = state.fusionState as? FusionFeedState.Ready ?: return@update state
            if (ready.pair != current.pair) return@update state
            state.copy(fusionState = ready.copy(isLoadingMore = true))
        }

        fusionLoadMoreJob?.cancel()
        fusionLoadMoreJob = viewModelScope.launch {
            val excludeAi = try {
                IllustNovelFilter.isAiFilterEnabled()
            } catch (_: Throwable) {
                false
            }
            try {
                val existingIds = current.illusts.mapTo(HashSet(current.illusts.size)) { it.id }
                val next = repository.fetchNextFusionPage(
                    starA = current.pair.starA,
                    starB = current.pair.starB,
                    r18 = currentR18,
                    excludeAi = excludeAi,
                    cursor = cursor,
                    existingIds = existingIds,
                )
                activeFusionCursor = next.nextCursor
                _uiState.update { state ->
                    val ready = state.fusionState as? FusionFeedState.Ready ?: return@update state
                    if (ready.pair != current.pair) return@update state
                    val merged = if (next.illusts.isEmpty()) {
                        ready.illusts
                    } else {
                        val seen = ready.illusts.mapTo(HashSet(ready.illusts.size + next.illusts.size)) { it.id }
                        ready.illusts + next.illusts.filter { seen.add(it.id) }
                    }
                    val addedCount = merged.size - ready.illusts.size
                    state.copy(
                        fusionState = ready.copy(
                            illusts = merged,
                            exactMatchCount = ready.exactMatchCount + addedCount,
                            hasMore = next.hasMore,
                            isLoadingMore = false,
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "constellation fusion loadMore failed")
                _uiState.update { state ->
                    val ready = state.fusionState as? FusionFeedState.Ready ?: return@update state
                    if (ready.pair != current.pair) return@update state
                    state.copy(fusionState = ready.copy(isLoadingMore = false))
                }
            }
        }
    }

    fun openFusionResultsSheet() {
        if (_uiState.value.fusionState is FusionFeedState.Idle) return
        _uiState.update { it.copy(fusionPresentation = FusionPresentation.RESULTS_SHEET) }
    }

    fun dismissFusion() {
        fusionJob?.cancel()
        fusionLoadMoreJob?.cancel()
        activeFusionCursor = null
        _uiState.update {
            it.copy(
                fusionState = FusionFeedState.Idle,
                fusionPresentation = FusionPresentation.NONE,
            )
        }
    }

    fun saveFusionAsChannel(pair: FusionPair, defaultName: String) {
        viewModelScope.launch {
            val uid = SessionManager.loggedInUid
            channelStore.ensureLoaded(uid)
            val tags = listOf(pair.starA.tag, pair.starB.tag)
            val excludeAi = try {
                IllustNovelFilter.isAiFilterEnabled()
            } catch (_: Throwable) {
                false
            }
            val created = try {
                channelStore.createChannel(
                    rawName = defaultName,
                    rawTags = tags,
                    excludeAi = excludeAi,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "saveFusionAsChannel failed")
                null
            }
            if (created != null) {
                _events.tryEmit(ConstellationEvent.ToastMessage(created.name))
            }
        }
    }

    private fun markDiscoveredIfFog(node: ConstellationNode, focusCamera: Boolean) {
        if (node.isExplored) return
        val uid = SessionManager.loggedInUid
        val key = ConstellationTagNormalizer.canonicalKey(node.tag)
        val persistedNew = repository.markTagDiscovered(uid, node.tag, node.translatedName)
        val sessionNew = sessionDiscoveredKeys.add(key)

        // Update local taste snapshot in memory so subsequent hops stay lit
        tasteSnapshot?.let { current ->
            val updatedKeys = HashSet(current.exploredKeys).apply {
                add(key)
                ConstellationTagNormalizer.canonicalKey(node.translatedName)
                    .takeIf { it.isNotEmpty() }
                    ?.let(::add)
            }
            tasteSnapshot = current.copy(
                exploredKeys = updatedKeys,
                persistedDiscoveredCount = current.persistedDiscoveredCount + if (persistedNew) 1 else 0,
            )
        }

        _uiState.update { state ->
            val updatedGraph = state.graph?.let { g ->
                g.copy(
                    satellites = g.satellites.map { sat ->
                        if (sat.tag.equals(node.tag, ignoreCase = true)) {
                            sat.copy(isExplored = true, newlyDiscovered = true)
                        } else {
                            sat
                        }
                    },
                )
            }
            state.copy(
                graph = updatedGraph,
                totalDiscoveredInSession = state.totalDiscoveredInSession + if (sessionNew) 1 else 0,
                totalDiscoveredAllTime = state.totalDiscoveredAllTime + if (persistedNew) 1 else 0,
            )
        }

        if (sessionNew) {
            _events.tryEmit(
                ConstellationEvent.FogCleared(
                    tag = node.tag,
                    displayTitle = node.displayTitle,
                    sessionDiscoveries = _uiState.value.totalDiscoveredInSession,
                    focusCamera = focusCamera,
                ),
            )
        }
    }

    private fun loadStarInternal(
        tag: String,
        knownPreviewUrl: String?,
        knownTranslation: String?,
        appendTrail: Boolean,
        clearFogIfNeeded: Boolean,
    ) {
        activeLoadJob?.cancel()
        crossEdgeJob?.cancel()
        activeLoadJob = viewModelScope.launch {
            val uid = SessionManager.loggedInUid
            var clearingFog = false
            var fogRevealStartNanos = 0L
            if (clearFogIfNeeded) {
                val node = _uiState.value.graph?.findNode(tag)
                if (node != null) {
                    if (!node.isExplored) {
                        clearingFog = true
                        fogRevealStartNanos = System.nanoTime()
                    }
                    markDiscoveredIfFog(node, focusCamera = true)
                }
            }

            val taste = tasteSnapshot ?: repository.loadLocalTasteSnapshot(uid).also {
                tasteSnapshot = it
            }

            val hadGraph = _uiState.value.graph != null
            _uiState.update {
                it.copy(
                    status = if (hadGraph) ConstellationLoadStatus.READY else ConstellationLoadStatus.LOADING,
                    isWarping = hadGraph,
                    focusedTag = null,
                    errorMessage = null,
                    isMaxGated = false,
                )
            }

            when (
                val outcome = repository.fetchConstellation(
                    tag = tag,
                    r18 = currentR18,
                    taste = taste,
                    knownCorePreviewUrl = knownPreviewUrl,
                    knownCoreTranslation = knownTranslation,
                    newlyDiscoveredTags = sessionDiscoveredKeys,
                )
            ) {
                is ConstellationTasteRepository.GraphFetchOutcome.Success -> {
                    // Let the golden fog-dissolve veil & artwork reveal breathe before gliding into center
                    if (clearingFog) {
                        val elapsedMs = (System.nanoTime() - fogRevealStartNanos) / 1_000_000L
                        val remainMs = FOG_REVEAL_MIN_BEAT_MS - elapsedMs
                        if (remainMs > 0L) delay(remainMs)
                    }
                    val graph = outcome.graph
                    _uiState.update { state ->
                        val nextTrail = if (appendTrail) {
                            buildNextTrail(state.warpTrail, graph.core)
                        } else {
                            state.warpTrail
                        }
                        state.copy(
                            status = ConstellationLoadStatus.READY,
                            graph = graph,
                            isWarping = false,
                            isMaxGated = false,
                            errorMessage = null,
                            warpTrail = nextTrail,
                        )
                    }
                    enrichWithCrossEdges(graph)
                }

                is ConstellationTasteRepository.GraphFetchOutcome.MaxTierRequired -> {
                    _uiState.update {
                        it.copy(
                            status = if (it.graph != null) ConstellationLoadStatus.READY else ConstellationLoadStatus.ERROR,
                            isWarping = false,
                            isMaxGated = true,
                            errorMessage = "max_required",
                        )
                    }
                    _events.tryEmit(ConstellationEvent.RequireMaxUpgrade(outcome.tag))
                }

                is ConstellationTasteRepository.GraphFetchOutcome.Failure -> {
                    _uiState.update {
                        it.copy(
                            status = if (it.graph != null) ConstellationLoadStatus.READY else ConstellationLoadStatus.ERROR,
                            isWarping = false,
                            errorMessage = outcome.message,
                        )
                    }
                }
            }
        }
    }

    private fun enrichWithCrossEdges(graph: ConstellationGraph) {
        crossEdgeJob?.cancel()
        crossEdgeJob = viewModelScope.launch {
            // Debounce secondary cross-edge fan-out so rapid hop-hop-hop exploration never spams the API
            delay(420L)
            val secondary = repository.fetchSecondaryCrossEdges(graph, currentR18)
            if (secondary.isEmpty()) return@launch
            _uiState.update { state ->
                val cur = state.graph ?: return@update state
                if (!cur.core.tag.equals(graph.core.tag, ignoreCase = true)) return@update state
                state.copy(graph = cur.copy(edges = cur.edges + secondary))
            }
        }
    }

    private fun buildNextTrail(
        current: List<WarpTrailEntry>,
        core: ConstellationNode,
    ): List<WarpTrailEntry> {
        val entry = WarpTrailEntry(
            tag = core.tag,
            displayTitle = core.displayTitle,
            previewUrl = core.primaryPreviewUrl,
        )
        val existingIdx = current.indexOfLast { it.tag.equals(core.tag, ignoreCase = true) }
        val trimmed = if (existingIdx >= 0) {
            current.take(existingIdx) + entry
        } else {
            current + entry
        }
        return if (trimmed.size > MAX_TRAIL_LENGTH) trimmed.takeLast(MAX_TRAIL_LENGTH) else trimmed
    }

    companion object {
        private const val MAX_TRAIL_LENGTH = 8
        private const val FOG_REVEAL_MIN_BEAT_MS = 480L
    }
}
