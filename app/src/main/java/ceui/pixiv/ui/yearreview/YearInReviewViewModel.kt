package ceui.pixiv.ui.yearreview

import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asFlow
import androidx.lifecycle.viewModelScope
import ceui.lisa.R
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.utils.GlideUtil
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.API
import ceui.pixiv.api.model.Illust
import ceui.pixiv.auth.AuthSessionManager
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.PixshaftApi
import ceui.pixiv.shaftapi.YearInReviewReport
import ceui.pixiv.ui.common.IllustMuteStore
import ceui.pixiv.ui.common.MutedUserStore
import ceui.pixiv.ui.common.NovelMuteStore
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Calendar
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal sealed interface YearInReviewState {
    data object Loading : YearInReviewState
    data object SignedOut : YearInReviewState
    data class Failed(@param:StringRes val message: Int) : YearInReviewState
    data class Ready(
        val report: YearInReviewReport,
        val pages: List<YearInReviewPage>,
        val localStats: YearInReviewLocalStats = YearInReviewLocalStats(),
        val retryAfterMs: Long = 5_000L,
    ) : YearInReviewState
}

internal data class YearInReviewViewerProfile(
    val name: String?,
    val avatarUrl: String?,
)

internal data class YearInReviewMediaMap(
    val illustCovers: Map<Long, String> = emptyMap(),
    val novelCovers: Map<Long, String> = emptyMap(),
    val userAvatars: Map<Long, String> = emptyMap(),
    val illustTitles: Map<Long, String> = emptyMap(),
    val novelTitles: Map<Long, String> = emptyMap(),
) {
    fun coverFor(type: String?, id: Long): String? = when (type) {
        "illust", "manga" -> illustCovers[id]
        "novel" -> novelCovers[id]
        "user" -> userAvatars[id]
        else -> null
    }

    fun titleFor(type: String?, id: Long): String? = when (type) {
        "illust", "manga" -> illustTitles[id]
        "novel" -> novelTitles[id]
        else -> null
    }
}

