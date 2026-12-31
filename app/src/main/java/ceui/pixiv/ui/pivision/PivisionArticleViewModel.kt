package ceui.pixiv.ui.pivision

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.pixiv.actions.PixivActions
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.ui.translate.appTranslateTargetLang
import ceui.pixiv.ui.translate.currentTranslator
import ceui.pixiv.ui.translate.onceThinkingPhase
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

sealed class PivisionArticleUiState {
    data class LoadingCold(val preview: PivisionArticlePreview) : PivisionArticleUiState()
    data class LoadingWithPreview(val preview: PivisionArticlePreview) : PivisionArticleUiState()
    data class Loaded(
        val preview: PivisionArticlePreview,
        val detail: PivisionArticleDetail,
        val isRefreshing: Boolean = false,
    ) : PivisionArticleUiState()

    data class Error(
        val preview: PivisionArticlePreview,
        val message: String? = null,
    ) : PivisionArticleUiState()
}

data class PivisionLeadTranslationState(
    val sourcePlain: String? = null,
    val translatedText: String? = null,
    val showTranslated: Boolean = false,
    val isTranslating: Boolean = false,
)

sealed class PivisionArticleEvent {
    data class RefreshFailed(val error: Throwable) : PivisionArticleEvent()
    data class TranslateFailed(val error: Throwable?) : PivisionArticleEvent()
    data class BookmarkFailed(val error: Throwable) : PivisionArticleEvent()
    data class BookmarkToggled(val illustId: Long, val bookmarked: Boolean) : PivisionArticleEvent()
}

