package ceui.pixiv.ui.user

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.utils.Common
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.community.CommunityCenter
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.feeds.updateItems
import ceui.pixiv.plaza.PlazaApi
import ceui.pixiv.plaza.PlazaPost
import ceui.pixiv.plaza.PlazaPostCacheEntry
import ceui.pixiv.plaza.ui.PlazaImageViewer
import ceui.pixiv.plaza.ui.PlazaPostItem
import ceui.pixiv.plaza.ui.PlazaRepository
import ceui.pixiv.plaza.ui.PlazaSkeletonView
import ceui.pixiv.plaza.ui.PostView
import ceui.pixiv.plaza.ui.PostViewBinding
import ceui.pixiv.plaza.ui.openComposer
import ceui.pixiv.plaza.ui.openPlazaTopic
import ceui.pixiv.plaza.ui.plazaError
import ceui.pixiv.plaza.ui.showPlazaError
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.artlist.Artlist
import ceui.pixiv.ui.artlist.ArtlistCardItem
import ceui.pixiv.ui.artlist.ArtlistCardView
import ceui.pixiv.ui.artlist.ArtlistNavigation
import ceui.pixiv.ui.artlist.ArtlistRepository
import ceui.pixiv.ui.artlist.ArtlistSkeleton
import ceui.pixiv.ui.artlist.ArtlistViewBinding
import com.bumptech.glide.Glide
import ceui.pixiv.ui.common.BottomDividerDecoration
import ceui.pixiv.ui.common.IllustMuteStore
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.cardSurface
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
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val ARG_TARGET_UID = "community_tab_target_uid"

internal data class UserCommunityBannerItem(
    val targetUid: Long,
    val isSelf: Boolean,
    val isArtlistTab: Boolean,
    val following: Boolean,
    val busy: Boolean,
) : FeedItem {
    override val feedKey: Any get() = "user_community_banner:$isArtlistTab:$targetUid"
}

internal class UserCommunityBannerBinding(
    private val view: UserCommunityBannerView,
) : ViewBinding {
    override fun getRoot(): UserCommunityBannerView = view
}

internal class UserCommunityBannerView(context: Context) : FrameLayout(context) {
    private val palette = V3Palette.from(context)
    private val card = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = context.cardSurface()
        setPadding(context.dp(16), context.dp(12), context.dp(14), context.dp(12))
    }
    private val textCol = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val title = context.label("", 14f, 600, context.color(R.color.v3_text_1)).apply {
        lineHeightRatio(1.35f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val subtitle = context.label("", 12f, 400, context.color(R.color.v3_text_2)).apply {
        lineHeightRatio(1.4f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val actionButton = context.label("", 13f, 600, palette.onPrimary).apply {
        gravity = Gravity.CENTER
        minHeight = context.dp(48)
        minWidth = context.dp(76)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
        isClickable = true
        isFocusable = true
        pressScale()
    }

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(8))
        textCol.addView(title, LinearLayout.LayoutParams(-1, -2))
        textCol.addView(subtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) })
        card.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = context.dp(12) })
        card.addView(actionButton, LinearLayout.LayoutParams(-2, -2))
        addView(card, LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        card.layoutParams.width = minOf(available, context.dp(720))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun bind(item: UserCommunityBannerItem, onAction: () -> Unit) {
        if (item.isSelf) {
            title.setText(
                if (item.isArtlistTab) R.string.user_tab_artlist_self_title
                else R.string.user_tab_plaza_self_title,
            )
            subtitle.setText(
                if (item.isArtlistTab) R.string.user_tab_artlist_self_desc
                else R.string.user_tab_plaza_self_desc,
            )
            actionButton.setText(
                if (item.isArtlistTab) R.string.artlist_create
                else R.string.plaza_compose_title,
            )
            actionButton.background = ZeroPaddingInsetDrawable(
                palette.pillSecondary(999f, context.hairlinePx()),
                0, context.dp(6), 0, context.dp(6),
            )
            actionButton.setTextColor(palette.textAccent)
        } else {
            title.setText(
                if (item.following) R.string.user_tab_community_followed_title
                else R.string.user_tab_community_follow_title,
            )
            subtitle.setText(
                if (item.following) R.string.user_tab_community_followed_desc
                else R.string.user_tab_community_follow_desc,
            )
            actionButton.setText(
                if (item.following) R.string.community_followed_short
                else R.string.community_follow_curator,
            )
            val pillDrawable = if (item.following) {
                shape(context.dpF(999f), context.color(R.color.v3_surface_2), palette.cardHairline, context.hairlinePx())
            } else {
                palette.pillPrimary(999f)
            }
            actionButton.background = ZeroPaddingInsetDrawable(pillDrawable, 0, context.dp(6), 0, context.dp(6))
            actionButton.setTextColor(if (item.following) context.color(R.color.v3_text_2) else palette.onPrimary)
        }
        actionButton.isEnabled = !item.busy
        actionButton.alpha = if (item.busy) 0.55f else 1f
        actionButton.setOnClickListener { if (!item.busy) onAction() }
    }
}

