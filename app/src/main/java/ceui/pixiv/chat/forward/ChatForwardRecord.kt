package ceui.pixiv.chat.forward

import ceui.pixiv.chat.api.ChatThreadId
import ceui.pixiv.chat.data.ChatMessageEntity
import ceui.pixiv.chat.data.SendState
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

enum class ForwardMode {
    ONE_BY_ONE,
    COMBINED,
}

sealed class ForwardTarget {
    abstract val title: String
    abstract val peerUid: Long?

    fun roomId(selfUid: Long): String =
        peerUid?.let { ChatThreadId.oneOnOneThreadId(selfUid, it) } ?: ChatThreadId.ROOM_GLOBAL

    data class Global(
        override val title: String,
    ) : ForwardTarget() {
        override val peerUid: Long? = null
    }

    data class DirectMessage(
        override val peerUid: Long,
        override val title: String,
        val avatarUrl: String? = null,
    ) : ForwardTarget()
}

data class ChatForwardAttachmentRef(
    val authorUid: Long,
    val messageRef: String,
)

data class ChatForwardQuote(
    val displayName: String,
    val text: String?,
)

data class ChatForwardItem(
    val uid: Long,
    val displayName: String,
    val ts: Long,
    val text: String,
    val stickerId: Long? = null,
    val illustId: Long? = null,
    val attachmentRef: ChatForwardAttachmentRef? = null,
    val bundledMediaIndices: List<Int> = emptyList(),
    val quote: ChatForwardQuote? = null,
    val nestedRecord: ChatForwardRecord? = null,
) {
    val hasPhotoAttachment: Boolean
        get() = bundledMediaIndices.isNotEmpty() || attachmentRef != null

    /**
     * Project this record item back into a synthetic [ChatMessageEntity] so forwarding a single
     * item straight out of the chat-record detail viewer reuses the exact same [ChatForwardManager]
     * pipeline (including text, stickers, photo albums, illusts, and nested chat records).
     */
    fun toForwardableEntity(recordPrefix: String = "[聊天记录]"): ChatMessageEntity {
        val wireText = nestedRecord?.let { ChatForwardRecordCodec.encode(it, prefixLabel = recordPrefix) } ?: text
        val ref = attachmentRef?.messageRef ?: "fwd-item-$uid-$ts"
        return ChatMessageEntity(
            localKey = ref,
            clientMsgId = attachmentRef?.messageRef,
            uid = attachmentRef?.authorUid ?: uid,
            room = ChatThreadId.ROOM_GLOBAL,
            displayName = displayName,
            text = wireText,
            illustId = illustId,
            stickerId = stickerId,
            hasAttachment = attachmentRef != null,
            ts = ts,
            state = SendState.Delivered,
        )
    }
}

data class ChatForwardRecord(
    val title: String,
    val totalCount: Int,
    val omittedCount: Int = 0,
    val items: List<ChatForwardItem>,
) {
    /**
     * Build WeChat-style preview lines (`Sender: snippet`) in exact chronological order.
     */
    fun previewLines(
        maxLines: Int = 4,
        imagePlaceholder: String,
        stickerPlaceholder: String,
        recordPrefix: String,
    ): List<String> =
        items.take(maxLines).map { item ->
            val snippet = when {
                item.nestedRecord != null -> "$recordPrefix ${item.nestedRecord.title}"
                item.hasPhotoAttachment -> imagePlaceholder
                item.stickerId != null -> stickerPlaceholder
                else -> item.text.replace('\n', ' ').trim().ifEmpty { imagePlaceholder }
            }
            "${item.displayName}: $snippet"
        }

    /**
     * Date span shown at the top of the WeChat-style chat record detail screen.
     */
    fun dateRangeLabel(): String {
        val firstTs = items.firstOrNull()?.ts ?: return ""
        val lastTs = items.lastOrNull()?.ts ?: firstTs
        val firstCal = Calendar.getInstance().apply { timeInMillis = firstTs }
        val lastCal = Calendar.getInstance().apply { timeInMillis = lastTs }
        val fullFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        if (firstCal.get(Calendar.YEAR) == lastCal.get(Calendar.YEAR) &&
            firstCal.get(Calendar.DAY_OF_YEAR) == lastCal.get(Calendar.DAY_OF_YEAR)
        ) {
            return fullFmt.format(Date(firstTs))
        }
        return "${fullFmt.format(Date(firstTs))} ~ ${fullFmt.format(Date(lastTs))}"
    }
}

