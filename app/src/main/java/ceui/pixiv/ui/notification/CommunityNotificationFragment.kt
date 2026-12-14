package ceui.pixiv.ui.notification

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.activities.UActivity
import ceui.lisa.utils.Common
import ceui.lisa.utils.Params
import ceui.pixiv.community.CommunityCenter
import ceui.pixiv.community.CommunityNotificationItem
import ceui.pixiv.community.CommunityUnreadSummary
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.feeds.updateItems
import ceui.pixiv.plaza.ui.PlazaPostDetailFragment
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.ui.artlist.ArtlistDetailTab
import ceui.pixiv.ui.artlist.ArtlistNavigation
import ceui.pixiv.ui.common.BottomDividerDecoration
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class CommunityNotificationFeedItem(
    val notification: CommunityNotificationItem,
    val followingActor: Boolean,
    val followBusy: Boolean = false,
) : FeedItem {
    override val feedKey: Any get() = notification.id
}

internal data class PendingCommunityAutoRead(
    val token: Long,
    val viewerUid: Long,
    val category: String,
    val categoryUnreadCount: Int,
    val unreadIds: List<String>,
    val idToCategory: Map<String, String>,
    val partial: Boolean,
)

@HiltViewModel
internal class CommunityNotificationViewModel @Inject constructor(
    private val saved: SavedStateHandle,
    val center: CommunityCenter,
) : ViewModel() {

    var category: String
        get() = saved["category"] ?: CommunityUnreadSummary.CATEGORY_ALL
        private set(value) {
            saved["category"] = value
        }

    private val _partial = MutableStateFlow(false)
    val partial: StateFlow<Boolean> = _partial.asStateFlow()

    private val _busyFollowUids = MutableStateFlow<Set<Long>>(emptySet())
    val busyFollowUids: StateFlow<Set<Long>> = _busyFollowUids.asStateFlow()

    private val _pendingAutoRead = MutableStateFlow<PendingCommunityAutoRead?>(null)
    val pendingAutoRead: StateFlow<PendingCommunityAutoRead?> = _pendingAutoRead.asStateFlow()

    private val ackedIds: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val autoReadSeq = AtomicLong(0L)

    val source: FeedSource<String> = object : FeedSource<String> {
        override suspend fun load(cursor: String?): FeedPage<String> {
            val activeCat = category
            val viewerUid = center.currentViewerUid()
            val page = center.loadNotifications(category = activeCat, cursor = cursor, limit = 20)
            if (category != activeCat) throw CancellationException("category_changed")
            _partial.value = page.partial
            if (cursor == null) {
                val unreadIds = mutableListOf<String>()
                val idToCategory = linkedMapOf<String, String>()
                for (item in page.items) {
                    if (!item.read) {
                        for (id in item.effectiveGroupedIds) {
                            unreadIds.add(id)
                            if (item.category.isNotBlank()) {
                                idToCategory[id] = item.category
                            }
                        }
                    }
                }
                val categoryUnread = page.toUnreadSummary().countFor(activeCat)
                _pendingAutoRead.value = if (unreadIds.isNotEmpty() || categoryUnread > 0) {
                    PendingCommunityAutoRead(
                        token = autoReadSeq.incrementAndGet(),
                        viewerUid = viewerUid,
                        category = activeCat,
                        categoryUnreadCount = categoryUnread,
                        unreadIds = unreadIds,
                        idToCategory = idToCategory,
                        partial = page.partial,
                    )
                } else {
                    null
                }
            }
            val cachedFollows = center.followStates.value
            val items = page.items.map { item ->
                val following = cachedFollows[item.actorUid] ?: item.actorFollowing
                val alreadyAcked = !item.read &&
                    item.effectiveGroupedIds.let { it.isNotEmpty() && it.all(ackedIds::contains) }
                CommunityNotificationFeedItem(
                    notification = if (alreadyAcked) item.copy(read = true) else item,
                    followingActor = following,
                    followBusy = item.actorUid in _busyFollowUids.value,
                )
            }
            return FeedPage(items = items, nextCursor = page.nextCursor)
        }
    }

    fun selectCategory(next: String): Boolean {
        if (category == next) return false
        category = next
        _pendingAutoRead.value = null
        return true
    }

    /**
     * Clears the viewed category's unread badge as soon as the first page has loaded while the
     * `互动` tab is actively resumed, while preserving per-row unread highlights for the current
     * visit so the user can still see which items are new.
     */
    fun acknowledgeLoadedPage(pending: PendingCommunityAutoRead) {
        if (!_pendingAutoRead.compareAndSet(pending, null)) return
        if (pending.viewerUid <= 0L || center.currentViewerUid() != pending.viewerUid) return
        val unackedIds = pending.unreadIds.filter { it !in ackedIds }
        val allCategoryUnreadsOnPage = pending.unreadIds.isNotEmpty() &&
            pending.unreadIds.size >= pending.categoryUnreadCount &&
            pending.unreadIds.size <= MAX_MARK_READ_IDS

        when {
            allCategoryUnreadsOnPage || pending.partial -> {
                if (unackedIds.isEmpty()) return
                val unackedCounts = linkedMapOf<String, Int>()
                for (id in unackedIds) {
                    val cat = pending.idToCategory[id]
                    if (!cat.isNullOrBlank()) {
                        unackedCounts[cat] = (unackedCounts[cat] ?: 0) + 1
                    }
                }
                ackedIds.addAll(unackedIds)
                val deferred = center.markNotificationsReadDurable(
                    ids = unackedIds,
                    optimisticCountsByCategory = unackedCounts,
                )
                releaseTrackedIdsOnFailure(deferred, unackedIds)
            }
            pending.categoryUnreadCount > 0 -> {
                ackedIds.addAll(unackedIds)
                val deferred = center.markNotificationsReadDurable(
                    category = pending.category,
                )
                releaseTrackedIdsOnFailure(deferred, unackedIds)
            }
        }
    }

    fun markItemRead(item: CommunityNotificationItem) {
        if (item.read) return
        val ids = item.effectiveGroupedIds.filter { it !in ackedIds }
        if (ids.isEmpty()) return
        ackedIds.addAll(ids)
        val counts = if (item.category.isNotBlank()) mapOf(item.category to ids.size) else null
        val deferred = center.markNotificationsReadDurable(
            ids = ids,
            optimisticCountsByCategory = counts,
        )
        releaseTrackedIdsOnFailure(deferred, ids)
    }

    fun markAllRead(onDone: (Boolean) -> Unit) {
        _pendingAutoRead.value = null
        val deferred = center.markNotificationsReadDurable(
            category = CommunityUnreadSummary.CATEGORY_ALL,
        )
        viewModelScope.launch {
            val ok = try {
                deferred.await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            onDone(ok)
        }
    }

    private fun releaseTrackedIdsOnFailure(deferred: Deferred<Boolean>, ids: List<String>) {
        if (ids.isEmpty()) return
        deferred.invokeOnCompletion { cause ->
            val succeeded = cause == null &&
                !deferred.isCancelled &&
                runCatching { deferred.getCompleted() }.getOrDefault(false)
            if (!succeeded) {
                ackedIds.removeAll(ids.toSet())
            }
        }
    }

    companion object {
        private const val MAX_MARK_READ_IDS = 200
    }

    fun toggleFollowActor(targetUid: Long, currentlyFollowing: Boolean, onError: () -> Unit) {
        if (targetUid <= 0L || targetUid in _busyFollowUids.value) return
        _busyFollowUids.update { it + targetUid }
        viewModelScope.launch {
            try {
                center.setCommunityFollow(targetUid, !currentlyFollowing)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onError()
            } finally {
                _busyFollowUids.update { it - targetUid }
            }
        }
    }
}

/**
 * Shaft community interaction inbox (`互动` tab inside [NotificationPagerFragment]).
 * Displays plaza replies/likes/sticker reactions, artlist saves, and community follows on `:feeds`.
 */
@AndroidEntryPoint
class CommunityNotificationFragment : FeedFragment(R.layout.fragment_community_notifications) {

    @Inject lateinit var settingsProvider: SettingsProvider

    private val vm: CommunityNotificationViewModel by viewModels()

    override val feedViewModel by feedViewModels<String> { vm.source }

    private val glide: RequestManager by lazy { Glide.with(this) }

    private val categories = listOf(
        CommunityUnreadSummary.CATEGORY_ALL to R.string.community_notif_filter_all,
        CommunityUnreadSummary.CATEGORY_REPLY to R.string.community_notif_filter_reply,
        CommunityUnreadSummary.CATEGORY_LIKE to R.string.community_notif_filter_like,
        CommunityUnreadSummary.CATEGORY_ARTLIST to R.string.community_notif_filter_artlist,
        CommunityUnreadSummary.CATEGORY_FOLLOW to R.string.community_notif_filter_follow,
    )

    override val emptyStateText: CharSequence
        get() = when (vm.category) {
            CommunityUnreadSummary.CATEGORY_REPLY -> getString(R.string.community_notif_empty_reply)
            CommunityUnreadSummary.CATEGORY_LIKE -> getString(R.string.community_notif_empty_like)
            CommunityUnreadSummary.CATEGORY_ARTLIST -> getString(R.string.community_notif_empty_artlist)
            CommunityUnreadSummary.CATEGORY_FOLLOW -> getString(R.string.community_notif_empty_follow)
            else -> getString(R.string.community_notif_empty_all)
        }

    override val emptyStateAction: Pair<CharSequence, () -> Unit>
        get() = if (vm.category == CommunityUnreadSummary.CATEGORY_ARTLIST) {
            getString(R.string.community_notif_empty_action_artlists) to {
                startActivity(
                    Intent(requireContext(), TemplateActivity::class.java)
                        .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.ARTLISTS.key),
                )
            }
        } else {
            getString(R.string.community_notif_empty_action_plaza) to {
                startActivity(
                    Intent(requireContext(), TemplateActivity::class.java)
                        .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.PLAZA.key),
                )
            }
        }

    override fun onCreateLayoutManager(): RecyclerView.LayoutManager =
        LinearLayoutManager(requireContext())

    override fun onCreateSkeletonView(layoutManager: RecyclerView.LayoutManager): FeedSkeletonView =
        CommunityNotificationSkeletonView(requireContext())

    override fun onListReady(listView: RecyclerView) {
        val ctx = requireContext()
        listView.addItemDecoration(BottomDividerDecoration(ctx, R.drawable.hairline_divider))
        listView.itemAnimator = null
        listView.clipToPadding = false
        listView.setPadding(0, 0, 0, ctx.dp(32))
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> = listOf(
        feedRenderer<CommunityNotificationFeedItem, CommunityNotificationRowBinding>(
            inflate = { _, parent, _ -> CommunityNotificationRowBinding(CommunityNotificationRowView(parent.context)) },
            recycle = { it.binding.root.clear(glide) },
            changePayload = { _, _ -> Unit },
        ) { cell ->
            val item = cell.item
            val notif = item.notification
            val blurR18 = settingsProvider.current()?.isR18FilterTempEnable != false
            cell.binding.root.bind(
                item = notif,
                isFollowingActor = item.followingActor,
                followBusy = item.followBusy,
                blurR18 = blurR18,
                glide = glide,
                onRowClick = { openNotification(notif) },
                onAvatarClick = {
                    markRowReadLocallyAndSync(notif)
                    openUserProfile(notif.actorUid)
                },
                onFollowClick = {
                    markRowReadLocallyAndSync(notif)
                    vm.toggleFollowActor(notif.actorUid, item.followingActor) {
                        if (isAdded) Common.showToast(getString(R.string.community_follow_failed))
                    }
                },
            )
        },
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        styleStateViews()

        val root = view.findViewById<FrameLayout>(R.id.community_notif_root)
        val column = view.findViewById<View>(R.id.community_notif_column)
        root.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val target = minOf(r - l, ctx.dp(720))
            if (column.layoutParams.width != target) {
                column.layoutParams = FrameLayout.LayoutParams(target, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER_HORIZONTAL)
            }
        }

        val partialBanner = view.findViewById<TextView>(R.id.community_notif_partial_banner).apply {
            val palette = V3Palette.from(ctx)
            typeface = ctx.v3Font(500)
            background = shape(ctx.dpF(14f), palette.alpha08, palette.alpha15, ctx.hairlinePx())
        }

        renderCategoryChips(view, vm.center.unread.value)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.center.unread.collect { summary ->
                        renderCategoryChips(view, summary)
                    }
                }
                launch {
                    vm.partial.collect { isPartial ->
                        partialBanner.isVisible = isPartial
                    }
                }
                launch {
                    vm.center.followStates.collect { followMap ->
                        if (followMap.isEmpty()) return@collect
                        feedViewModel.updateItems<CommunityNotificationFeedItem> { raw ->
                            if (raw.notification.type == "community_follow") {
                                val updated = followMap[raw.notification.actorUid]
                                if (updated != null && updated != raw.followingActor) {
                                    raw.copy(followingActor = updated)
                                } else {
                                    raw
                                }
                            } else {
                                raw
                            }
                        }
                    }
                }
                launch {
                    vm.busyFollowUids.collect { busy ->
                        feedViewModel.updateItems<CommunityNotificationFeedItem> { raw ->
                            if (raw.notification.type == "community_follow") {
                                val isBusy = raw.notification.actorUid in busy
                                if (isBusy != raw.followBusy) raw.copy(followBusy = isBusy) else raw
                            } else {
                                raw
                            }
                        }
                    }
                }
            }
        }

        // Only acknowledge unreads once this tab is actually resumed (BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT),
        // so opening NotificationPagerFragment directly on Pixiv/Info tabs never silently clears community unreads.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                vm.pendingAutoRead.collect { pending ->
                    if (pending != null) {
                        vm.acknowledgeLoadedPage(pending)
                    }
                }
            }
        }
    }

    fun markAllRead() {
        feedViewModel.updateItems<CommunityNotificationFeedItem> { raw ->
            if (!raw.notification.read) {
                raw.copy(notification = raw.notification.copy(read = true))
            } else {
                raw
            }
        }
        vm.markAllRead { ok ->
            if (!isAdded) return@markAllRead
            Common.showToast(
                getString(
                    if (ok) {
                        R.string.community_notif_marked_all_read
                    } else {
                        R.string.community_notif_mark_read_failed
                    },
                ),
            )
            if (!ok) feedViewModel.refresh()
        }
    }

    private fun markRowReadLocallyAndSync(item: CommunityNotificationItem) {
        if (!item.read) {
            feedViewModel.updateItems<CommunityNotificationFeedItem> { raw ->
                if (raw.notification.id == item.id) {
                    raw.copy(notification = raw.notification.copy(read = true))
                } else {
                    raw
                }
            }
            vm.markItemRead(item)
        }
    }

    private fun openNotification(item: CommunityNotificationItem) {
        markRowReadLocallyAndSync(item)
        val ctx = requireContext()
        when (item.type) {
            "plaza_reply", "plaza_comment_reply", "plaza_like", "plaza_react" -> {
                val artlistId = item.artlistId
                if (artlistId != null && artlistId > 0L) {
                    ArtlistNavigation.open(ctx, artlistId, ArtlistDetailTab.COMMENTS.key)
                    return
                }
                val postId = item.postId ?: return
                startActivity(
                    Intent(ctx, TemplateActivity::class.java).apply {
                        putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.PLAZA_POST_DETAIL.key)
                        putExtra(PlazaPostDetailFragment.EXTRA_POST_ID, postId)
                    },
                )
            }
            "artlist_comment", "artlist_comment_reply" -> {
                val artlistId = item.artlistId ?: return
                ArtlistNavigation.open(ctx, artlistId, ArtlistDetailTab.COMMENTS.key)
            }
            "artlist_save" -> {
                val artlistId = item.artlistId ?: return
                ArtlistNavigation.open(ctx, artlistId)
            }
            "community_follow" -> openUserProfile(item.actorUid)
        }
    }

    private fun openUserProfile(uid: Long) {
        if (uid <= 0L) return
        startActivity(
            Intent(requireContext(), UActivity::class.java).apply {
                putExtra(Params.USER_ID, uid)
            },
        )
    }

    private fun renderCategoryChips(root: View, unread: CommunityUnreadSummary) {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val container = root.findViewById<LinearLayout>(R.id.community_notif_filter_container) ?: return
        container.removeAllViews()

        categories.forEachIndexed { index, (catKey, labelRes) ->
            val selected = vm.category == catKey
            val count = unread.countFor(catKey)
            val baseLabel = ctx.getString(labelRes)
            val text = if (count > 0 && catKey != CommunityUnreadSummary.CATEGORY_ALL) {
                "$baseLabel · ${if (count > 99) "99+" else count}"
            } else {
                baseLabel
            }
            val insetY = ctx.dp(7)
            val pillBg = if (selected) {
                shape(ctx.dpF(999f), palette.alpha20, palette.alpha30, ctx.hairlinePx())
            } else {
                shape(ctx.dpF(999f), palette.alpha08, palette.alpha15, ctx.hairlinePx())
            }
            val chip = ctx.label(
                text,
                13f,
                if (selected) 600 else 500,
                if (selected) palette.textAccent else ctx.color(R.color.v3_text_2),
            ).apply {
                fontFeatureSettings = "tnum"
                gravity = Gravity.CENTER
                minHeight = ctx.dp(48)
                setPadding(ctx.dp(14), ctx.dp(6), ctx.dp(14), ctx.dp(6))
                background = ZeroPaddingInsetDrawable(pillBg, 0, insetY, 0, insetY)
                isClickable = true
                isFocusable = true
                pressScale()
                setOnClickListener {
                    if (!vm.selectCategory(catKey)) return@setOnClickListener
                    renderCategoryChips(root, vm.center.unread.value)
                    feedBinding.feedListView.scrollToPosition(0)
                    feedViewModel.invalidateScope(reload = true)
                }
            }
            container.addView(
                chip,
                LinearLayout.LayoutParams(-2, -2).apply {
                    if (index > 0) marginStart = ctx.dp(8)
                },
            )
        }
    }

    private fun styleStateViews() {
        val ctx = requireContext()
        val p = V3Palette.from(ctx)
        feedBinding.feedStateText.apply {
            typeface = ctx.v3Font(400)
            textSize = 14f
            setTextColor(ctx.color(R.color.v3_text_2))
            lineHeightRatio(1.6f)
        }
        feedBinding.feedStateAction.apply {
            typeface = ctx.v3Font(600)
            textSize = 14f
            setTextColor(p.onPrimary)
            background = ctx.ripple(p.pillPrimary(999f), shape(999f, Color.WHITE))
            minHeight = ctx.dp(48)
            setPadding(ctx.dp(20), ctx.dp(10), ctx.dp(20), ctx.dp(10))
            pressScale()
        }
    }
}
