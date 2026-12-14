package ceui.pixiv.ui.artlist

import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.databinding.FragmentArtlistsBinding
import ceui.pixiv.witstudio.theme.V3Palette
import java.time.Duration
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ArtlistSearchTransitionTest {

    @After
    fun tearDown() {
        // Let androidx.dynamicanimation.AnimationHandler flush any cancelled callback slots
        // before Robolectric resets the Looper between test methods.
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(64))
    }

    private fun themedContext(dark: Boolean = false, rtl: Boolean = false): ContextThemeWrapper {
        val app = RuntimeEnvironment.getApplication()
        val cfg = Configuration(app.resources.configuration).apply {
            densityDpi = 160
            uiMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        return ContextThemeWrapper(app.createConfigurationContext(cfg), R.style.AppTheme).also {
            if (rtl) {
                it.resources.configuration.setLayoutDirection(Locale.forLanguageTag("ar"))
            }
        }
    }

    private fun inflateAndLayoutBinding(
        dark: Boolean = false,
        widthPx: Int = 412,
        heightPx: Int = 860,
        rtl: Boolean = false,
    ): Pair<FragmentArtlistsBinding, V3Palette> {
        val ctx = themedContext(dark = dark, rtl = rtl)
        val binding = FragmentArtlistsBinding.inflate(LayoutInflater.from(ctx))
        if (rtl) {
            binding.root.layoutDirection = View.LAYOUT_DIRECTION_RTL
            binding.topHeaderHost.layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val palette = V3Palette.from(ctx)
        binding.topSearchContainer.isVisible = true
        binding.topBellHost.isVisible = true
        binding.topBellHost.addView(View(ctx), FrameLayout.LayoutParams(48, 48))
        binding.topSearchPill.background = ColorDrawable(Color.LTGRAY)
        binding.searchInputPill.background = ColorDrawable(Color.DKGRAY)
        binding.artlistFilters.addView(View(ctx), FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 48))
        binding.artlistSubFilters.isVisible = true
        binding.artlistSubFilters.addView(View(ctx), FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 44))
        binding.createDockGlass.isVisible = true

        // Seed search landing children (prompt card + recent header + wrap layout with chips)
        binding.artlistSearchPanelInner.addView(TextView(ctx).apply { text = "Prompt" })
        binding.artlistSearchPanelInner.addView(TextView(ctx).apply { text = "Recent" })
        val wrap = ArtlistWrapLayout(ctx, hGapPx = 8, vGapPx = 8)
        repeat(4) { idx ->
            wrap.addView(TextView(ctx).apply { text = "Tag $idx" })
        }
        binding.artlistSearchPanelInner.addView(wrap)

        layoutRoot(binding.root, widthPx, heightPx)
        return binding to palette
    }

    private fun layoutRoot(root: View, widthPx: Int = 412, heightPx: Int = 860) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, widthPx, heightPx)
    }

    private fun dispatchPreDrawAndSettle(root: View) {
        layoutRoot(root)
        // Dispatch up to two pre-draw passes (in case WitScrollEdgeBlurView expanded anchorHeightPx once).
        repeat(3) {
            root.viewTreeObserver.dispatchOnPreDraw()
            layoutRoot(root)
        }
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(1200))
    }

    @Test
    fun `motion math enforces exact endpoints, asymmetric veil vs content staging, and monotonic predictive back`() {
        // Endpoints have zero glow/sheen and unity stroke breath for seamless drawable handoff.
        assertEquals(0f, ArtlistSearchMotionMath.focusAuraAlpha(0f, entering = true, isDark = false), 0.0001f)
        assertEquals(0f, ArtlistSearchMotionMath.focusAuraAlpha(1f, entering = true, isDark = false), 0.0001f)
        assertTrue(ArtlistSearchMotionMath.focusAuraAlpha(0.6f, entering = true, isDark = false) > 0.05f)
        assertEquals(0f, ArtlistSearchMotionMath.focusAuraAlpha(0.6f, entering = false, isDark = false), 0.0001f)

        assertTrue(ArtlistSearchMotionMath.sheenProgress(0f, entering = true) < 0f)
        assertTrue(ArtlistSearchMotionMath.sheenProgress(1f, entering = true) < 0f)
        assertTrue(ArtlistSearchMotionMath.sheenProgress(0.5f, entering = true) in 0.3f..0.7f)
        assertTrue(ArtlistSearchMotionMath.sheenProgress(0.5f, entering = false) < 0f)

        assertEquals(1f, ArtlistSearchMotionMath.strokeBreathFactor(0f), 0.0001f)
        assertEquals(1f, ArtlistSearchMotionMath.strokeBreathFactor(1f), 0.0001f)
        assertTrue(ArtlistSearchMotionMath.strokeBreathFactor(0.5f) > 1.4f)

        val baseIconScale = 17f / 18f
        assertEquals(baseIconScale, ArtlistSearchMotionMath.magnifierPulseScale(0f, baseIconScale), 0.0001f)
        assertEquals(1f, ArtlistSearchMotionMath.magnifierPulseScale(1f, baseIconScale), 0.0001f)
        assertTrue(ArtlistSearchMotionMath.magnifierPulseScale(0.55f, baseIconScale) > 1.02f)

        // Asymmetric enter: veil leads incoming cards, and chips stagger monotonically.
        val enterVeil = ArtlistSearchMotionMath.asymmetricVeilAlpha(0.28f, entering = true)
        val enterCard0 = ArtlistSearchMotionMath.asymmetricPanelContentAlpha(0.28f, entering = true, staggerIndex = 0)
        val enterCard3 = ArtlistSearchMotionMath.asymmetricPanelContentAlpha(0.28f, entering = true, staggerIndex = 3)
        assertTrue("Veil ($enterVeil) should establish ahead of prompt card ($enterCard0)", enterVeil > enterCard0)
        assertTrue("Earlier stagger slot ($enterCard0) should lead later chip ($enterCard3)", enterCard0 >= enterCard3)

        // Asymmetric exit: search cards clear completely before the veil finishes lifting,
        // and the veil melts smoothly over a generous window before reaching 0 cleanly ahead of settle.
        val exitCard = ArtlistSearchMotionMath.asymmetricPanelContentAlpha(0.55f, entering = false, staggerIndex = 0)
        val exitVeilMid = ArtlistSearchMotionMath.asymmetricVeilAlpha(0.55f, entering = false)
        val exitVeilLate = ArtlistSearchMotionMath.asymmetricVeilAlpha(0.20f, entering = false)
        assertEquals(0f, exitCard, 0.0001f)
        assertTrue("Veil ($exitVeilMid) should remain substantial after content cleared", exitVeilMid > 0.45f)
        assertTrue("Veil ($exitVeilLate) should still dissolve softly at p=0.20 instead of slamming off", exitVeilLate in 0.05f..0.25f)
        assertEquals(0f, ArtlistSearchMotionMath.asymmetricVeilAlpha(0.03f, entering = false), 0.0001f)

        // Direction-aware Browse chrome curve: tabs clear on Enter and unfurl smoothly mid-Exit.
        val enterTabsMid = ArtlistSearchMotionMath.browseChromeVisibility(0.45f, entering = true, 0.44f, 0.92f, 0.18f)
        val exitTabsMid = ArtlistSearchMotionMath.browseChromeVisibility(0.45f, entering = false, 0.44f, 0.92f, 0.18f)
        assertEquals(0f, enterTabsMid, 0.0001f)
        assertTrue("Browse tabs ($exitTabsMid) must already be visibly unfurling at mid-exit p=0.45", exitTabsMid > 0.65f)

        // Staggered Browse card exit wave: card 0 leads card 1 leads card 2, all settle cleanly at p=0.
        val c0a = ArtlistSearchMotionMath.browseCardExitAlpha(0.50f, cardIndex = 0)
        val c1a = ArtlistSearchMotionMath.browseCardExitAlpha(0.50f, cardIndex = 1)
        val c2a = ArtlistSearchMotionMath.browseCardExitAlpha(0.50f, cardIndex = 2)
        assertTrue("Card 0 ($c0a) should lead card 1 ($c1a) and card 2 ($c2a)", c0a > c1a && c1a > c2a)
        assertEquals(1f, ArtlistSearchMotionMath.browseCardExitAlpha(0f, cardIndex = 3), 0.0001f)
        assertEquals(0f, ArtlistSearchMotionMath.browseCardExitOffsetFactor(0f, cardIndex = 3), 0.0001f)
        assertEquals(1f, ArtlistSearchMotionMath.browseCardExitOffsetFactor(1f, cardIndex = 0), 0.0001f)

        // Hairline softens away mid-flight and returns at Browse rest.
        assertEquals(1f, ArtlistSearchMotionMath.chromeHairlineMultiplier(0f, keepInSearch = false), 0.0001f)
        assertEquals(0f, ArtlistSearchMotionMath.chromeHairlineMultiplier(0.5f, keepInSearch = false), 0.0001f)
        assertEquals(1f, ArtlistSearchMotionMath.chromeHairlineMultiplier(1f, keepInSearch = true), 0.0001f)

        // Predictive back scrub strictly decreases from 1.0 down to 0.44.
        assertEquals(1f, ArtlistSearchMotionMath.predictiveBackScrubProgress(0f), 0.0001f)
        assertEquals(0.44f, ArtlistSearchMotionMath.predictiveBackScrubProgress(1f), 0.0001f)
        var prev = 1.1f
        for (step in 0..10) {
            val v = ArtlistSearchMotionMath.predictiveBackScrubProgress(step / 10f)
            assertTrue("Predictive back scrub must decrease monotonically", v < prev)
            prev = v
        }

        // Circle-to-pill interpolation preserves circular minimum width even under spring overshoot.
        val circle = RectF(260f, 8f, 296f, 44f) // 36x36 narrow-screen icon circle
        val full = RectF(12f, 7f, 250f, 45f)
        val out = RectF()
        for (p in listOf(-0.04f, 0f, 0.5f, 1f, 1.03f)) {
            ArtlistSearchMotionMath.interpolatePillRect(circle, full, p, out)
            assertTrue("Capsule width (${out.width()}) must never shrink below height (${out.height()}) at p=$p", out.width() >= out.height() - 0.01f)
        }
    }

    @Test
    fun `morph pill view draws cleanly across day night rtl circle-to-pill and overshoot`() {
        for (dark in listOf(false, true)) {
            val ctx = themedContext(dark = dark)
            val palette = V3Palette.from(ctx)
            val view = ArtlistSearchMorphPillView(ctx).apply {
                configurePalette(
                    browseFill = Color.LTGRAY,
                    searchFill = Color.GRAY,
                    browseStroke = palette.cardHairline,
                    searchStroke = palette.alpha30,
                    glow = palette.primary,
                    sheen = if (dark) palette.textAccent else Color.WHITE,
                    dark = dark,
                    strokePx = 1f,
                )
                measure(
                    View.MeasureSpec.makeMeasureSpec(412, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(52, View.MeasureSpec.EXACTLY),
                )
                layout(0, 0, 412, 52)
            }

            val cases = listOf(
                RectF(56f, 8f, 356f, 44f) to RectF(12f, 7f, 340f, 45f), // normal phone
                RectF(316f, 8f, 352f, 44f) to RectF(12f, 7f, 340f, 45f), // narrow 36x36 circle -> full pill
            )
            val bmp = Bitmap.createBitmap(412, 52, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            try {
                for ((browse, search) in cases) {
                    for (rtl in listOf(false, true)) {
                        for (entering in listOf(true, false)) {
                            for (p in listOf(0f, 0.35f, 0.65f, 1f, 1.02f)) {
                                view.render(browse, search, p, entering = entering, isRtl = rtl)
                                view.draw(canvas)
                            }
                        }
                    }
                }
            } finally {
                bmp.recycle()
            }
        }
    }

    @Test
    fun `enter and exit search choreography runs cleanly and restores all steady-state views`() {
        val (binding, palette) = inflateAndLayoutBinding()
        val controller = ArtlistSearchTransitionController(binding, palette, motionEnabledProvider = { true })

        val browseBg = binding.topSearchPill.background
        val searchBg = binding.searchInputPill.background

        controller.snapTo(searching = false, picking = false, showLanding = false, dockShouldShowInBrowse = true)
        assertTrue(binding.topHeaderRow.isVisible)
        assertFalse(binding.topSearchBarRow.isVisible)
        assertTrue(binding.artlistFilters.isVisible)
        assertFalse(binding.artlistSearchPanel.isVisible)

        // 1. Animate Browse -> Search
        var enterSettled = false
        controller.animateToSearch(
            showLanding = true,
            dockWasVisible = true,
            currentSubFilterCollapsePx = 0f,
            onSettled = { enterSettled = true },
        )
        assertTrue(controller.isTransitioning)
        assertTrue(binding.topSearchBarRow.isVisible)
        assertTrue(binding.artlistSearchPanel.isVisible)

        // Dispatch pre-draw passes (allowing WitScrollEdgeBlurView silent anchor expansion) to launch spring
        repeat(2) {
            layoutRoot(binding.root)
            binding.root.viewTreeObserver.dispatchOnPreDraw()
        }
        controller.applyProgressForTest(0.5f)
        // Re-layout while morphPillView is VISIBLE: top_header_host MUST stay at 52dp and NEVER
        // expand to viewport height and crush artlistFilters / artlistSubFilters to height=0.
        layoutRoot(binding.root)
        assertTrue(controller.morphPillViewForTest().isVisible)
        assertEquals("morphPillView must not inflate wrap_content topHeaderHost", 52, binding.topHeaderHost.height)
        assertEquals("Tabs row must keep its exact laid-out height during flight", 48, binding.artlistFilters.height)
        assertEquals("Sub-filters row must keep its exact laid-out height during flight", 44, binding.artlistSubFilters.height)
        assertTrue("topChromeContainer must stay compact, not expand to viewport", binding.topChromeContainer.height < 200)
        assertNull("Browse pill bg should be detached while morph overlay draws", binding.topSearchPill.background)
        assertNull("Search pill bg should be detached while morph overlay draws", binding.searchInputPill.background)
        assertTrue("Feed should recede gently in depth", binding.feedRoot.root.scaleX < 0.99f)
        assertTrue("Tabs should glide cleanly without empty-rect clipBounds", binding.artlistFilters.translationY < 0f)
        assertNull("Tabs must not use HWUI-stalling clipBounds during flight", binding.artlistFilters.clipBounds)
        assertTrue("Magnifier icon should be gliding from browse toward search", binding.searchLeadingIcon.alpha == 1f)
        assertEquals(
            "Search input text must track magnifier translationX so icon never overlaps leading character",
            binding.searchLeadingIcon.translationX,
            binding.searchInputEdit.translationX,
            0.01f,
        )
        assertEquals(0f, binding.topSearchIcon.alpha, 0.001f)

        // Let spring finish
        dispatchPreDrawAndSettle(binding.root)
        assertTrue("Enter transition must invoke onSettled", enterSettled)
        assertFalse(controller.isActive)
        assertFalse(controller.morphPillViewForTest().isVisible)
        assertFalse(binding.topHeaderRow.isVisible)
        assertTrue(binding.topSearchBarRow.isVisible)
        assertFalse(binding.artlistFilters.isVisible)
        assertTrue(binding.artlistSearchPanel.isVisible)
        assertFalse(binding.createDockGlass.isVisible)
        assertEquals(browseBg, binding.topSearchPill.background)
        assertEquals(searchBg, binding.searchInputPill.background)
        assertEquals(1f, binding.feedRoot.root.scaleX, 0.001f)
        assertEquals(0f, binding.feedRoot.root.translationY, 0.001f)
        assertEquals(-1, binding.topScrollEdge.visualAnchorHeightPx)
        assertNull(binding.artlistFilters.clipBounds)

        // 2. Animate Search -> Browse and verify tabs, sub-filters, and Browse cards stagger cleanly mid-exit
        val cardViews = ArrayList<View>(3)
        binding.feedRoot.feedListView.layoutManager = LinearLayoutManager(binding.root.context)
        binding.feedRoot.feedListView.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val card = View(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 180)
                }
                cardViews.add(card)
                return object : RecyclerView.ViewHolder(card) {}
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit

            override fun getItemCount(): Int = 3
        }
        layoutRoot(binding.root)
        assertEquals(3, binding.feedRoot.feedListView.childCount)
        var exitSettled = false
        binding.artlistSubFilters.isVisible = true
        controller.animateToBrowse(
            wasShowingLanding = true,
            showBrowseSubFilters = true,
            dockShouldShowInBrowse = true,
            feedWillReload = false,
            onSettled = { exitSettled = true },
        )
        repeat(2) {
            layoutRoot(binding.root)
            binding.root.viewTreeObserver.dispatchOnPreDraw()
        }
        controller.applyProgressForTest(0.42f)
        // Re-layout mid-exit with morphPillView VISIBLE: tabs & sub-filters MUST stay laid out and visible!
        layoutRoot(binding.root)
        assertEquals("topHeaderHost must stay 52dp mid-exit", 52, binding.topHeaderHost.height)
        assertEquals("Tabs must remain 48dp tall mid-exit", 48, binding.artlistFilters.height)
        assertEquals("Sub-filters must remain 44dp tall mid-exit", 44, binding.artlistSubFilters.height)
        assertTrue("Tabs must already be visible mid-exit (alpha=${binding.artlistFilters.alpha})", binding.artlistFilters.alpha > 0.65f)
        assertNull("Tabs must not be hidden by clipBounds mid-exit", binding.artlistFilters.clipBounds)
        assertTrue("Sub-filters must already be visible mid-exit (alpha=${binding.artlistSubFilters.alpha})", binding.artlistSubFilters.alpha > 0.55f)
        assertTrue(
            "Visible Browse cards should cascade smoothly on exit (${cardViews[0].alpha} > ${cardViews[2].alpha})",
            cardViews[0].alpha > cardViews[2].alpha && cardViews[2].translationY > 0f,
        )
        dispatchPreDrawAndSettle(binding.root)

        assertTrue("Exit transition must invoke onSettled", exitSettled)
        assertFalse(controller.isActive)
        for (card in cardViews) {
            assertEquals("Card alpha must reset to 1f on settle", 1f, card.alpha, 0.001f)
            assertEquals("Card translationY must reset to 0f on settle", 0f, card.translationY, 0.001f)
            assertEquals("Card scaleX must reset to 1f on settle", 1f, card.scaleX, 0.001f)
        }
        assertTrue(binding.topHeaderRow.isVisible)
        assertFalse(binding.topSearchBarRow.isVisible)
        assertTrue(binding.artlistFilters.isVisible)
        assertFalse(binding.artlistSearchPanel.isVisible)
        assertTrue(binding.createDockGlass.isVisible)
        assertEquals(1f, binding.createDockGlass.alpha, 0.001f)
        assertEquals(1f, binding.createDockGlass.scaleX, 0.001f)
        assertEquals(0f, binding.artlistFilters.translationY, 0.001f)
        assertEquals(1f, binding.artlistFilters.alpha, 0.001f)
        assertEquals(browseBg, binding.topSearchPill.background)
        assertEquals(searchBg, binding.searchInputPill.background)
        assertEquals(-1, binding.topScrollEdge.visualAnchorHeightPx)

        controller.destroy()
    }

    @Test
    fun `mid-flight reversal and predictive back scrub cancel and commit cleanly`() {
        val (binding, palette) = inflateAndLayoutBinding()
        val controller = ArtlistSearchTransitionController(binding, palette, motionEnabledProvider = { true })
        controller.snapTo(searching = false, picking = false, showLanding = false, dockShouldShowInBrowse = true)

        // Mid-flight Enter -> immediate Cancel reversal
        var reversedExitSettled = false
        controller.animateToSearch(
            showLanding = true,
            dockWasVisible = true,
            currentSubFilterCollapsePx = 0f,
        )
        repeat(2) {
            layoutRoot(binding.root)
            binding.root.viewTreeObserver.dispatchOnPreDraw()
        }
        controller.applyProgressForTest(0.45f)

        controller.animateToBrowse(
            wasShowingLanding = true,
            showBrowseSubFilters = true,
            dockShouldShowInBrowse = true,
            feedWillReload = false,
            onSettled = { reversedExitSettled = true },
        )
        dispatchPreDrawAndSettle(binding.root)
        assertTrue(reversedExitSettled)
        assertFalse(controller.isActive)
        assertTrue(binding.topHeaderRow.isVisible)
        assertFalse(binding.topSearchBarRow.isVisible)
        assertNotNull(binding.topSearchPill.background)

        // Predictive back: scrub then CANCEL -> springs cleanly back to Search
        controller.snapTo(searching = true, picking = false, showLanding = true, dockShouldShowInBrowse = true)
        controller.onBackStarted(wasShowingLanding = true, showBrowseSubFilters = true, dockShouldShowInBrowse = true)
        layoutRoot(binding.root)
        repeat(2) {
            binding.root.viewTreeObserver.dispatchOnPreDraw()
            layoutRoot(binding.root)
        }
        controller.onBackProgressed(0.7f)
        assertTrue(controller.isScrubbingBack)
        assertTrue("Scrubbed progress (${controller.currentProgress}) must move below 0.8", controller.currentProgress < 0.8f)
        assertTrue(controller.morphPillViewForTest().isVisible)

        var restoredSearch = false
        controller.onBackCancelled { restoredSearch = true }
        dispatchPreDrawAndSettle(binding.root)
        assertTrue(restoredSearch)
        assertFalse(controller.isActive)
        assertTrue(binding.topSearchBarRow.isVisible)
        assertFalse(binding.topHeaderRow.isVisible)
        assertTrue(binding.artlistSearchPanel.isVisible)

        // Predictive back: scrub then COMMIT -> springs cleanly to Browse
        controller.onBackStarted(wasShowingLanding = true, showBrowseSubFilters = true, dockShouldShowInBrowse = true)
        layoutRoot(binding.root)
        repeat(2) {
            binding.root.viewTreeObserver.dispatchOnPreDraw()
            layoutRoot(binding.root)
        }
        controller.onBackProgressed(0.6f)
        var committedBrowse = false
        controller.animateToBrowse(
            wasShowingLanding = true,
            showBrowseSubFilters = true,
            dockShouldShowInBrowse = true,
            feedWillReload = false,
            onSettled = { committedBrowse = true },
        )
        dispatchPreDrawAndSettle(binding.root)
        assertTrue(committedBrowse)
        assertFalse(controller.isActive)
        assertTrue(binding.topHeaderRow.isVisible)
        assertFalse(binding.topSearchBarRow.isVisible)
        assertFalse(binding.artlistSearchPanel.isVisible)

        controller.destroy()
    }

    @Test
    fun `reduced motion snaps immediately and destroy mid-flight cleans up safely`() {
        val (binding, palette) = inflateAndLayoutBinding(dark = true, rtl = true)
        val reducedController = ArtlistSearchTransitionController(binding, palette, motionEnabledProvider = { false })

        var enterDone = false
        reducedController.animateToSearch(
            showLanding = true,
            dockWasVisible = true,
            currentSubFilterCollapsePx = 0f,
            onSettled = { enterDone = true },
        )
        assertTrue(enterDone)
        assertFalse(reducedController.isActive)
        assertTrue(binding.topSearchBarRow.isVisible)
        assertFalse(binding.topHeaderRow.isVisible)
        assertTrue(binding.artlistSearchPanel.isVisible)

        reducedController.animateClearButtonVisibility(true)
        assertTrue(binding.searchClearBtn.isVisible)
        reducedController.animateLandingPanelVisibility(false)
        assertFalse(binding.artlistSearchPanel.isVisible)

        var exitDone = false
        reducedController.animateToBrowse(
            wasShowingLanding = false,
            showBrowseSubFilters = true,
            dockShouldShowInBrowse = true,
            feedWillReload = true,
            onSettled = { exitDone = true },
        )
        assertTrue(exitDone)
        assertFalse(reducedController.isActive)
        assertTrue(binding.topHeaderRow.isVisible)
        assertFalse(binding.topSearchBarRow.isVisible)
        reducedController.destroy()

        // Destroy while actively mid-flight restores backgrounds & detaches morph overlay cleanly.
        val (binding2, palette2) = inflateAndLayoutBinding()
        val liveController = ArtlistSearchTransitionController(binding2, palette2, motionEnabledProvider = { true })
        val origBrowseBg = binding2.topSearchPill.background
        liveController.animateToSearch(showLanding = true, dockWasVisible = true, currentSubFilterCollapsePx = 0f)
        repeat(2) {
            layoutRoot(binding2.root)
            binding2.root.viewTreeObserver.dispatchOnPreDraw()
        }
        assertNull("Pill bg should be detached mid-flight before destroy", binding2.topSearchPill.background)
        liveController.destroy()

        assertEquals(origBrowseBg, binding2.topSearchPill.background)
        assertNull(liveController.morphPillViewForTest().parent)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(64))
    }
}
