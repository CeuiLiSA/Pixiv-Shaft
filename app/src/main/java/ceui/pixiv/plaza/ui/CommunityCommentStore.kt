package ceui.pixiv.plaza.ui

import ceui.lisa.R
import ceui.pixiv.plaza.CreateComment
import ceui.pixiv.plaza.PlazaApi
import ceui.pixiv.plaza.PlazaFailure
import ceui.pixiv.plaza.PlazaMessage
import ceui.pixiv.plaza.PlazaPost
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.canLoadNextPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

internal data class CommentThreadExpansion(
    val replies: List<PlazaPost> = emptyList(),
    val nextAfter: Long? = null,
    val fetchedWatermarkId: Long? = null,
    val loading: Boolean = false,
    val loadedAll: Boolean = false,
    val error: PlazaMessage? = null,
)

internal data class CommentReplyTarget(
    val commentId: Long,
    val displayName: String,
    val preview: String,
)

internal data class CommentListState(
    val items: List<PlazaPost> = emptyList(),
    val expansions: Map<Long, CommentThreadExpansion> = emptyMap(),
    val totalCount: Int = 0,
    val rootCount: Int = 0,
    val loadedOnce: Boolean = false,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val nextBefore: Long? = null,
    val error: PlazaMessage? = null,
    val busyIds: Set<Long> = emptySet(),
    val sending: Boolean = false,
    val replyTarget: CommentReplyTarget? = null,
    val lastSentId: Long? = null,
)

/**
 * Pure merge of server-provided preview replies and on-demand expanded replies for one root comment.
 * Replies stay chronologically ascending and deduplicated by id.
 */
internal fun mergedThreadReplies(
    root: PlazaPost,
    expansion: CommentThreadExpansion?,
): List<PlazaPost> {
    val preview = root.safeRepliesPreview
    val extra = expansion?.replies.orEmpty()
    if (preview.isEmpty() && extra.isEmpty()) return emptyList()
    val byId = LinkedHashMap<Long, PlazaPost>(preview.size + extra.size)
    for (item in preview) byId[item.id] = item
    for (item in extra) byId[item.id] = item
    return byId.values.sortedBy { it.id }
}

internal fun remainingThreadRepliesCount(
    root: PlazaPost,
    mergedCount: Int,
    expansion: CommentThreadExpansion?,
): Int {
    if (expansion?.loadedAll == true && expansion.nextAfter == null) return 0
    val delta = (root.replyCount - mergedCount).coerceAtLeast(0)
    return if (delta > 0) delta else if (expansion?.nextAfter != null) 1 else 0
}

/**
 * Shared state store for unified comments targeting either a Plaza post ("post")
 * or an Artlist ("artlist"). Lives inside a ViewModel's scope.
 */
