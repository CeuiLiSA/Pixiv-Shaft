package ceui.pixiv.plaza.ui

import ceui.lisa.activities.Shaft
import ceui.pixiv.feeds.cache.CachedFirstPage
import ceui.pixiv.feeds.cache.FeedFirstPageStore
import ceui.pixiv.plaza.*
import com.google.gson.Gson
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class PlazaTopicFeedTest {
    private var oldContext: android.content.Context? = null

    @Before
    fun setUp() {
        oldContext = ReflectionHelpers.getStaticField(Shaft::class.java, "sContext")
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", RuntimeEnvironment.getApplication())
    }

    @After
    fun tearDown() {
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", oldContext)
    }

    @Test
    fun `topic normalization collapses whitespace strips leading hashes and trims to 24 codepoints`() {
        assertEquals("art_share", PlazaTopics.normalize("  art_share  "))
        assertEquals("ACG 杂谈", PlazaTopics.normalize(" ## ACG   杂谈 "))
        assertEquals("abcdefghijklmnopqrstuvwx", PlazaTopics.normalize("abcdefghijklmnopqrstuvwxyz"))
        assertEquals("", PlazaTopics.normalize("  ###  "))
    }

    @Test
    fun `restorePage accepts legacy snapshots missing topic field`() {
        val json = """
            {
              "items": [
                {
                  "id": 10,
                  "uid": 42,
                  "displayName": "Alice",
                  "text": "hello",
                  "createdAt": 1000,
                  "objectId": null,
                  "objectType": null,
                  "replyTo": null,
                  "likeCount": 0,
                  "replyCount": 0,
                  "liked": false,
                  "images": [],
                  "title": "",
                  "reactions": [],
                  "commentsPreview": []
                }
              ],
              "nextBefore": null
            }
        """.trimIndent()
        val parsed = Gson().fromJson(json, PlazaPage::class.java)
        val restored = PlazaRepository.restorePage(parsed, viewerUid = 42L, savedAt = 1000L)
        assertEquals(1, restored.size)
        assertNull(restored[0].topic)
        assertEquals("", restored[0].normalizedTopic)
    }

    @Test
    fun `filtered feed forwards topic and object queries and bypasses slot cache`() = runTest {
        var cachedReads = 0
        var cachedWrites = 0
        val capturedArgs = mutableListOf<Triple<String?, Long?, String?>>()
        val fakeStore = object : FeedFirstPageStore<PlazaPage> {
            override suspend fun read(): CachedFirstPage<PlazaPage>? {
                cachedReads++
                return CachedFirstPage(PlazaPage(emptyList(), null), null, 1L)
            }
            override suspend fun write(response: PlazaPage, nextCursor: String?) {
                cachedWrites++
            }
        }
        val unused = java.lang.reflect.Proxy.newProxyInstance(
            PlazaApi::class.java.classLoader,
            arrayOf(PlazaApi::class.java),
        ) { _, method, args ->
            if (method.name == "feed") {
                capturedArgs += Triple(args?.get(4) as? String, args?.get(5) as? Long, args?.get(6) as? String)
                PlazaPage(emptyList(), null)
            } else error("unused ${method.name}")
        } as PlazaApi

        val source = PlazaFeedSource(
            api = unused,
            currentUid = { 42L },
            mine = { false },
            firstPageCache = { _, _ -> fakeStore },
            cacheWriteScope = TestScope(),
            topic = { "acgn" },
            objectId = { 98765L },
            objectType = { "illust" },
        )

        assertNull(source.loadFromCache())
        source.load(null)
        assertEquals(0, cachedReads)
        assertEquals(0, cachedWrites)
        assertEquals(listOf(Triple("acgn", 98765L, "illust")), capturedArgs)
    }

    @Test
    fun `switching topic while feed request is in flight throws CancellationException`() = runTest {
        var currentTopic: String? = "acgn"
        val api = java.lang.reflect.Proxy.newProxyInstance(
            PlazaApi::class.java.classLoader,
            arrayOf(PlazaApi::class.java),
        ) { _, method, _ ->
            if (method.name == "feed") {
                currentTopic = "creation"
                PlazaPage(emptyList(), null)
            } else error("unused ${method.name}")
        } as PlazaApi

        val source = PlazaFeedSource(
            api = api,
            currentUid = { 42L },
            mine = { false },
            firstPageCache = { _, _ -> null },
            cacheWriteScope = TestScope(),
            topic = { currentTopic },
        )

        var cancelled = false
        try {
            source.load(null)
        } catch (_: kotlinx.coroutines.CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }
}
