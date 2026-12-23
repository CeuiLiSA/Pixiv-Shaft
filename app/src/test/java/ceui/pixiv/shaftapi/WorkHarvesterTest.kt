package ceui.pixiv.shaftapi

import ceui.lisa.http.fromJson
import ceui.lisa.model.ListIllust
import ceui.lisa.model.ListNovel
import ceui.lisa.model.ListNovelMarkers
import ceui.lisa.model.ListSimpleUser
import ceui.lisa.model.ListTrendingtag
import ceui.lisa.model.ListUser
import ceui.lisa.model.RecmdIllust
import ceui.lisa.models.IllustSearchResponse
import ceui.lisa.models.NovelSearchResponse
import ceui.lisa.models.UserDetailResponse
import ceui.loxia.ImageUrls
import ceui.loxia.Novel
import ceui.loxia.Tag
import ceui.loxia.User
import ceui.pixiv.api.model.CommentResponse
import ceui.pixiv.api.model.HomeIllustResponse
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.IllustResponse
import ceui.pixiv.api.model.IllustSeriesResp
import ceui.pixiv.api.model.MetaPage
import ceui.pixiv.api.model.NovelRecommendResponse
import ceui.pixiv.api.model.NovelResponse
import ceui.pixiv.api.model.NovelSeriesResp
import ceui.pixiv.api.model.Profile
import ceui.pixiv.api.model.SingleIllustResponse
import ceui.pixiv.api.model.SingleNovelResponse
import ceui.pixiv.api.model.TrendingTagsResponse
import ceui.pixiv.api.model.UserPreviewResponse
import ceui.pixiv.api.model.UserResponse
import ceui.pixiv.api.model.Workspace
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class WorkHarvesterTest {

    private val gson = Gson()

    private fun sampleIllust(
        id: Long,
        type: String = "illust",
        bookmarks: Int = 200,
        visible: Boolean? = true,
        imageUrl: String = "https://i.pximg.net/c/540x540_70/img-master/img/2026/12/20/12/00/00/${id}_p0_square1200.jpg",
        userId: Long = 9001L,
        caption: String = "Caption $id",
    ): Illust = Illust(
        id = id,
        title = "Illust $id",
        caption = caption,
        type = type,
        visible = visible,
        total_bookmarks = bookmarks,
        total_view = bookmarks * 10,
        is_bookmarked = true,
        is_muted = false,
        isRelated = true,
        image_urls = ImageUrls(square_medium = imageUrl, medium = imageUrl, large = imageUrl),
        meta_pages = listOf(
            MetaPage(image_urls = ImageUrls(original = "https://i.pximg.net/img-original/img/${id}_p0.jpg")),
            MetaPage(image_urls = ImageUrls(original = "https://i.pximg.net/img-original/img/${id}_p1.jpg")),
        ),
        user = User(id = userId, name = "Artist", account = "artist", is_followed = true),
        tags = listOf(Tag(name = "original", translated_name = "原创")),
    )

    private fun sampleNovel(
        id: Long,
        bookmarks: Int = 60,
        visible: Boolean? = true,
        imageUrl: String? = "https://i.pximg.net/novel-cover-master/img/2026/12/20/12/00/00/${id}_master1200.jpg",
        userId: Long = 9002L,
    ): Novel = Novel(
        id = id,
        title = "Novel $id",
        visible = visible,
        total_bookmarks = bookmarks,
        total_view = bookmarks * 8,
        is_bookmarked = true,
        is_muted = false,
        isLocalSaved = true,
        image_urls = imageUrl?.let { ImageUrls(medium = it) },
        user = User(id = userId, name = "Writer", account = "writer", is_followed = true),
        tags = listOf(Tag(name = "fantasy", translated_name = "奇幻")),
    )

    private fun sampleUser(
        id: Long,
        name: String? = "User $id",
        account: String? = "user_$id",
    ): User = User(
        id = id,
        name = name,
        account = account,
        comment = "Public bio",
        is_followed = true,
        is_access_blocking_user = false,
        mail_address = "private@example.com",
        password = "secret",
        is_login = true,
        lastTokenTime = 999L,
        profile_image_urls = ImageUrls(medium = "https://i.pximg.net/user-profile/img/${id}_170.jpg"),
    )

    private fun sampleUserDetail(id: Long): WorkHarvester.UserDetailSnapshot =
        WorkHarvester.UserDetailSnapshot(
            id = id,
            user = sampleUser(id),
            profile = Profile(
                twitter_account = "artist_$id",
                total_illusts = 80,
                total_manga = 12,
                total_novels = 3,
                is_premium = true,
            ),
            workspace = Workspace(tablet = "Wacom", tool = "CSP"),
        )

    private class MemorySeenStore(
        private val persistedSeed: Set<Long> = emptySet(),
    ) : WorkHarvestSeenStore {
        val keys = LinkedHashSet<Long>()
        var warmUpCalls = 0
        var persistCalls = 0
        var forcePersistCalls = 0
        private var warmed = false

        override fun warmUp() {
            warmUpCalls++
            if (!warmed) {
                warmed = true
                keys.addAll(persistedSeed)
            }
        }

        override fun contains(packedKey: Long): Boolean = keys.contains(packedKey)

        override fun markAll(packedKeys: Collection<Long>) {
            keys.addAll(packedKeys)
        }

        override fun persistIfDirty(force: Boolean) {
            persistCalls++
            if (force) forcePersistCalls++
        }
    }

    private data class RecordedIngest(
        val contentEncoding: String,
        val bodySha256: String,
        val signature: String,
        val rawWireBytes: ByteArray,
    )

    @Test
    fun `packKey isolates all four kinds for the same numeric id`() {
        val keys = setOf(
            WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 42L),
            WorkHarvester.packKey(WorkHarvester.KIND_NOVEL, 42L),
            WorkHarvester.packKey(WorkHarvester.KIND_USER, 42L),
            WorkHarvester.packKey(WorkHarvester.KIND_USER_DETAIL, 42L),
        )
        assertEquals(4, keys.size)
        assertNotEquals(
            WorkHarvester.packKey(WorkHarvester.KIND_USER, 42L),
            WorkHarvester.packKey(WorkHarvester.KIND_USER_DETAIL, 42L),
        )
    }

    @Test
    fun `eligibility filter validates illust, manga, novel, user, and user_detail`() {
        assertTrue(WorkHarvester.isEligibleIllust(sampleIllust(101)))
        assertTrue(WorkHarvester.isEligibleIllust(sampleIllust(105, type = "manga")))
        assertFalse(WorkHarvester.isEligibleIllust(sampleIllust(102, visible = false)))
        assertFalse(WorkHarvester.isEligibleIllust(sampleIllust(106).copy(restrict = 1)))
        assertFalse(WorkHarvester.isEligibleIllust(sampleIllust(107).copy(restrict = 2)))
        assertFalse(
            WorkHarvester.isEligibleIllust(
                sampleIllust(103, imageUrl = "https://s.pximg.net/common/images/limit_unknown_360.png"),
            ),
        )
        assertFalse(WorkHarvester.isEligibleIllust(sampleIllust(104, userId = 0L)))
        assertFalse(WorkHarvester.isEligibleIllust(sampleIllust(0L)))

        assertTrue(WorkHarvester.isEligibleNovel(sampleNovel(201)))
        assertTrue(WorkHarvester.isEligibleNovel(sampleNovel(204, imageUrl = null)))
        assertFalse(WorkHarvester.isEligibleNovel(sampleNovel(202, visible = false)))
        assertFalse(WorkHarvester.isEligibleNovel(sampleNovel(206).copy(restrict = 1)))
        assertFalse(WorkHarvester.isEligibleNovel(sampleNovel(207).copy(is_mypixiv_only = true)))
        assertFalse(WorkHarvester.isEligibleNovel(sampleNovel(203, userId = 0L)))
        assertFalse(
            WorkHarvester.isEligibleNovel(
                sampleNovel(205, imageUrl = "https://s.pximg.net/common/images/limit_r18_360.png"),
            ),
        )

        assertTrue(WorkHarvester.isEligibleUser(sampleUser(301)))
        assertFalse(WorkHarvester.isEligibleUser(sampleUser(0L)))
        assertFalse(WorkHarvester.isEligibleUser(sampleUser(302, name = "", account = "")))

        assertTrue(WorkHarvester.isEligibleUserDetail(sampleUserDetail(401)))
        assertFalse(
            WorkHarvester.isEligibleUserDetail(
                WorkHarvester.UserDetailSnapshot(id = 401L, user = sampleUser(401L), profile = null),
            ),
        )
    }

    @Test
    fun `quality gate enforces bookmark thresholds and deterministic population sampling`() {
        val cfg = WorkHarvestConfig(
            enabled = true,
            minIllustBookmarks = 50,
            minNovelBookmarks = 20,
            lowSampleRate = 0.05,
        )
        assertTrue(WorkHarvester.passesQualityGate(WorkHarvester.KIND_ILLUST, 1L, 50, cfg))
        assertTrue(WorkHarvester.passesQualityGate(WorkHarvester.KIND_NOVEL, 1L, 20, cfg))

        // Deterministic across repeated checks for the same ID.
        val firstPass = (1L..2000L).map {
            WorkHarvester.passesQualityGate(WorkHarvester.KIND_ILLUST, it, 5, cfg)
        }
        val secondPass = (1L..2000L).map {
            WorkHarvester.passesQualityGate(WorkHarvester.KIND_ILLUST, it, 5, cfg)
        }
        assertEquals(firstPass, secondPass)
        val sampledCount = firstPass.count { it }
        assertTrue("Expected ~5% of 2000 (~100), got $sampledCount", sampledCount in 60..145)

        val zeroSampleCfg = cfg.copy(lowSampleRate = 0.0)
        assertTrue((1L..200L).none { WorkHarvester.passesQualityGate(WorkHarvester.KIND_ILLUST, it, 5, zeroSampleCfg) })

        val fullCaptureCfg = WorkHarvestConfig(enabled = true)
        assertTrue(WorkHarvester.passesQualityGate(WorkHarvester.KIND_ILLUST, 999L, 0, fullCaptureCfg))
        assertTrue(WorkHarvester.passesQualityGate(WorkHarvester.KIND_NOVEL, 999L, 0, fullCaptureCfg))
    }

    @Test
    fun `two-stage probe and gzip ingest deduplicates embedded authors and sanitizes all four kinds`() = runBlocking {
        val seenStore = MemorySeenStore()
        val probes = ArrayList<WorkHarvestProbeReq>()
        val ingests = ArrayList<RecordedIngest>()
        val nowMs = 1_000L

        val transport = object : WorkHarvestTransport {
            override suspend fun probe(request: WorkHarvestProbeReq): Response<WorkHarvestProbeResp> {
                probes.add(request)
                // Server already has illust 101; wants manga 102 (author 9001), novel 201 (author 9002),
                // bare user 301 + redundant bare user 9001, and user_detail 9001.
                return Response.success(
                    WorkHarvestProbeResp(
                        ok = true,
                        want = WorkHarvestWant(
                            illust = request.illust.filter { it == 102L },
                            novel = request.novel.filter { it == 201L },
                            user = request.user,
                            user_detail = request.user_detail,
                        ),
                    ),
                )
            }

            override suspend fun ingest(
                contentEncoding: String,
                bodySha256: String,
                signature: String,
                body: RequestBody,
            ): Response<WorkHarvestIngestResp> {
                val buf = Buffer()
                body.writeTo(buf)
                ingests.add(RecordedIngest(contentEncoding, bodySha256, signature, buf.readByteArray()))
                return Response.success(WorkHarvestIngestResp(ok = true, accepted = 4, deduped = 0, invalid = 0))
            }
        }

        val cfg = WorkHarvestConfig(
            enabled = true,
            minIllustBookmarks = 50,
            minNovelBookmarks = 20,
            lowSampleRate = 0.0,
            probeBatchSize = 150,
            ingestBatchSize = 50,
        )
        val harvester = WorkHarvester(
            configProvider = { cfg },
            onServerDisabled = { error("should not disable") },
            transport = transport,
            seenStore = seenStore,
            hmacConfigured = { true },
            hmacSigner = { msg -> "sig:$msg" },
            elapsedRealtimeMs = { nowMs },
            gsonProvider = { gson },
        )

        harvester.enqueueCandidatesInternal(
            listOf(
                WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 101L, sampleIllust(101L), embeddedUserId = 9001L),
                WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 102L, sampleIllust(102L, type = "manga"), embeddedUserId = 9001L),
                WorkHarvester.Candidate(WorkHarvester.KIND_NOVEL, 201L, sampleNovel(201L), embeddedUserId = 9002L),
                WorkHarvester.Candidate(WorkHarvester.KIND_USER, 301L, sampleUser(301L)),
                WorkHarvester.Candidate(WorkHarvester.KIND_USER, 9001L, sampleUser(9001L)),
                WorkHarvester.Candidate(WorkHarvester.KIND_USER_DETAIL, 9001L, sampleUserDetail(9001L), embeddedUserId = 9001L),
            ),
            cfg,
        )
        harvester.flushInternal("test")

        assertEquals(1, probes.size)
        assertEquals(listOf(101L, 102L), probes[0].illust)
        assertEquals(listOf(201L), probes[0].novel)
        assertEquals(listOf(301L, 9001L), probes[0].user)
        assertEquals(listOf(9001L), probes[0].user_detail)

        assertEquals(1, ingests.size)
        val rec = ingests[0]
        assertEquals("gzip", rec.contentEncoding)
        val expectedSha = WorkHarvester.sha256Hex(rec.rawWireBytes)
        assertEquals(expectedSha, rec.bodySha256)
        assertEquals("sig:harvest-gzip:$expectedSha", rec.signature)

        val unzipped = GZIPInputStream(ByteArrayInputStream(rec.rawWireBytes)).bufferedReader(Charsets.UTF_8).readText()
        val root = JsonParser.parseString(unzipped).asJsonObject
        assertEquals("list", root.get("source").asString)
        val items = root.getAsJsonArray("items")
        // Redundant bare user:9001 was skipped because manga:102 and user_detail:9001 already embed user:9001!
        assertEquals(4, items.size())

        val first = items[0].asJsonObject
        assertEquals("illust", first.get("kind").asString)
        val firstWork = first.getAsJsonObject("work")
        assertEquals(102L, firstWork.get("id").asLong)
        assertEquals("manga", firstWork.get("type").asString)
        assertFalse(firstWork.has("is_bookmarked"))
        assertFalse(firstWork.has("is_muted"))
        assertFalse(firstWork.has("isRelated"))
        assertFalse(firstWork.getAsJsonObject("user").has("is_followed"))
        assertEquals(2, firstWork.getAsJsonArray("meta_pages").size())

        val second = items[1].asJsonObject
        assertEquals("novel", second.get("kind").asString)
        val secondWork = second.getAsJsonObject("work")
        assertEquals(201L, secondWork.get("id").asLong)
        assertFalse(secondWork.has("isLocalSaved"))
        assertFalse(secondWork.getAsJsonObject("user").has("is_followed"))

        val third = items[2].asJsonObject
        assertEquals("user_detail", third.get("kind").asString)
        val detailObj = third.getAsJsonObject("work")
        assertEquals(9001L, detailObj.get("id").asLong)
        assertEquals(12, detailObj.getAsJsonObject("profile").get("total_manga").asInt)
        val detailUser = detailObj.getAsJsonObject("user")
        assertFalse(detailUser.has("mail_address"))
        assertFalse(detailUser.has("password"))
        assertFalse(detailUser.has("is_login"))
        assertFalse(detailUser.has("is_followed"))
        assertFalse(detailUser.has("gender"))
        assertFalse(detailUser.has("user_id"))

        val fourth = items[3].asJsonObject
        assertEquals("user", fourth.get("kind").asString)
        val userObj = fourth.getAsJsonObject("work")
        assertEquals(301L, userObj.get("id").asLong)
        assertFalse(userObj.has("mail_address"))
        assertFalse(userObj.has("password"))
        assertFalse(userObj.has("is_login"))
        assertFalse(userObj.has("is_followed"))
        assertFalse(userObj.has("gender"))
        assertFalse(userObj.has("user_id"))

        // Embedded authors (9001, 9002) are marked in seenStore for KIND_USER while KIND_USER_DETAIL:9002 stays unmarked.
        assertTrue(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 101L)))
        assertTrue(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 102L)))
        assertTrue(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_NOVEL, 201L)))
        assertTrue(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_USER, 301L)))
        assertTrue(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_USER, 9001L)))
        assertTrue(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_USER, 9002L)))
        assertTrue(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_USER_DETAIL, 9001L)))
        assertFalse(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_USER_DETAIL, 9002L)))
        assertEquals(1, seenStore.persistCalls)

        harvester.enqueueCandidatesInternal(
            listOf(WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 101L, sampleIllust(101L))),
            cfg,
        )
        harvester.flushInternal("test_repeat")
        assertEquals(1, probes.size)
    }

    @Test
    fun `flushInternal drains multiple queued batches on background flush and respects byte chunk cap`() = runBlocking {
        val seenStore = MemorySeenStore()
        val probes = ArrayList<WorkHarvestProbeReq>()
        val ingestItemCounts = ArrayList<Int>()
        val cfg = WorkHarvestConfig(
            enabled = true,
            probeBatchSize = 10,
            ingestBatchSize = 50,
        )
        val transport = object : WorkHarvestTransport {
            override suspend fun probe(request: WorkHarvestProbeReq): Response<WorkHarvestProbeResp> {
                probes.add(request)
                return Response.success(
                    WorkHarvestProbeResp(
                        ok = true,
                        want = WorkHarvestWant(illust = request.illust),
                    ),
                )
            }

            override suspend fun ingest(
                contentEncoding: String,
                bodySha256: String,
                signature: String,
                body: RequestBody,
            ): Response<WorkHarvestIngestResp> {
                val buf = Buffer()
                body.writeTo(buf)
                val unzipped = GZIPInputStream(ByteArrayInputStream(buf.readByteArray()))
                    .bufferedReader(Charsets.UTF_8)
                    .readText()
                val items = JsonParser.parseString(unzipped).asJsonObject.getAsJsonArray("items")
                ingestItemCounts.add(items.size())
                return Response.success(WorkHarvestIngestResp(ok = true, accepted = items.size()))
            }
        }

        // Tiny byte budget (4 KiB) forces multi-chunk splitting even when count < ingestBatchSize.
        val harvester = WorkHarvester(
            configProvider = { cfg },
            onServerDisabled = {},
            transport = transport,
            seenStore = seenStore,
            hmacConfigured = { true },
            hmacSigner = { "sig" },
            elapsedRealtimeMs = { 1_000L },
            gsonProvider = { gson },
            maxChunkUncompressedBytes = 4_000,
        )

        val candidates = (1L..25L).map { id ->
            WorkHarvester.Candidate(
                WorkHarvester.KIND_ILLUST,
                id,
                sampleIllust(id, caption = "x".repeat(1200)),
            )
        }
        harvester.enqueueCandidatesInternal(candidates, cfg)
        // Background flush drains all 25 items across 3 probe batches (10 + 10 + 5).
        harvester.flushInternal("background", forcePersist = true)

        assertEquals(3, probes.size)
        assertEquals(25, probes.sumOf { it.illust.size })
        assertTrue("Expected byte-budget chunking to split into >3 ingests, got $ingestItemCounts", ingestItemCounts.size > 3)
        assertEquals(25, ingestItemCounts.sum())
        assertEquals(1, seenStore.forcePersistCalls)
    }

    @Test
    fun `server backpressure pause backs off without poisoning wanted IDs`() = runBlocking {
        val seenStore = MemorySeenStore()
        var paused = true
        var nowMs = 1_000L
        var ingestAttempts = 0

        val transport = object : WorkHarvestTransport {
            override suspend fun probe(request: WorkHarvestProbeReq): Response<WorkHarvestProbeResp> =
                Response.success(WorkHarvestProbeResp(ok = true, want = WorkHarvestWant(illust = request.illust)))

            override suspend fun ingest(
                contentEncoding: String,
                bodySha256: String,
                signature: String,
                body: RequestBody,
            ): Response<WorkHarvestIngestResp> {
                ingestAttempts++
                return if (paused) {
                    Response.success(WorkHarvestIngestResp(ok = true, accepted = 0, paused = "backpressure"))
                } else {
                    Response.success(WorkHarvestIngestResp(ok = true, accepted = 1))
                }
            }
        }

        val cfg = WorkHarvestConfig(enabled = true)
        val harvester = WorkHarvester(
            configProvider = { cfg },
            onServerDisabled = {},
            transport = transport,
            seenStore = seenStore,
            hmacConfigured = { true },
            hmacSigner = { "sig" },
            elapsedRealtimeMs = { nowMs },
            gsonProvider = { gson },
        )

        harvester.enqueueCandidatesInternal(
            listOf(WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 777L, sampleIllust(777L))),
            cfg,
        )
        harvester.flushInternal("bp")
        assertEquals(1, ingestAttempts)
        assertFalse(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 777L)))

        // Still inside 60s backpressure backoff.
        nowMs += 30_000L
        harvester.enqueueCandidatesInternal(
            listOf(WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 777L, sampleIllust(777L))),
            cfg,
        )
        harvester.flushInternal("still_paused")
        assertEquals(1, ingestAttempts)

        // After 60s backoff clears, retry succeeds and marks seen.
        paused = false
        nowMs += 35_000L
        harvester.flushInternal("resumed")
        assertEquals(2, ingestAttempts)
        assertTrue(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 777L)))
    }

    @Test
    fun `transient ingest failure does not poison wanted IDs while still marking already-known IDs`() = runBlocking {
        val seenStore = MemorySeenStore()
        var failIngest = true
        var nowMs = 1_000L
        var ingestAttempts = 0

        val transport = object : WorkHarvestTransport {
            override suspend fun probe(request: WorkHarvestProbeReq): Response<WorkHarvestProbeResp> =
                Response.success(
                    WorkHarvestProbeResp(
                        ok = true,
                        // 101 already on server; 102 wanted.
                        want = WorkHarvestWant(
                            illust = request.illust.filter { it == 102L },
                            novel = emptyList(),
                        ),
                    ),
                )

            override suspend fun ingest(
                contentEncoding: String,
                bodySha256: String,
                signature: String,
                body: RequestBody,
            ): Response<WorkHarvestIngestResp> {
                ingestAttempts++
                return if (failIngest) {
                    Response.error(
                        502,
                        """{"error":"bad_gateway"}""".toResponseBody("application/json".toMediaType()),
                    )
                } else {
                    Response.success(WorkHarvestIngestResp(ok = true, accepted = 1, deduped = 0, invalid = 0))
                }
            }
        }

        val cfg = WorkHarvestConfig(enabled = true)
        val harvester = WorkHarvester(
            configProvider = { cfg },
            onServerDisabled = { error("502 should not disable") },
            transport = transport,
            seenStore = seenStore,
            hmacConfigured = { true },
            hmacSigner = { "sig" },
            elapsedRealtimeMs = { nowMs },
            gsonProvider = { gson },
        )

        harvester.enqueueCandidatesInternal(
            listOf(
                WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 101L, sampleIllust(101L)),
                WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 102L, sampleIllust(102L)),
            ),
            cfg,
        )
        harvester.flushInternal("transient_fail")

        assertEquals(1, ingestAttempts)
        // Server-known 101 is cached and persisted; wanted-but-failed 102 is NOT poisoned in seenStore.
        assertTrue(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 101L)))
        assertFalse(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 102L)))
        assertEquals(1, seenStore.persistCalls)

        // Once backoff elapses and 102 is seen again, it can be re-probed and uploaded.
        failIngest = false
        nowMs += 60_000L
        harvester.enqueueCandidatesInternal(
            listOf(WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 102L, sampleIllust(102L))),
            cfg,
        )
        harvester.flushInternal("retry_succeeds")
        assertEquals(2, ingestAttempts)
        assertTrue(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 102L)))
    }

    @Test
    fun `probe returning zero wanted works still persists newly learned known IDs`() = runBlocking {
        val seenStore = MemorySeenStore()
        val cfg = WorkHarvestConfig(enabled = true)
        val transport = object : WorkHarvestTransport {
            override suspend fun probe(request: WorkHarvestProbeReq): Response<WorkHarvestProbeResp> =
                Response.success(WorkHarvestProbeResp(ok = true, want = WorkHarvestWant(emptyList(), emptyList())))

            override suspend fun ingest(
                contentEncoding: String,
                bodySha256: String,
                signature: String,
                body: RequestBody,
            ): Response<WorkHarvestIngestResp> = error("must not ingest when want is empty")
        }

        val harvester = WorkHarvester(
            configProvider = { cfg },
            onServerDisabled = { error("should not disable") },
            transport = transport,
            seenStore = seenStore,
            hmacConfigured = { true },
            hmacSigner = { "sig" },
            elapsedRealtimeMs = { 1_000L },
            gsonProvider = { gson },
        )

        harvester.enqueueCandidatesInternal(
            listOf(WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 301L, sampleIllust(301L))),
            cfg,
        )
        harvester.flushInternal("all_known", forcePersist = true)

        assertTrue(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 301L)))
        assertEquals(1, seenStore.persistCalls)
        assertEquals(1, seenStore.forcePersistCalls)
    }

    @Test
    fun `enqueueCandidatesInternal warms up seenStore before first contains check`() = runBlocking {
        val alreadyPersisted = WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 401L)
        val seenStore = MemorySeenStore(persistedSeed = setOf(alreadyPersisted))
        var probes = 0
        val cfg = WorkHarvestConfig(enabled = true)
        val transport = object : WorkHarvestTransport {
            override suspend fun probe(request: WorkHarvestProbeReq): Response<WorkHarvestProbeResp> {
                probes++
                return Response.success(WorkHarvestProbeResp(ok = true, want = WorkHarvestWant(emptyList(), emptyList())))
            }

            override suspend fun ingest(
                contentEncoding: String,
                bodySha256: String,
                signature: String,
                body: RequestBody,
            ): Response<WorkHarvestIngestResp> = error("unexpected ingest")
        }

        val harvester = WorkHarvester(
            configProvider = { cfg },
            onServerDisabled = {},
            transport = transport,
            seenStore = seenStore,
            hmacConfigured = { true },
            hmacSigner = { "sig" },
            elapsedRealtimeMs = { 1_000L },
            gsonProvider = { gson },
        )

        // Do NOT call start() first; enqueueCandidatesInternal must warm up seenStore itself.
        harvester.enqueueCandidatesInternal(
            listOf(WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 401L, sampleIllust(401L))),
            cfg,
        )
        harvester.flushInternal("cold_start")
        assertTrue(seenStore.warmUpCalls >= 1)
        assertEquals(0, probes)
    }

    @Test
    fun `server 503 harvest_disabled triggers disable callback and pauses flushes`() = runBlocking {
        var disabledCalls = 0
        var probeCalls = 0
        val nowMs = 5_000L
        val cfg = WorkHarvestConfig(enabled = true)
        val transport = object : WorkHarvestTransport {
            override suspend fun probe(request: WorkHarvestProbeReq): Response<WorkHarvestProbeResp> {
                probeCalls++
                return Response.error(
                    503,
                    """{"error":"harvest_disabled"}""".toResponseBody("application/json".toMediaType()),
                )
            }

            override suspend fun ingest(
                contentEncoding: String,
                bodySha256: String,
                signature: String,
                body: RequestBody,
            ): Response<WorkHarvestIngestResp> = error("must not ingest after 503 probe")
        }

        val harvester = WorkHarvester(
            configProvider = { cfg },
            onServerDisabled = { disabledCalls++ },
            transport = transport,
            seenStore = MemorySeenStore(),
            hmacConfigured = { true },
            hmacSigner = { "sig" },
            elapsedRealtimeMs = { nowMs },
            gsonProvider = { gson },
        )

        harvester.enqueueCandidatesInternal(
            listOf(WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 500L, sampleIllust(500L))),
            cfg,
        )
        harvester.flushInternal("first")
        assertEquals(1, disabledCalls)
        assertEquals(1, probeCalls)

        // Immediately trying again stays paused during backoff window.
        harvester.enqueueCandidatesInternal(
            listOf(WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 501L, sampleIllust(501L))),
            cfg,
        )
        harvester.flushInternal("second")
        assertEquals(1, probeCalls)
    }

    @Test
    fun `server 429 honors Retry-After backoff`() = runBlocking {
        var probeCalls = 0
        var nowMs = 10_000L
        val cfg = WorkHarvestConfig(enabled = true)
        val transport = object : WorkHarvestTransport {
            override suspend fun probe(request: WorkHarvestProbeReq): Response<WorkHarvestProbeResp> {
                probeCalls++
                val raw = okhttp3.Response.Builder()
                    .request(okhttp3.Request.Builder().url("https://pixshaft.com/v1/works/harvest/probe").build())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(429)
                    .message("Too Many Requests")
                    .headers(Headers.headersOf("Retry-After", "120"))
                    .body("""{"error":"rate_limited"}""".toResponseBody("application/json".toMediaType()))
                    .build()
                return Response.error(raw.body!!, raw)
            }

            override suspend fun ingest(
                contentEncoding: String,
                bodySha256: String,
                signature: String,
                body: RequestBody,
            ): Response<WorkHarvestIngestResp> = error("must not ingest on 429")
        }

        val harvester = WorkHarvester(
            configProvider = { cfg },
            onServerDisabled = { error("429 should not disable") },
            transport = transport,
            seenStore = MemorySeenStore(),
            hmacConfigured = { true },
            hmacSigner = { "sig" },
            elapsedRealtimeMs = { nowMs },
            gsonProvider = { gson },
        )

        harvester.enqueueCandidatesInternal(
            listOf(WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 601L, sampleIllust(601L))),
            cfg,
        )
        harvester.flushInternal("hit429")
        assertEquals(1, probeCalls)

        nowMs += 60_000L // Still within 120s Retry-After
        harvester.enqueueCandidatesInternal(
            listOf(WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 602L, sampleIllust(602L))),
            cfg,
        )
        harvester.flushInternal("still_backed_off")
        assertEquals(1, probeCalls)

        nowMs += 61_000L // Past 120s Retry-After
        harvester.flushInternal("after_backoff")
        assertEquals(2, probeCalls)
    }

    @Test
    fun `WorkHarvestConverterFactory and ResponseObserver cover all Pixiv work and user response types`() {
        val observedIllustIds = ArrayList<Long>()
        val observedNovelIds = ArrayList<Long>()
        val observedUserIds = ArrayList<Long>()
        val observedUserDetailIds = ArrayList<Long>()
        var throwInCallback = false

        val factory = WorkHarvestConverterFactory(
            delegate = GsonConverterFactory.create(gson),
            onIllusts = { list ->
                if (throwInCallback) throw RuntimeException("boom")
                observedIllustIds.addAll(list.map { it.id })
            },
            onNovels = { list ->
                observedNovelIds.addAll(list.map { it.id })
            },
            onUsers = { list ->
                observedUserIds.addAll(list.map { it.id })
            },
            onUserDetail = { detail ->
                observedUserDetailIds.add(detail.id)
            },
        )
        val retrofit = Retrofit.Builder()
            .baseUrl("https://app-api.pixiv.net/")
            .addConverterFactory(factory)
            .build()

        fun <T> decode(clazz: Class<T>, json: String): T {
            val converter = factory.responseBodyConverter(clazz, emptyArray(), retrofit)
            assertNotNull(converter)
            @Suppress("UNCHECKED_CAST")
            return converter!!.convert(json.toResponseBody("application/json".toMediaType())) as T
        }

        val recmd = decode(
            RecmdIllust::class.java,
            """{"ranking_illusts":[{"id":1,"title":"R"}],"illusts":[{"id":2,"title":"M"}]}""",
        )
        assertEquals(1, recmd.ranking_illusts.size)
        assertEquals(1, recmd.list.size)

        decode(ListIllust::class.java, """{"illusts":[{"id":3,"title":"L"}]}""")
        decode(HomeIllustResponse::class.java, """{"ranking_illusts":[{"id":4,"title":"HR"}],"illusts":[{"id":5,"title":"HM"}]}""")
        decode(IllustResponse::class.java, """{"illusts":[{"id":6,"title":"IR"}]}""")
        decode(
            IllustSeriesResp::class.java,
            """{"illust_series_first_illust":{"id":7},"illust_series_latest_illust":{"id":8},"illusts":[{"id":9}]}""",
        )
        decode(SingleIllustResponse::class.java, """{"illust":{"id":10}}""")
        decode(IllustSearchResponse::class.java, """{"illust":{"id":11}}""")
        decode(
            UserPreviewResponse::class.java,
            """{"user_previews":[{"user":{"id":101,"name":"U1"},"illusts":[{"id":12},{"id":13}],"novels":[{"id":21}]}]}""",
        )
        decode(
            ListUser::class.java,
            """{"user_previews":[{"user":{"id":102,"name":"U2"},"illusts":[{"id":14}],"novels":[{"id":22}]}]}""",
        )
        decode(TrendingTagsResponse::class.java, """{"trend_tags":[{"tag":"t","illust":{"id":15}}]}""")
        decode(ListTrendingtag::class.java, """{"trend_tags":[{"tag":"t","illust":{"id":16}}]}""")

        decode(ListNovel::class.java, """{"novels":[{"id":23,"title":"LN"}]}""")
        decode(NovelRecommendResponse::class.java, """{"ranking_novels":[{"id":24,"title":"NRR"}],"novels":[{"id":25,"title":"NRM"}]}""")
        decode(NovelResponse::class.java, """{"novels":[{"id":26,"title":"NR"}]}""")
        decode(
            NovelSeriesResp::class.java,
            """{"novel_series_first_novel":{"id":27},"novel_series_latest_novel":{"id":28},"novels":[{"id":29}]}""",
        )
        decode(SingleNovelResponse::class.java, """{"novel":{"id":30}}""")
        decode(NovelSearchResponse::class.java, """{"novel":{"id":31}}""")
        decode(ListNovelMarkers::class.java, """{"marked_novels":[{"novel":{"id":32}}]}""")

        decode(ListSimpleUser::class.java, """{"users":[{"id":103,"name":"U3"},{"id":104,"name":"U4"}]}""")
        decode(CommentResponse::class.java, """{"comments":[{"id":1,"user":{"id":105,"name":"U5"}}]}""")
        decode(
            UserResponse::class.java,
            """{"user":{"id":201,"name":"D1"},"profile":{"total_illusts":50,"total_manga":5}}""",
        )
        decode(
            UserDetailResponse::class.java,
            """{"user":{"id":202,"name":"D2"},"profile":{"total_illusts":60,"total_novels":10}}""",
        )

        assertEquals((1L..16L).toList(), observedIllustIds)
        assertEquals((21L..32L).toList(), observedNovelIds)
        assertEquals(listOf(101L, 102L, 103L, 104L, 105L), observedUserIds)
        assertEquals(listOf(201L, 202L), observedUserDetailIds)

        // ResponseBodies.fromJson pagination path stays completely safe even in headless JVM tests.
        val paged = """{"illusts":[{"id":88,"title":"Paged"}]}"""
            .toResponseBody("application/json".toMediaType())
            .fromJson(gson, IllustResponse::class.java)
        assertEquals(listOf(88L), paged?.illusts?.map { it.id })

        // Callback exceptions must never break Pixiv response decoding.
        throwInCallback = true
        val stillDecoded = decode(IllustResponse::class.java, """{"illusts":[{"id":99,"title":"Safe"}]}""")
        assertEquals(listOf(99L), stillDecoded.illusts.map { it.id })
    }

    @Test
    fun `observer handles Gson null collections without dropping paginated works and captures ListNovel ranking`() {
        val observedIllustIds = ArrayList<Long>()
        val observedNovelIds = ArrayList<Long>()
        val observedUserIds = ArrayList<Long>()

        val factory = WorkHarvestConverterFactory(
            delegate = GsonConverterFactory.create(gson),
            onIllusts = { list -> observedIllustIds.addAll(list.map { it.id }) },
            onNovels = { list -> observedNovelIds.addAll(list.map { it.id }) },
            onUsers = { list -> observedUserIds.addAll(list.map { it.id }) },
        )
        val retrofit = Retrofit.Builder()
            .baseUrl("https://app-api.pixiv.net/")
            .addConverterFactory(factory)
            .build()

        fun <T> decode(clazz: Class<T>, json: String): T {
            val converter = factory.responseBodyConverter(clazz, emptyArray(), retrofit)!!
            @Suppress("UNCHECKED_CAST")
            return converter.convert(json.toResponseBody("application/json".toMediaType())) as T
        }

        // Simulates R8 UnsafeAllocator / explicit JSON null on paginated HomeIllustResponse & NovelRecommendResponse.
        decode(HomeIllustResponse::class.java, """{"ranking_illusts":null,"illusts":[{"id":501,"title":"Page2"}]}""")
        decode(NovelRecommendResponse::class.java, """{"ranking_novels":null,"novels":[{"id":601,"title":"NPage2"}]}""")
        decode(ListNovel::class.java, """{"ranking_novels":[{"id":602,"title":"NRank"}],"novels":[{"id":603,"title":"NList"}]}""")
        decode(
            UserPreviewResponse::class.java,
            """{"user_previews":[{"user":{"id":701,"name":"U"},"illusts":null}]}""",
        )
        decode(
            CommentResponse::class.java,
            """{"comments":[{"id":1,"user":null},{"id":2,"user":{"id":702,"name":"C"}}]}""",
        )

        assertEquals(listOf(501L), observedIllustIds)
        assertEquals(listOf(601L, 602L, 603L), observedNovelIds)
        assertEquals(listOf(701L, 702L), observedUserIds)
    }

    @Test
    fun `sanitizeToJsonObject strips non-public user_detail profile fields and bogus client User defaults`() {
        val snapshot = WorkHarvester.UserDetailSnapshot(
            id = 888L,
            user = sampleUser(888L),
            profile = Profile(
                gender = "female",
                region = "Tokyo",
                address_id = 13,
                country_code = "JP",
                birth = "1999-05-01",
                birth_year = 1999,
                birth_day = "05-01",
                job = "Illustrator",
                job_id = 14,
                pawoo_url = "https://pawoo.net/@hidden",
                total_illusts = 42,
            ),
            profile_publicity = ceui.pixiv.api.model.ProfilePublicity(
                gender = "public",
                region = "private",
                birth_year = "private",
                birth_day = "public",
                job = "mypixiv",
                pawoo = false,
            ),
        )
        val sanitized = WorkHarvester.sanitizeToJsonObject(gson, WorkHarvester.KIND_USER_DETAIL, snapshot)
        assertNotNull(sanitized)
        val profile = sanitized!!.getAsJsonObject("profile")
        assertEquals(42, profile.get("total_illusts").asInt)
        assertEquals("female", profile.get("gender").asString)
        assertEquals("05-01", profile.get("birth_day").asString)
        assertFalse(profile.has("birth_year"))
        assertFalse(profile.has("birth"))
        assertFalse(profile.has("region"))
        assertFalse(profile.has("address_id"))
        assertFalse(profile.has("country_code"))
        assertFalse(profile.has("job"))
        assertFalse(profile.has("job_id"))
        assertFalse(profile.has("pawoo_url"))
    }

    @Test
    fun `ingest ok=false and HTTP 401 or 403 back off without poisoning seenStore`() = runBlocking {
        val seenStore = MemorySeenStore()
        var nowMs = 1_000L
        var ingestMode = "bad_body"
        var probeCalls = 0
        var ingestCalls = 0

        val transport = object : WorkHarvestTransport {
            override suspend fun probe(request: WorkHarvestProbeReq): Response<WorkHarvestProbeResp> {
                probeCalls++
                return Response.success(
                    WorkHarvestProbeResp(ok = true, want = WorkHarvestWant(illust = request.illust)),
                )
            }

            override suspend fun ingest(
                contentEncoding: String,
                bodySha256: String,
                signature: String,
                body: RequestBody,
            ): Response<WorkHarvestIngestResp> {
                ingestCalls++
                return when (ingestMode) {
                    "bad_body" -> Response.success(WorkHarvestIngestResp(ok = false, accepted = 0))
                    "403" -> Response.error(
                        403,
                        """{"error":"waf_blocked"}""".toResponseBody("application/json".toMediaType()),
                    )
                    else -> Response.success(WorkHarvestIngestResp(ok = true, accepted = 1))
                }
            }
        }

        val cfg = WorkHarvestConfig(enabled = true)
        val harvester = WorkHarvester(
            configProvider = { cfg },
            onServerDisabled = { error("403/bad_body should not disable") },
            transport = transport,
            seenStore = seenStore,
            hmacConfigured = { true },
            hmacSigner = { "sig" },
            elapsedRealtimeMs = { nowMs },
            gsonProvider = { gson },
        )

        // 1. HTTP 200 with ok=false must NOT mark seen and must trigger backoff.
        harvester.enqueueCandidatesInternal(
            listOf(WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 910L, sampleIllust(910L))),
            cfg,
        )
        harvester.flushInternal("bad_body")
        assertEquals(1, ingestCalls)
        assertFalse(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 910L)))

        // Still within 30s backoff window.
        nowMs += 10_000L
        harvester.enqueueCandidatesInternal(
            listOf(WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 910L, sampleIllust(910L))),
            cfg,
        )
        harvester.flushInternal("during_backoff")
        assertEquals(1, probeCalls)

        // 2. HTTP 403 must back off and NOT poison seenStore.
        ingestMode = "403"
        nowMs += 25_000L
        harvester.flushInternal("waf_403")
        assertEquals(2, ingestCalls)
        assertFalse(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 910L)))

        // Backoff doubled to 60s on second consecutive failure.
        nowMs += 35_000L
        harvester.enqueueCandidatesInternal(
            listOf(WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, 910L, sampleIllust(910L))),
            cfg,
        )
        harvester.flushInternal("still_backed_off_after_403")
        assertEquals(2, probeCalls)

        // 3. Recovery succeeds and marks seen.
        ingestMode = "ok"
        nowMs += 30_000L
        harvester.flushInternal("recovered")
        assertEquals(3, ingestCalls)
        assertTrue(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 910L)))
    }

    @Test
    fun `background flush arriving mid-foreground-flush upgrades to forcePersist and drains remainder`() = runBlocking {
        val seenStore = MemorySeenStore()
        val firstProbeEntered = CompletableDeferred<Unit>()
        val releaseFirstProbe = CompletableDeferred<Unit>()
        var probeCount = 0
        val cfg = WorkHarvestConfig(enabled = true, probeBatchSize = 10, ingestBatchSize = 50)
        val transport = object : WorkHarvestTransport {
            override suspend fun probe(request: WorkHarvestProbeReq): Response<WorkHarvestProbeResp> {
                probeCount++
                if (probeCount == 1) {
                    firstProbeEntered.complete(Unit)
                    releaseFirstProbe.await()
                }
                return Response.success(
                    WorkHarvestProbeResp(ok = true, want = WorkHarvestWant(emptyList(), emptyList())),
                )
            }

            override suspend fun ingest(
                contentEncoding: String,
                bodySha256: String,
                signature: String,
                body: RequestBody,
            ): Response<WorkHarvestIngestResp> = error("no ingest expected")
        }
        val harvester = WorkHarvester(
            configProvider = { cfg },
            onServerDisabled = {},
            transport = transport,
            seenStore = seenStore,
            hmacConfigured = { true },
            hmacSigner = { "sig" },
            elapsedRealtimeMs = { 1_000L },
            gsonProvider = { gson },
        )

        // 13 items with probeBatchSize=10: foreground flush normally stops after batch 1 (3 < 10),
        // but a concurrent background flush arriving mid-flight must drain the remaining 3 AND force-persist.
        harvester.enqueueCandidatesInternal(
            (1L..13L).map { WorkHarvester.Candidate(WorkHarvester.KIND_ILLUST, it, sampleIllust(it)) },
            cfg,
        )
        val fgJob = async { harvester.flushInternal("tick", forcePersist = false) }
        firstProbeEntered.await()
        harvester.flushInternal("background", forcePersist = true)
        releaseFirstProbe.complete(Unit)
        fgJob.await()

        assertEquals(2, probeCount)
        assertEquals(1, seenStore.forcePersistCalls)
        assertTrue(seenStore.contains(WorkHarvester.packKey(WorkHarvester.KIND_ILLUST, 13L)))
    }

    @Test
    fun `sanitizeToJsonObject strips Pixiv v2 numeric self profile_publicity codes and demographics`() {
        val snapshot = WorkHarvester.UserDetailSnapshot(
            id = 20802014L,
            user = sampleUser(20802014L),
            profile = Profile(
                gender = "male",
                region = "Tokyo",
                address_id = 13,
                country_code = "JP",
                birth = "1998-03-14",
                birth_year = 1998,
                birth_day = "03-14",
                job = "Engineer",
                job_id = 7,
                total_illusts = 12,
                twitter_url = "https://twitter.com/artist",
            ),
            profile_publicity = ceui.pixiv.api.model.ProfilePublicity(
                gender = "0",
                region = "2",
                birth_year = "2",
                birth_day = "0",
                job = "1",
                pawoo = false,
            ),
        )
        val sanitized = WorkHarvester.sanitizeToJsonObject(gson, WorkHarvester.KIND_USER_DETAIL, snapshot)
        assertNotNull(sanitized)
        val profile = sanitized!!.getAsJsonObject("profile")
        assertEquals(12, profile.get("total_illusts").asInt)
        assertEquals("https://twitter.com/artist", profile.get("twitter_url").asString)
        assertFalse(profile.has("gender"))
        assertFalse(profile.has("region"))
        assertFalse(profile.has("address_id"))
        assertFalse(profile.has("country_code"))
        assertFalse(profile.has("birth"))
        assertFalse(profile.has("birth_year"))
        assertFalse(profile.has("birth_day"))
        assertFalse(profile.has("job"))
        assertFalse(profile.has("job_id"))

        val pub = sanitized.getAsJsonObject("profile_publicity")
        assertFalse(pub.has("gender"))
        assertFalse(pub.has("region"))
        assertFalse(pub.has("birth_year"))
        assertFalse(pub.has("birth_day"))
        assertFalse(pub.has("job"))
        assertEquals(false, pub.get("pawoo").asBoolean)
    }

    @Test
    fun `observeUserDetail skips logged-in user self profile while keeping other artists`() = runBlocking {
        val seenStore = MemorySeenStore()
        val probedUserDetails = mutableListOf<Long>()
        val cfg = WorkHarvestConfig(enabled = true, probeBatchSize = 10, ingestBatchSize = 50)
        var configReads = 0
        val transport = object : WorkHarvestTransport {
            override suspend fun probe(request: WorkHarvestProbeReq): Response<WorkHarvestProbeResp> {
                probedUserDetails.addAll(request.user_detail)
                return Response.success(
                    WorkHarvestProbeResp(ok = true, want = WorkHarvestWant()),
                )
            }

            override suspend fun ingest(
                contentEncoding: String,
                bodySha256: String,
                signature: String,
                body: RequestBody,
            ): Response<WorkHarvestIngestResp> = error("no ingest expected")
        }
        val harvester = WorkHarvester(
            configProvider = {
                configReads++
                cfg
            },
            onServerDisabled = {},
            transport = transport,
            seenStore = seenStore,
            hmacConfigured = { true },
            hmacSigner = { "sig" },
            elapsedRealtimeMs = { 1_000L },
            gsonProvider = { gson },
            loggedInUidProvider = { 31660292L },
        )
        harvester.start()

        val selfSnapshot = WorkHarvester.UserDetailSnapshot(
            id = 31660292L,
            user = sampleUser(31660292L),
            profile = Profile(total_illusts = 1),
        )
        val artistSnapshot = WorkHarvester.UserDetailSnapshot(
            id = 1039353L,
            user = sampleUser(1039353L),
            profile = Profile(total_illusts = 416),
        )
        // Self-profile skip happens synchronously before reading config or scheduling IO enqueue.
        harvester.observeUserDetail(selfSnapshot)
        assertEquals(0, configReads)

        harvester.observeUserDetail(artistSnapshot)
        assertEquals(1, configReads)
        val deadlineNs = System.nanoTime() + 2_000_000_000L
        while (probedUserDetails.isEmpty() && System.nanoTime() < deadlineNs) {
            harvester.flushInternal("test", forcePersist = true)
            if (probedUserDetails.isEmpty()) kotlinx.coroutines.delay(15)
        }

        assertEquals(listOf(1039353L), probedUserDetails)
    }
}