/**
 * Embedded V3 tab inside `UserActivityV3` displaying a user's public Artlists.
 * Honors `FeedFragment.setTopContentInset` for the `HARD` frosted top bar.
 */
@AndroidEntryPoint
class UserCommunityArtlistsFragment : FeedFragment() {

    @Inject lateinit var communityCenter: CommunityCenter
    @Inject lateinit var sessionManager: SessionManager

    private val targetUid: Long get() = arguments?.getLong(ARG_TARGET_UID, 0L) ?: 0L
    private val isSelf: Boolean get() = targetUid > 0L && targetUid == sessionManager.loggedInUid
    private val accentCache = LruCache<String, Int>(64)
    private val savingIds = HashSet<Long>()
    private var followBusy = false
    private var seenArtlistRevision = ArtlistRepository.revision.value

    override val feedViewModel by feedViewModels<String> {
        object : FeedSource<String> {
            override suspend fun load(cursor: String?): FeedPage<String> {
                val viewer = sessionManager.loggedInUid
                val page = ArtlistRepository.userLists(viewer, targetUid, cursor?.toLongOrNull())
                if (cursor == null) seenArtlistRevision = ArtlistRepository.revision.value
                val cards: List<FeedItem> = page.items.map { ArtlistCardItem(it) }
                val items = if (cursor == null && (cards.isNotEmpty() || isSelf)) {
                    val following = communityCenter.isFollowingCached(targetUid) ?: false
                    listOf(
                        UserCommunityBannerItem(
                            targetUid = targetUid,
                            isSelf = isSelf,
                            isArtlistTab = true,
                            following = following,
                            busy = followBusy,
                        ),
                    ) + cards
                } else {
                    cards
                }
                return FeedPage(items, page.nextBefore?.toString())
            }
        }
    }

    override val emptyStateText: CharSequence
        get() = getString(if (isSelf) R.string.artlist_empty else R.string.user_tab_artlists_empty_other)

    override val emptyStateAction: Pair<CharSequence, () -> Unit>?
        get() = if (isSelf) {
            getString(R.string.artlist_create) to { ArtlistNavigation.edit(requireContext()) }
        } else null

    override fun onCreateSkeletonView(layoutManager: RecyclerView.LayoutManager): FeedSkeletonView =
        ArtlistSkeleton(requireContext())

