package ceui.pixiv.ui.artlist

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.allViews
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.MutableLiveData
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.core.Mapper
import ceui.lisa.model.ListIllust
import ceui.lisa.utils.Settings
import ceui.loxia.ImageUrls
import ceui.loxia.Tag
import ceui.loxia.User
import ceui.pixiv.api.API
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.db.discovery.discoveryPoolForTest
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.PixshaftApi
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.IllustMuteStore
import ceui.pixiv.ui.common.MutedUserStore
import ceui.pixiv.ui.discovery.DiscoverViewModel
import com.bumptech.glide.Glide
import com.google.gson.Gson
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import javax.inject.Provider
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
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
    private lateinit var mutedUserIdsField: MutableSet<Long>
    private var prevMutedUserIds: Set<Long> = emptySet()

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
        mutedUserIdsField = ReflectionHelpers.getField(MutedUserStore, "mutedIds")
        prevMutedUserIds = mutedUserIdsField.toSet()
        mutedUserIdsField.clear()
    }

    @After
    fun tearDown() {
        ArtlistRepository.apiOverride = null
        mutedIdsField.clear()
        mutedIdsField.addAll(prevMutedIds)
        mutedUserIdsField.clear()
        mutedUserIdsField.addAll(prevMutedUserIds)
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
            Triple(true, 320, 2.0f),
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
            val utilityLabels = setOf(
                themed.getString(R.string.artlist_mine_title),
                themed.getString(R.string.artlist_create),
            )
            assertTrue(section.allViews.filterIsInstance<TextView>().none { it.text.toString() in utilityLabels })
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
            val item = sampleArtlist(99, overlapCount = 4)
            card.bind(
                item = item,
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
            assertEquals((92 * themed.resources.displayMetrics.density).toInt(), card.measuredCoverWidth())
            assertTrue(card.measuredStageHeight() >= (124 * themed.resources.displayMetrics.density).toInt())
            val cardLabels = card.allViews.filterIsInstance<TextView>().map { it.text.toString() }.toList()
            assertTrue(item.ownerName in cardLabels)
            assertFalse(item.description in cardLabels)
            assertTrue(cardLabels.none { it.startsWith("#") })
            val canvas = Canvas(Bitmap.createBitmap(cardW.coerceAtLeast(1), card.measuredHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888))
            card.draw(canvas)
            card.recycle()
            section.clearOnDestroyView()
        }
    }

    @Test
    fun `artlist covers and detail works allow AI while individual work mutes still apply to covers`() {
        val w1 = sampleWork(1001, aiType = 1)
        val w2 = sampleWork(1002, aiType = 2)
        val w3 = sampleWork(1003, aiType = 1)
        Shaft.sSettings.isDeleteAIIllust = true
        Shaft.sSettings.aiBlockStrength = 1 // blur mode
        mutedIdsField.add(1001L)

        assertEquals(null, safeDiscoverWorkUrl(w1))
        assertEquals(w2.image_urls?.medium, safeDiscoverWorkUrl(w2))
        assertEquals(w2.image_urls?.medium, artlistCoverUrl(w2))
        assertEquals(w2.image_urls?.medium, artlistSpotlightUrl(w2))
        assertEquals(w2.image_urls?.medium, artlistCoverKey(artlistCoverModel(sampleArtlist().copy(cover = w2, coverImage = null))))
        assertEquals(w3.image_urls?.medium, safeDiscoverWorkUrl(w3))

        // VActivity artlist pagination skips AI filtering for both hide and blur strengths.
        for (strength in listOf(0, 1)) {
            Shaft.sSettings.aiBlockStrength = strength
            val page = ListIllust().apply { illusts = listOf(w2, w3) }
            val mapped = Mapper<ListIllust>().setSearchExcludeAi(false).apply(page)
            assertEquals(listOf(w2.id, w3.id), mapped.list.map { it.id })
        }

        Shaft.sSettings.aiBlockStrength = 0
        assertEquals(w2.image_urls?.medium, safeDiscoverWorkUrl(w2))
        assertEquals(w2.image_urls?.medium, artlistCoverUrl(w2))
        assertEquals(null, IllustFeedItem.of(w2))
        assertEquals(w2, w2.toArtlistFeedItem()?.illust)

        mutedIdsField.clear()
        assertEquals(w1.image_urls?.medium, safeDiscoverWorkUrl(w1))
        assertEquals(w1.image_urls?.medium, artlistCoverUrl(w1))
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
        assertTrue("stage reserves at least 124dp for the enlarged cover", expectedStageHeight >= 124)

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
        Shaft.sSettings.setDeleteAIIllust(true)
        Shaft.sSettings.setAiBlockStrength(0)
        val legacyItem = sampleArtlist(id = 55, workCount = 10, saveCount = 7).copy(highlightReason = null)
        val emptyItem = sampleArtlist(id = 56, workCount = 0, saveCount = 0).copy(cover = null)
        val restrictedOnly = sampleArtlist(id = 57, workCount = 12).copy(cover = null, previewWorks = null)
        val aiOnlyList = sampleArtlist(id = 58, workCount = 510, saveCount = 80).copy(
            cover = sampleWork(201, aiType = 2),
            previewWorks = null,
            highlightReason = null,
            updatedAt = legacyItem.updatedAt + 1,
        )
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
                            Response.success(ArtlistPage(listOf(emptyItem, restrictedOnly, aiOnlyList, legacyItem), 55L))
                        } else {
                            Response.success(ArtlistPage(items = emptyList(), nextBefore = null))
                        }
                    }
                    else -> error("Unexpected call: ${method.name}")
                }
            } as ArtlistApi

            val fallback = ArtlistRepository.discover(uid = 0L, limit = 1, apiClient = fakeLegacyApi)
            assertEquals(listOf(58L), fallback.featured.map { it.id })
            assertEquals("trending", fallback.featured.single().highlightReason)
            assertEquals(listOf(58L), fallback.fresh.map { it.id })
            assertEquals("fresh", fallback.fresh.single().highlightReason)
            assertEquals(0, fallback.stats.totalArtlists)
        }
    }

    @Test
    fun `discover can use an AI preview to replace an individually muted cover`() = runBlocking {
        Shaft.sSettings.setDeleteAIIllust(true)
        Shaft.sSettings.setAiBlockStrength(0)
        val muted = sampleWork(101)
        val visiblePreview = sampleWork(102, aiType = 2)
        mutedIdsField.add(muted.id)
        val allMuted = sampleArtlist(id = 10).copy(cover = muted, previewWorks = listOf(muted))
        val mixed = sampleArtlist(id = 11).copy(cover = muted, previewWorks = listOf(muted, visiblePreview))
        val api = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, _ ->
            check(method.name == "discover")
            val lane = listOf(allMuted, mixed)
            Response.success(ArtlistDiscoverResponse(featured = lane, recommended = lane, fresh = lane))
        } as ArtlistApi

        val response = ArtlistRepository.discover(uid = 0L, apiClient = api)
        for (lane in listOf(response.featured, response.recommended, response.fresh)) {
            assertEquals(mixed.copy(cover = visiblePreview), lane.single())
        }
    }

    @Test
    fun `artlist keeps AI tags visible and still respects age restrictions`() {
        Shaft.sSettings.setR18FilterTempEnable(true)
        Shaft.sSettings.setDeleteAIIllust(true)
        Shaft.sSettings.setAiBlockStrength(0)
        val taggedAi = sampleWork(301).copy(tags = listOf(Tag(name = "AIイラスト")))
        val adult = sampleWork(302).copy(x_restrict = 1)
        val squareOnly = sampleWork(303).copy(image_urls = ImageUrls(square_medium = "https://i.pximg.net/square.jpg"))
        assertEquals(taggedAi.image_urls?.medium, safeDiscoverWorkUrl(taggedAi))
        assertEquals(null, safeDiscoverWorkUrl(adult))
        assertEquals(null, adult.toArtlistFeedItem())
        assertEquals("https://i.pximg.net/square.jpg", safeDiscoverWorkUrl(squareOnly))
    }

    @Test
    fun `changing the cover rebinds the card while hidden metadata leaves it in place`() {
        val app = RuntimeEnvironment.getApplication()
        val section = DiscoverArtlistSection(ContextThemeWrapper(app, R.style.AppTheme))
        val item = sampleArtlist()
        val initial = DiscoverViewModel.ArtlistShowcaseState(loading = false, featured = listOf(item))
        section.render(initial)
        var fullUpdates = 0
        var quickUpdates = 0
        section.galleryRecyclerForTest().adapter!!.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() {
                fullUpdates++
            }
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) {
                quickUpdates++
            }
        })
        val saved = item.copy(saved = true, saveCount = item.saveCount + 1)
        section.render(initial.copy(featured = listOf(saved)))
        assertEquals(1, quickUpdates)
        assertEquals(0, fullUpdates)

        val metadataOnly = saved.copy(description = "Updated description", previewWorks = listOf(sampleWork(501)))
        section.render(initial.copy(featured = listOf(metadataOnly)))
        assertEquals(0, fullUpdates)

        val changed = metadataOnly.copy(cover = sampleWork(501))
        section.render(initial.copy(featured = listOf(changed)))
        assertEquals(1, fullUpdates)
        section.clearOnDestroyView()
        section.attachGlide(Glide.with(app))
        section.render(initial.copy(featured = listOf(changed)))
        assertEquals(1, section.galleryRecyclerForTest().adapter?.itemCount)
        section.clearOnDestroyView()
    }

    @Test
    fun `account changes and stricter age filter clear the previous showcase even when reload fails`() {
        Shaft.sSettings.setR18FilterTempEnable(false)
        accountLive.value = AccountResponse(user = User(id = 777L, name = "Viewer"))
        val original = sampleArtlist().copy(cover = sampleWork(400).copy(x_restrict = 1))
        val requests = LinkedBlockingQueue<Int>()
        val api = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, args ->
            check(method.name == "discover")
            val r18 = args[0] as Int
            requests.add(r18)
            if (r18 == 2 && SessionManager.loggedInUid > 0L) {
                Response.success(ArtlistDiscoverResponse(recommended = listOf(original)))
            } else {
                Response.error<ArtlistDiscoverResponse>(503, "{}".toResponseBody())
            }
        } as ArtlistApi
        val vm = newDiscoverViewModel(api)
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        vm.observeArtlistShowcase(owner, {}, {})
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        vm.start(includeServerShelves = false)
        awaitCondition { vm.artlistShowcase.value?.recommended?.singleOrNull() == original }

        Shaft.sSettings.setR18FilterTempEnable(true)
        vm.refreshArtlistShowcaseIfNeeded()
        assertFalse(vm.artlistShowcase.value!!.hasAnyContent)
        awaitCondition { vm.artlistShowcase.value?.error != null }
        assertFalse(vm.artlistShowcase.value!!.hasAnyContent)
        assertEquals(listOf(2, 0), requests.toList())

        Shaft.sSettings.setR18FilterTempEnable(false)
        vm.refreshArtlistShowcaseIfNeeded()
        awaitCondition { vm.artlistShowcase.value?.recommended?.singleOrNull() == original }
        accountLive.value = AccountResponse()
        awaitCondition { vm.artlistShowcase.value?.error != null }
        assertFalse(vm.artlistShowcase.value!!.hasAnyContent)
        assertEquals(listOf(2, 0, 2, 2), requests.toList())
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
    }

    @Test
    fun `DiscoverViewModel toggleArtlistSave updates save state across all lanes while preserving previews and tags`() {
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

        val vm = newDiscoverViewModel(fakeArtlistApi)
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

    @Test
    fun `discover response captured before a save cannot overwrite the saved state`() {
        accountLive.value = AccountResponse(user = User(id = 777L, name = "Viewer"))
        val original = sampleArtlist()
        val saved = original.copy(saved = true, saveCount = original.saveCount + 1)
        val reads = LinkedBlockingQueue<Continuation<Response<ArtlistDiscoverResponse>>>()
        val api = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "discover" -> {
                    @Suppress("UNCHECKED_CAST")
                    reads.add(args.last() as Continuation<Response<ArtlistDiscoverResponse>>)
                    COROUTINE_SUSPENDED
                }
                "save" -> Response.success(saved.copy(workCount = saved.workCount + 5))
                else -> error("Unused")
            }
        } as ArtlistApi
        fun payload(item: Artlist) = Response.success(
            ArtlistDiscoverResponse(stats = ArtlistDiscoverStats(totalArtlists = 1), featured = listOf(item)),
        )
        val vm = newDiscoverViewModel(api)
        vm.retryArtlistShowcase()
        awaitCondition { reads.isNotEmpty() }
        reads.remove().resume(payload(original))
        awaitCondition { vm.artlistShowcase.value?.featured?.singleOrNull() == original }

        vm.retryArtlistShowcase()
        awaitCondition { reads.isNotEmpty() }
        val staleRead = reads.remove()
        vm.toggleArtlistSave(original)
        awaitCondition { vm.artlistShowcase.value?.featured?.singleOrNull() == saved }
        staleRead.resume(payload(original))
        awaitCondition { reads.isNotEmpty() }
        assertEquals(saved, vm.artlistShowcase.value?.featured?.single())

        val refreshed = saved.copy(previewWorks = listOf(sampleWork(999)))
        reads.remove().resume(payload(refreshed))
        awaitCondition { vm.artlistShowcase.value?.featured?.singleOrNull() == refreshed }
    }

    @Test
    fun `card cover deduplication skips unchanged Pixiv GlideUrlChild rebinds while reacting to mute and signed URL rotation`() {
        val app = RuntimeEnvironment.getApplication()
        val themed = ContextThemeWrapper(app, R.style.AppTheme)
        val card = DiscoverArtlistCardView(themed, glide = Glide.with(app), accentCache = LruCache(8))
        val item = sampleArtlist(id = 31L)

        card.bind(item, isOwner = false, saveBusy = false, ownerAvatarUrl = null, onQuickActionClick = {}, onOwnerClick = {}, onClick = {})
        assertEquals(1, card.coverBindCountForTest)

        // Rebinding the exact same Pixiv work cover creates a new GlideUrlChild with fresh headers,
        // yet must not clear and rebind the cover/backdrop.
        card.bind(item, isOwner = false, saveBusy = false, ownerAvatarUrl = null, onQuickActionClick = {}, onOwnerClick = {}, onClick = {})
        assertEquals(1, card.coverBindCountForTest)
        card.bindCoverState(item)
        assertEquals(1, card.coverBindCountForTest)

        // Muting the cover's artist must immediately trigger a cover rebind to placeholder; unmuting restores it.
        mutedUserIdsField.add(item.cover!!.user!!.id)
        card.bindCoverState(item)
        assertEquals(2, card.coverBindCountForTest)
        mutedUserIdsField.clear()
        card.bindCoverState(item)
        assertEquals(3, card.coverBindCountForTest)

        // Custom uploaded cover rotates signed URL: identical URL is skipped, rotated URL rebinds.
        val customA = item.copy(
            coverImage = ArtlistCoverImage("m1", 512, 512, "image/jpeg", "https://cdn.example/m1?sig=a", 0L),
        )
        val customB = item.copy(
            coverImage = ArtlistCoverImage("m1", 512, 512, "image/jpeg", "https://cdn.example/m1?sig=b", 0L),
        )
        card.bindCoverState(customA)
        assertEquals(4, card.coverBindCountForTest)
        card.bindCoverState(customA)
        assertEquals(4, card.coverBindCountForTest)
        card.bindCoverState(customB)
        assertEquals(5, card.coverBindCountForTest)
        card.recycle()
    }

    @Test
    fun `refreshVisibleMasks dispatches targeted cover payload instead of full adapter reset`() {
        val app = RuntimeEnvironment.getApplication()
        val section = DiscoverArtlistSection(ContextThemeWrapper(app, R.style.AppTheme)).apply {
            attachGlide(Glide.with(app))
        }
        val items = listOf(sampleArtlist(1L), sampleArtlist(2L), sampleArtlist(3L))
        section.render(DiscoverViewModel.ArtlistShowcaseState(loading = false, featured = items))

        var fullUpdates = 0
        var rangePayloadUpdates = 0
        var lastPayloadRangeCount = 0
        section.galleryRecyclerForTest().adapter!!.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() {
                fullUpdates++
            }
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) {
                if (payload != null) {
                    rangePayloadUpdates++
                    lastPayloadRangeCount = itemCount
                }
            }
        })

        section.refreshVisibleMasks()
        assertEquals(0, fullUpdates)
        assertEquals(1, rangePayloadUpdates)
        // Only the 3 artlist cards receive the cover mask payload (portal card at index 3 is excluded).
        assertEquals(3, lastPayloadRangeCount)
        section.clearOnDestroyView()
    }

    @Test
    fun `observed in-place saves absorb their own repository revision without triggering redundant discover reloads`() {
        accountLive.value = AccountResponse(user = User(id = 777L, name = "Viewer"))
        val itemA = sampleArtlist(id = 88L, uid = 999L, saveCount = 5, saved = false)
        val itemB = sampleArtlist(id = 89L, uid = 999L, saveCount = 2, saved = false)
        var discoverCalls = 0
        val fakeApi = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "discover" -> {
                    discoverCalls++
                    Response.success(
                        ArtlistDiscoverResponse(
                            stats = ArtlistDiscoverStats(totalArtlists = 2, totalWorks = 96, viewerSavedCount = 0),
                            featured = listOf(itemA, itemB),
                        ),
                    )
                }
                "save" -> {
                    val id = args[0] as Long
                    val base = if (id == itemA.id) itemA else itemB
                    Response.success(base.copy(saved = true, saveCount = base.saveCount + 1))
                }
                "delete" -> Response.success(Unit)
                else -> error("Unexpected call: ${method.name}")
            }
        } as ArtlistApi

        val vm = newDiscoverViewModel(fakeApi)
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        vm.observeArtlistShowcase(owner, {}, {})
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        vm.start(includeServerShelves = false)
        awaitCondition { vm.artlistShowcase.value?.loading == false }
        assertEquals(1, discoverCalls)

        // Two overlapping in-place saves must patch state in place with zero redundant /discover calls.
        vm.toggleArtlistSave(itemA)
        vm.toggleArtlistSave(itemB)
        awaitCondition {
            val s = vm.artlistShowcase.value
            s != null && s.savingIds.isEmpty() && s.featured.all { it.saved }
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, discoverCalls)
        assertEquals(2, vm.artlistShowcase.value?.stats?.viewerSavedCount)

        // An external repository mutation (e.g. from another screen) must still trigger a discover refresh.
        ArtlistRepository.apiOverride = fakeApi
        runBlocking { ArtlistRepository.delete(777L, 999L) }
        awaitCondition { discoverCalls == 2 }
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
    }

    private fun newDiscoverViewModel(artlistApi: ArtlistApi): DiscoverViewModel {
        val app = RuntimeEnvironment.getApplication()
        return DiscoverViewModel(
            appContext = app,
            discoveryPool = discoveryPoolForTest(app),
            settingsProvider = SettingsProvider { Settings() },
            apiProvider = Provider { error("Unused") },
            pixshaftApiProvider = Provider { error("Unused") },
            artlistApiProvider = Provider { artlistApi },
            objectPool = ObjectPool,
        )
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
