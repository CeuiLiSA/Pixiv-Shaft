package ceui.pixiv.chat.forward

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import ceui.pixiv.chat.api.ChatFrame
import ceui.pixiv.chat.api.ChatFrameDecoder
import ceui.pixiv.chat.api.ShaftChatGateway
import ceui.pixiv.chat.data.ChatMessageEntity
import ceui.pixiv.chat.ui.ChatImageViewer
import ceui.pixiv.shaftapi.MediaHttpTransport
import ceui.pixiv.shaftapi.MediaUploader
import ceui.pixiv.ui.translate.awaitOkHttpCall
import ceui.pixiv.websocket.IncomingMessage
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import timber.log.Timber

/**
 * Wire seam for [ChatForwardManager]. Production bridges [ShaftChatGateway];
 * unit tests provide an in-memory fake to verify exact chronological dispatch,
 * echo awaiting, rate-limit retries, and comment-last ordering.
 */
internal interface ChatForwardTransport {
    val msgEchoes: Flow<ChatFrame.Msg>
    val errFrames: Flow<ChatFrame.Err>

    fun send(
        toUid: Long?,
        clientMsgId: String,
        text: String,
        illustId: Long? = null,
        stickerId: Long? = null,
        mediaIds: List<String> = emptyList(),
    ): Boolean
}

/** Media resolver seam for forwarding photo-album messages. */
internal fun interface ChatForwardMediaPreparer {
    suspend fun prepareMediaIds(msg: ChatMessageEntity, selfUid: Long): List<String>
}

sealed interface ForwardProgress {
    data object Idle : ForwardProgress

    data class Sending(
        val completed: Int,
        val total: Int,
        val targetTitle: String,
    ) : ForwardProgress
}

sealed interface ForwardEvent {
    data class Completed(
        val sentCount: Int,
        val failedCount: Int,
        val targetTitle: String,
        val targetRoom: String,
        val targetCount: Int = 1,
    ) : ForwardEvent

    data class Failed(
        val reasonCode: String,
        val serverMessage: String?,
        val targetTitle: String,
    ) : ForwardEvent
}

/**
 * Process-scoped sequential message forwarder.
 *
 * Guarantees strict chronological message ordering for both **逐条转发** (one-by-one)
 * and **合并转发** (combined chat-record card), plus optional WeChat-style leave-a-message
 * comment sent strictly last:
 *
 *  1. Messages are sorted oldest -> newest via [ChatForwardOrdering.sortChronologically].
 *  2. Each frame is dispatched **serially** — we await the server's WS broadcast echo
 *     matching `client_msg_id` BEFORE dispatching the next item. This guarantees:
 *     - Async media-binding messages never get overtaken by fast text messages.
 *     - Server timestamps (`Date.now()`) advance monotonically (`M1.ts < M2.ts < ...`),
 *       preventing ties in Room's `ORDER BY ts DESC, server_id DESC`.
 *  3. Respects shaft-api-v2's 5 msgs / 5 s token bucket: first 4 burst immediately
 *     (30 ms spacing), subsequent items pace at 1050 ms, and any transient `rate_limited`
 *     err retries the **same item in-place** after 1200 ms without scrambling order.
 */
