package ceui.lisa.fragments

import android.view.ViewGroup
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.HistoryTarget
import ceui.pixiv.db.HistoryViewer
import ceui.pixiv.db.toCursor
import ceui.pixiv.feeds.FeedCell
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.FeedViewModel
import ceui.pixiv.feeds.LoadState
import ceui.pixiv.ui.history.HistorySync
import ceui.pixiv.ui.history.HistorySyncOutcome
import com.google.android.material.snackbar.BaseTransientBottomBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Schedules cloud reconciliation for a tab's viewport and publishes the resulting Room interval. */
internal class HistoryViewport(
    private val owner: LifecycleOwner,
    private val list: RecyclerView,
    private val model: FeedViewModel<HistoryFeedCursor>,
    private val search: HistorySearchSharedViewModel,
    private val history: BrowseHistory,
    private val sync: HistorySync,
    private val tab: Int,
    private val onRestorePermission: (HistoryViewer) -> Unit,
) {
    private data class Visible(val row: HistoryRecord, val position: Int, val offset: Int)
    private data class Anchor(val target: HistoryTarget?, val offset: Int)
    private enum class Request { Poll, Viewport, Refresh }

    private val types = historyTypes(tab)
    private val requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var pendingRequest: Request? = null
    private var lastRefresh: Int? = null
    private var pendingAnchor: Anchor? = null
    private var headDirty = false
    private var unavailable: HistoryUnavailableBar? = null
    private var permissionNoticeShown = false

    init {
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) enqueue(Request.Viewport)
            }
        })
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    search.scopes(history).distinctUntilChanged().drop(1).collect { resetNotice() }
                }
                launch {
                    merge(history.localChanges, sync.changed.map { it.uid }).collect { uid ->
                        if (uid != search.currentScope(history).uid) return@collect
                        headDirty = true
                        reloadVisible()
                    }
                }
                launch {
                    while (isActive) {
                        delay(POLL_INTERVAL_MS)
                        if (canPoll()) enqueue(Request.Poll)
                    }
                }
                try {
                    requests.onStart {
                        if (pendingRequest != Request.Refresh) pendingRequest = Request.Viewport
                        emit(Unit)
                    }.collect {
                        val request = pendingRequest.also { pendingRequest = null } ?: return@collect
                        if (request == Request.Poll && !canPoll()) return@collect
                        if (headDirty && !list.canScrollVertically(-1)) reloadVisible()
                        reconcile(request)
                    }
                } finally {
                    resetNotice()
                }
            }
        }
    }

    fun onCommitted(state: FeedUiState, displayed: List<FeedItem>?) {
        pendingAnchor?.let { anchor ->
            pendingAnchor = null
            val position = if (anchor.target == null) {
                0
            } else {
                displayed.orEmpty().indexOfFirst {
                    (it as? HistoryFeedItem)?.entity?.target == anchor.target
                }
            }
            if (position >= 0) {
                when (val manager = list.layoutManager) {
                    is StaggeredGridLayoutManager -> manager.scrollToPositionWithOffset(position, anchor.offset)
                    is LinearLayoutManager -> manager.scrollToPositionWithOffset(position, anchor.offset)
                }
            }
        }
        if (!state.hasLoadedOnce) return
        val previous = lastRefresh
        lastRefresh = state.refreshGeneration
        if (previous != lastRefresh) enqueue(if (previous == null) Request.Viewport else Request.Refresh)
    }

    private fun enqueue(request: Request) {
        if ((pendingRequest ?: Request.Poll) <= request) pendingRequest = request
        requests.tryEmit(Unit)
    }

    private fun canPoll(): Boolean {
        val scope = search.currentScope(history)
        val state = model.uiState.value
        return unavailable?.isExplaining != true && scope.uid > 0L && scope.query == null && history.syncRequested() &&
            list.scrollState == RecyclerView.SCROLL_STATE_IDLE && state.hasLoadedOnce && state.refresh !is LoadState.Loading
    }

    private suspend fun reconcile(request: Request) {
        val scope = search.currentScope(history)
        val viewer = history.viewer.value
        if (scope.uid <= 0L || scope.uid != viewer.uid || scope.query != null || !history.syncRequested()) {
            resetNotice()
            return
        }
        if (!model.uiState.value.hasLoadedOnce) return
        val visible = visible()
        val loaded = model.uiState.value.items.mapNotNull { (it as? HistoryFeedItem)?.entity }
        val last = visible.lastOrNull()?.row
        val firstIndex = visible.firstOrNull()?.row?.target?.let { key -> loaded.indexOfFirst { it.target == key } } ?: 0
        val nearby = loaded.drop((firstIndex - 2).coerceAtLeast(0)).take((visible.size + 4).coerceAtMost(20))
        val outcome = sync.reconcile(
            viewer,
            types,
            last?.toCursor(),
            nearby.map { it.target },
            forceHead = request == Request.Refresh,
            poll = request == Request.Poll,
        )
        if (search.currentScope(history) != scope || !history.syncRequested()) {
            resetNotice()
            return
        }
        val reason = when (outcome) {
            HistorySyncOutcome.PermissionRequired -> HistoryNoticeReason.Permission
            HistorySyncOutcome.Retry -> HistoryNoticeReason.Service
            else -> null
        }
        if (reason == null) {
            permissionNoticeShown = false
            if (unavailable?.isExplaining != true) clearUnavailable()
            return
        }
        if (unavailable?.reason == reason) return
        clearUnavailable()
        if (reason == HistoryNoticeReason.Service && request == Request.Poll) return
        if (reason == HistoryNoticeReason.Permission && permissionNoticeShown && request != Request.Refresh) return

        val parent = list.rootView.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (reason == HistoryNoticeReason.Permission) permissionNoticeShown = true
        unavailable = HistoryUnavailableBar(parent, reason, onAction = {
            unavailable = null
            if (search.currentScope(history) == scope) {
                when (reason) {
                    HistoryNoticeReason.Service -> enqueue(request)
                    HistoryNoticeReason.Permission -> onRestorePermission(viewer)
                }
            }
        }).addCallback(object : BaseTransientBottomBar.BaseCallback<HistoryUnavailableBar>() {
            override fun onDismissed(bar: HistoryUnavailableBar, event: Int) {
                if (unavailable === bar) unavailable = null
            }
        }).also { it.show() }
    }

    private fun resetNotice() {
        permissionNoticeShown = false
        clearUnavailable()
    }

    private fun clearUnavailable() {
        unavailable?.close()
        unavailable = null
    }

    private suspend fun reloadVisible() {
        val state = model.uiState.value
        if (!state.hasLoadedOnce || state.refresh is LoadState.Loading) return
        val scope = search.currentScope(history)
        if (scope.onlineTab == tab) return
        val visible = visible()
        val top = !list.canScrollVertically(-1)
        val old = state.items.filterIsInstance<HistoryFeedItem>()
        if (old.any { it.entity.viewerUid != scope.uid }) return
        if (visible.isEmpty() && old.isNotEmpty() && !top) return

        val first = if (top) 0 else old.indexOfFirst { it.entity.target == visible.firstOrNull()?.row?.target }
        if (first < 0) return
        val last = old.indexOfLast { it.entity.target == visible.lastOrNull()?.row?.target }
        val suffixStart = (maxOf(first, last) + OVERLAP + 1).coerceAtMost(old.size)
        val prefix = old.take(first)
        val suffix = old.drop(suffixStart)
        val before = prefix.lastOrNull()?.entity?.toCursor()
        val boundary = suffix.firstOrNull()?.entity
        val limit = maxOf(OVERLAP, suffixStart - first) + OVERLAP
        val oldCursor = model.currentCursor
        val (merged, next) = withContext(Dispatchers.IO) {
            val rows = readHistoryRows(history, sync, scope, types, before, limit + 1)
            if (boundary != null && rows.size > limit && rows.last().isAheadOf(boundary)) {
                // The interval expanded beyond the bounded read. Leave the previous viewport valid.
                return@withContext null
            }
            val chunk = if (boundary == null) {
                rows.take(limit)
            } else {
                rows.takeWhile { it.isAheadOf(boundary) }
            }
            val fresh = (prefix + chunk.map(::historyFeedItem) + suffix).distinctBy { it.entity.target }
            val cursor = if (boundary != null) {
                oldCursor
            } else if (rows.size > limit) {
                chunk.lastOrNull()?.let { HistoryFeedCursor.Local(scope, it.toCursor()) }
            } else {
                null
            }
            fresh to cursor
        } ?: return
        if (scope != search.currentScope(history) || model.uiState.value !== state) return
        if (top) headDirty = false
        if (merged == state.items && next == model.currentCursor) return
        seedHistorySnapshots(merged)
        pendingAnchor = if (top) {
            Anchor(null, 0)
        } else {
            visible.firstOrNull { item -> merged.any { it.entity.target == item.row.target } }
                ?.let { Anchor(it.row.target, it.offset) }
        }
        model.adoptCursorAndMutateItems(next) { merged }
    }

    private fun visible(): List<Visible> {
        val manager = list.layoutManager ?: return emptyList()
        return (0 until list.childCount).mapNotNull { index ->
            val child = list.getChildAt(index)
            val position = list.getChildAdapterPosition(child)
            val top = manager.getDecoratedTop(child)
            val bottom = manager.getDecoratedBottom(child)
            if (position == RecyclerView.NO_POSITION || bottom <= list.paddingTop || top >= list.height - list.paddingBottom) {
                return@mapNotNull null
            }
            val holder = list.getChildViewHolder(child) as? FeedCell<*, *> ?: return@mapNotNull null
            val row = (holder.itemOrNull as? HistoryFeedItem)?.entity ?: return@mapNotNull null
            Visible(row, position, top - list.paddingTop)
        }.sortedBy { it.position }
    }

    private fun HistoryRecord.isAheadOf(other: HistoryRecord): Boolean =
        viewedAt > other.viewedAt || (
            viewedAt == other.viewedAt &&
                (targetType < other.targetType || (targetType == other.targetType && targetId > other.targetId))
            )

    private companion object {
        const val OVERLAP = 30
        const val POLL_INTERVAL_MS = 5_000L
    }
}
