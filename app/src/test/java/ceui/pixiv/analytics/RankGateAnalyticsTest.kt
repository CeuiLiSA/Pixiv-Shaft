package ceui.pixiv.analytics

import android.app.Application
import android.os.Bundle
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.RankGateTracker
import ceui.pixiv.ui.recommend.RankGateTrackerHolder
import ceui.pixiv.ui.recommend.RankUpgradeFooterItem
import ceui.pixiv.ui.usage.EntitlementSnapshot
import ceui.pixiv.ui.usage.MembershipTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RankGateAnalyticsTest {

    private fun recorder(): Pair<Analytics, MutableList<Pair<String, Bundle>>> {
        val events = mutableListOf<Pair<String, Bundle>>()
        val analytics = Analytics(
            app = RuntimeEnvironment.getApplication(),
            remoteAppConfig = null,
            testSink = { name, params -> events += name to params },
        )
        return analytics to events
    }

    @Test
    fun `tracker deduplicates preview and footer impressions, logs clicks, and tracks in-place unlock`() {
        val (analytics, events) = recorder()
        var currentTier = MembershipTier.FREE
        val tracker = RankGateTracker(
            analytics = analytics,
            currentTier = { currentTier },
            isLoggedIn = { true },
        )
        val footer = RankUpgradeFooterItem(
            route = TemplateRoute.YEAR_RANK,
            requiredTier = MembershipTier.MAX,
            previewCount = 20,
        )

        // Initial gated state observed
        tracker.onEntitlementChanged(TemplateRoute.YEAR_RANK, EntitlementSnapshot(MembershipTier.FREE, rankGateEnabled = true))

        // Preview gated twice → logged once
        tracker.onPreviewGated(footer)
        tracker.onPreviewGated(footer)
        // Footer attached twice (scrolled away & back) → logged once
        tracker.onFooterAttached(footer)
        tracker.onFooterAttached(footer)
        // Card click and CTA click both logged with exact method
        tracker.onFooterClicked(footer, Analytics.RankGateBlockMethod.CARD)
        tracker.onFooterClicked(footer, Analytics.RankGateBlockMethod.CTA)

        // User upgrades to MAX → unlocks in place
        currentTier = MembershipTier.MAX
        tracker.onEntitlementChanged(TemplateRoute.YEAR_RANK, EntitlementSnapshot(MembershipTier.MAX, rankGateEnabled = true))
        // Repeated unlocked snapshots do not re-fire
        tracker.onEntitlementChanged(TemplateRoute.YEAR_RANK, EntitlementSnapshot(MembershipTier.MAX, rankGateEnabled = true))

        assertEquals(
            listOf(
                Analytics.Event.RANK_GATE_PREVIEW,
                Analytics.Event.RANK_GATE_FOOTER_VIEW,
                Analytics.Event.RANK_GATE_BLOCK,
                Analytics.Event.RANK_GATE_BLOCK,
                Analytics.Event.RANK_GATE_UNLOCKED,
            ),
            events.map { it.first },
        )

        val preview = events[0].second
        assertEquals("year_rank", preview.getString(Analytics.Param.RANK_ROUTE))
        assertEquals("max", preview.getString(Analytics.Param.REQUIRED_TIER))
        assertEquals("free", preview.getString(Analytics.Param.CURRENT_TIER))
        assertEquals(20L, preview.getLong(Analytics.Param.ITEM_COUNT))

        val cardClick = events[2].second
        assertEquals("pagination", cardClick.getString(Analytics.Param.TRIGGER))
        assertEquals("card", cardClick.getString(Analytics.Param.METHOD))

        val ctaClick = events[3].second
        assertEquals("cta", ctaClick.getString(Analytics.Param.METHOD))

        val unlocked = events[4].second
        assertEquals("max", unlocked.getString(Analytics.Param.CURRENT_TIER))
        assertEquals("entitlement", unlocked.getString(Analytics.Param.METHOD))

        // If subscription later lapses back to gated, dedup resets so new impressions record
        currentTier = MembershipTier.FREE
        tracker.onEntitlementChanged(TemplateRoute.YEAR_RANK, EntitlementSnapshot(MembershipTier.FREE, rankGateEnabled = true))
        tracker.onPreviewGated(footer)
        tracker.onFooterAttached(footer)
        assertEquals(7, events.size)
        assertEquals(Analytics.Event.RANK_GATE_PREVIEW, events[5].first)
        assertEquals(Analytics.Event.RANK_GATE_FOOTER_VIEW, events[6].first)
    }

    @Test
    fun `unlock via remote gate disable reports gate_disabled method`() {
        val (analytics, events) = recorder()
        val tracker = RankGateTracker(
            analytics = analytics,
            currentTier = { MembershipTier.FREE },
            isLoggedIn = { false },
        )
        tracker.onEntitlementChanged(TemplateRoute.MONTH_RANK, EntitlementSnapshot(MembershipTier.FREE, rankGateEnabled = true))
        tracker.onEntitlementChanged(TemplateRoute.MONTH_RANK, EntitlementSnapshot(MembershipTier.FREE, rankGateEnabled = false))

        assertEquals(1, events.size)
        assertEquals(Analytics.Event.RANK_GATE_UNLOCKED, events[0].first)
        assertEquals("guest", events[0].second.getString(Analytics.Param.CURRENT_TIER))
        assertEquals("gate_disabled", events[0].second.getString(Analytics.Param.METHOD))
    }

    @Test
    fun `upgrade sheet and downstream checkout funnel events populate expected bounded params`() {
        val (analytics, events) = recorder()

        analytics.rankGateEntry(TemplateRoute.TAG_RANK, MembershipTier.MAX, Analytics.UserTier.FREE, unlocked = false)
        analytics.rankUpgradeSheetView(
            route = TemplateRoute.TAG_RANK,
            requiredTier = MembershipTier.MAX,
            currentTier = Analytics.UserTier.FREE,
            selectedTier = MembershipTier.MAX,
            trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
            referralAvailable = true,
            previewCount = 15,
        )
        analytics.rankUpgradeTierSelect(
            route = TemplateRoute.TAG_RANK,
            requiredTier = MembershipTier.MAX,
            currentTier = Analytics.UserTier.FREE,
            selectedTier = MembershipTier.PRO,
            trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
        )
        analytics.rankUpgradeCtaClick(
            action = Analytics.RankUpgradeCtaAction.CHECKOUT,
            route = TemplateRoute.TAG_RANK,
            requiredTier = MembershipTier.MAX,
            currentTier = Analytics.UserTier.FREE,
            selectedTier = MembershipTier.MAX,
            trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
            durationSec = 8L,
        )
        analytics.rankUpgradeSheetDismiss(
            route = TemplateRoute.TAG_RANK,
            requiredTier = MembershipTier.MAX,
            currentTier = Analytics.UserTier.FREE,
            selectedTier = MembershipTier.MAX,
            trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
            reason = Analytics.RankUpgradeDismissReason.CHECKOUT,
            durationSec = 8L,
        )
        analytics.subscriptionPageView(
            entry = Analytics.SubscriptionEntry.RANK_GATE,
            rankRoute = TemplateRoute.TAG_RANK,
            currentTier = Analytics.UserTier.FREE,
            focusTier = MembershipTier.MAX,
            loginRequired = false,
        )
        analytics.checkoutStart(
            entry = Analytics.SubscriptionEntry.RANK_GATE,
            rankRoute = TemplateRoute.TAG_RANK,
            currentTier = Analytics.UserTier.FREE,
            targetTier = MembershipTier.MAX,
            action = Analytics.CheckoutAction.SUBSCRIBE,
        )
        analytics.checkoutResult(
            entry = Analytics.SubscriptionEntry.RANK_GATE,
            rankRoute = TemplateRoute.TAG_RANK,
            currentTier = Analytics.UserTier.FREE,
            targetTier = MembershipTier.MAX,
            action = Analytics.CheckoutAction.SUBSCRIBE,
            outcome = Analytics.CheckoutOutcome.OPENED,
        )
        analytics.subscriptionFulfilment(
            entry = Analytics.SubscriptionEntry.RANK_GATE,
            rankRoute = TemplateRoute.TAG_RANK,
            previousTier = Analytics.UserTier.FREE,
            targetTier = MembershipTier.MAX,
            outcome = Analytics.FulfilmentOutcome.ARRIVED,
            durationSec = 42L,
        )
        analytics.subscriptionClaim(
            entry = Analytics.SubscriptionEntry.USAGE_PAGE,
            rankRoute = null,
            currentTier = Analytics.UserTier.FREE,
            submitted = true,
            outcome = Analytics.ClaimOutcome.NOT_FOUND,
        )
        analytics.referralCardActivate(
            entry = Analytics.SubscriptionEntry.RANK_GATE,
            rankRoute = TemplateRoute.MONTH_RANK,
            targetTier = MembershipTier.PRO,
            succeeded = false,
            failureReason = "higher_tier_active",
        )

        assertEquals(11, events.size)
        assertEquals("preview_gated", events[0].second.getString(Analytics.Param.ACTION))
        assertEquals("with_referral", events[1].second.getString(Analytics.Param.METHOD))
        assertEquals(15L, events[1].second.getLong(Analytics.Param.ITEM_COUNT))
        assertEquals("pro", events[2].second.getString(Analytics.Param.TARGET_TIER))
        assertEquals("checkout", events[3].second.getString(Analytics.Param.ACTION))
        assertEquals(8L, events[3].second.getLong(Analytics.Param.DURATION_SEC))
        assertEquals("checkout", events[4].second.getString(Analytics.Param.REASON))
        assertEquals("ready", events[5].second.getString(Analytics.Param.RESULT))
        assertEquals("rank_gate", events[6].second.getString(Analytics.Param.ENTRY))
        assertEquals("opened", events[7].second.getString(Analytics.Param.RESULT))
        assertNull(events[7].second.getString(Analytics.Param.REASON))
        assertEquals("arrived", events[8].second.getString(Analytics.Param.RESULT))
        assertEquals(42L, events[8].second.getLong(Analytics.Param.DURATION_SEC))
        assertEquals("submit", events[9].second.getString(Analytics.Param.ACTION))
        assertEquals("not_found", events[9].second.getString(Analytics.Param.RESULT))
        assertNull(events[9].second.getString(Analytics.Param.RANK_ROUTE))
        assertEquals("failed", events[10].second.getString(Analytics.Param.RESULT))
        assertEquals("higher_tier_active", events[10].second.getString(Analytics.Param.REASON))
    }

    @Test
    fun `server deny event respects process budget`() {
        val (analytics, events) = recorder()
        repeat(40) {
            analytics.rankGateServerEvent(
                route = TemplateRoute.YEAR_RANK,
                requiredTier = MembershipTier.MAX,
                currentTier = Analytics.UserTier.PRO,
                result = Analytics.RankServerDenyResult.PLAN_REQUIRED,
                hadTicket = false,
            )
        }
        assertEquals(30, events.size)
        assertEquals("no_ticket", events.first().second.getString(Analytics.Param.METHOD))
    }

    @Test
    fun `activity-scoped tracker holder shares dedup and unlock state across multi-tab fragments`() {
        val (analytics, events) = recorder()
        val holder = RankGateTrackerHolder()
        var currentTier = MembershipTier.FREE
        val tab1Tracker = holder.getOrCreate(analytics, { currentTier }, { true })
        val tab2Tracker = holder.getOrCreate(analytics, { currentTier }, { true })
        assertSame(tab1Tracker, tab2Tracker)

        val footer = RankUpgradeFooterItem(
            route = TemplateRoute.MONTH_RANK,
            requiredTier = MembershipTier.PRO,
            previewCount = 20,
        )
        // Both sibling tabs observe initial gated state and preview truncation
        tab1Tracker.onEntitlementChanged(TemplateRoute.MONTH_RANK, EntitlementSnapshot(MembershipTier.FREE, rankGateEnabled = true))
        tab2Tracker.onEntitlementChanged(TemplateRoute.MONTH_RANK, EntitlementSnapshot(MembershipTier.FREE, rankGateEnabled = true))
        tab1Tracker.onPreviewGated(footer)
        tab2Tracker.onPreviewGated(footer)
        tab1Tracker.onFooterAttached(footer)
        tab2Tracker.onFooterAttached(footer)

        // Both sibling tabs observe unlock simultaneously upon returning from checkout
        currentTier = MembershipTier.PRO
        tab1Tracker.onEntitlementChanged(TemplateRoute.MONTH_RANK, EntitlementSnapshot(MembershipTier.PRO, rankGateEnabled = true))
        tab2Tracker.onEntitlementChanged(TemplateRoute.MONTH_RANK, EntitlementSnapshot(MembershipTier.PRO, rankGateEnabled = true))

        assertEquals(
            listOf(
                Analytics.Event.RANK_GATE_PREVIEW,
                Analytics.Event.RANK_GATE_FOOTER_VIEW,
                Analytics.Event.RANK_GATE_UNLOCKED,
            ),
            events.map { it.first },
        )
    }
}
