package ceui.pixiv.ui.constellation

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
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
import ceui.lisa.R
import ceui.lisa.databinding.FragmentTagConstellationBinding
import ceui.lisa.utils.Common
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.ui.common.observeR18FilterChanges
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.prime.CorpusNavigation
import ceui.pixiv.ui.recommend.showRankUpgradeSheet
import ceui.pixiv.utils.pinHostGlide
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Full-bleed interactive **审美引力星图 (Tag Constellation + Fog-of-War Explorer)**.
 *
 * Layered over WitStudio real refractive Liquid Glass (`WitLiquidGlassLayout`) + 120Hz AGSL cosmic
 * nebula + Verlet/Hooke spring-gravity physics. Users explore 1-hop NPMI semantic satellites, clear
 * Fog-of-War stars from unexplored taste sectors, and drag any two stars together to fuse them into
 * a live dual-tag intersection artwork stream.
 */
@AndroidEntryPoint
class TagConstellationFragment : Fragment(R.layout.fragment_tag_constellation) {

    @Inject lateinit var settingsProvider: SettingsProvider

    private val model: ConstellationViewModel by viewModels()
    private val glide: RequestManager by lazy { Glide.with(this) }

    private var binding: FragmentTagConstellationBinding? = null
    private var renderedGraphRef: ConstellationGraph? = null
    private var renderedSoulSig: String = ""
    private var renderedTrailSig: String = ""
    private var renderedFogActive: Boolean? = null
    private var fogBannerJob: Job? = null
    private var cardBackCallback: OnBackPressedCallback? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        pinHostGlide(glide)
        val b = FragmentTagConstellationBinding.bind(view)
        binding = b
        val ctx = requireContext()

        configureImmersiveChrome()
        syncGlassQuality()
        styleInteractivePills(b)
        setupInsets(b)

