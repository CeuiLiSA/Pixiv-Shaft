package ceui.pixiv.ui.publish

import ceui.pixiv.api.API
import java.util.UUID
import javax.inject.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

@OptIn(ExperimentalCoroutinesApi::class)
class PublishRepositoryAndViewModelTest {

    private lateinit var server: MockWebServer
    private lateinit var api: API
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        server = MockWebServer()
        server.start()
        api = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().build())
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(API::class.java)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        server.shutdown()
    }

    private class InMemoryDraftStore : PublishDraftStore {
        private val strings = mutableMapOf<String, String>()
        private val bools = mutableMapOf<String, Boolean>()
        override fun getString(key: String): String? = strings[key]
        override fun putString(key: String, value: String) {
            strings[key] = value
        }

        override fun getBoolean(key: String, default: Boolean): Boolean = bools[key] ?: default
        override fun putBoolean(key: String, value: Boolean) {
            bools[key] = value
        }

        override fun remove(key: String) {
            strings.remove(key)
        }
    }

    private class FakeMediaGateway(
        var cleanedUp: Boolean = false,
    ) : PublishMediaGateway {
        override suspend fun inspectUri(uriString: String): PublishMediaItem = PublishMediaItem(
            id = UUID.randomUUID().toString(),
            uriString = uriString,
            displayName = uriString.substringAfterLast('/'),
            mimeType = "image/jpeg",
            sizeBytes = 64_000L,
            width = 1206,
            height = 1200,
        )

        override suspend fun prepareUpload(
            draft: PublishDraftData,
            onPreparing: (index: Int, total: Int) -> Unit,
            onUploadProgress: (bytesSent: Long, totalBytes: Long, percent: Int) -> Unit,
        ): PreparedUploadPayload {
            onPreparing(1, draft.media.size)
            val parts = mutableListOf<MultipartBody.Part>()
            PublishFormFields.buildTextFields(draft).forEach { (k, v) ->
                parts += MultipartBody.Part.createFormData(k, v)
            }
            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            parts += MultipartBody.Part.createFormData(
                "files[]",
                "image_0.jpeg",
                fakeJpeg.toRequestBody("image/jpeg".toMediaType()),
            )
            onUploadProgress(fakeJpeg.size.toLong(), fakeJpeg.size.toLong(), 100)
            return PreparedUploadPayload(
                parts = parts,
                totalFileBytes = fakeJpeg.size.toLong(),
                cleanup = { cleanedUp = true },
            )
        }
    }

    private fun createRepo(
        store: InMemoryDraftStore = InMemoryDraftStore(),
        gateway: PublishMediaGateway = FakeMediaGateway(),
    ): PublishRepository = PublishRepository(
        apiProvider = Provider { api },
        mediaGateway = gateway,
        draftStore = store,
        objectPool = null,
        currentUidProvider = { 128729354L },
        errorMessageResolver = { kind, detail -> "${kind.name}:${detail.orEmpty()}" },
        pollIntervalMs = 0L,
        maxPollAttempts = 6,
    )

    @Test
    fun `full upload pipeline sends multipart fields, survives transient poll error, and returns published illust`() =
        runTest(testDispatcher) {
            val store = InMemoryDraftStore()
            val gateway = FakeMediaGateway()
            val repo = createRepo(store, gateway)

            val draft = PublishDraftData(
                media = listOf(gateway.inspectUri("content://mock/gold.jpg")),
                title = "抱着我的小金砖",
                caption = "接好运",
                tags = listOf(PublishTagItem("パワーパフガールズ", "飞天小女警", 5356)),
                guidelinesAcknowledged = true,
            )
            repo.saveDraft(draft)
            assertTrue(repo.hasSavedDraft())

            // 1. POST /v2/upload/illust
            server.enqueue(MockResponse().setBody("""{"convert_key":"53ce9eda449932752308f9cbb1c92e07"}"""))
            // 2. POST /v1/upload/status -> RUNNING
            server.enqueue(MockResponse().setBody("""{"illust_id":0,"status":"RUNNING"}"""))
            // 3. POST /v1/upload/status -> transient 502 (should retry cleanly!)
            server.enqueue(MockResponse().setResponseCode(502).setBody("bad gateway"))
            // 4. POST /v1/upload/status -> COMPLETE
            server.enqueue(MockResponse().setBody("""{"illust_id":153336169,"status":"COMPLETE"}"""))
            // 5. GET /v1/illust/detail?illust_id=153336169
            server.enqueue(
                MockResponse().setBody(
                    """{"illust":{"id":153336169,"title":"抱着我的小金砖","type":"illust","page_count":1}}""",
                ),
            )

            val observed = mutableListOf<PublishStage>()
            val finalStage = repo.publishIllust(draft) { observed += it }

            assertTrue(gateway.cleanedUp)
            assertTrue(finalStage is PublishStage.Succeeded)
            finalStage as PublishStage.Succeeded
            assertEquals(153336169L, finalStage.illustId)
            assertEquals("抱着我的小金砖", finalStage.illust?.title)
            // 投稿成功后自动清空草稿并记住投稿须知已确认
            assertFalse(repo.hasSavedDraft())
            assertTrue(repo.isGuidelinesAcknowledged())

            val uploadReq = server.takeRequest()
            assertEquals("POST", uploadReq.method)
            assertEquals("/v2/upload/illust", uploadReq.path)
            val bodyUtf8 = uploadReq.body.readUtf8()
            assertTrue(bodyUtf8.contains("""name="type""""))
            assertTrue(bodyUtf8.contains("illust"))
            assertTrue(bodyUtf8.contains("""name="title""""))
            assertTrue(bodyUtf8.contains("抱着我的小金砖"))
            assertTrue(bodyUtf8.contains("""name="tags[]""""))
            assertTrue(bodyUtf8.contains("パワーパフガールズ"))
            assertTrue(bodyUtf8.contains("""name="tag_full_lock""""))
            assertTrue(bodyUtf8.contains("""name="files[]"; filename="image_0.jpeg""""))

            val poll1 = server.takeRequest()
            assertEquals("/v1/upload/status", poll1.path)
            assertEquals("convert_key=53ce9eda449932752308f9cbb1c92e07", poll1.body.readUtf8())
        }

    @Test
    fun `pixiv http 400 error extracts user_message cleanly and preserves draft`() = runTest(testDispatcher) {
        val store = InMemoryDraftStore()
        val gateway = FakeMediaGateway()
        val repo = createRepo(store, gateway)

        val draft = PublishDraftData(
            media = listOf(gateway.inspectUri("content://mock/a.jpg")),
            title = "测试标题",
            tags = listOf(PublishTagItem("test")),
            guidelinesAcknowledged = true,
        )
        repo.saveDraft(draft)

        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":{"user_message":"包含禁止投稿的内容，请修改后重试","message":"bad_request"}}"""),
        )

        val result = repo.publishIllust(draft) {}
        assertTrue(result is PublishStage.Failed)
        assertEquals("包含禁止投稿的内容，请修改后重试", (result as PublishStage.Failed).message)
        assertTrue(gateway.cleanedUp)
        // 失败保留用户草稿，不丢失已填内容
        assertTrue(repo.hasSavedDraft())
    }

    @Test
    fun `viewModel handles media reorder, undo, debounced tag suggestions, and draft save-restore`() =
        runTest(testDispatcher) {
            val store = InMemoryDraftStore()
            val gateway = FakeMediaGateway()
            val repo = createRepo(store, gateway)

            server.enqueue(
                MockResponse().setBody(
                    """{"tags":[{"name":"オリジナル","translated_name":"原创","work_count":999999}]}""",
                ),
            )
            server.enqueue(
                MockResponse().setBody(
                    """{"tags":[{"name":"パワーパフガールズ","translated_name":"飞天小女警","work_count":5356}]}""",
                ),
            )

            val vm = PublishIllustViewModel(repo)
            awaitCondition { vm.uiState.value.recommendedTags.isNotEmpty() }
            assertEquals(1, vm.uiState.value.recommendedTags.size)
            assertEquals("オリジナル", vm.uiState.value.recommendedTags.first().name)

            // 添加两张图并测试重复过滤
            vm.addMediaUriStrings(listOf("content://a/1.jpg", "content://a/2.jpg", "content://a/1.jpg"))
            advanceUntilIdle()
            assertEquals(2, vm.uiState.value.draft.media.size)
            assertEquals("1.jpg", vm.uiState.value.draft.media[0].displayName)
            assertEquals("2.jpg", vm.uiState.value.draft.media[1].displayName)

            // 将第 2 张提升为封面
            vm.promoteToCover(1)
            assertEquals("2.jpg", vm.uiState.value.draft.media[0].displayName)
            assertEquals(0, vm.uiState.value.selectedPreviewIndex)

            // 删除后可撤销恢复
            val removedId = vm.uiState.value.draft.media[0].id
            vm.removeMedia(removedId)
            assertEquals(1, vm.uiState.value.draft.media.size)
            vm.undoRemoveMedia()
            assertEquals(2, vm.uiState.value.draft.media.size)
            assertEquals("2.jpg", vm.uiState.value.draft.media[0].displayName)

            // 防抖标签联想
            vm.updateTagQuery("飞天")
            advanceTimeBy(300L)
            awaitCondition { vm.uiState.value.tagSuggestions.isNotEmpty() }
            assertEquals(1, vm.uiState.value.tagSuggestions.size)
            assertEquals("パワーパフガールズ", vm.uiState.value.tagSuggestions.first().name)

            // 选中联想标签后自动清空查询并进入已选列表
            assertTrue(vm.addTag(vm.uiState.value.tagSuggestions.first()))
            assertEquals("", vm.uiState.value.tagQuery)
            assertEquals(1, vm.uiState.value.draft.tags.size)
            // 重复标签不重复加入
            assertFalse(vm.addTag(PublishTagItem("パワーパフガールズ")))

            // 填写标题并保存草稿（同时校验 workType = MANGA 持久化与恢复）
            vm.selectWorkType(PublishWorkType.MANGA)
            assertEquals(PublishWorkType.MANGA, vm.uiState.value.draft.workType)
            vm.updateTitle("春日小画")
            vm.setGuidelinesAcknowledged(true)
            assertTrue(vm.uiState.value.isReadyToPublish)
            assertTrue(vm.shouldInterceptBack())
            vm.saveDraftAndClose()
            assertTrue(repo.hasSavedDraft())

            // 新建 ViewModel 检测到草稿并能恢复
            server.enqueue(MockResponse().setBody("""{"tags":[]}"""))
            val vm2 = PublishIllustViewModel(repo)
            advanceUntilIdle()
            assertTrue(vm2.uiState.value.hasRestorableDraft)
            vm2.restoreSavedDraft()
            advanceUntilIdle()
            assertEquals("春日小画", vm2.uiState.value.draft.title)
            assertEquals(PublishWorkType.MANGA, vm2.uiState.value.draft.workType)
            assertEquals(2, vm2.uiState.value.draft.media.size)
            assertEquals(1, vm2.uiState.value.draft.tags.size)
        }

    @Test
    fun `manga work type uploads with type=manga to v2 upload illust and returns manga detail`() =
        runTest(testDispatcher) {
            val store = InMemoryDraftStore()
            val gateway = FakeMediaGateway()
            val repo = createRepo(store, gateway)

            val draft = PublishDraftData(
                media = listOf(
                    gateway.inspectUri("content://mock/p1.jpg"),
                    gateway.inspectUri("content://mock/p2.jpg"),
                ),
                title = "明治深宫的塔菲",
                caption = "关注塔菲谢谢喵",
                tags = listOf(
                    PublishTagItem("塔菲"),
                    PublishTagItem("バーチャルYouTuber", "虚拟主播"),
                ),
                workType = PublishWorkType.MANGA,
                guidelinesAcknowledged = true,
            )

            server.enqueue(MockResponse().setBody("""{"convert_key":"4b1b4bf7ecb84d2b6369952031330b25"}"""))
            server.enqueue(MockResponse().setBody("""{"illust_id":0,"status":"RUNNING"}"""))
            server.enqueue(MockResponse().setBody("""{"illust_id":153374321,"status":"COMPLETE"}"""))
            server.enqueue(
                MockResponse().setBody(
                    """{"illust":{"id":153374321,"title":"明治深宫的塔菲","type":"manga","page_count":2}}""",
                ),
            )

            val finalStage = repo.publishIllust(draft) {}
            assertTrue(finalStage is PublishStage.Succeeded)
            finalStage as PublishStage.Succeeded
            assertEquals(153374321L, finalStage.illustId)
            assertEquals("manga", finalStage.illust?.type)

            val uploadReq = server.takeRequest()
            assertEquals("POST", uploadReq.method)
            assertEquals("/v2/upload/illust", uploadReq.path)
            val bodyUtf8 = uploadReq.body.readUtf8()
            assertTrue(Regex("""name="type"(?:\r\n[^\r\n]+)*\r\n\r\nmanga\r\n""").containsMatchIn(bodyUtf8))
            assertTrue(bodyUtf8.contains("明治深宫的塔菲"))
            assertTrue(bodyUtf8.contains("バーチャルYouTuber"))
        }

    @Test
    fun `restore draft recheck merges by id without clobbering edits and handles throwing inspector`() =
        runTest(testDispatcher) {
            val store = InMemoryDraftStore()
            val gate = CompletableDeferred<Unit>()
            val gatedGateway = object : PublishMediaGateway {
                override suspend fun inspectUri(uriString: String): PublishMediaItem {
                    if (uriString == "content://a/throw.jpg") {
                        throw SecurityException("Permission revoked")
                    }
                    if (uriString.startsWith("content://restored/")) {
                        gate.await()
                        val err = if (uriString.endsWith("bad.jpg")) PublishMediaError.UNREADABLE else null
                        return PublishMediaItem(
                            id = "fresh_$uriString",
                            uriString = uriString,
                            displayName = uriString.substringAfterLast('/'),
                            mimeType = "image/jpeg",
                            sizeBytes = if (err == null) 250_000L else 0L,
                            width = if (err == null) 1000 else 0,
                            height = if (err == null) 1000 else 0,
                            error = err,
                        )
                    }
                    return PublishMediaItem(
                        id = "id_$uriString",
                        uriString = uriString,
                        displayName = uriString.substringAfterLast('/'),
                        mimeType = "image/png",
                        sizeBytes = 300_000L,
                        width = 800,
                        height = 600,
                    )
                }

                override suspend fun prepareUpload(
                    draft: PublishDraftData,
                    onPreparing: (Int, Int) -> Unit,
                    onUploadProgress: (Long, Long, Int) -> Unit,
                ): PreparedUploadPayload = error("unused")
            }

            val repo = createRepo(store, gatedGateway)
            repo.saveDraft(
                PublishDraftData(
                    media = listOf(
                        PublishMediaItem("keep_id", "content://restored/bad.jpg", "bad.jpg", "image/jpeg", 100L, 100, 100),
                        PublishMediaItem("del_id", "content://restored/del.jpg", "del.jpg", "image/jpeg", 100L, 100, 100),
                    ),
                    title = "草稿",
                    tags = listOf(PublishTagItem("原创")),
                    guidelinesAcknowledged = true,
                ),
            )

            server.enqueue(MockResponse().setBody("""{"tags":[]}"""))
            val vm = PublishIllustViewModel(repo)
            advanceUntilIdle()

            // Restore starts async recheck (suspended on gate)
            vm.restoreSavedDraft()
            assertEquals(2, vm.uiState.value.inspectingMediaCount)
            assertFalse(vm.uiState.value.isReadyToPublish)

            // User deletes del_id and adds a brand-new image while recheck is still in flight
            vm.removeMedia("del_id")
            vm.addMediaUriStrings(listOf("content://new/fresh.png", "content://a/throw.jpg"))
            advanceUntilIdle()

            // Release restore recheck gate
            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(0, vm.uiState.value.inspectingMediaCount)
            val finalMedia = vm.uiState.value.draft.media
            // Deleted item must NOT be resurrected; fresh.png and unreadable throw.jpg stay intact;
            // keep_id receives its updated UNREADABLE status in-place.
            assertEquals(3, finalMedia.size)
            assertEquals("keep_id", finalMedia[0].id)
            assertEquals(PublishMediaError.UNREADABLE, finalMedia[0].error)
            assertEquals("fresh.png", finalMedia[1].displayName)
            assertEquals(null, finalMedia[1].error)
            assertEquals("content://a/throw.jpg", finalMedia[2].uriString)
            assertEquals(PublishMediaError.UNREADABLE, finalMedia[2].error)

            // Clearing draft while inspecting cancels stale inspection and resets count to 0
            vm.clearFormDraft()
            advanceUntilIdle()
            assertEquals(0, vm.uiState.value.draft.media.size)
            assertEquals(0, vm.uiState.value.inspectingMediaCount)
        }

    private fun TestScope.awaitCondition(
        timeoutMs: Long = 5_000L,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            advanceUntilIdle()
            if (condition()) return
            Thread.sleep(15L)
        }
        advanceUntilIdle()
    }
}
