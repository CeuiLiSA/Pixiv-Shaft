package ceui.pixiv.ui.artlist

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.model.ListIllust
import ceui.lisa.utils.Settings
import ceui.loxia.ImageUrls
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.session.SessionManager
import com.bumptech.glide.Glide
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ArtlistListRedesignTest {

    private var oldSettings: Settings? = null
    private var oldContext: Context? = null
    private lateinit var accountLive: MutableLiveData<AccountResponse?>
    private var oldAccount: AccountResponse? = null

    @Before
    fun setUp() {
        oldSettings = Shaft.sSettings
        Shaft.sSettings = Settings()
        oldContext = ReflectionHelpers.getStaticField(Shaft::class.java, "sContext")
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", RuntimeEnvironment.getApplication())
        accountLive = ReflectionHelpers.getField(SessionManager, "_loggedInAccount")
        oldAccount = accountLive.value
    }

    @After
    fun tearDown() {
        ArtlistRepository.apiOverride = null
        accountLive.value = oldAccount
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", oldContext)
        Shaft.sSettings = oldSettings
    }

    private fun sampleArtlist(
        id: Long = 42L,
        uid: Long = 999L,
        name: String = "想住进画里的夏天：海风、晚霞和回家的路",
        description: String = "把喜欢的夏季光影和风景插画整理在一起。\n持续更新，欢迎同好收藏和交流。",
        ownerName: String = "一个名字特别长的现代美学画单策展创作者",
        workCount: Int = 48,
        saveCount: Int = 1260,
        saved: Boolean = false,
        containsWork: Boolean = false,
        overlapCount: Int = 0,
        ownerAvatarUrl: String? = null,
    ): Artlist {
        val now = System.currentTimeMillis()
        return Artlist(
            id = id,
            uid = uid,
            name = name,
            description = description,
            ownerName = ownerName,
            workCount = workCount,
            saveCount = saveCount,
            saved = saved,
            cover = null,
            containsWork = containsWork,
            overlapCount = overlapCount,
            createdAt = now - 86_400_000L * 5,
            updatedAt = now - 3_600_000L * 2,
            ownerAvatarUrl = ownerAvatarUrl,
        )
    }

    @Test
    fun `browse and picker cards measure and layout cleanly across day night narrow tablet and large font`() {
        val app = RuntimeEnvironment.getApplication()
        val glide = Glide.with(app)
        val accentCache = LruCache<String, Int>(16)
        val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF2979FF.toInt())
        }
        val configs = listOf(
            Triple(false, 320, 1.6f),
            Triple(true, 320, 1.6f),
            Triple(false, 412, 1.0f),
            Triple(true, 412, 1.0f),
            Triple(false, 840, 1.0f),
        )
        try {
            for ((dark, widthDp, fontScale) in configs) {
                val cfg = Configuration(app.resources.configuration).apply {
                    densityDpi = 160
                    this.fontScale = fontScale
                    uiMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                }
                val ctx = ContextThemeWrapper(app.createConfigurationContext(cfg), R.style.AppTheme)

                // Browse card with overlap badge, note, quick action, and curator footer
                val browseCard = ArtlistCardView(ctx, glide = glide, accentCache = accentCache)
                var clicked = false
                var quickClicked = false
                var ownerClicked = false
                browseCard.bind(
                    item = sampleArtlist(overlapCount = 7, saved = true),
                    picker = false,
                    isOwner = false,
                    showCuratorRow = true,
                    onQuickActionClick = { quickClicked = true },
                    onOwnerClick = { ownerClicked = true },
                    onClick = { clicked = true },
                )
                browseCard.setCoverBitmapForTest(bitmap)
                browseCard.measure(
                    View.MeasureSpec.makeMeasureSpec(widthDp, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                )
                browseCard.layout(0, 0, widthDp, browseCard.measuredHeight)
                assertEquals(widthDp, browseCard.measuredWidth)
                assertTrue("Browse card height must be positive", browseCard.measuredHeight > 120)
                if (widthDp == 840) {
                    val slot = browseCard.getChildAt(0)
                    assertTrue("Tablet card column must cap at 720dp, got ${slot.width}", slot.width <= 720)
                }
                assertVisibleLabelsHaveWidth(browseCard)
                assertQuickActionDoesNotOverlapLabels(browseCard, ctx.getString(R.string.artlist_collected))
                val outBmp = Bitmap.createBitmap(widthDp, browseCard.measuredHeight, Bitmap.Config.ARGB_8888)
                browseCard.draw(Canvas(outBmp))
                outBmp.recycle()
                assertFalse(clicked || quickClicked || ownerClicked)
                browseCard.recycle()

                // Profile tab card (showCuratorRow = false, empty description)
                val compactProfileCard = ArtlistCardView(ctx, glide = glide, accentCache = accentCache)
                compactProfileCard.bind(
                    item = sampleArtlist(description = "", workCount = 1),
                    picker = false,
                    isOwner = true,
                    showCuratorRow = false,
                    onQuickActionClick = {},
                    onClick = {},
                )
                compactProfileCard.measure(
                    View.MeasureSpec.makeMeasureSpec(widthDp, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                )
                compactProfileCard.layout(0, 0, widthDp, compactProfileCard.measuredHeight)
                assertTrue(compactProfileCard.measuredHeight in 100..220)
                assertVisibleLabelsHaveWidth(compactProfileCard)
                compactProfileCard.recycle()

                // Picker card (both available and already-added states)
                for (containsWork in listOf(false, true)) {
                    val pickerCard = ArtlistCardView(ctx, glide = glide, accentCache = accentCache)
                    pickerCard.bind(
                        item = sampleArtlist(containsWork = containsWork),
                        picker = true,
                        onClick = {},
                    )
                    pickerCard.measure(
                        View.MeasureSpec.makeMeasureSpec(widthDp, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    )
                    pickerCard.layout(0, 0, widthDp, pickerCard.measuredHeight)
                    assertTrue(pickerCard.measuredHeight >= 88)
                    assertVisibleLabelsHaveWidth(pickerCard)
                    pickerCard.recycle()
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `artlist skeleton renders cleanly for both browse and picker modes`() {
        val app = RuntimeEnvironment.getApplication()
        val ctx = ContextThemeWrapper(app, R.style.AppTheme)
        for (picker in listOf(false, true)) {
            val skeleton = ArtlistSkeleton(ctx, picker = picker)
            skeleton.measure(
                View.MeasureSpec.makeMeasureSpec(412, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            )
            skeleton.layout(0, 0, 412, 800)
            val canvasBmp = Bitmap.createBitmap(412, 800, Bitmap.Config.ARGB_8888)
            skeleton.draw(Canvas(canvasBmp))
            canvasBmp.recycle()
        }
    }

    @Test
    fun `resolveCachedCuratorAvatar prefers explicit url and falls back to object pool`() {
        val explicit = sampleArtlist(uid = 5001L, ownerAvatarUrl = "https://i.pximg.net/explicit.jpg")
        assertEquals("https://i.pximg.net/explicit.jpg", resolveCachedCuratorAvatar(explicit, viewerUid = 1L))

        val pooledUid = 77889911L
        ObjectPool.updateObjects(
            listOf(
                User(
                    id = pooledUid,
                    name = "PooledCurator",
                    profile_image_urls = ImageUrls(medium = "https://i.pximg.net/pooled.jpg"),
                ),
            ),
            isFullVersion = false,
            isTrusted = true,
        )
        val fromPool = sampleArtlist(uid = pooledUid, ownerAvatarUrl = null)
        assertEquals("https://i.pximg.net/pooled.jpg", resolveCachedCuratorAvatar(fromPool, viewerUid = 1L))

        val missing = sampleArtlist(uid = 9988776655L, ownerAvatarUrl = null)
        assertNull(resolveCachedCuratorAvatar(missing, viewerUid = 1L))
    }

    @Test
    fun `toggleSaveInList updates in place and suppresses redundant refresh only for exact self revision`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            accountLive.value = AccountResponse(user = User(id = 100L, name = "Viewer"))
            var saveCalls = 0
            ArtlistRepository.apiOverride = FakeSaveApi(
                onSave = { id, _, saved ->
                    saveCalls++
                    sampleArtlist(
                        id = id,
                        uid = 200L,
                        saveCount = if (saved) 1261 else 1259,
                        saved = saved,
                        overlapCount = 0,
                    )
                },
            )

            val model = ArtlistModel(SavedStateHandle()).apply {
                computeDispatcher = dispatcher
            }
            val original = sampleArtlist(id = 42L, uid = 200L, saved = false, overlapCount = 6)

            model.toggleSaveInList(original)
            assertTrue(42L in model.savingIds.value)
            // Duplicate tap while in flight is ignored
            model.toggleSaveInList(original)

            advanceUntilIdle()

            assertEquals(1, saveCalls)
            assertFalse(42L in model.savingIds.value)
            // Watermark absorbed only our own +1 write: revision collector must NOT trigger full reload
            assertFalse(model.consumeRevisionChange(ArtlistRepository.revision.value))

            val updated = model.quickSaved.value[42L]
            assertEquals(true, updated?.saved)
            assertEquals(1261, updated?.saveCount)

            model.consumeQuickSaved(model.quickSaved.value)
            assertTrue(model.quickSaved.value.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `toggleSaveInList does not swallow revision or emit stale update after scope switch or concurrent edit`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            accountLive.value = AccountResponse(user = User(id = 100L, name = "Viewer"))
            val gate1 = CompletableDeferred<Unit>()
            val gate2 = CompletableDeferred<Unit>()
            var activeGate = gate1
            ArtlistRepository.apiOverride = FakeSaveApi(
                onSave = { id, _, saved ->
                    activeGate.await()
                    sampleArtlist(id = id, uid = 200L, saveCount = 10, saved = saved)
                },
                onDelete = { _, _ -> Response.success(Unit) },
            )

            // Case 1: scope changes while save is in flight -> must NOT swallow revision for new scope
            val model = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.SCOPE to "recommended"))).apply {
                computeDispatcher = dispatcher
            }
            model.toggleSaveInList(sampleArtlist(id = 42L, uid = 200L, saved = false, overlapCount = 6))
            model.scope = "saved"
            gate1.complete(Unit)
            advanceUntilIdle()

            assertTrue("Stale-scope save must not emit into quickSaved", model.quickSaved.value.isEmpty())
            assertTrue(
                "New scope must still see revision change so newly saved artlist refreshes",
                model.consumeRevisionChange(ArtlistRepository.revision.value),
            )

            // Case 2: concurrent external write bumps revision while save is in flight -> must NOT swallow external edit
            activeGate = gate2
            model.toggleSaveInList(sampleArtlist(id = 43L, uid = 200L, saved = false))
            // Simulate another screen editing/deleting an artlist before our save finishes
            ArtlistRepository.delete(100L, 999L)
            gate2.complete(Unit)
            advanceUntilIdle()

            assertTrue(
                "Concurrent external revision must not be swallowed by quick-save watermark",
                model.consumeRevisionChange(ArtlistRepository.revision.value),
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `short title with wrapped meta never overlaps quick action button on narrow enlarged text`() {
        val app = RuntimeEnvironment.getApplication()
        val cfg = Configuration(app.resources.configuration).apply {
            densityDpi = 160
            fontScale = 1.6f
            uiMode = Configuration.UI_MODE_NIGHT_NO
        }
        val ctx = ContextThemeWrapper(app.createConfigurationContext(cfg), R.style.AppTheme)
        val card = ArtlistCardView(ctx, glide = Glide.with(app))
        card.bind(
            item = sampleArtlist(
                name = "短标题",
                overlapCount = 12,
                workCount = 999,
                saveCount = 12345,
                saved = true,
            ),
            picker = false,
            isOwner = false,
            showCuratorRow = true,
            onQuickActionClick = {},
            onOwnerClick = {},
            onClick = {},
        )
        card.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        card.layout(0, 0, 320, card.measuredHeight)
        assertVisibleLabelsHaveWidth(card)
        assertQuickActionDoesNotOverlapLabels(card, ctx.getString(R.string.artlist_collected))
        card.recycle()
    }

    @Test
    fun `toggleSaveInList ignores own artlist and surfaces failure cleanly`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            accountLive.value = AccountResponse(user = User(id = 100L, name = "Viewer"))
            var saveCalls = 0
            ArtlistRepository.apiOverride = FakeSaveApi(
                onSave = { _, _, _ ->
                    saveCalls++
                    null
                },
            )
            val model = ArtlistModel(SavedStateHandle()).apply {
                computeDispatcher = dispatcher
            }

            // Own artlist must not trigger a save request
            model.toggleSaveInList(sampleArtlist(id = 1L, uid = 100L, saved = false))
            advanceUntilIdle()
            assertEquals(0, saveCalls)

            // Failed request clears busy state and posts a notice
            model.toggleSaveInList(sampleArtlist(id = 2L, uid = 200L, saved = false))
            advanceUntilIdle()
            assertEquals(1, saveCalls)
            assertTrue(model.savingIds.value.isEmpty())
            assertTrue(model.quickSaved.value.isEmpty())
            assertTrue(model.notice.value?.message?.isNotBlank() == true)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun assertVisibleLabelsHaveWidth(root: View) {
        if (root.visibility != View.VISIBLE) return
        if (root is TextView && root.text.isNotEmpty()) {
            assertTrue("Visible label '${root.text}' must have width > 0", root.width > 0)
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                assertVisibleLabelsHaveWidth(root.getChildAt(i))
            }
        }
    }

    private fun assertQuickActionDoesNotOverlapLabels(root: ViewGroup, actionContentDesc: CharSequence) {
        val actionView = findViewByContentDesc(root, actionContentDesc)
        assertTrue("Expected visible quick action button", actionView != null && actionView.visibility == View.VISIBLE)
        val actionRect = boundsInRoot(root, actionView!!)
        collectVisibleLabels(root).forEach { label ->
            val labelRect = boundsInRoot(root, label)
            assertFalse(
                "Label '${label.text}' $labelRect overlaps quick action $actionRect",
                Rect.intersects(labelRect, actionRect),
            )
        }
    }

    private fun findViewByContentDesc(root: View, desc: CharSequence): View? {
        if (root.contentDescription == desc) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findViewByContentDesc(root.getChildAt(i), desc)?.let { return it }
            }
        }
        return null
    }

    private fun collectVisibleLabels(root: View, out: MutableList<TextView> = mutableListOf()): List<TextView> {
        if (root.visibility != View.VISIBLE) return out
        if (root is TextView && root.text.isNotEmpty()) out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) collectVisibleLabels(root.getChildAt(i), out)
        }
        return out
    }

    private fun boundsInRoot(root: ViewGroup, target: View): Rect {
        val rect = Rect(0, 0, target.width, target.height)
        root.offsetDescendantRectToMyCoords(target, rect)
        return rect
    }

    private class FakeSaveApi(
        private val onSave: suspend (id: Long, uid: Long, saved: Boolean) -> Artlist?,
        private val onDelete: (suspend (id: Long, uid: Long) -> Response<Unit>)? = null,
    ) : ArtlistApi {
        private fun fail(): Response<Artlist> = Response.error(
            500,
            """{"error":"artlist_unavailable"}""".toResponseBody("application/json".toMediaType()),
        )

        override suspend fun save(id: Long, uid: Long, r18: Int, body: ArtlistSaveActor): Response<Artlist> =
            onSave(id, uid, true)?.let { Response.success(it) } ?: fail()

        override suspend fun unsave(id: Long, uid: Long, r18: Int): Response<Artlist> =
            onSave(id, uid, false)?.let { Response.success(it) } ?: fail()

        override suspend fun lists(
            scope: String,
            before: Long?,
            r18: Int,
            contains: Long?,
            author: Long?,
            q: String?,
            groupId: Long?,
            rating: String?,
            sort: String?,
            offset: Int?,
        ) = throw UnsupportedOperationException()

        override suspend fun groups(scope: String) = throw UnsupportedOperationException()
        override suspend fun createGroup(uid: Long, body: ArtlistGroupCreate) = throw UnsupportedOperationException()
        override suspend fun updateGroup(groupId: Long, uid: Long, body: ArtlistGroupEdit) = throw UnsupportedOperationException()
        override suspend fun deleteGroup(groupId: Long, uid: Long) = throw UnsupportedOperationException()
        override suspend fun assignGroup(id: Long, uid: Long, r18: Int, body: ArtlistGroupAssign) =
            throw UnsupportedOperationException()

        override suspend fun discover(r18: Int, limit: Int) = throw UnsupportedOperationException()

        override suspend fun byWork(workId: Long, limit: Int, r18: Int) = throw UnsupportedOperationException()
        override suspend fun workCommunity(workId: Long, objectType: String, artlistLimit: Int, plazaLimit: Int, r18: Int) =
            throw UnsupportedOperationException()

        override suspend fun related(id: Long, limit: Int, r18: Int) = throw UnsupportedOperationException()
        override suspend fun detail(id: Long, r18: Int) = throw UnsupportedOperationException()
        override suspend fun workIds(id: Long, r18: Int) = throw UnsupportedOperationException()
        override suspend fun works(id: Long, r18: Int, artist: Long?, type: String?, tag: String?) =
            throw UnsupportedOperationException()

        override suspend fun nextWorks(url: String): Response<ListIllust> = throw UnsupportedOperationException()
        override suspend fun create(uid: Long, body: ArtlistCreate) = throw UnsupportedOperationException()
        override suspend fun edit(id: Long, uid: Long, r18: Int, body: ArtlistEdit) =
            throw UnsupportedOperationException()

        override suspend fun delete(id: Long, uid: Long): Response<Unit> =
            onDelete?.invoke(id, uid) ?: throw UnsupportedOperationException()
        override suspend fun add(id: Long, uid: Long, r18: Int, body: ArtlistAdd) =
            throw UnsupportedOperationException()
        override suspend fun addBatch(id: Long, uid: Long, r18: Int, body: ArtlistBatchAddRequest) =
            throw UnsupportedOperationException()

        override suspend fun remove(id: Long, workId: Long, uid: Long, r18: Int) =
            throw UnsupportedOperationException()
    }
}
