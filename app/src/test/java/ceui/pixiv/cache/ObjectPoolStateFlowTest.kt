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
    fun `followUser and unFollowUser notify observeFollowState without inserting shell User when absent`() = runTest {
        val userId = 910_200_001L
        assertNull(ObjectPool.current<User>(userId))
        assertNull(ObjectPool.currentUserFollowed(userId))

        val received = mutableListOf<UserFollowState>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            ObjectPool.observeFollowState(userId).take(3).toList(received)
        }

        ObjectPool.followUser(userId)
        assertEquals(true, ObjectPool.currentUserFollowed(userId))
        assertNull("缺 User 时不得插入无昵称空壳 User", ObjectPool.current<User>(userId))
        assertNull("兼容 LiveData 桥同样不得暴露空壳 User", ObjectPool.get<User>(userId).value)

        ObjectPool.unFollowUser(userId)
        assertEquals(false, ObjectPool.currentUserFollowed(userId))
        assertNull(ObjectPool.current<User>(userId))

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
    fun `follow-only state survives seedUntrusted and is cleared on account switch`() = runTest {
        val userId = 910_200_003L
        ObjectPool.followUser(userId)
        assertEquals(true, ObjectPool.currentUserFollowed(userId))
        assertTrue(ObjectPool.isViewerStateTrusted(userId, ceui.lisa.models.ObjectSpec.KUser))

        // 不可信来源经过时不该降级已有的权威关注态，且入池的真实 User 应保留已关注
        ObjectPool.seedUntrusted(
            Illust(
                id = 910_200_003_1L,
                user = User(id = userId, name = "real-author", is_followed = false),
            )
        )
        assertTrue(ObjectPool.isViewerStateTrusted(userId, ceui.lisa.models.ObjectSpec.KUser))
        assertEquals("real-author", ObjectPool.current<User>(userId)?.name)
        assertEquals(true, ObjectPool.current<User>(userId)?.is_followed)
        assertEquals(true, ObjectPool.currentUserFollowed(userId))

        // 仅含关注态（无 User 实体）的条目切号后也必须清空
        val absentUserId = 910_200_004L
        val states = mutableListOf<UserFollowState>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            ObjectPool.observeFollowState(absentUserId).take(3).toList(states)
        }
        ObjectPool.followUser(absentUserId)
        ObjectPool.resetViewerStateOnAccountSwitch()
        job.join()

        assertNull(ObjectPool.currentUserFollowed(absentUserId))
        assertEquals(
            listOf(
                UserFollowState(isFollowed = null, isPrivate = false),
                UserFollowState(isFollowed = true, isPrivate = false),
                UserFollowState(isFollowed = null, isPrivate = false),
            ),
            states,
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
                currentInsideCollector += ObjectPool.currentUserFollowed(userId)
            }
        }

        ObjectPool.followUser(userId)
        job.join()

        assertEquals(listOf(false, true), currentInsideCollector)
    }

    @Test
    fun `comment_access_control survives list merges and updates atomically from comments endpoints`() {
        val illustId = 910_300_001L
        val novelId = 910_300_002L
        ObjectPool.update(Illust(id = illustId, title = "detail", comment_access_control = 1), isFullVersion = true)

        // 列表接口不带 comment_access_control（null），合池时必须保留已有的 1
        ObjectPool.updateIllust(Illust(id = illustId, title = "list", comment_access_control = null))
        assertEquals(1, ObjectPool.current<Illust>(illustId)?.comment_access_control)
        assertTrue(ObjectPool.current<Illust>(illustId)?.isCommentsDisabled == true)

        // 评论接口或详情接口回写 0 时正确解锁
        ObjectPool.updateIllustCommentAccessControl(illustId, 0)
        assertEquals(0, ObjectPool.current<Illust>(illustId)?.comment_access_control)
        assertFalse(ObjectPool.current<Illust>(illustId)?.isCommentsDisabled == true)

        // 小说同口径：列表不覆盖已有 1，回写可更新
        ObjectPool.update(Novel(id = novelId, title = "novel", comment_access_control = 1))
        ObjectPool.update(Novel(id = novelId, title = "novel-list", comment_access_control = null))
        assertEquals(1, ObjectPool.current<Novel>(novelId)?.comment_access_control)
        assertTrue(ObjectPool.current<Novel>(novelId)?.isCommentsDisabled == true)

        ObjectPool.updateNovelCommentAccessControl(novelId, 0)
        assertEquals(0, ObjectPool.current<Novel>(novelId)?.comment_access_control)
        assertFalse(ObjectPool.current<Novel>(novelId)?.isCommentsDisabled == true)
    }

    @Test
    fun `typed mergeKeepingExisting preserves non-blank strings lists and isWebCaptionEmpty across models`() {
        val oldIllust = Illust(
            id = 910_400_001L,
            title = "old title",
            caption = "rich detail caption",
            tags = listOf(ceui.loxia.Tag(name = "tag1")),
            tools = listOf("CSP"),
            total_bookmarks = 42,
            comment_access_control = 1,
            is_bookmarked = false,
            isWebCaptionEmpty = false,
        )
        val freshPartialIllust = Illust(
            id = 910_400_001L,
            title = "new title",
            caption = "",
            tags = emptyList(),
            tools = null,
            total_bookmarks = 99,
            comment_access_control = null,
            is_bookmarked = true,
        )
        val mergedIllust = ObjectPool.mergeKeepingExisting(
            Illust::class.java,
            oldIllust,
            freshPartialIllust,
        ) as Illust
        assertEquals("new title", mergedIllust.title)
        assertEquals("rich detail caption", mergedIllust.caption)
        assertEquals(listOf(ceui.loxia.Tag(name = "tag1")), mergedIllust.tags)
        assertEquals(listOf("CSP"), mergedIllust.tools)
        assertEquals(99, mergedIllust.total_bookmarks)
        assertEquals(1, mergedIllust.comment_access_control)
        assertEquals(true, mergedIllust.is_bookmarked)

        // isWebCaptionEmpty survives when fresh caption is empty, clears when fresh brings real caption
        val webEmptyOld = Illust(id = 910_400_002L, caption = "", isWebCaptionEmpty = true)
        val mergedStillEmpty = ObjectPool.mergeKeepingExisting(
            Illust::class.java,
            webEmptyOld,
            Illust(id = 910_400_002L, caption = null),
        ) as Illust
        assertTrue(mergedStillEmpty.isWebCaptionEmpty)

        val mergedWithCaption = ObjectPool.mergeKeepingExisting(
            Illust::class.java,
            webEmptyOld,
            Illust(id = 910_400_002L, caption = "now present"),
        ) as Illust
        assertFalse(mergedWithCaption.isWebCaptionEmpty)
        assertEquals("now present", mergedWithCaption.caption)

        // User & Article typed merges keep non-blank old fields while updating fresh non-null fields
        val mergedUser = ObjectPool.mergeKeepingExisting(
            User::class.java,
            User(id = 910_400_003L, name = "Artist", comment = "bio", is_followed = true),
            User(id = 910_400_003L, name = "", comment = null, is_followed = false),
        ) as User
        assertEquals("Artist", mergedUser.name)
        assertEquals("bio", mergedUser.comment)
        assertEquals(false, mergedUser.is_followed)

        val mergedArticle = ObjectPool.mergeKeepingExisting(
            ceui.pixiv.api.model.Article::class.java,
            ceui.pixiv.api.model.Article(id = 910_400_004L, title = "Art", thumbnail = "https://img"),
            ceui.pixiv.api.model.Article(id = 910_400_004L, title = "", category = "spotlight"),
        ) as ceui.pixiv.api.model.Article
        assertEquals("Art", mergedArticle.title)
        assertEquals("https://img", mergedArticle.thumbnail)
        assertEquals("spotlight", mergedArticle.category)
    }
}
