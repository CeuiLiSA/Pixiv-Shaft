package ceui.pixiv.analytics

import android.app.Application
import android.os.Bundle
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.LoadState
import ceui.pixiv.ui.prime.CorpusFeedResultReporter
import ceui.pixiv.ui.prime.CorpusSelector
import ceui.pixiv.ui.prime.CorpusWorksIllustFeedFragment
import ceui.pixiv.ui.prime.CorpusWorksQuery
import ceui.pixiv.ui.prime.PersonalTopicSourceKind
import ceui.pixiv.ui.prime.corpusQueryTermCount
import ceui.pixiv.ui.prime.minBookmarksToFilterValue
import ceui.pixiv.ui.prime.toAnalyticsScope
import ceui.pixiv.ui.prime.toChannelMethod
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CorpusAnalyticsTest {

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
    fun `all nine corpus events populate exact bounded parameters without PII or raw query text`() {
        val (analytics, events) = recorder()

        analytics.corpusEntry(
            entry = Analytics.CorpusEntry.SEARCH_HOME_HUB_CTA,
            scope = Analytics.CorpusScope.EXPLORE,
            currentTier = Analytics.UserTier.FREE,
        )
        analytics.corpusTabSelect(
            scope = Analytics.CorpusScope.CHANNELS,
            trigger = Analytics.CorpusTabTrigger.SELECT,
            currentTier = Analytics.UserTier.PRO,
        )
        analytics.corpusFilter(
            scope = Analytics.CorpusScope.WORKS,
            key = Analytics.CorpusFilterKey.ADVANCED_SHEET,
            value = Analytics.CorpusFilterValue.APPLY,
            currentTier = Analytics.UserTier.MAX,
            method = Analytics.CorpusFilterMethod.SHEET,
            itemCount = 3,
        )
        analytics.corpusSearch(
            scope = Analytics.CorpusScope.CORPUS,
            trigger = Analytics.CorpusSearchTrigger.QUICK_SUGGESTION,
            outcome = Analytics.CorpusSearchOutcome.SUBMITTED,
            currentTier = Analytics.UserTier.MAX,
            submode = Analytics.CorpusSearchSubmode.KEYWORD,
            termCount = 2,
        )
        analytics.corpusSearch(
            scope = Analytics.CorpusScope.WORKS,
            trigger = Analytics.CorpusSearchTrigger.SUBMIT_BUTTON,
            outcome = Analytics.CorpusSearchOutcome.EMPTY,
            currentTier = Analytics.UserTier.FREE,
            submode = Analytics.CorpusSearchSubmode.ILLUST,
            termCount = 0,
        )
        analytics.corpusFeedResult(
            scope = Analytics.CorpusScope.WORKS,
            result = Analytics.CorpusFeedResult.INCOMPLETE,
            submode = Analytics.CorpusSearchSubmode.MANGA,
            itemCount = 18,
            currentTier = Analytics.UserTier.PRO,
        )
        analytics.corpusChannel(
            action = Analytics.CorpusChannelAction.CREATE,
            currentTier = Analytics.UserTier.MAX,
            entry = Analytics.CorpusChannelEntry.CHANNELS_FAB,
            method = Analytics.CorpusChannelMethod.EXCLUDE_AI,
            itemCount = 5,
        )
        analytics.corpusChannel(
            action = Analytics.CorpusChannelAction.EDITOR_VALIDATION_FAIL,
            currentTier = Analytics.UserTier.FREE,
            entry = Analytics.CorpusChannelEntry.TAG_DETAIL,
            validationError = Analytics.CorpusChannelValidationError.WITHHELD,
        )
        analytics.corpusTagAction(
            scope = Analytics.CorpusScope.TAGS,
            action = Analytics.CorpusTagAction.LOCAL_FILTER,
            currentTier = Analytics.UserTier.MAX,
            itemCount = 12,
        )
        analytics.corpusArtistAction(
            scope = Analytics.CorpusScope.ARTIST_WORKS,
            action = Analytics.CorpusArtistAction.OPEN_PROFILE,
            method = Analytics.CorpusInteractionMethod.AVATAR,
            currentTier = Analytics.UserTier.FREE,
        )
        analytics.corpusFeedAction(
            scope = Analytics.CorpusScope.EXPLORE,
            action = Analytics.CorpusFeedAction.CONTINUE_PAGING,
            currentTier = Analytics.UserTier.MAX,
            method = Analytics.CorpusInteractionMethod.ILLUST,
            itemCount = 60,
        )

        assertEquals(
            listOf(
                Analytics.Event.CORPUS_ENTRY,
                Analytics.Event.CORPUS_TAB_SELECT,
                Analytics.Event.CORPUS_FILTER,
                Analytics.Event.CORPUS_SEARCH,
                Analytics.Event.CORPUS_SEARCH,
                Analytics.Event.CORPUS_FEED_RESULT,
                Analytics.Event.CORPUS_CHANNEL,
                Analytics.Event.CORPUS_CHANNEL,
                Analytics.Event.CORPUS_TAG_ACTION,
                Analytics.Event.CORPUS_ARTIST_ACTION,
                Analytics.Event.CORPUS_FEED_ACTION,
            ),
            events.map { it.first },
        )

        val entryParams = events[0].second
        assertEquals("search_home_hub_cta", entryParams.getString(Analytics.Param.ENTRY))
        assertEquals("explore", entryParams.getString(Analytics.Param.CORPUS_SCOPE))
        assertEquals("free", entryParams.getString(Analytics.Param.CURRENT_TIER))

        val tabParams = events[1].second
        assertEquals("channels", tabParams.getString(Analytics.Param.CORPUS_SCOPE))
        assertEquals("select", tabParams.getString(Analytics.Param.TRIGGER))
        assertEquals("pro", tabParams.getString(Analytics.Param.CURRENT_TIER))

        val filterParams = events[2].second
        assertEquals("works", filterParams.getString(Analytics.Param.CORPUS_SCOPE))
        assertEquals("advanced_sheet", filterParams.getString(Analytics.Param.FILTER_KEY))
        assertEquals("apply", filterParams.getString(Analytics.Param.FILTER_VALUE))
        assertEquals("sheet", filterParams.getString(Analytics.Param.METHOD))
        assertEquals(3L, filterParams.getLong(Analytics.Param.ITEM_COUNT))

        val searchOk = events[3].second
        assertEquals("corpus", searchOk.getString(Analytics.Param.CORPUS_SCOPE))
        assertEquals("quick_suggestion", searchOk.getString(Analytics.Param.TRIGGER))
        assertEquals("submitted", searchOk.getString(Analytics.Param.RESULT))
        assertEquals("keyword", searchOk.getString(Analytics.Param.METHOD))
        assertEquals(2L, searchOk.getLong(Analytics.Param.TERM_COUNT))

        val searchEmpty = events[4].second
        assertEquals("empty", searchEmpty.getString(Analytics.Param.RESULT))
        assertFalse(searchEmpty.containsKey(Analytics.Param.TERM_COUNT))

        val feedResult = events[5].second
        assertEquals("incomplete", feedResult.getString(Analytics.Param.RESULT))
        assertEquals("manga", feedResult.getString(Analytics.Param.METHOD))
        assertEquals(18L, feedResult.getLong(Analytics.Param.ITEM_COUNT))

        val channelCreate = events[6].second
        assertEquals("create", channelCreate.getString(Analytics.Param.ACTION))
        assertEquals("channels_fab", channelCreate.getString(Analytics.Param.ENTRY))
        assertEquals("exclude_ai", channelCreate.getString(Analytics.Param.METHOD))
        assertEquals(5L, channelCreate.getLong(Analytics.Param.ITEM_COUNT))
        assertNull(channelCreate.getString(Analytics.Param.REASON))

        val channelValidation = events[7].second
        assertEquals("editor_validation_fail", channelValidation.getString(Analytics.Param.ACTION))
        assertEquals("withheld", channelValidation.getString(Analytics.Param.REASON))

        val tagFilter = events[8].second
        assertEquals("tags", tagFilter.getString(Analytics.Param.CORPUS_SCOPE))
        assertEquals("local_filter", tagFilter.getString(Analytics.Param.ACTION))
        assertEquals(12L, tagFilter.getLong(Analytics.Param.ITEM_COUNT))

        val artistAction = events[9].second
        assertEquals("artist_works", artistAction.getString(Analytics.Param.CORPUS_SCOPE))
        assertEquals("open_profile", artistAction.getString(Analytics.Param.ACTION))
        assertEquals("avatar", artistAction.getString(Analytics.Param.METHOD))

        val feedAction = events[10].second
        assertEquals("continue_paging", feedAction.getString(Analytics.Param.ACTION))
        assertEquals("illust", feedAction.getString(Analytics.Param.METHOD))
        assertEquals(60L, feedAction.getLong(Analytics.Param.ITEM_COUNT))
    }

    @Test
    fun `corpus auxiliary failure actions classify cause and obey process budget without throttling normal actions`() {
        val (analytics, events) = recorder()

        repeat(40) { idx ->
            analytics.corpusFeedAction(
                scope = if (idx % 2 == 0) Analytics.CorpusScope.STATS else Analytics.CorpusScope.WORKS,
                action = if (idx % 2 == 0) {
                    Analytics.CorpusFeedAction.STATS_LOAD_FAIL
                } else {
                    Analytics.CorpusFeedAction.FILTER_BUCKETS_FAIL
                },
                currentTier = Analytics.UserTier.FREE,
                method = if (idx % 2 == 0) null else Analytics.CorpusInteractionMethod.MONTH,
                failureCause = SocketTimeoutException("read timed out"),
            )
        }
        assertEquals(30, events.size)
        assertEquals("network_timeout", events.first().second.getString(Analytics.Param.REASON))
        assertEquals("month", events[1].second.getString(Analytics.Param.METHOD))

        // Normal user actions (like retry) must remain unaffected after failure budget exhaustion.
        analytics.corpusFeedAction(
            scope = Analytics.CorpusScope.STATS,
            action = Analytics.CorpusFeedAction.STATS_RETRY,
            currentTier = Analytics.UserTier.FREE,
        )
        assertEquals(31, events.size)
        assertEquals("stats_retry", events.last().second.getString(Analytics.Param.ACTION))
        assertNull(events.last().second.getString(Analytics.Param.REASON))
    }

    @Test
    fun `feed result reporter deduplicates by refreshGeneration, survives config change, and prioritizes outcomes`() {
        val (analytics, events) = recorder()
        val reporter = CorpusFeedResultReporter()

        // Not loaded yet or still loading or restored from disk cache -> ignored
        reporter.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.EXPLORE,
            submode = Analytics.CorpusSearchSubmode.ILLUST,
            state = FeedUiState(hasLoadedOnce = false, refresh = LoadState.Loading, refreshGeneration = 1),
            contentCount = 0,
            isLocked = false,
            previewLimit = null,
            currentTier = Analytics.UserTier.FREE,
        )
        reporter.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.EXPLORE,
            submode = Analytics.CorpusSearchSubmode.ILLUST,
            state = FeedUiState(hasLoadedOnce = true, refresh = LoadState.Idle, itemsFromCache = true, refreshGeneration = 1),
            contentCount = 30,
            isLocked = false,
            previewLimit = 30,
            currentTier = Analytics.UserTier.FREE,
        )
        assertEquals(0, events.size)

        // Generation 1 settles in preview state (200 raw items truncated to 30 preview items) -> reported once with item_count=30
        val gen1 = FeedUiState(hasLoadedOnce = true, refresh = LoadState.Idle, reachedEnd = true, refreshGeneration = 1)
        reporter.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.TAGS,
            submode = Analytics.CorpusSearchSubmode.TAGS_CATALOG,
            state = gen1,
            contentCount = 200,
            isLocked = false,
            previewLimit = 30,
            currentTier = Analytics.UserTier.FREE,
        )
        // Same generation (append or bookmark mutation) -> ignored
        reporter.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.TAGS,
            submode = Analytics.CorpusSearchSubmode.TAGS_CATALOG,
            state = gen1.copy(structureVersion = 4),
            contentCount = 200,
            isLocked = false,
            previewLimit = 30,
            currentTier = Analytics.UserTier.FREE,
        )
        assertEquals(1, events.size)
        assertEquals("preview", events[0].second.getString(Analytics.Param.RESULT))
        assertEquals(30L, events[0].second.getLong(Analytics.Param.ITEM_COUNT))

        // Configuration change: save and restore preserves generation dedup
        val saved = Bundle()
        reporter.saveState(saved)
        val restored = CorpusFeedResultReporter()
        restored.restoreState(saved)
        restored.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.TAGS,
            submode = Analytics.CorpusSearchSubmode.TAGS_CATALOG,
            state = gen1,
            contentCount = 200,
            isLocked = false,
            previewLimit = 30,
            currentTier = Analytics.UserTier.FREE,
        )
        assertEquals(1, events.size)

        // Generation 2 (pull-to-refresh) settles locked with 0 items -> LOCKED beats EMPTY
        restored.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.EXPLORE,
            submode = Analytics.CorpusSearchSubmode.NOVEL,
            state = FeedUiState(hasLoadedOnce = true, refresh = LoadState.Idle, refreshGeneration = 2),
            contentCount = 0,
            isLocked = true,
            previewLimit = 30,
            currentTier = Analytics.UserTier.FREE,
        )
        // Generation 3 settles incomplete even while preview-gated -> INCOMPLETE beats PREVIEW, count capped to previewLimit
        restored.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.WORKS,
            submode = Analytics.CorpusSearchSubmode.ILLUST,
            state = FeedUiState(hasLoadedOnce = true, refresh = LoadState.Idle, reachedEnd = false, refreshGeneration = 3),
            contentCount = 12,
            isLocked = false,
            previewLimit = 30,
            isIncomplete = true,
            currentTier = Analytics.UserTier.PRO,
        )
        // Generation 4 settles empty -> EMPTY
        restored.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.ARTIST_WORKS,
            submode = Analytics.CorpusSearchSubmode.ILLUST,
            state = FeedUiState(hasLoadedOnce = true, refresh = LoadState.Idle, reachedEnd = true, refreshGeneration = 4),
            contentCount = 0,
            isLocked = false,
            previewLimit = 30,
            currentTier = Analytics.UserTier.MAX,
        )
        // Generation 5 settles sparse gated result (5 items <= 30 & reachedEnd=true) -> NOT truncated, reports OK
        restored.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.WORKS,
            submode = Analytics.CorpusSearchSubmode.ILLUST,
            state = FeedUiState(hasLoadedOnce = true, refresh = LoadState.Idle, reachedEnd = true, refreshGeneration = 5),
            contentCount = 5,
            isLocked = false,
            previewLimit = 30,
            currentTier = Analytics.UserTier.FREE,
        )
        // Generation 6 settles gated result with more pages behind gate (30 items & reachedEnd=false) -> PREVIEW
        restored.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.EXPLORE,
            submode = Analytics.CorpusSearchSubmode.ILLUST,
            state = FeedUiState(hasLoadedOnce = true, refresh = LoadState.Idle, reachedEnd = false, refreshGeneration = 6),
            contentCount = 30,
            isLocked = false,
            previewLimit = 30,
            currentTier = Analytics.UserTier.FREE,
        )

        assertEquals(
            listOf("preview", "locked", "incomplete", "empty", "ok", "preview"),
            events.map { it.second.getString(Analytics.Param.RESULT) },
        )
        assertEquals(5L, events[4].second.getLong(Analytics.Param.ITEM_COUNT))
        assertEquals(30L, events[5].second.getLong(Analytics.Param.ITEM_COUNT))
    }

    @Test
    fun `corpus works feed preserves explicit analyticsScope override for search corpus tag mode`() {
        val searchTagFragment = CorpusWorksIllustFeedFragment.newInstance(
            query = CorpusWorksQuery(selector = CorpusSelector.Tag("Blue Archive")),
            analyticsScope = Analytics.CorpusScope.CORPUS,
        )
        assertEquals("CORPUS", searchTagFragment.requireArguments().getString("cw_analytics_scope"))

        val tagDetailFragment = CorpusWorksIllustFeedFragment.newInstance(
            query = CorpusWorksQuery(selector = CorpusSelector.Tag("Blue Archive")),
        )
        assertEquals("TAG_DETAIL", tagDetailFragment.requireArguments().getString("cw_analytics_scope"))
    }

    @Test
    fun `corpus analytics support helpers map thresholds, scopes, and query term counts accurately`() {
        assertEquals(Analytics.CorpusFilterValue.BM_ANY, minBookmarksToFilterValue(0))
        assertEquals(Analytics.CorpusFilterValue.BM_1K, minBookmarksToFilterValue(1_000))
        assertEquals(Analytics.CorpusFilterValue.BM_5K, minBookmarksToFilterValue(5_000))
        assertEquals(Analytics.CorpusFilterValue.BM_10K, minBookmarksToFilterValue(10_000))
        assertEquals(Analytics.CorpusFilterValue.BM_30K, minBookmarksToFilterValue(30_000))

        assertEquals(Analytics.CorpusScope.EXPLORE, CorpusWorksQuery(CorpusSelector.All).toAnalyticsScope())
        assertEquals(Analytics.CorpusScope.TAG_DETAIL, CorpusWorksQuery(CorpusSelector.Tag("原神")).toAnalyticsScope())
        assertEquals(Analytics.CorpusScope.ARTIST_WORKS, CorpusWorksQuery(CorpusSelector.Artist(42L)).toAnalyticsScope())
        assertEquals(Analytics.CorpusScope.CORPUS, CorpusWorksQuery(CorpusSelector.Keyword("miku")).toAnalyticsScope())

        assertEquals(Analytics.CorpusChannelMethod.PINNED, PersonalTopicSourceKind.PINNED.toChannelMethod())
        assertEquals(Analytics.CorpusChannelMethod.RECENT_SEARCH, PersonalTopicSourceKind.RECENT_SEARCH.toChannelMethod())
        assertEquals(Analytics.CorpusChannelMethod.PROFILE, PersonalTopicSourceKind.PROFILE.toChannelMethod())

        assertEquals(0, corpusQueryTermCount("   "))
        assertEquals(1, corpusQueryTermCount("BlueArchive"))
        assertEquals(3, corpusQueryTermCount("  Blue   Archive   10000users入り "))
    }
}
