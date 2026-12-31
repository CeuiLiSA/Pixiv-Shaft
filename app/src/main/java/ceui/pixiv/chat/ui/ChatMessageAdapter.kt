package ceui.pixiv.chat.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.GlideUrlChild
import ceui.pixiv.chat.base.BaseListAdapter
import ceui.pixiv.chat.data.ChatMessageEntity
import ceui.pixiv.chat.data.SendState
import ceui.pixiv.chat.forward.ChatForwardRecord
import ceui.pixiv.chat.forward.ChatForwardRecordCodec
import ceui.pixiv.ui.common.keyedDiffCallback
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import com.bumptech.glide.Glide
import java.text.BreakIterator
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * RecyclerView adapter for chat messages — V3 redesign.
 *
 * Two view types dispatched on sender uid:
 *  - **Sent**     (msg.uid == selfUid) → right-aligned theme-gradient bubble + self avatar
 *  - **Received** (msg.uid != selfUid) → left-aligned surface bubble + peer avatar
 *
 * Timestamps live in two places (this is the "where to show send time" answer):
 *  1. a **per-bubble clock** (`HH:mm`) inside the bottom-right corner, sharing
 *     the final line when it fits (beside bare stickers/emoji); and
 *  2. a **centred time-group chip** (`今天 14:30` / `3/9 14:30`) shown above the
 *     first message of a new time cluster (gap > 5 min or a new calendar day),
 *     computed from the chronologically-older neighbour. No synthetic list
 *     items — the chip is a GONE-by-default header inside each bubble row, so
 *     the VM's message list + DiffUtil keying stay untouched.
 *
 * The sent bubble's brand gradient is built at runtime from
 * [Shaft.getThemeColor] (NOT `?attr/colorPrimary`: this screen overlays a full
 * Material3 theme for its StateLayout, which shadows colorPrimary — see NavExt).
 *
 * DiffUtil keyed on [ChatMessageEntity.localKey]. `reverseLayout = true` means
 * position 0 is the newest (bottom); position `p+1` is therefore the message
 * just *older* than position `p`.
 */
