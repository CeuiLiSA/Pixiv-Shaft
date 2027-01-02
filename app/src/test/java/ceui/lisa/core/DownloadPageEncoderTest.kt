package ceui.lisa.core

import android.app.Application
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Settings
import ceui.loxia.ImageUrls
import ceui.loxia.Tag
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.MetaPage
import ceui.pixiv.download.DownloadsRegistry
import ceui.pixiv.download.model.DownloadRecordSlim
import com.google.gson.Gson
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DownloadPageEncoderTest {
    private val gson = Gson()
    private val previousGson = Shaft.sGson
    private val previousSettings = Shaft.sSettings
    private val previousContext = Shaft.getContext()
    private val pages = MutableList(4) { MetaPage(ImageUrls(original = "https://example.test/42_p$it.jpg")) }
    private val tags = mutableListOf(Tag("sample", "样例"))
    private val art = Illust(
        id = 42, title = "A < B & \"C\"", caption = "description\n详情", type = "manga",
        user = User(id = 7, name = "Artist", is_followed = false), tags = tags,
        page_count = pages.size, meta_pages = pages, metadataFetchedAt = 123,
    )

    @Before fun setUp() {
        Shaft.sGson = gson
        Shaft.sSettings = Settings()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", RuntimeEnvironment.getApplication())
    }

    @After fun tearDown() {
        DownloadsRegistry.invalidateBackends()
        Shaft.sGson = previousGson
        Shaft.sSettings = previousSettings
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", previousContext)
    }

    private fun task(work: Illust, page: Int) = DownloadItem(work, page).apply {
        url = "https://example.test/image-$page.jpg?x=1&y=2"
        showUrl = "preview-$page"
        uuid = "task-$page"
        isSilent = page % 2 == 0
        isAutoSave = false
        state = DownloadItem.DownloadState.DOWNLOADING
        isPaused = true
        nonius = page + 1
        currentSize = 400
    }

    @Test fun onlyTheArtworkIsReusedAcrossPagesAndEveryTaskByteMatchesGson() {
        val writes = AtomicInteger()
        val delegate = gson.getAdapter(Illust::class.java)
        Shaft.sGson = gson.newBuilder().registerTypeAdapter(
            Illust::class.java,
            object : TypeAdapter<Illust>() {
                override fun write(out: JsonWriter, value: Illust) {
                    writes.incrementAndGet()
                    delegate.write(out, value)
                }

                override fun read(input: JsonReader): Illust = delegate.read(input)
            }
        ).create()
        val encoder = DownloadPageEncoder()
        val tasks = pages.indices.map { task(art, it) }
        writes.set(0)
        tasks.forEach { assertEquals(gson.toJson(it), encoder.encodeTask(it)) }
        val changed = tasks.first().apply {
            isPaused = false
            nonius = 90
            isSilent = false
        }
        assertEquals(gson.toJson(changed), encoder.encodeTask(changed))
        assertEquals(1, writes.get())

        val record = encoder.encodeRecord(art)
        assertEquals(DownloadRecordSlim.createIllustJson(art), record)
        assertSame(record, encoder.encodeRecord(art))
    }

    @Test fun sameIdAndMutableNestedFieldsNeverReuseStaleJson() {
        val encoder = DownloadPageEncoder()
        val original = task(art, 0)
        val other = task(art.copy(title = "Different edition"), 1)
        fun check(item: DownloadItem) {
            assertEquals(gson.toJson(item), encoder.encodeTask(item))
            assertEquals(DownloadRecordSlim.createIllustJson(item.illust), encoder.encodeRecord(item.illust))
        }
        check(original)
        check(other)
        art.user!!.name = "New name"
        check(original)
        art.user!!.is_followed = true
        check(original)
        tags[0] = Tag("changed")
        check(original)
        pages[1] = MetaPage(ImageUrls(original = "https://example.test/replaced.png"))
        check(original)
        check(other)
    }

    @Test fun simultaneousPagesAndDifferentVersionsProduceTheOriginalBytes() {
        val encoder = DownloadPageEncoder()
        val works = listOf(art, art.copy(title = "Other"))
        val tasks = List(8) { i -> task(works[i % 2], i / 2) }
        val pool = Executors.newFixedThreadPool(tasks.size)
        val start = CountDownLatch(1)
        try {
            val futures = tasks.map { item ->
                pool.submit {
                    start.await()
                    repeat(16) {
                        assertEquals(gson.toJson(item), encoder.encodeTask(item))
                        assertEquals(DownloadRecordSlim.createIllustJson(item.illust), encoder.encodeRecord(item.illust))
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(15, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun singlePagesAndOversizedValuesBypassRetentionAndOldWorksAreEvicted() {
        val encoder = DownloadPageEncoder()
        val single = art.copy(page_count = 1, meta_pages = null)
        val item = task(single, 0)
        assertEquals(gson.toJson(item), encoder.encodeTask(item))
        for (work in listOf(single, art.copy(title = "X".repeat(200_000)))) {
            val record = encoder.encodeRecord(work)
            assertEquals(DownloadRecordSlim.createIllustJson(work), record)
            assertNotSame(record, encoder.encodeRecord(work))
        }
        val first = encoder.encodeRecord(art)
        repeat(8) { encoder.encodeRecord(art.copy(id = it + 100L)) }
        assertNotSame(first, encoder.encodeRecord(art))
    }
}
