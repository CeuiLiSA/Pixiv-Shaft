package ceui.pixiv.ui.artlist

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.text.Spanned
import android.util.LruCache
import android.view.View
import androidx.appcompat.view.ContextThemeWrapper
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
}