@Singleton
class ChatForwardManager internal constructor(
    private val transport: ChatForwardTransport,
    private val mediaPreparer: ChatForwardMediaPreparer,
    private val scope: CoroutineScope,
    private val interSendDelayMs: Long,
    private val rateLimitPaceMs: Long,
    private val rateLimitRetryDelayMs: Long,
    private val ackTimeoutMs: Long,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
) {

    @Inject
    constructor(
        @ApplicationContext appContext: Context,
        gateway: ShaftChatGateway,
    ) : this(
        transport = GatewayForwardTransport(gateway),
        mediaPreparer = DefaultChatForwardMediaPreparer(appContext),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        interSendDelayMs = DEFAULT_INTER_SEND_DELAY_MS,
        rateLimitPaceMs = DEFAULT_RATE_LIMIT_PACE_MS,
        rateLimitRetryDelayMs = DEFAULT_RATE_LIMIT_RETRY_DELAY_MS,
        ackTimeoutMs = DEFAULT_ACK_TIMEOUT_MS,
        clockMs = SystemClock::elapsedRealtime,
    )

    private val mutex = Mutex()
    private val ownedClientMsgIds = ConcurrentHashMap.newKeySet<String>()

    private val _progress = MutableStateFlow<ForwardProgress>(ForwardProgress.Idle)
    val progress: StateFlow<ForwardProgress> = _progress.asStateFlow()

    private val _events = MutableSharedFlow<ForwardEvent>(
        replay = 0,
        extraBufferCapacity = 4,
    )
    val events: SharedFlow<ForwardEvent> = _events.asSharedFlow()

    /**
     * Used by [ceui.pixiv.chat.ui.DemoChatListFragment] so transient `rate_limited`
     * errors on in-flight forward frames (which this manager retries automatically)
     * do not spam duplicate error toasts in the source room.
     */
    fun isOwnedClientMsgId(cmid: String?): Boolean =
        cmid != null && ownedClientMsgIds.contains(cmid)

    fun forwardOneByOne(
        target: ForwardTarget,
        messages: List<ChatMessageEntity>,
        newestFirstOrder: List<ChatMessageEntity>,
        comment: String?,
        selfUid: Long,
        imageFallbackText: String,
        stickerFallbackText: String,
    ) {
        forwardOneByOne(
            targets = listOf(target),
            messages = messages,
            newestFirstOrder = newestFirstOrder,
            comment = comment,
            selfUid = selfUid,
            imageFallbackText = imageFallbackText,
            stickerFallbackText = stickerFallbackText,
        )
    }

    fun forwardOneByOne(
        targets: List<ForwardTarget>,
        messages: List<ChatMessageEntity>,
        newestFirstOrder: List<ChatMessageEntity>,
        comment: String?,
        selfUid: Long,
        imageFallbackText: String,
        stickerFallbackText: String,
    ) {
        val uniqueTargets = targets
            .distinctBy { it.peerUid }
            .take(ChatForwardRecordCodec.MAX_FORWARD_TARGETS)
        if (uniqueTargets.isEmpty()) return
        val ordered = ChatForwardOrdering.sortChronologically(messages, newestFirstOrder)
        if (ordered.isEmpty()) return
        val units = buildList {
            for (msg in ordered) {
                add(ForwardUnit.MessageCopy(msg, imageFallbackText, stickerFallbackText))
            }
            comment?.trim()?.takeIf { it.isNotEmpty() }?.let { note ->
                add(ForwardUnit.PlainText(note.take(MAX_TEXT_LENGTH)))
            }
        }
        enqueueUnits(uniqueTargets, units, selfUid)
    }

    fun forwardCombined(
        target: ForwardTarget,
        title: String,
        messages: List<ChatMessageEntity>,
        newestFirstOrder: List<ChatMessageEntity>,
        comment: String?,
        selfUid: Long,
        selfDisplayName: String?,
        peerDisplayName: String?,
        isGlobalRoom: Boolean,
        imagePlaceholder: String,
        stickerPlaceholder: String,
        recordPrefix: String,
    ) {
        forwardCombined(
            targets = listOf(target),
            title = title,
            messages = messages,
            newestFirstOrder = newestFirstOrder,
            comment = comment,
            selfUid = selfUid,
            selfDisplayName = selfDisplayName,
            peerDisplayName = peerDisplayName,
            isGlobalRoom = isGlobalRoom,
            imagePlaceholder = imagePlaceholder,
            stickerPlaceholder = stickerPlaceholder,
            recordPrefix = recordPrefix,
        )
    }

    fun forwardCombined(
        targets: List<ForwardTarget>,
        title: String,
        messages: List<ChatMessageEntity>,
        newestFirstOrder: List<ChatMessageEntity>,
        comment: String?,
        selfUid: Long,
        selfDisplayName: String?,
        peerDisplayName: String?,
        isGlobalRoom: Boolean,
        imagePlaceholder: String,
        stickerPlaceholder: String,
        recordPrefix: String,
    ) {
        val uniqueTargets = targets
            .distinctBy { it.peerUid }
            .take(ChatForwardRecordCodec.MAX_FORWARD_TARGETS)
        if (uniqueTargets.isEmpty()) return
        val ordered = ChatForwardOrdering.sortChronologically(messages, newestFirstOrder)
        if (ordered.isEmpty()) return
        val record = ChatForwardRecordCodec.buildRecord(
            title = title,
            messages = ordered,
            newestFirstOrder = newestFirstOrder,
            selfUid = selfUid,
            selfDisplayName = selfDisplayName,
            peerDisplayName = peerDisplayName,
            isGlobalRoom = isGlobalRoom,
            imagePlaceholder = imagePlaceholder,
            stickerPlaceholder = stickerPlaceholder,
        )
        forwardRawRecord(
            targets = uniqueTargets,
            record = record,
            comment = comment,
            selfUid = selfUid,
            recordPrefix = recordPrefix,
        )
    }

    /** Forward an already-assembled [ChatForwardRecord] (e.g. from the chat-record detail viewer). */
    fun forwardRawRecord(
        targets: List<ForwardTarget>,
        record: ChatForwardRecord,
        comment: String?,
        selfUid: Long,
        recordPrefix: String,
    ) {
        val uniqueTargets = targets
            .distinctBy { it.peerUid }
            .take(ChatForwardRecordCodec.MAX_FORWARD_TARGETS)
        if (uniqueTargets.isEmpty()) return
        val encoded = ChatForwardRecordCodec.encode(record, prefixLabel = recordPrefix)
        val units = buildList {
            add(ForwardUnit.PlainText(encoded))
            comment?.trim()?.takeIf { it.isNotEmpty() }?.let { note ->
                add(ForwardUnit.PlainText(note.take(MAX_TEXT_LENGTH)))
            }
        }
        enqueueUnits(uniqueTargets, units, selfUid)
    }

    private fun enqueueUnits(
        targets: List<ForwardTarget>,
        units: List<ForwardUnit>,
        selfUid: Long,
    ) {
        scope.launch {
            mutex.withLock {
                executeMultiTargetLocked(targets, units, selfUid)
            }
        }
    }

    private suspend fun executeMultiTargetLocked(
        targets: List<ForwardTarget>,
        units: List<ForwardUnit>,
        selfUid: Long,
    ) {
        val total = targets.size * units.size
        var sentCount = 0
        var failedCount = 0
        var lastSendClockMs = 0L
        var burstSent = 0
        var dispatchedAny = false

        val firstTarget = targets.first()
        val firstRoom = firstTarget.roomId(selfUid)
        _progress.value = ForwardProgress.Sending(completed = 0, total = total, targetTitle = firstTarget.title)
        try {
            // Prepare reusable payloads once (e.g., uploading a peer's photo album only once even when
            // forwarding to multiple chats), then dispatch strictly serially per target.
            val prepared = units.map { unit -> preparePayload(unit, selfUid) }

            for (target in targets) {
                for (payload in prepared) {
                    if (dispatchedAny) {
                        val minGap = if (burstSent >= BURST_HEADROOM) rateLimitPaceMs else interSendDelayMs
                        val elapsed = clockMs() - lastSendClockMs
                        val waitMs = minGap - elapsed
                        if (waitMs > 0L) delay(waitMs)
                    }
                    dispatchedAny = true

                    val outcome = if (payload == null) {
                        SendOutcome.ItemFailed
                    } else {
                        sendPreparedPayload(target, payload)
                    }
                    when (outcome) {
                        SendOutcome.Delivered -> {
                            sentCount++
                            burstSent++
                            lastSendClockMs = clockMs()
                        }
                        is SendOutcome.Fatal -> {
                            Timber.tag(TAG).w("forward aborted: code=%s msg=%s", outcome.code, outcome.message)
                            _events.tryEmit(
                                ForwardEvent.Failed(
                                    reasonCode = outcome.code,
                                    serverMessage = outcome.message,
                                    targetTitle = target.title,
                                ),
                            )
                            return
                        }
                        SendOutcome.ItemFailed -> {
                            failedCount++
                            lastSendClockMs = clockMs()
                        }
                    }
                    _progress.value = ForwardProgress.Sending(
                        completed = sentCount + failedCount,
                        total = total,
                        targetTitle = target.title,
                    )
                }
            }

            _events.tryEmit(
                ForwardEvent.Completed(
                    sentCount = sentCount,
                    failedCount = failedCount,
                    targetTitle = firstTarget.title,
                    targetRoom = firstRoom,
                    targetCount = targets.size,
                ),
            )
        } finally {
            _progress.value = ForwardProgress.Idle
        }
    }

    private suspend fun sendPreparedPayload(
        target: ForwardTarget,
        payload: PreparedPayload,
    ): SendOutcome {
        var attempt = 0
        while (attempt <= MAX_RATE_LIMIT_RETRIES) {
            val cmid = UUID.randomUUID().toString()
            val ack = CompletableDeferred<AckSignal>()
            ownedClientMsgIds.add(cmid)

            val echoJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                transport.msgEchoes.collect { msg ->
                    if (msg.clientMsgId == cmid) ack.complete(AckSignal.Echo(msg.ts))
                }
            }
            val errJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                transport.errFrames.collect { err ->
                    if (err.clientMsgId == cmid) ack.complete(AckSignal.Error(err.code, err.message))
                }
            }

            val signal = try {
                val accepted = transport.send(
                    toUid = target.peerUid,
                    clientMsgId = cmid,
                    text = payload.text,
                    illustId = payload.illustId,
                    stickerId = payload.stickerId,
                    mediaIds = payload.mediaIds,
                )
                if (!accepted) {
                    AckSignal.Error(CODE_DISCONNECTED, null)
                } else {
                    withTimeoutOrNull(ackTimeoutMs) { ack.await() } ?: AckSignal.Timeout
                }
            } finally {
                echoJob.cancel()
                errJob.cancel()
                ownedClientMsgIds.remove(cmid)
            }

            when (signal) {
                is AckSignal.Echo -> return SendOutcome.Delivered
                is AckSignal.Error -> when (signal.code) {
                    "rate_limited" -> {
                        attempt++
                        if (attempt > MAX_RATE_LIMIT_RETRIES) return SendOutcome.ItemFailed
                        Timber.tag(TAG).d("forward rate_limited, retrying item in-place (attempt=%d)", attempt)
                        delay(rateLimitRetryDelayMs)
                    }
                    "global_send_disabled",
                    "self_chat_not_allowed",
                    "room_forbidden",
                    CODE_DISCONNECTED -> return SendOutcome.Fatal(signal.code, signal.message)
                    else -> return SendOutcome.ItemFailed
                }
                AckSignal.Timeout -> return SendOutcome.ItemFailed
            }
        }
        return SendOutcome.ItemFailed
    }

    private suspend fun preparePayload(
        unit: ForwardUnit,
        selfUid: Long,
    ): PreparedPayload? = when (unit) {
        is ForwardUnit.PlainText -> {
            val clean = unit.text.trimEnd('\r', '\n')
            if (clean.isEmpty()) null else PreparedPayload(text = clean.take(MAX_TEXT_LENGTH))
        }
        is ForwardUnit.MessageCopy -> {
            val msg = unit.msg
            when {
                msg.hasAttachment -> {
                    val mediaIds = try {
                        mediaPreparer.prepareMediaIds(msg, selfUid)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "prepareMediaIds failed for cmid=%s", msg.clientMsgId)
                        emptyList()
                    }
                    if (mediaIds.isEmpty()) {
                        null
                    } else {
                        val caption = msg.text?.trim()?.takeIf { it.isNotEmpty() } ?: unit.imageFallbackText
                        PreparedPayload(text = caption.take(MAX_TEXT_LENGTH), mediaIds = mediaIds)
                    }
                }
                msg.stickerId != null && msg.stickerId > 0L -> {
                    val caption = msg.text?.trim()?.takeIf { it.isNotEmpty() } ?: unit.stickerFallbackText
                    PreparedPayload(text = caption.take(MAX_TEXT_LENGTH), stickerId = msg.stickerId)
                }
                else -> {
                    val clean = msg.text?.trimEnd('\r', '\n').orEmpty()
                    if (clean.isEmpty()) {
                        null
                    } else {
                        PreparedPayload(
                            text = clean.take(MAX_TEXT_LENGTH),
                            illustId = msg.illustId,
                        )
                    }
                }
            }
        }
    }

    private sealed interface ForwardUnit {
        data class MessageCopy(
            val msg: ChatMessageEntity,
            val imageFallbackText: String,
            val stickerFallbackText: String,
        ) : ForwardUnit

        data class PlainText(val text: String) : ForwardUnit
    }

    private data class PreparedPayload(
        val text: String,
        val illustId: Long? = null,
        val stickerId: Long? = null,
        val mediaIds: List<String> = emptyList(),
    )

    private sealed interface AckSignal {
        data class Echo(val serverTs: Long) : AckSignal
        data class Error(val code: String, val message: String?) : AckSignal
        data object Timeout : AckSignal
    }

    private sealed interface SendOutcome {
        data object Delivered : SendOutcome
        data object ItemFailed : SendOutcome
        data class Fatal(val code: String, val message: String?) : SendOutcome
    }

    companion object {
        private const val TAG = "Chat-Forward"
        private const val MAX_TEXT_LENGTH = 2048
        private const val BURST_HEADROOM = 4
        private const val MAX_RATE_LIMIT_RETRIES = 4
        private const val DEFAULT_INTER_SEND_DELAY_MS = 30L
        private const val DEFAULT_RATE_LIMIT_PACE_MS = 1_050L
        private const val DEFAULT_RATE_LIMIT_RETRY_DELAY_MS = 1_200L
        private const val DEFAULT_ACK_TIMEOUT_MS = 12_000L
        const val CODE_DISCONNECTED = "ws_disconnected"
    }
}

