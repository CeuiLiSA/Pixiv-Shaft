package ceui.pixiv.chat.forward

import android.os.SystemClock
import ceui.pixiv.chat.api.ChatFrame
import ceui.pixiv.chat.api.ShaftChatGateway
import ceui.pixiv.chat.data.ChatMessageEntity
import ceui.pixiv.chat.data.SendState
import ceui.pixiv.session.SessionManager
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val FORWARD_ID_PREFIX = "fwd_"

internal interface ChatForwardTransport {
    val msgEchoes: Flow<ChatFrame.Msg>
    val errFrames: Flow<ChatFrame.Err>
    val connectedUid: StateFlow<Long?>
    val currentUid: Long
    fun send(actor: Long, frame: String): Boolean
}

sealed interface ForwardProgress {
    data object Idle : ForwardProgress
    data class Sending(val completed: Int, val total: Int, val targetTitle: String) : ForwardProgress
}

internal data class ForwardSource(val author: Long, val cmid: String?, val serverId: Long? = null) {
    fun json() = JsonArray().apply {
        add(author)
        if (!cmid.isNullOrBlank()) add(cmid) else add(serverId)
    }
}

/** Send only source identifiers. Never put pasted transcript text or media IDs in a card request. */
internal data class ForwardCommand(
    val mode: String,
    val sources: List<ForwardSource> = emptyList(),
    val path: List<Int> = emptyList(),
    val title: String? = null,
    val names: Map<Long, String> = emptyMap(),
    val prefix: String? = null,
    val comment: String? = null,
) {
    fun encode(actor: Long, target: ForwardTarget, id: String): String = JsonObject().apply {
        addProperty("kind", "forward")
        addProperty("mode", mode)
        addProperty("actor", actor)
        addProperty("client_msg_id", id)
        if (target.peerUid == null) addProperty("room", "global") else addProperty("to_uid", target.peerUid)
        if (sources.isNotEmpty()) add("refs", JsonArray().apply { sources.forEach { add(it.json()) } })
        if (path.isNotEmpty()) add("path", JsonArray().apply { path.forEach { add(it) } })
        if (names.isNotEmpty()) {
            add(
                "names",
                JsonObject().apply {
                    names.forEach { (uid, name) -> addProperty(uid.toString(), name.take(64)) }
                }
            )
        }
        title?.let { addProperty("title", it) }
        prefix?.let { addProperty("prefix", it) }
        comment?.let { addProperty("text", it) }
    }.toString()
}

internal data class ForwardDelivery(
    val target: ForwardTarget,
    val commands: List<ForwardCommand>,
    val ids: List<String> = commands.map { FORWARD_ID_PREFIX + UUID.randomUUID() },
    val next: Int = 0,
)

internal class ForwardResult(
    val actor: Long,
    val generation: Long,
    val sentCount: Int,
    val targets: List<ForwardTarget>,
    val failures: Map<ForwardTarget, String>,
    val pending: List<ForwardDelivery>,
)

