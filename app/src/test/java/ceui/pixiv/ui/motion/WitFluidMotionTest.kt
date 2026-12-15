package ceui.pixiv.ui.motion

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.UActivity
import ceui.lisa.activities.UserActivityV3
import ceui.lisa.utils.Settings
import ceui.pixiv.feeds.host.ShaftFeedHost
import ceui.pixiv.ui.navigation.WitPageTransitions
import ceui.pixiv.ui.search.SearchMotionHelper
import ceui.pixiv.ui.v3.V3FilterPillBar
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogView
import ceui.pixiv.witstudio.motion.WitGlidingSegmentLayout
import ceui.pixiv.witstudio.motion.WitMorphPillView
import ceui.pixiv.witstudio.motion.WitStaggerReveal
import ceui.pixiv.witstudio.theme.V3Palette
import java.time.Duration
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class WitFluidMotionTest {

    @Before
    fun setUp() {
        resetDynamicAnimationHandler()
    }

    @After
    fun tearDown() {
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(64))
        resetDynamicAnimationHandler()
    }

    /**
     * Robolectric resets `Choreographer` across test methods, but AndroidX's static
     * `AnimationHandler.sAnimatorHandler` ThreadLocal caches the first test's Choreographer
     * instance unless cleared, causing subsequent tests' `SpringAnimation`s to post to a dead
     * Choreographer and never tick.
     */
    private fun resetDynamicAnimationHandler() {
        runCatching {
            val field = Class.forName("androidx.dynamicanimation.animation.AnimationHandler")
                .getDeclaredField("sAnimatorHandler")
            field.isAccessible = true
            (field.get(null) as? ThreadLocal<*>)?.remove()
        }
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

    @Test
    fun `WitStaggerReveal applies pre-draw initial pose, cascades, settles, and cancels cleanly`() {
        val ctx = themedContext()
        val container = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val children = List(4) { idx ->
            View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(400, 120)
                container.addView(this)
                tag = idx
            }
        }
        container.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        container.layout(0, 0, 400, 800)
        val initialPivotX = children[0].pivotX
        val initialPivotY = children[0].pivotY

        var finished = false
        val handle = WitStaggerReveal.playOnNextPreDraw(
            container = container,
            motionEnabledProvider = { true },
            onFinished = { finished = true },
        )
        assertTrue(handle.isActive)

        // Dispatch pre-draw -> frame 0 pose must be applied immediately so cards never flash un-animated,
        // with staggered vertical displacement growing down the reading order.
        container.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(0f, children[0].alpha, 0.01f)
        assertEquals(200f, children[0].pivotX, 0.01f)
        assertEquals(0f, children[0].pivotY, 0.01f)
        assertTrue(children[0].translationY > 10f)
        assertTrue(children[0].scaleX < 0.99f)
        assertTrue(children[3].translationY > children[0].translationY)

        // Settle completely -> every card must reset cleanly to identity (including pivot).
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
        assertTrue(finished)
        assertFalse(handle.isActive)
        for (c in children) {
            assertEquals(1f, c.alpha, 0.001f)
            assertEquals(0f, c.translationY, 0.001f)
            assertEquals(1f, c.scaleX, 0.001f)
            assertEquals(1f, c.scaleY, 0.001f)
            assertEquals("Settled reveal must restore initial pivotX", initialPivotX, c.pivotX, 0.01f)
            assertEquals("Settled reveal must restore initial pivotY", initialPivotY, c.pivotY, 0.01f)
        }

        // Mid-flight cancel immediately resets all transforms and pivot.
        val cancelHandle = WitStaggerReveal.playOnNextPreDraw(container, motionEnabledProvider = { true })
        container.viewTreeObserver.dispatchOnPreDraw()
        assertTrue(children[0].translationY > 10f)
        assertEquals(200f, children[0].pivotX, 0.01f)
        assertEquals(0f, children[0].pivotY, 0.01f)
        cancelHandle.cancel(resetViews = true)
        assertFalse(cancelHandle.isActive)
        for (c in children) {
            assertEquals(1f, c.alpha, 0.001f)
            assertEquals(0f, c.translationY, 0.001f)
            assertEquals(1f, c.scaleX, 0.001f)
            assertEquals("Cancelled reveal must restore initial pivotX", initialPivotX, c.pivotX, 0.01f)
            assertEquals("Cancelled reveal must restore initial pivotY", initialPivotY, c.pivotY, 0.01f)
        }
    }

    @Test
    fun `WitStaggerReveal respects reduced motion with zero view mutation`() {
        val ctx = themedContext()
        val container = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val child = View(ctx).also {
            container.addView(it, LinearLayout.LayoutParams(400, 120))
        }
        container.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        container.layout(0, 0, 400, 400)

        var finished = false
        val handle = WitStaggerReveal.playOnNextPreDraw(
            container = container,
            motionEnabledProvider = { false },
            onFinished = { finished = true },
        )
        assertTrue(finished)
        assertFalse(handle.isActive)
        assertEquals(1f, child.alpha, 0.001f)
        assertEquals(0f, child.translationY, 0.001f)
    }

    @Test
    fun `WitMorphPillView never inflates a wrap_content FrameLayout under AT_MOST viewport height`() {
        val ctx = themedContext(dark = true)
        val headerHost = FrameLayout(ctx)
        val morphPill = WitMorphPillView(ctx, defaultHeightDp = 52f)
        val headerRow = View(ctx)
        val tabsRow = View(ctx)

        // Intentionally use MATCH_PARENT on morphPill to verify onMeasure guards against inflation.
        headerHost.addView(
            morphPill,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        headerHost.addView(headerRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 52))

        val chrome = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(headerHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(tabsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 48))
        }

        morphPill.isVisible = true
        chrome.measure(
            View.MeasureSpec.makeMeasureSpec(412, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.AT_MOST),
        )
        chrome.layout(0, 0, 412, chrome.measuredHeight)

        assertEquals("headerHost must stay 52px, never explode to 2400px", 52, headerHost.height)
        assertEquals("Sibling tabs row must keep full 48px height", 48, tabsRow.height)
        assertEquals(100, chrome.height)

        val palette = V3Palette.from(ctx)
        morphPill.configurePalette(
            browseFill = Color.DKGRAY,
            searchFill = Color.GRAY,
            browseStroke = palette.cardHairline,
            searchStroke = palette.alpha30,
            glow = palette.primary,
            sheen = palette.textAccent,
            dark = true,
            strokePx = 1f,
        )
        val bmp = Bitmap.createBitmap(412, 52, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        try {
            morphPill.render(RectF(56f, 8f, 356f, 44f), RectF(12f, 7f, 340f, 45f), 0.5f, entering = true, isRtl = false)
            morphPill.draw(canvas)
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun `V3FilterPillBar glides selection highlight smoothly with spring and honors reduced motion`() {
        val ctx = themedContext()
        val bar = V3FilterPillBar(
            context = ctx,
            labels = listOf("全部", "评论", "点赞", "关注"),
        ) {}
        bar.motionEnabledProvider = { true }
        bar.measure(
            View.MeasureSpec.makeMeasureSpec(412, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.AT_MOST),
        )
        bar.layout(0, 0, 412, bar.measuredHeight)

        bar.select(0)
        val initialBounds = bar.activePillBoundsForTest()
        assertTrue("Selected pill bounds must be positive", initialBounds.width() > 20f)

        bar.select(2)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        val targetBounds = bar.activePillBoundsForTest()
        assertTrue("Gliding pill should travel right to tab 2", targetBounds.left > initialBounds.right)

        // Reduced motion snaps immediately without waiting for spring ticks.
        bar.motionEnabledProvider = { false }
        bar.select(0)
        val snapped = bar.activePillBoundsForTest()
        assertEquals(initialBounds.left, snapped.left, 1f)
    }

    @Test
    fun `V3FilterPillBar rapid mid-flight A-B-C taps reset abandoned chip text colors to idle`() {
        val ctx = themedContext()
        val palette = V3Palette.from(ctx)
        val idleColor = androidx.core.content.ContextCompat.getColor(ctx, R.color.v3_text_2)
        val activeColor = palette.textAccent

        val bar = V3FilterPillBar(
            context = ctx,
            labels = listOf("全部", "评论", "点赞", "关注"),
        ) {}
        bar.motionEnabledProvider = { true }
        bar.measure(
            View.MeasureSpec.makeMeasureSpec(412, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.AT_MOST),
        )
        bar.layout(0, 0, 412, bar.measuredHeight)

        val chips = collectDescendants(bar, TextView::class.java)
        assertEquals(4, chips.size)

        bar.select(0)
        assertEquals(activeColor, chips[0].currentTextColor)

        // Start 0 -> 1 glide, interrupt mid-flight with 2, then let spring settle.
        bar.select(1)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(64))
        bar.select(2)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(700))

        assertEquals("Abandoned chip 0 must return to idle text color", idleColor, chips[0].currentTextColor)
        assertEquals("Intermediate chip 1 must return to idle text color", idleColor, chips[1].currentTextColor)
        assertEquals("Final chip 2 must settle at active text color", activeColor, chips[2].currentTextColor)
        assertEquals("Untouched chip 3 must stay idle", idleColor, chips[3].currentTextColor)
    }

    @Test
    fun `ShaftFeedHost animateFeedReveal resets cards immediately on cancel`() {
        val ctx = themedContext()
        val rv = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                    val v = TextView(parent.context).apply {
                        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 140)
                        text = "Card"
                    }
                    return object : RecyclerView.ViewHolder(v) {}
                }

                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit

                override fun getItemCount(): Int = 3
            }
        }
        rv.measure(
            View.MeasureSpec.makeMeasureSpec(412, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        rv.layout(0, 0, 412, 600)
        assertEquals(3, rv.childCount)

        val handle = ShaftFeedHost.animateFeedReveal(rv, isFullSwap = false)
        rv.viewTreeObserver.dispatchOnPreDraw()
        assertTrue(rv.getChildAt(0).translationY > 5f)
        handle.cancel(resetViews = true)
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            assertEquals(1f, child.alpha, 0.001f)
            assertEquals(0f, child.translationY, 0.001f)
            assertEquals(1f, child.scaleX, 0.001f)
        }
    }

    @Test
    fun `WitStaggerReveal HORIZONTAL_RAIL_CONFIG offsets translationX respecting RTL and resets cleanly`() {
        for (rtl in listOf(false, true)) {
            val ctx = themedContext(rtl = rtl)
            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            }
            val cards = List(3) {
                View(ctx).also { container.addView(it, LinearLayout.LayoutParams(120, 160)) }
            }
            container.measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
            )
            container.layout(0, 0, 400, 200)

            val handle = WitStaggerReveal.playOnNextPreDraw(
                container = container,
                config = WitStaggerReveal.HORIZONTAL_RAIL_CONFIG,
                motionEnabledProvider = { true },
            )
            container.viewTreeObserver.dispatchOnPreDraw()
            val tx = cards[0].translationX
            if (rtl) {
                assertTrue("RTL horizontal rail should start offset toward negative X (was $tx)", tx < -8f)
            } else {
                assertTrue("LTR horizontal rail should start offset toward positive X (was $tx)", tx > 8f)
            }
            handle.cancel(resetViews = true)
            for (c in cards) {
                assertEquals(0f, c.translationX, 0.001f)
                assertEquals(0f, c.translationY, 0.001f)
                assertEquals(1f, c.alpha, 0.001f)
            }
        }
    }

    @Test
    fun `WitGlidingSegmentLayout snaps initial selection, glides on switch, and draws without crash`() {
        val ctx = themedContext()
        val segment = WitGlidingSegmentLayout(ctx).apply {
            configureGlidingPill(
                fillColor = Color.WHITE,
                strokeColor = Color.LTGRAY,
                strokeWidthPx = 1f,
                cornerRadiusPx = 14f,
            )
        }
        val tab0 = TextView(ctx).apply {
            text = "公开"
            isSelected = true
        }
        val tab1 = TextView(ctx).apply {
            text = "悄悄"
            isSelected = false
        }
        segment.addView(tab0, LinearLayout.LayoutParams(120, 44))
        segment.addView(tab1, LinearLayout.LayoutParams(120, 44))
        segment.measure(
            View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(44, View.MeasureSpec.EXACTLY),
        )
        segment.layout(0, 0, 240, 44)
        segment.syncSelection(animate = false)

        val firstBounds = RectF()
        assertTrue(segment.currentPillBoundsForTest(firstBounds))
        assertEquals(0f, firstBounds.left, 1f)
        assertEquals(120f, firstBounds.right, 1f)

        tab0.isSelected = false
        tab1.isSelected = true
        segment.syncSelection(animate = true)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(600))

        val secondBounds = RectF()
        assertTrue(segment.currentPillBoundsForTest(secondBounds))
        assertEquals(120f, secondBounds.left, 1f)
        assertEquals(240f, secondBounds.right, 1f)

        val bmp = Bitmap.createBitmap(240, 44, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        try {
            segment.draw(canvas)
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun `WitDialog attaches spring entrance card and cleans up transforms on dismiss`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.AppTheme)
        val dialog = WitDialog.MessageDialogBuilder(activity)
            .setTitle("Test Title")
            .setMessage("Test Body")
            .addAction("Cancel") { d, _ -> d.dismiss() }
            .addAction("OK") { d, _ -> d.dismiss() }
            .create()

        dialog.show()
        val card = findDescendant(dialog.window!!.decorView, WitDialogView::class.java)
        assertNotNull("WitDialogView should be attached inside dialog window", card)

        card!!.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.AT_MOST),
        )
        card.layout(0, 0, 320, card.measuredHeight.coerceAtLeast(100))
        card.viewTreeObserver.dispatchOnPreDraw()

        // Frame 0 pre-draw pose applied before first paint.
        assertEquals(0f, card.alpha, 0.01f)
        assertTrue(card.scaleX < 0.95f)
        assertTrue(card.translationY > 5f)

        // Settle or dismiss must restore identity cleanly.
        dialog.dismiss()
        assertEquals(1f, card.alpha, 0.001f)
        assertEquals(1f, card.scaleX, 0.001f)
        assertEquals(1f, card.scaleY, 0.001f)
        assertEquals(0f, card.translationY, 0.001f)
    }

    @Test
    fun `SearchMotionHelper handles clear button, hint dropdown, inline notice, and search bar entrance`() {
        val ctx = themedContext()
        val clearBtn = View(ctx).apply { visibility = View.INVISIBLE }
        SearchMotionHelper.animateClearButton(clearBtn, true, View.INVISIBLE) { false }
        assertEquals(View.VISIBLE, clearBtn.visibility)
        assertEquals(1f, clearBtn.alpha, 0.001f)

        SearchMotionHelper.animateClearButton(clearBtn, false, View.INVISIBLE) { false }
        assertEquals(View.INVISIBLE, clearBtn.visibility)

        val hintList = View(ctx).apply { visibility = View.GONE }
        var hiddenCalls = 0
        SearchMotionHelper.animateHintDropdown(hintList, true, null) { false }
        assertEquals(View.VISIBLE, hintList.visibility)
        SearchMotionHelper.animateHintDropdown(hintList, false, { hiddenCalls++ }) { false }
        assertEquals(View.GONE, hintList.visibility)
        assertEquals(1, hiddenCalls)

        // Inline notice hides synchronously even when motion is enabled so filter checks never race.
        val notice = TextView(ctx).apply { visibility = View.GONE }
        SearchMotionHelper.showInlineNotice(notice, true) { true }
        assertEquals(View.VISIBLE, notice.visibility)
        SearchMotionHelper.showInlineNotice(notice, false) { true }
        assertEquals(View.GONE, notice.visibility)
        assertEquals(1f, notice.alpha, 0.001f)
        assertEquals(0f, notice.translationY, 0.001f)

        // Search bar entrance pre-draw & cancel reset.
        val searchBar = TextView(ctx)
        val moreAction = TextView(ctx)
        searchBar.layout(0, 0, 300, 44)
        moreAction.layout(308, 0, 360, 44)
        val entrance = SearchMotionHelper.animateSearchBarEntrance(searchBar, moreAction) { true }
        assertTrue(entrance.isActive)
        searchBar.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(0f, searchBar.alpha, 0.01f)
        assertTrue(searchBar.scaleX < 0.98f)
        entrance.cancel(resetViews = true)
        assertFalse(entrance.isActive)
        assertEquals(1f, searchBar.alpha, 0.001f)
        assertEquals(1f, searchBar.scaleX, 0.001f)
        assertEquals(1f, moreAction.alpha, 0.001f)
        assertEquals(0f, moreAction.translationX, 0.001f)

        // Duplicate hide emissions mid-fade-out must not restart the hide timer, and clearViewMotion
        // must clear the target-visibility tag so subsequent animations re-arm deterministically.
        SearchMotionHelper.animateClearButton(clearBtn, true, View.INVISIBLE) { true }
        assertEquals(View.VISIBLE, clearBtn.visibility)
        SearchMotionHelper.animateClearButton(clearBtn, false, View.INVISIBLE) { true }
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(48))
        SearchMotionHelper.animateClearButton(clearBtn, false, View.INVISIBLE) { true }
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(90))
        assertEquals("Duplicate hide must not extend 120ms fade-out beyond 138ms", View.INVISIBLE, clearBtn.visibility)

        SearchMotionHelper.animateHintDropdown(hintList, true, null) { true }
        assertEquals(View.VISIBLE, hintList.visibility)
        SearchMotionHelper.animateHintDropdown(hintList, false, null) { true }
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(60))
        SearchMotionHelper.animateHintDropdown(hintList, false, null) { true }
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        assertEquals("Duplicate dropdown hide must not extend 140ms fade-out beyond 160ms", View.GONE, hintList.visibility)

        SearchMotionHelper.clearViewMotion(clearBtn, hintList)
        assertNull(clearBtn.getTag(ceui.pixiv.witstudio.R.id.wit_motion_target_visible))
        assertNull(hintList.getTag(ceui.pixiv.witstudio.R.id.wit_motion_target_visible))
    }

    @Test
    fun `WitPageTransitions selects open anims safely and skips recreation, reduced motion, and special hosts`() {
        val regular = Robolectric.buildActivity(Activity::class.java).setup().get()
        regular.setTheme(R.style.AppTheme)

        // Default open & symmetric close transitions -> depth push
        assertEquals(
            R.anim.wit_page_open_enter to R.anim.wit_page_open_exit,
            WitPageTransitions.resolveOpenAnimPair(regular, savedInstanceState = null) { true },
        )
        assertEquals(
            R.anim.wit_page_close_enter to R.anim.wit_page_close_exit,
            WitPageTransitions.resolveCloseAnimPair(regular) { true },
        )

        // Modal style -> modal rise & symmetric modal settle
        regular.intent = Intent().putExtra(WitPageTransitions.EXTRA_TRANSITION_STYLE, WitPageTransitions.STYLE_MODAL)
        assertEquals(
            R.anim.wit_page_modal_enter to R.anim.wit_page_modal_exit_behind,
            WitPageTransitions.resolveOpenAnimPair(regular, savedInstanceState = null) { true },
        )
        assertEquals(
            R.anim.wit_page_modal_close_enter to R.anim.wit_page_modal_close_exit,
            WitPageTransitions.resolveCloseAnimPair(regular) { true },
        )

        // Origin reveal -> must NOT override ActivityOptions.makeClipRevealAnimation on OPEN,
        // and MUST supply symmetric spatial depth retract on CLOSE
        regular.intent = Intent().putExtra(WitPageTransitions.EXTRA_TRANSITION_STYLE, WitPageTransitions.STYLE_ORIGIN_REVEAL)
        assertNull(WitPageTransitions.resolveOpenAnimPair(regular, savedInstanceState = null) { true })
        assertEquals(
            R.anim.wit_origin_close_enter to R.anim.wit_origin_close_exit,
            WitPageTransitions.resolveCloseAnimPair(regular) { true },
        )

        // Opt-out style -> skipped for both open and close
        regular.intent = Intent().putExtra(WitPageTransitions.EXTRA_TRANSITION_STYLE, WitPageTransitions.STYLE_NONE)
        assertNull(WitPageTransitions.resolveOpenAnimPair(regular, savedInstanceState = null) { true })
        assertNull(WitPageTransitions.resolveCloseAnimPair(regular) { true })

        // Recreation (savedInstanceState != null) skips OPEN replay, keeps CLOSE registered;
        // reduced motion skips both.
        regular.intent = Intent()
        assertNull(WitPageTransitions.resolveOpenAnimPair(regular, savedInstanceState = Bundle()) { true })
        assertEquals(
            R.anim.wit_page_close_enter to R.anim.wit_page_close_exit,
            WitPageTransitions.resolveCloseAnimPair(regular) { true },
        )
        assertNull(WitPageTransitions.resolveOpenAnimPair(regular, savedInstanceState = null) { false })
        assertNull(WitPageTransitions.resolveCloseAnimPair(regular) { false })

        // Special hosts (translucent image viewer, launcher, trampoline) -> skipped
        val translucent = Robolectric.buildActivity(Activity::class.java).setup().get()
        translucent.setTheme(R.style.ImageViewerTheme)
        assertNull(WitPageTransitions.resolveOpenAnimPair(translucent, savedInstanceState = null) { true })
        assertNull(WitPageTransitions.resolveCloseAnimPair(translucent) { true })

        // Detached / zero-size origin view degrades cleanly without throwing
        val detached = View(regular)
        assertNull(WitPageTransitions.buildOriginRevealOptions(detached) { true })
        assertNull(WitPageTransitions.buildOriginRevealOptions(null) { true })

        // Trampoline forwarding downgrades STYLE_ORIGIN_REVEAL (cannot forward ActivityOptions)
        // to STYLE_DEFAULT while keeping modal / opt-out / default intact.
        assertEquals(
            WitPageTransitions.STYLE_DEFAULT,
            WitPageTransitions.resolveTrampolineForwardedStyle(
                Intent().putExtra(WitPageTransitions.EXTRA_TRANSITION_STYLE, WitPageTransitions.STYLE_ORIGIN_REVEAL),
            ),
        )
        assertEquals(
            WitPageTransitions.STYLE_MODAL,
            WitPageTransitions.resolveTrampolineForwardedStyle(
                Intent().putExtra(WitPageTransitions.EXTRA_TRANSITION_STYLE, WitPageTransitions.STYLE_MODAL),
            ),
        )
        assertEquals(
            WitPageTransitions.STYLE_NONE,
            WitPageTransitions.resolveTrampolineForwardedStyle(
                Intent().putExtra(WitPageTransitions.EXTRA_TRANSITION_STYLE, WitPageTransitions.STYLE_NONE),
            ),
        )
        assertEquals(
            WitPageTransitions.STYLE_DEFAULT,
            WitPageTransitions.resolveTrampolineForwardedStyle(null),
        )
    }

    @Test
    fun `UActivity targetClass bypasses trampoline directly to UserActivityV3 when Artwork V3 is enabled`() {
        val prev = Shaft.sSettings
        try {
            Shaft.sSettings = Settings().apply { isUseArtworkV3 = true }
            assertEquals(UserActivityV3::class.java, UActivity.targetClass())

            Shaft.sSettings = Settings().apply { isUseArtworkV3 = false }
            assertEquals(UActivity::class.java, UActivity.targetClass())
        } finally {
            Shaft.sSettings = prev
        }
    }

    private fun <T : View> findDescendant(root: View, clazz: Class<T>): T? {
        if (clazz.isInstance(root)) return clazz.cast(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findDescendant(root.getChildAt(i), clazz)
                if (found != null) return found
            }
        }
        return null
    }

    private fun <T : View> collectDescendants(root: View, clazz: Class<T>): List<T> {
        val out = ArrayList<T>()
        fun walk(v: View) {
            if (clazz.isInstance(v)) out.add(clazz.cast(v)!!)
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    walk(v.getChildAt(i))
                }
            }
        }
        walk(root)
        return out
    }
}
