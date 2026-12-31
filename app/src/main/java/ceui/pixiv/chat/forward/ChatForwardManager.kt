package ceui.pixiv.chat.forward

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import ceui.pixiv.chat.api.ChatFrame
import ceui.pixiv.chat.api.ShaftChatGateway
import ceui.pixiv.chat.data.ChatMessageEntity
import ceui.pixiv.chat.ui.ChatImageViewer
import ceui.pixiv.shaftapi.MediaHttpTransport
import ceui.pixiv.shaftapi.MediaUploader
import ceui.pixiv.ui.translate.awaitOkHttpCall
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
import kotlinx.coroutines.flow.first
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
 * echo awaiting, account-identity matching, rate-limit retries, and comment-last ordering.
 */
internal interface ChatForwardTransport {
    val msgEchoes: Flow<ChatFrame.Msg>
    val errFrames: Flow<ChatFrame.Err>
    val connectedUid: StateFlow<Long?>

    fun send(
        toUid: Long?,
        clientMsgId: String,
        text: String,
        illustId: Long? = null,
        stickerId: Long? = null,
        mediaIds: List<String> = emptyList(),
    ): Boolean
}

/** Media resolver seam for forwarding photo-album messages and bundled combined records. */
internal interface ChatForwardMediaPreparer {
    suspend fun prepareMediaIds(
        authorUid: Long,
        messageRef: String,
        selfUid: Long,
        indices: List<Int>? = null,
    ): List<String>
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
    private val connectWaitMs: Long = DEFAULT_CONNECT_WAIT_MS,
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
        connectWaitMs = DEFAULT_CONNECT_WAIT_MS,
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
        recordPrefix: String = "[聊天记录]",
    ) {
        if (selfUid <= 0L) return
        val uniqueTargets = sanitizeTargets(targets, selfUid)
        if (uniqueTargets.isEmpty()) return
        val ordered = ChatForwardOrdering.sortChronologically(messages, newestFirstOrder)
        if (ordered.isEmpty()) return
        val primaryUnits = ordered.map { msg ->
            ForwardUnit.MessageCopy(msg, imageFallbackText, stickerFallbackText, recordPrefix)
        }
        val commentUnit = comment?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { ForwardUnit.PlainText(it.take(MAX_TEXT_LENGTH)) }
        enqueueUnits(uniqueTargets, primaryUnits, commentUnit, selfUid)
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
        if (selfUid <= 0L) return
        val uniqueTargets = sanitizeTargets(targets, selfUid)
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
        sourceOwnerUid: Long? = null,
        sourceMessageRef: String? = null,
    ) {
        if (selfUid <= 0L) return
        val uniqueTargets = sanitizeTargets(targets, selfUid)
        if (uniqueTargets.isEmpty()) return
        val primaryUnits = listOf(
            ForwardUnit.CombinedRecord(
                record = record,
                recordPrefix = recordPrefix,
                sourceOwnerUid = sourceOwnerUid,
                sourceMessageRef = sourceMessageRef,
            ),
        )
        val commentUnit = comment?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { ForwardUnit.PlainText(it.take(MAX_TEXT_LENGTH)) }
        enqueueUnits(uniqueTargets, primaryUnits, commentUnit, selfUid)
    }

    /** Forward a single item directly out of the chat-record detail viewer (preserving bundled photo slices). */
    fun forwardRecordItem(
        targets: List<ForwardTarget>,
        item: ChatForwardItem,
        comment: String?,
        selfUid: Long,
        imageFallbackText: String,
        stickerFallbackText: String,
        recordPrefix: String,
        sourceOwnerUid: Long? = null,
        sourceMessageRef: String? = null,
    ) {
        if (selfUid <= 0L) return
        val uniqueTargets = sanitizeTargets(targets, selfUid)
        if (uniqueTargets.isEmpty()) return
        val primaryUnits = listOf(
            ForwardUnit.RecordItemCopy(
                item = item,
                imageFallbackText = imageFallbackText,
                stickerFallbackText = stickerFallbackText,
                recordPrefix = recordPrefix,
                sourceOwnerUid = sourceOwnerUid,
                sourceMessageRef = sourceMessageRef,
            ),
        )
        val commentUnit = comment?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { ForwardUnit.PlainText(it.take(MAX_TEXT_LENGTH)) }
        enqueueUnits(uniqueTargets, primaryUnits, commentUnit, selfUid)
    }

    private fun sanitizeTargets(targets: List<ForwardTarget>, selfUid: Long): List<ForwardTarget> =
        targets
            .filter { it.peerUid != selfUid }
            .distinctBy { it.peerUid }
            .take(ChatForwardRecordCodec.MAX_FORWARD_TARGETS)

    private fun enqueueUnits(
        targets: List<ForwardTarget>,
        primaryUnits: List<ForwardUnit>,
        commentUnit: ForwardUnit.PlainText?,
        selfUid: Long,
    ) {
        scope.launch {
            mutex.withLock {
                executeMultiTargetLocked(targets, primaryUnits, commentUnit, selfUid)
            }
        }
    }

    private suspend fun executeMultiTargetLocked(
        targets: List<ForwardTarget>,
        primaryUnits: List<ForwardUnit>,
        commentUnit: ForwardUnit.PlainText?,
        selfUid: Long,
    ) {
        val unitsPerTarget = primaryUnits.size + if (commentUnit != null) 1 else 0
        val total = targets.size * unitsPerTarget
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
            val preparedPrimary = primaryUnits.map { unit -> preparePayload(unit, selfUid) }
            val preparedComment = commentUnit?.let { preparePayload(it, selfUid) }

            suspend fun paceIfNeeded() {
                if (dispatchedAny) {
                    val minGap = if (burstSent >= BURST_HEADROOM) rateLimitPaceMs else interSendDelayMs
                    val elapsed = clockMs() - lastSendClockMs
                    val waitMs = minGap - elapsed
                    if (waitMs > 0L) delay(waitMs)
                }
                dispatchedAny = true
            }

            for (target in targets) {
                var targetPrimarySent = 0
                for (payload in preparedPrimary) {
                    paceIfNeeded()
                    val outcome = if (payload == null) {
                        SendOutcome.ItemFailed
                    } else {
                        sendPreparedPayload(target, payload, selfUid)
                    }
                    when (outcome) {
                        SendOutcome.Delivered -> {
                            sentCount++
                            targetPrimarySent++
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

                // Never send a lonely trailing comment if every primary forwarded message failed.
                if (preparedComment != null && targetPrimarySent > 0) {
                    paceIfNeeded()
                    when (val outcome = sendPreparedPayload(target, preparedComment, selfUid)) {
                        SendOutcome.Delivered -> {
                            sentCount++
                            burstSent++
                            lastSendClockMs = clockMs()
                        }
                        is SendOutcome.Fatal -> {
                            Timber.tag(TAG).w("forward comment aborted: code=%s msg=%s", outcome.code, outcome.message)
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
        selfUid: Long,
    ): SendOutcome {
        val expectedRoom = target.roomId(selfUid)
        var currentPayload = payload
        var usedMediaFallback = false
        var attempt = 0
        while (attempt <= MAX_RATE_LIMIT_RETRIES) {
            if (transport.connectedUid.value != selfUid) {
                val matched = withTimeoutOrNull(connectWaitMs) {
                    transport.connectedUid.first { it == selfUid }
                }
                if (matched != selfUid) {
                    val actualUid = transport.connectedUid.value
                    Timber.tag(TAG).w(
                        "forward blocked: connectedUid=%s expected selfUid=%d",
                        actualUid?.toString() ?: "null",
                        selfUid,
                    )
                    val code = if (actualUid == null) CODE_DISCONNECTED else CODE_ACCOUNT_MISMATCH
                    return SendOutcome.Fatal(code, null)
                }
            }

            val cmid = UUID.randomUUID().toString()
            val ack = CompletableDeferred<AckSignal>()
            ownedClientMsgIds.add(cmid)

            val echoJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                transport.msgEchoes.collect { msg ->
                    if (msg.clientMsgId == cmid) {
                        if (msg.uid == selfUid && msg.room == expectedRoom) {
                            ack.complete(AckSignal.Echo(msg.ts))
                        } else {
                            Timber.tag(TAG).w(
                                "forward echo mismatch: got uid=%d room=%s expected uid=%d room=%s",
                                msg.uid,
                                msg.room,
                                selfUid,
                                expectedRoom,
                            )
                            ack.complete(AckSignal.Error(CODE_ACCOUNT_MISMATCH, null))
                        }
                    }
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
                    text = currentPayload.text,
                    illustId = currentPayload.illustId,
                    stickerId = currentPayload.stickerId,
                    mediaIds = currentPayload.mediaIds,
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
                    "attachment_not_found" -> {
                        val fallback = currentPayload.fallbackWithoutMedia
                        if (!usedMediaFallback && fallback != null) {
                            Timber.tag(TAG).w("combined record media bind failed, falling back to text-only record")
                            usedMediaFallback = true
                            currentPayload = fallback
                        } else {
                            return SendOutcome.ItemFailed
                        }
                    }
                    "global_send_disabled",
                    "self_chat_not_allowed",
                    "room_forbidden",
                    CODE_DISCONNECTED,
                    CODE_ACCOUNT_MISMATCH -> return SendOutcome.Fatal(signal.code, signal.message)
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
        is ForwardUnit.CombinedRecord -> {
            prepareCombinedRecordPayload(
                record = unit.record,
                recordPrefix = unit.recordPrefix,
                selfUid = selfUid,
                sourceOwnerUid = unit.sourceOwnerUid,
                sourceMessageRef = unit.sourceMessageRef,
            )
        }
        is ForwardUnit.RecordItemCopy -> {
            val item = unit.item
            when {
                item.nestedRecord != null -> prepareCombinedRecordPayload(
                    record = item.nestedRecord,
                    recordPrefix = unit.recordPrefix,
                    selfUid = selfUid,
                    sourceOwnerUid = null,
                    sourceMessageRef = null,
                )
                item.hasPhotoAttachment -> {
                    val mediaIds = prepareItemMediaIds(
                        item = item,
                        selfUid = selfUid,
                        sourceOwnerUid = unit.sourceOwnerUid,
                        sourceMessageRef = unit.sourceMessageRef,
                    )
                    if (mediaIds.isEmpty()) {
                        null
                    } else {
                        val caption = item.text.trim().takeIf { it.isNotEmpty() } ?: unit.imageFallbackText
                        PreparedPayload(text = caption.take(MAX_TEXT_LENGTH), mediaIds = mediaIds)
                    }
                }
                item.stickerId != null && item.stickerId > 0L -> {
                    val caption = item.text.trim().takeIf { it.isNotEmpty() } ?: unit.stickerFallbackText
                    PreparedPayload(text = caption.take(MAX_TEXT_LENGTH), stickerId = item.stickerId)
                }
                else -> {
                    val clean = item.text.trimEnd('\r', '\n')
                    if (clean.isEmpty()) {
                        null
                    } else {
                        PreparedPayload(
                            text = clean.take(MAX_TEXT_LENGTH),
                            illustId = item.illustId,
                        )
                    }
                }
            }
        }
        is ForwardUnit.MessageCopy -> {
            val msg = unit.msg
            val existingRecord = if (msg.stickerId == null && ChatForwardRecordCodec.isForwardRecord(msg.text)) {
                ChatForwardRecordCodec.decode(msg.text)
            } else {
                null
            }
            when {
                existingRecord != null -> prepareCombinedRecordPayload(
                    record = existingRecord,
                    recordPrefix = unit.recordPrefix,
                    selfUid = selfUid,
                    sourceOwnerUid = msg.uid,
                    sourceMessageRef = msg.clientMsgId,
                )
                msg.hasAttachment -> {
                    val ref = msg.clientMsgId?.takeIf { it.isNotBlank() }
                    val mediaIds = if (ref == null) {
                        emptyList()
                    } else {
                        safePrepareMediaIds(msg.uid, ref, selfUid, indices = null)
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

    /**
     * Bundle photo attachments from a combined [ChatForwardRecord] into the combined message's
     * own `media_ids` (up to 9 unique media objects) so recipients in a different DM or global
     * room have full ACL to view every forwarded photo.
     */
    private suspend fun prepareCombinedRecordPayload(
        record: ChatForwardRecord,
        recordPrefix: String,
        selfUid: Long,
        sourceOwnerUid: Long?,
        sourceMessageRef: String?,
    ): PreparedPayload {
        val bundledIds = ArrayList<String>()
        val idToIndex = HashMap<String, Int>()
        val updatedItems = record.items.map { item ->
            if (!item.hasPhotoAttachment || bundledIds.size >= MAX_MEDIA_IDS_PER_MESSAGE) {
                if (item.bundledMediaIndices.isNotEmpty()) item.copy(bundledMediaIndices = emptyList()) else item
            } else {
                val ids = prepareItemMediaIds(item, selfUid, sourceOwnerUid, sourceMessageRef)
                val itemIndices = ArrayList<Int>(ids.size)
                for (id in ids) {
                    val existingIdx = idToIndex[id]
                    if (existingIdx != null) {
                        itemIndices.add(existingIdx)
                    } else if (bundledIds.size < MAX_MEDIA_IDS_PER_MESSAGE) {
                        val idx = bundledIds.size
                        bundledIds.add(id)
                        idToIndex[id] = idx
                        itemIndices.add(idx)
                    }
                }
                item.copy(bundledMediaIndices = itemIndices)
            }
        }

        val textOnlyRecord = record.copy(
            items = record.items.map { item ->
                if (item.bundledMediaIndices.isNotEmpty()) item.copy(bundledMediaIndices = emptyList()) else item
            },
        )
        val textOnlyEncoded = ChatForwardRecordCodec.encode(textOnlyRecord, prefixLabel = recordPrefix)
        if (bundledIds.isEmpty()) {
            return PreparedPayload(text = textOnlyEncoded)
        }
        val bundledRecord = record.copy(items = updatedItems)
        val bundledEncoded = ChatForwardRecordCodec.encode(bundledRecord, prefixLabel = recordPrefix)
        return PreparedPayload(
            text = bundledEncoded,
            mediaIds = bundledIds,
            fallbackWithoutMedia = PreparedPayload(text = textOnlyEncoded),
        )
    }

    private suspend fun prepareItemMediaIds(
        item: ChatForwardItem,
        selfUid: Long,
        sourceOwnerUid: Long?,
        sourceMessageRef: String?,
    ): List<String> {
        if (item.bundledMediaIndices.isNotEmpty() && sourceOwnerUid != null && !sourceMessageRef.isNullOrBlank()) {
            val fromBundle = safePrepareMediaIds(
                authorUid = sourceOwnerUid,
                messageRef = sourceMessageRef,
                selfUid = selfUid,
                indices = item.bundledMediaIndices,
            )
            if (fromBundle.isNotEmpty()) return fromBundle
        }
        val att = item.attachmentRef ?: return emptyList()
        return safePrepareMediaIds(
            authorUid = att.authorUid,
            messageRef = att.messageRef,
            selfUid = selfUid,
            indices = null,
        )
    }

    private suspend fun safePrepareMediaIds(
        authorUid: Long,
        messageRef: String,
        selfUid: Long,
        indices: List<Int>?,
    ): List<String> = try {
        mediaPreparer.prepareMediaIds(authorUid, messageRef, selfUid, indices)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "prepareMediaIds failed for author=%d ref=%s", authorUid, messageRef)
        emptyList()
    }

    private sealed interface ForwardUnit {
        data class MessageCopy(
            val msg: ChatMessageEntity,
            val imageFallbackText: String,
            val stickerFallbackText: String,
            val recordPrefix: String,
        ) : ForwardUnit

        data class CombinedRecord(
            val record: ChatForwardRecord,
            val recordPrefix: String,
            val sourceOwnerUid: Long?,
            val sourceMessageRef: String?,
        ) : ForwardUnit

        data class RecordItemCopy(
            val item: ChatForwardItem,
            val imageFallbackText: String,
            val stickerFallbackText: String,
            val recordPrefix: String,
            val sourceOwnerUid: Long?,
            val sourceMessageRef: String?,
        ) : ForwardUnit

        data class PlainText(val text: String) : ForwardUnit
    }

    private data class PreparedPayload(
        val text: String,
        val illustId: Long? = null,
        val stickerId: Long? = null,
        val mediaIds: List<String> = emptyList(),
        val fallbackWithoutMedia: PreparedPayload? = null,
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
        private const val MAX_MEDIA_IDS_PER_MESSAGE = 9
        private const val BURST_HEADROOM = 4
        private const val MAX_RATE_LIMIT_RETRIES = 4
        private const val DEFAULT_INTER_SEND_DELAY_MS = 30L
        private const val DEFAULT_RATE_LIMIT_PACE_MS = 1_050L
        private const val DEFAULT_RATE_LIMIT_RETRY_DELAY_MS = 1_200L
        private const val DEFAULT_ACK_TIMEOUT_MS = 12_000L
        private const val DEFAULT_CONNECT_WAIT_MS = 3_000L
        const val CODE_DISCONNECTED = "ws_disconnected"
        const val CODE_ACCOUNT_MISMATCH = "account_mismatch"
    }
}

private class GatewayForwardTransport(
    private val gateway: ShaftChatGateway,
) : ChatForwardTransport {

    override val msgEchoes: Flow<ChatFrame.Msg> = gateway.msgFrames

    override val errFrames: Flow<ChatFrame.Err> = gateway.errorFrames

    override val connectedUid: StateFlow<Long?> = gateway.connectedUid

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
 *  - Own photo message (`authorUid == selfUid`): reuses existing ready `media_id`s directly
 *    (verified permitted by `lockAndBindPgMediaRows` in pixshaft-api).
 *  - Peer's photo message (`authorUid != selfUid`): downloads original images to a temp dir
 *    and re-uploads under `selfUid` so target recipients pass ACL checks, always cleaning
 *    temp files in `finally`.
 */
private class DefaultChatForwardMediaPreparer(
    private val appContext: Context,
) : ChatForwardMediaPreparer {

    override suspend fun prepareMediaIds(
        authorUid: Long,
        messageRef: String,
        selfUid: Long,
        indices: List<Int>?,
    ): List<String> {
        if (authorUid <= 0L || messageRef.isBlank()) return emptyList()
        val allAttachments = ChatImageViewer.images(authorUid, messageRef).take(9)
        val attachments = if (indices != null) {
            indices.mapNotNull { idx -> allAttachments.getOrNull(idx) }
        } else {
            allAttachments
        }
        if (attachments.isEmpty()) return emptyList()

        // Fast path: sender already owns these ready media rows.
        if (authorUid == selfUid) {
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