private class GatewayForwardTransport(
    private val gateway: ShaftChatGateway,
) : ChatForwardTransport {

    override val msgEchoes: Flow<ChatFrame.Msg> =
        gateway.incoming
            .filterIsInstance<IncomingMessage.Text>()
            .map { ChatFrameDecoder.decode(it.text) }
            .filterIsInstance<ChatFrame.Msg>()

    override val errFrames: Flow<ChatFrame.Err> = gateway.errorFrames

    override fun send(
        toUid: Long?,
        clientMsgId: String,
        text: String,
        illustId: Long?,
        stickerId: Long?,
        mediaIds: List<String>,
    ): Boolean = gateway.send(
        toUid = toUid,
        clientMsgId = clientMsgId,
        text = text,
        illustId = illustId,
        replyTo = null,
        stickerId = stickerId,
        mediaIds = mediaIds,
    )
}

/**
 * Prepares `media_ids` for forwarding a photo-album message:
 *  - Own photo message (`msg.uid == selfUid`): reuses existing ready `media_id`s directly
 *    (verified permitted by `lockAndBindPgMediaRows` in pixshaft-api).
 *  - Peer's photo message (`msg.uid != selfUid`): downloads original images to a temp dir
 *    and re-uploads under `selfUid` so target recipients pass ACL checks, always cleaning
 *    temp files in `finally`.
 */
