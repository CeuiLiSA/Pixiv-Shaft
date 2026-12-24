package ceui.pixiv.ui.artist

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.databinding.ItemArtistHubCardBinding
import ceui.lisa.transformer.CpuBlurTransformation
import ceui.lisa.utils.GlideUtil
import ceui.lisa.utils.Params
import ceui.lisa.utils.PixivOperate
import ceui.pixiv.actions.FollowVisibility
import ceui.pixiv.actions.PixivActions
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.Client
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.events.ContentReactionChanged
import ceui.pixiv.feeds.FeedCell
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.UserCardSkeletonView
import ceui.pixiv.ui.common.UserPreviewTransitionFactory
import ceui.pixiv.ui.common.addUserCardDecoration
import ceui.pixiv.ui.common.feedLikeSync
import ceui.pixiv.ui.common.openIllustsInViewer
import ceui.pixiv.ui.common.openNovelDetail
import ceui.pixiv.ui.common.openUserActivity
import ceui.pixiv.ui.common.realCoverUrl
import ceui.pixiv.ui.common.renderFollowPill
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.prime.CorpusHeroCoverListener
import ceui.pixiv.ui.prime.CorpusNavigation
import ceui.pixiv.ui.prime.CorpusScrollablePage
import ceui.pixiv.ui.prime.corpusMaxRestrict
import ceui.pixiv.ui.recommend.DiscoverRankPolicy
import ceui.pixiv.ui.recommend.RankPreviewPaging
import ceui.pixiv.ui.recommend.applyRankPreviewGate
import ceui.pixiv.ui.recommend.isRankPreviewGated
import ceui.pixiv.ui.recommend.observeRankEntitlement
import ceui.pixiv.ui.recommend.rankUpgradeFooterRenderer
import ceui.pixiv.ui.recommend.showRankUpgradeSheet
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.utils.pinHostGlide
import ceui.pixiv.utils.playToggleHaptic
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.cardSurface
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.MultiTransformation
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool
import com.bumptech.glide.load.resource.bitmap.BitmapTransformation
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import com.google.android.flexbox.FlexboxLayout
import dagger.hilt.android.AndroidEntryPoint
import java.security.MessageDigest
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val PAYLOAD_ARTIST_FOLLOW = Any()
private val CHIP_KIND_TOOL = Any()
private val CHIP_KIND_TAG = Any()
private val CHIP_KIND_VAULT = Any()

/** Optional host callback when user taps a tag chip inside an Artist Hub card. */
internal interface ArtistHubTagSelectListener {
    fun onArtistHubTagSelected(tag: String)
}

/**
 * Reusable upgraded V3 Artist feed powering both `/v1/artists/directory` tabs and
 * `/v1/artists/search` results.
 *
 * Highlights over generic [ceui.pixiv.ui.common.UserFeedFragment]:
 * - Individually clickable top-3 representative artwork tiles flush to the top of the card
 * - Optional low-opacity blurred profile backdrop wash (`background_image_url`) behind the
 *   identity row that fades cleanly into `cardFill` without stacking a second sharp banner above works
 * - Inline Request pill next to the artist name, drawing tool chip, bio snippet, metrics summary
 *   line, clickable top tags, and direct shortcut to `CorpusArtistWorksFragment` ("站内高赞作品")
 * - Full live Follow sync (`PixivActions`, `FollowVisibility`, `ContentReactionChanged.UserFollow`)
 * - Shadow-mode `RankUpgradeFooter` ready when server flips `RANK_GATE_ENABLED=true`
 */
