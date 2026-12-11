package ceui.pixiv.cache

import android.app.Application
import ceui.lisa.utils.Params
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.actions.FollowVisibility
import ceui.pixiv.api.model.Illust
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ObjectPoolStateFlowTest {

    @Before
    fun setUp() {
        FollowVisibility.clearAll()
    }

    @After
    fun tearDown() {
        FollowVisibility.clearAll()
    }

    @Test
    fun `observe exposes StateFlow truth and lazy LiveData bridge stays synchronized`() = runTest {
        val id = 910_000_001L
        val flow = ObjectPool.observeIllust(id)
        assertNull(flow.value)
        assertNull(ObjectPool.current<Illust>(id))

        val initial = Illust(id = id, title = "first", caption = "keep me", is_bookmarked = false)
        ObjectPool.updateIllust(initial)

        assertEquals(initial, flow.value)
        assertEquals(initial, ObjectPool.current<Illust>(id))
        // Legacy LiveData bridge reads synchronously even with zero observers attached.
        assertEquals(initial, ObjectPool.getIllust(id).value)

        // Subsequent partial update preserves non-blank caption and updates both StateFlow and LiveData.
        ObjectPool.updateIllust(Illust(id = id, title = "first", caption = "", is_bookmarked = true))
        assertEquals(true, flow.value?.is_bookmarked)
        assertEquals("keep me", flow.value?.caption)
        assertEquals(true, ObjectPool.getIllust(id).value?.is_bookmarked)
    }

    @Test
    fun `off-main thread update immediately publishes to StateFlow without throwing`() {
        val id = 910_000_002L
        val flow = ObjectPool.observeIllust(id)
        val latch = CountDownLatch(1)
        var failure: Throwable? = null
        Thread {
            try {
                ObjectPool.updateIllust(Illust(id = id, title = "bg", is_bookmarked = true))
            } catch (t: Throwable) {
                failure = t
            } finally {
                latch.countDown()
            }
        }.start()
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertNull(failure)
        assertEquals(true, flow.value?.is_bookmarked)
    }

    @Test
    fun `observeFollowState unifies ObjectPool user follow and FollowVisibility private flag`() = runTest {
        val userId = 910_000_003L
        val received = mutableListOf<UserFollowState>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            ObjectPool.observeFollowState(userId).take(5).toList(received)
        }

        ObjectPool.updateUser(User(id = userId, name = "artist", is_followed = false))
        FollowVisibility.writeLocal(userId, Params.TYPE_PRIVATE)
        ObjectPool.followUser(userId)
        FollowVisibility.writeLocal(userId, Params.TYPE_PUBLIC)
        ObjectPool.unFollowUser(userId)

        job.join()

        // Initial (null, false) -> (false, false) -> (true, true) -> (true, false) -> (false, false)
        assertEquals(
            listOf(
                UserFollowState(isFollowed = null, isPrivate = false),
                UserFollowState(isFollowed = false, isPrivate = false),
                UserFollowState(isFollowed = true, isPrivate = true),
                UserFollowState(isFollowed = true, isPrivate = false),
                UserFollowState(isFollowed = false, isPrivate = false),
            ),
            received,
        )
    }

    @Test
    fun `resetViewerStateOnAccountSwitch and FollowVisibility clearAll wipe cross-account state`() = runTest {
        val illustId = 910_000_004L
        val userId = 910_000_005L
        val novelId = 910_000_006L

        ObjectPool.updateIllustTrusted(
            Illust(
                id = illustId,
                is_bookmarked = true,
                user = User(id = userId, name = "author", is_followed = true),
            ),
        )
        ObjectPool.update(Novel(id = novelId, is_bookmarked = true))
        FollowVisibility.writeLocal(userId, Params.TYPE_PRIVATE)

        assertTrue(FollowVisibility.isPrivate(userId))
        assertEquals(true, ObjectPool.current<Illust>(illustId)?.is_bookmarked)
        assertEquals(true, ObjectPool.current<User>(userId)?.is_followed)
        assertEquals(true, ObjectPool.current<Novel>(novelId)?.is_bookmarked)

        FollowVisibility.clearAll()
        ObjectPool.resetViewerStateOnAccountSwitch()

        assertFalse(FollowVisibility.isPrivate(userId))
        assertNull(ObjectPool.current<Illust>(illustId)?.is_bookmarked)
        assertNull(ObjectPool.current<Illust>(illustId)?.user?.is_followed)
        assertNull(ObjectPool.current<User>(userId)?.is_followed)
        assertNull(ObjectPool.current<Novel>(novelId)?.is_bookmarked)
        assertFalse(ObjectPool.isIllustViewerStateTrusted(illustId))
    }

    @Test
    fun `active StateFlow collector protects entry from LRU eviction`() = runTest {
        val pinnedId = 910_100_000L
        val pinnedFlow = ObjectPool.observeIllust(pinnedId)
        ObjectPool.updateIllust(Illust(id = pinnedId, title = "pinned"))

        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            pinnedFlow.collect { }
        }

        // Insert more than MAX_ENTRIES (2048) unreferenced illusts to trigger LRU trimming.
        for (i in 1..2100) {
            ObjectPool.updateIllust(Illust(id = pinnedId + i, title = "ephemeral-$i"))
        }

        // Pinned entry must still reside in the pool because its StateFlow has an active subscriber.
        assertEquals("pinned", ObjectPool.current<Illust>(pinnedId)?.title)
        collectJob.cancel()
    }

    @Test
    fun `followUser and unFollowUser create User entry when absent and notify observeFollowState`() = runTest {
        val userId = 910_200_001L
        assertNull(ObjectPool.current<User>(userId))

        val received = mutableListOf<UserFollowState>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            ObjectPool.observeFollowState(userId).take(3).toList(received)
        }

        ObjectPool.followUser(userId)
        ObjectPool.unFollowUser(userId)

        job.join()

        assertEquals(
            listOf(
                UserFollowState(isFollowed = null, isPrivate = false),
                UserFollowState(isFollowed = true, isPrivate = false),
                UserFollowState(isFollowed = false, isPrivate = false),
            ),
            received,
        )
    }

    @Test
    fun `current reflects updated follow state immediately inside observeFollowState collector even with LiveData bridge attached`() = runTest {
        val userId = 910_200_002L
        ObjectPool.updateUser(User(id = userId, name = "author", is_followed = false))
        // 触发懒建 LiveData 桥，复现 StateFlow 先于 bridgeLiveData 分发的时序
        assertEquals(false, ObjectPool.get<User>(userId).value?.is_followed)

        val currentInsideCollector = mutableListOf<Boolean?>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            ObjectPool.observeFollowState(userId).take(2).collect {
                currentInsideCollector += ObjectPool.current<User>(userId)?.is_followed
            }
        }

        ObjectPool.followUser(userId)
        job.join()

        assertEquals(listOf(false, true), currentInsideCollector)
    }
}