@HiltViewModel
internal class YearInReviewViewModel @Inject constructor(
    private val api: PixshaftApi,
    private val appApiProvider: Provider<API>,
    private val auth: AuthSessionManager,
    private val session: SessionManager,
    private val objectPool: ObjectPool,
    private val settingsProvider: SettingsProvider,
    private val localCollector: YearInReviewLocalStatsCollector,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val reload = MutableStateFlow(0)
    private val selectedYear = MutableStateFlow<Int?>(null)
    private val mutableState = MutableStateFlow<YearInReviewState>(
        if (currentUid() > 0) YearInReviewState.Loading else YearInReviewState.SignedOut,
    )
    val state = mutableState.asStateFlow()

    private val mutableMedia = MutableStateFlow(YearInReviewMediaMap())
    val media = mutableMedia.asStateFlow()

    private val mutableProfile = MutableStateFlow(readViewerProfile())
    val profile = mutableProfile.asStateFlow()

    val savedPageIndex: Int
        get() = savedStateHandle[KEY_PAGE_INDEX] ?: 0

    private var prefetchJob: Job? = null

    init {
        viewModelScope.launch {
            val account = session.loggedInAccount.asFlow()
                .map { currentUid() }
                .onStart { emit(currentUid()) }
                .distinctUntilChanged()
            combine(account, selectedYear, reload) { uid, year, _ -> uid to year }.collectLatest { (uid, year) ->
                mutableProfile.value = readViewerProfile()
                prefetchJob?.cancel()
                mutableMedia.value = YearInReviewMediaMap()
                if (uid <= 0) {
                    mutableState.value = YearInReviewState.SignedOut
                } else {
                    mutableState.value = YearInReviewState.Loading
                    val result = request(uid, year)
                    if (currentUid() == uid) {
                        mutableState.value = result
                        if (result is YearInReviewState.Ready) {
                            launchMediaPrefetch(uid, result.report, result.localStats)
                            var currentReady: YearInReviewState.Ready = result
                            var pollAttempt = 0
                            while (
                                currentUid() == uid &&
                                pollAttempt < MAX_PENDING_POLLS &&
                                currentReady.report.sources?.actions?.status == "pending"
                            ) {
                                pollAttempt++
                                delay(currentReady.retryAfterMs)
                                val refreshed = request(
                                    uid = uid,
                                    requestedYear = currentReady.report.year,
                                    existingLocalStats = currentReady.localStats,
                                )
                                if (currentUid() != uid) break
                                if (refreshed !is YearInReviewState.Ready) break
                                val previousReady = currentReady
                                currentReady = refreshed
                                if (shouldEmitPendingRefresh(previousReady, refreshed)) {
                                    savedStateHandle[KEY_PAGE_INDEX] = remapPageIndex(
                                        previousPages = previousReady.pages,
                                        refreshedPages = refreshed.pages,
                                        savedIndex = savedPageIndex,
                                    )
                                    mutableState.value = refreshed
                                    launchMediaPrefetch(uid, refreshed.report, refreshed.localStats)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun setCurrentPage(index: Int) {
        savedStateHandle[KEY_PAGE_INDEX] = index.coerceAtLeast(0)
    }

    fun selectYear(year: Int) {
        val current = selectedYear.value
        if (current == year) return
        savedStateHandle[KEY_PAGE_INDEX] = 0
        selectedYear.value = year
    }

    private fun currentUid(): Long = if (session.isLoggedIn) session.loggedInUid else 0L

    private fun readViewerProfile(): YearInReviewViewerProfile {
        val user = session.loggedInUser ?: return YearInReviewViewerProfile(null, null)
        val rawAvatar = user.profile_image_urls?.findMaxSizeUrl()
            ?.takeIf { it.isNotBlank() && it != GlideUtil.DEFAULT_HEAD_IMAGE }
        return YearInReviewViewerProfile(
            name = user.name?.takeIf { it.isNotBlank() } ?: user.account?.takeIf { it.isNotBlank() },
            avatarUrl = rawAvatar,
        )
    }

    fun retry() {
        reload.update { it + 1 }
    }

    private suspend fun request(
        uid: Long,
        requestedYear: Int?,
        existingLocalStats: YearInReviewLocalStats? = null,
    ): YearInReviewState = try {
        val hideR18 = settingsProvider.current()?.isR18FilterTempEnable == true
        val nowYear = currentShanghaiYear().coerceAtLeast(FIRST_SUPPORTED_YEAR)
        val availableYears = (FIRST_SUPPORTED_YEAR..nowYear).toList().reversed()
        val initialYear = (requestedYear ?: nowYear).coerceAtLeast(FIRST_SUPPORTED_YEAR)
        val (initStart, initEnd) = shanghaiYearRange(initialYear)
        val initAsOf = minOf(System.currentTimeMillis(), initEnd)

        coroutineScope {
            val cloudDeferred = async { api.yearInReview(auth.forAccount(uid), requestedYear) }
            val localDeferred = if (existingLocalStats != null) {
                null
            } else {
                async {
                    collectLocalSafely(uid, initialYear, initStart, initAsOf, hideR18)
                }
            }

            val response = cloudDeferred.await()
            response.errorBody()?.close()
            val report = response.body()
            val retryAfterSeconds = response.headers()["Retry-After"]?.trim()?.toLongOrNull()
            val retryAfterMs = ((retryAfterSeconds ?: (DEFAULT_PENDING_POLL_MS / 1000L)) * 1000L)
                .coerceIn(MIN_PENDING_POLL_MS, MAX_PENDING_POLL_MS)
            when {
                report != null && report.version == 1 && report.year >= FIRST_SUPPORTED_YEAR && report.period != null -> {
                    val reportPeriod = report.period
                    val localStats = when {
                        existingLocalStats != null -> existingLocalStats
                        report.year == initialYear -> localDeferred?.await() ?: YearInReviewLocalStats()
                        else -> {
                            localDeferred?.cancel()
                            val (exactStart, exactEnd) = shanghaiYearRange(report.year)
                            val startAt = reportPeriod.startAt.takeIf { it > 0L } ?: exactStart
                            val asOf = reportPeriod.asOf.takeIf { it > 0L } ?: minOf(System.currentTimeMillis(), exactEnd)
                            collectLocalSafely(uid, report.year, startAt, asOf, hideR18)
                        }
                    }
                    val pages = buildYearInReviewDeck(
                        report = report,
                        localStats = localStats,
                        hideR18 = hideR18,
                        availableYears = availableYears,
                        includeArtlists = ceui.pixiv.ui.artlist.ArtlistNavigation.isAvailable(),
                    )
                    YearInReviewState.Ready(
                        report = report,
                        pages = pages,
                        localStats = localStats,
                        retryAfterMs = retryAfterMs,
                    )
                }
                response.code() == 401 -> {
                    localDeferred?.cancel()
                    YearInReviewState.Failed(R.string.year_review_auth_error)
                }
                response.code() == 429 || response.code() == 503 -> {
                    localDeferred?.cancel()
                    YearInReviewState.Failed(R.string.year_review_try_later)
                }
                else -> {
                    localDeferred?.cancel()
                    YearInReviewState.Failed(R.string.year_review_error)
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        YearInReviewState.Failed(R.string.year_review_error)
    }

    private suspend fun collectLocalSafely(
        uid: Long,
        year: Int,
        startAt: Long,
        asOf: Long,
        hideR18: Boolean,
    ): YearInReviewLocalStats = try {
        localCollector.collect(uid, year, startAt, asOf, hideR18)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        YearInReviewLocalStats()
    }

    /**
     * 后台静默补全作品封面、标题与画师头像，绝不阻塞页面进入；
     * 优先命中内存 [ObjectPool]，未命中时以低并发（3 路）请求 Pixiv API，严格遵守屏蔽与 R-18 规则。
     */
    private fun launchMediaPrefetch(
        uid: Long,
        report: YearInReviewReport,
        localStats: YearInReviewLocalStats,
    ) {
        prefetchJob?.cancel()
        prefetchJob = null
        val targets = collectPrefetchTargets(report, localStats)
        if (targets.illustIds.isEmpty() && targets.novelIds.isEmpty() && targets.userIds.isEmpty()) return

        // 先用内存对象池即时填一轮，避免闪烁
        val initialIllusts = LinkedHashMap<Long, String>()
        val initialIllustTitles = LinkedHashMap<Long, String>()
        targets.illustIds.forEach { id ->
            val cached = objectPool.current<Illust>(id)
            safeIllustCover(cached)?.let { initialIllusts[id] = it }
            safeIllustTitle(cached)?.let { initialIllustTitles[id] = it }
        }
        val initialNovels = LinkedHashMap<Long, String>()
        val initialNovelTitles = LinkedHashMap<Long, String>()
        targets.novelIds.forEach { id ->
            val cached = objectPool.current<Novel>(id)
            safeNovelCover(cached)?.let { initialNovels[id] = it }
            safeNovelTitle(cached)?.let { initialNovelTitles[id] = it }
        }
        val initialUsers = LinkedHashMap<Long, String>()
        targets.userIds.forEach { id ->
            safeUserAvatar(objectPool.current<User>(id))?.let { initialUsers[id] = it }
        }
        if (initialIllusts.isNotEmpty() || initialNovels.isNotEmpty() || initialUsers.isNotEmpty() ||
            initialIllustTitles.isNotEmpty() || initialNovelTitles.isNotEmpty()
        ) {
            mutableMedia.update { current ->
                current.copy(
                    illustCovers = current.illustCovers + initialIllusts,
                    novelCovers = current.novelCovers + initialNovels,
                    userAvatars = current.userAvatars + initialUsers,
                    illustTitles = current.illustTitles + initialIllustTitles,
                    novelTitles = current.novelTitles + initialNovelTitles,
                )
            }
        }

        val missingIllusts = targets.illustIds.filterNot { id ->
            val cached = objectPool.current<Illust>(id)
            cached != null && (cached.image_urls != null || cached.visible == false || cached.is_muted == true)
        }
        val missingNovels = targets.novelIds.filterNot { id ->
            val cached = objectPool.current<Novel>(id)
            cached != null && (cached.resolvedCoverUrl() != null || cached.visible == false || cached.is_muted == true)
        }
        val missingUsers = targets.userIds.filterNot { id ->
            val cached = objectPool.current<User>(id)
            cached != null && cached.profile_image_urls != null
        }
        if (missingIllusts.isEmpty() && missingNovels.isEmpty() && missingUsers.isEmpty()) return

        prefetchJob = viewModelScope.launch {
            val semaphore = Semaphore(PREFETCH_CONCURRENCY)
            coroutineScope {
                val jobs = buildList {
                    missingIllusts.forEach { id ->
                        add(
                            async {
                                semaphore.withPermit {
                                    val illust = fetchIllustSafely(id) ?: return@withPermit
                                    objectPool.update(illust, isFullVersion = true)
                                    val url = safeIllustCover(illust)
                                    val title = safeIllustTitle(illust)
                                    if (currentUid() == uid && (url != null || title != null)) {
                                        mutableMedia.update { current ->
                                            current.copy(
                                                illustCovers = if (url != null) current.illustCovers + (id to url) else current.illustCovers,
                                                illustTitles = if (title != null) current.illustTitles + (id to title) else current.illustTitles,
                                            )
                                        }
                                    }
                                }
                            },
                        )
                    }
                    missingNovels.forEach { id ->
                        add(
                            async {
                                semaphore.withPermit {
                                    val novel = fetchNovelSafely(id) ?: return@withPermit
                                    objectPool.update(novel, isFullVersion = true)
                                    val url = safeNovelCover(novel)
                                    val title = safeNovelTitle(novel)
                                    if (currentUid() == uid && (url != null || title != null)) {
                                        mutableMedia.update { current ->
                                            current.copy(
                                                novelCovers = if (url != null) current.novelCovers + (id to url) else current.novelCovers,
                                                novelTitles = if (title != null) current.novelTitles + (id to title) else current.novelTitles,
                                            )
                                        }
                                    }
                                }
                            },
                        )
                    }
                    missingUsers.forEach { id ->
                        add(
                            async {
                                semaphore.withPermit {
                                    val user = fetchUserSafely(id) ?: return@withPermit
                                    objectPool.update(user, isFullVersion = false)
                                    val url = safeUserAvatar(user) ?: return@withPermit
                                    if (currentUid() == uid) {
                                        mutableMedia.update { current ->
                                            current.copy(userAvatars = current.userAvatars + (id to url))
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
                jobs.awaitAll()
            }
        }
    }

    private suspend fun fetchIllustSafely(id: Long): Illust? = try {
        appApiProvider.get().getIllust(id).illust
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun fetchNovelSafely(id: Long): Novel? = try {
        appApiProvider.get().getNovel(id).novel
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun fetchUserSafely(id: Long): User? = try {
        appApiProvider.get().getUserProfile(id).user
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun isIllustAllowed(illust: Illust?): Boolean {
        if (illust == null) return false
        if (illust.visible == false || illust.is_muted == true) return false
        if (IllustMuteStore.isMuted(illust.id)) return false
        val authorId = illust.user?.id ?: 0L
        if (authorId > 0L && MutedUserStore.isMuted(authorId)) return false
        val settings = settingsProvider.current()
        if (IllustNovelFilter.shouldBlurAi(illust, settings?.isDeleteAIIllust == true)) return false
        if (settings?.isR18FilterTempEnable == true && illust.isR18File()) return false
        return true
    }

    private fun safeIllustCover(illust: Illust?): String? {
        if (!isIllustAllowed(illust)) return null
        return illust?.image_urls?.let { it.large ?: it.medium ?: it.square_medium }
            ?.takeIf { it.isNotBlank() }
    }

    private fun safeIllustTitle(illust: Illust?): String? {
        if (!isIllustAllowed(illust)) return null
        return illust?.title?.takeIf { it.isNotBlank() }
    }

    private fun isNovelAllowed(novel: Novel?): Boolean {
        if (novel == null) return false
        if (novel.visible == false || novel.is_muted == true) return false
        if (NovelMuteStore.isMuted(novel.id)) return false
        val authorId = novel.user?.id ?: 0L
        if (authorId > 0L && MutedUserStore.isMuted(authorId)) return false
        val settings = settingsProvider.current()
        if (IllustNovelFilter.shouldBlurAi(novel, settings?.isDeleteAIIllust == true)) return false
        val isR18 = (novel.x_restrict ?: 0) > 0 || novel.is_x_restricted == true
        if (settings?.isR18FilterTempEnable == true && isR18) return false
        return true
    }

    private fun safeNovelCover(novel: Novel?): String? {
        if (!isNovelAllowed(novel)) return null
        return novel?.resolvedCoverUrl()?.takeIf { it.isNotBlank() }
    }

    private fun safeNovelTitle(novel: Novel?): String? {
        if (!isNovelAllowed(novel)) return null
        return novel?.title?.takeIf { it.isNotBlank() }
    }

    private fun safeUserAvatar(user: User?): String? {
        if (user == null) return null
        if (user.id > 0L && MutedUserStore.isMuted(user.id)) return null
        return user.profile_image_urls?.findMaxSizeUrl()
            ?.takeIf { it.isNotBlank() && it != GlideUtil.DEFAULT_HEAD_IMAGE }
    }

    companion object {
        private const val KEY_PAGE_INDEX = "year_review_page_index"
        private const val PREFETCH_CONCURRENCY = 3
        private const val FIRST_SUPPORTED_YEAR = 2026
        private const val MAX_PENDING_POLLS = 2
        private const val DEFAULT_PENDING_POLL_MS = 5_000L
        private const val MIN_PENDING_POLL_MS = 3_000L
        private const val MAX_PENDING_POLL_MS = 8_000L
        private val SHANGHAI_TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

        internal fun shouldEmitPendingRefresh(
            previous: YearInReviewState.Ready,
            refreshed: YearInReviewState.Ready,
        ): Boolean {
            val actionsStatus = refreshed.report.sources?.actions?.status
            val browsingChanged = refreshed.report.sources?.browsing?.status !=
                previous.report.sources?.browsing?.status
            return actionsStatus != "pending" || browsingChanged
        }

        internal fun remapPageIndex(
            previousPages: List<YearInReviewPage>,
            refreshedPages: List<YearInReviewPage>,
            savedIndex: Int,
        ): Int {
            if (refreshedPages.isEmpty()) return 0
            val clampedSaved = savedIndex.coerceIn(0, (previousPages.size - 1).coerceAtLeast(0))
            val currentPageId = previousPages.getOrNull(clampedSaved)?.id
            val mapped = currentPageId?.let { id -> refreshedPages.indexOfFirst { it.id == id } } ?: -1
            return if (mapped >= 0) mapped else savedIndex.coerceIn(0, refreshedPages.lastIndex)
        }

        internal fun currentShanghaiYear(): Int = Calendar.getInstance(SHANGHAI_TZ).get(Calendar.YEAR)

        internal fun shanghaiYearRange(year: Int): Pair<Long, Long> {
            val start = Calendar.getInstance(SHANGHAI_TZ).apply {
                clear()
                set(year, Calendar.JANUARY, 1, 0, 0, 0)
            }.timeInMillis
            val end = Calendar.getInstance(SHANGHAI_TZ).apply {
                clear()
                set(year + 1, Calendar.JANUARY, 1, 0, 0, 0)
            }.timeInMillis
            return start to end
        }
    }
}
