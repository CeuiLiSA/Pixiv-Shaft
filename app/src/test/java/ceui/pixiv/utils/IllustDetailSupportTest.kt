package ceui.pixiv.utils

import android.app.Application
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.testing.TestLifecycleOwner
import ceui.lisa.BuildConfig
import ceui.lisa.interfaces.Callback
import ceui.loxia.User
import ceui.pixiv.api.Client
import ceui.pixiv.api.PixivWebApi
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.session.SessionManager
import ceui.pixiv.session.WebSessionManagerTest.MemoryMMKV
import ceui.pixiv.ui.detail.ArtworkDescMode
import ceui.pixiv.ui.detail.toArtworkDescItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, shadows = [MemoryMMKV::class])
class IllustDetailSupportTest {

    private lateinit var server: MockWebServer
    private lateinit var mainExecutor: java.util.concurrent.ExecutorService
    private lateinit var mainDispatcher: kotlinx.coroutines.ExecutorCoroutineDispatcher
    private var previousWebApi: PixivWebApi? = null

    @Before
    fun setUp() {
        setWebSession(123L, "PHPSESSID=123_initial")
        mainExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "illust-detail-test-main")
        }
        mainDispatcher = mainExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)

        server = MockWebServer()
        server.start()

        val webApi = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().build())
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(PixivWebApi::class.java)

        previousWebApi = ReflectionHelpers.getField(Client, "_webApi")
        ReflectionHelpers.setField(Client, "_webApi", webApi)
    }

    @After
    fun tearDown() {
        ReflectionHelpers.setField(Client, "_webApi", previousWebApi)
        server.shutdown()
        Dispatchers.resetMain()
        mainDispatcher.close()
        mainExecutor.shutdownNow()
        MemoryMMKV.values.clear()
    }

    private fun setWebSession(uid: Long, cookie: String) {
        ReflectionHelpers.getField<MutableLiveData<AccountResponse>>(SessionManager, "_loggedInAccount").value =
            AccountResponse(user = User(id = uid))
        MemoryMMKV.values[SessionManager.COOKIE_KEY] = cookie
    }

    private fun validIllustJson(illustId: Long, userId: Long, title: String): String =
        """
        {
          "error": false,
          "message": "",
          "body": {
            "illustId": "$illustId",
            "illustTitle": "$title",
            "illustType": 0,
            "description": "hello",
            "restrict": 0,
            "xRestrict": 0,
            "sl": 2,
            "aiType": 1,
            "createDate": "2026-01-01T00:00:00+00:00",
            "pageCount": 1,
            "width": 800,
            "height": 600,
            "viewCount": 100,
            "bookmarkCount": 10,
            "userId": "$userId",
            "userName": "artist-$userId",
            "userAccount": "acc_$userId",
            "urls": {
              "thumb": "https://i.pximg.net/thumb/$illustId.jpg",
              "small": "https://i.pximg.net/small/$illustId.jpg",
              "regular": "https://i.pximg.net/regular/$illustId.jpg",
              "original": "https://i.pximg.net/original/${illustId}_p0.jpg"
            }
          }
        }
        """.trimIndent()

    @Test
    fun `fetchWebIllustFallbackAsync with LifecycleOwner caches full illust and invokes callback on main`() = runBlocking {
        val illustId = 980_000_001L
        val userId = 880_000_001L
        server.enqueue(MockResponse().setBody(validIllustJson(illustId, userId, "web-fallback")))

        val owner = TestLifecycleOwner(Lifecycle.State.RESUMED, mainDispatcher)
        val callbackThread = AtomicReference<String>()
        val resultRef = AtomicReference<Illust?>()
        val done = CountDownLatch(1)

        val job = fetchWebIllustFallbackAsync(
            owner = owner,
            illustId = illustId,
            onResult = Callback { illust ->
                callbackThread.set(Thread.currentThread().name)
                resultRef.set(illust)
                done.countDown()
            },
        )

        assertTrue(done.await(5, TimeUnit.SECONDS))
        job.join()

        val result = resultRef.get()
        assertNotNull(result)
        assertEquals(illustId, result!!.id)
        assertEquals("web-fallback", result.title)
        assertTrue(callbackThread.get().orEmpty().startsWith("illust-detail-test-main"))
        assertEquals(result, ObjectPool.current<Illust>(illustId))
        assertTrue(ObjectPool.hasFullIllustVersion(illustId))
        assertEquals(userId, ObjectPool.current<User>(userId)?.id)
    }

    @Test
    fun `destroying LifecycleOwner cancels in-flight fallback and skips callback and pool write`() = runBlocking {
        val illustId = 980_000_002L
        val userId = 880_000_002L
        val requestArrived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestArrived.countDown()
                releaseResponse.await(5, TimeUnit.SECONDS)
                return MockResponse().setBody(validIllustJson(illustId, userId, "should-be-cancelled"))
            }
        }

        val owner = TestLifecycleOwner(Lifecycle.State.RESUMED, mainDispatcher)
        val callbackInvoked = AtomicBoolean(false)

        val job = fetchWebIllustFallbackAsync(
            owner = owner,
            illustId = illustId,
            onResult = Callback { callbackInvoked.set(true) },
        )

        assertTrue(requestArrived.await(5, TimeUnit.SECONDS))
        // TestLifecycleOwner internally dispatches onto mainDispatcher via runBlocking; call from test thread.
        owner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        releaseResponse.countDown()
        job.join()
        // Drain main thread queue to ensure no pending callback was posted.
        withContext(mainDispatcher) {}

        assertTrue(job.isCancelled)
        assertTrue(!callbackInvoked.get())
        assertNull(ObjectPool.current<Illust>(illustId))
    }

    @Test
    fun `already destroyed LifecycleOwner does not start request or invoke callback`() = runBlocking {
        val illustId = 980_000_003L
        val owner = TestLifecycleOwner(Lifecycle.State.CREATED, mainDispatcher)
        owner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        val callbackInvoked = AtomicBoolean(false)

        val job = fetchWebIllustFallbackAsync(
            owner = owner,
            illustId = illustId,
            onResult = Callback { callbackInvoked.set(true) },
        )
        job.join()
        withContext(mainDispatcher) {}

        assertTrue(job.isCancelled)
        assertEquals(0, server.requestCount)
        assertTrue(!callbackInvoked.get())
    }

    @Test
    fun `cancelling external CoroutineScope stops fallback and error response delivers null`() = runBlocking {
        // 1) Error response delivers null to callback and does not write ObjectPool.
        val errorIllustId = 980_000_004L
        server.enqueue(MockResponse().setBody("""{"error":true,"message":"deleted","body":null}"""))

        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val done = CountDownLatch(1)
            val resultRef = AtomicReference<Illust?>(Illust(id = -1L))
            val job = fetchWebIllustFallbackAsync(
                scope = scope,
                illustId = errorIllustId,
                onResult = Callback { illust ->
                    resultRef.set(illust)
                    done.countDown()
                },
            )
            assertTrue(done.await(5, TimeUnit.SECONDS))
            job.join()
            assertNull(resultRef.get())
            assertNull(ObjectPool.current<Illust>(errorIllustId))

            // 2) Cancelling external scope aborts in-flight request cleanly.
            val cancelledIllustId = 980_000_005L
            val requestArrived = CountDownLatch(1)
            val releaseResponse = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestArrived.countDown()
                    releaseResponse.await(5, TimeUnit.SECONDS)
                    return MockResponse().setBody(validIllustJson(cancelledIllustId, 880_000_005L, "cancelled"))
                }
            }
            val callbackInvoked = AtomicBoolean(false)
            val inFlightJob = fetchWebIllustFallbackAsync(
                scope = scope,
                illustId = cancelledIllustId,
                onResult = Callback { callbackInvoked.set(true) },
            )
            assertTrue(requestArrived.await(5, TimeUnit.SECONDS))
            scope.cancel()
            releaseResponse.countDown()
            inFlightJob.join()
            withContext(mainDispatcher) {}

            assertTrue(inFlightJob.isCancelled)
            assertTrue(!callbackInvoked.get())
            assertNull(ObjectPool.current<Illust>(cancelledIllustId))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun isRestrictedCaptionMissing_checksLiteAndFields() {
        val restrictedEmpty = Illust(id = 1L, caption = "", restriction_attributes = listOf("restricted_mode"))
        assertTrue(restrictedEmpty.isRestrictedCaptionMissing(isLite = false))
        assertTrue(!restrictedEmpty.isRestrictedCaptionMissing(isLite = true))

        val restrictedFilled = Illust(id = 2L, caption = "hello", restriction_attributes = listOf("restricted_mode"))
        assertTrue(!restrictedFilled.isRestrictedCaptionMissing(isLite = false))

        val normalEmpty = Illust(id = 3L, caption = "", restriction_attributes = emptyList())
        assertTrue(!normalEmpty.isRestrictedCaptionMissing(isLite = false))
    }

    @Test
    fun fetchWebCaptionBackfill_handlesFilledEmptyAndFailed() = runBlocking {
        // 1) Filled: merges decoded caption and preserves app-api fields
        val filledId = 980_000_010L
        val existing = Illust(
            id = filledId,
            title = "app-title",
            caption = "",
            restriction_attributes = listOf("restricted_mode"),
            user = User(id = 77L, name = "app-artist", is_followed = true),
        )
        ObjectPool.seedUntrusted(existing)
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "error": false,
                  "message": "",
                  "body": {
                    "illustId": "$filledId",
                    "description": "see <a href=\"/jump.php?https%3A%2F%2Fexample.com%2Fa\" target=\"_blank\">link</a>"
                  }
                }
                """.trimIndent()
            )
        )
        val filledResult = fetchWebCaptionBackfill(filledId)
        if (BuildConfig.IS_LITE) {
            assertEquals(WebCaptionBackfillResult.Failed, filledResult)
            assertEquals(0, server.requestCount)
            assertEquals("", ObjectPool.current<Illust>(filledId)?.caption)
            return@runBlocking
        }
        assertTrue(filledResult is WebCaptionBackfillResult.Filled)
        val pooledFilled = ObjectPool.current<Illust>(filledId)
        assertNotNull(pooledFilled)
        assertEquals("see <a href=\"https://example.com/a\" target=\"_blank\">link</a>", pooledFilled!!.caption)
        assertEquals("app-title", pooledFilled.title)
        assertNull(pooledFilled.user?.is_followed)
        assertFalse(ObjectPool.isIllustViewerStateTrusted(filledId))
        assertFalse(ObjectPool.hasFullIllustVersion(filledId))

        // 2) Empty: keeps the server's restriction metadata and publishes the confirmation.
        val emptyId = 980_000_011L
        ObjectPool.update(Illust(id = emptyId, caption = "", restriction_attributes = listOf("restricted_mode")), isFullVersion = true)
        server.enqueue(
            MockResponse().setBody(
                """{"error": false, "message": "", "body": {"illustId": "$emptyId", "description": ""}}"""
            )
        )
        val emptyResult = fetchWebCaptionBackfill(emptyId)
        assertTrue(emptyResult is WebCaptionBackfillResult.Empty)
        assertEquals(listOf("restricted_mode"), ObjectPool.current<Illust>(emptyId)?.restriction_attributes)
        assertTrue(ObjectPool.current<Illust>(emptyId)?.isWebCaptionEmpty == true)

        // 3) Failed: preserves restricted_mode and returns Failed
        val failedId = 980_000_012L
        ObjectPool.update(Illust(id = failedId, caption = "", restriction_attributes = listOf("restricted_mode")), isFullVersion = true)
        server.enqueue(MockResponse().setResponseCode(500).setBody("server error"))
        val failedResult = fetchWebCaptionBackfill(failedId)
        assertTrue(failedResult is WebCaptionBackfillResult.Failed)
        assertEquals(listOf("restricted_mode"), ObjectPool.current<Illust>(failedId)?.restriction_attributes)
    }

    @Test
    fun fetchWebCaptionBackfill_doesNotOverwriteUserFollowState() = runBlocking {
        val illustId = 980_000_013L
        val authorId = 880_000_013L
        ObjectPool.update(User(id = authorId, name = "author", is_followed = true))
        ObjectPool.update(
            Illust(
                id = illustId,
                caption = "",
                restriction_attributes = listOf("restricted_mode"),
                user = User(id = authorId, name = "author", is_followed = false),
            ),
            isFullVersion = true,
        )
        server.enqueue(
            MockResponse().setBody(
                """{"error": false, "message": "", "body": {"illustId": "$illustId", "description": "web caption"}}"""
            )
        )
        val result = fetchWebCaptionBackfill(illustId)
        if (BuildConfig.IS_LITE) {
            assertEquals(WebCaptionBackfillResult.Failed, result)
            assertEquals(0, server.requestCount)
            return@runBlocking
        }
        assertTrue(result is WebCaptionBackfillResult.Filled)
        assertEquals("web caption", ObjectPool.current<Illust>(illustId)?.caption)
        assertEquals(true, ObjectPool.current<User>(authorId)?.is_followed)
    }

    @Test
    fun fetchWebCaptionBackfill_returnsUnauthenticatedOnSessionExpired() = runBlocking {
        setWebSession(123L, "PHPSESSID=123_expired")
        val illustId = 980_000_014L
        ObjectPool.update(Illust(id = illustId, caption = "", restriction_attributes = listOf("restricted_mode")), isFullVersion = true)
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error": true, "message": "出现了未知错误"}""")
        )
        val result = fetchWebCaptionBackfill(illustId)
        if (BuildConfig.IS_LITE) {
            assertEquals(WebCaptionBackfillResult.Failed, result)
            assertEquals("PHPSESSID=123_expired", MemoryMMKV.values[SessionManager.COOKIE_KEY])
        } else {
            assertEquals(WebCaptionBackfillResult.Unauthenticated, result)
            assertFalse(MemoryMMKV.values.containsKey(SessionManager.COOKIE_KEY))
        }
    }

    @Test
    fun fetchFullIllustDetail_preservesWebBackfilledCaption() = runBlocking {
        val illustId = 980_000_015L
        ObjectPool.update(
            Illust(
                id = illustId,
                caption = "web backfilled caption",
                restriction_attributes = listOf("restricted_mode"),
            ),
            isFullVersion = true,
        )
        val oldAppApi: ceui.pixiv.api.API? = ReflectionHelpers.getField(Client, "_appApi")
        val mockAppApi = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().build())
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ceui.pixiv.api.API::class.java)
        ReflectionHelpers.setField(Client, "_appApi", mockAppApi)
        try {
            server.enqueue(
                MockResponse().setBody(
                    """
                    {
                      "illust": {
                        "id": $illustId,
                        "title": "app-title",
                        "caption": "",
                        "visible": true,
                        "restriction_attributes": ["restricted_mode"]
                      }
                    }
                    """.trimIndent()
                )
            )
            val fetched = fetchFullIllustDetail(illustId)
            assertNotNull(fetched)
            val expectedCaption = if (BuildConfig.IS_LITE) "" else "web backfilled caption"
            assertEquals(expectedCaption, fetched!!.caption)
            assertEquals(expectedCaption, ObjectPool.current<Illust>(illustId)?.caption)
        } finally {
            ReflectionHelpers.setField(Client, "_appApi", oldAppApi)
        }
    }

    @Test
    fun fetchWebCaptionBackfill_lateUnauthenticatedDoesNotClearNewCookie() = runBlocking {
        val illustId = 980_000_016L
        setWebSession(123L, "PHPSESSID=123_old")
        ObjectPool.update(Illust(id = illustId, caption = "", restriction_attributes = listOf("restricted_mode")), isFullVersion = true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // Simulate user re-logging in with a new cookie while old request is in flight
                MemoryMMKV.values[SessionManager.COOKIE_KEY] = "PHPSESSID=123_new"
                return MockResponse()
                    .setResponseCode(401)
                    .setBody("""{"error": true, "message": "出现了未知错误"}""")
            }
        }
        val result = fetchWebCaptionBackfill(illustId)
        assertTrue(result is WebCaptionBackfillResult.Failed)
        if (BuildConfig.IS_LITE) {
            assertEquals(0, server.requestCount)
            return@runBlocking
        }
        assertEquals("PHPSESSID=123_old", server.takeRequest().getHeader("Cookie"))
        assertEquals("PHPSESSID=123_new", MemoryMMKV.values[SessionManager.COOKIE_KEY])
    }

    @Test
    fun fetchWebCaptionBackfill_mismatchedAccountCookieClearsAndReturnsUnauthenticated() = runBlocking {
        val illustId = 980_000_018L
        setWebSession(999L, "PHPSESSID=123_old_account")
        ObjectPool.update(Illust(id = illustId, caption = "", restriction_attributes = listOf("restricted_mode")), isFullVersion = true)
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error": true, "message": "出现了未知错误"}""")
        )
        val result = fetchWebCaptionBackfill(illustId)
        if (BuildConfig.IS_LITE) {
            assertEquals(WebCaptionBackfillResult.Failed, result)
            assertEquals("PHPSESSID=123_old_account", MemoryMMKV.values[SessionManager.COOKIE_KEY])
        } else {
            assertEquals(WebCaptionBackfillResult.Unauthenticated, result)
            assertFalse(MemoryMMKV.values.containsKey(SessionManager.COOKIE_KEY))
        }
    }

    @Test
    fun isRestrictedCaptionMissing_returnsFalseAfterWebEmptyConfirmed() = runBlocking {
        val illustId = 980_000_019L
        ObjectPool.update(Illust(id = illustId, caption = "", restriction_attributes = listOf("restricted_mode")), isFullVersion = true)
        server.enqueue(
            MockResponse().setBody(
                """{"error": false, "message": "", "body": {"illustId": "$illustId", "description": ""}}"""
            )
        )
        val result = fetchWebCaptionBackfill(illustId)
        if (BuildConfig.IS_LITE) {
            assertEquals(WebCaptionBackfillResult.Failed, result)
            assertNull(ObjectPool.current<Illust>(illustId)?.toArtworkDescItem())
            return@runBlocking
        }
        assertEquals(WebCaptionBackfillResult.Empty, result)
        val listRefreshed = Illust(id = illustId, caption = "", restriction_attributes = listOf("restricted_mode"))
        ObjectPool.updateIllusts(listOf(listRefreshed, Illust(id = illustId + 100L)))
        val afterList = checkNotNull(ObjectPool.current<Illust>(illustId))
        assertFalse(afterList.isRestrictedCaptionMissing())
        assertTrue(afterList.hasTrustedCaption())
        assertEquals(ArtworkDescMode.EMPTY_CONFIRMED, afterList.toArtworkDescItem()?.mode)
        val afterDetail = ObjectPool.updateIllustDetail(listRefreshed.copy(title = "app-title"))
        assertEquals(ArtworkDescMode.EMPTY_CONFIRMED, afterDetail.toArtworkDescItem()?.mode)
        val withCaption = ObjectPool.updateIllustDetail(listRefreshed.copy(caption = "app caption"))
        assertFalse(withCaption.isWebCaptionEmpty)
        assertEquals(ArtworkDescMode.NORMAL, withCaption.toArtworkDescItem()?.mode)
    }

    @Test
    fun fetchWebCaptionBackfill_lateSuccessCannotOverwriteAppCaption() = runBlocking {
        val illust = Illust(id = 980_000_020L, caption = "", restriction_attributes = listOf("restricted_mode"))
        ObjectPool.update(illust)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                ObjectPool.updateIllustDetail(illust.copy(caption = "app caption", is_bookmarked = true))
                return MockResponse().setBody("""{"error": false, "body": {"description": "late caption"}}""")
            }
        }

        val result = fetchWebCaptionBackfill(illust.id)
        if (BuildConfig.IS_LITE) {
            assertEquals(WebCaptionBackfillResult.Failed, result)
        } else {
            assertEquals(WebCaptionBackfillResult.Filled("app caption"), result)
            assertEquals("app caption", ObjectPool.current<Illust>(illust.id)?.caption)
            assertEquals(true, ObjectPool.current<Illust>(illust.id)?.is_bookmarked)
        }
    }

    @Test
    fun fetchWebCaptionBackfill_successFromReplacedSessionIsDiscarded() = runBlocking {
        val illust = Illust(id = 980_000_021L, caption = "", restriction_attributes = listOf("restricted_mode"))
        ObjectPool.update(illust)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                MemoryMMKV.values[SessionManager.COOKIE_KEY] = "PHPSESSID=123_new"
                return MockResponse().setBody("""{"error": false, "body": {"description": "old session caption"}}""")
            }
        }

        assertEquals(WebCaptionBackfillResult.Failed, fetchWebCaptionBackfill(illust.id))
        assertEquals(illust, ObjectPool.current<Illust>(illust.id))
    }

    @Test
    fun fetchWebCaptionBackfill_missingDescriptionAllowsRetry() = runBlocking {
        val illust = Illust(id = 980_000_022L, caption = "", restriction_attributes = listOf("restricted_mode"))
        ObjectPool.update(illust)
        server.enqueue(MockResponse().setBody("""{"error": false, "body": {}}"""))

        assertEquals(WebCaptionBackfillResult.Failed, fetchWebCaptionBackfill(illust.id))
        assertEquals(illust, ObjectPool.current<Illust>(illust.id))
    }

    @Test
    fun fetchFullIllustDetail_plainEmptyCacheDoesNotSuppressNewlyReturnedRestrictedMode() = runBlocking {
        val illustId = 980_000_017L
        // Cached from a normal app-api detail without restricted_mode and without Web confirmation
        ObjectPool.update(Illust(id = illustId, caption = "", restriction_attributes = emptyList()), isFullVersion = true)
        val oldAppApi: ceui.pixiv.api.API? = ReflectionHelpers.getField(Client, "_appApi")
        val mockAppApi = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().build())
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ceui.pixiv.api.API::class.java)
        ReflectionHelpers.setField(Client, "_appApi", mockAppApi)
        try {
            server.enqueue(
                MockResponse().setBody(
                    """
                    {
                      "illust": {
                        "id": $illustId,
                        "title": "app-title",
                        "caption": "",
                        "visible": true,
                        "restriction_attributes": ["restricted_mode"]
                      }
                    }
                    """.trimIndent()
                )
            )
            val fetched = fetchFullIllustDetail(illustId)
            assertNotNull(fetched)
            assertTrue(fetched!!.isRestrictedCaptionMissing(isLite = false))
            assertEquals(listOf("restricted_mode"), ObjectPool.current<Illust>(illustId)?.restriction_attributes)
        } finally {
            ReflectionHelpers.setField(Client, "_appApi", oldAppApi)
        }
    }

    @Test
    fun fetchIllustViaWebApi_mapsCommentOffToCommentAccessControl() = runBlocking {
        val illustId = 980_000_030L
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "error": false,
                  "body": {
                    "illustTitle": "comments-off-web",
                    "description": "",
                    "illustType": 0,
                    "pageCount": 1,
                    "width": 1000,
                    "height": 1000,
                    "commentOff": 1,
                    "urls": {
                      "original": "https://i.pximg.net/img-original/img/2026/12/24/00/00/00/${illustId}_p0.png"
                    }
                  }
                }
                """.trimIndent()
            )
        )

        val illust = fetchIllustViaWebApi(illustId)
        assertNotNull(illust)
        assertEquals(1, illust!!.comment_access_control)
        assertTrue(illust.isCommentsDisabled)
    }
}