/**
 * Deterministic chronological ordering for selected chat messages.
 *
 * `ChatListViewModel.messages` is emitted newest-first (index 0 = bottom / newest,
 * higher index = top / older). Regardless of the order in which the user tapped
 * checkboxes, forwarding and copying MUST always preserve true chronological order
 * (oldest -> newest).
 */
object ChatForwardOrdering {

    fun sortChronologically(
        selected: Collection<ChatMessageEntity>,
        newestFirstOrder: List<ChatMessageEntity> = emptyList(),
    ): List<ChatMessageEntity> {
        if (selected.size <= 1) return selected.toList()
        val newestFirstIndex = HashMap<String, Int>(newestFirstOrder.size * 2)
        newestFirstOrder.forEachIndexed { idx, msg ->
            newestFirstIndex[msg.localKey] = idx
        }
        return selected.sortedWith { a, b ->
            // 1. Server/local timestamp ascending (oldest first)
            val tsCmp = a.ts.compareTo(b.ts)
            if (tsCmp != 0) return@sortedWith tsCmp

            // 2. Server autoincrement id ascending when both rows carry one
            val sidA = a.serverId
            val sidB = b.serverId
            if (sidA != null && sidB != null) {
                val sidCmp = sidA.compareTo(sidB)
                if (sidCmp != 0) return@sortedWith sidCmp
            }

            // 3. Visual position tie-break: in a newest-first list, larger index = older (higher on screen)
            val idxA = newestFirstIndex[a.localKey]
            val idxB = newestFirstIndex[b.localKey]
            if (idxA != null && idxB != null && idxA != idxB) {
                return@sortedWith idxB.compareTo(idxA)
            }

            // 4. Deterministic total-order fallback
            a.localKey.compareTo(b.localKey)
        }
    }

    /**
     * Inclusive range selection between [anchorKey] and [targetKey] in [newestFirstList].
     */
    fun selectRange(
        newestFirstList: List<ChatMessageEntity>,
        anchorKey: String,
        targetKey: String,
    ): Set<String> {
        val posA = newestFirstList.indexOfFirst { it.localKey == anchorKey }
        val posB = newestFirstList.indexOfFirst { it.localKey == targetKey }
        if (posA < 0 || posB < 0) return emptySet()
        val out = LinkedHashSet<String>(kotlin.math.abs(posB - posA) + 1)
        val range = if (posA <= posB) posA..posB else posA downTo posB
        for (i in range) {
            out += newestFirstList[i].localKey
        }
        return out
    }
}

/**
 * Compact, backward-compatible codec for WeChat-style combined forward bundles
 * ("合并转发 / 聊天记录") over shaft-api-v2's existing 2048 UTF-16 `text` field.
 *
 * Wire shape:
 * ```
 * [聊天记录] <title>
 * \u2063SHAFT_FWD1:{"v":1,"t":"...","n":N,"s":[[uid,"name"],...],"t0":epochMs,"m":[...]}
 * ```
 *
 * Design invariants:
 *  1. Human-readable first line guarantees server `last_text_preview` (100-char prefix)
 *     and older clients display a clean `[聊天记录] <title>` header.
 *  2. [displaySummary] strips the sentinel + payload even if truncated mid-payload.
 *  3. [encode] strictly enforces `length <= MAX_WIRE_LENGTH` (2048 UTF-16 code units)
 *     while preserving exact chronological order (`oldest -> newest`).
 */
object ChatForwardRecordCodec {

    const val MAX_WIRE_LENGTH = 2048

    /** WeChat-aligned limits for multi-select, one-by-one forward, and multi-recipient picking. */
    const val MAX_MULTI_SELECT_COUNT = 100
    const val MAX_ONE_BY_ONE_FORWARD_COUNT = 9
    const val MAX_FORWARD_TARGETS = 9

    private const val PROTOCOL_VERSION = 1
    private const val MAX_TITLE_CHARS = 36
    private const val MAX_NESTED_DEPTH = 2
    private const val MAX_QUOTE_TEXT_CHARS = 60

    /** Invisible separator prevents accidental collision with plain user text. */
    internal const val SENTINEL_PREFIX = "\n\u2063SHAFT_FWD"
    internal const val PAYLOAD_MARKER = "\n\u2063SHAFT_FWD1:"

