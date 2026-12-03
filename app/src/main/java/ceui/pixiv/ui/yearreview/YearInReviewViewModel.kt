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
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
) {
    fun coverFor(type: String?, id: Long): String? = when (type) {
        "illust", "manga" -> illustCovers[id]
        "novel" -> novelCovers[id]
        "user" -> userAvatars[id]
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
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val reload = MutableStateFlow(0)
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
            combine(account, reload) { uid, _ -> uid }.collectLatest { uid ->
                mutableProfile.value = readViewerProfile()
                prefetchJob?.cancel()
                mutableMedia.value = YearInReviewMediaMap()
                if (uid <= 0) {
                    mutableState.value = YearInReviewState.SignedOut
                } else {
                    mutableState.value = YearInReviewState.Loading
                    val result = request(uid)
                    if (currentUid() == uid) {
                        mutableState.value = result
                        if (result is YearInReviewState.Ready) {
                            launchMediaPrefetch(uid, result.report)
                        }
                    }
                }
            }
        }
    }

    fun setCurrentPage(index: Int) {
        savedStateHandle[KEY_PAGE_INDEX] = index.coerceAtLeast(0)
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

    private suspend fun request(uid: Long): YearInReviewState = try {
        val response = api.yearInReview(auth.forAccount(uid))
        response.errorBody()?.close()
        val report = response.body()
        when {
            report != null && report.version == 1 && report.year >= 2026 && report.period != null ->
                YearInReviewState.Ready(report, buildYearInReviewDeck(report))
            response.code() == 401 -> YearInReviewState.Failed(R.string.year_review_auth_error)
            response.code() == 429 || response.code() == 503 ->
                YearInReviewState.Failed(R.string.year_review_try_later)
            else -> YearInReviewState.Failed(R.string.year_review_error)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        YearInReviewState.Failed(R.string.year_review_error)
    }

    /**
     * 后台静默补全作品封面与画师头像，绝不阻塞页面进入；
     * 优先命中内存 [ObjectPool]，未命中时以低并发（3 路）请求 Pixiv API，严格遵守屏蔽与 R-18 规则。
     */
    private fun launchMediaPrefetch(uid: Long, report: YearInReviewReport) {
        val targets = collectPrefetchTargets(report)
        if (targets.illustIds.isEmpty() && targets.novelIds.isEmpty() && targets.userIds.isEmpty()) return

        // 先用内存对象池即时填一轮，避免闪烁
        val initialIllusts = buildMap {
            targets.illustIds.forEach { id ->
                safeIllustCover(objectPool.current<Illust>(id))?.let { put(id, it) }
            }
        }
        val initialNovels = buildMap {
            targets.novelIds.forEach { id ->
                safeNovelCover(objectPool.current<Novel>(id))?.let { put(id, it) }
            }
        }
        val initialUsers = buildMap {
            targets.userIds.forEach { id ->
                safeUserAvatar(objectPool.current<User>(id))?.let { put(id, it) }
            }
        }
        if (initialIllusts.isNotEmpty() || initialNovels.isNotEmpty() || initialUsers.isNotEmpty()) {
            mutableMedia.value = YearInReviewMediaMap(initialIllusts, initialNovels, initialUsers)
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
                                    val url = safeIllustCover(illust) ?: return@withPermit
                                    if (currentUid() == uid) {
                                        mutableMedia.update { current ->
                                            current.copy(illustCovers = current.illustCovers + (id to url))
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
                                    val url = safeNovelCover(novel) ?: return@withPermit
                                    if (currentUid() == uid) {
                                        mutableMedia.update { current ->
                                            current.copy(novelCovers = current.novelCovers + (id to url))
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

    private fun safeIllustCover(illust: Illust?): String? {
        if (illust == null) return null
        if (illust.visible == false || illust.is_muted == true) return null
        if (IllustMuteStore.isMuted(illust.id)) return null
        val authorId = illust.user?.id ?: 0L
        if (authorId > 0L && MutedUserStore.isMuted(authorId)) return null
        val settings = settingsProvider.current()
        if (IllustNovelFilter.shouldBlurAi(illust, settings?.isDeleteAIIllust == true)) return null
        if (settings?.isR18FilterTempEnable == true && illust.isR18File()) return null
        return illust.image_urls?.let { it.large ?: it.medium ?: it.square_medium }
            ?.takeIf { it.isNotBlank() }
    }

    private fun safeNovelCover(novel: Novel?): String? {
        if (novel == null) return null
        if (novel.visible == false || novel.is_muted == true) return null
        if (NovelMuteStore.isMuted(novel.id)) return null
        val authorId = novel.user?.id ?: 0L
        if (authorId > 0L && MutedUserStore.isMuted(authorId)) return null
        val settings = settingsProvider.current()
        if (IllustNovelFilter.shouldBlurAi(novel, settings?.isDeleteAIIllust == true)) return null
        val isR18 = (novel.x_restrict ?: 0) > 0 || novel.is_x_restricted == true
        if (settings?.isR18FilterTempEnable == true && isR18) return null
        return novel.resolvedCoverUrl()?.takeIf { it.isNotBlank() }
    }

    private fun safeUserAvatar(user: User?): String? {
        if (user == null) return null
        if (user.id > 0L && MutedUserStore.isMuted(user.id)) return null
        return user.profile_image_urls?.findMaxSizeUrl()
            ?.takeIf { it.isNotBlank() && it != GlideUtil.DEFAULT_HEAD_IMAGE }
    }

    private companion object {
        const val KEY_PAGE_INDEX = "year_review_page_index"
        const val PREFETCH_CONCURRENCY = 3
    }
}