@AndroidEntryPoint
class ArtistHubFeedFragment :
    FeedFragment(ceui.pixiv.feeds.R.layout.fragment_feed),
    CorpusScrollablePage {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val glide: RequestManager by lazy { Glide.with(this) }
    private val palette: V3Palette by lazy { V3Palette.from(requireContext()) }
    private val previewTransition by lazy(LazyThreadSafetyMode.NONE) {
        DrawableTransitionOptions().transition(UserPreviewTransitionFactory(requireContext()))
    }
    private val chipPadH by lazy(LazyThreadSafetyMode.NONE) { requireContext().dp(9) }
    private val chipPadV by lazy(LazyThreadSafetyMode.NONE) { requireContext().dp(4) }
    private val chipGap by lazy(LazyThreadSafetyMode.NONE) { requireContext().dp(6) }
    private val chipRadius by lazy(LazyThreadSafetyMode.NONE) { requireContext().dpF(12f) }
    private val chipStroke by lazy(LazyThreadSafetyMode.NONE) { requireContext().hairlinePx() }
    private val chipTypeface by lazy(LazyThreadSafetyMode.NONE) { requireContext().v3Font(600) }
    private val identityBottomWithMetaPx by lazy(LazyThreadSafetyMode.NONE) { requireContext().dp(8) }
    private val identityBottomAlonePx by lazy(LazyThreadSafetyMode.NONE) { requireContext().dp(11) }
    private val vaultChipFill by lazy(LazyThreadSafetyMode.NONE) {
        ColorUtils.compositeColors(palette.alpha10, palette.cardFill)
    }

    private var bottomPaddingPx: Int = 0
    private var heroOffered: Boolean = false

    private val isSearchMode: Boolean
        get() = requireArguments().getBoolean(ARG_IS_SEARCH, false)

    private val searchQuery: String
        get() = requireArguments().getString(ARG_SEARCH_Q).orEmpty()

    override val emptyStateText: CharSequence
        get() = if (isSearchMode && searchQuery.isNotBlank()) {
            getString(R.string.artist_hub_search_no_results, searchQuery)
        } else {
            getString(R.string.artist_hub_directory_empty)
        }

    override val feedViewModel by feedViewModels<String>(autoLoad = true) {
        val args = requireArguments()
        val search = args.getBoolean(ARG_IS_SEARCH, false)
        val q = args.getString(ARG_SEARCH_Q).orEmpty()
        val apiTab = args.getString(ARG_API_TAB) ?: "all"
        val kind = args.getString(ARG_KIND) ?: "all"
        val sort = args.getString(ARG_SORT) ?: "popular"
        val tag = args.getString(ARG_TAG)?.takeIf { it.isNotBlank() }
        val tool = args.getString(ARG_TOOL)?.takeIf { it.isNotBlank() }
        val acceptRequest = args.getBoolean(ARG_ACCEPT_REQUEST, false)
        val hasProfile = args.getBoolean(ARG_HAS_PROFILE, false)
        val excludeAi = args.getBoolean(ARG_EXCLUDE_AI, false)
        // Freeze r18 per mounted feed instance so mid-session setting changes never send a mismatched
        // r18 tier with an existing cursor (server rejects cursor kind mismatch with 400 bad_cursor).
        val r18 = args.getInt(ARG_R18, corpusMaxRestrict())

        FeedSource { cursor ->
            val resumed = RankPreviewPaging.isResume(cursor)
            val effectiveCursor = cursor.takeUnless { resumed }
            val aiParam = if (excludeAi) "exclude" else null
            if (search) {
                val resp = Client.pixshaft.artistHubSearch(
                    q = q,
                    acceptRequest = if (acceptRequest) 1 else null,
                    r18 = r18,
                    ai = aiParam,
                    limit = PAGE_LIMIT,
                    cursor = effectiveCursor,
                )
                val items = withContext(Dispatchers.Default) {
                    resp.artists.mapNotNull { item ->
                        val u = item.user ?: return@mapNotNull null
                        if (u.id <= 0L) return@mapNotNull null
                        val followed = ObjectPool.currentUserFollowed(u.id) == true
                        ArtistHubFeedItem(
                            item.copy(
                                user = u.copy(is_followed = followed),
                                illusts = item.illusts.map { it.copy(is_bookmarked = false) },
                            ),
                        )
                    }
                }
                FeedPage(items, resp.next_cursor)
            } else {
                val resp = Client.pixshaft.artistHubDirectory(
                    tab = apiTab,
                    kind = kind,
                    sort = sort,
                    tag = tag,
                    tool = tool,
                    acceptRequest = if (acceptRequest) 1 else null,
                    hasProfile = if (hasProfile) 1 else null,
                    r18 = r18,
                    ai = aiParam,
                    limit = PAGE_LIMIT,
                    cursor = effectiveCursor,
                )
                val items = withContext(Dispatchers.Default) {
                    resp.artists.mapNotNull { item ->
                        val u = item.user ?: return@mapNotNull null
                        if (u.id <= 0L) return@mapNotNull null
                        val followed = ObjectPool.currentUserFollowed(u.id) == true
                        ArtistHubFeedItem(
                            item.copy(
                                user = u.copy(is_followed = followed),
                                illusts = item.illusts.map { it.copy(is_bookmarked = false) },
                            ),
                        )
                    }
                }
                FeedPage(
                    items,
                    RankPreviewPaging.nextCursor(
                        serverNext = resp.next_cursor,
                        preview = resp.preview,
                        itemCount = resp.artists.size,
                        previewLimit = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
                        resumed = resumed,
                    ),
                )
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        pinHostGlide(glide)
        feedLikeSync<ArtistHubFeedItem, ContentReactionChanged.UserFollow>(
            feedViewModel = feedViewModel,
            idOf = { it.user?.id },
            transform = { item, followed -> item.withFollowed(followed) },
        ).bind(requireContext(), viewLifecycleOwner)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                FollowVisibility.changesFlow.collect { userId ->
                    if (userId == FollowVisibility.ALL_USERS_CLEARED) {
                        feedViewModel.updateItems(ArtistHubFeedItem::class.java) { item ->
                            item.withFollowed(ObjectPool.currentUserFollowed(item.userId) == true)
                        }
                        refreshAllVisibleFollowPills()
                    } else {
                        refreshFollowPill(userId)
                    }
                }
            }
        }
        observeRankEntitlement(entitlements, TemplateRoute.ARTIST_HUB, analytics) {
            rerenderFeedState()
        }
        applyBottomPadding(bottomPaddingPx)
    }

    override fun onListReady(listView: RecyclerView) {
        listView.addUserCardDecoration()
        listView.clipToPadding = false
        if (bottomPaddingPx > 0) {
            listView.updatePadding(bottom = bottomPaddingPx)
        }
    }

    override fun onCreateSkeletonView(layoutManager: RecyclerView.LayoutManager): FeedSkeletonView =
        UserCardSkeletonView(requireContext())

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.ARTIST_HUB, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> {
        if (!heroOffered && !isSearchMode) {
            val cover = visibleItems
                .asSequence()
                .filterIsInstance<ArtistHubFeedItem>()
                .mapNotNull { item ->
                    item.artist.profile?.background_image_url?.takeIf { it.isNotBlank() }
                        ?: item.artist.illusts.firstOrNull { it.x_restrict == 0 }?.image_urls?.let { it.large ?: it.medium }
                }
                .firstOrNull()
            if (cover != null) {
                heroOffered = true
                (parentFragment as? CorpusHeroCoverListener)?.onCorpusHeroCoverCandidate(cover)
            }
        }
        return applyRankPreviewGate(TemplateRoute.ARTIST_HUB, entitlements, analytics, visibleItems, state)
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> = listOf(
        artistCardRenderer(),
        rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        },
    )

    override fun canScrollVerticallyUp(): Boolean =
        view?.let { feedBinding.feedListView.canScrollVertically(-1) } == true

    override fun applyBottomPadding(bottomPx: Int) {
        bottomPaddingPx = bottomPx
        view?.let {
            feedBinding.feedListView.clipToPadding = false
            feedBinding.feedListView.updatePadding(bottom = bottomPx)
        }
    }

    override fun scrollPageToTop() {
        view?.let { feedBinding.feedListView.smoothScrollToPosition(0) }
    }

    override fun triggerRefresh() {
        feedViewModel.refresh()
    }

    private fun artistCardRenderer() = feedRenderer<ArtistHubFeedItem, ItemArtistHubCardBinding>(
        inflate = ItemArtistHubCardBinding::inflate,
        create = { cell ->
            val b = cell.binding
            val ctx = b.root.context
            b.root.background = ctx.cardSurface(22)
            b.root.clipToOutline = true
            b.root.setOnClickListener {
                val uid = cell.itemOrNull?.userId ?: return@setOnClickListener
                if (uid > 0L) openUserActivity(uid)
            }

            b.artistBackdropImage.alpha =
                if (palette.isDark) BACKDROP_ALPHA_DARK else BACKDROP_ALPHA_LIGHT

            val reqFill = if (palette.isDark) 0x3310B981 else 0x1F059669
            val reqStroke = if (palette.isDark) 0x6610B981 else 0x4D059669
            val reqInk = if (palette.isDark) 0xFF6EE7B7.toInt() else 0xFF047857.toInt()
            b.artistInlineRequestPill.setTextColor(reqInk)
            b.artistInlineRequestPill.background = shape(ctx.dpF(999f), reqFill, reqStroke, ctx.hairlinePx())

            val slots = listOf(b.artistWorkOne, b.artistWorkTwo, b.artistWorkThree)
            slots.forEachIndexed { idx, iv ->
                iv.setOnClickListener {
                    val item = cell.itemOrNull?.artist ?: return@setOnClickListener
                    val illusts = item.illusts
                    if (idx < illusts.size) {
                        openIllustsInViewer(illusts, idx)
                    } else {
                        val novel = item.displayablePreviewNovels().getOrNull(idx - illusts.size)
                        if (novel != null && novel.id > 0L) {
                            openNovelDetail(novel.id)
                        } else if ((item.user?.id ?: 0L) > 0L) {
                            openUserActivity(item.user!!.id)
                        }
                    }
                }
            }

            b.artistFollowBtn.pressScale()
            b.artistFollowBtn.setOnClickListener { toggleFollow(cell) }
            b.artistFollowBtn.setOnLongClickListener { v ->
                WitHaptics.prepareLongClick(v)
                privateFollow(cell)
                true
            }
        },
        recycle = { cell ->
            val b = cell.binding
            glide.clear(b.artistBackdropImage)
            glide.clear(b.artistAvatar)
            glide.clear(b.artistWorkOne)
            glide.clear(b.artistWorkTwo)
            glide.clear(b.artistWorkThree)
        },
        changePayload = { old, new ->
            val ou = old.user
            val nu = new.user
            val sameExceptFollow = ou != null && nu != null &&
                old.artist.copy(user = ou.copy(is_followed = nu.is_followed)) == new.artist
            if (sameExceptFollow) PAYLOAD_ARTIST_FOLLOW else null
        },
        bindPayloads = { cell, payloads ->
            if (payloads.all { it === PAYLOAD_ARTIST_FOLLOW }) {
                val u = cell.item.user
                renderFollowAction(cell.binding, u?.id ?: 0L, u?.is_followed == true)
                true
            } else {
                false
            }
        },
    ) { cell ->
        bindArtistCard(cell)
    }

    private fun bindArtistCard(cell: FeedCell<ArtistHubFeedItem, ItemArtistHubCardBinding>) {
        val b = cell.binding
        val ctx = b.root.context
        val item = cell.item.artist
        val user = item.user
        val profile = item.profile

        val bannerUrl = profile?.background_image_url?.takeIf { it.isNotBlank() }
        val isAcceptReq = profile?.is_accept_request == true || user?.is_accept_request == true
        val toolLabel = profile?.tool?.takeIf { it.isNotBlank() }

        // 1. Top-3 graded artwork preview tiles (flush at the top of the card)
        val illusts = item.illusts
        val previewNovels = item.displayablePreviewNovels()
        val hasAnyPreview = illusts.isNotEmpty() || previewNovels.isNotEmpty()
        val slots: List<ImageView> = listOf(b.artistWorkOne, b.artistWorkTwo, b.artistWorkThree)
        b.artistPreviewsGrid.isVisible = hasAnyPreview
        if (hasAnyPreview) {
            slots.forEachIndexed { idx, iv ->
                val url = illusts.getOrNull(idx)?.image_urls?.let { it.square_medium ?: it.medium }
                    ?: previewNovels.getOrNull(idx - illusts.size)?.realCoverUrl
                if (url != null) {
                    glide.load(GlideUtil.getUrl(url))
                        .placeholder(R.color.v3_surface_2)
                        .transition(previewTransition)
                        .into(iv)
                } else {
                    glide.clear(iv)
                    iv.setImageResource(R.color.v3_surface_2)
                }
            }
        } else {
            slots.forEach { glide.clear(it) }
        }

        // 2. Identity header with optional subtle blurred profile backdrop wash
        if (bannerUrl != null) {
            b.artistBackdropImage.isVisible = true
            glide.load(GlideUtil.getUrl(bannerUrl))
                .override(BACKDROP_WIDTH_PX, BACKDROP_HEIGHT_PX)
                .transform(BACKDROP_TRANSFORM)
                .transition(previewTransition)
                .into(b.artistBackdropImage)
        } else {
            b.artistBackdropImage.isVisible = false
            glide.clear(b.artistBackdropImage)
        }
        b.artistInlineRequestPill.isVisible = isAcceptReq

        // 3. Identity & follow button
        b.artistName.text = user?.name.orEmpty()
        val account = user?.account?.takeIf { it.isNotBlank() }
        b.artistAccount.isVisible = account != null
        if (account != null) b.artistAccount.text = "@$account"

        glide.load(GlideUtil.getUrl(user?.profile_image_urls?.medium))
            .error(R.drawable.no_profile)
            .into(b.artistAvatar)
        renderFollowAction(b, user?.id ?: 0L, user?.is_followed == true)

        // 4. Localized metrics line, bio snippet, top tags + direct Vault shortcut
        val summaryText = formatArtistHubMetricsSummary(ctx, item)
        b.artistBadgeSummary.isVisible = summaryText != null
        if (summaryText != null) {
            b.artistBadgeSummary.setTextColor(palette.textAccent)
            b.artistBadgeSummary.text = summaryText
        }

        val bio = profile?.comment_snippet?.takeIf { it.isNotBlank() }
        b.artistBioSnippet.isVisible = bio != null
        if (bio != null) {
            b.artistBioSnippet.text = bio
        }

        val flow = b.artistChipsFlow
        var chipIndex = 0

        // Drawing tool chip (always in footer now that top banner strip is removed)
        if (toolLabel != null) {
            obtainChipView(flow, chipIndex++, CHIP_KIND_TOOL).apply {
                text = toolLabel
                setOnClickListener(null)
            }
        }

        // Top tags (clickable: jump to tag lens inside Artist Hub, or open CorpusTagDetail)
        item.top_tags.take(4).forEach { tag ->
            obtainChipView(flow, chipIndex++, CHIP_KIND_TAG).apply {
                text = "#$tag"
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    val tagListener = findTagSelectListener()
                    if (tagListener != null) {
                        tagListener.onArtistHubTagSelected(tag)
                    } else {
                        CorpusNavigation.openTagDetail(ctx, tag)
                    }
                }
            }
        }

        // Direct shortcut to this artist's full high-bookmark archive in Shaft Vault
        val corpusWorks = item.stats?.corpus_works ?: 0
        if (user != null && user.id > 0L && corpusWorks > 0) {
            val uid = user.id
            val userName = user.name
            val avatarUrl = user.profile_image_urls?.medium
            obtainChipView(flow, chipIndex++, CHIP_KIND_VAULT).apply {
                text = ctx.getString(R.string.artist_hub_action_corpus_works) + " ›"
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    CorpusNavigation.openArtistWorks(
                        context = ctx,
                        artistId = uid,
                        artistName = userName,
                        artistAvatarUrl = avatarUrl,
                    )
                }
            }
        }

        for (i in chipIndex until flow.childCount) {
            flow.getChildAt(i).apply {
                isVisible = false
                setOnClickListener(null)
            }
        }

        flow.isVisible = chipIndex > 0
        val hasMeta = b.artistBadgeSummary.isVisible || b.artistBioSnippet.isVisible || flow.isVisible
        b.artistMetaContainer.isVisible = hasMeta
        b.artistIdentityRow.updatePadding(
            bottom = if (hasMeta) identityBottomWithMetaPx else identityBottomAlonePx,
        )
    }

    private fun obtainChipView(flow: FlexboxLayout, index: Int, kind: Any): TextView {
        val ctx = flow.context
        val tv = if (index < flow.childCount) {
            (flow.getChildAt(index) as TextView).apply { isVisible = true }
        } else {
            TextView(ctx).apply {
                textSize = 11f
                typeface = chipTypeface
                setPadding(chipPadH, chipPadV, chipPadH, chipPadV)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }.also { flow.addView(it, chipLayoutParams(chipGap)) }
        }
        if (tv.tag !== kind) {
            tv.tag = kind
            when (kind) {
                CHIP_KIND_TOOL -> {
                    tv.setTextColor(palette.textSecondary)
                    tv.background = shape(chipRadius, palette.alpha08, palette.cardHairline, chipStroke)
                    tv.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    tv.isClickable = false
                    tv.isFocusable = false
                    tv.setOnTouchListener(null)
                }
                CHIP_KIND_TAG -> {
                    tv.setTextColor(palette.textTag)
                    val bg = shape(chipRadius, palette.alpha15, palette.alpha30, chipStroke)
                    tv.background = ctx.ripple(bg, shape(chipRadius, Color.WHITE))
                    tv.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    tv.isClickable = true
                    tv.isFocusable = true
                    tv.pressScale(0.95f)
                }
                else -> {
                    tv.setTextColor(palette.textAccent)
                    val bg = shape(chipRadius, vaultChipFill, palette.alpha30, chipStroke)
                    tv.background = ctx.ripple(bg, shape(chipRadius, Color.WHITE))
                    tv.gravity = Gravity.CENTER
                    tv.isClickable = true
                    tv.isFocusable = true
                    tv.pressScale(0.95f)
                }
            }
        }
        return tv
    }

    private fun chipLayoutParams(gapPx: Int): FlexboxLayout.LayoutParams =
        FlexboxLayout.LayoutParams(
            FlexboxLayout.LayoutParams.WRAP_CONTENT,
            FlexboxLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            marginEnd = gapPx
            bottomMargin = gapPx
        }

    private fun findTagSelectListener(): ArtistHubTagSelectListener? {
        var cur = parentFragment
        while (cur != null) {
            if (cur is ArtistHubTagSelectListener) return cur
            cur = cur.parentFragment
        }
        return null
    }

    private fun currentArtistItem(userId: Long): ArtistHubFeedItem? =
        feedViewModel.uiState.value.items
            .firstOrNull { it is ArtistHubFeedItem && it.userId == userId } as? ArtistHubFeedItem

    private fun renderFollowAction(b: ItemArtistHubCardBinding, userId: Long, followed: Boolean) {
        if (!SessionManager.isLoggedIn) {
            b.artistFollowBtn.renderFollowPill(palette, userId, false)
            b.artistFollowBtn.setText(R.string.user_main_page)
        } else {
            b.artistFollowBtn.renderFollowPill(palette, userId, followed)
        }
    }

    private fun refreshAllVisibleFollowPills() {
        val list = view?.let { feedBinding.feedListView } ?: return
        for (i in 0 until list.childCount) {
            val cell = list.getChildViewHolder(list.getChildAt(i)) as? FeedCell<*, *> ?: continue
            val b = cell.binding as? ItemArtistHubCardBinding ?: continue
            val item = cell.itemOrNull as? ArtistHubFeedItem ?: continue
            val followed = ObjectPool.currentUserFollowed(item.userId) == true
            renderFollowAction(b, item.userId, followed)
        }
    }

    private fun refreshFollowPill(userId: Long) {
        val list = view?.let { feedBinding.feedListView } ?: return
        for (i in 0 until list.childCount) {
            val cell = list.getChildViewHolder(list.getChildAt(i)) as? FeedCell<*, *> ?: continue
            val b = cell.binding as? ItemArtistHubCardBinding ?: continue
            val item = cell.itemOrNull as? ArtistHubFeedItem ?: continue
            if (item.userId != userId) continue
            val followed = (currentArtistItem(userId) ?: item).user?.is_followed == true
            renderFollowAction(b, userId, followed)
        }
    }

    private fun toggleFollow(cell: FeedCell<ArtistHubFeedItem, ItemArtistHubCardBinding>) {
        val tapped = cell.itemOrNull?.user ?: return
        val userId = tapped.id
        if (!SessionManager.isLoggedIn) {
            if (userId > 0L) openUserActivity(userId)
            return
        }
        val user = currentArtistItem(userId)?.user ?: tapped
        val target = user.is_followed != true
        playToggleHaptic(cell.binding.artistFollowBtn, target)
        feedViewModel.updateItems(ArtistHubFeedItem::class.java) { item ->
            if (item.userId == userId) item.withFollowed(target) else item
        }
        if (target) {
            PixivOperate.postFollowUser(userId, PixivActions.defaultFollowRestrict())
        } else {
            PixivOperate.postUnFollowUser(userId)
        }
        renderFollowAction(cell.binding, userId, target)
    }

    private fun privateFollow(cell: FeedCell<ArtistHubFeedItem, ItemArtistHubCardBinding>) {
        val user = cell.itemOrNull?.user ?: return
        val userId = user.id
        if (!SessionManager.isLoggedIn) {
            if (userId > 0L) openUserActivity(userId)
            return
        }
        feedViewModel.updateItems(ArtistHubFeedItem::class.java) { item ->
            if (item.userId == userId) item.withFollowed(true) else item
        }
        PixivOperate.postFollowUser(userId, Params.TYPE_PRIVATE)
        renderFollowAction(cell.binding, userId, true)
    }

    companion object {
        private const val PAGE_LIMIT = 30
        private const val BACKDROP_WIDTH_PX = 240
        private const val BACKDROP_HEIGHT_PX = 72
        private const val BACKDROP_BLUR_RADIUS = 14
        private const val BACKDROP_BLUR_SAMPLING = 2
        private const val BACKDROP_ALPHA_LIGHT = 0.18f
        private const val BACKDROP_ALPHA_DARK = 0.26f
        private val BACKDROP_TRANSFORM = MultiTransformation(
            CenterCrop(),
            CpuBlurTransformation(BACKDROP_BLUR_RADIUS, BACKDROP_BLUR_SAMPLING),
            TopAtmosphericFadeTransformation(),
        )
        private const val ARG_IS_SEARCH = "ah_is_search"
        private const val ARG_SEARCH_Q = "ah_search_q"
        private const val ARG_API_TAB = "ah_api_tab"
        private const val ARG_KIND = "ah_kind"
        private const val ARG_SORT = "ah_sort"
        private const val ARG_TAG = "ah_tag"
        private const val ARG_TOOL = "ah_tool"
        private const val ARG_ACCEPT_REQUEST = "ah_accept_req"
        private const val ARG_HAS_PROFILE = "ah_has_profile"
        private const val ARG_EXCLUDE_AI = "ah_exclude_ai"
        private const val ARG_R18 = "ah_r18"

        fun newDirectory(
            query: ArtistHubQuery,
            r18: Int = corpusMaxRestrict(),
        ): ArtistHubFeedFragment =
            ArtistHubFeedFragment().apply {
                arguments = bundleOf(
                    ARG_IS_SEARCH to false,
                    ARG_API_TAB to query.apiTab,
                    ARG_KIND to query.kind.apiValue,
                    ARG_SORT to query.sort.apiValue,
                    ARG_TAG to query.tag,
                    ARG_TOOL to query.tool,
                    ARG_ACCEPT_REQUEST to query.acceptRequest,
                    ARG_HAS_PROFILE to query.hasProfile,
                    ARG_EXCLUDE_AI to query.excludeAi,
                    ARG_R18 to r18,
                )
            }

        fun newSearch(
            query: String,
            acceptRequest: Boolean,
            excludeAi: Boolean,
            r18: Int = corpusMaxRestrict(),
        ): ArtistHubFeedFragment = ArtistHubFeedFragment().apply {
            arguments = bundleOf(
                ARG_IS_SEARCH to true,
                ARG_SEARCH_Q to query.trim(),
                ARG_ACCEPT_REQUEST to acceptRequest,
                ARG_EXCLUDE_AI to excludeAi,
                ARG_R18 to r18,
            )
        }
    }
}