    override fun onListReady(listView: RecyclerView) {
        listView.itemAnimator = null
        listView.clipToPadding = false
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> = listOf(
        feedRenderer<UserCommunityBannerItem, UserCommunityBannerBinding>(
            inflate = { _, parent, _ -> UserCommunityBannerBinding(UserCommunityBannerView(parent.context)) },
            changePayload = { _, _ -> Unit },
        ) { cell ->
            cell.binding.root.bind(cell.item) {
                if (cell.item.isSelf) {
                    ArtlistNavigation.edit(requireContext())
                } else {
                    toggleFollow(cell.item.following)
                }
            }
        },
        feedRenderer<ArtlistCardItem, ArtlistViewBinding>(
            inflate = { inflater, _, _ ->
                ArtlistViewBinding(
                    ArtlistCardView(
                        context = inflater.context,
                        glide = Glide.with(this),
                        accentCache = accentCache,
                    ),
                )
            },
            recycle = { it.binding.root.recycle() },
            changePayload = { _, _ -> Unit },
        ) { cell ->
            val item = cell.item.list
            val viewerUid = sessionManager.loggedInUid
            val owner = viewerUid > 0L && item.uid == viewerUid
            val quickAction: (() -> Unit)? = when {
                owner -> {
                    { ArtlistNavigation.edit(requireContext(), item.id) }
                }
                viewerUid > 0L -> {
                    { toggleSaveArtlist(item) }
                }
                else -> null
            }
            cell.binding.root.bind(
                item = item,
                picker = false,
                isOwner = owner,
                saveBusy = item.id in savingIds,
                showCuratorRow = false,
                onQuickActionClick = quickAction,
            ) {
                ArtlistNavigation.open(requireContext(), item.id)
            }
        },
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        styleStateViews()
        var seenMuteRev = IllustMuteStore.revision
        IllustMuteStore.revisionLive.observe(viewLifecycleOwner) { rev ->
            if (rev == seenMuteRev) return@observe
            seenMuteRev = rev
            feedAdapter?.let { adapter ->
                adapter.currentList.forEachIndexed { position, item ->
                    if (item is ArtlistCardItem) adapter.notifyItemChanged(position, Unit)
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    ArtlistRepository.revision.collect { rev ->
                        if (rev != seenArtlistRevision) {
                            seenArtlistRevision = rev
                            feedViewModel.refresh()
                        }
                    }
                }
                launch {
                    communityCenter.followStates.collect { map ->
                        val updated = map[targetUid] ?: return@collect
                        feedViewModel.updateItems<UserCommunityBannerItem> { item ->
                            if (item.following == updated) item else item.copy(following = updated)
                        }
                    }
                }
            }
        }
    }

    private fun toggleSaveArtlist(list: Artlist) {
        val viewer = sessionManager.loggedInUid
        if (viewer <= 0L || list.uid == viewer || !savingIds.add(list.id)) return
        notifyArtlistChanged(list.id)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val updated = ArtlistRepository.save(viewer, list.id, !list.saved)
                val sameAccount = sessionManager.loggedInUid == viewer
                if (sameAccount && ArtlistRepository.revision.value == seenArtlistRevision + 1L) {
                    seenArtlistRevision = ArtlistRepository.revision.value
                }
                communityCenter.invalidateUserCommunity(list.uid)
                if (sameAccount && view != null) {
                    feedViewModel.updateItems<ArtlistCardItem> { item ->
                        if (item.list.id == updated.id) ArtlistCardItem(updated) else item
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (view != null) Common.showToast(e.message ?: getString(R.string.artlist_network_error))
            } finally {
                savingIds.remove(list.id)
                if (view != null) notifyArtlistChanged(list.id)
            }
        }
    }

    private fun notifyArtlistChanged(listId: Long) {
        feedAdapter?.let { adapter ->
            adapter.currentList.forEachIndexed { position, item ->
                if (item is ArtlistCardItem && item.list.id == listId) {
                    adapter.notifyItemChanged(position, Unit)
                }
            }
        }
    }

    private fun toggleFollow(currentlyFollowing: Boolean) {
        if (followBusy || targetUid <= 0L || isSelf) return
        followBusy = true
        updateBannerBusy(true)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                communityCenter.setCommunityFollow(targetUid, !currentlyFollowing)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (isAdded) Common.showToast(getString(R.string.community_follow_failed))
            } finally {
                followBusy = false
                if (isAdded) updateBannerBusy(false)
            }
        }
    }

    private fun updateBannerBusy(busy: Boolean) {
        feedViewModel.updateItems<UserCommunityBannerItem> { item ->
            if (item.busy == busy) item else item.copy(busy = busy)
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

    companion object {
        fun newInstance(userId: Long): UserCommunityArtlistsFragment =
            UserCommunityArtlistsFragment().apply {
                arguments = bundleOf(ARG_TARGET_UID to userId)
            }
    }
}

/**
 * Embedded V3 tab inside `UserActivityV3` displaying a user's Plaza posts.
 * Reuses [PostView] with live like / reaction / delete / ObjectPool synchronization.
 */
@AndroidEntryPoint
class UserCommunityPlazaFragment : FeedFragment() {

    @Inject lateinit var communityCenter: CommunityCenter
    @Inject lateinit var plazaApi: PlazaApi
    @Inject lateinit var sessionManager: SessionManager

    private val targetUid: Long get() = arguments?.getLong(ARG_TARGET_UID, 0L) ?: 0L
    private val isSelf: Boolean get() = targetUid > 0L && targetUid == sessionManager.loggedInUid
    private val busyPostIds = MutableStateFlow<Set<Long>>(emptySet())
    private var followBusy = false
    private var seenPlazaRevision = PlazaRepository.revision.value
    private var imageViewerOpen = false
    private val observerJobs = mutableMapOf<Long, Job>()

    private val imageViewer =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            imageViewerOpen = false
        }

    override val feedViewModel by feedViewModels<Long> {
        object : FeedSource<Long> {
            override suspend fun load(cursor: Long?): FeedPage<Long> {
                val viewer = sessionManager.loggedInUid
                val page = plazaApi.feed(before = cursor, author = targetUid)
                if (cursor == null) seenPlazaRevision = PlazaRepository.revision.value
                if (viewer > 0L) {
                    page.items.forEach { PlazaRepository.cache(it, viewer) }
                    page.items.firstOrNull()?.let { first ->
                        if (first.uid > 0L && first.uid != viewer) {
                            communityCenter.seedFollowState(first.uid, first.authorFollowing, viewer)
                        }
                    }
                }
                val posts: List<FeedItem> = page.items.map { post ->
                    PlazaPostItem(
                        post = post,
                        busy = post.id in busyPostIds.value,
                        followingAuthor = communityCenter.isFollowingCached(post.uid) ?: post.authorFollowing,
                    )
                }
                val items = if (cursor == null && (posts.isNotEmpty() || isSelf)) {
                    val following = communityCenter.isFollowingCached(targetUid) ?: false
                    listOf(
                        UserCommunityBannerItem(
                            targetUid = targetUid,
                            isSelf = isSelf,
                            isArtlistTab = false,
                            following = following,
                            busy = followBusy,
                        ),
                    ) + posts
                } else {
                    posts
                }
                return FeedPage(items, page.nextBefore)
            }
        }
    }

    override val emptyStateText: CharSequence
        get() = getString(if (isSelf) R.string.plaza_mine_empty else R.string.user_tab_plaza_empty_other)

    override val emptyStateAction: Pair<CharSequence, () -> Unit>?
        get() = if (isSelf) {
            getString(R.string.plaza_compose_title) to { requireContext().openComposer() }
        } else null

    override fun onCreateLayoutManager(): RecyclerView.LayoutManager =
        LinearLayoutManager(requireContext())

    override fun onCreateSkeletonView(layoutManager: RecyclerView.LayoutManager): FeedSkeletonView =
        PlazaSkeletonView(requireContext())

    override fun onListReady(listView: RecyclerView) {
        val ctx = requireContext()
        listView.addItemDecoration(BottomDividerDecoration(ctx, R.drawable.hairline_divider))
        listView.itemAnimator = null
        listView.clipToPadding = false
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> = listOf(
        feedRenderer<UserCommunityBannerItem, UserCommunityBannerBinding>(
            inflate = { _, parent, _ -> UserCommunityBannerBinding(UserCommunityBannerView(parent.context)) },
            changePayload = { _, _ -> Unit },
        ) { cell ->
            cell.binding.root.bind(cell.item) {
                if (cell.item.isSelf) {
                    requireContext().openComposer()
                } else {
                    toggleFollow(cell.item.following)
                }
            }
        },
        feedRenderer<PlazaPostItem, PostViewBinding>(
            inflate = { _, parent, _ -> PostViewBinding(PostView(parent.context)) },
            recycle = { it.binding.root.clear() },
            changePayload = { _, _ -> Unit },
        ) { cell ->
            val item = cell.item
            cell.binding.root.bind(
                post = item.post,
                busy = item.busy,
                detail = false,
                onLike = ::toggleLike,
                onDelete = ::confirmDelete,
                onImage = ::preview,
                onReact = ::toggleReact,
                onTopicClick = { selected -> requireContext().openPlazaTopic(selected) },
            )
        },
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        styleStateViews()
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    coroutineScope {
                        val startedScope = this
                        launch {
                            feedViewModel.uiState.collect { state ->
                                syncPostObservers(
                                    startedScope,
                                    state.items.filterIsInstance<PlazaPostItem>().map { it.post.id }.toSet(),
                                )
                            }
                        }
                        launch {
                            busyPostIds.collect { busy ->
                                feedViewModel.updateItems<PlazaPostItem> { item ->
                                    val isBusy = item.post.id in busy
                                    if (item.busy == isBusy) item else item.copy(busy = isBusy)
                                }
                            }
                        }
                        launch {
                            PlazaRepository.revision.collect { rev ->
                                if (rev != seenPlazaRevision) {
                                    seenPlazaRevision = rev
                                    if (isSelf) feedViewModel.refresh()
                                }
                            }
                        }
                        launch {
                            communityCenter.followStates.collect { map ->
                                val updated = map[targetUid] ?: return@collect
                                feedViewModel.updateItems<UserCommunityBannerItem> { item ->
                                    if (item.following == updated) item else item.copy(following = updated)
                                }
                            }
                        }
                    }
                } finally {
                    observerJobs.values.forEach { it.cancel() }
                    observerJobs.clear()
                }
            }
        }
    }

    override fun onDestroyView() {
        observerJobs.values.forEach { it.cancel() }
        observerJobs.clear()
        super.onDestroyView()
    }

    private fun syncPostObservers(scope: CoroutineScope, ids: Set<Long>) {
        val viewer = sessionManager.loggedInUid
        val removed = observerJobs.keys - ids
        for (id in removed) {
            observerJobs.remove(id)?.cancel()
        }
        for (id in ids) {
            if (id in observerJobs) continue
            observerJobs[id] = scope.launch {
                ObjectPool.observe<PlazaPostCacheEntry>(id).collect { entry ->
                    if (entry == null || entry.viewerUid != viewer) return@collect
                    val updated = entry.post
                    feedViewModel.mutateItems { list ->
                        val idx = list.indexOfFirst { it is PlazaPostItem && it.post.id == id }
                        if (idx < 0) return@mutateItems list
                        val current = list[idx] as PlazaPostItem
                        when {
                            updated == null -> list.filterIndexed { i, _ -> i != idx }
                            current.post === updated -> list
                            else -> ArrayList(list).also { it[idx] = current.copy(post = updated) }
                        }
                    }
                }
            }
        }
    }

    private fun toggleLike(post: PlazaPost) = mutatePost(post.id) {
        if (post.liked) plazaApi.unlike(post.id) else plazaApi.like(post.id, PlazaRepository.currentActorMeta())
    }

    private fun toggleReact(post: PlazaPost, emoji: String) = mutatePost(post.id) {
        val stickerId = emoji.takeIf { it.startsWith("sticker:") }?.substringAfter(':')?.toLongOrNull()
        val selected = post.reactions.any { it.emoji == emoji && it.selected }
        if (stickerId != null) {
            if (selected) plazaApi.unreactSticker(post.id, stickerId)
            else plazaApi.reactSticker(post.id, stickerId, PlazaRepository.currentActorMeta())
        } else {
            if (selected) plazaApi.unreact(post.id, emoji)
            else plazaApi.react(post.id, emoji, PlazaRepository.currentActorMeta())
        }
    }

    private fun confirmDelete(post: PlazaPost) {
        val ctx = requireContext()
        WitDialog.MessageDialogBuilder(ctx)
            .setMessage(ctx.getString(R.string.plaza_delete_confirm))
            .addAction(ctx.getString(R.string.cancel)) { d, _ -> d.dismiss() }
            .addAction(0, R.string.plaza_delete_confirm_yes, WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                mutatePost(post.id) {
                    check(plazaApi.delete(post.id).ok)
                    null
                }
            }
            .show()
    }

    private fun mutatePost(postId: Long, action: suspend () -> PlazaPost?) {
        if (postId in busyPostIds.value) return
        val account = sessionManager.loggedInUid
        busyPostIds.value = busyPostIds.value + postId
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                PlazaRepository.mutate {
                    PlazaRepository.requireAccount(account)
                    val updated = action()
                    PlazaRepository.requireAccount(account)
                    PlazaRepository.changed()
                    seenPlazaRevision = PlazaRepository.revision.value
                    if (updated != null) PlazaRepository.cache(updated, account)
                    else PlazaRepository.invalidate(postId, account)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isAdded) requireContext().showPlazaError(plazaError(e))
            } finally {
                busyPostIds.value = busyPostIds.value - postId
            }
        }
    }

    private fun preview(post: PlazaPost, index: Int, tile: View) {
        if (imageViewerOpen) return
        imageViewerOpen = true
        imageViewer.launch(PlazaImageViewer.intent(requireContext(), post, index, tile))
    }

    private fun toggleFollow(currentlyFollowing: Boolean) {
        if (followBusy || targetUid <= 0L || isSelf) return
        followBusy = true
        updateBannerBusy(true)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                communityCenter.setCommunityFollow(targetUid, !currentlyFollowing)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (isAdded) Common.showToast(getString(R.string.community_follow_failed))
            } finally {
                followBusy = false
                if (isAdded) updateBannerBusy(false)
            }
        }
    }

    private fun updateBannerBusy(busy: Boolean) {
        feedViewModel.updateItems<UserCommunityBannerItem> { item ->
            if (item.busy == busy) item else item.copy(busy = busy)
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

    companion object {
        fun newInstance(userId: Long): UserCommunityPlazaFragment =
            UserCommunityPlazaFragment().apply {
                arguments = bundleOf(ARG_TARGET_UID to userId)
            }
    }
}