        b.constellationCanvas.attachGlide(glide)
        b.fusionCardOverlay.attachGlide(glide)
        b.fusionCardOverlay.listener = object : ConstellationFusionCardOverlay.Listener {
            override fun onOpenFusionResults() {
                model.openFusionResultsSheet()
            }

            override fun onDismissOverlay() {
                model.dismissFusion()
            }
        }
        val backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                model.dismissFusion()
            }
        }
        cardBackCallback = backCallback
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)
        b.constellationCanvas.listener = object : ConstellationCanvasView.Listener {
            override fun onSelectNode(node: ConstellationNode?) {
                model.selectNode(node?.tag)
            }

            override fun onWarpToNode(node: ConstellationNode) {
                model.warpToTag(node.tag, node.primaryPreviewUrl, node.translatedName)
            }

            override fun onCoreStarTapped(core: ConstellationNode) {
                CorpusNavigation.openTagDetail(requireContext(), core.tag)
            }

            override fun onFuseNodes(starA: ConstellationNode, starB: ConstellationNode) {
                model.fuseStars(starA.tag, starB.tag)
            }

            override fun onFusionPreviewChanged(
                starA: ConstellationNode?,
                starB: ConstellationNode?,
                locked: Boolean,
            ) {
                renderFusionBanner(starA, starB, locked)
            }
        }

        b.btnBackGlass.setOnClickListener { v ->
            WitHaptics.tick(v)
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }
        b.hudCoreCapsule.setOnClickListener { v ->
            WitHaptics.selection(v)
            ConstellationSearchSheet.show(childFragmentManager)
        }
        b.btnSearchGlass.setOnClickListener { v ->
            WitHaptics.selection(v)
            ConstellationSearchSheet.show(childFragmentManager)
        }
        b.btnSonarGlass.setOnClickListener { v ->
            WitHaptics.thresholdActivate(v)
            model.toggleFogHighlight()
        }
        b.btnRecenter.setOnClickListener { v ->
            WitHaptics.snapCenter(v)
            b.constellationCanvas.recenterCamera()
        }
        b.btnCoreWorks.setOnClickListener { v ->
            WitHaptics.selection(v)
            model.uiState.value.graph?.core?.let { core ->
                CorpusNavigation.openTagDetail(ctx, core.tag)
            }
        }

        b.btnInspectorWarp.setOnClickListener { v ->
            WitHaptics.confirm(v)
            model.uiState.value.focusedNode?.let { node ->
                model.warpToTag(node.tag, node.primaryPreviewUrl, node.translatedName)
            }
        }
        b.btnInspectorFuse.setOnClickListener { v ->
            val state = model.uiState.value
            val core = state.graph?.core ?: return@setOnClickListener
            val target = state.focusedNode ?: return@setOnClickListener
            WitHaptics.confirm(v)
            b.constellationCanvas.triggerFusionVfx(core.tag, target.tag)
            model.fuseStars(core.tag, target.tag)
        }
        b.btnInspectorWorks.setOnClickListener { v ->
            WitHaptics.selection(v)
            model.uiState.value.focusedNode?.let { node ->
                CorpusNavigation.openTagDetail(ctx, node.tag)
            }
        }

        b.constellationStateAction.setOnClickListener { v ->
            WitHaptics.selection(v)
            if (model.uiState.value.isMaxGated) {
                showRankUpgradeSheet(TemplateRoute.TAG_CONSTELLATION)
            } else {
                model.retry()
            }
        }

        val initialTag = arguments?.getString(ARG_INITIAL_TAG)
        model.initialize(initialTag)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    model.uiState.collect { state -> renderState(state) }
                }
                launch {
                    model.events.collect { event -> handleEvent(event) }
                }
            }
        }

        observeR18FilterChanges(ctx) {
            model.refreshForRestrictChange()
        }
    }

    override fun onResume() {
        super.onResume()
        syncGlassQuality()
        if (model.uiState.value.fusionPresentation != FusionPresentation.CARD_REVEAL) {
            binding?.constellationCanvas?.startSimulation()
        }
    }

    override fun onPause() {
        binding?.constellationCanvas?.stopSimulation()
        super.onPause()
    }

    override fun onDestroyView() {
        fogBannerJob?.cancel()
        fogBannerJob = null
        renderedFogActive = null
        renderedGraphRef = null
        renderedSoulSig = ""
        renderedTrailSig = ""
        cardBackCallback?.remove()
        cardBackCallback = null
        binding?.fusionCardOverlay?.listener = null
        binding?.fusionCardOverlay?.hideImmediately()
        binding?.constellationCanvas?.listener = null
        binding = null
        super.onDestroyView()
    }

    private fun configureImmersiveChrome() {
        val window = activity?.window ?: return
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    private fun syncGlassQuality() {
        val settings = if (::settingsProvider.isInitialized) settingsProvider.current() else null
        binding?.constellationGlassRoot?.quality = WitLiquidGlassQuality.fromOrdinal(
            settings?.liquidGlassQuality ?: 0,
        )
    }

    private fun setupInsets(b: FragmentTagConstellationBinding) {
        val ctx = requireContext()
        ViewCompat.setOnApplyWindowInsetsListener(b.constellationGlassRoot) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            b.constellationTopHud.updatePadding(
                top = sys.top + ctx.dp(6),
                left = sys.left + ctx.dp(14),
                right = sys.right + ctx.dp(14),
            )
            b.constellationBottomHost.updatePadding(
                left = sys.left + ctx.dp(14),
                right = sys.right + ctx.dp(14),
                bottom = sys.bottom + ctx.dp(10),
            )
            insets
        }
        ViewCompat.requestApplyInsets(b.constellationGlassRoot)
    }

    private fun styleInteractivePills(b: FragmentTagConstellationBinding) {
        val ctx = requireContext()
        b.hudCoreCapsule.apply {
            background = ctx.ripple(shape(ctx.dpF(18f), Color.TRANSPARENT), shape(ctx.dpF(18f), 0x26FFFFFF))
            pressScale(0.95f)
        }
        b.btnSonarGlass.apply {
            background = ctx.ripple(shape(ctx.dpF(999f), Color.TRANSPARENT), shape(ctx.dpF(999f), Color.WHITE))
            pressScale(0.92f)
        }
        b.btnSearchGlass.apply {
            background = ctx.ripple(shape(ctx.dpF(999f), Color.TRANSPARENT), shape(ctx.dpF(999f), Color.WHITE))
            pressScale(0.92f)
        }
        b.btnRecenter.apply {
            background = ctx.ripple(shape(ctx.dpF(999f), Color.TRANSPARENT), shape(ctx.dpF(999f), Color.WHITE))
            pressScale(0.94f)
        }
        b.btnCoreWorks.apply {
            background = ctx.ripple(
                shape(ctx.dpF(999f), 0xEB7DD3FC.toInt()),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            pressScale(0.95f)
        }
        b.btnInspectorWarp.apply {
            background = ctx.ripple(
                shape(ctx.dpF(999f), 0xEB7DD3FC.toInt()),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            pressScale(0.96f)
        }
        b.btnInspectorFuse.apply {
            background = ctx.ripple(
                shape(ctx.dpF(999f), 0x26FDE047, 0x55FDE047, ctx.hairlinePx()),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            pressScale(0.96f)
        }
        b.btnInspectorWorks.apply {
            background = ctx.ripple(shape(ctx.dpF(999f), Color.TRANSPARENT), shape(ctx.dpF(999f), Color.WHITE))
            pressScale(0.94f)
        }
        b.constellationStateAction.apply {
            background = ctx.ripple(
                shape(ctx.dpF(999f), 0x2E7DD3FC, 0x667DD3FC, ctx.hairlinePx()),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            pressScale(0.95f)
        }
        b.inspectorThumb.apply {
            background = shape(ctx.dpF(999f), 0xFF15203B.toInt(), 0x447DD3FC, ctx.hairlinePx())
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, outline: Outline) {
                    outline.setOval(0, 0, v.width, v.height)
                }
            }
        }
        b.fogDiscoveryBanner.background = shape(
            ctx.dpF(999f),
            0xCC16112C.toInt(),
            0x77FDE047,
            ctx.hairlinePx(),
        )
    }

    private fun renderState(state: ConstellationUiState) {
        val b = binding ?: return
        val ctx = requireContext()

        // 1. State overlay (initial loading / error / max gate when no graph loaded yet)
        val hasGraph = state.graph != null
        b.constellationStateOverlay.isVisible = !hasGraph
        if (!hasGraph) {
            when (state.status) {
                ConstellationLoadStatus.LOADING -> {
                    b.constellationLoadingSpinner.isVisible = true
                    b.constellationStateMessage.text = ctx.getString(R.string.tag_constellation_loading)
                    b.constellationStateAction.isVisible = false
                }
                ConstellationLoadStatus.ERROR -> {
                    b.constellationLoadingSpinner.isVisible = false
                    b.constellationStateMessage.text = if (state.isMaxGated) {
                        ctx.getString(R.string.tag_constellation_max_gate_desc)
                    } else {
                        ctx.getString(R.string.tag_constellation_error)
                    }
                    b.constellationStateAction.isVisible = true
                    b.constellationStateAction.text = if (state.isMaxGated) {
                        ctx.getString(R.string.rank_gate_sheet_cta_unlock, "MAX")
                    } else {
                        ctx.getString(R.string.retry)
                    }
                }
                ConstellationLoadStatus.READY -> Unit
            }
        }

        // 2. Bind Canvas Graph only when immutable graph reference actually changed
        val graph = state.graph
        if (graph != null && graph !== renderedGraphRef) {
            val prevCore = renderedGraphRef?.core?.tag
            val isNewCore = prevCore == null || !prevCore.equals(graph.core.tag, ignoreCase = true)
            val animate = isNewCore && renderedGraphRef != null
            renderedGraphRef = graph
            b.constellationCanvas.bindGraph(graph, animateWarp = animate)

            b.hudCoreTitle.text = graph.core.displayTitle
            b.hudCoreTelemetry.text = ctx.getString(
                R.string.tag_constellation_hud_telemetry,
                graph.exploredSatelliteCount,
                graph.satellites.size,
                graph.fogSatelliteCount,
            )
        }

        // 3. Sonar Fog Radar Button State (only rebuild ripple drawable on actual toggle)
        b.constellationCanvas.setFogHighlightActive(state.fogHighlightActive)
        if (renderedFogActive != state.fogHighlightActive) {
            renderedFogActive = state.fogHighlightActive
            b.btnSonarIcon.imageTintList = ColorStateList.valueOf(
                if (state.fogHighlightActive) 0xFFFDE047.toInt() else 0xD9F8FAFC.toInt(),
            )
            b.btnSonarGlass.background = ctx.ripple(
                shape(ctx.dpF(999f), if (state.fogHighlightActive) 0x33FDE047 else Color.TRANSPARENT),
                shape(ctx.dpF(999f), Color.WHITE),
            )
        }

        // 4. Warp Trail Breadcrumbs
        renderWarpTrail(b, state.warpTrail, state.soulTags.isNotEmpty())

        // 5. Soul Tags Rail + Bottom Dock Morph (Idle vs Focused Star Inspector)
        renderSoulTags(b, state.soulTags, graph?.core?.tag)
        b.constellationCanvas.setFocusedTag(state.focusedTag, focusCamera = false)
        renderBottomDock(b, state.focusedNode, graph?.core)

        // 6. Dual-Star Fusion Presentation (Clow-Card 3D Reveal -> Tap to Open Works Stream)
        val showCard = state.fusionPresentation == FusionPresentation.CARD_REVEAL &&
            state.fusionState !is FusionFeedState.Idle
        cardBackCallback?.isEnabled = showCard
        when {
            showCard -> {
                b.constellationCanvas.stopSimulation()
                b.fusionCardOverlay.bindFusionState(state.fusionState)
            }
            state.fusionPresentation == FusionPresentation.RESULTS_SHEET &&
                state.fusionState !is FusionFeedState.Idle -> {
                b.fusionCardOverlay.hideImmediately()
                if (isResumed) b.constellationCanvas.startSimulation()
                ConstellationFusionSheet.show(childFragmentManager)
            }
            else -> {
                b.fusionCardOverlay.hideImmediately()
                if (isResumed) b.constellationCanvas.startSimulation()
            }
        }
    }

    private fun renderBottomDock(
        b: FragmentTagConstellationBinding,
        focused: ConstellationNode?,
        core: ConstellationNode?,
    ) {
        val ctx = requireContext()
        val showInspector = focused != null && !focused.isCore
        b.dockIdlePanel.isVisible = !showInspector
        b.dockInspectorPanel.isVisible = showInspector
        if (!showInspector || focused == null) return

        b.inspectorTitle.text = focused.displayTitle
        if (!focused.isExplored) {
            b.inspectorStatusBadge.text = ctx.getString(R.string.tag_constellation_badge_fog)
            b.inspectorStatusBadge.setTextColor(0xFFFDE68A.toInt())
            b.inspectorStatusBadge.background = shape(ctx.dpF(99f), 0x33A855F7, 0x66C084FC, ctx.hairlinePx())
            b.btnInspectorWarp.text = ctx.getString(R.string.tag_constellation_action_clear_fog)
        } else {
            b.inspectorStatusBadge.text = if (focused.isSoulTag) {
                ctx.getString(R.string.tag_constellation_badge_soul)
            } else {
                ctx.getString(R.string.tag_constellation_badge_lit)
            }
            b.inspectorStatusBadge.setTextColor(if (focused.isSoulTag) 0xFFFEF08A.toInt() else 0xFF7DD3FC.toInt())
            b.inspectorStatusBadge.background = shape(
                ctx.dpF(99f),
                if (focused.isSoulTag) 0x26FDE047 else 0x2638BDF8,
                if (focused.isSoulTag) 0x55FDE047 else 0x5538BDF8,
                ctx.hairlinePx(),
            )
            b.btnInspectorWarp.text = ctx.getString(R.string.tag_constellation_action_warp)
        }

        val coStr = ConstellationTagNormalizer.formatCompactCount(focused.coCount)
        val totalStr = ConstellationTagNormalizer.formatCompactCount(focused.workCount)
        b.inspectorMeta.text = buildString {
            if (focused.secondaryLabel != null) {
                append(focused.secondaryLabel)
                append(" · ")
            }
            if (coStr.isNotEmpty()) {
                append(ctx.getString(R.string.tag_constellation_meta_co, coStr))
            }
            if (totalStr.isNotEmpty()) {
                if (isNotEmpty()) append(" · ")
                append(ctx.getString(R.string.tag_constellation_meta_total, totalStr))
            }
        }
        b.btnInspectorFuse.text = if (core != null) {
            ctx.getString(R.string.tag_constellation_action_fuse)
        } else {
            ctx.getString(R.string.tag_constellation_action_fuse)
        }

        val url = focused.primaryPreviewUrl
        if (url != null) {
            glide.load(GlideUtil.getUrl(url))
                .circleCrop()
                .transition(DrawableTransitionOptions.withCrossFade(140))
                .into(b.inspectorThumb)
        } else {
            glide.clear(b.inspectorThumb)
            b.inspectorThumb.setImageDrawable(null)
        }
    }

    private fun renderSoulTags(
        b: FragmentTagConstellationBinding,
        soulTags: List<SoulTag>,
        activeCoreTag: String?,
    ) {
        val sig = "${soulTags.joinToString("|") { it.tag }}#${activeCoreTag.orEmpty()}"
        if (sig == renderedSoulSig) return
        renderedSoulSig = sig

        b.soulTagsSection.isVisible = soulTags.isNotEmpty()
        b.dockIdleHint.isVisible = soulTags.isEmpty()
        b.soulTagsStrip.removeAllViews()
        if (soulTags.isEmpty()) return

        val ctx = requireContext()
        soulTags.take(8).forEach { st ->
            val isCurrent = activeCoreTag != null && activeCoreTag.equals(st.tag, ignoreCase = true)
            val pill = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ctx.dp(6), ctx.dp(4), ctx.dp(9), ctx.dp(4))
                background = ctx.ripple(
                    shape(
                        ctx.dpF(999f),
                        if (isCurrent) 0x2BFDE047 else Color.TRANSPARENT,
                        if (isCurrent) 0x66FDE047 else Color.TRANSPARENT,
                        if (isCurrent) ctx.hairlinePx() else 0,
                    ),
                    shape(ctx.dpF(999f), Color.WHITE),
                )
                isClickable = true
                isFocusable = true
                pressScale(0.95f)
                setOnClickListener { v ->
                    if (!isCurrent) {
                        WitHaptics.confirm(v)
                        model.warpToTag(st.tag, st.previewUrl, st.translatedName)
                    } else {
                        WitHaptics.tick(v)
                    }
                }
            }
            if (!st.previewUrl.isNullOrBlank()) {
                val dot = ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = shape(ctx.dpF(99f), 0xFF1F2B47.toInt())
                    clipToOutline = true
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(v: View, outline: Outline) {
                            outline.setOval(0, 0, v.width, v.height)
                        }
                    }
                }
                glide.load(GlideUtil.getUrl(st.previewUrl)).circleCrop().into(dot)
                pill.addView(dot, LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)).apply { marginEnd = ctx.dp(5) })
            }
            pill.addView(
                ctx.label(
                    st.displayTitle,
                    11.5f,
                    if (isCurrent) 700 else 500,
                    if (isCurrent) 0xFFFEF08A.toInt() else 0xCCF8FAFC.toInt(),
                ).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            b.soulTagsStrip.addView(
                pill,
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(2) },
            )
        }
    }

    private fun renderWarpTrail(
        b: FragmentTagConstellationBinding,
        trail: List<WarpTrailEntry>,
        hasSoulTags: Boolean,
    ) {
        val sig = trail.joinToString(">") { it.tag } + "#$hasSoulTags"
        if (sig == renderedTrailSig) return
        renderedTrailSig = sig

        b.warpTrailScroll.isVisible = trail.size > 1
        b.warpTrailContainer.removeAllViews()
        if (trail.size <= 1) return

        val ctx = requireContext()
        trail.forEachIndexed { idx, entry ->
            val isLast = idx == trail.lastIndex
            val chip = ctx.label(
                entry.displayTitle,
                10.5f,
                if (isLast) 600 else 500,
                if (isLast) 0xE6FFFFFF.toInt() else 0x8CE2E8F0.toInt(),
            ).apply {
                setPadding(ctx.dp(4), ctx.dp(2), ctx.dp(4), ctx.dp(2))
                setShadowLayer(ctx.dpF(6f), 0f, ctx.dpF(1f), 0xB3030612.toInt())
                isClickable = !isLast
                isFocusable = !isLast
                if (!isLast) {
                    background = ctx.ripple(shape(ctx.dpF(999f), Color.TRANSPARENT), shape(ctx.dpF(999f), Color.WHITE))
                    pressScale(0.94f)
                    setOnClickListener { v ->
                        WitHaptics.selection(v)
                        model.warpToTrailIndex(idx)
                    }
                }
            }
            b.warpTrailContainer.addView(chip, LinearLayout.LayoutParams(-2, -2))
            if (!isLast) {
                b.warpTrailContainer.addView(
                    ctx.label("›", 11f, 500, 0x6694A3B8).apply {
                        setPadding(ctx.dp(3), 0, ctx.dp(3), 0)
                    },
                )
            }
        }
        b.warpTrailScroll.post { b.warpTrailScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun renderFusionBanner(
        starA: ConstellationNode?,
        starB: ConstellationNode?,
        locked: Boolean,
    ) {
        val b = binding ?: return
        val ctx = requireContext()
        if (starA == null || starB == null) {
            if (b.fusionLiveBanner.isVisible) {
                b.fusionLiveBanner.animate()
                    .alpha(0f)
                    .setDuration(140L)
                    .withEndAction { b.fusionLiveBanner.isVisible = false }
                    .start()
            }
            return
        }
        b.fusionLiveBanner.text = if (locked) {
            ctx.getString(R.string.tag_constellation_fusion_locked, starA.displayTitle, starB.displayTitle)
        } else {
            ctx.getString(R.string.tag_constellation_fusion_approaching, starA.displayTitle, starB.displayTitle)
        }
        b.fusionLiveBanner.background = shape(
            ctx.dpF(999f),
            if (locked) 0xE6302206.toInt() else 0xD90A1B36.toInt(),
            if (locked) 0xCCFDE047.toInt() else 0x9938BDF8.toInt(),
            ctx.dp(1),
        )
        b.fusionLiveBanner.setTextColor(if (locked) 0xFFFEF08A.toInt() else 0xFFE0F2FE.toInt())
        if (!b.fusionLiveBanner.isVisible) {
            b.fusionLiveBanner.alpha = 0f
            b.fusionLiveBanner.scaleX = 0.92f
            b.fusionLiveBanner.scaleY = 0.92f
            b.fusionLiveBanner.isVisible = true
            b.fusionLiveBanner.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160L).start()
        }
    }

    private fun handleEvent(event: ConstellationEvent) {
        val b = binding ?: return
        val ctx = requireContext()
        when (event) {
            is ConstellationEvent.FogCleared -> {
                b.constellationCanvas.triggerFogRevealVfx(event.tag, focusCamera = event.focusCamera)
                WitHaptics.confirm(b.constellationCanvas)
                showFogCelebrationBanner(
                    ctx.getString(
                        R.string.tag_constellation_fog_cleared_banner,
                        event.displayTitle,
                        event.sessionDiscoveries,
                    ),
                )
            }
            is ConstellationEvent.FusionTriggered -> {
                // Card summoning presentation is driven by uiState.fusionPresentation
            }
            is ConstellationEvent.RequireMaxUpgrade -> {
                showRankUpgradeSheet(TemplateRoute.TAG_CONSTELLATION)
            }
            is ConstellationEvent.ToastMessage -> {
                Common.showToast(ctx.getString(R.string.tag_constellation_channel_saved, event.text))
            }
        }
    }

    private fun showFogCelebrationBanner(text: String) {
        val b = binding ?: return
        fogBannerJob?.cancel()
        b.fogDiscoveryBanner.text = text
        b.fogDiscoveryBanner.alpha = 0f
        b.fogDiscoveryBanner.translationY = -requireContext().dpF(8f)
        b.fogDiscoveryBanner.isVisible = true
        b.fogDiscoveryBanner.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(220L)
            .start()
        fogBannerJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(2_600L)
            binding?.fogDiscoveryBanner?.let { banner ->
                banner.animate()
                    .alpha(0f)
                    .translationY(-requireContext().dpF(6f))
                    .setDuration(220L)
                    .withEndAction { banner.isVisible = false }
                    .start()
            }
        }
    }

    companion object {
        const val ARG_INITIAL_TAG = "constellation_initial_tag"

        fun newInstance(initialTag: String? = null): TagConstellationFragment =
            TagConstellationFragment().apply {
                arguments = Bundle().apply {
                    if (!initialTag.isNullOrBlank()) {
                        putString(ARG_INITIAL_TAG, initialTag.trim())
                    }
                }
            }
    }
}