    /**
     * Build a recipient-safe combined chat record title (never embeds a relative pronoun like "我"
     * that would become ambiguous when forwarded to a third party).
     */
    fun buildCombinedTitle(
        isGlobalRoom: Boolean,
        selfUid: Long,
        selfDisplayName: String?,
        peerUid: Long?,
        peerDisplayName: String?,
        globalTitle: String,
        dmTitleBuilder: (selfName: String, peerName: String) -> String,
    ): String {
        if (isGlobalRoom) return globalTitle.trim().take(MAX_TITLE_CHARS)
        val safeSelf = selfDisplayName?.takeIf { it.isNotBlank() } ?: "匿名_$selfUid"
        val safePeer = peerDisplayName?.takeIf { it.isNotBlank() }
            ?: peerUid?.takeIf { it > 0L }?.let { "匿名_$it" }
            ?: "匿名"
        return dmTitleBuilder(safeSelf, safePeer).trim().take(MAX_TITLE_CHARS)
    }

    /** True when [name] is the server's default anonymous fallback (`匿名_<uid>`). */
    fun isDefaultAnonymousName(name: String?, uid: Long): Boolean =
        name != null && uid > 0L && name == "匿名_$uid"

    fun isForwardRecord(rawText: String?): Boolean =
        rawText != null && rawText.contains(PAYLOAD_MARKER)

    /**
     * Strip hidden payload (even if truncated mid-marker by server 100-char preview)
     * so conversation list rows, push banners, reply quotes, and sheet previews stay clean.
     */
    fun displaySummary(rawText: String?): String {
        if (rawText.isNullOrEmpty()) return ""
        val idx = rawText.indexOf(SENTINEL_PREFIX)
        if (idx >= 0) return rawText.substring(0, idx).trimEnd()
        // Handle server truncation right after '\n\u2063'
        val sepIdx = rawText.indexOf("\n\u2063")
        if (sepIdx >= 0) return rawText.substring(0, sepIdx).trimEnd()
        return rawText
    }

    fun buildRecord(
        title: String,
        messages: Collection<ChatMessageEntity>,
        newestFirstOrder: List<ChatMessageEntity> = emptyList(),
        selfUid: Long,
        selfDisplayName: String?,
        peerDisplayName: String?,
        isGlobalRoom: Boolean,
        imagePlaceholder: String,
        stickerPlaceholder: String,
    ): ChatForwardRecord {
        val ordered = ChatForwardOrdering.sortChronologically(messages, newestFirstOrder)
        val cleanTitle = title.trim().take(MAX_TITLE_CHARS).ifEmpty { "聊天记录" }
        val items = ordered.map { msg ->
            val senderName = resolveSenderName(
                msg = msg,
                selfUid = selfUid,
                selfDisplayName = selfDisplayName,
                peerDisplayName = peerDisplayName,
                isGlobalRoom = isGlobalRoom,
            )
            val nested = decode(msg.text)
            val itemText = when {
                nested != null -> nested.title
                msg.hasAttachment -> imagePlaceholder
                msg.stickerId != null -> stickerPlaceholder
                else -> msg.text.orEmpty()
            }
            val attachmentRef = if (nested == null && msg.hasAttachment && !msg.clientMsgId.isNullOrBlank()) {
                ChatForwardAttachmentRef(authorUid = msg.uid, messageRef = msg.clientMsgId)
            } else {
                null
            }
            val quote = if (msg.replyToCmid != null) {
                val rawQuoteName = msg.replyToDisplayName?.takeIf { it.isNotBlank() }
                val customQuoteName = rawQuoteName?.takeUnless {
                    msg.replyToUid != null && isDefaultAnonymousName(it, msg.replyToUid)
                }
                val quoteName = when {
                    msg.replyToUid == selfUid ->
                        if (!isGlobalRoom) {
                            customQuoteName
                                ?: selfDisplayName?.takeIf { it.isNotBlank() }
                                ?: rawQuoteName
                                ?: "匿名_$selfUid"
                        } else {
                            rawQuoteName ?: selfDisplayName?.takeIf { it.isNotBlank() } ?: "匿名_$selfUid"
                        }
                    !isGlobalRoom ->
                        customQuoteName
                            ?: peerDisplayName?.takeIf { it.isNotBlank() }
                            ?: rawQuoteName
                            ?: msg.replyToUid?.let { "匿名_$it" }
                            ?: ""
                    rawQuoteName != null -> rawQuoteName
                    msg.replyToUid != null -> "匿名_${msg.replyToUid}"
                    else -> ""
                }
                val quoteText = msg.replyToText?.let { displaySummary(it).take(MAX_QUOTE_TEXT_CHARS) }
                ChatForwardQuote(displayName = quoteName, text = quoteText)
            } else {
                null
            }
            ChatForwardItem(
                uid = msg.uid,
                displayName = senderName,
                ts = msg.ts,
                text = itemText,
                stickerId = msg.stickerId,
                illustId = msg.illustId,
                attachmentRef = attachmentRef,
                quote = quote,
                nestedRecord = nested,
            )
        }
        return ChatForwardRecord(
            title = cleanTitle,
            totalCount = items.size,
            omittedCount = 0,
            items = items,
        )
    }