private class DefaultChatForwardMediaPreparer(
    private val appContext: Context,
) : ChatForwardMediaPreparer {

    override suspend fun prepareMediaIds(msg: ChatMessageEntity, selfUid: Long): List<String> {
        val ref = msg.clientMsgId?.takeIf { it.isNotBlank() } ?: return emptyList()
        val attachments = ChatImageViewer.images(msg.uid, ref).take(9)
        if (attachments.isEmpty()) return emptyList()

        // Fast path: sender already owns these ready media rows.
        if (msg.uid == selfUid) {
            return attachments.map { it.mediaId }
        }

        // Cross-owner forward: download originals and re-upload under selfUid so
        // the target room's recipients can fetch `/v1/media/chat/{selfUid}/{newCmid}`.
        val tempFiles = ArrayList<File>(attachments.size)
        val tempDir = File(appContext.cacheDir, "chat_forward_tmp").apply { mkdirs() }
        return try {
            val uploadedIds = ArrayList<String>(attachments.size)
            for (photo in attachments) {
                val ext = extensionForMime(photo.contentType)
                val tempFile = File.createTempFile("fwd_", ".$ext", tempDir)
                tempFiles.add(tempFile)
                downloadToFile(photo.url, tempFile)
                val mediaObj = MediaUploader.upload(
                    resolver = appContext.contentResolver,
                    uri = Uri.fromFile(tempFile),
                    resume = null,
                    onResume = {},
                    onProgress = {},
                    ownerUid = selfUid,
                )
                uploadedIds.add(mediaObj.id)
            }
            uploadedIds
        } finally {
            tempFiles.forEach { file ->
                if (!file.delete()) file.deleteOnExit()
            }
        }
    }

    private suspend fun downloadToFile(url: String, target: File) = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).get().build()
        awaitOkHttpCall(MediaHttpTransport.storageClient.newCall(request)) { response ->
            if (!response.isSuccessful) {
                throw IOException("Forward media download failed: HTTP ${response.code}")
            }
            val body = response.body ?: throw IOException("Empty media body")
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }
    }

    private fun extensionForMime(contentType: String): String = when (contentType.lowercase()) {
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "jpg"
    }
}