class ChatMessageAdapter(
    private val selfUid: Long,
    private val isGlobal: Boolean = false,
    private val onLongClick: ((ChatMessageEntity) -> Unit)? = null,
    private val onAvatarClick: ((uid: Long) -> Unit)? = null,
    /** Tap on a bubble's quote block → the quoted message's `localKey` (= its client_msg_id). */
    private val onQuoteClick: ((quotedLocalKey: String) -> Unit)? = null,
    /** Tap on a row while in multi-select mode → toggle that message. */
    private val onSelectionToggle: ((ChatMessageEntity) -> Unit)? = null,
    /** Long-press on a row while already in multi-select mode → range select up to that row. */
    private val onRangeSelect: ((ChatMessageEntity) -> Unit)? = null,
    /** Tap on a combined-forward 「聊天记录」 card → open detail viewer. */
    private val onForwardRecordClick: ((ChatMessageEntity, ChatForwardRecord) -> Unit)? = null,
    /** Process-scoped Hilt attachment cache (eliminates placeholder height jumps & re-fetches). */
    private val attachmentRepository: ChatAttachmentRepository? = null,
) : BaseListAdapter<ChatMessageEntity, ChatMessageAdapter.BubbleHolder>(
    keyedDiffCallback(keySelector = { it.localKey })
) {

    /**
     * localKey of a row that should flash-highlight the next time it is bound
     * (set by [flashMessage] when the target isn't currently on screen — the
     * scroll brings it in, the bind fires the flash). One-shot.
     */
    private var pendingFlashKey: String? = null

    private var selectionMode: Boolean = false
    private var selectedKeys: Set<String> = emptySet()

    /**
     * Update multi-select visual state with targeted partial payloads so
     * toggling one checkbox animates smoothly at 120fps without rebinding
     * images, stickers, or text spans.
     */
    fun updateSelection(active: Boolean, selected: Set<String>) {
        val modeChanged = selectionMode != active
        val oldSelected = selectedKeys
        selectionMode = active
        selectedKeys = selected

        if (modeChanged) {
            if (itemCount > 0) {
                notifyItemRangeChanged(0, itemCount, PAYLOAD_SELECTION_MODE)
            }
            return
        }
        val list = currentList
        for (i in list.indices) {
            val key = list[i].localKey
            if ((key in oldSelected) != (key in selected)) {
                notifyItemChanged(i, PAYLOAD_SELECTION_TOGGLE)
            }
        }
    }

    /** Self avatar URL — set once the logged-in user's profile is known. */
    var selfAvatarUrl: String? = null
        set(value) {
            if (field == value) return
            field = value
            notifyAvatarChanged(VIEW_TYPE_SENT)
        }

    /** Peer avatar URL — set after the peer's profile fetch completes (1v1 only). */
    var peerAvatarUrl: String? = null
        set(value) {
            if (field == value) return
            field = value
            notifyAvatarChanged(VIEW_TYPE_RECEIVED)
        }

    private var cachedPalette: V3Palette? = null
    private var nameColors: IntArray? = null

    private fun palette(ctx: Context): V3Palette = cachedPalette ?: chatPalette(ctx).also { cachedPalette = it }

    /** Curated group-chat name palette; picked per sender uid for legibility. */
    private fun nameColor(ctx: Context, uid: Long): Int {
        val colors = nameColors ?: intArrayOf(
            ContextCompat.getColor(ctx, R.color.v3_blue),
            ContextCompat.getColor(ctx, R.color.v3_pink),
            ContextCompat.getColor(ctx, R.color.v3_green),
            ContextCompat.getColor(ctx, R.color.v3_purple),
            ContextCompat.getColor(ctx, R.color.v3_orange),
            ContextCompat.getColor(ctx, R.color.v3_gold),
        ).also { nameColors = it }
        val idx = ((uid % colors.size) + colors.size).toInt() % colors.size
        return colors[idx]
    }

    private fun notifyAvatarChanged(viewType: Int) {
        for (i in 0 until itemCount) {
            if (getItemViewType(i) == viewType) notifyItemChanged(i, PAYLOAD_AVATAR)
        }
    }

    /** Position of the row with [localKey] in the current list, or -1. */
    fun positionOf(localKey: String): Int = currentList.indexOfFirst { it.localKey == localKey }

    /**
     * Flash-highlight the row with [localKey] (jump-to-quoted-message feedback).
     * If its holder is attached, flash it now; otherwise arm [pendingFlashKey]
     * so the bind that happens when the caller scrolls it on screen flashes it.
     * Returns `false` when the row isn't in the list at all.
     */
    fun flashMessage(localKey: String, rv: RecyclerView): Boolean {
        val pos = positionOf(localKey)
        if (pos < 0) return false
        val holder = rv.findViewHolderForAdapterPosition(pos) as? BubbleHolder
        if (holder != null) {
            pendingFlashKey = null
            holder.flash(palette(rv.context))
        } else {
            pendingFlashKey = localKey
            // One-shot with a deadline: if the caller's scroll doesn't bind this
            // row within ~2s (user grabbed the list mid-scroll and went elsewhere),
            // drop it — otherwise the row would flash out of nowhere minutes later.
            rv.postDelayed({ if (pendingFlashKey == localKey) pendingFlashKey = null }, PENDING_FLASH_TTL_MS)
        }
        return true
    }

    override fun getDataItemViewType(item: ChatMessageEntity, position: Int): Int =
        if (item.uid == selfUid) VIEW_TYPE_SENT else VIEW_TYPE_RECEIVED

    override fun onCreateDataViewHolder(parent: ViewGroup, viewType: Int): BubbleHolder {
        val inflater = LayoutInflater.from(parent.context)
        val layoutRes = if (viewType == VIEW_TYPE_SENT) {
            R.layout.chat_bubble_sent
        } else {
            R.layout.chat_bubble_received
        }
        return BubbleHolder(
            inflater = inflater,
            parent = parent,
            layoutRes = layoutRes,
            isSent = viewType == VIEW_TYPE_SENT,
            attachmentRepository = attachmentRepository,
        )
    }

    override fun onBindViewHolder(holder: BubbleHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            super.onBindViewHolder(holder, position, payloads)
            return
        }
        val item = getItem(position)
        val palette = palette(holder.itemView.context)
        var handled = false
        for (payload in payloads) {
            when (payload) {
                PAYLOAD_SELECTION_MODE -> {
                    holder.bindSelection(
                        selectionMode = selectionMode,
                        selected = item.localKey in selectedKeys,
                        palette = palette,
                        animateModeChange = true,
                        animateCheckChange = false,
                    )
                    wireSelectionListeners(holder, item)
                    handled = true
                }
                PAYLOAD_SELECTION_TOGGLE -> {
                    holder.bindSelection(
                        selectionMode = selectionMode,
                        selected = item.localKey in selectedKeys,
                        palette = palette,
                        animateModeChange = false,
                        animateCheckChange = true,
                    )
                    wireSelectionListeners(holder, item)
                    handled = true
                }
            }
        }
        if (!handled) {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    private fun wireSelectionListeners(holder: BubbleHolder, item: ChatMessageEntity) {
        if (selectionMode) {
            holder.selectionTouchOverlay.setOnClickListener {
                onSelectionToggle?.invoke(item)
            }
            holder.selectionTouchOverlay.setOnLongClickListener { v ->
                WitHaptics.prepareLongClick(v)
                onRangeSelect?.invoke(item)
                true
            }
        } else {
            holder.selectionTouchOverlay.setOnClickListener(null)
            holder.selectionTouchOverlay.setOnLongClickListener(null)
        }
    }

    override fun onBindDataViewHolder(holder: BubbleHolder, item: ChatMessageEntity) {
        val avatarUrl = if (item.uid == selfUid) selfAvatarUrl else peerAvatarUrl
        // Chronologically-older neighbour drives the time-group boundary.
        val pos = holder.bindingAdapterPosition
        val older = if (pos != RecyclerView.NO_POSITION) currentList.getOrNull(pos + 1) else null
        val ctx = holder.itemView.context
        val palette = palette(ctx)
        // Quote accent follows the *quoted author's* identity: their name colour
        // in the public room (so the quote reads as "that person"), brand colour
        // for self / 1v1. Sent bubbles ignore this and use white-on-gradient.
        val quotedUid = item.replyToUid
        val quoteAccent = if (quotedUid != null && isGlobal && quotedUid != selfUid) {
            nameColor(ctx, quotedUid)
        } else {
            palette.primary
        }
        holder.bind(
            msg = item,
            avatarUrl = avatarUrl,
            older = older,
            isGlobal = isGlobal,
            selfUid = selfUid,
            palette = palette,
            nameColor = if (isGlobal && item.uid != selfUid) nameColor(ctx, item.uid) else 0,
            quoteAccent = quoteAccent,
            onAvatarClick = onAvatarClick,
            onQuoteClick = onQuoteClick,
            selectionMode = selectionMode,
            isSelected = item.localKey in selectedKeys,
            onForwardRecordClick = onForwardRecordClick,
        )
        wireSelectionListeners(holder, item)
        holder.itemView.setOnLongClickListener { v ->
            if (selectionMode) return@setOnLongClickListener true
            WitHaptics.prepareLongClick(v)
            onLongClick?.invoke(item)
            true
        }
        // The quote block is clickable (jump-to-original), so it owns touch events
        // over its area — forward its long-press to the row, otherwise long-pressing
        // on the quote of a reply bubble silently does nothing.
        holder.quoteView.setOnLongClickListener { v ->
            if (selectionMode) return@setOnLongClickListener true
            WitHaptics.prepareLongClick(v)
            holder.itemView.performLongClick()
        }
        if (pendingFlashKey != null && pendingFlashKey == item.localKey) {
            pendingFlashKey = null
            holder.flash(palette)
        }
    }

    class BubbleHolder(
        inflater: LayoutInflater,
        parent: ViewGroup,
        layoutRes: Int,
        private val isSent: Boolean,
        attachmentRepository: ChatAttachmentRepository? = null,
        viewerUidProvider: () -> Long = { ceui.pixiv.session.SessionManager.loggedInUid },
    ) : RecyclerView.ViewHolder(inflater.inflate(layoutRes, parent, false)) {

        private val bubble: View = itemView.findViewById(R.id.bubble)
        private val bubbleColumn: View = itemView.findViewById(R.id.bubble_column)
        private val tvContent: TextView = itemView.findViewById(R.id.tv_content)
        private val checkboxSlot: View = itemView.findViewById(R.id.checkbox_slot)
        private val checkboxCircle: View = itemView.findViewById(R.id.checkbox_circle)
        private val ivCheckboxTick: ImageView = itemView.findViewById(R.id.iv_checkbox_tick)
        private val selectionHighlight: View = itemView.findViewById(R.id.selection_highlight)
        val selectionTouchOverlay: View = itemView.findViewById(R.id.selection_touch_overlay)
        private val attachmentView = ChatAttachmentView(
            itemView.context,
            attachmentRepository,
            viewerUidProvider,
        ).also { image ->
            val container = tvContent.parent as ChatMessageBodyLayout
            val density = itemView.resources.displayMetrics.density
            container.addView(image, android.widget.FrameLayout.LayoutParams(
                (240 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = if (isSent) android.view.Gravity.END else android.view.Gravity.START })
            image.setOnLongClickListener { v ->
                WitHaptics.prepareLongClick(v)
                itemView.performLongClick()
            }
        }
        private val forwardCardView = ChatForwardCardView(itemView.context).also { card ->
            val container = tvContent.parent as ChatMessageBodyLayout
            val density = itemView.resources.displayMetrics.density
            card.visibility = View.GONE
            container.addView(card, android.widget.FrameLayout.LayoutParams(
                (248 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = if (isSent) android.view.Gravity.END else android.view.Gravity.START })
        }
        private val stickerView = ceui.pixiv.sticker.StickerImageView(itemView.context).also { image ->
            val container = tvContent.parent as ChatMessageBodyLayout
            // Keep the local 128px asset compact on high-density screens.
            val size = (64 * itemView.resources.displayMetrics.density).toInt()
            container.addView(image, container.indexOfChild(tvContent), android.widget.FrameLayout.LayoutParams(size, size).apply {
                gravity = if (isSent) android.view.Gravity.END else android.view.Gravity.START
            })
        }
        private val tvTime: TextView = itemView.findViewById(R.id.tv_time)
        private val metadata: View = itemView.findViewById(R.id.message_meta)
        private val tvTimeGroup: TextView = itemView.findViewById(R.id.tv_time_group)
        private val ivAvatar: ImageView? = itemView.findViewById(R.id.iv_avatar)
        private val tvMonogram: TextView? = itemView.findViewById(R.id.tv_monogram) // received anon
        private val tvName: TextView? = itemView.findViewById(R.id.tv_name)   // received only
        private val ivState: ImageView? = itemView.findViewById(R.id.iv_state) // sent only
        /** Exposed so the adapter can forward long-presses on the (clickable) quote to the row. */
        val quoteView: View = itemView.findViewById(R.id.quote)
        private val quote: View get() = quoteView
        private val quoteBar: View = itemView.findViewById(R.id.quote_bar)
        private val tvQuoteName: TextView = itemView.findViewById(R.id.tv_quote_name)
        private val tvQuoteText: TextView = itemView.findViewById(R.id.tv_quote_text)

        private var flashAnimator: ValueAnimator? = null

        fun bind(
            msg: ChatMessageEntity,
            avatarUrl: String?,
            older: ChatMessageEntity?,
            isGlobal: Boolean,
            selfUid: Long,
            palette: V3Palette,
            nameColor: Int,
            quoteAccent: Int,
            onAvatarClick: ((uid: Long) -> Unit)?,
            onQuoteClick: ((quotedLocalKey: String) -> Unit)?,
            selectionMode: Boolean = false,
            isSelected: Boolean = false,
            onForwardRecordClick: ((ChatMessageEntity, ChatForwardRecord) -> Unit)? = null,
        ) {
            val ctx = itemView.context
            val d = ctx.resources.displayMetrics.density
            val text = msg.text.orEmpty()

            // A recycled holder may still be mid-flash from a jump-to-quote.
            cancelFlash()

            val forwardRecord = if (msg.stickerId == null) ChatForwardRecordCodec.card(msg) else null

            // Content: cap bubble width at ~70% of the screen (narrow phones →
            // tablets stay balanced), render pure-emoji messages jumbo & bubble-
            // less, linkify URLs, and render combined-forward bundles as V3 cards
            // (even when the combined message carries bundled photo attachments).
            val showAttachment = msg.hasAttachment && forwardRecord == null
            val showPlainText = msg.stickerId == null && !showAttachment && forwardRecord == null
            tvContent.text = if (showPlainText) text else ""
            tvContent.visibility = if (showPlainText) View.VISIBLE else View.GONE
            attachmentView.bind(msg.takeIf { showAttachment })
            if (forwardRecord != null) {
                forwardCardView.visibility = View.VISIBLE
                forwardCardView.bind(forwardRecord, palette)
            } else {
                forwardCardView.visibility = View.GONE
            }
            stickerView.visibility = if (msg.stickerId != null) View.VISIBLE else View.GONE
            if (msg.stickerId != null) {
                val isShaftChan = ceui.pixiv.sticker.StickerCatalog.isShaftChanStickerId(msg.stickerId)
                val targetPx = ((if (isShaftChan) 136 else 64) * d).toInt()
                val lp = stickerView.layoutParams
                if (lp.width != targetPx || lp.height != targetPx) {
                    lp.width = targetPx
                    lp.height = targetPx
                    stickerView.layoutParams = lp
                }
                stickerView.bind(msg.stickerId, resourceSize = if (isShaftChan) 512 else 128)
            } else {
                stickerView.bind(null)
            }
            stickerView.setOnLongClickListener { v ->
                WitHaptics.prepareLongClick(v)
                itemView.performLongClick()
            }
            val contentMax = (ctx.resources.displayMetrics.widthPixels * BUBBLE_WIDTH_RATIO).toInt()
            tvContent.maxWidth = contentMax
            // A quoted message forces the bubble chrome even for pure-emoji text —
            // the quote block needs a surface to sit on.
            val jumbo = showPlainText && !msg.isReply && isJumboEmoji(text)
            val bareContent = msg.stickerId != null || showAttachment || jumbo
            val cardSurface = forwardRecord != null
            tvContent.setTextColor(if (isSent && !bareContent && !cardSurface) Color.WHITE
                else ContextCompat.getColor(ctx, R.color.v3_text_1))
            tvTime.setTextColor(if (isSent && !bareContent && !cardSurface) 0xD9FFFFFF.toInt()
                else ContextCompat.getColor(ctx, R.color.v3_text_2))
            if (bareContent) {
                metadata.setBackgroundResource(R.drawable.bg_chat_time_chip)
                metadata.setPadding((4 * d).toInt(), (2 * d).toInt(), (4 * d).toInt(), (2 * d).toInt())
            } else {
                metadata.background = null
                metadata.setPadding(0, 0, 0, 0)
            }
            bindQuote(msg, selfUid, palette, quoteAccent, contentMax, d, onQuoteClick, cardSurface)
            tvContent.bindChatLinks(itemView, showPlainText && !jumbo, if (isSent) Color.WHITE else palette.primary)
            tvContent.setTextSize(
                TypedValue.COMPLEX_UNIT_SP, if (jumbo) JUMBO_TEXT_SP else NORMAL_TEXT_SP,
            )

            tvTime.text = clock(msg.ts)

            // Time-group chip above the first message of a new time cluster.
            val showTimeGroup = older == null || isNewTimeGroup(older.ts, msg.ts)
            if (showTimeGroup) {
                tvTimeGroup.visibility = View.VISIBLE
                tvTimeGroup.text = timeGroupLabel(ctx, msg.ts)
            } else {
                tvTimeGroup.visibility = View.GONE
            }

            // Slack/Discord-style grouping: avatar + sender name render only on
            // the first message of a same-sender run (or right after a time
            // separator) — and the rhythm follows suit: tight gap inside a run,
            // wider gap between runs.
            val isGroupStart = showTimeGroup || older == null || older.uid != msg.uid
            val topGapDp = when {
                showTimeGroup -> 4
                isGroupStart -> 12
                else -> 2
            }
            itemView.updatePadding(top = (topGapDp * d).toInt(), bottom = (2 * d).toInt())

            val padH = (14 * d).toInt()
            val padV = if (cardSurface) (12 * d).toInt() else (9 * d).toInt()
            bubble.elevation = if (bareContent) 0f else d

            if (cardSurface) {
                bubble.setPadding(padH, padV, padH, (10 * d).toInt())
                val radii = if (isSent) {
                    floatArrayOf(18 * d, 18 * d, 6 * d, 6 * d, 18 * d, 18 * d, 18 * d, 18 * d)
                } else {
                    floatArrayOf(6 * d, 6 * d, 18 * d, 18 * d, 18 * d, 18 * d, 18 * d, 18 * d)
                }
                val bg = GradientDrawable().apply {
                    cornerRadii = radii
                    setColor(palette.cardFill)
                    val strokeW = maxOf(1, ((if (isSent) 1.2f else 0.75f) * d).toInt())
                    setStroke(strokeW, if (isSent) palette.alpha30 else palette.cardHairline)
                }
                val mask = GradientDrawable().apply {
                    cornerRadii = radii
                    setColor(Color.WHITE)
                }
                bubble.background = RippleDrawable(
                    ColorStateList.valueOf(palette.alpha15),
                    bg,
                    mask,
                )
                bubble.alpha = if (isSent && msg.state == SendState.Sending) 0.6f else 1f
                if (isSent) {
                    ivState?.visibility = if (msg.state == SendState.Failed) View.VISIBLE else View.GONE
                } else {
                    bindReceivedName(tvName, msg, isGroupStart, isGlobal, nameColor)
                }
                bubble.isClickable = true
                bubble.setOnClickListener { v ->
                    WitHaptics.selection(v)
                    onForwardRecordClick?.invoke(msg, forwardRecord!!)
                }
                bubble.setOnLongClickListener { v ->
                    WitHaptics.prepareLongClick(v)
                    itemView.performLongClick()
                }
            } else {
                bubble.setOnClickListener(null)
                bubble.setOnLongClickListener(null)
                bubble.isClickable = false
                bubble.isLongClickable = false
                if (isSent) {
                    if (bareContent) {
                        bubble.background = null
                        bubble.setPadding(0, 0, 0, 0)
                    } else {
                        bubble.setPadding(padH, padV, padH, padV)
                        // Brand gradient bubble (primary → +40° hue), tail top-right.
                        bubble.background = GradientDrawable(
                            GradientDrawable.Orientation.TL_BR,
                            intArrayOf(palette.primary, palette.scrollProgressMid),
                        ).apply {
                            cornerRadii = floatArrayOf(
                                18 * d, 18 * d, 6 * d, 6 * d, 18 * d, 18 * d, 18 * d, 18 * d,
                            )
                        }
                    }
                    // Optimistic rows fade until the WS echo confirms; failed rows
                    // surface a red marker (retry is a future affordance).
                    bubble.alpha = if (msg.state == SendState.Sending) 0.6f else 1f
                    ivState?.visibility = if (msg.state == SendState.Failed) View.VISIBLE else View.GONE
                } else {
                    if (bareContent) {
                        bubble.background = null
                        bubble.setPadding(0, 0, 0, 0)
                    } else {
                        bubble.setPadding(padH, padV, padH, padV)
                        bubble.setBackgroundResource(R.drawable.bg_chat_bubble_received)
                    }
                    bubble.alpha = 1f
                    bindReceivedName(tvName, msg, isGroupStart, isGlobal, nameColor)
                }
            }

            // Avatar (+ anon monogram) shows at a group start; otherwise the
            // slot stays as an INVISIBLE spacer so grouped bubbles keep indent.
            ivAvatar?.let { iv ->
                if (isGroupStart) {
                    iv.visibility = View.VISIBLE
                    bindAvatar(iv, tvMonogram, avatarUrl, nameColor, msg.displayName)
                    iv.setOnClickListener(
                        onAvatarClick?.let { cb -> View.OnClickListener { cb(msg.uid) } }
                    )
                    iv.isClickable = onAvatarClick != null
                } else {
                    iv.visibility = View.INVISIBLE
                    tvMonogram?.visibility = View.GONE
                    iv.setOnClickListener(null)
                    iv.isClickable = false
                }
            }

            bindSelection(
                selectionMode = selectionMode,
                selected = isSelected,
                palette = palette,
                animateModeChange = false,
                animateCheckChange = false,
            )
        }

        private fun bindReceivedName(
            nameView: TextView?,
            msg: ChatMessageEntity,
            isGroupStart: Boolean,
            isGlobal: Boolean,
            nameColor: Int,
        ) {
            nameView ?: return
            val name = msg.displayName?.takeIf { it.isNotBlank() }
            if (isGroupStart && isGlobal && name != null) {
                nameView.visibility = View.VISIBLE
                nameView.text = name
                nameView.setTextColor(nameColor)
            } else {
                nameView.visibility = View.GONE
            }
        }

        fun bindSelection(
            selectionMode: Boolean,
            selected: Boolean,
            palette: V3Palette,
            animateModeChange: Boolean,
            animateCheckChange: Boolean,
        ) {
            val ctx = itemView.context
            val d = ctx.resources.displayMetrics.density
            val animationsOn = areAnimationsEnabled(ctx)

            selectionTouchOverlay.visibility = if (selectionMode) View.VISIBLE else View.GONE

            // Preserve bubble breathing room when the 34dp left checkbox column slides in.
            val sideMarginPx = ((if (selectionMode) 22 else 56) * d).toInt()
            bubbleColumn.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                if (isSent) {
                    if (marginStart != sideMarginPx) marginStart = sideMarginPx
                } else {
                    if (marginEnd != sideMarginPx) marginEnd = sideMarginPx
                }
            }

            if (selectionMode) {
                if (checkboxSlot.visibility != View.VISIBLE) {
                    checkboxSlot.visibility = View.VISIBLE
                    if (animateModeChange && animationsOn) {
                        checkboxSlot.animate().cancel()
                        checkboxSlot.alpha = 0f
                        checkboxSlot.translationX = -12f * d
                        checkboxSlot.animate()
                            .alpha(1f)
                            .translationX(0f)
                            .setDuration(190L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    } else {
                        checkboxSlot.alpha = 1f
                        checkboxSlot.translationX = 0f
                    }
                }
                if (selected) {
                    checkboxCircle.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(palette.primary)
                    }
                    ivCheckboxTick.visibility = View.VISIBLE
                    ivCheckboxTick.imageTintList = ColorStateList.valueOf(palette.onPrimary)
                    if (animateCheckChange && animationsOn) {
                        checkboxCircle.animate().cancel()
                        checkboxCircle.scaleX = 0.72f
                        checkboxCircle.scaleY = 0.72f
                        checkboxCircle.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(220L)
                            .setInterpolator(OvershootInterpolator(2.2f))
                            .start()
                    } else {
                        checkboxCircle.scaleX = 1f
                        checkboxCircle.scaleY = 1f
                    }
                } else {
                    val strokePx = maxOf(2, (1.8f * d).toInt())
                    checkboxCircle.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(V3Palette.withAlpha(palette.cardFill, 0.75f))
                        setStroke(strokePx, ContextCompat.getColor(ctx, R.color.v3_border_1))
                    }
                    ivCheckboxTick.visibility = View.GONE
                    checkboxCircle.animate().cancel()
                    checkboxCircle.scaleX = 1f
                    checkboxCircle.scaleY = 1f
                }

                // Tinted rounded row backdrop for selected messages (allocate only when needed)
                if (selected) {
                    selectionHighlight.background = GradientDrawable().apply {
                        cornerRadius = 14f * d
                        setColor(V3Palette.withAlpha(palette.primary, if (palette.isDark) 0.14f else 0.08f))
                    }
                    selectionHighlight.visibility = View.VISIBLE
                    if (animateCheckChange && animationsOn) {
                        selectionHighlight.animate().cancel()
                        selectionHighlight.animate()
                            .alpha(1f)
                            .setDuration(150L)
                            .start()
                    } else {
                        selectionHighlight.alpha = 1f
                    }
                } else if (selectionHighlight.visibility == View.VISIBLE) {
                    if (animateCheckChange && animationsOn) {
                        selectionHighlight.animate().cancel()
                        selectionHighlight.animate()
                            .alpha(0f)
                            .setDuration(130L)
                            .withEndAction { selectionHighlight.visibility = View.GONE }
                            .start()
                    } else {
                        selectionHighlight.alpha = 0f
                        selectionHighlight.visibility = View.GONE
                    }
                }
            } else {
                checkboxSlot.animate().cancel()
                checkboxSlot.visibility = View.GONE
                checkboxSlot.alpha = 1f
                checkboxSlot.translationX = 0f
                selectionHighlight.animate().cancel()
                selectionHighlight.alpha = 0f
                selectionHighlight.visibility = View.GONE
            }
        }

        /**
         * Quote block at the top of the bubble when [msg] is a reply.
         *
         *  - Sent (gradient) bubble: white 22% tonal container, white bar, white
         *    name, white 85% excerpt — everything stays on the brand gradient.
         *  - Received bubble: [quoteAccent] 8% fill + 15% hairline (one step
         *    lighter than the bubble's own surface), bar + name in the accent,
         *    excerpt in `v3_text_2`.
         *
         * Corner radius 12dp — one step in from the 18dp bubble so it reads as
         * a layer *inside* the bubble rather than a second bubble.
         */
        private fun bindQuote(
            msg: ChatMessageEntity,
            selfUid: Long,
            palette: V3Palette,
            quoteAccent: Int,
            contentMax: Int,
            d: Float,
            onQuoteClick: ((quotedLocalKey: String) -> Unit)?,
            cardSurface: Boolean,
        ) {
            val quotedKey = msg.replyToCmid
            if (quotedKey == null) {
                quote.visibility = View.GONE
                quote.setOnClickListener(null)
                return
            }
            val ctx = itemView.context
            quote.visibility = View.VISIBLE

            val name = when {
                msg.replyToUid == selfUid -> ctx.getString(R.string.chat_self_label)
                !msg.replyToDisplayName.isNullOrBlank() -> msg.replyToDisplayName
                else -> "匿名_${msg.replyToUid}"   // server's anonymous-name convention
            }
            tvQuoteName.text = name
            val excerpt = msg.replyToText?.let(ChatForwardRecordCodec::displaySummary)
            val unavailable = excerpt == null
            tvQuoteText.text = if (unavailable) ctx.getString(R.string.chat_reply_unavailable)
                               else excerpt!!.replace('\n', ' ')

            // Keep the quote inside the bubble's width cap: 10+12 padding, 3 bar, 9 gap.
            val innerMax = contentMax - (34 * d).toInt()
            tvQuoteName.maxWidth = innerMax
            tvQuoteText.maxWidth = innerMax

            val radius = 12 * d
            val fill: Int
            val stroke: Int
            val barColor: Int
            val nameColor: Int
            val textColor: Int
            // Sticker replies and forward-record cards have no gradient underneath: use tonal quote style.
            if (isSent && msg.stickerId == null && !cardSurface) {
                fill = 0x38FFFFFF
                stroke = 0
                barColor = Color.WHITE
                nameColor = Color.WHITE
                textColor = 0xD9FFFFFF.toInt()
            } else {
                fill = V3Palette.withAlpha(quoteAccent, if (palette.isDark) 0.14f else 0.08f)
                stroke = V3Palette.withAlpha(quoteAccent, 0.15f)
                barColor = quoteAccent
                nameColor = quoteAccent
                textColor = ContextCompat.getColor(ctx, R.color.v3_text_2)
            }
            val container = GradientDrawable().apply {
                cornerRadius = radius
                setColor(fill)
                if (stroke != 0) setStroke(maxOf(1, (0.5f * d).toInt()), stroke)
            }
            // Ripple clipped to the rounded container so the tap reads as "this block".
            val rippleColor = if (isSent) 0x33FFFFFF else V3Palette.withAlpha(quoteAccent, 0.16f)
            quote.background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(rippleColor),
                container,
                GradientDrawable().apply { cornerRadius = radius; setColor(Color.WHITE) },
            )
            quoteBar.background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(barColor)
            }
            tvQuoteName.setTextColor(nameColor)
            tvQuoteText.setTextColor(textColor)
            tvQuoteText.alpha = if (unavailable) 0.7f else 1f

            if (onQuoteClick != null && !unavailable) {
                quote.isClickable = true
                quote.setOnClickListener { onQuoteClick(quotedKey) }
            } else {
                quote.isClickable = false
                quote.setOnClickListener(null)
            }
        }

        /** Row-wide tonal flash (brand 18% → 0 over ~900ms) used by jump-to-quote. */
        fun flash(palette: V3Palette) {
            cancelFlash()
            val color = V3Palette.withAlpha(palette.primary, 0.18f)
            val bg = ColorDrawable(color)
            itemView.background = bg
            flashAnimator = ValueAnimator.ofInt(255, 0).apply {
                duration = 900L
                startDelay = 150L
                interpolator = DecelerateInterpolator()
                addUpdateListener { bg.alpha = it.animatedValue as Int }
                doOnEndOrCancel { itemView.background = null; flashAnimator = null }
                start()
            }
        }

        private fun cancelFlash() {
            flashAnimator?.cancel()
            flashAnimator = null
            itemView.background = null
        }

        private fun ValueAnimator.doOnEndOrCancel(block: () -> Unit) {
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) = block()
                override fun onAnimationCancel(animation: android.animation.Animator) = block()
            })
        }

        private fun bindAvatar(
            iv: ImageView,
            monogram: TextView?,
            avatarUrl: String?,
            nameColor: Int,
            name: String?,
        ) {
            if (avatarUrl.isNullOrBlank()) {
                Glide.with(iv).clear(iv)
                if (nameColor != 0) {
                    // Anonymous public-room user: solid identity colour + white
                    // monogram instead of an empty grey circle.
                    iv.setImageDrawable(ColorDrawable(nameColor))
                    monogram?.apply {
                        visibility = View.VISIBLE
                        text = monogramOf(name)
                    }
                } else {
                    iv.setImageResource(R.drawable.chat_avatar_placeholder)
                    monogram?.visibility = View.GONE
                }
                return
            }
            monogram?.visibility = View.GONE
            Glide.with(iv)
                .load(GlideUrlChild(avatarUrl))
                .placeholder(R.drawable.chat_avatar_placeholder)
                .into(iv)
        }
    }

    companion object {
        const val VIEW_TYPE_SENT = 0
        const val VIEW_TYPE_RECEIVED = 1
        private const val PAYLOAD_AVATAR = "avatar"
        private const val PAYLOAD_SELECTION_MODE = "selection_mode"
        private const val PAYLOAD_SELECTION_TOGGLE = "selection_toggle"
        private const val PENDING_FLASH_TTL_MS = 2_000L

        private fun areAnimationsEnabled(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ValueAnimator.areAnimatorsEnabled()
            } else {
                Settings.Global.getFloat(
                    context.contentResolver,
                    Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                ) != 0f
            }

        /** Below this gap, consecutive messages share one time group. */
        private const val TIME_GROUP_GAP_MS = 5 * 60 * 1000L

        /** Bubble text is capped at this fraction of the screen width. */
        private const val BUBBLE_WIDTH_RATIO = 0.70

        private const val JUMBO_TEXT_SP = 40f
        private const val NORMAL_TEXT_SP = 15f

        /** First grapheme of a display name, for the anonymous-avatar monogram. */
        private fun monogramOf(name: String?): String {
            if (name.isNullOrBlank()) return "?"
            return String(Character.toChars(name.codePointAt(0)))
        }

        /**
         * True when a message is 1–3 emoji and nothing else — rendered jumbo &
         * bubble-less (iMessage/Telegram style). Modifiers (ZWJ, variation
         * selectors, skin tones, keycap, regional indicators) and whitespace
         * are tolerated; any real text disqualifies it.
         */
        private fun isJumboEmoji(raw: String): Boolean {
            val s = raw.trim()
            if (s.isEmpty() || s.length > 24) return false
            var i = 0
            var hasEmoji = false
            while (i < s.length) {
                val cp = s.codePointAt(i)
                i += Character.charCount(cp)
                when {
                    isEmojiScalar(cp) -> hasEmoji = true
                    cp in 0x1F1E6..0x1F1FF -> hasEmoji = true                 // regional indicators
                    cp == 0x200D || cp == 0xFE0F || cp == 0xFE0E || cp == 0x20E3 -> Unit
                    cp in 0x1F3FB..0x1F3FF -> Unit                            // skin-tone modifiers
                    Character.isWhitespace(cp) -> Unit
                    else -> return false
                }
            }
            return hasEmoji && graphemeCount(s) in 1..3
        }

        private fun isEmojiScalar(cp: Int): Boolean =
            cp in 0x1F300..0x1FAFF ||
                cp in 0x1F000..0x1F0FF ||
                cp in 0x2600..0x27BF ||
                cp in 0x2B00..0x2BFF ||
                cp in 0x231A..0x231B ||
                cp in 0x23E9..0x23FA ||
                cp == 0x24C2 ||
                cp in 0x25AA..0x25FF ||
                cp in 0x2934..0x2935

        private fun graphemeCount(s: String): Int {
            val it = BreakIterator.getCharacterInstance()
            it.setText(s)
            var count = 0
            while (it.next() != BreakIterator.DONE) count++
            return count
        }

        private fun isNewTimeGroup(olderTs: Long, ts: Long): Boolean =
            ts - olderTs > TIME_GROUP_GAP_MS || !sameDay(olderTs, ts)

        private fun clock(ts: Long): String =
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ts))

        private fun sameDay(a: Long, b: Long): Boolean {
            val ca = Calendar.getInstance().apply { timeInMillis = a }
            val cb = Calendar.getInstance().apply { timeInMillis = b }
            return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) &&
                ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
        }

        private fun timeGroupLabel(ctx: Context, ts: Long): String {
            val now = Calendar.getInstance()
            val cal = Calendar.getInstance().apply { timeInMillis = ts }
            val clock = clock(ts)
            val yesterday = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
            return when {
                sameDay(ts, now.timeInMillis) ->
                    "${ctx.getString(R.string.timeline_today)} $clock"
                sameDay(ts, yesterday.timeInMillis) ->
                    "${ctx.getString(R.string.timeline_yesterday)} $clock"
                cal.get(Calendar.YEAR) == now.get(Calendar.YEAR) ->
                    SimpleDateFormat("M/d HH:mm", Locale.getDefault()).format(Date(ts))
                else ->
                    SimpleDateFormat("yyyy/M/d HH:mm", Locale.getDefault()).format(Date(ts))
            }
        }
    }
}

/**
 * The chat screen's V3 palette: brand colour from [Shaft.getThemeColor] (NOT
 * `?attr/colorPrimary` — this screen overlays a full Material3 theme for its
 * StateLayout, which shadows colorPrimary; see NavExt) + current night mode.
 * Shared by the bubble adapter and the composer's reply strip so both paint
 * the same accent.
 */
internal fun chatPalette(ctx: Context): V3Palette {
    val isDark = (ctx.resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    val settings = Shaft.sSettings
    val brand = if (!ceui.pixiv.ui.settings.CustomThemeColor.isActive() &&
        settings != null &&
        settings.themeIndex == ceui.pixiv.ui.settings.ThemeColorCatalog.INDEX_SNOW_WHITE
    ) {
        ContextCompat.getColor(ctx, R.color.white_theme_accent)
    } else {
        runCatching { Color.parseColor(Shaft.getThemeColor()) }
            .getOrDefault(ContextCompat.getColor(ctx, R.color.v3_purple))
    }
    return V3Palette(brand, isDark)
}
