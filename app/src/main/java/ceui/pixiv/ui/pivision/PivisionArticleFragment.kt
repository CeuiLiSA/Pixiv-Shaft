package ceui.pixiv.ui.pivision

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.View
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.OutWakeActivity
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.activities.UActivity
import ceui.lisa.databinding.FragmentPivisionArticleV3Binding
import ceui.lisa.helper.WebLinkHelper
import ceui.lisa.http.ErrorCtrl
import ceui.lisa.utils.Common
import ceui.lisa.utils.Params
import ceui.lisa.utils.SystemBarMetrics
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.ui.common.ImageUrlViewer
import ceui.pixiv.ui.common.openNovelDetail
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.translate.promptTranslateFailedIfPossible
import ceui.pixiv.widgets.applyV3RefreshTheme
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * V3「画廊浮岛 · Editorial Gallery」原生 Pixivision 特辑详情页（对齐 UserActivityV3 视觉哲学）：
 * - 232dp 全出血画廊封面幕布 + 28dp 顶圆角重叠浮岛纸片 + 3 格对称 Bento 概览条
 * - 顶部 HARD 均匀毛玻璃实顶栏（首屏看封面时 alpha=0 + 深色毛玻璃圆钮，上滑平滑切换至实底/毛玻璃顶栏）
 * - 列表点击携带预览信息时 0ms 瞬显封面与标题，正文流经 Cronet H3/ECH + 两级缓存拉取并以局部骨架过渡
 * - 每幅收录作品渲染为 22dp 策展展陈卡，支持一键快捷收藏（写穿 ObjectPool）、直达原生作品/画师页
 * - 顶栏液态玻璃菜单、底部卡片与错误兜底态均保留「在内置浏览器中打开」一键切换入口
 */
