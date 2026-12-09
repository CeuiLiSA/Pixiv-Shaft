package ceui.pixiv.plaza.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.lisa.R
import ceui.pixiv.plaza.PlazaApi
import ceui.pixiv.plaza.PlazaFailure
import ceui.pixiv.plaza.PlazaMessage
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.feeds.cache.FeedFirstPageStore
import ceui.pixiv.feeds.cache.feedCacheWriteScope
import ceui.pixiv.plaza.PlazaPage
import ceui.pixiv.plaza.PlazaPost
import ceui.pixiv.plaza.PlazaPostCacheEntry
import ceui.pixiv.session.SessionManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import timber.log.Timber

internal data class TimelineState(
    val items: List<PlazaPost> = emptyList(),
    val parent: PlazaPost? = null,
    val loading: Boolean = true,
    val restoringCache: Boolean = true,
    val loadingMore: Boolean = false,
    val next: Long? = null,
    val error: PlazaMessage? = null,
    val busyIds: Set<Long> = emptySet(),
    val totalCommentCount: Int? = null,
    val threadExpansions: Map<Long, CommentThreadExpansion> = emptyMap(),
)

internal class PlazaTimelineViewModel
@JvmOverloads
constructor(
    private val saved: SavedStateHandle,
    private val api: PlazaApi = PlazaRepository.api,
    private val currentUid: () -> Long = { SessionManager.loggedInUid },
    private val firstPageCache: (Boolean, Long) -> FeedFirstPageStore<PlazaPage>? =
        PlazaRepository::firstPageCache,
    private val cacheWriteScope: CoroutineScope = feedCacheWriteScope,
) : ViewModel() {
    private fun requireAccount(expected: Long) {
        if (expected <= 0 || expected != currentUid())
            throw PlazaFailure(PlazaMessage(R.string.plaza_account_changed))
    }

    private val postObservers = mutableMapOf<Long, Job>()
    private val threadJobs = mutableMapOf<Long, Job>()
    private var refreshPendingForcePost: Boolean? = null
    private var mutation: Job? = null
    private val mutable = MutableStateFlow(TimelineState())
    val state = mutable.asStateFlow()
    private var presentedError: PlazaMessage? = null

    fun takeErrorForAlert(): PlazaMessage? {
        val error = state.value.error ?: return null
        if (error === presentedError) return null
        presentedError = error
        return error
    }

    var mine: Boolean
        get() = saved["mine"] ?: false
        private set(value) {
            saved["mine"] = value
        }

    private var postId = 0L
    private var uid = 0L
    private var request: Job? = null
    private var observedRevision = -1L
    private var loadedAt = 0L
    private var restoredFirstPage = false

    fun enter(id: Long = 0) {
        val account = currentUid()
        if (uid != account || postId != id) {
            refreshPendingForcePost = null
            request?.cancel()
            mutation?.cancel()
            threadJobs.values.forEach { it.cancel() }
            threadJobs.clear()
            clearPostObservers()
            uid = account
            postId = id
            mutable.value = TimelineState(
                parent = id.takeIf { it > 0 }?.let { PlazaRepository.cachedEntry(it, account)?.post },
                restoringCache = id == 0L,
            )
            observedRevision = -1
            restoredFirstPage = false
            observePosts()
        }
        if (
            observedRevision != PlazaRepository.revision.value ||
                System.currentTimeMillis() - loadedAt > 240_000 ||
                (postId > 0 && !PlazaRepository.hasFreshPost(postId, account)) ||
                (mutable.value.loading && request?.isActive != true)
        )
            refresh(forcePost = false)
    }

    fun selectMine(value: Boolean) {
        if (mine == value) return
        mine = value
        request?.cancel()
        restoredFirstPage = false
        mutable.value = TimelineState()
        observePosts()
        refresh()
    }

    fun refresh(forcePost: Boolean = true) {
        if (mutable.value.busyIds.isNotEmpty()) {
            refreshPendingForcePost = forcePost || refreshPendingForcePost == true
            return
        }
        request?.cancel()
        val account = uid
        val requestRevision = PlazaRepository.revision.value
        observedRevision = requestRevision
        mutable.value = mutable.value.copy(
            loading = true, loadingMore = false, error = null,
            restoringCache = postId == 0L && !restoredFirstPage,
        )
        request = viewModelScope.launch {
            var fetchingParent = false
            try {
                requireAccount(account)
                val cache = if (postId == 0L) firstPageCache(mine, account) else null
                if (!restoredFirstPage && cache != null) {
                    val snapshot = try {
                        cache.read()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "plaza: first-page cache read failed")
                        null
                    }
                    requireAccount(account)
                    restoredFirstPage = true
                    if (snapshot != null && requestRevision == PlazaRepository.revision.value && mutable.value.items.isEmpty()) {
                        val restored = try {
                            PlazaRepository.restorePage(snapshot.payload, account, snapshot.savedAtMillis)
                        } catch (e: Exception) {
                            Timber.w(e, "plaza: malformed first-page snapshot")
                            null
                        }
                        if (restored != null) {
                            mutable.value = mutable.value.copy(
                                items = restored,
                                next = snapshot.nextCursor?.toLongOrNull(),
                            )
                            observePosts()
                        }
                    }
                }
                mutable.value = mutable.value.copy(restoringCache = false)
                if (postId > 0) {
                    val parent = if (!forcePost && PlazaRepository.hasFreshPost(postId, account)) {
                        checkNotNull(PlazaRepository.cachedEntry(postId, account)?.post)
                    } else {
                        fetchingParent = true
                        val fetched = api.post(postId)
                        fetchingParent = false
                        requireAccount(account)
                        if (requestRevision != PlazaRepository.revision.value) {
                            refresh(forcePost = false)
                            return@launch
                        }
                        PlazaRepository.cache(fetched, account)
                        fetched
                    }
                    // A cold-link post is also visible before the comments request finishes.
                    mutable.value = mutable.value.copy(parent = parent)
                }
                val parentNow = mutable.value.parent
                val useUnifiedComments = postId > 0 && parentNow != null &&
                    parentNow.replyTo == null && parentNow.commentTargetType == null
                val loadedItems: List<PlazaPost>
                val nextCursor: Long?
                val totalCount: Int?
                val pageForCache: PlazaPage?
                if (useUnifiedComments) {
                    val commentPage = api.comments(
                        targetType = "post",
                        targetId = postId,
                        limit = 20,
                        previewLimit = 2,
                    )
                    loadedItems = commentPage.items
                    nextCursor = commentPage.nextBefore
                    totalCount = commentPage.totalCount
                    pageForCache = null
                } else {
                    val page =
                        api.feed(
                            author = if (mine && postId == 0L) account else null,
                            replyTo = postId.takeIf { it > 0 },
                        )
                    loadedItems = page.items
                    nextCursor = page.nextBefore
                    totalCount = null
                    pageForCache = page
                }
                requireAccount(account)
                if (requestRevision != PlazaRepository.revision.value) {
                    refresh(forcePost = false)
                    return@launch
                }
                loadedItems.forEach { PlazaRepository.cache(it, account) }
                threadJobs.values.forEach { it.cancel() }
                threadJobs.clear()
                mutable.value =
                    mutable.value.copy(
                        items = loadedItems,
                        next = nextCursor,
                        loading = false,
                        totalCommentCount = totalCount,
                        threadExpansions = emptyMap(),
                    )
                observePosts()
                loadedAt = System.currentTimeMillis()
                // Only successful network first pages are persisted; appends never replace the slot.
                if (cache != null && pageForCache != null) cacheWriteScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    PlazaRepository.persistFirstPage(cache, pageForCache)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (account == currentUid() && requestRevision != PlazaRepository.revision.value) {
                    refresh(forcePost = false)
                    return@launch
                }
                if (fetchingParent && account == currentUid() &&
                    e is retrofit2.HttpException && e.code() == 404) {
                    // Reject older list/comment responses that could otherwise revive this entry.
                    PlazaRepository.changed()
                    PlazaRepository.invalidate(postId, account)
                }
                mutable.value = mutable.value.copy(loading = false, restoringCache = false, error = plazaError(e))
            }
        }
    }

    fun more() {
        val s = mutable.value
        val cursor = s.next ?: return
        if (s.loading || s.loadingMore || s.error != null || s.busyIds.isNotEmpty()) return
        mutable.value = s.copy(loadingMore = true)
        val account = uid
        val requestRevision = PlazaRepository.revision.value
        request = viewModelScope.launch {
            try {
                requireAccount(account)
                val parentNow = mutable.value.parent
                val useUnifiedComments = postId > 0 && parentNow != null &&
                    parentNow.replyTo == null && parentNow.commentTargetType == null
                val nextItems: List<PlazaPost>
                val nextCursor: Long?
                val totalCount: Int?
                if (useUnifiedComments) {
                    val commentPage = api.comments(
                        targetType = "post",
                        targetId = postId,
                        before = cursor,
                        limit = 20,
                        previewLimit = 2,
                    )
                    nextItems = commentPage.items
                    nextCursor = commentPage.nextBefore
                    totalCount = commentPage.totalCount
                } else {
                    val page =
                        api.feed(
                            before = cursor,
                            author = if (mine && postId == 0L) uid else null,
                            replyTo = postId.takeIf { it > 0 },
                        )
                    nextItems = page.items
                    nextCursor = page.nextBefore
                    totalCount = mutable.value.totalCommentCount
                }
                requireAccount(account)
                if (requestRevision != PlazaRepository.revision.value) {
                    refresh(forcePost = false)
                    return@launch
                }
                nextItems.forEach { PlazaRepository.cache(it, account) }
                mutable.value =
                    mutable.value.copy(
                        items = (mutable.value.items + nextItems).distinctBy { it.id },
                        next = nextCursor,
                        loadingMore = false,
                        totalCommentCount = totalCount,
                    )
                observePosts()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.value = mutable.value.copy(loadingMore = false, error = plazaError(e))
            }
        }
    }

    fun loadMoreReplies(rootComment: PlazaPost) {
        val rootId = rootComment.id
        val existing = mutable.value.threadExpansions[rootId]
        if (existing?.loading == true) return
        val account = uid
        val afterCursor = existing?.nextAfter
            ?: existing?.fetchedWatermarkId
            ?: rootComment.safeRepliesPreview.lastOrNull()?.id
        mutable.update { cur ->
            cur.copy(
                threadExpansions = cur.threadExpansions + (
                    rootId to (existing ?: CommentThreadExpansion()).copy(loading = true, error = null)
                    ),
            )
        }
        threadJobs[rootId]?.cancel()
        threadJobs[rootId] = viewModelScope.launch {
            try {
                requireAccount(account)
                val page = api.comments(
                    threadId = rootId,
                    after = afterCursor,
                    limit = 20,
                    previewLimit = 0,
                )
                requireAccount(account)
                mutable.update { cur ->
                    val prev = cur.threadExpansions[rootId] ?: CommentThreadExpansion()
                    val combined = (prev.replies + page.items).distinctBy { it.id }.sortedBy { it.id }
                    val watermark = page.nextAfter ?: page.items.lastOrNull()?.id ?: prev.fetchedWatermarkId
                    val updatedItems = cur.items.map { item ->
                        if (item.id == rootId && page.totalCount > item.replyCount) {
                            item.copy(replyCount = page.totalCount)
                        } else item
                    }
                    cur.copy(
                        items = updatedItems,
                        threadExpansions = cur.threadExpansions + (
                            rootId to CommentThreadExpansion(
                                replies = combined,
                                nextAfter = page.nextAfter,
                                fetchedWatermarkId = watermark,
                                loading = false,
                                loadedAll = page.nextAfter == null,
                                error = null,
                            )
                            ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = plazaError(e)
                mutable.update { cur ->
                    val prev = cur.threadExpansions[rootId] ?: CommentThreadExpansion()
                    cur.copy(
                        error = msg,
                        threadExpansions = cur.threadExpansions + (rootId to prev.copy(loading = false, error = msg)),
                    )
                }
            }
        }
    }

    private fun findTarget(id: Long): PlazaPost? {
        val s = mutable.value
        s.items.find { it.id == id }?.let { return it }
        s.parent?.takeIf { it.id == id }?.let { return it }
        for (root in s.items) {
            root.safeRepliesPreview.find { it.id == id }?.let { return it }
        }
        for (exp in s.threadExpansions.values) {
            exp.replies.find { it.id == id }?.let { return it }
        }
        return null
    }

    fun like(post: PlazaPost) =
        mutate(post.id) {
            val current = findTarget(post.id)
                ?: throw PlazaFailure(PlazaMessage(R.string.plaza_not_found))
            if (current.liked) api.unlike(post.id) else api.like(post.id, PlazaRepository.currentActorMeta())
        }

    fun react(post: PlazaPost, emoji: String) =
        mutate(post.id) {
            val current = findTarget(post.id)
                ?: throw PlazaFailure(PlazaMessage(R.string.plaza_not_found))
            val stickerId = emoji.takeIf { it.startsWith("sticker:") }?.substringAfter(':')?.toLongOrNull()
            val selected = current.reactions.any { it.emoji == emoji && it.selected }
            if (stickerId != null) {
                if (selected) api.unreactSticker(post.id, stickerId)
                else api.reactSticker(post.id, stickerId, PlazaRepository.currentActorMeta())
            } else {
                if (selected) api.unreact(post.id, emoji)
                else api.react(post.id, emoji, PlazaRepository.currentActorMeta())
            }
        }

    fun delete(post: PlazaPost) =
        mutate(post.id) {
            check(api.delete(post.id).ok)
            null
        }

    private fun applyNestedMutation(id: Long, updated: PlazaPost?) {
        mutable.update { cur ->
            if (updated != null) {
                val nextItems = cur.items.map { root ->
                    when {
                        root.id == updated.id -> updated.copy(
                            repliesPreview = root.repliesPreview,
                            replyCount = maxOf(updated.replyCount, root.replyCount),
                        )
                        root.safeRepliesPreview.any { it.id == updated.id } -> root.copy(
                            repliesPreview = root.safeRepliesPreview.map { c -> if (c.id == updated.id) updated else c },
                        )
                        else -> root
                    }
                }
                val nextExpansions = cur.threadExpansions.mapValues { (_, exp) ->
                    if (exp.replies.any { it.id == updated.id }) {
                        exp.copy(replies = exp.replies.map { c -> if (c.id == updated.id) updated else c })
                    } else exp
                }
                cur.copy(items = nextItems, threadExpansions = nextExpansions)
            } else {
                val target = findTarget(id)
                val rootId = target?.threadRootId
                if (rootId != null) {
                    val nextItems = cur.items.map { item ->
                        if (item.id == rootId) {
                            item.copy(
                                replyCount = (item.replyCount - 1).coerceAtLeast(0),
                                repliesPreview = item.safeRepliesPreview.filterNot { it.id == id },
                            )
                        } else item
                    }
                    val nextExpansions = cur.threadExpansions.mapValues { (key, exp) ->
                        if (key == rootId) exp.copy(replies = exp.replies.filterNot { it.id == id })
                        else exp
                    }
                    cur.copy(
                        items = nextItems,
                        threadExpansions = nextExpansions,
                        totalCommentCount = cur.totalCommentCount?.let { (it - 1).coerceAtLeast(0) },
                    )
                } else {
                    val removedTotal = 1 + (target?.replyCount ?: 0).coerceAtLeast(0)
                    cur.copy(
                        threadExpansions = cur.threadExpansions - id,
                        totalCommentCount = cur.totalCommentCount?.let { (it - removedTotal).coerceAtLeast(0) },
                    )
                }
            }
        }
    }

    private fun mutate(id: Long, action: suspend () -> PlazaPost?) {
        if (mutable.value.busyIds.isNotEmpty()) return
        // A cached post is already interactive while comments/the first page refresh in the
        // background. Keep that request alive; revision checks reject any stale response.
        if (!mutable.value.loading) request?.cancel()
        mutable.value = mutable.value.copy(busyIds = setOf(id), loadingMore = false, error = null)
        val account = uid
        val route = postId
        mutation = viewModelScope.launch {
            try {
                PlazaRepository.mutate {
                    requireAccount(account)
                    val updated = action()
                    requireAccount(account)
                    PlazaRepository.changed()
                    if (updated != null) {
                        val existingRoot = mutable.value.items.find { it.id == updated.id }
                        val preserved = if (existingRoot != null && updated.repliesPreview.isNullOrEmpty() && existingRoot.safeRepliesPreview.isNotEmpty()) {
                            updated.copy(
                                repliesPreview = existingRoot.repliesPreview,
                                replyCount = maxOf(updated.replyCount, existingRoot.replyCount),
                            )
                        } else updated
                        PlazaRepository.cache(preserved, account)
                        applyNestedMutation(id, preserved)
                    } else {
                        applyNestedMutation(id, null)
                        PlazaRepository.invalidate(id, account)
                    }
                    if (updated == null && id == postId) {
                        request?.cancel()
                        refreshPendingForcePost = null
                        mutable.value = mutable.value.copy(loading = false, restoringCache = false, next = null)
                    }
                    observePosts()
                    observedRevision = PlazaRepository.revision.value
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.value = mutable.value.copy(error = plazaError(e))
            } finally {
                if (uid == account && postId == route) {
                    mutable.value = mutable.value.copy(busyIds = mutable.value.busyIds - id)
                    refreshPendingForcePost?.let { forcePost ->
                        refreshPendingForcePost = null
                        refresh(forcePost)
                    }
                }
            }
        }
    }

    private val imageRefreshAt = mutableMapOf<Long, Long>()

    /**
     * Signed media URLs outlive the screen's own refresh window when the feed simply stays open.
     * A post scrolled into view with an expired signature is re-fetched on its own, and the
     * shared entry update swaps the URLs in place; Glide keeps already-cached bytes regardless.
     * One attempt per post per window, so a device clock far ahead of the server cannot loop.
     */
    fun ensureFreshImages(post: PlazaPost) {
        val now = System.currentTimeMillis()
        if (post.images.none { it.expiresAt <= now + IMAGE_EXPIRY_MARGIN_MS }) return
        val last = imageRefreshAt[post.id]
        if (last != null && now - last < IMAGE_REFRESH_INTERVAL_MS) return
        imageRefreshAt[post.id] = now
        val requestRevision = PlazaRepository.revision.value
        val account = uid
        viewModelScope.launch {
            try {
                requireAccount(account)
                val fresh = api.post(post.id)
                requireAccount(account)
                if (requestRevision != PlazaRepository.revision.value) return@launch
                PlazaRepository.cache(fresh, account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is retrofit2.HttpException && e.code() == 404 && account == currentUid() &&
                    requestRevision == PlazaRepository.revision.value) {
                    PlazaRepository.changed()
                    PlazaRepository.invalidate(post.id, account)
                }
                // The stale tile already shows its error placeholder; a pull refresh still works.
                Timber.d(e, "plaza: media signature refresh failed for post %d", post.id)
            }
        }
    }

    /** Observe the same ObjectPool entries as other lists and detail pages, like artworks. */
    private fun observePosts() {
        val ids = (mutable.value.items.map { it.id } + listOfNotNull(postId.takeIf { it > 0 })).toSet()
        (postObservers.keys - ids).forEach { id ->
            postObservers.remove(id)?.cancel()
        }
        (ids - postObservers.keys).forEach { id ->
            val flow = ObjectPool.observe<PlazaPostCacheEntry>(id)
            // UNDISPATCHED: immediately attaches to the StateFlow before returning (matching
            // synchronous observeForever semantics for tests & immediate pool updates).
            postObservers[id] = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                flow.collect { entry ->
                    if (entry == null || entry.viewerUid != uid || uid != currentUid()) return@collect
                    val incoming = entry.post
                    mutable.value = mutable.value.copy(
                        parent = if (id == postId) incoming else mutable.value.parent,
                        items = if (id == postId && incoming == null) emptyList()
                            else mutable.value.items.mapNotNull { existing ->
                                if (existing.id != id) {
                                    existing
                                } else if (incoming == null) {
                                    null
                                } else if (incoming.repliesPreview.isNullOrEmpty() && existing.safeRepliesPreview.isNotEmpty()) {
                                    incoming.copy(
                                        repliesPreview = existing.repliesPreview,
                                        replyCount = maxOf(incoming.replyCount, existing.replyCount),
                                    )
                                } else {
                                    incoming
                                }
                            },
                    )
                }
            }
        }
    }

    private fun clearPostObservers() {
        postObservers.values.forEach { it.cancel() }
        postObservers.clear()
    }

    override fun onCleared() {
        threadJobs.values.forEach { it.cancel() }
        threadJobs.clear()
        clearPostObservers()
        super.onCleared()
    }

    private companion object {
        /** Same margin as PlazaImageSource: a URL about to expire is treated as expired. */
        const val IMAGE_EXPIRY_MARGIN_MS = 5_000L
        const val IMAGE_REFRESH_INTERVAL_MS = 30_000L
    }
}
