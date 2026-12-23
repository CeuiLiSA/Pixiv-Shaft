package ceui.pixiv.ui.publish

import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.core.graphics.ColorUtils
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.pixiv.ui.navigation.DrawerIconCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PublishStudioViewsRobolectricTest {

    private fun themedContext(night: Boolean = false): ContextThemeWrapper {
        val base = RuntimeEnvironment.getApplication()
        val config = Configuration(base.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        return ContextThemeWrapper(base.createConfigurationContext(config), R.style.AppTheme)
    }

    @Test
    fun `drawer icon catalog returns dedicated publish icon`() {
        assertEquals(R.drawable.ic_publish_illust_24, DrawerIconCatalog.iconFor(R.id.nav_publish_illust))
    }

    @Test
    fun `artwork stage measures and transitions cleanly between empty and populated states`() {
        val ctx = themedContext()
        val kit = PublishStudioKit(ctx)
        val stage = PublishArtworkStageView(
            context = ctx,
            kit = kit,
            onAddImages = {},
            onSelectPreview = {},
            onOpenLightbox = {},
            onPromoteCover = {},
            onMoveMedia = { _, _ -> },
            onRemoveMedia = {},
        )

        val widthSpec = MeasureSpec.makeMeasureSpec(1080, MeasureSpec.EXACTLY)
        val heightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

        stage.render(PublishUiState())
        stage.measure(widthSpec, heightSpec)
        stage.layout(0, 0, stage.measuredWidth, stage.measuredHeight)
        assertTrue(stage.measuredHeight > 0)

        val populated = PublishUiState(
            draft = PublishDraftData(
                media = listOf(
                    PublishMediaItem(
                        id = "1",
                        uriString = "content://test/1.jpg",
                        displayName = "1.jpg",
                        mimeType = "image/jpeg",
                        sizeBytes = 650_000L,
                        width = 1200,
                        height = 1200,
                    ),
                    PublishMediaItem(
                        id = "2",
                        uriString = "content://test/2.png",
                        displayName = "2.png",
                        mimeType = "image/png",
                        sizeBytes = 900_000L,
                        width = 1920,
                        height = 1080,
                        error = PublishMediaError.FILE_TOO_LARGE,
                    ),
                ),
            ),
            selectedPreviewIndex = 1,
        )
        stage.render(populated)
        stage.measure(widthSpec, heightSpec)
        stage.layout(0, 0, stage.measuredWidth, stage.measuredHeight)
        assertTrue(stage.measuredHeight > 0)
    }

    @Test
    fun `status overlay renders preparing, uploading, processing, and succeeded states cleanly`() {
        val ctx = themedContext()
        val kit = PublishStudioKit(ctx)
        val overlay = PublishStatusOverlayView(
            context = ctx,
            kit = kit,
            onViewPublished = {},
            onPublishAnother = {},
            onClose = {},
        )

        val wSpec = MeasureSpec.makeMeasureSpec(1080, MeasureSpec.EXACTLY)
        val hSpec = MeasureSpec.makeMeasureSpec(1920, MeasureSpec.EXACTLY)

        overlay.render(PublishUiState(stage = PublishStage.Editing))
        assertEquals(View.GONE, overlay.visibility)

        overlay.render(PublishUiState(stage = PublishStage.Preparing(1, 2)))
        assertEquals(View.VISIBLE, overlay.visibility)
        overlay.measure(wSpec, hSpec)
        overlay.layout(0, 0, 1080, 1920)
        val spinner = findFirstViewOfType<ProgressBar>(overlay)
        assertNotNull(spinner)
        assertEquals(View.VISIBLE, spinner!!.visibility)

        overlay.render(PublishUiState(stage = PublishStage.Uploading(512_000L, 1_024_000L, 50)))
        assertEquals(View.GONE, spinner.visibility)

        overlay.render(PublishUiState(stage = PublishStage.Uploading(1_024_000L, 1_024_000L, 100)))
        assertEquals(View.VISIBLE, spinner.visibility)

        overlay.render(PublishUiState(stage = PublishStage.Processing("ck_abc", 2, 5)))
        assertEquals(View.VISIBLE, spinner.visibility)

        overlay.render(
            PublishUiState(
                draft = PublishDraftData(
                    title = "星海",
                    tags = listOf(PublishTagItem("原创")),
                    workType = PublishWorkType.MANGA,
                ),
                stage = PublishStage.Succeeded(153336169L, null),
            ),
        )
        overlay.measure(wSpec, hSpec)
        overlay.layout(0, 0, 1080, 1920)
        assertTrue(overlay.measuredHeight > 0)
        assertTrue(
            findAllViewsOfType<TextView>(overlay).any {
                it.text.toString() == ctx.getString(R.string.publish_success_subtitle_manga)
            },
        )
    }

    private inline fun <reified T : View> findFirstViewOfType(root: View): T? =
        findAllViewsOfType<T>(root).firstOrNull()

    private inline fun <reified T : View> findAllViewsOfType(root: View): List<T> {
        val result = mutableListOf<T>()
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (current is T) result += current
            if (current is ViewGroup) {
                for (i in 0 until current.childCount) {
                    queue.add(current.getChildAt(i))
                }
            }
        }
        return result
    }

    @Test
    fun `studio kit segments, visibility grid, switch row and success badge lay out cleanly`() {
        val ctx = themedContext()
        val kit = PublishStudioKit(ctx)

        val seg = kit.connectedSegments(
            listOf(
                PublishStudioKit.SegmentOption("全年龄", null),
                PublishStudioKit.SegmentOption("R-18", kit.pink),
                PublishStudioKit.SegmentOption("R-18G", kit.danger),
            ),
        ) {}
        seg.select(1)
        assertFalse(seg.container.getChildAt(0).isSelected)
        assertTrue(seg.container.getChildAt(1).isSelected)

        val vis = kit.visibilityCards(
            listOf(
                PublishStudioKit.VisibilityCardSpec(
                    PublishVisibility.PUBLIC,
                    R.drawable.ic_publish_visibility_public_24,
                    "所有人公开",
                    "所有访客可见",
                ),
                PublishStudioKit.VisibilityCardSpec(
                    PublishVisibility.PRIVATE,
                    R.drawable.ic_publish_visibility_private_24,
                    "私人",
                    "仅自己可见",
                ),
            ),
        ) {}
        vis.select(PublishVisibility.PRIVATE)

        val (row, sw) = kit.connectedSwitchRow(0, 1, "作品评论功能", "允许其他用户评论", {})
        sw.isChecked = true
        assertTrue(sw.isChecked)
        row.measure(MeasureSpec.makeMeasureSpec(900, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        assertTrue(row.measuredHeight > 0)

        val badge = PublishSuccessBadgeView(ctx)
        badge.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        assertTrue(badge.measuredWidth > 0 && badge.measuredHeight > 0)

        // Regression: enabled primary dock button must use a direct GradientDrawable fill inside RippleDrawable
        // (never a fading StateListDrawable whose enterFadeDuration can leave the background invisible).
        val dockBtn = TextView(ctx)
        kit.stylePrimaryDockButton(dockBtn, enabled = true)
        val rippleBg = dockBtn.background as? RippleDrawable
        assertNotNull(rippleBg)
        assertTrue(rippleBg!!.getDrawable(0) is GradientDrawable)
        assertEquals(kit.palette.onPrimary, dockBtn.currentTextColor)
    }

    @Test
    fun `artwork preview mapper handles auto R-18 tag injection, html escaping and multi-page collapse`() {
        assertFalse(PublishArtworkPreviewMapper.shouldCollapseMultiPage(1))
        assertFalse(PublishArtworkPreviewMapper.shouldCollapseMultiPage(2))
        assertTrue(PublishArtworkPreviewMapper.shouldCollapseMultiPage(3))

        val r18Draft = PublishDraftData(
            ageRating = PublishAgeRating.R18,
            tags = listOf(PublishTagItem("オリジナル", "原创")),
        )
        assertEquals(
            listOf("R-18", "オリジナル"),
            PublishArtworkPreviewMapper.displayTags(r18Draft).map { it.name },
        )

        val alreadyTagged = r18Draft.copy(
            tags = listOf(PublishTagItem("r-18"), PublishTagItem("女の子")),
        )
        assertEquals(
            listOf("r-18", "女の子"),
            PublishArtworkPreviewMapper.displayTags(alreadyTagged).map { it.name },
        )

        assertEquals(
            "Line 1<br>&lt;b&gt;safe&lt;/b&gt; &amp; ok",
            PublishArtworkPreviewMapper.captionToHtml("Line 1\r\n<b>safe</b> & ok"),
        )
        assertEquals("—", PublishArtworkPreviewMapper.coverResolutionText(PublishDraftData()))
        assertEquals(R.string.v3_type_illustration, PublishArtworkPreviewMapper.workTypeLabelRes(PublishWorkType.ILLUST))
        assertEquals(R.string.v3_type_manga, PublishArtworkPreviewMapper.workTypeLabelRes(PublishWorkType.MANGA))
    }

    @Test
    fun `artwork v3 preview dialog renders native sections and expands 3P gallery`() {
        val activity = Robolectric.buildActivity(FragmentActivity::class.java).create().start().resume().get()
        activity.setTheme(R.style.AppTheme)

        val draft = PublishDraftData(
            media = listOf(
                PublishMediaItem("m1", "content://test/p1.png", "p1.png", "image/png", 500_000L, 1200, 1600),
                PublishMediaItem("m2", "content://test/p2.jpg", "p2.jpg", "image/jpeg", 400_000L, 1200, 1600),
                PublishMediaItem("m3", "content://test/p3.jpg", "p3.jpg", "image/jpeg", 420_000L, 1200, 1600),
            ),
            title = "星海少女",
            caption = "第一行说明\n第二行说明",
            tags = listOf(PublishTagItem("オリジナル", "原创")),
            workType = PublishWorkType.MANGA,
            ageRating = PublishAgeRating.ALL_AGES,
            aiType = PublishAiType.HUMAN,
            visibility = PublishVisibility.PUBLIC,
            guidelinesAcknowledged = true,
        )

        PublishArtworkPreviewDialog.show(activity.supportFragmentManager, draft)
        activity.supportFragmentManager.executePendingTransactions()
        ShadowLooper.idleMainLooper()

        val dialogFrag = activity.supportFragmentManager
            .findFragmentByTag(PublishArtworkPreviewDialog.TAG) as? PublishArtworkPreviewDialog
        assertNotNull(dialogFrag)

        val root = dialogFrag!!.requireView()
        val rv = root.findViewById<RecyclerView>(R.id.preview_recycler)
        assertNotNull(rv)
        // 3P collapsed: 1 page + Hero + Artist + Description + Tags + Stats + DetailPanel = 7 items
        assertEquals(7, rv.adapter?.itemCount)

        // Layout RV so Page 0 expands overlay stub and Hero (index 1) is bound in viewport
        rv.measure(MeasureSpec.makeMeasureSpec(1080, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(2400, MeasureSpec.EXACTLY))
        rv.layout(0, 0, 1080, 2400)
        val metaType = rv.findViewById<TextView>(R.id.meta_type)
        assertNotNull(metaType)
        assertEquals(activity.getString(R.string.v3_type_manga), metaType!!.text.toString())

        val expandPill = rv.findViewById<View>(R.id.expand_pill)
        assertNotNull(expandPill)
        expandPill.performClick()
        ShadowLooper.idleMainLooper()

        // Expanded: 3 pages + Hero + Artist + Description + Tags + Stats + DetailPanel = 9 items
        assertEquals(9, rv.adapter?.itemCount)
        val topEndPillRow = root.findViewById<ViewGroup>(R.id.top_end_pill_row)
        val collapseSegment = root.findViewById<View>(R.id.collapse_pill)
        val progressSegment = root.findViewById<View>(R.id.page_progress_pill)
        assertEquals(View.VISIBLE, collapseSegment.visibility)
        assertTrue(topEndPillRow.isClickable)
        assertFalse(collapseSegment.isClickable)
        assertEquals(
            activity.getString(R.string.publish_preview_confirm_publish),
            root.findViewById<TextView>(R.id.preview_action_publish_text).text.toString(),
        )

        // Tapping the page indicator ("1 / 3") area inside the expanded pill collapses the gallery.
        root.measure(MeasureSpec.makeMeasureSpec(1080, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(2400, MeasureSpec.EXACTLY))
        root.layout(0, 0, 1080, 2400)
        assertEquals(View.VISIBLE, progressSegment.visibility)
        val progressRect = Rect(0, 0, progressSegment.width, progressSegment.height)
        topEndPillRow.offsetDescendantRectToMyCoords(progressSegment, progressRect)
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, progressRect.exactCenterX(), progressRect.exactCenterY(), 0)
        val up = MotionEvent.obtain(downTime, downTime + 20L, MotionEvent.ACTION_UP, progressRect.exactCenterX(), progressRect.exactCenterY(), 0)
        try {
            assertTrue(topEndPillRow.dispatchTouchEvent(down))
            topEndPillRow.dispatchTouchEvent(up)
        } finally {
            down.recycle()
            up.recycle()
        }
        ShadowLooper.idleMainLooper()

        assertEquals(7, rv.adapter?.itemCount)
        assertFalse(topEndPillRow.isClickable)
        assertFalse(topEndPillRow.hasOnClickListeners())
    }

    @Test
    fun `preview motion math satisfies enter, exit, corner morph and predictive back invariants`() {
        // Enter bounds: starts tucked with rounded corners & transparent scrim, settles full-bleed
        assertEquals(0f, PublishPreviewMotionMath.scrimAlpha(0f, isDark = false, entering = true), 1e-4f)
        assertEquals(0.36f, PublishPreviewMotionMath.scrimAlpha(1f, isDark = false, entering = true), 1e-4f)
        assertEquals(0.56f, PublishPreviewMotionMath.scrimAlpha(1f, isDark = true, entering = true), 1e-4f)

        assertEquals(0f, PublishPreviewMotionMath.surfaceAlpha(0f, entering = true), 1e-4f)
        assertEquals(1f, PublishPreviewMotionMath.surfaceAlpha(0.35f, entering = true), 1e-4f)
        assertEquals(PublishPreviewMotionMath.START_SCALE, PublishPreviewMotionMath.surfaceScale(0f), 1e-4f)
        assertEquals(1f, PublishPreviewMotionMath.surfaceScale(1f), 1e-4f)

        // Rounded corners morph from 28dp -> 0dp smoothly near full-bleed settle
        assertEquals(84f, PublishPreviewMotionMath.surfaceCornerRadiusPx(0f, 84f), 1e-4f)
        assertEquals(84f, PublishPreviewMotionMath.surfaceCornerRadiusPx(0.45f, 84f), 1e-4f)
        assertTrue(PublishPreviewMotionMath.surfaceCornerRadiusPx(0.75f, 84f) in 1f..83f)
        assertEquals(0f, PublishPreviewMotionMath.surfaceCornerRadiusPx(1f, 84f), 1e-4f)

        // Chrome staggers behind surface on enter and dissolves earlier on exit
        assertEquals(0f, PublishPreviewMotionMath.bottomBarAlpha(0.20f, entering = true), 1e-4f)
        assertEquals(1f, PublishPreviewMotionMath.bottomBarAlpha(1f, entering = true), 1e-4f)
        assertTrue(
            PublishPreviewMotionMath.bottomBarAlpha(0.60f, entering = false) <
                PublishPreviewMotionMath.surfaceAlpha(0.60f, entering = false),
        )

        // Anchor pivot stays clamped inside [25%, 75%] of width
        assertEquals(540f, PublishPreviewMotionMath.computePivotX(-1f, 1080f), 1e-3f)
        assertTrue(PublishPreviewMotionMath.computePivotX(0f, 1080f) >= 270f)
        assertTrue(PublishPreviewMotionMath.computePivotX(1080f, 1080f) <= 810f)

        // Predictive back scrubs progress 1.0 -> 0.58 and shifts away from swiped edge
        assertEquals(1f, PublishPreviewMotionMath.predictiveBackProgress(0f), 1e-4f)
        assertEquals(0.58f, PublishPreviewMotionMath.predictiveBackProgress(1f), 1e-4f)
        assertTrue(
            PublishPreviewMotionMath.predictiveBackShiftX(0.5f, BackEventCompat.EDGE_LEFT, 72f) > 0f,
        )
        assertTrue(
            PublishPreviewMotionMath.predictiveBackShiftX(0.5f, BackEventCompat.EDGE_RIGHT, 72f) < 0f,
        )
    }

    @Test
    fun `photo picker policy clamps multi-select to system limit and validates accent luminance`() {
        // Regression: 200 > MediaStore.getPickImagesMaxLimit() (100) must clamp to 100 so Photo Picker never fails
        assertEquals(100, PublishPhotoPickerPolicy.resolveMultiSelectMax(remainingSlots = 200, systemMaxLimit = 100))
        assertEquals(12, PublishPhotoPickerPolicy.resolveMultiSelectMax(remainingSlots = 12, systemMaxLimit = 100))
        assertEquals(2, PublishPhotoPickerPolicy.resolveMultiSelectMax(remainingSlots = 1, systemMaxLimit = 100))

        // Extreme light/dark colors are skipped; standard theme accent converts to opaque unsigned ARGB long
        assertEquals(null, PublishPhotoPickerPolicy.resolveSafeAccentColorLong(Color.WHITE))
        assertEquals(null, PublishPhotoPickerPolicy.resolveSafeAccentColorLong(Color.BLACK))
        assertEquals(0xFF686BDDL, PublishPhotoPickerPolicy.resolveSafeAccentColorLong(0xFF686BDD.toInt()))
    }

    @Test
    fun `missing readiness chips and incomplete publish dock button use destructive style and switch to active when ready`() {
        listOf(false, true).forEach { night ->
            val ctx = themedContext(night = night)
            val kit = PublishStudioKit(ctx)
            val expectedDestructive = kit.destructivePillColors()

            // Destructive contrast must meet WCAG AA >= 4.5:1 on the composited fill in both light & dark modes
            assertTrue(
                ColorUtils.calculateContrast(expectedDestructive.text, expectedDestructive.fill) >= 4.5,
            )

            // Readiness issue chip uses destructive fill & text (not theme primary)
            val chip = kit.readinessIssueChip("添加插画") {}
            val chipRipple = chip.background as? RippleDrawable
            assertNotNull(chipRipple)
            val chipBg = chipRipple!!.getDrawable(0) as? GradientDrawable
            assertNotNull(chipBg)
            assertEquals(expectedDestructive.fill, chipBg!!.color?.defaultColor)
            assertEquals(expectedDestructive.text, chip.currentTextColor)
            assertNotEquals(kit.palette.textAccent, chip.currentTextColor)

            // Publish dock button starts destructive when items are missing
            val dockBtn = TextView(ctx)
            kit.stylePrimaryDockButton(dockBtn, PublishStudioKit.DockPrimaryButtonStyle.DESTRUCTIVE)
            val destructiveBg = (dockBtn.background as? RippleDrawable)?.getDrawable(0) as? GradientDrawable
            assertNotNull(destructiveBg)
            assertEquals(expectedDestructive.fill, destructiveBg!!.color?.defaultColor)
            assertEquals(expectedDestructive.text, dockBtn.currentTextColor)

            // Transitions to active solid theme primary once all required items are satisfied
            kit.stylePrimaryDockButton(dockBtn, PublishStudioKit.DockPrimaryButtonStyle.ACTIVE)
            val activeBg = (dockBtn.background as? RippleDrawable)?.getDrawable(0) as? GradientDrawable
            assertNotNull(activeBg)
            assertEquals(kit.palette.primary, activeBg!!.color?.defaultColor)
            assertEquals(kit.palette.onPrimary, dockBtn.currentTextColor)

            // Pending media inspection uses neutral muted surface instead of destructive red
            kit.stylePrimaryDockButton(dockBtn, PublishStudioKit.DockPrimaryButtonStyle.PENDING)
            val pendingBg = (dockBtn.background as? RippleDrawable)?.getDrawable(0) as? GradientDrawable
            assertNotNull(pendingBg)
            assertNotEquals(expectedDestructive.fill, pendingBg!!.color?.defaultColor)
            assertNotEquals(kit.palette.primary, pendingBg.color?.defaultColor)

            // Boolean overload maps false -> destructive, true -> active
            kit.stylePrimaryDockButton(dockBtn, enabled = false)
            assertEquals(expectedDestructive.text, dockBtn.currentTextColor)
            kit.stylePrimaryDockButton(dockBtn, enabled = true)
            assertEquals(kit.palette.onPrimary, dockBtn.currentTextColor)
        }

        // State-to-style resolution table: missing -> destructive, ready/retry -> active, inspecting -> pending
        val missingState = PublishUiState()
        assertEquals(
            PublishStudioKit.DockPrimaryButtonStyle.DESTRUCTIVE,
            PublishStudioKit.resolveDockButtonStyle(missingState.isReadyToPublish, missingState.issues.isNotEmpty()),
        )

        val validDraft = PublishDraftData(
            media = listOf(
                PublishMediaItem("1", "content://test/1.png", "1.png", "image/png", 500_000L, 1000, 1000),
            ),
            title = "星空",
            tags = listOf(PublishTagItem("原创")),
            guidelinesAcknowledged = true,
        )
        val readyState = PublishUiState(draft = validDraft)
        assertEquals(
            PublishStudioKit.DockPrimaryButtonStyle.ACTIVE,
            PublishStudioKit.resolveDockButtonStyle(readyState.isReadyToPublish, readyState.issues.isNotEmpty()),
        )

        val retryState = PublishUiState(draft = validDraft, stage = PublishStage.Failed("network"))
        assertEquals(
            PublishStudioKit.DockPrimaryButtonStyle.ACTIVE,
            PublishStudioKit.resolveDockButtonStyle(retryState.isReadyToPublish, retryState.issues.isNotEmpty()),
        )

        val inspectingState = PublishUiState(draft = validDraft, inspectingMediaCount = 1)
        assertEquals(
            PublishStudioKit.DockPrimaryButtonStyle.PENDING,
            PublishStudioKit.resolveDockButtonStyle(inspectingState.isReadyToPublish, inspectingState.issues.isNotEmpty()),
        )
    }
}
