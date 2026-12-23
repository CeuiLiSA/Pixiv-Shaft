package ceui.pixiv.events

import android.app.Application
import ceui.lisa.database.DownloadEntity
import ceui.lisa.model.ListIllust
import ceui.lisa.utils.Params
import ceui.pixiv.communication.CommunicationScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppEventBusTest {

    private lateinit var scope: CommunicationScope
    private lateinit var bus: AppEventBus

    @Before
    fun setUp() {
        scope = CommunicationScope()
        bus = AppEventBus(scope)
    }

    @After
    fun tearDown() {
        scope.close()
    }

    @Test
    fun `all 7 typed topics deliver events cleanly`() = runTest {
        var bookmarkFilter: BookmarkFilterChanged? = null
        var reaction: ContentReactionChanged? = null
        var watchLater: WatchLaterChanged? = null
        var profileReady: DiscoveryProfileReady? = null
        var downloadFinished: DownloadFinished? = null
        var r18Changed: R18FilterChanged? = null
        var feedSync: FeedDetailSyncEvent? = null

        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val jobs = listOf(
            backgroundScope.launch(dispatcher) { bookmarkFilter = bus.bookmarkFilters.events.first() },
            backgroundScope.launch(dispatcher) { reaction = bus.contentReactions.events.first() },
            backgroundScope.launch(dispatcher) { watchLater = bus.watchLaterChanges.events.first() },
            backgroundScope.launch(dispatcher) { profileReady = bus.discoveryProfileReady.events.first() },
            backgroundScope.launch(dispatcher) { downloadFinished = bus.downloadFinished.events.first() },
            backgroundScope.launch(dispatcher) { r18Changed = bus.r18FilterChanges.events.first() },
            backgroundScope.launch(dispatcher) { feedSync = bus.feedDetailSync.events.first() },
        )

        val dlEntity = DownloadEntity().apply { fileName = "demo.png" }
        val page = ListIllust()

        bus.publishBookmarkFilter(BookmarkFilterChanged.Illust("landscape", Params.TYPE_PUBLIC))
        bus.publishReaction(ContentReactionChanged.IllustBookmark(1234567890123L, true))
        bus.publishWatchLaterChanged(2)
        bus.publishDiscoveryProfileReady()
        bus.publishDownloadFinished(dlEntity)
        bus.publishR18FilterChanged()
        bus.publishFeedScrollToPosition("uuid-1", 7, 999L)

        jobs.forEach { it.join() }

        assertEquals(BookmarkFilterChanged.Illust("landscape", Params.TYPE_PUBLIC), bookmarkFilter)
        assertEquals(ContentReactionChanged.IllustBookmark(1234567890123L, true), reaction)
        assertEquals(WatchLaterChanged(2), watchLater)
        assertEquals(DiscoveryProfileReady, profileReady)
        assertEquals(dlEntity, downloadFinished?.entity)
        assertEquals(R18FilterChanged, r18Changed)
        assertEquals(FeedDetailSyncEvent.ScrollToPosition("uuid-1", 7, 999L), feedSync)

        // AppendPage / AppendRelated helpers also route cleanly.
        val appendDeferred = mutableListOf<FeedDetailSyncEvent>()
        val syncJob = backgroundScope.launch(dispatcher) {
            bus.feedDetailSync.events.collect { appendDeferred += it }
        }
        bus.publishFeedAppendPage("uuid-2", page)
        bus.publishFeedAppendRelated(42L, "uuid-3", page)
        assertEquals(2, appendDeferred.size)
        assertTrue(appendDeferred[0] is FeedDetailSyncEvent.AppendPage)
        assertTrue(appendDeferred[1] is FeedDetailSyncEvent.AppendRelated)
        syncJob.cancel()
    }

    @Test
    fun `off-thread tryPublish delivers safely to active collector`() = runTest {
        val received = mutableListOf<ContentReactionChanged>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            bus.contentReactions.events.collect { received += it }
        }

        val latch = CountDownLatch(1)
        Thread {
            bus.publishReaction(ContentReactionChanged.UserFollow(42_000_000_001L, true))
            latch.countDown()
        }.start()
        assertTrue(latch.await(5, TimeUnit.SECONDS))

        assertEquals(listOf(ContentReactionChanged.UserFollow(42_000_000_001L, true)), received)
        job.cancel()
    }

    @Test
    fun `fromOrNull safely returns null for null or non-ServicesProvider context`() {
        assertNull(AppEventBus.fromOrNull(null))
        assertNull(AppEventBus.fromOrNull(RuntimeEnvironment.getApplication()))
        assertNull(RuntimeEnvironment.getApplication().appEventBusOrNull())
    }

    @Test
    fun `contentReactions handles deep navigation stacks exceeding legacy 256 cap`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val count = 300
        var received = 0
        val jobs = List(count) {
            backgroundScope.launch(dispatcher) {
                bus.contentReactions.events.collect { received += 1 }
            }
        }

        bus.publishReaction(ContentReactionChanged.IllustBookmark(777L, true))
        assertEquals(count, received)

        jobs.forEach { it.cancel() }
    }
}