internal class CommunityCommentStore(
    private val scope: CoroutineScope,
    private val targetType: String,
    private val targetId: Long,
    private val api: PlazaApi = PlazaRepository.api,
    private val currentUid: () -> Long = { SessionManager.loggedInUid },
    private val currentName: () -> String = { SessionManager.loggedInUser?.name.orEmpty() },
    private val currentAvatarUrl: () -> String? = { SessionManager.loggedInUser?.profile_image_urls?.medium },
) {
    private val mutable = MutableStateFlow(CommentListState())
    val state = mutable.asStateFlow()

    private val mutableAlert = MutableStateFlow<PlazaMessage?>(null)
    val alert = mutableAlert.asStateFlow()

    private var loadJob: Job? = null
    private var sendJob: Job? = null
    private val threadJobs = mutableMapOf<Long, Job>()
    private var activeUid: Long = currentUid()
    private var pendingRequestId: String = UUID.randomUUID().toString()
    private var lastRequestKey: String? = null

    private fun requireAccount(expected: Long) {
        if (expected <= 0L || expected != currentUid()) {
            throw PlazaFailure(PlazaMessage(R.string.plaza_account_changed))
        }
    }

    fun consumeAlert() {
        mutableAlert.value = null
    }

    fun consumeSent(): Long? {
        val id = mutable.value.lastSentId ?: return null
        mutable.update { if (it.lastSentId == id) it.copy(lastSentId = null) else it }
        return id
    }

    fun seedCount(count: Int) {
        if (count <= 0) return
        mutable.update { s ->
            if (!s.loadedOnce && s.totalCount < count) s.copy(totalCount = count) else s
        }
    }

    fun resetForAccountChange() {
        val nextUid = currentUid()
        if (nextUid == activeUid) return
        activeUid = nextUid
        loadJob?.cancel()
        sendJob?.cancel()
        threadJobs.values.forEach { it.cancel() }
        threadJobs.clear()
        pendingRequestId = UUID.randomUUID().toString()
        lastRequestKey = null
        mutable.value = CommentListState()
    }

    fun setReplyTarget(comment: PlazaPost?) {
        if (mutable.value.sending) return
        mutable.update {
            it.copy(
                replyTarget = comment?.let { c ->
                    CommentReplyTarget(
                        commentId = c.id,
                        displayName = c.displayName,
                        preview = c.text.ifBlank { c.title },
                    )
                },
            )
        }
    }

    fun ensureLoaded() {
        resetForAccountChange()
        val s = mutable.value
        if (!s.loadedOnce && !s.loading && targetId > 0L) {
            refresh()
        }
    }

    fun refresh() {
        resetForAccountChange()
        if (targetId <= 0L) return
        val account = activeUid
        if (account <= 0L) {
            mutable.update {
                it.copy(
                    loading = false,
                    loadingMore = false,
                    loadedOnce = true,
                    error = PlazaMessage(R.string.plaza_auth_error),
                )
            }
            return
        }
        loadJob?.cancel()
        threadJobs.values.forEach { it.cancel() }
        threadJobs.clear()
        mutable.update { it.copy(loading = true, loadingMore = false, error = null) }
        loadJob = scope.launch {
            try {
                requireAccount(account)
                val page = api.comments(
                    targetType = targetType,
                    targetId = targetId,
                    limit = PAGE_LIMIT,
                    previewLimit = PREVIEW_LIMIT,
                )
                requireAccount(account)
                mutable.update {
                    it.copy(
                        items = page.items,
                        expansions = emptyMap(),
                        totalCount = page.totalCount,
                        rootCount = page.rootCount,
                        nextBefore = page.nextBefore,
                        loadedOnce = true,
                        loading = false,
                        loadingMore = false,
                        error = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = plazaError(e)
                mutable.update {
                    it.copy(loading = false, loadingMore = false, error = msg)
                }
            }
        }
    }

    fun loadMore(retry: Boolean = false) {
        val s = mutable.value
        val cursor = s.nextBefore ?: return
        if (
            targetId <= 0L ||
            !canLoadNextPage(
                hasNextPage = true,
                loading = s.loading,
                loadingMore = s.loadingMore,
                hasError = s.error != null,
                retry = retry,
            )
        ) {
            return
        }
        val account = activeUid
        mutable.update { it.copy(loadingMore = true, error = null) }
        loadJob = scope.launch {
            try {
                requireAccount(account)
                val page = api.comments(
                    targetType = targetType,
                    targetId = targetId,
                    before = cursor,
                    limit = PAGE_LIMIT,
                    previewLimit = PREVIEW_LIMIT,
                )
                requireAccount(account)
                mutable.update { cur ->
                    cur.copy(
                        items = (cur.items + page.items).distinctBy { it.id },
                        totalCount = page.totalCount,
                        rootCount = page.rootCount,
                        nextBefore = page.nextBefore,
                        loadingMore = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = plazaError(e)
                mutable.update { it.copy(loadingMore = false, error = msg) }
                mutableAlert.value = msg
            }
        }
    }

    fun loadMoreReplies(rootComment: PlazaPost) {
        val rootId = rootComment.id
        val existing = mutable.value.expansions[rootId]
        if (existing?.loading == true) return
        val account = activeUid
        val afterCursor = existing?.nextAfter
            ?: existing?.fetchedWatermarkId
            ?: rootComment.safeRepliesPreview.lastOrNull()?.id
        mutable.update { cur ->
            cur.copy(
                expansions = cur.expansions + (
                    rootId to (existing ?: CommentThreadExpansion()).copy(loading = true, error = null)
                    ),
            )
        }
        threadJobs[rootId]?.cancel()
        threadJobs[rootId] = scope.launch {
            try {
                requireAccount(account)
                val page = api.comments(
                    threadId = rootId,
                    after = afterCursor,
                    limit = THREAD_PAGE_LIMIT,
                    previewLimit = 0,
                )
                requireAccount(account)
                mutable.update { cur ->
                    val prev = cur.expansions[rootId] ?: CommentThreadExpansion()
                    val combined = (prev.replies + page.items).distinctBy { it.id }.sortedBy { it.id }
                    val watermark = page.nextAfter ?: page.items.lastOrNull()?.id ?: prev.fetchedWatermarkId
                    val updatedItems = cur.items.map { item ->
                        if (item.id == rootId && page.totalCount > item.replyCount) {
                            item.copy(replyCount = page.totalCount)
                        } else item
                    }
                    cur.copy(
                        items = updatedItems,
                        expansions = cur.expansions + (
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
                    val prev = cur.expansions[rootId] ?: CommentThreadExpansion()
                    cur.copy(expansions = cur.expansions + (rootId to prev.copy(loading = false, error = msg)))
                }
                mutableAlert.value = msg
            }
        }
    }

    fun send(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty() || text.codePointCount(0, text.length) > 2000) return
        if (mutable.value.sending || targetId <= 0L) return
        val account = currentUid()
        if (account <= 0L) {
            mutableAlert.value = PlazaMessage(R.string.plaza_auth_error)
            return
        }
        val replyToId = mutable.value.replyTarget?.commentId
        val reqKey = "$account|$targetType|$targetId|$replyToId|$text"
        if (lastRequestKey != reqKey) {
            pendingRequestId = UUID.randomUUID().toString()
            lastRequestKey = reqKey
        }
        val reqId = pendingRequestId
        mutable.update { it.copy(sending = true) }
        sendJob = scope.launch {
            try {
                requireAccount(account)
                val created = api.createComment(
                    CreateComment(
                        requestId = reqId,
                        targetType = targetType,
                        targetId = targetId,
                        text = text,
                        displayName = currentName(),
                        replyTo = replyToId,
                        avatarUrl = currentAvatarUrl(),
                        policyVersion = PLAZA_POLICY_VERSION,
                    ),
                )
                requireAccount(account)
                PlazaRepository.changed()
                pendingRequestId = UUID.randomUUID().toString()
                lastRequestKey = null
                mutable.update { cur ->
                    val rootId = created.threadRootId
                    if (rootId == null) {
                        val nextItems = (listOf(created) + cur.items).distinctBy { it.id }
                        cur.copy(
                            items = nextItems,
                            totalCount = cur.totalCount + 1,
                            rootCount = cur.rootCount + 1,
                            loadedOnce = true,
                            sending = false,
                            replyTarget = null,
                            error = null,
                            lastSentId = created.id,
                        )
                    } else {
                        val updatedItems = cur.items.map { item ->
                            if (item.id == rootId) item.copy(replyCount = item.replyCount + 1) else item
                        }
                        val prevExp = cur.expansions[rootId] ?: CommentThreadExpansion()
                        val nextReplies = (prevExp.replies + created).distinctBy { it.id }.sortedBy { it.id }
                        cur.copy(
                            items = updatedItems,
                            expansions = cur.expansions + (rootId to prevExp.copy(replies = nextReplies)),
                            totalCount = cur.totalCount + 1,
                            loadedOnce = true,
                            sending = false,
                            replyTarget = null,
                            error = null,
                            lastSentId = created.id,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(sending = false) }
                mutableAlert.value = plazaError(e)
            }
        }
    }

    fun like(comment: PlazaPost) = mutateComment(comment.id) { current ->
        if (current.liked) api.unlike(comment.id)
        else api.like(comment.id, PlazaRepository.currentActorMeta())
    }

    fun react(comment: PlazaPost, emoji: String) = mutateComment(comment.id) { current ->
        val stickerId = emoji.takeIf { it.startsWith("sticker:") }?.substringAfter(':')?.toLongOrNull()
        val selected = current.reactions.any { it.emoji == emoji && it.selected }
        if (stickerId != null) {
            if (selected) api.unreactSticker(comment.id, stickerId)
            else api.reactSticker(comment.id, stickerId, PlazaRepository.currentActorMeta())
        } else {
            if (selected) api.unreact(comment.id, emoji)
            else api.react(comment.id, emoji, PlazaRepository.currentActorMeta())
        }
    }

    fun delete(comment: PlazaPost) = mutateComment(comment.id) {
        check(api.delete(comment.id).ok)
        null
    }

    private fun findComment(id: Long): PlazaPost? {
        val cur = mutable.value
        cur.items.find { it.id == id }?.let { return it }
        for (root in cur.items) {
            root.safeRepliesPreview.find { it.id == id }?.let { return it }
        }
        for (exp in cur.expansions.values) {
            exp.replies.find { it.id == id }?.let { return it }
        }
        return null
    }

    private fun mutateComment(id: Long, action: suspend (PlazaPost) -> PlazaPost?) {
        if (id in mutable.value.busyIds) return
        val account = activeUid
        mutable.update { it.copy(busyIds = it.busyIds + id) }
        scope.launch {
            try {
                PlazaRepository.mutate {
                    requireAccount(account)
                    val current = findComment(id) ?: throw PlazaFailure(PlazaMessage(R.string.plaza_not_found))
                    val updated = action(current)
                    requireAccount(account)
                    PlazaRepository.changed()
                    if (updated != null) {
                        applyUpdatedComment(updated)
                    } else {
                        applyDeletedComment(current)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableAlert.value = plazaError(e)
            } finally {
                mutable.update { it.copy(busyIds = it.busyIds - id) }
            }
        }
    }

    private fun applyUpdatedComment(updated: PlazaPost) {
        mutable.update { cur ->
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
            val nextExpansions = cur.expansions.mapValues { (_, exp) ->
                if (exp.replies.any { it.id == updated.id }) {
                    exp.copy(replies = exp.replies.map { c -> if (c.id == updated.id) updated else c })
                } else exp
            }
            cur.copy(items = nextItems, expansions = nextExpansions)
        }
    }

    private fun applyDeletedComment(deleted: PlazaPost) {
        mutable.update { cur ->
            val rootId = deleted.threadRootId
            if (rootId == null) {
                val removedTotal = 1 + deleted.replyCount.coerceAtLeast(0)
                val removedIds = buildSet {
                    add(deleted.id)
                    mergedThreadReplies(deleted, cur.expansions[deleted.id]).forEach { add(it.id) }
                }
                cur.copy(
                    items = cur.items.filterNot { it.id == deleted.id },
                    expansions = cur.expansions - deleted.id,
                    totalCount = (cur.totalCount - removedTotal).coerceAtLeast(0),
                    rootCount = (cur.rootCount - 1).coerceAtLeast(0),
                    replyTarget = cur.replyTarget?.takeUnless { it.commentId in removedIds },
                )
            } else {
                // Backend DELETE /v1/plaza/posts/:id only soft-deletes this child row; sibling replies
                // in the flattened 2-level thread remain live.
                val nextItems = cur.items.map { root ->
                    if (root.id == rootId) {
                        root.copy(
                            replyCount = (root.replyCount - 1).coerceAtLeast(0),
                            repliesPreview = root.safeRepliesPreview.filterNot { it.id == deleted.id },
                        )
                    } else root
                }
                val nextExpansions = cur.expansions.mapValues { (key, exp) ->
                    if (key == rootId) {
                        exp.copy(replies = exp.replies.filterNot { it.id == deleted.id })
                    } else exp
                }
                cur.copy(
                    items = nextItems,
                    expansions = nextExpansions,
                    totalCount = (cur.totalCount - 1).coerceAtLeast(0),
                    replyTarget = cur.replyTarget?.takeUnless { it.commentId == deleted.id },
                )
            }
        }
    }

    fun clear() {
        loadJob?.cancel()
        sendJob?.cancel()
        threadJobs.values.forEach { it.cancel() }
        threadJobs.clear()
    }

    companion object {
        private const val PAGE_LIMIT = 20
        private const val THREAD_PAGE_LIMIT = 20
        private const val PREVIEW_LIMIT = 2
    }
}
