package ceui.pixiv.ui.prime

import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.descendants
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.room.Room
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.SearchEntity
import ceui.lisa.fragments.FragmentSearch
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.models.TagsBean
import ceui.lisa.utils.SearchTypeUtil
import ceui.lisa.utils.Settings
import ceui.lisa.view.SpacesItemWithOptionalHeadDecoration
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.config.RemoteAppConfigPlanTest
import ceui.pixiv.feeds.FeedAdapter
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.Nana7miPlan
import ceui.pixiv.shaftapi.PLAN_MAX
import ceui.pixiv.testing.HiltRobolectricTestApplication
import ceui.pixiv.testing.HiltTestHostActivity
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.usage.EntitlementSnapshot
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.widgets.V3TagFlowView
import com.google.gson.Gson
import com.hjq.toast.Toaster
import com.hjq.toast.config.IToastInterceptor
import dagger.hilt.android.EntryPointAccessors
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = HiltRobolectricTestApplication::class,
    shadows = [RemoteAppConfigPlanTest.MemoryMMKV::class],
    instrumentedPackages = ["com.tencent.mmkv"],
)
class CorpusTopicSupportTest {

    private var prevSettings: Settings? = null
    private var prevContext: android.content.Context? = null
    private var prevGson: Gson? = null
    private var prevToastInterceptor: IToastInterceptor? = null
    private var hostController: ActivityController<HiltTestHostActivity>? = null
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
        val app = RuntimeEnvironment.getApplication()
        Toaster.init(app)
        prevToastInterceptor = Toaster.getInterceptor()
        Toaster.setInterceptor { true }
        prevSettings = Shaft.sSettings
        prevContext = Shaft.getContext()
        prevGson = Shaft.sGson
        Shaft.sSettings = Settings()
        Shaft.sGson = Gson()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        IllustNovelFilter.invalidateMutedTags()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
    }

    @After
    fun tearDown() {
        ShadowDialog.getLatestDialog()?.dismiss()
        SessionManager.updateSession(null)
        shadowOf(Looper.getMainLooper()).idle()
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
        runCatching {
            val entitlements = EntryPointAccessors.fromApplication(
                RuntimeEnvironment.getApplication(),
                CorpusTopicGate.CorpusTopicGateEntryPoint::class.java,
            ).planEntitlements()
            setEntitlementsForTest(entitlements, MembershipTier.FREE, rankGateEnabled = false)
        }
        hostController?.let {
            it.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
        hostController = null
        Toaster.setInterceptor(prevToastInterceptor)
        IllustNovelFilter.invalidateMutedTags()
        AppDatabase.destroyInstance()
        db.close()
        Shaft.sSettings = prevSettings
        Shaft.sGson = prevGson
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", prevContext)
    }

    @Test
    fun `normalizeSingleTopicTag trims valid tags and rejects invalid or blocked terms`() {
        assertEquals("フリーナ", CorpusTopicSupport.normalizeSingleTopicTag("  フリーナ  "))
        assertEquals("Blue Archive", CorpusTopicSupport.normalizeSingleTopicTag("Blue Archive"))
        assertEquals("-Project-", CorpusTopicSupport.normalizeSingleTopicTag("-Project-"))
        assertNull(CorpusTopicSupport.normalizeSingleTopicTag(""))
        assertNull(CorpusTopicSupport.normalizeSingleTopicTag("   "))
        assertNull(CorpusTopicSupport.normalizeSingleTopicTag("OR"))
        assertNull(CorpusTopicSupport.normalizeSingleTopicTag("a".repeat(129)))
        assertNull(CorpusTopicSupport.normalizeSingleTopicTag(String(intArrayOf(0x4E60, 0x8FD1, 0x5E73), 0, 3)))
    }

    @Test
    fun `extractSingleSearchTag rejects combos ids urls and accepts single keyword`() {
        assertEquals("フリーナ", CorpusTopicSupport.extractSingleSearchTag("フリーナ"))
        assertNull(CorpusTopicSupport.extractSingleSearchTag("-R-18"))
        assertNull(CorpusTopicSupport.extractSingleSearchTag("AND"))
        assertNull(CorpusTopicSupport.extractSingleSearchTag("原神 胡桃"))
        assertNull(CorpusTopicSupport.extractSingleSearchTag("12345678"))
        assertNull(CorpusTopicSupport.extractSingleSearchTag("https://www.pixiv.net/artworks/12345"))
        assertNull(CorpusTopicSupport.extractSingleSearchTag("   "))
    }

    @Test
    fun `extractTopicTagsFromPinned prioritizes singles then combo terms while filtering muted and non-keyword`() {
        val muted = listOf(TagsBean().apply {
            name = "R-18G"
            isEffective = true
            filter_mode = 0
        })
        val pinned = listOf(
            entity(1, "原神 胡桃 5000users入り -AI", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD, true),
            entity(2, "フリーナ", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD, true),
            entity(3, "R-18G", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD, true),
            entity(4, "123456", SearchTypeUtil.SEARCH_TYPE_DB_ILLUSTSID, true),
            entity(5, "(フリーナ OR 雷電将軍)", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD, true),
        )
        val result = CorpusTopicSupport.extractTopicTagsFromPinned(pinned, muted)
        // 单标签优先，其次组合拆词并去重，跳过 OR、括号、users入り 阈值词、-排除词、屏蔽词和非关键词记录。
        assertEquals(listOf("フリーナ", "原神", "胡桃", "雷電将軍"), result)
    }

    @Test
    fun `extractTopicTagsFromHistory ignores combos ids and urls and respects max cap`() {
        val history = (1..15).map { i ->
            entity(i, "tag_$i", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD, false)
        } + listOf(
            entity(100, "原神 胡桃", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD, false),
            entity(101, "987654", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD, false),
            entity(102, "https://pixiv.net/users/1", SearchTypeUtil.SEARCH_TYPE_DB_URL, false),
        )
        val result = CorpusTopicSupport.extractTopicTagsFromHistory(history)
        assertEquals(CorpusTopicNavigation.MAX_TAGS, result.size)
        assertEquals("tag_1", result.first())
        assertEquals("tag_12", result.last())
    }

    @Test
    fun `resolvePersonalTopicSource prefers pinned over recent history`() = runTest {
        if (!CorpusTopicSupport.isAvailable()) return@runTest
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
        val app = RuntimeEnvironment.getApplication()
        db.searchDao().insert(entity(1, "recent_only", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD, false))
        val recentSource = CorpusTopicSupport.resolvePersonalTopicSource(app)
        assertNotNull(recentSource)
        assertEquals(PersonalTopicSourceKind.RECENT_SEARCH, recentSource!!.kind)
        assertEquals(listOf("recent_only"), recentSource.tags)

        db.searchDao().insert(entity(2, "pinned_star", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD, true))
        val pinnedSource = CorpusTopicSupport.resolvePersonalTopicSource(app)
        assertNotNull(pinnedSource)
        assertEquals(PersonalTopicSourceKind.PINNED, pinnedSource!!.kind)
        assertEquals(listOf("pinned_star"), pinnedSource.tags)
    }

    @Test
    fun `tag flow long press gates topic authors for non-MAX and navigates when MAX`() {
        if (!CorpusTopicSupport.isAvailable()) return
        val controller = Robolectric.buildActivity(HiltTestHostActivity::class.java).setup()
        hostController = controller
        val host = controller.get()
        host.setTheme(R.style.AppTheme)

        val flow = V3TagFlowView(host).apply {
            setTagNames(listOf("フリーナ"))
        }

        fun awaitTopicAuthorsRow(): View {
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                val dialog = ShadowDialog.getLatestDialog()
                if (dialog != null && dialog.isShowing) {
                    val actionRow = (dialog.window!!.decorView as ViewGroup).descendants
                        .filterIsInstance<TextView>()
                        .firstOrNull { it.text == host.getString(R.string.corpus_topic_authors) }
                        ?.let { tv ->
                            generateSequence<View>(tv) { it.parent as? View }.firstOrNull { it.isClickable }
                        }
                    if (actionRow != null) return actionRow
                }
                Thread.sleep(10)
            }
            throw AssertionError("Expected corpus_topic_authors in V3TagFlowView menu")
        }

        fun tapTopicAuthorsFromLongPress() {
            assertTrue(flow.getChildAt(0).performLongClick())
            val actionRow = awaitTopicAuthorsRow()
            assertTrue(actionRow.performClick())
            shadowOf(Looper.getMainLooper()).idle()
        }

        val entitlements = EntryPointAccessors.fromApplication(
            host.applicationContext,
            CorpusTopicGate.CorpusTopicGateEntryPoint::class.java,
        ).planEntitlements()

        // FREE with rankGateEnabled=true: opens RankUpgradeSheet instead of navigating
        setEntitlementsForTest(entitlements, MembershipTier.FREE, rankGateEnabled = true)
        shadowOf(Looper.getMainLooper()).idle()
        tapTopicAuthorsFromLongPress()
        assertNull(shadowOf(host).nextStartedActivity)
        assertNotNull(host.supportFragmentManager.findFragmentByTag("RankUpgradeSheet"))

        // With MAX entitlement (while gate stays enabled): navigates cleanly
        SessionManager.updateSession(
            AccountResponse().apply {
                access_token = "tok"
                user = User(id = 9527L, name = "MaxUser")
            },
        )
        shadowOf(Looper.getMainLooper()).idle()
        setEntitlementsForTest(entitlements, MembershipTier.MAX, rankGateEnabled = true)
        shadowOf(Looper.getMainLooper()).idle()
        tapTopicAuthorsFromLongPress()

        val intent = shadowOf(host).nextStartedActivity
        assertNotNull(intent)
        assertEquals(TemplateActivity::class.java.name, intent.component!!.className)
        assertEquals(TemplateRoute.CORPUS_TOPIC_AUTHORS.key, intent.getStringExtra(TemplateActivity.EXTRA_FRAGMENT))
        assertEquals("フリーナ", intent.getStringExtra(CorpusTagsFragment.ARG_TAG))
    }

    @Test
    fun `FragmentSearch shows pinned topic updates banner and hides history banner when pinned exist`() {
        if (!CorpusTopicSupport.isAvailable()) return
        val io = Executors.newSingleThreadExecutor()
        try {
            io.submit {
                db.searchDao().insert(entity(1, "フリーナ", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD, true))
                db.searchDao().insert(entity(2, "初音ミク", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD, false))
            }.get()
        } finally {
            io.shutdown()
        }

        val controller = Robolectric.buildActivity(HiltTestHostActivity::class.java).setup()
        hostController = controller
        val host = controller.get()
        host.setTheme(R.style.AppTheme)
        val container = FrameLayout(host).apply { id = View.generateViewId() }
        host.setContentView(container)

        val fragment = FragmentSearch()
        ReflectionHelpers.setField(fragment, "hasSwitchSearchType", true)
        host.supportFragmentManager.beginTransaction()
            .add(container.id, fragment, "search")
            .commitNow()

        val pinnedCard = fragment.requireView().findViewById<View>(R.id.pinned_topic_updates_card)
        val historyCard = fragment.requireView().findViewById<View>(R.id.history_topic_updates_card)
        drainMainUntil { pinnedCard.visibility == View.VISIBLE }
        assertEquals(View.VISIBLE, pinnedCard.visibility)
        assertEquals(View.GONE, historyCard.visibility)

        // Clicking banner without MAX while rank gate is enabled opens upgrade sheet rather than bypassing.
        val entitlements = EntryPointAccessors.fromApplication(
            host.applicationContext,
            CorpusTopicGate.CorpusTopicGateEntryPoint::class.java,
        ).planEntitlements()
        setEntitlementsForTest(entitlements, MembershipTier.FREE, rankGateEnabled = true)
        shadowOf(Looper.getMainLooper()).idle()
        pinnedCard.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(host).nextStartedActivity)
        assertNotNull(host.supportFragmentManager.findFragmentByTag("RankUpgradeSheet"))
    }

    @Test
    fun `FragmentSearch falls back to history topic updates banner when no pinned tags exist`() {
        if (!CorpusTopicSupport.isAvailable()) return
        val io = Executors.newSingleThreadExecutor()
        try {
            io.submit {
                db.searchDao().insert(entity(2, "初音ミク", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD, false))
            }.get()
        } finally {
            io.shutdown()
        }

        val controller = Robolectric.buildActivity(HiltTestHostActivity::class.java).setup()
        hostController = controller
        val host = controller.get()
        host.setTheme(R.style.AppTheme)
        val container = FrameLayout(host).apply { id = View.generateViewId() }
        host.setContentView(container)

        val fragment = FragmentSearch()
        ReflectionHelpers.setField(fragment, "hasSwitchSearchType", true)
        host.supportFragmentManager.beginTransaction()
            .add(container.id, fragment, "search")
            .commitNow()

        val pinnedCard = fragment.requireView().findViewById<View>(R.id.pinned_topic_updates_card)
        val historyCard = fragment.requireView().findViewById<View>(R.id.history_topic_updates_card)
        drainMainUntil { historyCard.visibility == View.VISIBLE }
        assertEquals(View.GONE, pinnedCard.visibility)
        assertEquals(View.VISIBLE, historyCard.visibility)
    }

    @Test
    fun `formatTagSummary adapts cleanly for 0 1 2 and 3+ tags`() {
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
        val app = RuntimeEnvironment.getApplication()
        assertEquals("", CorpusTopicSupport.formatTagSummary(app, emptyList()))
        assertEquals("#フリーナ", CorpusTopicSupport.formatTagSummary(app, listOf("フリーナ")))
        assertEquals("フリーナ · 原神", CorpusTopicSupport.formatTagSummary(app, listOf("フリーナ", "原神")))
        val three = CorpusTopicSupport.formatTagSummary(app, listOf("フリーナ", "原神", "胡桃"))
        assertTrue("Expected count 3 in summary: $three", three.contains("3") && three.contains("フリーナ") && three.contains("原神"))
    }

    @Test
    fun `optional head decoration does not double-space single-column list without fullSpan header`() {
        val controller = Robolectric.buildActivity(HiltTestHostActivity::class.java).setup()
        hostController = controller
        val host = controller.get()
        host.setTheme(R.style.AppTheme)

        val stubRenderer = feedRenderer<IllustFeedItem, ceui.lisa.databinding.CellTopicAuthorMiniBinding>(
            inflate = ceui.lisa.databinding.CellTopicAuthorMiniBinding::inflate,
            fullSpan = false,
        ) { }
        val fullSpanRenderer = feedRenderer<TopicAuthorsStripItem, ceui.lisa.databinding.CellTopicAuthorMiniBinding>(
            inflate = ceui.lisa.databinding.CellTopicAuthorMiniBinding::inflate,
            fullSpan = true,
        ) { }

        val space = 16
        val decoration = SpacesItemWithOptionalHeadDecoration(space)

        // 单列模式、无 fullSpan 页头：item 0 拿到 top=space，item 1 的 top 必须为 0（不可误判 item 0 为页头）
        val noHeaderRv = RecyclerView(host).apply {
            layoutManager = StaggeredGridLayoutManager(1, StaggeredGridLayoutManager.VERTICAL)
            addItemDecoration(decoration)
            adapter = FeedAdapter(listOf(stubRenderer, fullSpanRenderer)).apply {
                submitList(
                    listOf(
                        IllustFeedItem(Illust(id = 1L)),
                        IllustFeedItem(Illust(id = 2L)),
                    ),
                )
            }
        }
        noHeaderRv.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        noHeaderRv.layout(0, 0, 400, 800)
        shadowOf(Looper.getMainLooper()).idle()

        val noHeaderItem1 = noHeaderRv.findViewHolderForAdapterPosition(1)!!.itemView
        val noHeaderRect = Rect()
        decoration.getItemOffsets(noHeaderRect, noHeaderItem1, noHeaderRv, RecyclerView.State())
        assertEquals(0, noHeaderRect.top)

        // 单列模式、position 0 是 fullSpan 页头：item 1 作为首张卡片必须拿到 top=space
        val withHeaderRv = RecyclerView(host).apply {
            layoutManager = StaggeredGridLayoutManager(1, StaggeredGridLayoutManager.VERTICAL)
            addItemDecoration(decoration)
            adapter = FeedAdapter(listOf(stubRenderer, fullSpanRenderer)).apply {
                submitList(
                    listOf(
                        TopicAuthorsStripItem(tag = "フリーナ", authors = listOf(UserPreview())),
                        IllustFeedItem(Illust(id = 1L)),
                    ),
                )
            }
        }
        withHeaderRv.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        withHeaderRv.layout(0, 0, 400, 800)
        shadowOf(Looper.getMainLooper()).idle()

        val withHeaderItem1 = withHeaderRv.findViewHolderForAdapterPosition(1)!!.itemView
        val withHeaderRect = Rect()
        decoration.getItemOffsets(withHeaderRect, withHeaderItem1, withHeaderRv, RecyclerView.State())
        assertEquals(space, withHeaderRect.top)
    }

    private fun setEntitlementsForTest(
        entitlements: PlanEntitlements,
        tier: MembershipTier,
        rankGateEnabled: Boolean,
    ) {
        val remoteConfig = ReflectionHelpers.getField<Any>(entitlements, "remoteAppConfig")
        ReflectionHelpers.setField(remoteConfig, "rankGate", rankGateEnabled)
        ReflectionHelpers.setField(remoteConfig, "planForUid", SessionManager.loggedInUid)
        ReflectionHelpers.setField(
            remoteConfig,
            "plan",
            if (tier == MembershipTier.MAX) Nana7miPlan(key = PLAN_MAX, owned = PLAN_MAX) else null,
        )
        val state = ReflectionHelpers.getField<MutableStateFlow<EntitlementSnapshot>>(entitlements, "_snapshot")
        state.value = EntitlementSnapshot(tier, rankGateEnabled)
    }

    private fun entity(id: Int, keyword: String, type: Int, pinned: Boolean) = SearchEntity().apply {
        this.id = id
        this.keyword = keyword
        this.searchType = type
        this.isPinned = pinned
        this.searchTime = id.toLong() * 100L
    }

    private fun drainMainUntil(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!predicate() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }
}
