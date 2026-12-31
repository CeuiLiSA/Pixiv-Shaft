package ceui.pixiv.chat.forward

import ceui.pixiv.chat.api.ChatFrame
import ceui.pixiv.chat.api.ChatFrameDecoder
import ceui.pixiv.chat.api.toChatMessageEntity
import ceui.pixiv.chat.data.ChatMessageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatForwardOrderingAndCodecTest {

    private fun legacyWire(record: ChatForwardRecord): String =
        "[聊天记录] ${record.title}\n\u2063SHAFT_FWD1:${ChatForwardRecordCodec.toJson(record)}"

    private fun msg(
        key: String,
        uid: Long = 10L,
        name: String? = "User$uid",
        text: String? = "msg-$key",
        ts: Long,
        serverId: Long? = null,
        stickerId: Long? = null,
        illustId: Long? = null,
        hasAttachment: Boolean = false,
        replyToUid: Long? = null,
        replyToCmid: String? = null,
        replyToName: String? = null,
        replyToText: String? = null,
    ) = ChatMessageEntity(
        localKey = key,
        serverId = serverId,
        clientMsgId = key,
        uid = uid,
        room = "global",
        displayName = name,
        text = text,
        illustId = illustId,
        stickerId = stickerId,
        hasAttachment = hasAttachment,
        ts = ts,
        replyToUid = replyToUid,
        replyToCmid = replyToCmid,
        replyToDisplayName = replyToName,
        replyToText = replyToText,
    )

    @Test
    fun `sortChronologically always outputs oldest to newest regardless of selection click order`() {
        val m1 = msg("k1", ts = 1_000L, serverId = 1L)
        val m2 = msg("k2", ts = 2_000L, serverId = 2L)
        val m3 = msg("k3", ts = 3_000L, serverId = 3L)
        val m4 = msg("k4", ts = 4_000L, serverId = 4L)

        // Newest-first as emitted by ChatMessageDao
        val newestFirst = listOf(m4, m3, m2, m1)
        // User tapped m3 -> m1 -> m4 -> m2
        val clicked = listOf(m3, m1, m4, m2)

        val sorted = ChatForwardOrdering.sortChronologically(clicked, newestFirst)
        assertEquals(listOf("k1", "k2", "k3", "k4"), sorted.map { it.localKey })
    }

    @Test
    fun `sortChronologically breaks identical timestamp ties by serverId then visual order`() {
        // Same timestamp, distinct serverIds
        val a = msg("cmid-b", ts = 5_000L, serverId = 10L)
        val b = msg("cmid-a", ts = 5_000L, serverId = 11L)
        assertEquals(
            listOf("cmid-b", "cmid-a"),
            ChatForwardOrdering.sortChronologically(listOf(b, a)).map { it.localKey },
        )

        // Same timestamp, no serverIds (e.g. fresh WS echoes) — visual order in newest-first list wins:
        // index 2 (oldest visually) -> index 1 -> index 0 (newest visually)
        val oldest = msg("z-oldest", ts = 9_000L, serverId = null)
        val middle = msg("a-middle", ts = 9_000L, serverId = null)
        val newest = msg("m-newest", ts = 9_000L, serverId = null)
        val newestFirst = listOf(newest, middle, oldest)

        val sorted = ChatForwardOrdering.sortChronologically(listOf(newest, oldest, middle), newestFirst)
        assertEquals(listOf("z-oldest", "a-middle", "m-newest"), sorted.map { it.localKey })
    }

    @Test
    fun `selectRange covers both upward and downward inclusive bounds`() {
        val list = listOf(
            msg("m5", ts = 5000),
            msg("m4", ts = 4000),
            msg("m3", ts = 3000),
            msg("m2", ts = 2000),
            msg("m1", ts = 1000),
        )
        assertEquals(
            setOf("m4", "m3", "m2"),
            ChatForwardOrdering.selectRange(list, anchorKey = "m2", targetKey = "m4"),
        )
        assertEquals(
            setOf("m4", "m3", "m2"),
            ChatForwardOrdering.selectRange(list, anchorKey = "m4", targetKey = "m2"),
        )
    }

    @Test
    fun `codec round-trips rich messages in exact chronological order including nested records`() {
        val innerRecord = ChatForwardRecordCodec.buildRecord(
            title = "内层聊天记录",
            messages = listOf(
                msg("in2", uid = 2L, name = "Bob", text = "第二句", ts = 2000L),
                msg("in1", uid = 1L, name = "Alice", text = "第一句", ts = 1000L),
            ),
            selfUid = 1L,
            selfDisplayName = "Alice",
            peerDisplayName = "Bob",
            isGlobalRoom = false,
            imagePlaceholder = "[图片]",
            stickerPlaceholder = "[贴纸]",
        )
        val innerEncoded = legacyWire(innerRecord)

        val outerMessages = listOf(
            msg("m4", uid = 2L, name = "Bob", text = innerEncoded, ts = 1_700_000_040_000L),
            msg(
                "m2",
                uid = 2L,
                name = "Bob",
                text = "[图片]",
                ts = 1_700_000_020_000L,
                hasAttachment = true,
            ),
            msg(
                "m1",
                uid = 1L,
                name = "Alice",
                text = "你好呀",
                ts = 1_700_000_010_000L,
                illustId = 123456L,
            ),
            msg(
                "m3",
                uid = 1L,
                name = "Alice",
                text = "[贴纸]",
                ts = 1_700_000_030_000L,
                stickerId = 42L,
                replyToUid = 2L,
                replyToCmid = "m2",
                replyToName = "Bob",
                replyToText = "[图片]",
            ),
        )

        val record = ChatForwardRecordCodec.buildRecord(
            title = "Alice和Bob的聊天记录",
            messages = outerMessages,
            selfUid = 1L,
            selfDisplayName = "Alice",
            peerDisplayName = "Bob",
            isGlobalRoom = false,
            imagePlaceholder = "[图片]",
            stickerPlaceholder = "[贴纸]",
        )
        val wire = legacyWire(record)
        assertTrue(ChatForwardRecordCodec.isForwardRecord(wire))
        assertTrue(wire.length <= 2048)

        val decoded = ChatForwardRecordCodec.decode(wire)
        assertNotNull(decoded)
        decoded!!
        assertEquals("Alice和Bob的聊天记录", decoded.title)
        assertEquals(4, decoded.totalCount)
        assertEquals(0, decoded.omittedCount)
        assertEquals(4, decoded.items.size)

        // Exact chronological order verified
        assertEquals(listOf("你好呀", "[图片]", "[贴纸]", "内层聊天记录"), decoded.items.map { it.text })
        assertEquals(123456L, decoded.items[0].illustId)
        assertEquals(ChatForwardAttachmentRef(2L, "m2"), decoded.items[1].attachmentRef)
        assertEquals(42L, decoded.items[2].stickerId)
        assertEquals(ChatForwardQuote("Bob", "[图片]"), decoded.items[2].quote)

        val nested = decoded.items[3].nestedRecord
        assertNotNull(nested)
        assertEquals("内层聊天记录", nested!!.title)
        assertEquals(listOf("第一句", "第二句"), nested.items.map { it.text })
    }

    @Test
    fun `large snapshots round trip without shortening any message`() {
        val hugeMessages = (1..60).map { i ->
            msg(
                key = "huge-$i",
                uid = (i % 4 + 1).toLong(),
                name = "画师_${i % 4 + 1}",
                text = "这是第 $i 条超长消息内容，包含中文和表情😀🎨，用于验证合并转发在极端场景下仍然严格满足协议上限！".repeat(3),
                ts = 1_700_000_000_000L + i * 1_000L,
            )
        }
        val record = ChatForwardRecordCodec.buildRecord(
            title = "公屏闲聊的聊天记录",
            messages = hugeMessages.reversed(),
            selfUid = 1L,
            selfDisplayName = "画师_1",
            peerDisplayName = null,
            isGlobalRoom = true,
            imagePlaceholder = "[图片]",
            stickerPlaceholder = "[贴纸]",
        )
        val snapshot = ChatForwardRecordCodec.toJson(record)
        assertEquals(record, ChatForwardRecordCodec.fromJson(snapshot))
        assertTrue(legacyWire(record).length > 2048)
    }

    @Test
    fun `WS preview is separate from the old client summary and survives navigation`() {
        val raw = """{"kind":"msg","uid":2,"room":"global","ts":5,"text":"[聊天记录] Test","client_msg_id":"test-msg",
            "id":12,"forward_record":{"rid":12,"v":1,"t":"Test","n":100,"s":[[3,"A"]],"m":[{"u":0,"x":"Hi"}]}}"""
        val row = (ChatFrameDecoder.decode(raw) as ChatFrame.Msg).toChatMessageEntity()!!
        assertEquals("[聊天记录] Test", row.text)
        val card = ChatForwardRecordCodec.card(row)!!
        assertEquals(12L, card.recordId)
        assertEquals(100, card.totalCount)
        assertEquals(card, ChatForwardRecordCodec.fromJson(ChatForwardRecordCodec.toJson(card)))
    }

    @Test
    fun `nested snapshot preserves text quotes and albums`() {
        val inner = ChatForwardRecord(
            "inner",
            1,
            items = listOf(
                ChatForwardItem(
                    1,
                    "author",
                    2,
                    "好".repeat(2048),
                    quote = ChatForwardQuote("peer", "a".repeat(200)),
                    attachmentRef = ChatForwardAttachmentRef(1, "album-test")
                ),
            )
        )
        val outer = ChatForwardRecord("outer", 1, items = listOf(ChatForwardItem(2, "peer", 3, "inner", nestedRecord = inner)))
        assertEquals(outer, ChatForwardRecordCodec.fromJson(ChatForwardRecordCodec.toJson(outer)))
    }

    @Test
    fun `displaySummary strips payload even after 100-char server preview truncation`() {
        val record = ChatForwardRecordCodec.buildRecord(
            title = "公屏闲聊的聊天记录",
            messages = listOf(msg("k1", text = "hello", ts = 1000L)),
            selfUid = 1L,
            selfDisplayName = "Me",
            peerDisplayName = null,
            isGlobalRoom = true,
            imagePlaceholder = "[图片]",
            stickerPlaceholder = "[贴纸]",
        )
        val wire = legacyWire(record)
        val serverTruncated = wire.take(100)
        assertEquals("[聊天记录] 公屏闲聊的聊天记录", ChatForwardRecordCodec.displaySummary(wire))
        assertEquals("[聊天记录] 公屏闲聊的聊天记录", ChatForwardRecordCodec.displaySummary(serverTruncated))
    }

    @Test
    fun `plain text with fake marker string does not decode as forward record`() {
        assertFalse(ChatForwardRecordCodec.isForwardRecord("普通消息 SHAFT_FWD1:{}"))
        assertNull(ChatForwardRecordCodec.decode("普通消息 SHAFT_FWD1:{}"))
        assertNull(ChatForwardRecordCodec.decode("header${ChatForwardRecordCodec.PAYLOAD_MARKER}not-json"))
    }

    @Test
    fun `buildCombinedTitle never leaks relative pronoun and falls back to anonymous uid`() {
        val globalTitle = ChatForwardRecordCodec.buildCombinedTitle(
            isGlobalRoom = true,
            selfUid = 42L,
            selfDisplayName = null,
            peerUid = null,
            peerDisplayName = null,
            globalTitle = "公屏闲聊的聊天记录",
            dmTitleBuilder = { a, b -> "${a}和${b}的聊天记录" },
        )
        assertEquals("公屏闲聊的聊天记录", globalTitle)

        val dmWithMissingNames = ChatForwardRecordCodec.buildCombinedTitle(
            isGlobalRoom = false,
            selfUid = 42L,
            selfDisplayName = "  ",
            peerUid = 99L,
            peerDisplayName = null,
            globalTitle = "公屏闲聊的聊天记录",
            dmTitleBuilder = { a, b -> "${a}和${b}的聊天记录" },
        )
        assertEquals("匿名_42和匿名_99的聊天记录", dmWithMissingNames)
        assertFalse(dmWithMissingNames.contains("我"))

        val dmWithNames = ChatForwardRecordCodec.buildCombinedTitle(
            isGlobalRoom = false,
            selfUid = 42L,
            selfDisplayName = "Alice",
            peerUid = 99L,
            peerDisplayName = "Bob",
            globalTitle = "公屏闲聊的聊天记录",
            dmTitleBuilder = { a, b -> "${a}和${b}的聊天记录" },
        )
        assertEquals("Alice和Bob的聊天记录", dmWithNames)
    }

    @Test
    fun `snapshots preserve original authors media refs sticker illust and nested record`() {
        val nested = ChatForwardRecord(
            title = "子记录",
            totalCount = 1,
            items = listOf(ChatForwardItem(uid = 5L, displayName = "Eve", ts = 1_000L, text = "inside")),
        )
        val photoItem = ChatForwardItem(
            uid = 2L,
            displayName = "Bob",
            ts = 2_000L,
            text = "[图片]",
            attachmentRef = ChatForwardAttachmentRef(authorUid = 2L, messageRef = "cmid-photo-1"),
        )
        val richItem = ChatForwardItem(
            uid = 3L,
            displayName = "Carol",
            ts = 3_000L,
            text = "看这张",
            illustId = 8888L,
            stickerId = 77L,
        )
        val nestedItem = ChatForwardItem(
            uid = 4L,
            displayName = "Dave",
            ts = 4_000L,
            text = "子记录",
            nestedRecord = nested,
        )
        val record = ChatForwardRecord("原记录", 3, items = listOf(photoItem, richItem, nestedItem))
        assertEquals(record, ChatForwardRecordCodec.fromJson(ChatForwardRecordCodec.toJson(record)))
    }

    @Test
    fun `buildRecord resolves real DM names instead of server anonymous placeholders while preserving global anonymity`() {
        val dmMessages = listOf(
            msg(
                key = "dm1",
                uid = 31660292L,
                name = "匿名_31660292",
                text = "第一条",
                ts = 1_000L,
            ),
            msg(
                key = "dm2",
                uid = 14959921L,
                name = "匿名_14959921",
                text = "第二条",
                ts = 2_000L,
                replyToUid = 31660292L,
                replyToCmid = "dm1",
                replyToName = "匿名_31660292",
                replyToText = "第一条",
            ),
        )
        val dmRecord = ChatForwardRecordCodec.buildRecord(
            title = "meppoi和1092659663的聊天记录",
            messages = dmMessages,
            selfUid = 31660292L,
            selfDisplayName = "meppoi",
            peerDisplayName = "1092659663",
            isGlobalRoom = false,
            imagePlaceholder = "[图片]",
            stickerPlaceholder = "[贴纸]",
        )
        assertEquals(listOf("meppoi", "1092659663"), dmRecord.items.map { it.displayName })
        assertEquals("meppoi", dmRecord.items[1].quote?.displayName)

        // Global room must preserve server anonymous names so public anonymity is not leaked
        val globalRecord = ChatForwardRecordCodec.buildRecord(
            title = "公屏闲聊的聊天记录",
            messages = dmMessages,
            selfUid = 31660292L,
            selfDisplayName = "meppoi",
            peerDisplayName = "1092659663",
            isGlobalRoom = true,
            imagePlaceholder = "[图片]",
            stickerPlaceholder = "[贴纸]",
        )
        assertEquals(listOf("匿名_31660292", "匿名_14959921"), globalRecord.items.map { it.displayName })
    }

    @Test
    fun `codec round-trips bundledMediaIndices for cross-DM combined photo records`() {
        val record = ChatForwardRecord(
            title = "图片记录",
            totalCount = 2,
            items = listOf(
                ChatForwardItem(uid = 1L, displayName = "Alice", ts = 1_000L, text = "文字"),
                ChatForwardItem(
                    uid = 2L,
                    displayName = "Bob",
                    ts = 2_000L,
                    text = "[图片]",
                    bundledMediaIndices = listOf(0, 1),
                ),
            ),
        )
        val wire = legacyWire(record)
        val decoded = ChatForwardRecordCodec.decode(wire)
        assertNotNull(decoded)
        assertEquals(listOf(0, 1), decoded!!.items[1].bundledMediaIndices)
        assertTrue(decoded.items[1].hasPhotoAttachment)
        assertEquals(
            listOf("Alice: 文字", "Bob: [图片]"),
            decoded.previewLines(4, "[图片]", "[贴纸]", "[聊天记录]"),
        )
    }
}
