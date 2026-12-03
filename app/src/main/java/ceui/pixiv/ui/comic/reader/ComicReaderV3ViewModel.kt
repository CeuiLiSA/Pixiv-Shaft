package ceui.pixiv.ui.comic.reader

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.lisa.download.IllustDownload
import ceui.lisa.utils.Params
import ceui.pixiv.api.API
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.imageloader.PageImageSourceResolver
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Provider

/**
 * ViewModel：Comic Reader 的 SSOT（单一真相源）。
 *
 * 持有所有跨配置变更需要存活的状态：
 * - 加载状态 / 当前页 / 页面列表（[loadState] / [currentPage]，纯 StateFlow）
 * - 会话计时器（[ComicStatsTracker]） —— 旋转 Fragment 不会重置计时
 * - 主动预取器（[ComicPagePrefetcher]） —— 指纹去重 across rotation
 *
 * 业务操作（加书签 / 跳系列）经由 Hilt 注入的 UseCase 调度，Fragment 只发 intent。
 * 一次性 UI 效果（Toast、navigate）走 [events] Flow，避免黏性事件 replay 问题。
 */
@HiltViewModel(assistedFactory = ComicReaderV3ViewModel.Factory::class)
class ComicReaderV3ViewModel internal constructor(
    val illustId: Long,
    private val appContext: Context,
    statsRepository: ComicStatsRepository,
    private val addBookmark: AddComicBookmarkUseCase,
    private val jumpSeries: JumpComicSeriesUseCase,
    private val apiProvider: Provider<API>,
    private val objectPool: ObjectPool,
    private val readLastPage: (Long) -> Int,
    private val saveLastPage: (Long, Int, Int) -> Unit,
    private val prefetchEnabled: Boolean,
) : ViewModel() {

    @AssistedInject
    constructor(
        @Assisted illustId: Long,
        @ApplicationContext appContext: Context,
        statsRepository: ComicStatsRepository,
        addBookmark: AddComicBookmarkUseCase,
        jumpSeries: JumpComicSeriesUseCase,
        apiProvider: Provider<API>,
        objectPool: ObjectPool,
    ) : this(
        illustId = illustId,
        appContext = appContext,
        statsRepository = statsRepository,
        addBookmark = addBookmark,
        jumpSeries = jumpSeries,
        apiProvider = apiProvider,
        objectPool = objectPool,
        readLastPage = ComicReaderProgressStore::lastPage,
        saveLastPage = ComicReaderProgressStore::savePage,
        prefetchEnabled = true,
    )

    @AssistedFactory
    interface Factory {
        fun create(illustId: Long): ComicReaderV3ViewModel
    }

    sealed class LoadState {
        object Idle : LoadState()
        object Loading : LoadState()
        data class Loaded(val illust: Illust, val pages: List<ComicPage>) : LoadState()
        data class Error(val message: String) : LoadState()
    }

    data class ComicPage(
        val index: Int,
        val previewUrl: String,
        val originalUrl: String,
    )

    /** 一次性 UI 效果，每次 collect 仅消费新事件，不 replay。 */
    sealed class UiEvent {
        data class Toast(val resId: Int, val args: List<Any> = emptyList()) : UiEvent()
        data class NavigateToReader(val illustId: Long) : UiEvent()
        object DismissAndFinish : UiEvent()
    }

    private val _loadState = MutableStateFlow<LoadState>(LoadState.Idle)
    val loadState: StateFlow<LoadState> = _loadState.asStateFlow()

    private val _currentPage = MutableStateFlow(0)
    val currentPage: StateFlow<Int> = _currentPage.asStateFlow()

    private val _events = MutableSharedFlow<UiEvent>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    private val statsTracker = ComicStatsTracker(illustId, statsRepository)
    private val prefetcher = ComicPagePrefetcher(viewModelScope)

    fun load() {
        if (_loadState.value is LoadState.Loading || _loadState.value is LoadState.Loaded) return
        _loadState.value = LoadState.Loading
        val cached = objectPool.current<Illust>(illustId)
        if (cached != null) {
            applyIllust(cached)
            return
        }
        viewModelScope.launch {
            runCatching { apiProvider.get().getIllust(illustId).illust }
                .onSuccess { modern ->
                    if (modern == null) {
                        _loadState.value = LoadState.Error("作品不存在")
                        return@onSuccess
                    }
                    objectPool.updateIllust(modern)
                    applyIllust(modern)
                }
                .onFailure { e ->
                    Timber.tag("ComicReaderV3").e(e, "load failed for illust=$illustId")
                    _loadState.value = LoadState.Error(e.message ?: "加载失败")
                }
        }
    }

    private fun applyIllust(illust: Illust) {
        val total = illust.page_count.takeIf { it > 0 } ?: 1
        val pages = (0 until total).map { i ->
            ComicPage(
                index = i,
                previewUrl = IllustDownload.getUrl(illust, i, Params.IMAGE_RESOLUTION_LARGE),
                originalUrl = IllustDownload.getUrl(illust, i, Params.IMAGE_RESOLUTION_ORIGINAL),
            )
        }
        val loaded = LoadState.Loaded(illust, pages)
        val resume = readLastPage(illustId).coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        _loadState.value = loaded
        _currentPage.value = resume
        prefetcher.reset()
        prefetchAround(loaded, resume)
    }

    // ---- Intent API（Fragment 只调这些方法） -------------------------------

    fun onPageChanged(index: Int) {
        if (_currentPage.value == index) return
        val previous = _currentPage.value
        _currentPage.value = index
        val total = (_loadState.value as? LoadState.Loaded)?.pages?.size ?: return
        saveLastPage(illustId, index, total)
        if (previous != index) statsTracker.recordFlip()
        (_loadState.value as? LoadState.Loaded)?.let { prefetchAround(it, index) }
    }

    /**
     * 用户主动 step（左/右点击区 / 音量键）的目标页；已到边界返回 null。
     *
     * 只算不写：由调用方让容器翻过去，容器回调 [onPageChanged] 才落当前页。这里要是先写了
     * [_currentPage]，[onPageChanged] 会因「页没变」提前返回，进度不存、预取不往前推。
     */
    fun stepTarget(forward: Boolean): Int? {
        val total = (_loadState.value as? LoadState.Loaded)?.pages?.size ?: return null
        val cur = _currentPage.value
        val target = if (forward) cur + 1 else cur - 1
        return target.takeIf { it in 0 until total }
    }

    /** session 起始：onResume 调一次。计时由 ViewModel 持有，旋转 Fragment 不重置。 */
    fun onSessionStart() = statsTracker.start()

    /** session 落库：onPause 调一次。Use case 内部走应用级 IO scope。 */
    fun onSessionFlush() {
        val total = (_loadState.value as? LoadState.Loaded)?.pages?.size ?: 0
        statsTracker.flush(_currentPage.value, total)
    }

    /**
     * 预取交给统一的来源判定。本地已下载 / 本地 URL / 已缓存时它什么都不做（不需要下），
     * 需要网络时它内部已经 `obtain` 过、下载就排上队了 —— 这正是预取要的效果。
     */
    private fun prefetchAround(state: LoadState.Loaded, index: Int) {
        if (!prefetchEnabled) return
        prefetcher.prefetchAround(state.pages, index) { page, url ->
            PageImageSourceResolver.resolve(appContext, state.illust, page.index, url)
        }
    }

    /** 设置 Image 类变更时（fitMode / loadOriginal）触发预取重算。 */
    fun onImageSettingsChanged() {
        val state = _loadState.value as? LoadState.Loaded ?: return
        prefetcher.reset()
        prefetchAround(state, _currentPage.value)
    }

    /** 加书签 intent：成功 → events 推送 Toast；失败 → 静默或 toast。 */
    fun addBookmarkAt(pageIndex: Int) {
        val state = _loadState.value as? LoadState.Loaded ?: return
        when (val r = addBookmark.invoke(state.illust, state.pages, pageIndex)) {
            is AddComicBookmarkUseCase.Result.Added ->
                _events.tryEmit(
                    UiEvent.Toast(
                        ceui.lisa.R.string.comic_reader_bookmarks_added,
                        listOf(r.pageIndex + 1),
                    )
                )
            AddComicBookmarkUseCase.Result.InvalidPage -> Unit
        }
    }

    /** 系列上下篇 intent：UseCase 返回 Outcome → 转 UiEvent。 */
    fun jumpSeriesNeighbor(forward: Boolean) {
        val state = _loadState.value as? LoadState.Loaded ?: return
        // 系列走 SeriesCache 缓存后，翻页基本是即时的，不再需要「正在查找系列…」的等待 toast。
        jumpSeries.invoke(viewModelScope, state.illust, forward) { outcome ->
            when (outcome) {
                JumpComicSeriesUseCase.Outcome.NoSeries ->
                    _events.tryEmit(UiEvent.Toast(ceui.lisa.R.string.comic_reader_no_series))
                JumpComicSeriesUseCase.Outcome.AtFirst ->
                    _events.tryEmit(UiEvent.Toast(ceui.lisa.R.string.comic_reader_series_first))
                JumpComicSeriesUseCase.Outcome.AtLast ->
                    _events.tryEmit(UiEvent.Toast(ceui.lisa.R.string.comic_reader_series_last))
                is JumpComicSeriesUseCase.Outcome.Found ->
                    _events.tryEmit(UiEvent.NavigateToReader(outcome.illustId))
            }
        }
    }

    fun urlForPage(page: ComicPage): String =
        ComicPageUrlResolver.resolve(page, ComicReaderSettings.loadOriginal)
}