/** One ordered stream per recipient. A retry resumes at its first unacknowledged command. */
@Singleton
class ChatForwardManager internal constructor(
    private val transport: ChatForwardTransport,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
    private val ackTimeoutMs: Long = 12_000L,
    private val connectWaitMs: Long = 3_000L,
) {
    @Inject
    constructor(gateway: ShaftChatGateway) : this(
        GatewayForwardTransport(gateway),
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
    ) {
        scope.launch {
            var previous = transport.currentUid
            gateway.accountUids.collect { uid ->
                if (uid != previous) {
                    previous = uid
                    invalidateSession()
                }
            }
        }
    }

    private val generation = MutableStateFlow(0L)
    private val mutex = Mutex()
    private val _progress = MutableStateFlow<ForwardProgress>(ForwardProgress.Idle)
    val progress: StateFlow<ForwardProgress> = _progress.asStateFlow()
    private val results = Channel<ForwardResult>(Channel.BUFFERED)
    private val presenter = Mutex()
    private val awaitingDecision = MutableStateFlow<ForwardResult?>(null)

    // Only one visible screen presents results. Retain an unresolved failure
    // across lifecycle stops without replaying successful sends or blocking dispatch.
    internal val events = flow {
        presenter.withLock {
            awaitingDecision.value?.let { if (valid(it.actor, it.generation)) emit(it) }
            results.receiveAsFlow().collect { result ->
                if (!valid(result.actor, result.generation)) return@collect
                if (result.pending.isNotEmpty()) awaitingDecision.value = result
                emit(result)
            }
        }
    }

    internal fun invalidateSession() {
        generation.update { it + 1 }
        awaitingDecision.value = null
        _progress.value = ForwardProgress.Idle
        while (results.tryReceive().isSuccess) { /* discard stale feedback */ }
    }

    private fun valid(actor: Long, epoch: Long) =
        actor > 0 && actor == transport.currentUid && epoch == generation.value

    // Filter before the composer's collectLatest so a delayed forwarding
    // error cannot cancel the regular send button's active cooldown.
    internal val composerErrors = transport.errFrames.filterNot {
        it.clientMsgId?.startsWith(FORWARD_ID_PREFIX) == true
    }

    fun forward(
        targets: List<ForwardTarget>,
        messages: List<ChatMessageEntity>,
        newestFirst: List<ChatMessageEntity>,
        mode: ForwardMode,
        selfUid: Long,
        comment: String?,
        title: String,
        prefix: String,
        names: Map<Long, String>,
    ) {
        val limit = if (mode == ForwardMode.COMBINED) {
            ChatForwardRecordCodec.MAX_MULTI_SELECT_COUNT
        } else {
            ChatForwardRecordCodec.MAX_ONE_BY_ONE_FORWARD_COUNT
        }
        require(messages.size in 1..limit && messages.all { it.state == SendState.Delivered })
        val refs = ChatForwardOrdering.sortChronologically(messages, newestFirst).map {
            ForwardSource(it.uid, it.clientMsgId, it.serverId)
        }
        val primary = when (mode) {
            ForwardMode.COMBINED -> listOf(ForwardCommand("merge", refs, title = title, names = names, prefix = prefix))
            ForwardMode.ONE_BY_ONE -> refs.map { ForwardCommand("copy", listOf(it), prefix = prefix) }
        }
        submit(targets, selfUid, primary, comment)
    }

    internal fun forwardFromRecord(
        targets: List<ForwardTarget>,
        source: ForwardSource,
        path: List<Int>,
        selfUid: Long,
        comment: String?,
        prefix: String,
    ) {
        submit(targets, selfUid, listOf(ForwardCommand("copy", listOf(source), path, prefix = prefix)), comment)
    }

    private fun submit(
        targets: List<ForwardTarget>,
        actor: Long,
        primary: List<ForwardCommand>,
        comment: String?,
    ) {
        val recipients = targets.distinctBy { it.peerUid }.filter { it.peerUid != actor }
        if (recipients.isEmpty() || recipients.size > ChatForwardRecordCodec.MAX_FORWARD_TARGETS) return
        val commands = buildList {
            addAll(primary)
            comment?.trim()?.takeIf { it.isNotEmpty() }?.let { add(ForwardCommand("comment", comment = it)) }
        }
        enqueue(actor, generation.value, recipients.map { ForwardDelivery(it, commands) })
    }

    internal fun dismissFailure(result: ForwardResult): Boolean = awaitingDecision.compareAndSet(result, null)

    internal suspend fun awaitDecision(result: ForwardResult) {
        awaitingDecision.first { it !== result }
    }

    internal fun retry(result: ForwardResult) {
        if (dismissFailure(result)) enqueue(result.actor, result.generation, result.pending)
    }

    private fun enqueue(actor: Long, epoch: Long, deliveries: List<ForwardDelivery>) {
        scope.launch {
            mutex.withLock {
                if (!valid(actor, epoch)) return@withLock
                val batch = coroutineContext.job
                val sessionWatch = launch(start = CoroutineStart.UNDISPATCHED) {
                    generation.first { it != epoch }
                    batch.cancel()
                }
                try {
                    dispatch(actor, epoch, deliveries)
                } finally {
                    sessionWatch.cancel()
                    _progress.value = ForwardProgress.Idle
                }
            }
        }
    }

    private suspend fun dispatch(actor: Long, epoch: Long, deliveries: List<ForwardDelivery>) {
        val total = deliveries.sumOf { it.commands.size - it.next }
        val failures = linkedMapOf<ForwardTarget, String>()
        val pending = mutableListOf<ForwardDelivery>()
        var sent = 0
        var completed = 0
        var abort: String? = null
        var last = 0L
        for (delivery in deliveries) {
            for (index in delivery.next until delivery.commands.size) {
                if (!valid(actor, epoch)) return
                _progress.value = ForwardProgress.Sending(completed, total, delivery.target.title)
                if (completed > 0 && abort == null) {
                    val gap = if (completed >= 4) 1_050L else 30L
                    delay((gap - (clockMs() - last)).coerceAtLeast(0))
                }
                val failure = abort ?: send(actor, epoch, delivery, index)
                if (!valid(actor, epoch)) return
                last = clockMs()
                if (failure != null) {
                    failures[delivery.target] = failure
                    pending += delivery.copy(next = index)
                    completed += delivery.commands.size - index
                    if (failure == CODE_ACCOUNT_MISMATCH || failure == CODE_DISCONNECTED) abort = failure
                    // The remaining messages, including the comment, stay in chronological order for retry.
                    break
                }
                sent++
                completed++
            }
        }
        results.send(ForwardResult(actor, epoch, sent, deliveries.map { it.target }, failures, pending))
    }

    private suspend fun send(actor: Long, epoch: Long, delivery: ForwardDelivery, index: Int): String? {
        val id = delivery.ids[index]
        val wire = delivery.commands[index].encode(actor, delivery.target, id)
        val room = delivery.target.roomId(actor)
        var limited = 0
        var timedOut = false
        while (true) {
            if (transport.connectedUid.value != actor) {
                val match = withTimeoutOrNull(connectWaitMs) { transport.connectedUid.first { it == actor } }
                if (match == null) {
                    return if (transport.connectedUid.value == null) CODE_DISCONNECTED else CODE_ACCOUNT_MISMATCH
                }
            }
            if (!valid(actor, epoch)) return CODE_ACCOUNT_MISMATCH
            val error = attempt(actor, room, id, wire)
            when {
                error == "rate_limited" && limited++ < 4 -> delay(1_200)
                error == "ack_timeout" && !timedOut -> timedOut = true
                else -> return error
            }
        }
    }

    private suspend fun attempt(actor: Long, room: String, id: String, wire: String): String? = coroutineScope {
        val ack = CompletableDeferred<String>()
        val echo = launch(start = CoroutineStart.UNDISPATCHED) {
            val msg = transport.msgEchoes.first { it.clientMsgId == id }
            ack.complete(if (msg.uid == actor && msg.room == room && msg.serverId != null) "" else CODE_ACCOUNT_MISMATCH)
        }
        val err = launch(start = CoroutineStart.UNDISPATCHED) {
            ack.complete(transport.errFrames.first { it.clientMsgId == id }.code)
        }
        try {
            if (!transport.send(actor, wire)) return@coroutineScope CODE_DISCONNECTED
            val code = withTimeoutOrNull(ackTimeoutMs) { ack.await() } ?: "ack_timeout"
            code.ifEmpty { null }
        } finally {
            echo.cancel()
            err.cancel()
        }
    }

    companion object {
        const val CODE_DISCONNECTED = "ws_disconnected"
        const val CODE_ACCOUNT_MISMATCH = "account_mismatch"
    }
}

private class GatewayForwardTransport(private val gateway: ShaftChatGateway) : ChatForwardTransport {
    override val msgEchoes = gateway.msgFrames
    override val errFrames = gateway.errorFrames
    override val connectedUid = gateway.connectedUid
    override val currentUid: Long get() = SessionManager.loggedInUid
    override fun send(actor: Long, frame: String) = gateway.sendForward(actor, frame)
}
