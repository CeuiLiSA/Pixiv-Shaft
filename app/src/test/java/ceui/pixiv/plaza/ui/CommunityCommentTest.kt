package ceui.pixiv.plaza.ui

import android.app.Application
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.SavedStateHandle
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Settings
import ceui.pixiv.plaza.CreateComment
import ceui.pixiv.plaza.CreatePost
import ceui.pixiv.plaza.DeletePost
import ceui.pixiv.plaza.PlazaActorMeta
import ceui.pixiv.plaza.PlazaApi
import ceui.pixiv.plaza.PlazaBlocks
import ceui.pixiv.plaza.PlazaCommentPage
import ceui.pixiv.plaza.PlazaCommentSummary
import ceui.pixiv.plaza.PlazaPage
import ceui.pixiv.plaza.PlazaPost
import ceui.pixiv.plaza.PlazaReaction
import ceui.pixiv.plaza.PlazaReportReceipt
import ceui.pixiv.plaza.PlazaReportRequest
import ceui.pixiv.plaza.PlazaTopicsPage
import ceui.pixiv.ui.artlist.ArtlistDetailTab
import ceui.pixiv.ui.artlist.ArtlistStickyTabBarView
import ceui.pixiv.ui.artlist.ArtlistStickyTabState
import com.bumptech.glide.Glide
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CommunityCommentTest {
    private val dispatcher = StandardTestDispatcher()
    private var oldSettings: Settings? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        oldSettings = Shaft.sSettings
        Shaft.sSettings = Settings()
    }

    @After
    fun tearDown() {
        Shaft.sSettings = oldSettings
        Dispatchers.resetMain()
    }

    private fun sampleComment(
        id: Long,
        uid: Long = 100L,
        name: String = "User$uid",
        text: String = "Great artlist!",
        replyTo: Long? = null,
        threadRootId: Long? = null,
        replyToUid: Long? = null,
        replyToName: String? = null,
        likeCount: Int = 0,
        liked: Boolean = false,
        replyCount: Int = 0,
        reactions: List<PlazaReaction> = emptyList(),
        repliesPreview: List<PlazaPost> = emptyList(),
    ) = PlazaPost(
        id = id,
        uid = uid,
        displayName = name,
        text = text,
        createdAt = System.currentTimeMillis() - 180_000L,
        objectId = null,
        objectType = null,
        replyTo = replyTo,
        likeCount = likeCount,
        replyCount = replyCount,
        liked = liked,
        images = emptyList(),
        reactions = reactions,
        commentTargetType = "artlist",
        commentTargetId = 77L,
        threadRootId = threadRootId,
        replyToUid = replyToUid,
        replyToDisplayName = replyToName,
        repliesPreview = repliesPreview,
    )

    @Test
    fun `store handles artlist comments, nested thread expansion, idempotent retry, likes and cascading deletes`() =
        runTest(dispatcher) {
            val child1 = sampleComment(
                id = 201L, uid = 20L, name = "Bob", text = "Agree!",
                replyTo = 101L, threadRootId = 101L, replyToUid = 10L, replyToName = "Alice",
            )
            val child2 = sampleComment(
                id = 202L, uid = 30L, name = "Carol", text = "Same here",
                replyTo = 201L, threadRootId = 101L, replyToUid = 20L, replyToName = "Bob",
            )
            val root = sampleComment(
                id = 101L, uid = 10L, name = "Alice", text = "Curator note",
                replyCount = 2, repliesPreview = listOf(child1),
            )
            val api = FakeCommentApi(
                rootPages = listOf(
                    PlazaCommentPage(items = listOf(root), nextBefore = null, totalCount = 3, rootCount = 1),
                ),
                threadReplies = mapOf(
                    101L to PlazaCommentPage(items = listOf(child2), nextAfter = null, totalCount = 2, rootCount = 2),
                ),
            )
            var currentUid = 10L
            val storeScope = CoroutineScope(SupervisorJob() + dispatcher)
            try {
                val store = CommunityCommentStore(
                    scope = storeScope,
                    targetType = "artlist",
                    targetId = 77L,
                    api = api,
                    currentUid = { currentUid },
                    currentName = { "Alice" },
                    currentAvatarUrl = { null },
                )

                // Initial load
                store.ensureLoaded()
                advanceUntilIdle()
                assertEquals(1, store.state.value.items.size)
                assertEquals(3, store.state.value.totalCount)

                // Expand thread loads remaining reply child2
                store.loadMoreReplies(root)
                advanceUntilIdle()
                val merged = mergedThreadReplies(store.state.value.items.single(), store.state.value.expansions[101L])
                assertEquals(listOf(201L, 202L), merged.map { it.id })
                assertEquals(0, remainingThreadRepliesCount(store.state.value.items.single(), merged.size, store.state.value.expansions[101L]))

                // Like nested child reply updates it in place
                store.like(child2)
                advanceUntilIdle()
                val likedChild2 = store.state.value.expansions[101L]!!.replies.single { it.id == 202L }
                assertTrue(likedChild2.liked)
                assertEquals(1, likedChild2.likeCount)

                // Idempotent retry reuses the same requestId after network error
                api.failNextCreate = true
                store.setReplyTarget(child2)
                store.send("Thanks!")
                advanceUntilIdle()
                assertEquals(1, api.createdRequests.size)
                val firstRequestId = api.createdRequests.single().requestId

                api.failNextCreate = false
                store.send("Thanks!")
                advanceUntilIdle()
                assertEquals(2, api.createdRequests.size)
                assertEquals(firstRequestId, api.createdRequests.last().requestId)
                assertEquals(4, store.state.value.totalCount)
                assertNotNull(store.consumeSent())
                assertNull(store.consumeSent())

                // Deleting child1 removes only child1 (backend DELETE only soft-deletes the target row)
                store.delete(child1)
                advanceUntilIdle()
                assertEquals(3, store.state.value.totalCount)
                assertEquals(2, store.state.value.items.single().replyCount)

                // Deleting root comment removes root + thread count and clears child replyTarget
                store.setReplyTarget(child2)
                assertEquals(child2.id, store.state.value.replyTarget?.commentId)
                store.delete(store.state.value.items.single())
                advanceUntilIdle()
                assertEquals(0, store.state.value.totalCount)
                assertNull(store.state.value.replyTarget)

                // Account change resets state cleanly
                currentUid = 99L
                store.resetForAccountChange()
                assertFalse(store.state.value.loadedOnce)
                assertTrue(store.state.value.items.isEmpty())
            } finally {
                storeScope.cancel()
            }
        }

    @Test
    fun `posting reply before expanding thread keeps server watermark and retry recovers pagination failure`() =
        runTest(dispatcher) {
            val child1 = sampleComment(id = 10L, uid = 20L, replyTo = 101L, threadRootId = 101L)
            val child2 = sampleComment(id = 11L, uid = 21L, replyTo = 101L, threadRootId = 101L)
            val child3 = sampleComment(id = 12L, uid = 22L, replyTo = 101L, threadRootId = 101L)
            val child4 = sampleComment(id = 13L, uid = 23L, replyTo = 101L, threadRootId = 101L)
            val root1 = sampleComment(
                id = 101L, uid = 10L, text = "Root 1",
                replyCount = 4, repliesPreview = listOf(child1, child2),
            )
            val root2 = sampleComment(id = 99L, uid = 11L, text = "Root 2")
            val api = FakeCommentApi(
                rootPages = listOf(
                    PlazaCommentPage(items = listOf(root1), nextBefore = 101L, totalCount = 6, rootCount = 2),
                    PlazaCommentPage(items = listOf(root2), nextBefore = null, totalCount = 6, rootCount = 2),
                ),
                threadReplies = mapOf(
                    101L to PlazaCommentPage(items = listOf(child3, child4), nextAfter = null, totalCount = 5, rootCount = 5),
                ),
            )
            val storeScope = CoroutineScope(SupervisorJob() + dispatcher)
            try {
                val store = CommunityCommentStore(
                    scope = storeScope,
                    targetType = "artlist",
                    targetId = 77L,
                    api = api,
                    currentUid = { 10L },
                    currentName = { "Alice" },
                    currentAvatarUrl = { null },
                )
                store.ensureLoaded()
                advanceUntilIdle()

                // User posts a new reply (id=500) BEFORE expanding older replies [12, 13]
                store.setReplyTarget(root1)
                store.send("New reply")
                advanceUntilIdle()
                assertEquals(500L, store.consumeSent())

                // Expanding thread MUST query after=11 (preview watermark), NOT after=500
                store.loadMoreReplies(store.state.value.items.first())
                advanceUntilIdle()
                assertEquals(listOf<Long?>(11L), api.threadAfterCursors)
                val merged = mergedThreadReplies(store.state.value.items.first(), store.state.value.expansions[101L])
                assertEquals(listOf(10L, 11L, 12L, 13L, 500L), merged.map { it.id })

                // Pagination failure -> non-retry loadMore() is ignored, retry=true recovers and loads page 2
                api.failNextRootPage = true
                store.loadMore()
                advanceUntilIdle()
                assertNotNull(store.state.value.error)
                assertEquals(1, store.state.value.items.size)

                api.failNextRootPage = false
                store.loadMore(retry = false)
                advanceUntilIdle()
                assertEquals(1, store.state.value.items.size)

                store.loadMore(retry = true)
                advanceUntilIdle()
                assertNull(store.state.value.error)
                assertEquals(listOf(101L, 99L), store.state.value.items.map { it.id })
            } finally {
                storeScope.cancel()
            }
        }

    @Test
    fun `plaza timeline preserves root comment repliesPreview when liking root comment`() =
        runTest(dispatcher) {
            val post = sampleComment(id = 1L, uid = 10L, text = "Parent post").copy(
                commentTargetType = null, commentTargetId = null,
            )
            val previewChild = sampleComment(
                id = 20L, uid = 30L, text = "Preview child",
                replyTo = 10L, threadRootId = 10L,
            ).copy(commentTargetType = null, commentTargetId = null)
            val rootComment = sampleComment(
                id = 10L, uid = 20L, text = "Root comment",
                replyTo = 1L, replyCount = 2, repliesPreview = listOf(previewChild),
            ).copy(commentTargetType = null, commentTargetId = null)
            val api = FakeCommentApi(
                rootPages = listOf(
                    PlazaCommentPage(items = listOf(rootComment), nextBefore = null, totalCount = 3, rootCount = 1),
                ),
                threadReplies = emptyMap(),
                parentPost = post,
            )
            val vm = PlazaTimelineViewModel(
                saved = SavedStateHandle(),
                api = api,
                currentUid = { 10L },
                firstPageCache = { _, _ -> null },
            )
            vm.enter(1L)
            advanceUntilIdle()
            assertEquals(listOf(20L), vm.state.value.items.single().safeRepliesPreview.map { it.id })

            // api.like returns updated root comment with empty repliesPreview — VM must preserve existing preview
            vm.like(vm.state.value.items.single())
            advanceUntilIdle()
            val updated = vm.state.value.items.single()
            assertTrue(updated.liked)
            assertEquals(listOf(20L), updated.safeRepliesPreview.map { it.id })
        }

    @Test
    fun `comment thread view renders author badge, reply-to target, read more, and long text toggle in light and dark modes`() {
        for (nightMode in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val base = RuntimeEnvironment.getApplication()
            val config = Configuration(base.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
                fontScale = 1.6f
            }
            val ctx = ContextThemeWrapper(base.createConfigurationContext(config), R.style.AppTheme)
            val glide = Glide.with(ctx)
            val child = sampleComment(
                id = 20L, uid = 200L, name = "Alice Stark", text = "The one and only.",
                replyTo = 10L, threadRootId = 10L, replyToUid = 100L, replyToName = "Carl Richard",
                reactions = listOf(PlazaReaction("👀", 69, selected = true)),
            )
            val root = sampleComment(
                id = 10L, uid = 100L, name = "Carl Richard",
                text = "Line one\nLine two\nLine three\nLine four\nLine five\nLine six",
                likeCount = 4, liked = true, replyCount = 4,
                reactions = listOf(PlazaReaction("😂", 125, selected = false)),
                repliesPreview = listOf(child),
            )
            val view = CommentThreadView(ctx, glide, viewerUid = { 100L })
            view.bind(
                root = root,
                targetOwnerUid = 100L,
                expansion = null,
                busyIds = emptySet(),
                callbacks = NoOpCommentCallbacks,
            )
            val widthPx = (320 * ctx.resources.displayMetrics.density).toInt()
            view.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)

            val visibleTexts = collectVisibleTexts(view)
            assertTrue("Expected Author badge", visibleTexts.any { it == ctx.getString(R.string.comment_badge_author) })
            assertTrue("Expected Reply-to subtitle", visibleTexts.any { it.contains("Carl Richard") && it.contains(ctx.getString(R.string.comment_reply_to_prefix)) })
            assertTrue("Expected Read More (3)", visibleTexts.any { it == ctx.getString(R.string.comment_read_more_replies, 3) })
            assertTrue("Expected See All toggle", visibleTexts.any { it == ctx.getString(R.string.comment_see_all) })
            view.clear()
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test
    fun `shaft-chan comment reactions render as 68dp square tiles, reuse views in place, and bound badge at 2x font`() {
        val base = RuntimeEnvironment.getApplication()
        val config = Configuration(base.resources.configuration).apply { fontScale = 2f }
        val ctx = ContextThemeWrapper(base.createConfigurationContext(config), R.style.AppTheme)
        val glide = Glide.with(ctx)
        val root = sampleComment(
            id = 30L,
            uid = 100L,
            name = "meppoi",
            text = "看到这个画单的人有福了",
            reactions = listOf(
                PlazaReaction("sticker:900001000005", 1234, selected = true, stickerId = 900001000005L),
                PlazaReaction("😂", 2, selected = false),
            ),
        )
        val view = CommentThreadView(ctx, glide, viewerUid = { 100L })
        view.bind(root, targetOwnerUid = 100L, expansion = null, busyIds = emptySet(), callbacks = NoOpCommentCallbacks)
        val widthPx = (360 * ctx.resources.displayMetrics.density).toInt()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val tileSizePx = (68 * ctx.resources.displayMetrics.density).toInt()
        val squareTile = findSquareStickerTiles(view, tileSizePx).single() as android.widget.FrameLayout
        val artworkBefore = (0 until squareTile.childCount).map(squareTile::getChildAt)
            .filterIsInstance<ceui.pixiv.sticker.StickerImageView>().single()
        val badge = (0 until squareTile.childCount).map(squareTile::getChildAt)
            .filterIsInstance<TextView>().single()
        assertTrue(
            "Badge width=${badge.measuredWidth} must stay inside tile=$tileSizePx at 2x fontScale",
            badge.measuredWidth <= tileSizePx,
        )
        assertTrue(
            "Badge height=${badge.measuredHeight} lineCount=${badge.lineCount} textSize=${badge.textSize} must not cover half of tile=$tileSizePx",
            badge.measuredHeight <= tileSizePx / 2,
        )

        // Rebinding same sticker during busy/selected state transition reuses exact StickerImageView in place.
        val updated = root.copy(
            reactions = listOf(
                PlazaReaction("sticker:900001000005", 1235, selected = false, stickerId = 900001000005L),
                PlazaReaction("😂", 2, selected = false),
            ),
        )
        view.bind(updated, targetOwnerUid = 100L, expansion = null, busyIds = setOf(30L), callbacks = NoOpCommentCallbacks)
        val squareTileAfter = findSquareStickerTiles(view, tileSizePx).single() as android.widget.FrameLayout
        val artworkAfter = (0 until squareTileAfter.childCount).map(squareTileAfter::getChildAt)
            .filterIsInstance<ceui.pixiv.sticker.StickerImageView>().single()
        org.junit.Assert.assertSame("StickerImageView must be reused across busy/selected rebinds", artworkBefore, artworkAfter)
        assertEquals("1,235", badge.text.toString())
        assertFalse(squareTileAfter.isEnabled)
        view.clear()
    }

    private fun findSquareStickerTiles(root: View, expectedPx: Int): List<View> {
        val out = ArrayList<View>()
        if (root is android.widget.FrameLayout && root.width == expectedPx && root.height == expectedPx) {
            out += root
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) out += findSquareStickerTiles(root.getChildAt(i), expectedPx)
        }
        return out
    }

    @Test
    fun `artlist detail header renders three tabs including comments tab badge at narrow width and large font`() {
        val base = RuntimeEnvironment.getApplication()
        val config = Configuration(base.resources.configuration).apply { fontScale = 1.6f }
        val ctx = ContextThemeWrapper(base.createConfigurationContext(config), R.style.AppTheme)
        val tabBar = ArtlistStickyTabBarView(ctx)
        for (pos in ArtlistDetailTab.entries.indices) {
            val tab = tabBar.tabLayout.newTab()
            tabBar.configureTab(tab, pos)
            tabBar.tabLayout.addTab(tab, pos == ArtlistDetailTab.COMMENTS.ordinal)
        }
        tabBar.bind(
            state = ArtlistStickyTabState(
                workCount = 12,
                commentCount = 9,
                activeTab = ArtlistDetailTab.COMMENTS,
                hasWorks = true,
            ),
            onSlideshowClick = {},
        )
        val widthPx = (320 * ctx.resources.displayMetrics.density).toInt()
        tabBar.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        tabBar.layout(0, 0, tabBar.measuredWidth, tabBar.measuredHeight)
        val visibleTexts = collectVisibleTexts(tabBar)
        assertTrue(visibleTexts.contains(ctx.getString(R.string.artlist_detail_tab_works)))
        assertTrue(visibleTexts.contains(ctx.getString(R.string.artlist_detail_tab_overview)))
        assertTrue(visibleTexts.contains(ctx.getString(R.string.artlist_detail_tab_comments)))
        assertTrue(visibleTexts.contains("9"))
    }

    private fun collectVisibleTexts(root: View): List<String> {
        val out = ArrayList<String>()
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v is TextView && !v.text.isNullOrBlank()) out += v.text.toString()
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return out
    }

    private object NoOpCommentCallbacks : CommentThreadCallbacks {
        override fun onLike(comment: PlazaPost) {}
        override fun onReact(comment: PlazaPost, emoji: String) {}
        override fun onReply(comment: PlazaPost) {}
        override fun onDelete(comment: PlazaPost) {}
        override fun onImage(comment: PlazaPost, index: Int, view: View) {}
        override fun onExpandThread(rootComment: PlazaPost) {}
        override fun onAuthorClick(uid: Long) {}
    }

    private inner class FakeCommentApi(
        private val rootPages: List<PlazaCommentPage>,
        private val threadReplies: Map<Long, PlazaCommentPage>,
        private val parentPost: PlazaPost? = null,
    ) : PlazaApi {
        private var nextId = 500L
        var failNextCreate = false
        var failNextRootPage = false
        val createdRequests = mutableListOf<CreateComment>()
        val threadAfterCursors = mutableListOf<Long?>()

        override suspend fun report(id: Long, body: PlazaReportRequest): PlazaReportReceipt = error("unused")
        override suspend fun blocks(): PlazaBlocks = error("unused")
        override suspend fun block(uid: Long): DeletePost = error("unused")
        override suspend fun unblock(uid: Long): DeletePost = error("unused")
        override suspend fun topics(): PlazaTopicsPage = PlazaTopicsPage(emptyList())

        override suspend fun comments(
            targetType: String?,
            targetId: Long?,
            threadId: Long?,
            before: Long?,
            after: Long?,
            limit: Int,
            previewLimit: Int,
        ): PlazaCommentPage {
            if (threadId != null) {
                threadAfterCursors += after
                val page = threadReplies[threadId] ?: PlazaCommentPage()
                val filtered = if (after != null) page.items.filter { it.id > after } else page.items
                return page.copy(items = filtered)
            }
            if (failNextRootPage) throw IOException("page failed")
            if (before != null) return rootPages.getOrNull(1) ?: PlazaCommentPage()
            return rootPages.firstOrNull() ?: PlazaCommentPage()
        }

        override suspend fun commentSummary(targetType: String, targetId: Long) =
            PlazaCommentSummary(targetType, targetId, rootPages.firstOrNull()?.totalCount ?: 0, rootPages.firstOrNull()?.rootCount ?: 0)

        override suspend fun createComment(request: CreateComment): PlazaPost {
            createdRequests += request
            if (failNextCreate) throw IOException("transient")
            return sampleComment(
                id = nextId++,
                uid = 10L,
                name = request.displayName,
                text = request.text,
                replyTo = request.replyTo,
                threadRootId = if (request.replyTo != null) 101L else null,
                replyToUid = if (request.replyTo != null) 30L else null,
                replyToName = if (request.replyTo != null) "Carol" else null,
            )
        }

        override suspend fun feed(
            before: Long?, limit: Int, author: Long?, replyTo: Long?,
            topic: String?, objectId: Long?, objectType: String?, scope: String?,
        ) = PlazaPage(emptyList(), null)

        override suspend fun post(id: Long) = parentPost?.takeIf { it.id == id } ?: sampleComment(id)
        override suspend fun create(request: CreatePost) = sampleComment(nextId++)
        override suspend fun like(id: Long, meta: PlazaActorMeta) = sampleComment(
            id = id, likeCount = 1, liked = true,
            replyTo = if (id == 10L) 1L else 201L,
            threadRootId = if (id == 10L) null else 101L,
            repliesPreview = emptyList(),
        )
        override suspend fun unlike(id: Long) = sampleComment(id, likeCount = 0, liked = false, replyTo = 201L, threadRootId = 101L)
        override suspend fun react(id: Long, emoji: String, meta: PlazaActorMeta) = sampleComment(id, reactions = listOf(PlazaReaction(emoji, 1, true)))
        override suspend fun unreact(id: Long, emoji: String) = sampleComment(id)
        override suspend fun reactSticker(id: Long, stickerId: Long, meta: PlazaActorMeta) = sampleComment(id)
        override suspend fun unreactSticker(id: Long, stickerId: Long) = sampleComment(id)
        override suspend fun delete(id: Long) = DeletePost(true)
    }
}