    fun encode(
        record: ChatForwardRecord,
        prefixLabel: String = "[聊天记录]",
    ): String {
        val cleanTitle = record.title.trim().take(MAX_TITLE_CHARS).ifEmpty { "聊天记录" }
        val header = "$prefixLabel $cleanTitle$PAYLOAD_MARKER"
        val budget = MAX_WIRE_LENGTH - header.length
        require(budget > 64) { "Header exceeds wire length budget" }

        // Pass 1: full fidelity (nested records up to depth 2)
        val fullJson = serializeRecordObject(
            record = record.copy(title = cleanTitle),
            maxTextLen = Int.MAX_VALUE,
            nestedDepthRemaining = MAX_NESTED_DEPTH,
            includeQuotes = true,
            includeRedundantAttachmentRef = true,
        ).toString()
        if (fullJson.length <= budget) return header + fullJson

        // Pass 2: flatten nested records to summary (keep nested preview lines, drop redundant `a` when `ai` exists)
        val flatNestedJson = serializeRecordObject(
            record = record.copy(title = cleanTitle),
            maxTextLen = Int.MAX_VALUE,
            nestedDepthRemaining = 1,
            includeQuotes = true,
            includeRedundantAttachmentRef = false,
        ).toString()
        if (flatNestedJson.length <= budget) return header + flatNestedJson

        // Pass 3: shrink long individual texts proportionally so ALL chronological messages fit
        for (cap in intArrayOf(240, 140, 80, 48, 28)) {
            val trimmedJson = serializeRecordObject(
                record = record.copy(title = cleanTitle),
                maxTextLen = cap,
                nestedDepthRemaining = 0,
                includeQuotes = cap >= 80,
                includeRedundantAttachmentRef = false,
            ).toString()
            if (trimmedJson.length <= budget) return header + trimmedJson
        }

        // Pass 4: binary-search maximum chronological prefix that fits within budget
        val allItems = record.items
        var lo = 1
        var hi = allItems.size
        var bestJson: String? = null
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val candidate = record.copy(
                title = cleanTitle,
                totalCount = record.totalCount.coerceAtLeast(allItems.size),
                omittedCount = (record.totalCount.coerceAtLeast(allItems.size) - mid).coerceAtLeast(0),
                items = allItems.take(mid),
            )
            val json = serializeRecordObject(
                record = candidate,
                maxTextLen = 40,
                nestedDepthRemaining = 0,
                includeQuotes = false,
                includeRedundantAttachmentRef = false,
            ).toString()
            if (json.length <= budget) {
                bestJson = json
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        val finalJson = bestJson ?: serializeRecordObject(
            record = record.copy(
                title = cleanTitle,
                totalCount = record.totalCount.coerceAtLeast(1),
                omittedCount = (record.totalCount - 1).coerceAtLeast(0),
                items = allItems.take(1).map { it.copy(text = it.text.take(24), quote = null, nestedRecord = null) },
            ),
            maxTextLen = 24,
            nestedDepthRemaining = 0,
            includeQuotes = false,
            includeRedundantAttachmentRef = false,
        ).toString()
        return header + finalJson
    }

    fun decode(rawText: String?): ChatForwardRecord? {
        if (rawText.isNullOrEmpty()) return null
        val idx = rawText.indexOf(PAYLOAD_MARKER)
        if (idx < 0) return null
        val payload = rawText.substring(idx + PAYLOAD_MARKER.length).trim()
        if (payload.isEmpty()) return null
        return fromJson(payload)
    }

    fun toJson(record: ChatForwardRecord): String =
        serializeRecordObject(
            record = record,
            maxTextLen = Int.MAX_VALUE,
            nestedDepthRemaining = MAX_NESTED_DEPTH + 1,
            includeQuotes = true,
            includeRedundantAttachmentRef = true,
        ).toString()

    fun fromJson(json: String?): ChatForwardRecord? {
        if (json.isNullOrBlank()) return null
        return try {
            val root = JsonParser.parseString(json)
            if (!root.isJsonObject) return null
            parseRecordObject(root.asJsonObject, depth = 0)
        } catch (_: Exception) {
            null
        }
    }

    fun formatCopyTranscript(
        messages: Collection<ChatMessageEntity>,
        newestFirstOrder: List<ChatMessageEntity> = emptyList(),
        selfUid: Long,
        selfDisplayName: String?,
        peerDisplayName: String?,
        isGlobalRoom: Boolean,
        imagePlaceholder: String,
        stickerPlaceholder: String,
        recordPrefix: String,
    ): String {
        val ordered = ChatForwardOrdering.sortChronologically(messages, newestFirstOrder)
        val timeFmt = SimpleDateFormat("M/d HH:mm", Locale.getDefault())
        return ordered.joinToString("\n\n") { msg ->
            val sender = resolveSenderName(msg, selfUid, selfDisplayName, peerDisplayName, isGlobalRoom)
            val time = timeFmt.format(Date(msg.ts))
            val nested = decode(msg.text)
            val body = when {
                nested != null -> buildString {
                    append("$recordPrefix ${nested.title}")
                    val lines = nested.previewLines(
                        maxLines = 4,
                        imagePlaceholder = imagePlaceholder,
                        stickerPlaceholder = stickerPlaceholder,
                        recordPrefix = recordPrefix,
                    )
                    for (line in lines) {
                        append('\n').append("  ").append(line)
                    }
                }
                msg.hasAttachment -> imagePlaceholder
                msg.stickerId != null -> stickerPlaceholder
                else -> msg.text.orEmpty()
            }
            "$sender ($time):\n$body"
        }
    }

    fun formatRecordTranscript(
        record: ChatForwardRecord,
        imagePlaceholder: String,
        stickerPlaceholder: String,
        recordPrefix: String,
    ): String {
        val timeFmt = SimpleDateFormat("M/d HH:mm", Locale.getDefault())
        return buildString {
            append(record.title)
            for (item in record.items) {
                append("\n\n")
                val time = timeFmt.format(Date(item.ts))
                val body = when {
                    item.nestedRecord != null -> "$recordPrefix ${item.nestedRecord.title}"
                    item.hasPhotoAttachment -> imagePlaceholder
                    item.stickerId != null -> stickerPlaceholder
                    else -> item.text
                }
                append("${item.displayName} ($time):\n$body")
            }
        }
    }

    private fun resolveSenderName(
        msg: ChatMessageEntity,
        selfUid: Long,
        selfDisplayName: String?,
        peerDisplayName: String?,
        isGlobalRoom: Boolean,
    ): String {
        val raw = msg.displayName?.takeIf { it.isNotBlank() }
        val custom = raw?.takeUnless { isDefaultAnonymousName(it, msg.uid) }
        if (msg.uid == selfUid) {
            if (!isGlobalRoom) {
                return custom
                    ?: selfDisplayName?.takeIf { it.isNotBlank() }
                    ?: raw
                    ?: "匿名_$selfUid"
            }
            return raw
                ?: selfDisplayName?.takeIf { it.isNotBlank() }
                ?: "匿名_$selfUid"
        }
        if (!isGlobalRoom) {
            return custom
                ?: peerDisplayName?.takeIf { it.isNotBlank() }
                ?: raw
                ?: "匿名_${msg.uid}"
        }
        return raw ?: "匿名_${msg.uid}"
    }

    private fun serializeRecordObject(
        record: ChatForwardRecord,
        maxTextLen: Int,
        nestedDepthRemaining: Int,
        includeQuotes: Boolean,
        includeRedundantAttachmentRef: Boolean,
    ): JsonObject {
        val senders = ArrayList<Pair<Long, String>>()
        val senderIndex = HashMap<Pair<Long, String>, Int>()
        fun internSender(uid: Long, name: String): Int {
            val key = uid to name
            return senderIndex.getOrPut(key) {
                val idx = senders.size
                senders.add(key)
                idx
            }
        }

        val t0 = record.items.firstOrNull()?.ts ?: 0L
        val msgArray = JsonArray()
        for (item in record.items) {
            val sIdx = internSender(item.uid, item.displayName)
            val mObj = JsonObject()
            mObj.addProperty("u", sIdx)
            val delta = item.ts - t0
            if (delta != 0L) mObj.addProperty("d", delta)

            val trimmedText = if (item.text.length > maxTextLen) {
                item.text.take((maxTextLen - 1).coerceAtLeast(1)) + "…"
            } else {
                item.text
            }
            if (trimmedText.isNotEmpty()) mObj.addProperty("x", trimmedText)

            item.stickerId?.let { mObj.addProperty("st", it) }
            item.illustId?.let { mObj.addProperty("il", it) }
            if (item.bundledMediaIndices.isNotEmpty()) {
                val aiArr = JsonArray()
                item.bundledMediaIndices.forEach { idx -> aiArr.add(idx) }
                mObj.add("ai", aiArr)
            }
            if (includeRedundantAttachmentRef || item.bundledMediaIndices.isEmpty()) {
                item.attachmentRef?.let { att ->
                    val aArr = JsonArray()
                    aArr.add(att.authorUid)
                    aArr.add(att.messageRef)
                    mObj.add("a", aArr)
                }
            }
            if (includeQuotes) {
                item.quote?.let { q ->
                    val qArr = JsonArray()
                    qArr.add(q.displayName.take(24))
                    if (q.text != null) qArr.add(q.text.take(MAX_QUOTE_TEXT_CHARS))
                    mObj.add("q", qArr)
                }
            }
            item.nestedRecord?.let { nested ->
                if (nestedDepthRemaining > 0) {
                    mObj.add(
                        "f",
                        serializeRecordObject(
                            record = nested,
                            maxTextLen = minOf(maxTextLen, 80),
                            nestedDepthRemaining = nestedDepthRemaining - 1,
                            includeQuotes = false,
                            includeRedundantAttachmentRef = includeRedundantAttachmentRef,
                        ),
                    )
                } else {
                    // Compact summary-only nested shell so nested card still renders cleanly
                    val summary = JsonObject()
                    summary.addProperty("v", PROTOCOL_VERSION)
                    summary.addProperty("t", nested.title.take(MAX_TITLE_CHARS))
                    summary.addProperty("n", nested.totalCount)
                    val previewItems = nested.items.take(3).map { sub ->
                        sub.copy(text = sub.text.take(36), quote = null, nestedRecord = null)
                    }
                    summary.add(
                        "s",
                        JsonArray().apply {
                            previewItems.forEach { sub ->
                                add(
                                    JsonArray().apply {
                                        add(sub.uid)
                                        add(sub.displayName.take(24))
                                    },
                                )
                            }
                        },
                    )
                    summary.addProperty("t0", previewItems.firstOrNull()?.ts ?: 0L)
                    summary.add(
                        "m",
                        JsonArray().apply {
                            previewItems.forEachIndexed { idx, sub ->
                                add(
                                    JsonObject().apply {
                                        addProperty("u", idx)
                                        val subDelta = sub.ts - (previewItems.firstOrNull()?.ts ?: 0L)
                                        if (subDelta != 0L) addProperty("d", subDelta)
                                        addProperty("x", sub.text)
                                    },
                                )
                            }
                        },
                    )
                    val subOmitted = (nested.totalCount - previewItems.size).coerceAtLeast(0)
                    if (subOmitted > 0) summary.addProperty("om", subOmitted)
                    mObj.add("f", summary)
                }
            }
            msgArray.add(mObj)
        }

        val senderArray = JsonArray()
        for ((uid, name) in senders) {
            val pair = JsonArray()
            pair.add(uid)
            pair.add(name)
            senderArray.add(pair)
        }

        return JsonObject().apply {
            addProperty("v", PROTOCOL_VERSION)
            addProperty("t", record.title)
            addProperty("n", record.totalCount)
            if (record.omittedCount > 0) addProperty("om", record.omittedCount)
            add("s", senderArray)
            addProperty("t0", t0)
            add("m", msgArray)
        }
    }

    private fun parseRecordObject(obj: JsonObject, depth: Int): ChatForwardRecord? {
        if (depth > MAX_NESTED_DEPTH + 2) return null
        val version = obj.get("v")?.asIntOrNull() ?: return null
        if (version != PROTOCOL_VERSION) return null
        val title = obj.get("t")?.asStringOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val sendersEl = obj.get("s")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val msgsEl = obj.get("m")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null

        val senders = ArrayList<Pair<Long, String>>(sendersEl.size())
        for (el in sendersEl) {
            if (!el.isJsonArray) continue
            val pair = el.asJsonArray
            if (pair.size() < 2) continue
            val uid = pair.get(0)?.asLongOrNull() ?: 0L
            val name = pair.get(1)?.asStringOrNull().orEmpty()
            senders.add(uid to name)
        }

        val t0 = obj.get("t0")?.asLongOrNull() ?: 0L
        val items = ArrayList<ChatForwardItem>(msgsEl.size())
        for (el in msgsEl) {
            if (!el.isJsonObject) continue
            val mObj = el.asJsonObject
            val sIdx = mObj.get("u")?.asIntOrNull() ?: continue
            val sender = senders.getOrNull(sIdx) ?: (0L to "匿名")
            val delta = mObj.get("d")?.asLongOrNull() ?: 0L
            val text = mObj.get("x")?.asStringOrNull().orEmpty()
            val stickerId = mObj.get("st")?.asLongOrNull()
            val illustId = mObj.get("il")?.asLongOrNull()
            val attachmentRef = mObj.get("a")?.takeIf { it.isJsonArray }?.asJsonArray?.let { arr ->
                if (arr.size() >= 2) {
                    val aUid = arr.get(0)?.asLongOrNull()
                    val aRef = arr.get(1)?.asStringOrNull()?.takeIf { it.isNotBlank() }
                    if (aUid != null && aUid > 0L && aRef != null) {
                        ChatForwardAttachmentRef(aUid, aRef)
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
            val bundledMediaIndices = mObj.get("ai")?.takeIf { it.isJsonArray }?.asJsonArray?.let { arr ->
                buildList(arr.size()) {
                    for (idxEl in arr) {
                        val idx = idxEl.asIntOrNull()
                        if (idx != null && idx >= 0) add(idx)
                    }
                }
            }.orEmpty()
            val quote = mObj.get("q")?.takeIf { it.isJsonArray }?.asJsonArray?.let { arr ->
                if (arr.size() >= 1) {
                    val qName = arr.get(0)?.asStringOrNull().orEmpty()
                    val qText = if (arr.size() >= 2) arr.get(1)?.asStringOrNull() else null
                    ChatForwardQuote(displayName = qName, text = qText)
                } else {
                    null
                }
            }
            val nested = mObj.get("f")?.takeIf { it.isJsonObject }?.asJsonObject?.let { nestedObj ->
                parseRecordObject(nestedObj, depth + 1)
            }
            items.add(
                ChatForwardItem(
                    uid = sender.first,
                    displayName = sender.second,
                    ts = t0 + delta,
                    text = text,
                    stickerId = stickerId,
                    illustId = illustId,
                    attachmentRef = attachmentRef,
                    bundledMediaIndices = bundledMediaIndices,
                    quote = quote,
                    nestedRecord = nested,
                ),
            )
        }
        val total = obj.get("n")?.asIntOrNull()?.coerceAtLeast(items.size) ?: items.size
        val omitted = obj.get("om")?.asIntOrNull()?.coerceAtLeast(0) ?: 0
        return ChatForwardRecord(
            title = title,
            totalCount = total,
            omittedCount = omitted,
            items = items,
        )
    }

    private fun com.google.gson.JsonElement.asStringOrNull(): String? =
        if (isJsonNull || !isJsonPrimitive) null else asString

    private fun com.google.gson.JsonElement.asLongOrNull(): Long? = when {
        isJsonNull || !isJsonPrimitive -> null
        asJsonPrimitive.isNumber -> asLong
        asJsonPrimitive.isString -> asString.toLongOrNull()
        else -> null
    }

    private fun com.google.gson.JsonElement.asIntOrNull(): Int? = when {
        isJsonNull || !isJsonPrimitive -> null
        asJsonPrimitive.isNumber -> asInt
        asJsonPrimitive.isString -> asString.toIntOrNull()
        else -> null
    }
}
