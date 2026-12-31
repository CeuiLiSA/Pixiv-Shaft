package ceui.pixiv.chat.ui

import ceui.pixiv.plaza.PlazaImage
import ceui.pixiv.shaftapi.MediaResource
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ChatAttachmentRepositoryTest {

    private class FakeLayoutStore : ChatAttachmentLayoutStore {
        val map = LinkedHashMap<String, List<Float>>()
        override fun readAspects(key: String): List<Float>? = map[key]
        override fun writeAspects(key: String, aspects: List<Float>) {
            map[key] = aspects
        }
    }

    private fun samplePhoto(
        id: String,
        width: Int,
        height: Int,
        expiresAt: Long,
    ): PlazaImage = PlazaImage(
        mediaId = id,
        width = width,
        height = height,
        contentType = "image/jpeg",
        url = "https://cdn.example/$id.jpg",
        expiresAt = expiresAt,
        resourceList = listOf(MediaResource("medium", "https://cdn.example/$id-m.jpg", expiresAt)),
    )

    @Test
    fun `deduplicates concurrent loads, caches in RAM, and preserves aspects across URL expiry`() = runBlocking {
        var now = 1_000_000L
        val store = FakeLayoutStore()
        val fetchCount = AtomicInteger(0)
        val repo = ChatAttachmentRepository(
            layoutStore = store,
            fetcher = { _, _ ->
                fetchCount.incrementAndGet()
                delay(20)
                listOf(samplePhoto("m1", 1080, 2400, expiresAt = now + 120_000L))
            },
            nowMs = { now },
        )

        val d1 = async { repo.loadPhotos(viewerUid = 10L, authorUid = 20L, messageRef = "msg-1") }
        val d2 = async { repo.loadPhotos(viewerUid = 10L, authorUid = 20L, messageRef = "msg-1") }
        assertEquals(1, d1.await().size)
        assertEquals(1, d2.await().size)
        assertEquals(1, fetchCount.get())

        // RAM hit returns immediately without re-fetching
        assertNotNull(repo.peekPhotos(10L, 20L, "msg-1"))
        assertEquals(0.45f, repo.peekAspects(10L, 20L, "msg-1")!!.single(), 0.001f)

        // Advance past URL expiry: photo cache expires, but persisted aspect ratio stays intact
        now += 70_000L
        assertNull(repo.peekPhotos(10L, 20L, "msg-1"))
        assertEquals(0.45f, repo.peekAspects(10L, 20L, "msg-1")!!.single(), 0.001f)
    }

    @Test
    fun `preserves EXIF-corrected decoded aspect ratio even after signed URLs refresh from server`() = runBlocking {
        var now = 1_000_000L
        val store = FakeLayoutStore()
        val repo = ChatAttachmentRepository(
            layoutStore = store,
            // Server stores raw pre-EXIF landscape bounds (4000x3000)
            fetcher = { _, _ ->
                listOf(samplePhoto("m-exif", 4000, 3000, expiresAt = now + 120_000L))
            },
            nowMs = { now },
        )

        repo.loadPhotos(viewerUid = 10L, authorUid = 20L, messageRef = "msg-exif")
        assertEquals(4000f / 3000f, repo.peekAspects(10L, 20L, "msg-exif")!!.single(), 0.01f)

        // Glide decodes rotated portrait drawable (3000x4000 = 0.75)
        repo.recordDecodedAspect(
            viewerUid = 10L,
            authorUid = 20L,
            messageRef = "msg-exif",
            index = 0,
            totalCount = 1,
            decodedAspect = 0.75f,
        )
        assertEquals(0.75f, repo.peekAspects(10L, 20L, "msg-exif")!!.single(), 0.001f)

        // Refresh expired URLs: server still returns 4000x3000, repository keeps EXIF-corrected 0.75
        now += 200_000L
        repo.loadPhotos(viewerUid = 10L, authorUid = 20L, messageRef = "msg-exif", forceRefresh = true)
        assertEquals(0.75f, repo.peekAspects(10L, 20L, "msg-exif")!!.single(), 0.001f)
    }

    @Test
    fun `isolates caches across account switches and supports upload seeding`() = runBlocking {
        val store = FakeLayoutStore()
        val repo = ChatAttachmentRepository(
            layoutStore = store,
            fetcher = { _, _ ->
                listOf(samplePhoto("m2", 900, 2000, expiresAt = 9_999_999L))
            },
            nowMs = { 1_000L },
        )

        repo.seedUploadedAspects(viewerUid = 10L, messageRef = "self-msg", aspects = listOf(0.45f))
        assertEquals(0.45f, repo.peekAspects(10L, 10L, "self-msg")!!.single(), 0.001f)

        // Account switch to uid 99 must not expose uid 10's cached photos or aspects
        assertNull(repo.peekPhotos(99L, 10L, "self-msg"))
        assertNull(repo.peekAspects(99L, 10L, "self-msg"))
    }

    @Test
    fun `encodeAspects and parseAspects round-trip cleanly and drop invalid values`() {
        val encoded = MmkvChatAttachmentLayoutStore.encodeAspects(listOf(0.45f, 1.33333f))
        assertEquals("0.4500,1.3333", encoded)
        val parsed = MmkvChatAttachmentLayoutStore.parseAspects(encoded!!)!!
        assertEquals(2, parsed.size)
        assertEquals(0.45f, parsed[0], 0.001f)
        assertEquals(1.3333f, parsed[1], 0.001f)
        assertNull(MmkvChatAttachmentLayoutStore.parseAspects("invalid,NaN"))
    }

    @Test
    fun `cancelling one caller does not cancel the shared single-flight fetch for another waiter`() = runBlocking {
        val store = FakeLayoutStore()
        val fetchCount = AtomicInteger(0)
        val repo = ChatAttachmentRepository(
            layoutStore = store,
            fetcher = { _, _ ->
                fetchCount.incrementAndGet()
                delay(80)
                listOf(samplePhoto("m-shared", 1080, 2400, expiresAt = 9_999_999L))
            },
            nowMs = { 1_000L },
        )

        val caller1 = async { repo.loadPhotos(viewerUid = 10L, authorUid = 20L, messageRef = "msg-cancel") }
        val caller2 = async { repo.loadPhotos(viewerUid = 10L, authorUid = 20L, messageRef = "msg-cancel") }
        delay(15)
        caller1.cancel()

        val result2 = caller2.await()
        assertEquals(1, result2.size)
        assertEquals("m-shared", result2[0].mediaId)
        assertEquals(1, fetchCount.get())
    }
}
