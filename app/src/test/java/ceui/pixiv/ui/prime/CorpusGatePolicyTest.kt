package ceui.pixiv.ui.prime

import android.app.Application
import android.os.Looper
import ceui.lisa.BuildConfig
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.config.RemoteAppConfig
import ceui.pixiv.config.RemoteAppConfigPlanTest
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.AppConfigResponse
import ceui.pixiv.shaftapi.Nana7miPlan
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.DiscoverRankPolicy
import ceui.pixiv.ui.recommend.RankUpgradeFooterItem
import ceui.pixiv.ui.recommend.applyRankPreviewGate
import ceui.pixiv.ui.recommend.isRankPreviewGated
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    application = Application::class,
    shadows = [RemoteAppConfigPlanTest.MemoryMMKV::class],
    instrumentedPackages = ["com.tencent.mmkv"],
)
class CorpusGatePolicyTest {

    private data class DummyWork(val id: Int) : FeedItem {
        override val feedKey: Any get() = "work:$id"
    }

    private data class DummyHeader(val label: String) : FeedItem {
        override val feedKey: Any get() = "header:$label"
    }

    private val corpusRoutes = listOf(
        TemplateRoute.CORPUS_SEARCH,
        TemplateRoute.CORPUS_LIBRARY,
        TemplateRoute.CORPUS_TAG_DETAIL,
        TemplateRoute.CORPUS_ARTIST_WORKS,
        TemplateRoute.ARTIST_HUB,
    )

    @Before
    fun setUp() {
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
        val account = AccountResponse().apply {
            access_token = "tok"
            user = User(id = 4242L, name = "Tester")
        }
        SessionManager.updateSession(account)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        SessionManager.updateSession(null)
        shadowOf(Looper.getMainLooper()).idle()
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
    }

    private fun buildConfigAndEntitlements(
        rankGateEnabled: Boolean,
        ownedPlan: String = "free",
    ): Pair<RemoteAppConfig, PlanEntitlements> {
        val now = System.currentTimeMillis()
        val config = RemoteAppConfig()
        ReflectionHelpers.getField<AtomicBoolean>(config, "initialized").set(true)
        ReflectionHelpers.setField(config, "fetchedForUid", 4242L)
        applyPlan(config, rankGateEnabled = rankGateEnabled, ownedPlan = ownedPlan, now = now)
        return config to PlanEntitlements(config, isLite = false, clock = { now })
    }

    private fun applyPlan(
        config: RemoteAppConfig,
        rankGateEnabled: Boolean,
        ownedPlan: String,
        now: Long = System.currentTimeMillis(),
    ) {
        config.apply(
            uid = 4242L,
            response = AppConfigResponse(
                uid = 4242L,
                rankGateEnabled = rankGateEnabled,
                plan = Nana7miPlan(
                    key = ownedPlan,
                    owned = ownedPlan,
                    ownedExpiresAt = if (ownedPlan == "free") null else now + 86_400_000L,
                    source = if (ownedPlan == "free") "free" else "subscription",
                ),
            ),
        )
    }

    private fun buildEntitlements(
        rankGateEnabled: Boolean,
        ownedPlan: String = "free",
    ): PlanEntitlements = buildConfigAndEntitlements(rankGateEnabled, ownedPlan).second

    @Test
    fun `when server rankGateEnabled is false, all Shaft Vault routes stay fully open with zero upgrade footer`() {
        assumeFalse(BuildConfig.IS_LITE)
        val entitlements = buildEntitlements(rankGateEnabled = false, ownedPlan = "free")
        val page1 = (1..30).map(::DummyWork)
        val state = FeedUiState(items = page1, reachedEnd = false)

        assertFalse(entitlements.isRankGateEnabled)
        corpusRoutes.forEach { route ->
            assertFalse("$route should not be gated when server switch is off", isRankPreviewGated(route, entitlements))
            val displayed = applyRankPreviewGate(
                route = route,
                entitlements = entitlements,
                visibleItems = page1,
                state = state,
            )
            assertEquals("$route should return untouched page 1", 30, displayed.size)
            assertFalse(
                "$route must not append RankUpgradeFooterItem when gate is off",
                displayed.any { it is RankUpgradeFooterItem },
            )
        }
    }

