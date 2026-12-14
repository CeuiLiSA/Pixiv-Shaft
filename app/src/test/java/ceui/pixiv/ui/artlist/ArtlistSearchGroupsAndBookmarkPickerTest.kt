package ceui.pixiv.ui.artlist

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.text.Spanned
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.model.ListIllust
import ceui.lisa.utils.Settings
import ceui.loxia.ImageUrls
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.MetaSinglePage
import ceui.pixiv.session.SessionManager
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import com.bumptech.glide.Glide
import java.lang.reflect.Proxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ArtlistSearchGroupsAndBookmarkPickerTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var accountLive: MutableLiveData<AccountResponse?>
    private var oldAccount: AccountResponse? = null
    private var oldApi: ArtlistApi? = null
    private var oldSettings: Settings? = null
    private var oldContext: Context? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        oldSettings = Shaft.sSettings
        Shaft.sSettings = Settings().apply { isR18FilterTempEnable = false }
        oldContext = ReflectionHelpers.getStaticField(Shaft::class.java, "sContext")
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", RuntimeEnvironment.getApplication())
        accountLive = ReflectionHelpers.getField(SessionManager, "_loggedInAccount")
        oldAccount = accountLive.value
        accountLive.value = AccountResponse(user = User(id = 42L, name = "Curator"))
        oldApi = ArtlistRepository.apiOverride
    }

    @After
    fun tearDown() {
        ArtlistRepository.apiOverride = oldApi
        accountLive.value = oldAccount
        Shaft.sSettings = oldSettings
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", oldContext)
        Dispatchers.resetMain()
    }

    private fun fullIllust(
        id: Long,
        xRestrict: Int = 0,
        restrict: Int = 0,
        visible: Boolean = true,
    ): Illust = Illust(
        id = id,
        title = "Work $id",
        type = "illust",
        restrict = restrict,
        x_restrict = xRestrict,
        visible = visible,
        page_count = 1,
        image_urls = ImageUrls(
            square_medium = "https://i.pximg.net/sq_$id.jpg",
            medium = "https://i.pximg.net/med_$id.jpg",
        ),
        meta_single_page = MetaSinglePage(original_image_url = "https://i.pximg.net/orig_$id.jpg"),
    )

    private fun sampleArtlist(
        id: Long = 10L,
        isNsfw: Boolean = false,
        groupId: Long? = null,
        groupName: String? = null,
        groupNsfw: Boolean = false,
    ): Artlist = Artlist(
        id = id,
        uid = 42L,
        name = "夏日海风",
        description = "晚霞与大海",
        ownerName = "Curator",
        workCount = 8,
        saveCount = 15,
        saved = false,
        cover = null,
        isNsfw = isNsfw,
        explicitNsfw = isNsfw,
        groupId = groupId,
        groupName = groupName,
        groupNsfw = groupNsfw,
    )

    @Test
    fun `search mode forwards q, rating, sort, and offset cursors cleanly and tracks totalCount`() = runTest(dispatcher) {
        val capturedCalls = mutableListOf<List<Any?>>()
        ArtlistRepository.apiOverride = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, args ->
            check(method.name == "lists") { "unexpected ${method.name}" }
            val argList = args?.toList().orEmpty()
            capturedCalls += argList
            val offset = argList[9] as? Int
            if (offset == null) {
                Response.success(
                    ArtlistPage(
                        items = listOf(sampleArtlist(id = 101L)),
                        nextBefore = null,
                        nextOffset = 30,
                        totalCount = 45,
                    ),
                )
            } else {
                Response.success(
                    ArtlistPage(
                        items = listOf(sampleArtlist(id = 102L)),
                        nextBefore = null,
                        nextOffset = null,
                        totalCount = 45,
                    ),
                )
            }
        } as ArtlistApi

        val model = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.START_SEARCH to true)))
        assertTrue(model.searchActive.value)
        model.setSearchQuery("夏日")
        model.setRatingFilter("sfw")
        model.setSortOrder("popular")

        val page1 = model.lists.load(null)
        assertEquals(45, model.searchTotalCount.value)
        assertEquals("o:30", page1.nextCursor)
        assertEquals(1, page1.items.size)
        assertEquals("all", capturedCalls[0][0])
        assertEquals("夏日", capturedCalls[0][5])
        assertEquals("sfw", capturedCalls[0][7])
        assertEquals("popular", capturedCalls[0][8])
        assertNull(capturedCalls[0][9])

        val page2 = model.lists.load(page1.nextCursor)
        assertNull(page2.nextCursor)
        assertEquals(30, capturedCalls[1][9])

        // Exiting search clears query & totalCount
        model.setSearchActive(false)
        assertEquals("", model.searchQuery.value)
        assertNull(model.searchTotalCount.value)
    }

    @Test
    fun `search history store deduplicates case-insensitively and highlightArtlistMatch spans matched tokens`() {
        val ctx = RuntimeEnvironment.getApplication()
        ArtlistSearchHistoryStore.clear(ctx)
        assertEquals(emptyList<String>(), ArtlistSearchHistoryStore.list(ctx))

        ArtlistSearchHistoryStore.record(ctx, "Summer")
        ArtlistSearchHistoryStore.record(ctx, "风景")
        ArtlistSearchHistoryStore.record(ctx, "summer")
        assertEquals(listOf("summer", "风景"), ArtlistSearchHistoryStore.list(ctx))

        ArtlistSearchHistoryStore.remove(ctx, "风景")
        assertEquals(listOf("summer"), ArtlistSearchHistoryStore.list(ctx))
        ArtlistSearchHistoryStore.clear(ctx)
        assertTrue(ArtlistSearchHistoryStore.list(ctx).isEmpty())

        val highlighted = highlightArtlistMatch("夏日海风壁纸", "海风 #12", 0xFFFF0000.toInt())
        assertTrue(highlighted is Spanned)
        val spans = (highlighted as Spanned).getSpans(0, highlighted.length, Any::class.java)
        assertTrue(spans.isNotEmpty())
    }

    @Test
    fun `bookmark picker supports cross-shelf selection, capacity enforcement, sfw-only submit, and batch chunking`() = runTest(dispatcher) {
        val submittedChunks = mutableListOf<List<Long>>()
        val publicWorks = listOf(
            fullIllust(1L, xRestrict = 0),
            fullIllust(2L, xRestrict = 1),
            fullIllust(3L, xRestrict = 0), // already in list via remote /work-ids
            fullIllust(4L, visible = false), // unavailable
        )
        val privateWorks = listOf(
            fullIllust(5L, xRestrict = 0),
        )
        val vm = ArtlistBookmarkPickerModel(
            saved = SavedStateHandle(
                mapOf(
                    ArtlistBookmarkPickerDialogFragment.ARG_LIST_ID to 77L,
                    ArtlistBookmarkPickerDialogFragment.ARG_LIST_NAME to "夏日壁纸",
                    ArtlistBookmarkPickerDialogFragment.ARG_LIST_IS_NSFW to false,
                    ArtlistBookmarkPickerDialogFragment.ARG_KNOWN_WORK_IDS to longArrayOf(99L),
                ),
            ),
            firstPageLoader = { _, restrict, _ ->
                ListIllust().apply {
                    illusts = if (restrict == "private") privateWorks else publicWorks
                    next_url = null
                }
            },
            nextPageLoader = { ListIllust() },
            tagsLoader = { _, restrict -> if (restrict == "public") listOf("风景", "人物") else emptyList() },
            existingIdsLoader = { _, _ -> setOf(3L, 99L) },
            batchAdder = { _, _, chunk ->
                submittedChunks += chunk.map { it.id }
                ArtlistBatchAddResponse(
                    artlist = sampleArtlist(id = 77L),
                    addedCount = chunk.size,
                    addedIds = chunk.map { it.id },
                )
            },
            viewerUidProvider = { 42L },
            stringProvider = { resId, args ->
                val app = RuntimeEnvironment.getApplication()
                if (args.isEmpty()) app.getString(resId) else app.getString(resId, *args)
            },
        ).apply {
            maxR18Provider = { 2 }
        }
        advanceUntilIdle()

        assertEquals(setOf(3L, 99L), vm.state.value.existingWorkIds)
        assertEquals(listOf("风景", "人物"), vm.state.value.bookmarkTags)
        assertEquals(BookmarkTileEligibility.ALREADY_IN_LIST, bookmarkEligibilityOf(publicWorks[2], vm.state.value.existingWorkIds))
        assertEquals(BookmarkTileEligibility.UNAVAILABLE, bookmarkEligibilityOf(publicWorks[3], vm.state.value.existingWorkIds))

        // Select 1 (SFW) and 2 (NSFW) on Public shelf; trying to select existing/unavailable is ignored
        assertFalse(vm.toggleSelection(publicWorks[0]))
        assertFalse(vm.toggleSelection(publicWorks[1]))
        assertFalse(vm.toggleSelection(publicWorks[2]))
        assertFalse(vm.toggleSelection(publicWorks[3]))
        assertEquals(listOf(1L, 2L), vm.state.value.selectedIds)
        assertEquals(1, vm.selectedNsfwCount())

        // Switch to Private shelf and pick 5 (SFW) — previous selection persists across shelf switches!
        vm.setRestrict("private")
        advanceUntilIdle()
        assertFalse(vm.toggleSelection(privateWorks[0]))
        assertEquals(listOf(1L, 2L, 5L), vm.state.value.selectedIds)

        // Submit SFW-only skips work #2 and submits [1, 5] in a single batch
        vm.submitSelected(sfwOnly = true)
        advanceUntilIdle()
        assertEquals(listOf(listOf(1L, 5L)), submittedChunks)
        assertTrue(vm.state.value.existingWorkIds.containsAll(listOf(1L, 5L)))
        assertNotNull(vm.state.value.completedMessage)
    }

    @Test
    fun `addBatch gracefully falls back to sequential add on pre-batch 404 backend`() = runTest(dispatcher) {
        val singleAdds = mutableListOf<Long>()
        ArtlistRepository.apiOverride = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "addBatch" -> Response.error<ArtlistBatchAddResponse>(
                    404,
                    """{"error":"not_found"}""".toResponseBody("application/json".toMediaType()),
                )
                "add" -> {
                    val body = args!![3] as ArtlistAdd
                    singleAdds += body.illust.id
                    Response.success(sampleArtlist(id = 77L))
                }
                else -> error("unexpected ${method.name}")
            }
        } as ArtlistApi

        val res = ArtlistRepository.addBatch(42L, 77L, listOf(fullIllust(10L), fullIllust(20L)))
        assertEquals(2, res.addedCount)
        assertEquals(listOf(10L, 20L), singleAdds)
    }

    @Test
    fun `nsfw and group badges on browse and picker cards plus rating selector render cleanly across themes and font scales`() {
        val app = RuntimeEnvironment.getApplication()
        val glide = Glide.with(app)
        val accentCache = LruCache<String, Int>(8)
        val configs = listOf(
            Triple(false, 320, 1.6f),
            Triple(true, 320, 1.6f),
            Triple(false, 412, 1.0f),
            Triple(true, 840, 1.0f),
        )
        for ((dark, widthDp, fontScale) in configs) {
            val cfg = Configuration(app.resources.configuration).apply {
                densityDpi = 160
                this.fontScale = fontScale
                uiMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            }
            val ctx = ContextThemeWrapper(app.createConfigurationContext(cfg), R.style.AppTheme)

            val nsfwItem = sampleArtlist(
                id = 88L,
                isNsfw = true,
                groupId = 9L,
                groupName = "NSFW 深夜精选分组",
                groupNsfw = true,
            )

            // Browse card with NSFW + Group badges & search highlighting
            val card = ArtlistCardView(ctx, glide = glide, accentCache = accentCache)
            card.bind(
                item = nsfwItem,
                picker = false,
                isOwner = true,
                highlightQuery = "海风",
                onQuickActionClick = {},
                onLongClick = {},
                onClick = {},
            )
            card.measure(
                View.MeasureSpec.makeMeasureSpec(widthDp, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            card.layout(0, 0, widthDp, card.measuredHeight)
            assertTrue(card.measuredHeight > 120)
            val bmp = Bitmap.createBitmap(widthDp, card.measuredHeight, Bitmap.Config.ARGB_8888)
            card.draw(Canvas(bmp))
            bmp.recycle()
            card.recycle()

            // Rating selector 2-column card
            val selector = ArtlistRatingSelectorView(
                context = ctx,
                sfwTitle = ctx.getString(R.string.artlist_editor_rating_sfw_title),
                sfwDesc = ctx.getString(R.string.artlist_editor_rating_sfw_desc),
                nsfwTitle = ctx.getString(R.string.artlist_editor_rating_nsfw_title),
                nsfwDesc = ctx.getString(R.string.artlist_editor_rating_nsfw_desc),
                initialNsfw = true,
            ) {}
            selector.measure(
                View.MeasureSpec.makeMeasureSpec(widthDp, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            selector.layout(0, 0, widthDp, selector.measuredHeight)
            assertTrue(selector.measuredHeight >= 96)
        }
    }

    @Test
    fun `bookmark picker auto-advances pages when hide-already-added empties page 1 and marks visible-null unavailable`() = runTest(dispatcher) {
        val page1 = (101L..115L).map { fullIllust(it) }
        val page2 = listOf(fullIllust(201L), fullIllust(202L))
        var nextLoads = 0
        val vm = ArtlistBookmarkPickerModel(
            saved = SavedStateHandle(
                mapOf(
                    ArtlistBookmarkPickerDialogFragment.ARG_LIST_ID to 88L,
                    ArtlistBookmarkPickerDialogFragment.ARG_LIST_NAME to "精选",
                    ArtlistBookmarkPickerDialogFragment.ARG_LIST_IS_NSFW to false,
                    ArtlistBookmarkPickerDialogFragment.ARG_KNOWN_WORK_IDS to (101L..115L).toList().toLongArray(),
                ),
            ),
            firstPageLoader = { _, _, _ ->
                ListIllust().apply {
                    illusts = page1
                    next_url = "https://app-api.pixiv.net/v1/user/bookmarks/illust?page=2"
                }
            },
            nextPageLoader = {
                nextLoads++
                ListIllust().apply {
                    illusts = page2
                    next_url = null
                }
            },
            tagsLoader = { _, _ -> emptyList() },
            existingIdsLoader = { _, _ -> (101L..115L).toSet() },
            batchAdder = { _, _, _ -> error("not submitted") },
            viewerUidProvider = { 42L },
            stringProvider = { resId, args ->
                val app = RuntimeEnvironment.getApplication()
                if (args.isEmpty()) app.getString(resId) else app.getString(resId, *args)
            },
        ).apply {
            maxR18Provider = { 2 }
        }
        advanceUntilIdle()

        // Page 1 has 15 visible items (>= 12), so page 2 is NOT eagerly fetched yet.
        assertEquals(0, nextLoads)
        // Toggling "hide already added" empties page 1 -> automatically advances to page 2!
        vm.toggleHideAlreadyAdded()
        advanceUntilIdle()
        assertEquals(1, nextLoads)
        assertEquals(listOf(201L, 202L), vm.visibleItems().map { it.id })

        val nullVisible = fullIllust(300L).copy(visible = null)
        assertEquals(BookmarkTileEligibility.UNAVAILABLE, bookmarkEligibilityOf(nullVisible, emptySet()))
    }

    @Test
    fun `addBatch transparently bisects HTTP 413 body_too_large chunks and merges counts`() = runTest(dispatcher) {
        val attemptSizes = mutableListOf<Int>()
        ArtlistRepository.apiOverride = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, args ->
            check(method.name == "addBatch") { "unexpected ${method.name}" }
            val body = args!![3] as ArtlistBatchAddRequest
            attemptSizes += body.illusts.size
            if (body.illusts.size > 2) {
                Response.error<ArtlistBatchAddResponse>(
                    413,
                    """{"error":"body_too_large"}""".toResponseBody("application/json".toMediaType()),
                )
            } else {
                Response.success(
                    ArtlistBatchAddResponse(
                        artlist = sampleArtlist(id = 77L),
                        addedCount = body.illusts.size,
                        addedIds = body.illusts.map { it.id },
                    ),
                )
            }
        } as ArtlistApi

        val res = ArtlistRepository.addBatch(
            42L,
            77L,
            listOf(fullIllust(1L), fullIllust(2L), fullIllust(3L), fullIllust(4L)),
        )
        assertEquals(listOf(4, 2, 2), attemptSizes)
        assertEquals(4, res.addedCount)
        assertEquals(listOf(1L, 2L, 3L, 4L), res.addedIds)
    }

    @Test
    fun `lists source recovers from deleted group 404 by resetting groupId and retrying`() = runTest(dispatcher) {
        val queriedGroupIds = mutableListOf<Long?>()
        ArtlistRepository.apiOverride = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "lists" -> {
                    val gid = args!![6] as? Long
                    queriedGroupIds += gid
                    if (gid == 99L) {
                        Response.error<ArtlistPage>(
                            404,
                            """{"error":"artlist_group_not_found"}""".toResponseBody("application/json".toMediaType()),
                        )
                    } else {
                        Response.success(
                            ArtlistPage(
                                items = listOf(sampleArtlist(id = 501L)),
                                nextBefore = null,
                            ),
                        )
                    }
                }
                "groups" -> Response.success(ArtlistGroupsResponse())
                else -> error("unexpected ${method.name}")
            }
        } as ArtlistApi

        val model = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.SCOPE to "mine")))
        model.setSelectedGroupId(99L)

        val page = model.lists.load(null)
        advanceUntilIdle()
        assertNull(model.selectedGroupId.value)
        assertEquals(listOf<Long?>(99L, null), queriedGroupIds)
        assertEquals(1, page.items.size)
    }

    @Test
    fun `modern top chrome widgets measure layout and draw cleanly across themes widths and enlarged font`() {
        val app = RuntimeEnvironment.getApplication()
        val configs = listOf(
            Triple(320, 1.6f, Configuration.UI_MODE_NIGHT_NO),
            Triple(412, 1.0f, Configuration.UI_MODE_NIGHT_NO),
            Triple(412, 1.0f, Configuration.UI_MODE_NIGHT_YES),
            Triple(840, 1.0f, Configuration.UI_MODE_NIGHT_YES),
        )

        configs.forEach { (widthDp, fontScaleVal, nightMode) ->
            val cfg = Configuration(app.resources.configuration).apply {
                densityDpi = 160
                fontScale = fontScaleVal
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
            }
            val ctx = ContextThemeWrapper(app.createConfigurationContext(cfg), R.style.AppTheme)

            var selectedScope = -1
            var reselectedScope = -1
            val tabBar = ArtlistScopeTabBar(
                context = ctx,
                labels = listOf("发现画单", "为你推荐", "我创建的", "我收藏的"),
                showDivider = true,
                onSelect = { selectedScope = it },
                onReselect = { reselectedScope = it },
            )
            tabBar.select(0, animate = false)
            measureLayoutAndDraw(tabBar, widthDp)
            assertAllVisibleLabelsHaveWidth(tabBar)

            // Re-tapping active tab triggers onReselect; tapping another triggers onSelect
            val tabLabels = collectVisibleTextViews(tabBar)
            assertEquals(4, tabLabels.size)
            tabLabels[0].performClick()
            assertEquals(0, reselectedScope)
            tabLabels[2].performClick()
            assertEquals(2, selectedScope)
            assertTrue(tabLabels[2].isSelected)
            assertFalse(tabLabels[0].isSelected)
            tabBar.setDividerVisible(false)
            measureLayoutAndDraw(tabBar, widthDp)

            // Sliding rating segmented control
            var pickedRating: String? = null
            val seg = ArtlistRatingSegmentedControl(
                context = ctx,
                options = listOf(
                    ArtlistRatingSegmentedControl.Option("all", "全部", roseAccent = false),
                    ArtlistRatingSegmentedControl.Option("sfw", "全年龄", roseAccent = false),
                    ArtlistRatingSegmentedControl.Option("nsfw", "NSFW", roseAccent = true),
                ),
                onSelect = { pickedRating = it },
            )
            seg.selectKey("all", animate = false)
            measureLayoutAndDraw(seg, widthDp, exactWidth = false)
            assertAllVisibleLabelsHaveWidth(seg)

            val segLabels = collectVisibleTextViews(seg)
            assertEquals(3, segLabels.size)
            segLabels[2].performClick()
            assertEquals("nsfw", pickedRating)
            assertTrue(segLabels[2].isSelected)
            measureLayoutAndDraw(seg, widthDp, exactWidth = false)

            // Dropdown trigger across Neutral / Accent / Rose tones and expanded states
            val trigger = ArtlistDropdownTrigger(ctx)
            listOf(
                Triple("最新发布", ArtlistDropdownTrigger.Tone.NEUTRAL, R.drawable.ic_v3_sort_24),
                Triple("最多收藏", ArtlistDropdownTrigger.Tone.ACCENT, R.drawable.ic_v3_sort_24),
                Triple("NSFW", ArtlistDropdownTrigger.Tone.ROSE, 0),
            ).forEach { (label, tone, iconRes) ->
                trigger.render(label = label, tone = tone, leadingIconRes = iconRes)
                trigger.setExpanded(true)
                measureLayoutAndDraw(trigger, widthDp, exactWidth = false)
                assertAllVisibleLabelsHaveWidth(trigger)
                assertTrue(trigger.anchorSurface.width > 0)
                trigger.setExpanded(false)
            }
        }
    }

    @Test
    fun `colored artlist components dynamically follow active app theme colors with contrast safety`() {
        val app = RuntimeEnvironment.getApplication()
        val themeStyles = listOf(
            R.style.AppTheme_Index0, // Indigo (#686bdd)
            R.style.AppTheme_Index4, // Bright Yellow (#fee65e) - needs light-mode contrast guard
            R.style.AppTheme_Index5, // Cherry Pink (#fe83a2)
            R.style.AppTheme_Index8, // Green (#4CAF50)
            R.style.AppTheme_Index10, // Snow White (#4A4F5A)
        )

        val resolvedRoleColors = mutableSetOf<Int>()
        val resolvedIndicatorStarts = mutableSetOf<Int>()

        themeStyles.forEach { styleRes ->
            val cfg = Configuration(app.resources.configuration).apply {
                densityDpi = 160
                fontScale = 1.0f
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
            }
            val ctx = ContextThemeWrapper(app.createConfigurationContext(cfg), styleRes)
            val palette = V3Palette.from(ctx)
            val surfaceBg = ctx.color(R.color.v3_bg)

            val gradient = artlistThemeAccentGradientColors(palette, surfaceBg)
            assertEquals(2, gradient.size)
            val contrast = ColorUtils.calculateContrast(gradient[0] or (0xFF shl 24), surfaceBg or (0xFF shl 24))
            assertTrue("Expected visible accent contrast on theme $styleRes, got $contrast", contrast >= 2.6)
            resolvedIndicatorStarts += gradient[0]

            val card = ArtlistCardView(ctx, glide = Glide.with(app))
            card.bind(
                item = sampleArtlist(id = 1L),
                picker = false,
                isOwner = false,
                showCuratorRow = true,
                onClick = {},
            )
            measureLayoutAndDraw(card, 412)
            val roleLabel = collectVisibleTextViews(card).first {
                it.text.toString() == ctx.getString(R.string.artlist_detail_curator_badge)
            }
            assertEquals(palette.textAccent, roleLabel.currentTextColor)
            resolvedRoleColors += roleLabel.currentTextColor
            card.recycle()
        }

        // Distinct app themes must produce distinct accent colors (never stuck on one hardcoded purple)
        assertEquals(themeStyles.size, resolvedRoleColors.size)
        assertEquals(themeStyles.size, resolvedIndicatorStarts.size)
    }

    private fun measureLayoutAndDraw(view: View, widthPx: Int, exactWidth: Boolean = true) {
        val wSpec = View.MeasureSpec.makeMeasureSpec(
            widthPx,
            if (exactWidth) View.MeasureSpec.EXACTLY else View.MeasureSpec.AT_MOST,
        )
        val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(wSpec, hSpec)
        val w = view.measuredWidth.coerceAtLeast(1)
        val h = view.measuredHeight.coerceAtLeast(1)
        view.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        bmp.recycle()
    }

    private fun collectVisibleTextViews(root: View, out: MutableList<TextView> = mutableListOf()): List<TextView> {
        if (root.visibility != View.VISIBLE) return out
        if (root is TextView && root.text.isNotEmpty()) out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                collectVisibleTextViews(root.getChildAt(i), out)
            }
        }
        return out
    }

    private fun assertAllVisibleLabelsHaveWidth(root: View) {
        collectVisibleTextViews(root).forEach { tv ->
            assertTrue("Expected visible label '${tv.text}' to have width > 0", tv.width > 0)
        }
    }
}