@AndroidEntryPoint
class PivisionArticleFragment :
    Fragment(R.layout.fragment_pivision_article_v3),
    PivisionArticleCallbacks {

    @Inject lateinit var settingsProvider: SettingsProvider

    private val viewModel: PivisionArticleViewModel by viewModels()

    private var bindingRef: FragmentPivisionArticleV3Binding? = null
    private val binding get() = bindingRef!!

    private lateinit var palette: V3Palette
    private var articleAdapter: PivisionArticleAdapter? = null
    private var topBarOverHero: Boolean? = null
    private var statusBarHeightPx: Int = 0
    private var bottomNavInsetPx: Int = 0

    private val initialPreview: PivisionArticlePreview by lazy(LazyThreadSafetyMode.NONE) {
        val args = requireArguments()
        PivisionArticlePreview(
            articleUrl = args.getString(Params.URL).orEmpty(),
            title = args.getString(Params.TITLE),
            thumbnailUrl = args.getString(PivisionArticleNavigation.EXTRA_THUMBNAIL),
            publishDate = args.getString(PivisionArticleNavigation.EXTRA_PUBLISH_DATE),
            categoryLabel = args.getString(PivisionArticleNavigation.EXTRA_CATEGORY_LABEL),
            categorySlug = args.getString(PivisionArticleNavigation.EXTRA_CATEGORY_SLUG),
        )
    }

    override fun onResume() {
        super.onResume()
        syncGlassQuality()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bindingRef = FragmentPivisionArticleV3Binding.bind(view)
        val ctx = requireContext()
        palette = V3Palette.from(ctx)

        statusBarHeightPx = SystemBarMetrics.statusBarHeight(ctx)
        binding.toolbar.setPadding(0, statusBarHeightPx, 0, 0)
        binding.fullSkeleton.setStatusBarHeight(statusBarHeightPx)
        syncGlassQuality()

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            if (bars.top > 0 && bars.top != statusBarHeightPx) {
                statusBarHeightPx = bars.top
                binding.toolbar.setPadding(0, statusBarHeightPx, 0, 0)
                binding.fullSkeleton.setStatusBarHeight(statusBarHeightPx)
                syncTopChromeMetrics()
            }
            if (bars.bottom != bottomNavInsetPx) {
                bottomNavInsetPx = bars.bottom
                binding.articleList.updatePadding(bottom = bottomNavInsetPx + ctx.dp(16))
            }
            insets
        }

        setupChrome()
        setupErrorOverlay()
        setupRecyclerView()
        setupRefresh()
        applyTopBarVisualStyle(overHero = true)
        syncTopChromeMetrics()

        observeState()
        viewModel.initIfNeeded(initialPreview)
    }

    override fun onDestroyView() {
        binding.articleList.adapter = null
        articleAdapter = null
        topBarOverHero = null
        bindingRef = null
        super.onDestroyView()
    }

    private fun setupChrome() {
        binding.navBackBtn.pressScale(0.92f)
        binding.shareAction.pressScale(0.92f)
        binding.moreAction.pressScale(0.92f)

        binding.navBackBtn.setOnClickListener {
            activity?.onBackPressedDispatcher?.onBackPressed()
        }
        binding.shareAction.setOnClickListener {
            shareCurrentArticle()
        }
        binding.moreAction.setOnClickListener {
            showMoreMenu()
        }
        binding.toolbar.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if ((bottom - top) != (oldBottom - oldTop)) {
                syncTopChromeMetrics()
            }
        }
    }

    private fun setupErrorOverlay() {
        val ctx = requireContext()
        val stroke = ctx.hairlinePx()
        binding.errorIcon.imageTintList = ColorStateList.valueOf(V3Palette.withAlpha(palette.textAccent, 0.6f))
        binding.errorRetryBtn.background = ctx.ripple(
            palette.pillPrimary(ctx.dpF(999f)),
            shape(ctx.dpF(999f), Color.WHITE),
        )
        binding.errorRetryBtn.setTextColor(palette.onPrimary)
        binding.errorRetryBtn.pressScale(0.96f)
        binding.errorRetryBtn.setOnClickListener {
            viewModel.retry()
        }

        binding.errorOpenWebBtn.background = ctx.ripple(
            palette.pillSecondary(ctx.dpF(999f), stroke),
            shape(ctx.dpF(999f), Color.WHITE),
        )
        binding.errorOpenWebBtn.setTextColor(palette.textAccent)
        binding.errorOpenWebBtn.pressScale(0.96f)
        binding.errorOpenWebBtn.setOnClickListener {
            onOpenWebFallbackClick()
        }
    }

    private fun setupRecyclerView() {
        val ctx = requireContext()
        val adapter = PivisionArticleAdapter(palette, this)
        articleAdapter = adapter

        binding.articleList.layoutManager = LinearLayoutManager(ctx)
        binding.articleList.itemAnimator = null
        binding.articleList.adapter = adapter
        binding.articleList.updatePadding(bottom = bottomNavInsetPx + ctx.dp(16))

        binding.articleList.addOnLayoutChangeListener { v, left, _, right, _, oldLeft, _, oldRight, _ ->
            val w = right - left
            if (w > 0 && w != (oldRight - oldLeft)) {
                val maxCol = ctx.dp(MAX_COLUMN_WIDTH_DP)
                val basePad = ctx.dp(18)
                val sidePad = maxOf(basePad, (w - maxCol) / 2 + basePad)
                adapter.updateColumnSidePadding(sidePad)
            }
        }

        binding.articleList.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    syncScrollChrome()
                }
            },
        )
    }

    private fun setupRefresh() {
        binding.refreshLayout.applyV3RefreshTheme()
        binding.refreshLayout.setOnRefreshListener {
            viewModel.refresh()
        }
    }

    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(
                        viewModel.uiState,
                        viewModel.leadTranslation,
                        viewModel.bookmarkedIds,
                        viewModel.bookmarkingIds,
                    ) { state, leadTr, bookmarked, bookmarking ->
                        RenderBundle(state, leadTr, bookmarked, bookmarking)
                    }.collect(::render)
                }
                launch {
                    viewModel.events.collect(::handleEvent)
                }
            }
        }
    }

    private data class RenderBundle(
        val state: PivisionArticleUiState,
        val leadTranslation: PivisionLeadTranslationState,
        val bookmarkedIds: Set<Long>,
        val bookmarkingIds: Set<Long>,
    )

    private fun render(bundle: RenderBundle) {
        when (val state = bundle.state) {
            is PivisionArticleUiState.LoadingCold -> {
                binding.refreshLayout.isRefreshing = false
                binding.errorOverlay.isVisible = false
                binding.fullSkeleton.isVisible = true
                binding.fullSkeleton.alpha = 1f
                binding.articleList.isVisible = false
                updateToolbarMeta(state.preview.title, state.preview.publishDate)
                applyTopBarVisualStyle(overHero = true)
            }
            is PivisionArticleUiState.LoadingWithPreview -> {
                binding.refreshLayout.isRefreshing = false
                binding.errorOverlay.isVisible = false
                dismissFullSkeleton()
                binding.articleList.isVisible = true
                updateToolbarMeta(state.preview.title, state.preview.publishDate)

                val heroRow = PivisionRow.Hero(
                    coverUrl = state.preview.thumbnailUrl,
                    categoryLabel = state.preview.categoryLabel,
                    categorySlug = state.preview.categorySlug,
                    publishDate = state.preview.publishDate,
                    title = state.preview.title.orEmpty(),
                    metrics = emptyList(),
                    leadHtml = null,
                    leadPlain = null,
                    leadTranslation = bundle.leadTranslation,
                    showInteractiveNotice = false,
                )
                articleAdapter?.submitList(listOf(heroRow, PivisionRow.BodySkeleton)) {
                    syncScrollChrome()
                }
            }
            is PivisionArticleUiState.Loaded -> {
                binding.refreshLayout.isRefreshing = state.isRefreshing
                binding.errorOverlay.isVisible = false
                dismissFullSkeleton()
                binding.articleList.isVisible = true

                val detail = state.detail
                val resolvedTitle = detail.title.ifBlank { state.preview.title.orEmpty() }
                val resolvedDate = detail.publishDate ?: state.preview.publishDate
                updateToolbarMeta(resolvedTitle, resolvedDate)

                val rows = buildRows(
                    preview = state.preview,
                    detail = detail,
                    leadTranslation = bundle.leadTranslation,
                    bookmarkedIds = bundle.bookmarkedIds,
                    bookmarkingIds = bundle.bookmarkingIds,
                )
                articleAdapter?.submitList(rows) {
                    syncScrollChrome()
                }
            }
            is PivisionArticleUiState.Error -> {
                binding.refreshLayout.isRefreshing = false
                dismissFullSkeleton()
                binding.articleList.isVisible = false
                binding.errorOverlay.isVisible = true
                updateToolbarMeta(state.preview.title, state.preview.publishDate)
                binding.topScrollEdge.alpha = 0f
                binding.toolbarMiniHeader.alpha = 0f
                applyTopBarVisualStyle(overHero = false)
            }
        }
    }

    private fun buildRows(
        preview: PivisionArticlePreview,
        detail: PivisionArticleDetail,
        leadTranslation: PivisionLeadTranslationState,
        bookmarkedIds: Set<Long>,
        bookmarkingIds: Set<Long>,
    ): List<PivisionRow> {
        val rows = ArrayList<PivisionRow>(detail.blocks.size + 4)

        // 优先使用列表传入的已缓存 i.pximg.net 缩略图，零耗时秒显；
        // 深链无预置封面时，优先使用非 embed.pixiv.net 的原生 eyecatch 或首幅精选作品图，
        // 避免被 1.4MB 未压缩的 embed.pixiv.net 壳图拖慢首屏封面显示。
        val fastEyecatch = detail.eyecatchImageUrl?.takeIf {
            it.isNotBlank() && !it.contains("embed.pixiv.net", ignoreCase = true)
        }
        val coverUrl = preview.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: fastEyecatch
            ?: detail.artworkBlocks.firstOrNull()?.imageUrl
            ?: detail.eyecatchImageUrl?.takeIf { it.isNotBlank() }

        rows.add(
            PivisionRow.Hero(
                coverUrl = coverUrl,
                categoryLabel = detail.categoryLabel ?: preview.categoryLabel,
                categorySlug = detail.categorySlug ?: preview.categorySlug,
                publishDate = detail.publishDate ?: preview.publishDate,
                title = detail.title.ifBlank { preview.title.orEmpty() },
                metrics = PivisionArticleV3Helper.buildBentoMetrics(detail),
                leadHtml = detail.descriptionHtml,
                leadPlain = detail.descriptionPlain,
                leadTranslation = leadTranslation,
                showInteractiveNotice = detail.hasUnsupportedInteractiveContent,
            ),
        )

        detail.blocks.forEachIndexed { idx, block ->
            when (block) {
                is PivisionBlock.Artwork -> rows.add(
                    PivisionRow.ArtworkCard(
                        block = block,
                        isBookmarked = block.illustId in bookmarkedIds,
                        isBookmarking = block.illustId in bookmarkingIds,
                    ),
                )
                is PivisionBlock.Heading -> rows.add(PivisionRow.Heading(idx, block))
                is PivisionBlock.Paragraph -> rows.add(PivisionRow.Paragraph(idx, block))
                is PivisionBlock.Quote -> rows.add(PivisionRow.Quote(idx, block))
                is PivisionBlock.EditorialImage -> rows.add(PivisionRow.EditorialImage(idx, block))
                is PivisionBlock.EmbeddedArticle -> rows.add(PivisionRow.EmbeddedArticle(idx, block))
                is PivisionBlock.ActionLink -> rows.add(PivisionRow.ActionLink(idx, block))
            }
        }

        if (detail.tags.isNotEmpty()) {
            rows.add(PivisionRow.Tags(detail.tags))
        }

        detail.relatedSections.forEachIndexed { idx, section ->
            rows.add(PivisionRow.RelatedSection(idx, section))
        }

        rows.add(PivisionRow.FooterWeb)
        return rows
    }

    private fun handleEvent(event: PivisionArticleEvent) {
        when (event) {
            is PivisionArticleEvent.RefreshFailed -> {
                ErrorCtrl.handleError(event.error)
            }
            is PivisionArticleEvent.TranslateFailed -> {
                promptTranslateFailedIfPossible(event.error as? Exception, activity = activity)
            }
            is PivisionArticleEvent.BookmarkFailed -> {
                ErrorCtrl.handleError(event.error)
            }
            is PivisionArticleEvent.BookmarkToggled -> Unit
        }
    }

    private fun updateToolbarMeta(title: String?, publishDate: String?) {
        val displayTitle = PivisionArticleV3Helper.formatDisplayTitle(title)
        binding.toolbarTitle.text = displayTitle.ifBlank { getString(R.string.pixiv_special) }
        val formattedDate = PivisionArticleV3Helper.formatDisplayDate(publishDate)
        binding.toolbarSubtitle.isVisible = formattedDate.isNotEmpty()
        if (formattedDate.isNotEmpty()) {
            binding.toolbarSubtitle.text = getString(R.string.pivision_v3_toolbar_subtitle_format, formattedDate)
        }
    }

    private fun dismissFullSkeleton() {
        val sk = binding.fullSkeleton
        if (!sk.isVisible) return
        if (!motionEnabled()) {
            sk.isVisible = false
            return
        }
        sk.animate().cancel()
        sk.animate()
            .alpha(0f)
            .setDuration(180L)
            .withEndAction {
                if (bindingRef != null) {
                    binding.fullSkeleton.isVisible = false
                    binding.fullSkeleton.alpha = 1f
                }
            }
            .start()
    }

    private fun syncGlassQuality() {
        val b = bindingRef ?: return
        val ordinal = if (::settingsProvider.isInitialized) settingsProvider.current()?.liquidGlassQuality ?: 0 else 0
        val quality = WitLiquidGlassQuality.fromOrdinal(ordinal)
        b.glassHost.quality = quality
        b.topScrollEdge.quality = quality
    }

    private fun effectiveToolbarHeightPx(): Int {
        val measured = bindingRef?.toolbar?.height ?: 0
        return if (measured > 0) measured else statusBarHeightPx + requireContext().dp(52)
    }

    private fun syncTopChromeMetrics() {
        val b = bindingRef ?: return
        val toolbarH = effectiveToolbarHeightPx()
        b.topScrollEdge.anchorHeightPx = toolbarH
        syncScrollChrome()
    }

    private fun syncScrollChrome() {
        val b = bindingRef ?: return
        if (b.errorOverlay.isVisible || b.fullSkeleton.isVisible) {
            b.refreshLayout.isEnabled = !b.fullSkeleton.isVisible
            return
        }

        val ctx = requireContext()
        val toolbarH = effectiveToolbarHeightPx()
        val heroOverlapTop = ctx.dp(204)
        val scrolledPx = computeRecyclerScrolledPx(b.articleList, heroOverlapTop + ctx.dp(40))
        b.refreshLayout.isEnabled = scrolledPx <= 0

        val fadeStart = (heroOverlapTop - toolbarH - ctx.dp(24)).coerceAtLeast(ctx.dp(24))
        val fadeRange = ctx.dp(44).coerceAtLeast(1)
        val progress = ((scrolledPx - fadeStart).toFloat() / fadeRange.toFloat()).coerceIn(0f, 1f)

        val wasZero = b.topScrollEdge.alpha <= 0f
        b.topScrollEdge.alpha = progress
        b.toolbarMiniHeader.alpha = progress
        if (wasZero != (progress <= 0f)) {
            b.glassHost.invalidate()
        }
        applyTopBarVisualStyle(overHero = progress < 0.55f)
    }

    private fun computeRecyclerScrolledPx(rv: RecyclerView, maxNeededPx: Int): Int {
        if (maxNeededPx <= 0 || !rv.canScrollVertically(-1)) return 0
        val lm = rv.layoutManager ?: return 0
        val first = lm.findViewByPosition(0) ?: return maxNeededPx
        val scrolled = (lm.paddingTop - lm.getDecoratedTop(first)).coerceAtLeast(0)
        return scrolled.coerceAtMost(maxNeededPx)
    }

    private fun applyTopBarVisualStyle(overHero: Boolean) {
        if (topBarOverHero == overHero) return
        topBarOverHero = overHero
        val ctx = requireContext()
        val stroke = ctx.hairlinePx()
        if (overHero) {
            val pillFill = 0x7212111A
            val pillStroke = 0x3DFFFFFF
            binding.navBackPill.background =
                PivisionArticleV3Helper.pillDrawable(ctx.dpF(999f), pillFill, pillStroke, stroke)
            binding.sharePill.background =
                PivisionArticleV3Helper.pillDrawable(ctx.dpF(999f), pillFill, pillStroke, stroke)
            binding.morePill.background =
                PivisionArticleV3Helper.pillDrawable(ctx.dpF(999f), pillFill, pillStroke, stroke)
            val whiteTint = ColorStateList.valueOf(Color.WHITE)
            binding.navBackIcon.imageTintList = whiteTint
            binding.shareIcon.imageTintList = whiteTint
            binding.moreIcon.imageTintList = whiteTint
        } else {
            val rippleBg = { ctx.ripple(null, shape(ctx.dpF(999f), Color.WHITE)) }
            binding.navBackPill.background = rippleBg()
            binding.sharePill.background = rippleBg()
            binding.morePill.background = rippleBg()
            val fgTint = ColorStateList.valueOf(ctx.color(R.color.v3_text_1))
            binding.navBackIcon.imageTintList = fgTint
            binding.shareIcon.imageTintList = fgTint
            binding.moreIcon.imageTintList = fgTint
        }
        activity?.window?.let { window ->
            WindowInsetsControllerCompat(window, binding.root).isAppearanceLightStatusBars =
                if (overHero) false else !palette.isDark
        }
    }

    private fun currentUrl(): String = when (val s = viewModel.uiState.value) {
        is PivisionArticleUiState.Loaded -> s.detail.canonicalUrl
        is PivisionArticleUiState.LoadingWithPreview -> s.preview.articleUrl
        is PivisionArticleUiState.LoadingCold -> s.preview.articleUrl
        is PivisionArticleUiState.Error -> s.preview.articleUrl
    }.ifBlank { initialPreview.articleUrl }

    private fun currentTitle(): String = PivisionArticleV3Helper.formatDisplayTitle(
        when (val s = viewModel.uiState.value) {
            is PivisionArticleUiState.Loaded -> s.detail.title.ifBlank { s.preview.title.orEmpty() }
            is PivisionArticleUiState.LoadingWithPreview -> s.preview.title.orEmpty()
            is PivisionArticleUiState.LoadingCold -> s.preview.title.orEmpty()
            is PivisionArticleUiState.Error -> s.preview.title.orEmpty()
        },
    ).ifBlank { getString(R.string.pixiv_special) }

    private fun shareCurrentArticle() {
        val url = currentUrl()
        val title = currentTitle()
        val shareText = if (title.isNotBlank()) "$title\n$url" else url
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.pivision_v3_share)))
    }

    private fun showMoreMenu() {
        WitLiquidGlassMenu.show(binding.moreAction) {
            borderless = true
            transparentBackground = true
            anchorIconRes = ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert

            item(getString(R.string.pivision_v3_menu_open_webview), R.drawable.ic_v3_social_link) {
                onOpenWebFallbackClick()
            }
            item(getString(R.string.pivision_v3_menu_open_external)) {
                val ctx = context ?: return@item
                WebLinkHelper.openUrl(ctx, currentUrl())
            }
            item(getString(R.string.pivision_v3_menu_copy_link), R.drawable.baseline_content_copy_24) {
                val ctx = context ?: return@item
                bindingRef?.moreAction?.let(WitHaptics::tick)
                Common.copy(ctx, currentUrl())
            }
            item(getString(R.string.pivision_v3_menu_refresh), R.drawable.ic_v3_restart) {
                viewModel.refresh()
            }
        }
    }

    // ── PivisionArticleCallbacks ─────────────────────────────────────────

    override fun onCoverClick(imageUrl: String) {
        val id = PivisionArticleParser.extractArticleId(currentUrl()) ?: "cover"
        ImageUrlViewer.open(requireContext(), imageUrl, "pixivision_$id")
    }

    override fun onArtworkClick(artwork: PivisionBlock.Artwork) {
        if (artwork.illustId > 0L) {
            openArtworkById(artwork.illustId)
        } else if (artwork.artworkUrl.isNotBlank()) {
            onInlineUrlClick(artwork.artworkUrl)
        } else {
            ImageUrlViewer.open(requireContext(), artwork.imageUrl, artwork.title)
        }
    }

    override fun onArtistClick(artistId: Long) {
        if (artistId <= 0L) return
        startActivity(
            Intent(requireContext(), UActivity::class.java).apply {
                putExtra(Params.USER_ID, artistId)
            },
        )
    }

    override fun onBookmarkClick(artwork: PivisionBlock.Artwork, anchor: View) {
        viewModel.toggleArtworkBookmark(artwork.illustId)
    }

    override fun onEditorialImageClick(image: PivisionBlock.EditorialImage) {
        if (!image.linkUrl.isNullOrBlank()) {
            onInlineUrlClick(image.linkUrl)
            return
        }
        ImageUrlViewer.open(requireContext(), image.imageUrl, image.caption ?: "pixivision_image")
    }

    override fun onEmbeddedArticleClick(article: PivisionBlock.EmbeddedArticle) {
        PivisionArticleNavigation.openArticle(
            context = requireContext(),
            url = article.url,
            title = article.title,
            thumbnailUrl = article.thumbnailUrl,
            categoryLabel = article.categoryLabel,
        )
    }

    override fun onRelatedArticleClick(article: PivisionRelatedArticle) {
        PivisionArticleNavigation.openArticle(
            context = requireContext(),
            url = article.url,
            title = article.title,
            thumbnailUrl = article.thumbnailUrl,
            categoryLabel = article.categoryLabel,
        )
    }

    override fun onActionLinkClick(link: PivisionBlock.ActionLink) {
        when {
            link.novelId > 0L -> openNovelDetail(link.novelId)
            link.illustId > 0L -> openArtworkById(link.illustId)
            else -> onInlineUrlClick(link.url)
        }
    }

    override fun onInlineUrlClick(url: String) {
        val ctx = requireContext()
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return

        if (PivisionArticleParser.isPixivisionArticleUrl(trimmed)) {
            PivisionArticleNavigation.openArticle(ctx, trimmed)
            return
        }

        val lower = trimmed.lowercase()
        if (lower.contains("pixiv.net/artworks/")) {
            val id = Regex("/artworks/(\\d+)").find(trimmed)?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (id != null && id > 0L) {
                openArtworkById(id)
                return
            }
        }
        if (lower.contains("pixiv.net/users/")) {
            val id = Regex("/users/(\\d+)").find(trimmed)?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (id != null && id > 0L) {
                onArtistClick(id)
                return
            }
        }
        if (lower.contains("pixiv.net/novel/show.php")) {
            val id = Regex("[?&]id=(\\d+)").find(trimmed)?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (id != null && id > 0L) {
                openNovelDetail(id)
                return
            }
        }
        if (lower.contains("pixiv.net/")) {
            startActivity(
                Intent(ctx, OutWakeActivity::class.java).apply {
                    data = trimmed.toUri()
                },
            )
            return
        }
        WebLinkHelper.openUrl(ctx, trimmed)
    }

    override fun onLeadTranslateClick(plainText: String) {
        viewModel.toggleLeadTranslation(plainText)
    }

    override fun onOpenWebFallbackClick() {
        val ctx = context ?: return
        PivisionArticleNavigation.openWebFallback(ctx, currentUrl(), currentTitle())
    }

    private fun openArtworkById(illustId: Long) {
        startActivity(
            Intent(requireContext(), TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.PLAZA_OPEN_ILLUST.key)
                putExtra(Params.ILLUST_ID, illustId)
            },
        )
    }

    companion object {
        private const val MAX_COLUMN_WIDTH_DP = 720

        @JvmStatic
        fun newInstance(
            url: String,
            title: String? = null,
            thumbnailUrl: String? = null,
            publishDate: String? = null,
            categoryLabel: String? = null,
            categorySlug: String? = null,
        ): PivisionArticleFragment = PivisionArticleFragment().apply {
            arguments = Bundle().apply {
                putString(Params.URL, url)
                if (!title.isNullOrBlank()) putString(Params.TITLE, title)
                if (!thumbnailUrl.isNullOrBlank()) putString(PivisionArticleNavigation.EXTRA_THUMBNAIL, thumbnailUrl)
                if (!publishDate.isNullOrBlank()) putString(PivisionArticleNavigation.EXTRA_PUBLISH_DATE, publishDate)
                if (!categoryLabel.isNullOrBlank()) {
                    putString(PivisionArticleNavigation.EXTRA_CATEGORY_LABEL, categoryLabel)
                }
                if (!categorySlug.isNullOrBlank()) {
                    putString(PivisionArticleNavigation.EXTRA_CATEGORY_SLUG, categorySlug)
                }
            }
        }
    }
}