    @Test
    fun `when server rankGateEnabled is true, Free user sees page-1 preview plus unified RankUpgradeFooterItem`() {
        assumeFalse(BuildConfig.IS_LITE)
        val entitlements = buildEntitlements(rankGateEnabled = true, ownedPlan = "free")
        val items: List<FeedItem> = listOf(DummyHeader("tags")) + (1..35).map(::DummyWork)
        val state = FeedUiState(items = items, reachedEnd = false)

        // CORPUS_SEARCH -> PRO footer card
        assertTrue(isRankPreviewGated(TemplateRoute.CORPUS_SEARCH, entitlements))
        val searchDisplayed = applyRankPreviewGate(
            route = TemplateRoute.CORPUS_SEARCH,
            entitlements = entitlements,
            visibleItems = items,
            state = state,
            isAuxiliaryItem = { it is DummyHeader },
        )
        assertEquals(32, searchDisplayed.size) // 1 header + 30 items + 1 RankUpgradeFooterItem
        val searchFooter = searchDisplayed.last() as RankUpgradeFooterItem
        assertEquals(TemplateRoute.CORPUS_SEARCH, searchFooter.route)
        assertEquals(MembershipTier.PRO, searchFooter.requiredTier)
        assertEquals(DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT, searchFooter.previewCount)

        // CORPUS_LIBRARY / CORPUS_TAG_DETAIL / CORPUS_ARTIST_WORKS -> MAX footer card
        listOf(
            TemplateRoute.CORPUS_LIBRARY,
            TemplateRoute.CORPUS_TAG_DETAIL,
            TemplateRoute.CORPUS_ARTIST_WORKS,
        ).forEach { route ->
            assertTrue(isRankPreviewGated(route, entitlements))
            val displayed = applyRankPreviewGate(
                route = route,
                entitlements = entitlements,
                visibleItems = items,
                state = state,
                isAuxiliaryItem = { it is DummyHeader },
            )
            assertEquals(32, displayed.size)
            val footer = displayed.last() as RankUpgradeFooterItem
            assertEquals(route, footer.route)
            assertEquals(MembershipTier.MAX, footer.requiredTier)
            assertEquals(DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT, footer.previewCount)
        }
    }

    @Test
    fun `when server rankGateEnabled is true, PRO unlocks CORPUS_SEARCH while MAX routes stay preview-gated`() {
        assumeFalse(BuildConfig.IS_LITE)
        val (config, entitlements) = buildConfigAndEntitlements(rankGateEnabled = true, ownedPlan = "pro")
        val page1 = (1..30).map(::DummyWork)
        val state = FeedUiState(items = page1, reachedEnd = false)

        // PRO unlocks CORPUS_SEARCH completely
        assertFalse(isRankPreviewGated(TemplateRoute.CORPUS_SEARCH, entitlements))
        assertEquals(
            30,
            applyRankPreviewGate(TemplateRoute.CORPUS_SEARCH, entitlements, page1, state).size,
        )

        // PRO still gets 30-item preview + MAX RankUpgradeFooterItem on MAX Vault routes
        listOf(
            TemplateRoute.CORPUS_LIBRARY,
            TemplateRoute.CORPUS_TAG_DETAIL,
            TemplateRoute.CORPUS_ARTIST_WORKS,
        ).forEach { route ->
            assertTrue(isRankPreviewGated(route, entitlements))
            val displayed = applyRankPreviewGate(route, entitlements, page1, state)
            assertEquals(31, displayed.size)
            val footer = displayed.last() as RankUpgradeFooterItem
            assertEquals(MembershipTier.MAX, footer.requiredTier)
        }

        // Reactively upgrading the same session to MAX unlocks every Vault route
        applyPlan(config, rankGateEnabled = true, ownedPlan = "max")
        corpusRoutes.forEach { route ->
            assertFalse(isRankPreviewGated(route, entitlements))
            val displayed = applyRankPreviewGate(route, entitlements, page1, state)
            assertEquals(30, displayed.size)
            assertFalse(displayed.any { it is RankUpgradeFooterItem })
        }
    }

    @Test
    fun `sparse Vault results that end within page 1 do not append a false upgrade footer`() {
        assumeFalse(BuildConfig.IS_LITE)
        val entitlements = buildEntitlements(rankGateEnabled = true, ownedPlan = "free")
        val sparse = (1..6).map(::DummyWork)
        val state = FeedUiState(items = sparse, reachedEnd = true)

        val displayed = applyRankPreviewGate(
            route = TemplateRoute.CORPUS_ARTIST_WORKS,
            entitlements = entitlements,
            visibleItems = sparse,
            state = state,
        )
        assertEquals(6, displayed.size)
        assertFalse(displayed.any { it is RankUpgradeFooterItem })
    }

    @Test
    fun `CorpusSearchUiState defaults support page-1 preview across all three search tabs`() {
        val state = CorpusSearchUiState(submittedQuery = "女の子")
        assertEquals(TemplateRoute.CORPUS_SEARCH, state.v2GateRoute())
        assertEquals(TemplateRoute.CORPUS_SEARCH, state.artistGateRoute())
        assertEquals(CorpusWorkSort.POPULAR, state.corpusSort)
        assertTrue(state.toCorpusWorksQuery().allowsFirstPagePreview())

        // PRO search filters stay attributed to CORPUS_SEARCH (not UGOIRA_RANK), while year routes to YEAR_RANK (MAX).
        assertEquals(TemplateRoute.CORPUS_SEARCH, state.copy(workTag = "初音ミク").v2GateRoute())
        assertEquals(TemplateRoute.CORPUS_SEARCH, state.copy(workMonth = "2026-11").v2GateRoute())
        assertEquals(TemplateRoute.CORPUS_SEARCH, state.copy(workType = "novel", workLength = "long").v2GateRoute())
        assertEquals(TemplateRoute.YEAR_RANK, state.copy(workYear = "2024").v2GateRoute())
    }
}
