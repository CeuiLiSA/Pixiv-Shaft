package ceui.pixiv.chat.forward

import ceui.pixiv.chat.api.ChatFrame
import ceui.pixiv.chat.api.ChatThreadId
import ceui.pixiv.chat.data.ChatMessageEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatForwardManagerTest {

    private data class SentCall(
        val toUid: Long?,
        val clientMsgId: String,
        val text: String,
        val illustId: Long?,
        val stickerId: Long?,
        val mediaIds: List<String>,
    )

    private class FakeTransport(
        initialConnectedUid: Long? = 100L,
        private val onSend: (SentCall, FakeTransport) -> Boolean = { call, t ->
            t.emitEcho(call)
            true
        },
    ) : ChatForwardTransport {
        val sentCalls = mutableListOf<SentCall>()
        private val echoes = MutableSharedFlow<ChatFrame.Msg>(extraBufferCapacity = 32)
        private val errs = MutableSharedFlow<ChatFrame.Err>(extraBufferCapacity = 32)
        val connectedUidState = MutableStateFlow(initialConnectedUid)
        private var nextServerTs = 1_700_000_000_000L

        override val msgEchoes: Flow<ChatFrame.Msg> = echoes
        override val errFrames: Flow<ChatFrame.Err> = errs
        override val connectedUid: StateFlow<Long?> = connectedUidState

        override fun send(
            toUid: Long?,
            clientMsgId: String,
            text: String,
            illustId: Long?,
            stickerId: Long?,
            mediaIds: List<String>,
        ): Boolean {
            val call = SentCall(toUid, clientMsgId, text, illustId, stickerId, mediaIds)
            sentCalls.add(call)
            return onSend(call, this)
        }

        fun emitEcho(call: SentCall, senderUid: Long = connectedUidState.value ?: 100L) {
            nextServerTs += 10L
            val room = if (call.toUid == null) {
                ChatThreadId.ROOM_GLOBAL
            } else {
                ChatThreadId.oneOnOneThreadId(senderUid, call.toUid)
            }
            echoes.tryEmit(
                ChatFrame.Msg(
                    room = room,
                    uid = senderUid,
                    displayName = "Sender",
                    clientMsgId = call.clientMsgId,
                    text = call.text,
                    illustId = call.illustId,
                    ts = nextServerTs,
                    stickerId = call.stickerId,
                    hasAttachment = call.mediaIds.isNotEmpty(),
                ),
            )
        }

        fun emitErr(cmid: String, code: String, message: String? = null) {
            errs.tryEmit(ChatFrame.Err(code = code, clientMsgId = cmid, message = message))
        }
    }

    private fun entity(
        key: String,
        text: String,
        ts: Long,
        uid: Long = 100L,
        stickerId: Long? = null,
        hasAttachment: Boolean = false,
    ) = ChatMessageEntity(
        localKey = key,
        clientMsgId = key,
        uid = uid,
        room = "global",
        displayName = "User$uid",
        text = text,
        ts = ts,
        stickerId = stickerId,
        hasAttachment = hasAttachment,
    )

    private fun createManager(
        scope: TestScope,
        transport: ChatForwardTransport,
        mediaPreparer: ChatForwardMediaPreparer = object : ChatForwardMediaPreparer {
            override suspend fun prepareMediaIds(
                authorUid: Long,
                messageRef: String,
                selfUid: Long,
                indices: List<Int>?,
            ): List<String> = emptyList()
        },
        connectWaitMs: Long = 200L,
    ): ChatForwardManager = ChatForwardManager(
        transport = transport,
        mediaPreparer = mediaPreparer,
        scope = scope,
        interSendDelayMs = 10L,
        rateLimitPaceMs = 20L,
        rateLimitRetryDelayMs = 30L,
        ackTimeoutMs = 5_000L,
        connectWaitMs = connectWaitMs,
        clockMs = { scope.testScheduler.currentTime },
    )

    @Test
    fun `one-by-one forward preserves strict chronological order even when first item is a slow photo`() =
        runTest(StandardTestDispatcher()) {
            val deliveredOrder = mutableListOf<String>()
            val transport = FakeTransport { call, t ->
                launch {
                    // Simulate slow async server bind on photo message, instant echo on text
                    delay(if (call.mediaIds.isNotEmpty()) 200L else 5L)
                    deliveredOrder.add(call.text)
                    t.emitEcho(call)
                }
                true
            }
            val mediaPreparer = object : ChatForwardMediaPreparer {
                override suspend fun prepareMediaIds(
                    authorUid: Long,
                    messageRef: String,
                    selfUid: Long,
                    indices: List<Int>?,
                ): List<String> {
                    delay(150L)
                    return if (messageRef == "k1") listOf("media-uuid-1") else emptyList()
                }
            }
            val manager = createManager(this, transport, mediaPreparer)
            val events = mutableListOf<ForwardEvent>()
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                manager.events.collect { events.add(it) }
            }

            val photoFirst = entity("k1", "[图片]", ts = 1_000L, hasAttachment = true)
            val textSecond = entity("k2", "第二条文本", ts = 2_000L)
            val stickerThird = entity("k3", "[贴纸]", ts = 3_000L, stickerId = 88L)

            // Deliberately pass out-of-order selection!
            manager.forwardOneByOne(
                target = ForwardTarget.DirectMessage(peerUid = 200L, title = "小红"),
                messages = listOf(stickerThird, photoFirst, textSecond),
                newestFirstOrder = listOf(stickerThird, textSecond, photoFirst),
                comment = "发给你看看",
                selfUid = 100L,
                imageFallbackText = "[图片]",
                stickerFallbackText = "[贴纸]",
            )
            advanceUntilIdle()
            collectJob.cancel()

            // Must land strictly in chronological order, with optional comment LAST
            assertEquals(listOf("[图片]", "第二条文本", "[贴纸]", "发给你看看"), deliveredOrder)
            assertEquals(listOf("media-uuid-1"), transport.sentCalls[0].mediaIds)
            assertEquals(88L, transport.sentCalls[2].stickerId)
            assertTrue(events.single() is ForwardEvent.Completed)
            val done = events.single() as ForwardEvent.Completed
            assertEquals(4, done.sentCount)
            assertEquals(0, done.failedCount)
        }

    @Test
    fun `one-by-one forward retries rate_limited item in-place without reordering subsequent items`() =
        runTest(StandardTestDispatcher()) {
            var secondItemRateLimitsRemaining = 2
            val deliveredOrder = mutableListOf<String>()
            val transport = FakeTransport { call, t ->
                launch {
                    if (call.text == "第二条" && secondItemRateLimitsRemaining > 0) {
                        secondItemRateLimitsRemaining--
                        t.emitErr(call.clientMsgId, "rate_limited")
                    } else {
                        deliveredOrder.add(call.text)
                        t.emitEcho(call)
                    }
                }
                true
            }
            val manager = createManager(this, transport)
            val events = mutableListOf<ForwardEvent>()
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                manager.events.collect { events.add(it) }
            }

            manager.forwardOneByOne(
                target = ForwardTarget.Global("公屏闲聊"),
                messages = listOf(
                    entity("k3", "第三条", ts = 3000L),
                    entity("k1", "第一条", ts = 1000L),
                    entity("k2", "第二条", ts = 2000L),
                ),
                newestFirstOrder = emptyList(),
                comment = null,
                selfUid = 100L,
                imageFallbackText = "[图片]",
                stickerFallbackText = "[贴纸]",
            )
            advanceUntilIdle()
            collectJob.cancel()

            assertEquals(listOf("第一条", "第二条", "第三条"), deliveredOrder)
            // 1 + 3 attempts for second item + 1 = 5 total send calls
            assertEquals(5, transport.sentCalls.size)
            val done = events.single() as ForwardEvent.Completed
            assertEquals(3, done.sentCount)
            assertEquals(0, done.failedCount)
        }

    @Test
    fun `combined forward sends one valid chronological record card followed by optional comment`() =
        runTest(StandardTestDispatcher()) {
            val transport = FakeTransport { call, t ->
                launch { t.emitEcho(call) }
                true
            }
            val manager = createManager(this, transport)
            val events = mutableListOf<ForwardEvent>()
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                manager.events.collect { events.add(it) }
            }

            manager.forwardCombined(
                target = ForwardTarget.DirectMessage(peerUid = 300L, title = "小蓝"),
                title = "公屏闲聊的聊天记录",
                messages = listOf(
                    entity("k2", "后说的", ts = 2000L, uid = 200L),
                    entity("k1", "先说的", ts = 1000L, uid = 100L),
                ),
                newestFirstOrder = emptyList(),
                comment = "整理好了",
                selfUid = 100L,
                selfDisplayName = "我自己",
                peerDisplayName = null,
                isGlobalRoom = true,
                imagePlaceholder = "[图片]",
                stickerPlaceholder = "[贴纸]",
                recordPrefix = "[聊天记录]",
            )
            advanceUntilIdle()
            collectJob.cancel()

            assertEquals(2, transport.sentCalls.size)
            val decoded = ChatForwardRecordCodec.decode(transport.sentCalls[0].text)
            assertNotNull(decoded)
            assertEquals(listOf("先说的", "后说的"), decoded!!.items.map { it.text })
            assertEquals("整理好了", transport.sentCalls[1].text)
            assertTrue(events.single() is ForwardEvent.Completed)
        }

    @Test
    fun `global_send_disabled aborts forward immediately and surfaces server message`() =
        runTest(StandardTestDispatcher()) {
            val transport = FakeTransport { call, t ->
                launch { t.emitErr(call.clientMsgId, "global_send_disabled", "公共聊天室当前已关闭发言") }
                true
            }
            val manager = createManager(this, transport)
            val events = mutableListOf<ForwardEvent>()
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                manager.events.collect { events.add(it) }
            }

            manager.forwardOneByOne(
                target = ForwardTarget.Global("公屏闲聊"),
                messages = listOf(
                    entity("k1", "一", ts = 1000L),
                    entity("k2", "二", ts = 2000L),
                ),
                newestFirstOrder = emptyList(),
                comment = null,
                selfUid = 100L,
                imageFallbackText = "[图片]",
                stickerFallbackText = "[贴纸]",
            )
            advanceUntilIdle()
            collectJob.cancel()

            assertEquals(1, transport.sentCalls.size)
            assertEquals(ForwardProgress.Idle, manager.progress.value)
            val failed = events.single() as ForwardEvent.Failed
            assertEquals("global_send_disabled", failed.reasonCode)
            assertEquals("公共聊天室当前已关闭发言", failed.serverMessage)
        }

    @Test
    fun `multi-target one-by-one forward prepares media once deduplicates targets and preserves per-target order`() =
        runTest(StandardTestDispatcher()) {
            var mediaPrepareCalls = 0
            val transport = FakeTransport { call, t ->
                launch { t.emitEcho(call) }
                true
            }
            val mediaPreparer = object : ChatForwardMediaPreparer {
                override suspend fun prepareMediaIds(
                    authorUid: Long,
                    messageRef: String,
                    selfUid: Long,
                    indices: List<Int>?,
                ): List<String> {
                    if (messageRef == "p1") {
                        mediaPrepareCalls++
                        return listOf("media-shared-1")
                    }
                    return emptyList()
                }
            }
            val manager = createManager(this, transport, mediaPreparer)
            val events = mutableListOf<ForwardEvent>()
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                manager.events.collect { events.add(it) }
            }

            val m1 = entity("p1", "[图片]", ts = 1_000L, hasAttachment = true)
            val m2 = entity("p2", "文字消息", ts = 2_000L)
            val targetA = ForwardTarget.DirectMessage(peerUid = 201L, title = "小红")
            val targetB = ForwardTarget.DirectMessage(peerUid = 202L, title = "小蓝")

            // Pass duplicate targetA intentionally to verify deduplication
            manager.forwardOneByOne(
                targets = listOf(targetA, targetB, targetA),
                messages = listOf(m2, m1),
                newestFirstOrder = listOf(m2, m1),
                comment = "一起看看",
                selfUid = 100L,
                imageFallbackText = "[图片]",
                stickerFallbackText = "[贴纸]",
            )
            advanceUntilIdle()
            collectJob.cancel()

            // Media uploaded / prepared only once even though 2 recipients received it
            assertEquals(1, mediaPrepareCalls)
            assertEquals(6, transport.sentCalls.size)
            assertEquals(
                listOf(201L, 201L, 201L, 202L, 202L, 202L),
                transport.sentCalls.map { it.toUid },
            )
            assertEquals(
                listOf("[图片]", "文字消息", "一起看看", "[图片]", "文字消息", "一起看看"),
                transport.sentCalls.map { it.text },
            )
            assertEquals(listOf("media-shared-1"), transport.sentCalls[0].mediaIds)
            assertEquals(listOf("media-shared-1"), transport.sentCalls[3].mediaIds)
            val done = events.single() as ForwardEvent.Completed
            assertEquals(6, done.sentCount)
            assertEquals(0, done.failedCount)
            assertEquals(2, done.targetCount)
        }

    @Test
    fun `forwardRawRecord forwards an existing chat record card to multiple targets with trailing comment`() =
        runTest(StandardTestDispatcher()) {
            val transport = FakeTransport { call, t ->
                launch { t.emitEcho(call) }
                true
            }
            val manager = createManager(this, transport)
            val events = mutableListOf<ForwardEvent>()
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                manager.events.collect { events.add(it) }
            }

            val record = ChatForwardRecord(
                title = "历史聊天记录",
                totalCount = 2,
                items = listOf(
                    ChatForwardItem(uid = 1L, displayName = "Alice", ts = 1_000L, text = "第一条"),
                    ChatForwardItem(uid = 2L, displayName = "Bob", ts = 2_000L, text = "第二条"),
                ),
            )
            manager.forwardRawRecord(
                targets = listOf(
                    ForwardTarget.Global("公屏闲聊"),
                    ForwardTarget.DirectMessage(peerUid = 301L, title = "小绿"),
                ),
                record = record,
                comment = "原封转发",
                selfUid = 100L,
                recordPrefix = "[聊天记录]",
            )
            advanceUntilIdle()
            collectJob.cancel()

            assertEquals(4, transport.sentCalls.size)
            assertEquals(listOf(null, null, 301L, 301L), transport.sentCalls.map { it.toUid })
            val firstDecoded = ChatForwardRecordCodec.decode(transport.sentCalls[0].text)
            assertNotNull(firstDecoded)
            assertEquals("历史聊天记录", firstDecoded!!.title)
            assertEquals("原封转发", transport.sentCalls[1].text)
            val secondDecoded = ChatForwardRecordCodec.decode(transport.sentCalls[2].text)
            assertNotNull(secondDecoded)
            assertEquals(listOf("第一条", "第二条"), secondDecoded!!.items.map { it.text })
            assertEquals("原封转发", transport.sentCalls[3].text)
            val done = events.single() as ForwardEvent.Completed
            assertEquals(4, done.sentCount)
            assertEquals(2, done.targetCount)
        }

    @Test
    fun `combined forward bundles photo media_ids and indices so recipients in another DM can view photos`() =
        runTest(StandardTestDispatcher()) {
            val transport = FakeTransport { call, t ->
                launch { t.emitEcho(call) }
                true
            }
            val mediaPreparer = object : ChatForwardMediaPreparer {
                override suspend fun prepareMediaIds(
                    authorUid: Long,
                    messageRef: String,
                    selfUid: Long,
                    indices: List<Int>?,
                ): List<String> = when (messageRef) {
                    "photo-msg-1" -> listOf("media-a", "media-b")
                    "photo-msg-2" -> listOf("media-c")
                    else -> emptyList()
                }
            }
            val manager = createManager(this, transport, mediaPreparer)
            val events = mutableListOf<ForwardEvent>()
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                manager.events.collect { events.add(it) }
            }

            manager.forwardCombined(
                target = ForwardTarget.DirectMessage(peerUid = 300L, title = "小蓝"),
                title = "meppoi和小红的聊天记录",
                messages = listOf(
                    entity("text-1", "第一句", ts = 1_000L, uid = 100L),
                    entity("photo-msg-1", "[图片]", ts = 2_000L, uid = 100L, hasAttachment = true),
                    entity("photo-msg-2", "[图片]", ts = 3_000L, uid = 200L, hasAttachment = true),
                ),
                newestFirstOrder = emptyList(),
                comment = null,
                selfUid = 100L,
                selfDisplayName = "meppoi",
                peerDisplayName = "小红",
                isGlobalRoom = false,
                imagePlaceholder = "[图片]",
                stickerPlaceholder = "[贴纸]",
                recordPrefix = "[聊天记录]",
            )
            advanceUntilIdle()
            collectJob.cancel()

            assertEquals(1, transport.sentCalls.size)
            val sent = transport.sentCalls.single()
            assertEquals(listOf("media-a", "media-b", "media-c"), sent.mediaIds)
            val decoded = ChatForwardRecordCodec.decode(sent.text)
            assertNotNull(decoded)
            assertEquals(emptyList<Int>(), decoded!!.items[0].bundledMediaIndices)
            assertEquals(listOf(0, 1), decoded.items[1].bundledMediaIndices)
            assertEquals(listOf(2), decoded.items[2].bundledMediaIndices)
            assertTrue(events.single() is ForwardEvent.Completed)
        }

    @Test
    fun `combined forward falls back to text-only record when server rejects bundled attachment`() =
        runTest(StandardTestDispatcher()) {
            val transport = FakeTransport { call, t ->
                launch {
                    if (call.mediaIds.isNotEmpty()) {
                        t.emitErr(call.clientMsgId, "attachment_not_found")
                    } else {
                        t.emitEcho(call)
                    }
                }
                true
            }
            val mediaPreparer = object : ChatForwardMediaPreparer {
                override suspend fun prepareMediaIds(
                    authorUid: Long,
                    messageRef: String,
                    selfUid: Long,
                    indices: List<Int>?,
                ): List<String> = listOf("expired-media-id")
            }
            val manager = createManager(this, transport, mediaPreparer)
            val events = mutableListOf<ForwardEvent>()
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                manager.events.collect { events.add(it) }
            }

            manager.forwardCombined(
                target = ForwardTarget.DirectMessage(peerUid = 300L, title = "小蓝"),
                title = "聊天记录",
                messages = listOf(entity("photo-1", "[图片]", ts = 1_000L, hasAttachment = true)),
                newestFirstOrder = emptyList(),
                comment = null,
                selfUid = 100L,
                selfDisplayName = "Me",
                peerDisplayName = "Peer",
                isGlobalRoom = false,
                imagePlaceholder = "[图片]",
                stickerPlaceholder = "[贴纸]",
                recordPrefix = "[聊天记录]",
            )
            advanceUntilIdle()
            collectJob.cancel()

            assertEquals(2, transport.sentCalls.size)
            assertEquals(listOf("expired-media-id"), transport.sentCalls[0].mediaIds)
            assertEquals(emptyList<String>(), transport.sentCalls[1].mediaIds)
            val fallbackDecoded = ChatForwardRecordCodec.decode(transport.sentCalls[1].text)
            assertEquals(emptyList<Int>(), fallbackDecoded!!.items[0].bundledMediaIndices)
            val done = events.single() as ForwardEvent.Completed
            assertEquals(1, done.sentCount)
            assertEquals(0, done.failedCount)
        }

    @Test
    fun `forward aborts with account_mismatch when WS echo comes from a different account or room`() =
        runTest(StandardTestDispatcher()) {
            val transport = FakeTransport(initialConnectedUid = 100L) { call, t ->
                // Simulate server echoing under stale account 999L -> wrong room
                launch { t.emitEcho(call, senderUid = 999L) }
                true
            }
            val manager = createManager(this, transport)
            val events = mutableListOf<ForwardEvent>()
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                manager.events.collect { events.add(it) }
            }

            manager.forwardOneByOne(
                target = ForwardTarget.DirectMessage(peerUid = 200L, title = "目标"),
                messages = listOf(entity("k1", "测试", ts = 1_000L)),
                newestFirstOrder = emptyList(),
                comment = null,
                selfUid = 100L,
                imageFallbackText = "[图片]",
                stickerFallbackText = "[贴纸]",
            )
            advanceUntilIdle()
            collectJob.cancel()

            val failed = events.single() as ForwardEvent.Failed
            assertEquals(ChatForwardManager.CODE_ACCOUNT_MISMATCH, failed.reasonCode)
        }

    @Test
    fun `forward waits briefly for WS reconnect to match selfUid after account switch`() =
        runTest(StandardTestDispatcher()) {
            val transport = FakeTransport(initialConnectedUid = null) { call, t ->
                launch { t.emitEcho(call) }
                true
            }
            val manager = createManager(this, transport, connectWaitMs = 500L)
            val events = mutableListOf<ForwardEvent>()
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                manager.events.collect { events.add(it) }
            }

            manager.forwardOneByOne(
                target = ForwardTarget.DirectMessage(peerUid = 200L, title = "目标"),
                messages = listOf(entity("k1", "切号后转发", ts = 1_000L)),
                newestFirstOrder = emptyList(),
                comment = null,
                selfUid = 100L,
                imageFallbackText = "[图片]",
                stickerFallbackText = "[贴纸]",
            )
            // Simulate WS finishing hello handshake for new account 100L after 80ms
            launch {
                delay(80L)
                transport.connectedUidState.value = 100L
            }
            advanceUntilIdle()
            collectJob.cancel()

            assertEquals(1, transport.sentCalls.size)
            val done = events.single() as ForwardEvent.Completed
            assertEquals(1, done.sentCount)
            assertEquals(0, done.failedCount)
        }

    @Test
    fun `trailing comment is suppressed when all primary items fail to prepare`() =
        runTest(StandardTestDispatcher()) {
            val transport = FakeTransport { call, t ->
                launch { t.emitEcho(call) }
                true
            }
            val manager = createManager(this, transport)
            val events = mutableListOf<ForwardEvent>()
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                manager.events.collect { events.add(it) }
            }

            // Photo message with empty mediaPreparer -> fails to prepare
            manager.forwardOneByOne(
                target = ForwardTarget.DirectMessage(peerUid = 200L, title = "目标"),
                messages = listOf(entity("img-1", "[图片]", ts = 1_000L, hasAttachment = true)),
                newestFirstOrder = emptyList(),
                comment = "不要单独发这条留言",
                selfUid = 100L,
                imageFallbackText = "[图片]",
                stickerFallbackText = "[贴纸]",
            )
            advanceUntilIdle()
            collectJob.cancel()

            assertTrue(transport.sentCalls.isEmpty())
            val done = events.single() as ForwardEvent.Completed
            assertEquals(0, done.sentCount)
            assertEquals(1, done.failedCount)
        }

    @Test
    fun `forwardRecordItem forwards exact bundled photo slice from detail viewer`() =
        runTest(StandardTestDispatcher()) {
            var capturedIndices: List<Int>? = null
            val transport = FakeTransport { call, t ->
                launch { t.emitEcho(call) }
                true
            }
            val mediaPreparer = object : ChatForwardMediaPreparer {
                override suspend fun prepareMediaIds(
                    authorUid: Long,
                    messageRef: String,
                    selfUid: Long,
                    indices: List<Int>?,
                ): List<String> {
                    capturedIndices = indices
                    return listOf("sliced-media-id")
                }
            }
            val manager = createManager(this, transport, mediaPreparer)
            val events = mutableListOf<ForwardEvent>()
            val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                manager.events.collect { events.add(it) }
            }

            val item = ChatForwardItem(
                uid = 100L,
                displayName = "meppoi",
                ts = 1_000L,
                text = "[图片]",
                bundledMediaIndices = listOf(1, 2),
            )
            manager.forwardRecordItem(
                targets = listOf(ForwardTarget.DirectMessage(peerUid = 300L, title = "小蓝")),
                item = item,
                comment = null,
                selfUid = 100L,
                imageFallbackText = "[图片]",
                stickerFallbackText = "[贴纸]",
                recordPrefix = "[聊天记录]",
                sourceOwnerUid = 100L,
                sourceMessageRef = "combined-cmid-1",
            )
            advanceUntilIdle()
            collectJob.cancel()

            assertEquals(listOf(1, 2), capturedIndices)
            assertEquals(listOf("sliced-media-id"), transport.sentCalls.single().mediaIds)
            assertTrue(events.single() is ForwardEvent.Completed)
        }
}
