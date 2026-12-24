package ceui.pixiv.community.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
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
import ceui.pixiv.community.CommunityFollowEntry
import ceui.pixiv.community.CommunityFollowKind
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.feeds.updateItems
import ceui.pixiv.ui.common.BottomDividerDecoration
import ceui.pixiv.ui.common.styleFeedStateViews
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.v3.setupV3Toolbar
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.widget.WitSegmentedControl
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

internal data class CommunityFollowFeedItem(
    val kind: String,
    val entry: CommunityFollowEntry,
    val following: Boolean,
    val followBusy: Boolean = false,
) : FeedItem {
    override val feedKey: Any get() = "$kind:${entry.uid}"
}

@HiltViewModel
internal class CommunityFollowsViewModel @Inject constructor(
    private val saved: SavedStateHandle,
    val center: CommunityCenter,
) : ViewModel() {

    var kind: String
        get() = CommunityFollowKind.normalize(
            saved.get<String>(KEY_KIND)
                ?: saved.get<String>(CommunityFollowsFragment.EXTRA_INITIAL_KIND),
        )
        private set(value) {
            saved[KEY_KIND] = CommunityFollowKind.normalize(value)
        }

    private var loadedUid: Long = center.currentViewerUid()

    private val _busyFollowUids = MutableStateFlow<Set<Long>>(emptySet())
    val busyFollowUids: StateFlow<Set<Long>> = _busyFollowUids.asStateFlow()

    val source: FeedSource<Long> = object : FeedSource<Long> {
        override suspend fun load(cursor: Long?): FeedPage<Long> {
            val activeKind = kind
            val viewerUid = center.currentViewerUid()
            loadedUid = viewerUid
            val page = center.loadFollows(kind = activeKind, before = cursor, limit = PAGE_LIMIT)
            if (kind != activeKind) throw CancellationException("kind_changed")
            val cachedFollows = center.followStates.value
            val busy = _busyFollowUids.value
            val items = page.items.map { entry ->
                val effectiveFollowing = cachedFollows[entry.uid] ?: entry.following
                CommunityFollowFeedItem(
                    kind = activeKind,
                    entry = entry,
                    following = effectiveFollowing,
                    followBusy = entry.uid in busy,
                )
            }
            return FeedPage(items = items, nextCursor = page.nextBefore)
        }
    }

    fun selectKind(next: String): Boolean {
        val normalized = CommunityFollowKind.normalize(next)
        if (kind == normalized) return false
        kind = normalized
        return true
    }

    fun consumeAccountChange(): Boolean {
        val current = center.currentViewerUid()
        if (current == loadedUid) return false
        loadedUid = current
        return true
    }

    fun toggleFollow(targetUid: Long, currentlyFollowing: Boolean, onError: () -> Unit) {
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

    companion object {
        private const val KEY_KIND = "community_follows_kind"
        private const val PAGE_LIMIT = 30
    }
}

/**
 * Shaft community social graph list: shows the logged-in user's community following list
 * (`我关注的`) and community followers (`关注我的`) backed by `GET /v1/plaza/follows`.
 */
@AndroidEntryPoint
class CommunityFollowsFragment : FeedFragment(R.layout.fragment_community_follows) {

    private val vm: CommunityFollowsViewModel by viewModels()

    override val feedViewModel by feedViewModels<Long> { vm.source }

    private val glide: RequestManager by lazy { Glide.with(this) }

    private var kindControl: WitSegmentedControl? = null

    private val kinds = listOf(
        CommunityFollowKind.FOLLOWING to R.string.community_follows_tab_following,
        CommunityFollowKind.FOLLOWERS to R.string.community_follows_tab_followers,
    )

    override val emptyStateText: CharSequence
        get() = getString(
            if (vm.kind == CommunityFollowKind.FOLLOWERS) {
                R.string.community_follows_empty_followers
            } else {
                R.string.community_follows_empty_following
            },
        )

    override val emptyStateAction: Pair<CharSequence, () -> Unit>
        get() = getString(R.string.community_notif_empty_action_plaza) to {
            startActivity(
                Intent(requireContext(), TemplateActivity::class.java)
                    .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.PLAZA.key),
            )
        }

    override fun onCreateLayoutManager(): RecyclerView.LayoutManager =
        LinearLayoutManager(requireContext())

    override fun onCreateSkeletonView(layoutManager: RecyclerView.LayoutManager): FeedSkeletonView =
        CommunityFollowSkeletonView(requireContext())

    override fun onListReady(listView: RecyclerView) {
        val ctx = requireContext()
        listView.addItemDecoration(BottomDividerDecoration(ctx, R.drawable.hairline_divider))
        listView.itemAnimator = null
        listView.clipToPadding = false
        listView.setPadding(0, 0, 0, ctx.dp(32))
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> = listOf(
        feedRenderer<CommunityFollowFeedItem, CommunityFollowRowBinding>(
            inflate = { _, parent, _ -> CommunityFollowRowBinding(CommunityFollowRowView(parent.context)) },
            recycle = { it.binding.root.clear(glide) },
            changePayload = { _, _ -> Unit },
        ) { cell ->
            val item = cell.item
            val entry = item.entry
            val viewerUid = vm.center.currentViewerUid()
            cell.binding.root.bind(
                entry = entry,
                isFollowing = item.following,
                followBusy = item.followBusy,
                isSelf = entry.uid == viewerUid,
                glide = glide,
                onRowClick = { openUserProfile(entry.uid) },
                onFollowClick = {
                    vm.toggleFollow(entry.uid, item.following) {
                        if (isAdded) Common.showToast(getString(R.string.community_follow_failed))
                    }
                },
            )
        },
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        val content = view.findViewById<FrameLayout>(R.id.community_follows_content)
        val column = view.findViewById<View>(R.id.community_follows_column)
        setupV3Toolbar(view, getString(R.string.community_follows_title), content)
        styleFeedStateViews(requireContext(), feedBinding.feedStateText, feedBinding.feedStateAction)

        content.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val target = minOf(r - l, ctx.dp(720))
            if (column.layoutParams.width != target) {
                column.layoutParams = FrameLayout.LayoutParams(
                    target,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER_HORIZONTAL,
                )
            }
        }

        val filterHost = view.findViewById<FrameLayout>(R.id.community_follows_filters)
        val basePadX = ctx.dp(16)
        val padY = ctx.dp(4)
        val maxColumnWidth = ctx.dp(720)
        val control = WitSegmentedControl(ctx).apply {
            setSegmentTextSizeSp(13f)
            setSegmentHorizontalPaddingPx(ctx.dp(14))
            setItems(
                kinds.map { (key, labelRes) ->
                    WitSegmentedControl.Item(key = key, label = getString(labelRes))
                },
            )
            selectKey(vm.kind, animate = false)
            setOnSegmentSelectedListener(
                object : WitSegmentedControl.OnSegmentSelectedListener {
                    override fun onSelect(index: Int, key: String) {
                        if (!vm.selectKind(key)) return
                        feedBinding.feedListView.scrollToPosition(0)
                        feedViewModel.invalidateScope(reload = true)
                    }

                    override fun onReselect(index: Int, key: String) {
                        scrollToTop()
                    }
                },
            )
        }
        kindControl = control
        val scroller = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = false
            clipToPadding = false
            setPaddingRelative(basePadX, padY, basePadX, padY)
            addView(control, FrameLayout.LayoutParams(-2, -2))
        }
        val filterSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            addView(scroller, LinearLayout.LayoutParams(-1, -2))
            addView(
                View(ctx).apply { setBackgroundResource(R.drawable.hairline_divider) },
                LinearLayout.LayoutParams(-1, 1),
            )
        }
        filterHost.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val w = r - l
            if (w <= 0) return@addOnLayoutChangeListener
            val edge = maxOf(basePadX, (w - maxColumnWidth) / 2 + basePadX)
            if (scroller.paddingStart != edge || scroller.paddingEnd != edge) {
                scroller.setPaddingRelative(edge, padY, edge, padY)
            }
        }
        filterHost.addView(filterSection, FrameLayout.LayoutParams(-1, -2))

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.center.followStates.collect { followMap ->
                        if (followMap.isEmpty()) return@collect
                        feedViewModel.updateItems<CommunityFollowFeedItem> { raw ->
                            val updated = followMap[raw.entry.uid]
                            if (updated != null && updated != raw.following) {
                                raw.copy(following = updated)
                            } else raw
                        }
                    }
                }
                launch {
                    vm.busyFollowUids.collect { busy ->
                        feedViewModel.updateItems<CommunityFollowFeedItem> { raw ->
                            val isBusy = raw.entry.uid in busy
                            if (isBusy != raw.followBusy) raw.copy(followBusy = isBusy) else raw
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (vm.consumeAccountChange()) {
            feedViewModel.mutateItems { emptyList() }
            feedViewModel.invalidateScope(reload = true)
        }
    }

    override fun onDestroyView() {
        kindControl = null
        super.onDestroyView()
    }

    private fun openUserProfile(uid: Long) {
        if (uid <= 0L) return
        startActivity(
            Intent(requireContext(), UActivity::class.java).apply {
                putExtra(Params.USER_ID, uid)
            },
        )
    }

    companion object {
        const val EXTRA_INITIAL_KIND = "community_follows_initial_kind"

        @JvmStatic
        @JvmOverloads
        fun open(context: Context, kind: String = CommunityFollowKind.FOLLOWING) {
            context.startActivity(
                Intent(context, TemplateActivity::class.java).apply {
                    putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.COMMUNITY_FOLLOWS.key)
                    putExtra(EXTRA_INITIAL_KIND, CommunityFollowKind.normalize(kind))
                },
            )
        }
    }
}
