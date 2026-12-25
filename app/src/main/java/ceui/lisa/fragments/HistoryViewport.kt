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
    private val onEmailRecovery: ((HistoryViewer) -> Unit)? = null,
    private val readSyncedLocalSeq: () -> Long? = { null },
    private val writeSyncedLocalSeq: (Long) -> Unit = {},
) {
    private data class Visible(val row: HistoryRecord, val position: Int)
    private enum class Request { Poll, Viewport, Refresh }

    private val types = historyTypes(tab)
    private val requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val reloads = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var pendingRequest: Request? = null
    private var lastRefresh: Int? = null
    private var pendingHeadGeneration: Int? = null
    private var headDirty = false
    private var dirtyVersion = 0L
    private var unavailable: HistoryUnavailableBar? = null
    private var permissionNoticeShown = false

    init {
        val initialScope = search.currentScope(history)
        if (!model.uiState.value.hasLoadedOnce) {
            writeSyncedLocalSeq(history.latestChangeSeq(initialScope.uid, types))
        } else if (search.appliedScope(tab) == initialScope && initialScope.onlineTab != tab) {
            val synced = readSyncedLocalSeq()
            if (synced != null && history.latestChangeSeq(initialScope.uid, types) > synced) {
                markHeadDirty()
            }
        }
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    requestReload()
                    enqueue(Request.Viewport)
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (recyclerView.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
                    requestReload()
                }
            }
        })
        owner.lifecycleScope.launch {
            history.localChanges.collect { change ->
                val scope = search.currentScope(history)
                if (change.uid != scope.uid || search.appliedScope(tab) != scope) return@collect
                val visit = change.visit
                if (visit != null && visit.type !in types) return@collect
                val synced = readSyncedLocalSeq()
                val missedEarlier = synced != null && (change.previousTypeSeq > synced || change.previousUidSeq > synced)
                val target = visit?.let { HistoryTarget(it.type, it.id) }
                var updatedInPlace = false
                var needsHydration = false
                if (visit != null && target != null) {
                    model.mutateItems { items ->
                        val index = items.indexOfFirst {
                            it is HistoryFeedItem && it.entity.viewerUid == change.uid && it.entity.target == target
                        }
                        if (index < 0) return@mutateItems items
                        updatedInPlace = true
                        val old = items[index] as HistoryFeedItem
                        needsHydration = old.entity.payload.isBlank()
                        val updated = old.withVisitTime(visit.time)
                        if (updated === old) items else items.toMutableList().apply { this[index] = updated }
                    }
                }
                if (updatedInPlace && !missedEarlier && !needsHydration) {
                    if (!headDirty && (synced == null || change.seq > synced)) {
                        writeSyncedLocalSeq(change.seq)
                    }
                } else if (scope.onlineTab != tab) {
                    markHeadDirty()
                }
            }
        }
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    search.scopes(history).distinctUntilChanged().drop(1).collect {
                        headDirty = false
                        dirtyVersion++
                        pendingHeadGeneration = null
                        resetNotice()
                    }
                }
                launch {
                    sync.changed.collect { viewer ->
                        if (viewer.uid != search.currentScope(history).uid) return@collect
                        markHeadDirty()
                    }
                }
                launch {
                    reloads.onStart { emit(Unit) }.collect {
                        if (headDirty && !list.canScrollVertically(-1)) {
                            reloadVisible()
                        }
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
                        reconcile(request)
                    }
                } finally {
                    resetNotice()
                }
            }
        }
    }

    fun onCommitted(state: FeedUiState) {
        if (state === model.uiState.value) {
            val headChanged = pendingHeadGeneration == state.refreshGeneration
            pendingHeadGeneration = null
            if (headChanged && !list.canScrollVertically(-1)) {
                when (val manager = list.layoutManager) {
                    is StaggeredGridLayoutManager -> {
                        manager.invalidateSpanAssignments()
                        manager.scrollToPositionWithOffset(0, 0)
                    }
                    is LinearLayoutManager -> manager.scrollToPositionWithOffset(0, 0)
                }
            }
        }
        if (!state.hasLoadedOnce) return
        val previous = lastRefresh
        lastRefresh = state.refreshGeneration
        if (previous != lastRefresh) {
            val scope = search.currentScope(history)
            if (search.appliedScope(tab) == scope && !headDirty) {
                val latest = history.latestChangeSeq(scope.uid, types)
                val synced = readSyncedLocalSeq()
                if (synced == null || latest > synced) writeSyncedLocalSeq(latest)
            }
            requestReload()
            enqueue(if (previous == null) Request.Viewport else Request.Refresh)
        }
    }

    private fun markHeadDirty() {
        headDirty = true
        dirtyVersion++
        requestReload()
    }

    private fun requestReload() {
        if (headDirty && !list.canScrollVertically(-1)) {
            reloads.tryEmit(Unit)
        }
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
        unavailable = HistoryUnavailableBar(
            parent,
            reason,
            onAction = {
                unavailable = null
                if (search.currentScope(history) == scope) {
                    when (reason) {
                        HistoryNoticeReason.Service -> enqueue(request)
                        HistoryNoticeReason.Permission -> onRestorePermission(viewer)
                    }
                }
            },
            onEmailRecovery = onEmailRecovery?.let { recover ->
                {
                    unavailable = null
                    if (search.currentScope(history) == scope) recover(viewer)
                }
            },
        ).addCallback(object : BaseTransientBottomBar.BaseCallback<HistoryUnavailableBar>() {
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
        if (scope.onlineTab == tab || search.appliedScope(tab) != scope) return
        val visible = visible()
        // As in the bookmark library, defer foreground reconciliation while reading deeper rows.
        if (list.canScrollVertically(-1)) return
        val old = state.items.filterIsInstance<HistoryFeedItem>()
        if (old.any { it.entity.viewerUid != scope.uid }) return

        val versionAtStart = dirtyVersion
        val localSeqAtStart = history.latestChangeSeq(scope.uid, types)
        val last = old.indexOfLast { it.entity.target == visible.lastOrNull()?.row?.target }
        val suffixStart = (last.coerceAtLeast(0) + OVERLAP + 1).coerceAtMost(old.size)
        val suffix = old.drop(suffixStart)
        val boundary = suffix.firstOrNull()?.entity
        val revisited = old.filter { it.visitTime > it.entity.viewedAt }.associateBy { it.entity.target }
        val limit = maxOf(OVERLAP, suffixStart) + OVERLAP + revisited.size
        val oldCursor = model.currentCursor
        val (merged, next) = withContext(Dispatchers.IO) {
            val rows = readHistoryRows(history, sync, scope, types, null, limit + 1)
            if (boundary != null && rows.size > limit && rows.last().isAheadOf(boundary)) {
                // The interval expanded beyond the bounded read. Leave the previous viewport valid.
                return@withContext null
            }
            val chunk = if (boundary == null) {
                rows.take(limit)
            } else {
                rows.takeWhile { it.isAheadOf(boundary) }
            }
            val chunkByTarget = chunk.associateBy { it.target }
            // Revisited cards display the new time and hydrated metadata but keep their prior sort keys.
            val retained = old.take(suffixStart).mapNotNull { item ->
                val target = item.entity.target
                if (target !in revisited) return@mapNotNull null
                chunkByTarget[target]?.let(item::withUpdatedRecord)
            }
            val head = (chunk.filterNot { it.target in revisited }.map(::historyFeedItem) + retained)
                .sortedWith(
                    compareByDescending<HistoryFeedItem> { it.entity.viewedAt }
                        .thenBy { it.entity.targetType }.thenByDescending { it.entity.targetId }
                )
            val updatedSuffix = suffix.map { item ->
                val target = item.entity.target
                if (target !in revisited) return@map item
                chunkByTarget[target]?.let(item::withUpdatedRecord) ?: item
            }
            val fresh = (head + updatedSuffix).distinctBy { it.entity.target }
            val cursor = if (boundary != null) {
                oldCursor
            } else if (rows.size > limit) {
                chunk.lastOrNull()?.let { HistoryFeedCursor.Local(scope, it.toCursor()) }
            } else {
                null
            }
            fresh to cursor
        } ?: return
        if (scope != search.currentScope(history) || list.canScrollVertically(-1)) return
        if (model.uiState.value !== state) {
            if (headDirty && model.uiState.value.refresh !is LoadState.Loading) requestReload()
            return
        }
        val synced = readSyncedLocalSeq()
        if (synced == null || localSeqAtStart > synced) {
            writeSyncedLocalSeq(localSeqAtStart)
        }
        if (dirtyVersion == versionAtStart) {
            headDirty = false
        } else {
            requestReload()
        }
        if (merged == state.items && next == model.currentCursor) return
        seedHistorySnapshots(merged)
        pendingHeadGeneration = if (merged.firstOrNull()?.entity?.target != old.firstOrNull()?.entity?.target) {
            state.refreshGeneration
        } else {
            null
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
            Visible(row, position)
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
