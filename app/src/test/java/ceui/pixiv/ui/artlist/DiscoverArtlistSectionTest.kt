package ceui.pixiv.ui.artlist

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.util.LruCache
import android.view.View
import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.MutableLiveData
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Settings
import ceui.loxia.ImageUrls
import ceui.loxia.User
import ceui.pixiv.api.API
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.db.discovery.DiscoveryPool
import ceui.pixiv.db.discovery.ProfileManager
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.PixshaftApi
import ceui.pixiv.ui.common.IllustMuteStore
import ceui.pixiv.ui.discovery.DiscoverViewModel
import com.bumptech.glide.Glide
import com.google.gson.Gson
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Provider
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DiscoverArtlistSectionTest {

    private var oldSettings: Settings? = null
    private var oldContext: Context? = null
    private lateinit var accountLive: MutableLiveData<AccountResponse?>
    private var oldAccount: AccountResponse? = null
    private lateinit var mutedIdsField: MutableSet<Long>
    private var prevMutedIds: Set<Long> = emptySet()

    @Before
    fun setUp() {
        oldSettings = Shaft.sSettings
        Shaft.sSettings = Settings()
        oldContext = ReflectionHelpers.getStaticField(Shaft::class.java, "sContext")
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", RuntimeEnvironment.getApplication())
        accountLive = ReflectionHelpers.getField(SessionManager, "_loggedInAccount")
        oldAccount = accountLive.value
        mutedIdsField = ReflectionHelpers.getField(IllustMuteStore, "mutedIds")
        prevMutedIds = mutedIdsField.toSet()
        mutedIdsField.clear()
    }

    @After
    fun tearDown() {
        ArtlistRepository.apiOverride = null
        mutedIdsField.clear()
        mutedIdsField.addAll(prevMutedIds)
        accountLive.value = oldAccount
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", oldContext)
        Shaft.sSettings = oldSettings
    }

    private fun sampleWork(id: Long, aiType: Int = 1): Illust = Illust(
        id = id,
        title = "Work $id",
        type = "illust",
        image_urls = ImageUrls(medium = "https://i.pximg.net/work_$id.jpg"),
        user = User(id = 200L + id, name = "Artist $id"),
        illust_ai_type = aiType,
        visible = true,
    )

    private fun sampleArtlist(
        id: Long = 10L,
        uid: Long = 88L,
        name: String = "想住进画里的夏天：海风、晚霞和光影合集",
        description: String = "收录最喜欢的夏日风景、海浪与天空光影，持续更新。",
        workCount: Int = 48,
        saveCount: Int = 320,
        saved: Boolean = false,
        overlapCount: Int = 0,
        reason: String? = "trending",
    ): Artlist {
        val now = System.currentTimeMillis()
        val works = listOf(sampleWork(101), sampleWork(102), sampleWork(103), sampleWork(104))
        return Artlist(
            id = id,
            uid = uid,
            name = name,
            description = description,
            ownerName = "现代策展创作者",
            workCount = workCount,
            saveCount = saveCount,
            saved = saved,
            cover = works.first(),
            overlapCount = overlapCount,
            createdAt = now - 86_400_000L * 4,
            updatedAt = now - 3_600_000L * 2,
            previewWorks = works,
            topTags = listOf(
                ArtlistInsightsTag(name = "風景", translatedName = "风景", count = 20),
                ArtlistInsightsTag(name = "夏", translatedName = "夏天", count = 16),
                ArtlistInsightsTag(name = "空", translatedName = "天空", count = 11),
            ),
            distinctArtistCount = 19,
            highlightReason = reason,
        )
    }

    @Test
    fun `discover section and cards measure, layout, switch lanes and render fallback cleanly across themes and font scales`() {
        val app = RuntimeEnvironment.getApplication()
        val glide = Glide.with(app)
        val accentCache = LruCache<String, Int>(16)
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF3367D6.toInt())
        }

        val configs = listOf(
            Triple(false, 320, 1.6f),
            Triple(true, 320, 1.6f),
            Triple(false, 412, 1.0f),
            Triple(true, 768, 1.0f),
        )
        for ((dark, widthDp, fontScale) in configs) {
            val cfg = Configuration(app.resources.configuration).apply {
                densityDpi = 160
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                this.fontScale = fontScale
            }
            val themed = ContextThemeWrapper(app.createConfigurationContext(cfg), R.style.AppTheme)
            val widthPx = (widthDp * themed.resources.displayMetrics.density).toInt()

            val section = DiscoverArtlistSection(themed).apply {
                attachGlide(glide)
            }
            val featured = listOf(sampleArtlist(1), sampleArtlist(2, reason = "fresh"), sampleArtlist(3))
            val recommended = listOf(sampleArtlist(4, overlapCount = 5, reason = "overlap"))
            val fresh = listOf(sampleArtlist(5, reason = "fresh"), sampleArtlist(6, reason = "fresh"))
            val state = DiscoverViewModel.ArtlistShowcaseState(
                loading = false,
                stats = ArtlistDiscoverStats(
                    totalArtlists = 128,
                    totalWorks = 4215,
                    totalCurators = 46,
                    viewerCreatedCount = 2,
                    viewerSavedCount = 3,
                ),
                featured = featured,
                recommended = recommended,
                fresh = fresh,
            )
            section.render(state)
            section.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            section.layout(0, 0, widthPx, section.measuredHeight)
            assertTrue("section height must be positive", section.measuredHeight > 0)
            assertFalse(section.isFallbackVisibleForTest())
            // 3 featured items + 1 trailing portal card = 4
            assertEquals(4, section.visibleCardCountForTest())

            // Switch to Recommended lane (1 card, no portal) and Fresh lane (2 cards, no portal)
            section.selectLaneForTest(DiscoverArtlistSection.Lane.RECOMMENDED)
            assertEquals(DiscoverArtlistSection.Lane.RECOMMENDED, section.currentActiveLane())
            assertEquals(1, section.visibleCardCountForTest())

            section.selectLaneForTest(DiscoverArtlistSection.Lane.FRESH)
            assertEquals(DiscoverArtlistSection.Lane.FRESH, section.currentActiveLane())
            assertEquals(2, section.visibleCardCountForTest())

            // Offline error state reveals fallback card cleanly
            section.render(DiscoverViewModel.ArtlistShowcaseState(loading = false, error = "network error"))
            assertTrue(section.isFallbackVisibleForTest())

            // Direct card layout & draw check across day/night/narrow/large-font
            val card = DiscoverArtlistCardView(themed, glide = glide, accentCache = accentCache)
            val cardW = (minOf(widthDp - 44, 282) * themed.resources.displayMetrics.density).toInt()
            card.setTargetWidthPx(cardW)
            card.bind(
                item = sampleArtlist(99, overlapCount = 4),
                isOwner = false,
                saveBusy = false,
                ownerAvatarUrl = null,
                onQuickActionClick = {},
                onOwnerClick = {},
                onClick = {},
            )
            card.setCoverBitmapForTest(bitmap)
            card.measure(
                View.MeasureSpec.makeMeasureSpec(cardW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            card.layout(0, 0, cardW, card.measuredHeight)
            assertTrue("card height must be positive", card.measuredHeight > 0)
            val canvas = Canvas(Bitmap.createBitmap(cardW.coerceAtLeast(1), card.measuredHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888))
            card.draw(canvas)
            card.recycle()
            section.clearOnDestroyView()
        }
    }

    @Test
    fun `resolveSafeDiscoverPreviews enforces mute and AI blur guards and skips redundant single-cover repeats`() {
        val w1 = sampleWork(1001, aiType = 1)
        val w2 = sampleWork(1002, aiType = 2)
        val w3 = sampleWork(1003, aiType = 1)
        Shaft.sSettings.isDeleteAIIllust = true
        Shaft.sSettings.aiBlockStrength = 1 // blur mode
        mutedIdsField.add(1001L)

        val list = sampleArtlist(id = 77).copy(
            cover = w1,
            coverImage = null,
            previewWorks = listOf(w1, w2, w3),
        )
        // w1 is muted, w2 is AI-blurred -> only w3 survives
        assertEquals(listOf(1003L), resolveSafeDiscoverPreviews(list).map { it.first.id })

        // Hide-completely AI mode (strength = 0) must also keep AI works out of preview filmstrips
        Shaft.sSettings.aiBlockStrength = 0
        assertEquals(listOf(1003L), resolveSafeDiscoverPreviews(list).map { it.first.id })

        // Single preview equal to non-custom cover is skipped to avoid repeating the cover thumbnail
        mutedIdsField.clear()
        val singleCoverRepeat = sampleArtlist(id = 78).copy(
            cover = w3,
            coverImage = null,
            previewWorks = listOf(w3),
        )
        assertTrue(resolveSafeDiscoverPreviews(singleCoverRepeat).isEmpty())
    }

    @Test
    fun `horizontal carousel enforces identical card and stage heights across mixed content densities and portal card`() {
        val app = RuntimeEnvironment.getApplication()
        val glide = Glide.with(app)
        val cfg = Configuration(app.resources.configuration).apply {
            densityDpi = 160
            fontScale = 1.0f
            uiMode = Configuration.UI_MODE_NIGHT_NO
        }
        val themed = ContextThemeWrapper(app.createConfigurationContext(cfg), R.style.AppTheme)
        val section = DiscoverArtlistSection(themed).apply { attachGlide(glide) }

        val sparseCard = sampleArtlist(
            id = 1L,
            name = "短标题",
            description = "",
            workCount = 12,
        ).copy(previewWorks = emptyList(), topTags = emptyList(), distinctArtistCount = 1)
        val longDescCard = sampleArtlist(
            id = 2L,
            name = "这是一个刻意写得很长会折成两行的现代画单标题示例",
            description = "第一行说明文案内容非常丰富。\n第二行补充说明策展理念与收录标准。",
            workCount = 24,
        ).copy(previewWorks = emptyList(), topTags = emptyList(), distinctArtistCount = 6)
        val richPreviewCard = sampleArtlist(
            id = 3L,
            name = "四图+三标签",
            description = "带简介也带预览",
            workCount = 80,
        )

        section.render(
            DiscoverViewModel.ArtlistShowcaseState(
                loading = false,
                stats = ArtlistDiscoverStats(totalArtlists = 25, totalWorks = 1300, totalCurators = 8),
                featured = listOf(sparseCard, longDescCard, richPreviewCard),
            ),
        )
        val widthPx = 412
        section.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        section.layout(0, 0, widthPx, section.measuredHeight)
        shadowOf(Looper.getMainLooper()).idle()

        val expectedCardHeight = section.uniformCardHeightPxForTest()
        val expectedStageHeight = section.uniformStageHeightPxForTest()
        assertTrue("expectedCardHeight must be positive", expectedCardHeight > 150)
        assertTrue("expectedStageHeight must be positive", expectedStageHeight >= 108)

        val rail = section.galleryRecyclerForTest()
        val adapter = rail.adapter!!
        assertEquals(4, adapter.itemCount) // 3 gallery cards + 1 trailing portal card

        // Bind and measure every single ViewHolder (including the trailing portal card) and assert identical height
        val measuredHeights = mutableListOf<Int>()
        val measuredStageHeights = mutableListOf<Int>()
        for (pos in 0 until adapter.itemCount) {
            val vh = adapter.createViewHolder(rail, adapter.getItemViewType(pos))
            adapter.onBindViewHolder(vh, pos)
            val lp = vh.itemView.layoutParams
            vh.itemView.measure(
                View.MeasureSpec.makeMeasureSpec(lp.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(lp.height, View.MeasureSpec.EXACTLY),
            )
            measuredHeights += vh.itemView.measuredHeight
            if (vh.itemView is DiscoverArtlistCardView) {
                measuredStageHeights += (vh.itemView as DiscoverArtlistCardView).measuredStageHeight()
            }
        }

        assertEquals(
            "All cards and trailing portal card must share the exact same height",
            List(4) { expectedCardHeight },
            measuredHeights,
        )
        assertEquals(
            "All gallery cards must share the exact same atmospheric stage height",
            List(3) { expectedStageHeight },
            measuredStageHeights,
        )
        section.clearOnDestroyView()
    }

    @Test
    fun `ArtlistRepository discover parses full payload and falls back cleanly on HTTP 404`() = runBlocking {
        val gson = Gson()
        val json = """{
            "stats": {"totalArtlists": 12, "totalWorks": 340, "totalCurators": 6, "viewerCreatedCount": 1, "viewerSavedCount": 2},
            "featured": [{
                "id": 9, "uid": 10, "name": "精选", "description": "desc", "ownerName": "Alice",
                "workCount": 15, "saveCount": 42, "saved": false, "cover": null,
                "distinctArtistCount": 8, "highlightReason": "trending",
                "topTags": [{"name": "Sky", "translatedName": "天空", "count": 7}]
            }],
            "recommended": [],
            "fresh": []
        }"""
        val parsed = gson.fromJson(json, ArtlistDiscoverResponse::class.java)
        assertEquals(12, parsed.stats.totalArtlists)
        assertEquals(8, parsed.featured.single().distinctArtistCount)
        assertEquals("trending", parsed.featured.single().highlightReason)
        assertEquals("天空", parsed.featured.single().topTags?.single()?.translatedName)

        // Verify HTTP 400 (old backend `/v1/artlists/:id` capturing "discover") and 404 fallback to legacy scopes
        val legacyItem = sampleArtlist(id = 55, workCount = 10, saveCount = 7).copy(highlightReason = null)
        val emptyItem = sampleArtlist(id = 56, workCount = 0, saveCount = 0).copy(highlightReason = null)
        for (legacyCode in listOf(400, 404)) {
            val fakeLegacyApi = Proxy.newProxyInstance(
                ArtlistApi::class.java.classLoader,
                arrayOf(ArtlistApi::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "discover" -> Response.error<ArtlistDiscoverResponse>(
                        legacyCode,
                        """{"error":"invalid_parameter"}""".toResponseBody("application/json".toMediaType()),
                    )
                    "lists" -> {
                        val scope = args?.get(0) as? String
                        if (scope == "all") {
                            Response.success(ArtlistPage(items = listOf(emptyItem, legacyItem), nextBefore = null))
                        } else {
                            Response.success(ArtlistPage(items = emptyList(), nextBefore = null))
                        }
                    }
                    else -> error("Unexpected call: ${method.name}")
                }
            } as ArtlistApi

            val fallback = ArtlistRepository.discover(uid = 0L, limit = 6, apiClient = fakeLegacyApi)
            assertEquals(listOf(55L), fallback.featured.map { it.id })
            assertEquals("trending", fallback.featured.single().highlightReason)
            assertEquals(listOf(55L), fallback.fresh.map { it.id })
            assertEquals("fresh", fallback.fresh.single().highlightReason)
            assertEquals(1, fallback.stats.totalArtlists)
        }
    }

    @Test
    fun `DiscoverViewModel toggleArtlistSave updates save state across all lanes while preserving previews and tags`() {
        val app = RuntimeEnvironment.getApplication()
        val viewer = User(id = 777L, name = "Viewer")
        accountLive.value = AccountResponse(user = viewer)

        val original = sampleArtlist(id = 88L, uid = 999L, saveCount = 5, saved = false, overlapCount = 3, reason = "overlap")
        val fakeArtlistApi = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "discover" -> Response.success(
                    ArtlistDiscoverResponse(
                        stats = ArtlistDiscoverStats(totalArtlists = 3, totalWorks = 48, totalCurators = 2, viewerSavedCount = 1),
                        featured = listOf(original),
                        recommended = listOf(original),
                        fresh = listOf(original),
                    ),
                )
                "save" -> Response.success(
                    // Simulate backend PUT /save response (no previewWorks / topTags / overlapCount)
                    Artlist(
                        id = 88L,
                        uid = 999L,
                        name = original.name,
                        description = original.description,
                        ownerName = original.ownerName,
                        workCount = original.workCount,
                        saveCount = 6,
                        saved = true,
                        cover = original.cover,
                    ),
                )
                else -> error("Unexpected ArtlistApi call: ${method.name}")
            }
        } as ArtlistApi

        val fakePixivApi = Proxy.newProxyInstance(
            API::class.java.classLoader,
            arrayOf(API::class.java),
        ) { _, _, _ -> error("Unused") } as API

        val vm = DiscoverViewModel(
            appContext = app,
            discoveryPool = DiscoveryPool(app, ProfileManager(app)),
            settingsProvider = SettingsProvider { Settings() },
            apiProvider = Provider { fakePixivApi },
            pixshaftApiProvider = Provider { error("Unused") },
            artlistApiProvider = Provider { fakeArtlistApi },
            objectPool = ObjectPool,
        )

        vm.retryArtlistShowcase()
        awaitCondition { vm.artlistShowcase.value?.loading == false }
        val before = vm.artlistShowcase.value!!
        assertFalse(before.featured.single().saved)

        vm.toggleArtlistSave(before.featured.single())
        awaitCondition {
            val s = vm.artlistShowcase.value
            s != null && s.savingIds.isEmpty() && s.featured.single().saved
        }

        val after = vm.artlistShowcase.value!!
        assertEquals(2, after.stats.viewerSavedCount)
        for (lane in listOf(after.featured, after.recommended, after.fresh)) {
            val item = lane.single()
            assertTrue(item.saved)
            assertEquals(6, item.saveCount)
            assertEquals(4, item.previewWorks?.size)
            assertEquals(3, item.topTags?.size)
            assertEquals(19, item.distinctArtistCount)
            assertEquals(3, item.overlapCount)
            assertEquals("overlap", item.highlightReason)
        }
    }

    private fun awaitCondition(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Timed out waiting for condition")
            }
            Thread.sleep(10)
        }
    }
}