/**
 * Applies a smooth vertical alpha falloff (100% at top -> 48% at mid -> 0% at bottom) onto the
 * small blurred profile backdrop bitmap so it melts seamlessly into [V3Palette.cardFill] without
 * adding an opaque scrim view that would cover the card hairline stroke or touch ripple.
 */
private class TopAtmosphericFadeTransformation : BitmapTransformation() {
    override fun transform(
        pool: BitmapPool,
        toTransform: Bitmap,
        outWidth: Int,
        outHeight: Int,
    ): Bitmap {
        val w = toTransform.width.coerceAtLeast(1)
        val h = toTransform.height.coerceAtLeast(1)
        val out = pool.get(w, h, Bitmap.Config.ARGB_8888)
        out.density = toTransform.density
        out.setHasAlpha(true)
        val canvas = Canvas(out)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        canvas.drawBitmap(toTransform, 0f, 0f, null)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            shader = LinearGradient(
                0f,
                0f,
                0f,
                h.toFloat(),
                intArrayOf(0xFFFFFFFF.toInt(), 0x7AFFFFFF, 0x00FFFFFF),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), maskPaint)
        return out
    }

    override fun equals(other: Any?): Boolean = other is TopAtmosphericFadeTransformation

    override fun hashCode(): Int = ID.hashCode()

    override fun updateDiskCacheKey(messageDigest: MessageDigest) {
        messageDigest.update(ID_BYTES)
    }

    private companion object {
        const val ID = "ceui.pixiv.ui.artist.TopAtmosphericFadeTransformation.1"
        val ID_BYTES: ByteArray = ID.toByteArray(CHARSET)
    }
}