@HiltViewModel
class PivisionArticleViewModel @Inject constructor(
    private val repository: PivisionArticleRepository,
) : ViewModel() {

    private var currentPreview: PivisionArticlePreview? = null
    private var loadJob: Job? = null
    private var bookmarkObserverJob: Job? = null
    private var leadTranslateJob: Job? = null

    private val _uiState = MutableStateFlow<PivisionArticleUiState>(
        PivisionArticleUiState.LoadingCold(PivisionArticlePreview("")),
    )
    val uiState: StateFlow<PivisionArticleUiState> = _uiState.asStateFlow()

    private val _leadTranslation = MutableStateFlow(PivisionLeadTranslationState())
    val leadTranslation: StateFlow<PivisionLeadTranslationState> = _leadTranslation.asStateFlow()

    private val _bookmarkedIds = MutableStateFlow<Set<Long>>(emptySet())
    val bookmarkedIds: StateFlow<Set<Long>> = _bookmarkedIds.asStateFlow()

    private val _bookmarkingIds = MutableStateFlow<Set<Long>>(emptySet())
    val bookmarkingIds: StateFlow<Set<Long>> = _bookmarkingIds.asStateFlow()

    private val _events = MutableSharedFlow<PivisionArticleEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<PivisionArticleEvent> = _events.asSharedFlow()

    fun initIfNeeded(preview: PivisionArticlePreview) {
        val normalizedUrl = PivisionArticleParser.normalizeArticleUrl(preview.articleUrl)
        val normalizedPreview = preview.copy(articleUrl = normalizedUrl)
        if (currentPreview?.articleUrl == normalizedUrl && _uiState.value !is PivisionArticleUiState.Error) {
            return
        }
        currentPreview = normalizedPreview
        val cached = repository.peekCached(normalizedUrl)
        if (cached != null && cached.hasRenderableBody) {
            _uiState.value = PivisionArticleUiState.Loaded(normalizedPreview, cached)
            observeArtworksInPool(cached)
            return
        }
        load(forceRefresh = false)
    }

    fun refresh() {
        load(forceRefresh = true)
    }

    fun retry() {
        load(forceRefresh = true)
    }

    private fun load(forceRefresh: Boolean) {
        val preview = currentPreview ?: return
        loadJob?.cancel()

        val existing = _uiState.value
        when {
            existing is PivisionArticleUiState.Loaded -> {
                _uiState.value = existing.copy(isRefreshing = true)
            }
            !preview.title.isNullOrBlank() || !preview.thumbnailUrl.isNullOrBlank() -> {
                _uiState.value = PivisionArticleUiState.LoadingWithPreview(preview)
            }
            else -> {
                _uiState.value = PivisionArticleUiState.LoadingCold(preview)
            }
        }

        loadJob = viewModelScope.launch {
            try {
                val detail = repository.loadArticle(preview.articleUrl, forceRefresh = forceRefresh)
                if (!detail.hasRenderableBody) {
                    _uiState.value = PivisionArticleUiState.Error(preview, message = null)
                    return@launch
                }
                _uiState.value = PivisionArticleUiState.Loaded(
                    preview = preview,
                    detail = detail,
                    isRefreshing = false,
                )
                observeArtworksInPool(detail)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Timber.tag(TAG).w(e, "Failed to load pixivision article %s", preview.articleUrl)
                val current = _uiState.value
                if (current is PivisionArticleUiState.Loaded) {
                    _uiState.value = current.copy(isRefreshing = false)
                    _events.tryEmit(PivisionArticleEvent.RefreshFailed(e))
                } else {
                    _uiState.value = PivisionArticleUiState.Error(preview, e.localizedMessage)
                }
            }
        }
    }

    private fun observeArtworksInPool(detail: PivisionArticleDetail) {
        bookmarkObserverJob?.cancel()
        val ids = detail.artworkBlocks.map { it.illustId }.filter { it > 0L }.distinct()
        if (ids.isEmpty()) {
            _bookmarkedIds.value = emptySet()
            return
        }
        bookmarkObserverJob = viewModelScope.launch {
            val flows = ids.map { id ->
                ObjectPool.observeIllust(id).map { illust -> id to (illust?.is_bookmarked == true) }
            }
            combine(flows) { pairs ->
                pairs.filter { it.second }.mapTo(LinkedHashSet()) { it.first }
            }.collect { bookmarked ->
                _bookmarkedIds.value = bookmarked
            }
        }
    }

    fun toggleArtworkBookmark(illustId: Long) {
        if (illustId <= 0L) return
        if (illustId in _bookmarkingIds.value) return

        val cached = ObjectPool.current<Illust>(illustId)
        if (cached != null) {
            val targetBookmarked = cached.is_bookmarked != true
            PixivActions.setIllustBookmark(cached, targetBookmarked)
            _events.tryEmit(PivisionArticleEvent.BookmarkToggled(illustId, targetBookmarked))
            return
        }

        _bookmarkingIds.update { it + illustId }
        viewModelScope.launch {
            try {
                val illust = withContext(Dispatchers.IO) {
                    Client.appApi.getIllust(illustId).illust
                } ?: throw IllegalStateException("Illust $illustId not found")
                ObjectPool.update(illust)
                if (illust.is_bookmarked != true) {
                    PixivActions.setIllustBookmark(illust, true)
                }
                _events.tryEmit(PivisionArticleEvent.BookmarkToggled(illustId, true))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Timber.tag(TAG).w(e, "Quick bookmark failed for illust=%d", illustId)
                _events.tryEmit(PivisionArticleEvent.BookmarkFailed(e))
            } finally {
                _bookmarkingIds.update { it - illustId }
            }
        }
    }

    fun toggleLeadTranslation(plainText: String) {
        val trimmed = plainText.trim()
        if (trimmed.isEmpty()) return

        val current = _leadTranslation.value
        if (current.isTranslating) return
        if (current.sourcePlain == trimmed && !current.translatedText.isNullOrBlank()) {
            _leadTranslation.value = current.copy(showTranslated = !current.showTranslated)
            return
        }

        leadTranslateJob?.cancel()
        _leadTranslation.value = current.copy(
            sourcePlain = trimmed,
            isTranslating = true,
        )
        leadTranslateJob = viewModelScope.launch {
            try {
                val translated = currentTranslator().translateWithSource(
                    trimmed,
                    appTranslateTargetLang(),
                    onPhase = onceThinkingPhase(),
                )
                if (translated.value.isBlank()) {
                    _leadTranslation.update { it.copy(isTranslating = false) }
                    _events.tryEmit(PivisionArticleEvent.TranslateFailed(null))
                } else {
                    _leadTranslation.value = PivisionLeadTranslationState(
                        sourcePlain = trimmed,
                        translatedText = translated.value,
                        showTranslated = true,
                        isTranslating = false,
                    )
                }
            } catch (e: CancellationException) {
                _leadTranslation.update { it.copy(isTranslating = false) }
                throw e
            } catch (e: Throwable) {
                Timber.tag(TAG).w(e, "Lead translation failed")
                _leadTranslation.update { it.copy(isTranslating = false) }
                _events.tryEmit(PivisionArticleEvent.TranslateFailed(e))
            }
        }
    }

    private companion object {
        const val TAG = "PivisionArticleVM"
    }
}
