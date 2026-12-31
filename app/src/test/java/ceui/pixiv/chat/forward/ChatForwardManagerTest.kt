package ceui.pixiv.chat.forward

import ceui.pixiv.chat.api.ChatFrame
import ceui.pixiv.chat.api.ChatThreadId
import ceui.pixiv.chat.data.ChatMessageEntity
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatForwardManagerTest {
    private class Fake(val scope: TestScope) : ChatForwardTransport {
        override val msgEchoes = MutableSharedFlow<ChatFrame.Msg>(extraBufferCapacity = 16)
        override val errFrames = MutableSharedFlow<ChatFrame.Err>(extraBufferCapacity = 16)
        override val connectedUid = MutableStateFlow<Long?>(11)
        override var currentUid = 11L
        val manager = ChatForwardManager(this, scope, { scope.testScheduler.currentTime }, 500L, 100L)
        val calls = mutableListOf<JsonObject>()
        var handle: (JsonObject) -> Unit = { echo(it) }

        override fun send(actor: Long, frame: String): Boolean {
            assertEquals(11L, actor)
            val obj = JsonParser.parseString(frame).asJsonObject
            assertEquals(actor, obj["actor"].asLong)
            calls.add(obj)
            handle(obj)
            return true
        }

        fun echo(obj: JsonObject, sender: Long = 11) {
            val room = obj["to_uid"]?.let { ChatThreadId.oneOnOneThreadId(11, it.asLong) } ?: "global"
            msgEchoes.tryEmit(
                ChatFrame.Msg(
                    room,
                    sender,
                    null,
                    obj["client_msg_id"].asString,
                    obj["text"]?.asString,
                    null,
                    scope.testScheduler.currentTime,
                    serverId = 55L,
                ),
            )
        }

        fun error(obj: JsonObject, code: String) {
            errFrames.tryEmit(ChatFrame.Err(code, obj["client_msg_id"].asString, null))
        }

        suspend fun result() = manager.events.first()
    }

    private val dm = ForwardTarget.DirectMessage(22L, "A")
    private val other = ForwardTarget.DirectMessage(33L, "B")
    private val global = ForwardTarget.Global("global")

    private fun Fake.start(
        recipients: List<ForwardTarget> = listOf(dm),
        count: Int = 2,
        mode: ForwardMode = ForwardMode.ONE_BY_ONE,
        comment: String? = "注释",
    ) {
        val list = (count downTo 1).map { i ->
            ChatMessageEntity(
                localKey = "source-msg-$i",
                uid = 77L,
                clientMsgId = "source-msg-$i",
                room = "global",
                text = "private text".repeat(100),
                ts = i.toLong(),
                hasAttachment = i == 1,
            )
        }
        manager.forward(recipients, list, list, mode, 11, comment, "Title", "[聊天记录]", emptyMap())
    }

    @Test fun `photo ack precedes second text and note regardless of selection order`() = runTest {
        val f = Fake(this)
        f.handle = {
            launch {
                delay(150)
                f.echo(it)
            }
        }
        f.start()
        advanceTimeBy(140)
        assertEquals(1, f.calls.size)
        assertEquals(3, f.result().sentCount)
        assertEquals(listOf("copy", "copy", "comment"), f.calls.map { it["mode"].asString })
        assertEquals("source-msg-1", f.calls[0]["refs"].asJsonArray[0].asJsonArray[1].asString)
        assertEquals("注释", f.calls[2]["text"].asString)
    }

    @Test fun `combined sends all 100 refs without a raw text fallback`() = runTest {
        val f = Fake(this)
        f.start(count = 100, mode = ForwardMode.COMBINED)
        assertEquals(2, f.result().sentCount)
        val card = f.calls.first()
        assertEquals("merge", card["mode"].asString)
        assertEquals(100, card["refs"].asJsonArray.size())
        assertFalse(card.has("text"))
        assertFalse(card.toString().contains("private text"))
        assertEquals("comment", f.calls.last()["mode"].asString)
    }

    @Test fun `100 maximum length identifiers fit websocket envelope`() {
        val refs = List(100) { ForwardSource(9007199254740991, "a".repeat(64)) }
        val raw = ForwardCommand("merge", refs, title = "名".repeat(36)).encode(11, dm, "a".repeat(40))
        assertTrue(raw.toByteArray().size < 12 * 1024)
    }

    @Test fun `rate limited or missing ack retries with same id`() = runTest {
        val f = Fake(this)
        f.handle = {
            when (f.calls.size) {
                1 -> f.error(it, "rate_limited")
                2 -> Unit
                else -> f.echo(it)
            }
        }
        f.start(count = 1, comment = null)
        assertEquals(1, f.result().sentCount)
        assertEquals(3, f.calls.size)
        assertEquals(1, f.calls.distinct().size)
    }

    @Test fun `closed global cannot stop independent DMs and only pending items retry`() = runTest {
        val f = Fake(this)
        f.handle = { if (it.has("room")) f.error(it, "global_send_disabled") else f.echo(it) }
        f.start(listOf(dm, global, other, other, ForwardTarget.DirectMessage(11, "self")))
        val result = f.result()
        assertEquals(6, result.sentCount)
        assertEquals(mapOf(global to "global_send_disabled"), result.failures)
        assertEquals(7, f.calls.size)
        f.handle = { f.echo(it) }
        f.manager.retry(result)
        assertEquals(3, f.result().sentCount)
        assertEquals(f.calls[3], f.calls[7])
        assertTrue(f.calls.drop(7).all { it.has("room") })
    }

    @Test fun `failed second item suppresses comment until retry and never repeats first item`() = runTest {
        val f = Fake(this)
        f.handle = { if (f.calls.size == 2) f.error(it, "message_unavailable") else f.echo(it) }
        f.start()
        val result = f.result()
        assertEquals(1, result.sentCount)
        assertEquals(2, f.calls.size)
        f.manager.retry(result)
        assertEquals(2, f.result().sentCount)
        assertEquals(f.calls[1], f.calls[2])
        assertEquals("comment", f.calls[3]["mode"].asString)
    }

    @Test fun `rejected album fails record without text fallback or comment`() = runTest {
        val f = Fake(this)
        f.handle = { f.error(it, "attachment_not_found") }
        f.start(mode = ForwardMode.COMBINED)
        val result = f.result()
        assertEquals(0, result.sentCount)
        assertEquals("attachment_not_found", result.failures[dm])
        assertEquals(1, f.calls.size)
    }

    @Test fun `nested item and whole card send original ref and exact index path`() = runTest {
        val f = Fake(this)
        for (path in listOf(emptyList(), listOf(0, 2, 3))) {
            f.manager.forwardFromRecord(listOf(dm), ForwardSource(77, "original-record"), path, 11, null, "[聊天记录]")
            assertEquals(1, f.result().sentCount)
            val wire = f.calls.last()
            assertEquals("original-record", wire["refs"].asJsonArray[0].asJsonArray[1].asString)
            assertEquals(path, wire["path"]?.asJsonArray?.map { it.asInt }.orEmpty())
        }
    }

    @Test fun `wrong account echo blocks rest of batch`() = runTest {
        val f = Fake(this)
        f.handle = { f.echo(it, sender = 999) }
        f.start(listOf(dm, other))
        assertTrue(f.result().failures.values.all { it == "account_mismatch" })
        assertEquals(1, f.calls.size)
    }

    @Test fun `brief reconnect waits for requested account`() = runTest {
        val f = Fake(this)
        f.connectedUid.value = 99
        f.start()
        advanceTimeBy(50)
        assertEquals(0, f.calls.size)
        f.connectedUid.value = 11
        assertEquals(3, f.result().sentCount)
    }

    @Test fun `session change invalidates both queued sends and retries`() = runTest {
        val f = Fake(this)
        f.handle = { f.error(it, "room_forbidden") }
        f.start()
        val failure = f.result()
        f.start()
        f.manager.invalidateSession()
        f.manager.retry(failure)
        advanceTimeBy(1000)
        assertEquals(1, f.calls.size)
    }

    @Test fun `recreated screen receives the outstanding failure once and can only retry it once`() = runTest {
        val f = Fake(this)
        f.handle = { f.error(it, "message_unavailable") }
        f.start(count = 1, comment = null)
        val original = f.result()
        val restored = f.result()
        assertEquals(original, restored)
        f.handle = { f.echo(it) }
        f.manager.retry(restored)
        f.manager.retry(original)
        assertEquals(1, f.result().sentCount)
        advanceTimeBy(1000)
        assertEquals(2, f.calls.size)
        assertEquals(f.calls[0], f.calls[1])
    }

    @Test fun `dismissing a failed batch releases the next result without retry`() = runTest {
        val f = Fake(this)
        f.handle = { f.error(it, "message_unavailable") }
        f.start(count = 1, comment = null)
        val failure = f.result()
        f.manager.dismissFailure(failure)
        f.manager.retry(failure)
        f.handle = { f.echo(it) }
        f.start(listOf(other), count = 1, comment = null)
        assertEquals(listOf(other), f.result().targets)
        assertEquals(2, f.calls.size)
    }

    @Test fun `session change releases the send queue without waiting for old acknowledgement`() = runTest {
        val f = Fake(this)
        f.handle = {}
        f.start()
        advanceTimeBy(10)
        assertEquals(1, f.calls.size)
        f.manager.invalidateSession()
        f.handle = { f.echo(it) }
        f.start(count = 1, comment = null)
        assertEquals(1, f.result().sentCount)
        assertTrue(testScheduler.currentTime < 500)
        assertEquals(2, f.calls.size)
    }

    @Test fun `late forwarding errors cannot interrupt a normal send cooldown`() = runTest {
        val f = Fake(this)
        val completed = mutableListOf<String?>()
        backgroundScope.launch {
            f.manager.composerErrors.collectLatest { err ->
                delay(1000)
                completed += err.clientMsgId
            }
        }
        runCurrent()
        f.errFrames.emit(ChatFrame.Err("rate_limited", "normal-id", null))
        advanceTimeBy(500)
        f.errFrames.emit(ChatFrame.Err("attachment_not_found", "fwd_late-id", null))
        advanceTimeBy(600)
        assertEquals(listOf("normal-id"), completed)
    }

    @Test fun `disconnected transport does not submit a frame`() = runTest {
        val f = Fake(this)
        f.connectedUid.value = null
        f.start()
        assertEquals("ws_disconnected", f.result().failures[dm])
        assertTrue(f.calls.isEmpty())
    }
}
