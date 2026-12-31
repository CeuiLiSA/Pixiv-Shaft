package ceui.pixiv.chat.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.toDrawable
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.activities.UActivity
import ceui.lisa.databinding.ChatFragmentForwardDetailBinding
import ceui.lisa.utils.GlideUrlChild
import ceui.lisa.utils.Params
import ceui.pixiv.api.Client
import ceui.pixiv.chat.api.ShaftChatGateway
import ceui.pixiv.chat.base.launchSuspend
import ceui.pixiv.chat.base.setupToolbar
import ceui.pixiv.chat.base.viewBinding
import ceui.pixiv.chat.data.ChatMessageEntity
import ceui.pixiv.chat.data.SendState
import ceui.pixiv.chat.forward.ChatForwardAttachmentRef
import ceui.pixiv.chat.forward.ChatForwardItem
import ceui.pixiv.chat.forward.ChatForwardManager
import ceui.pixiv.chat.forward.ChatForwardRecord
import ceui.pixiv.chat.forward.ChatForwardRecordCodec
import ceui.pixiv.chat.forward.ChatRecordRepository
import ceui.pixiv.chat.forward.ForwardSource
import ceui.pixiv.chat.forward.ForwardTarget
import ceui.pixiv.plaza.PlazaImage
import ceui.pixiv.plaza.ui.PlazaMediaUrl
import ceui.pixiv.session.SessionManager
import ceui.pixiv.sticker.StickerCatalog
import ceui.pixiv.sticker.StickerImageView
import ceui.pixiv.ui.common.ToolbarThemeColors
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.websocket.WebSocketState
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.shape.ShapeAppearanceModel
import com.hjq.toast.Toaster
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * WeChat-exact combined chat-record detail viewer ("聊天记录详情页"), built in V3:
 *  - Normal top-to-bottom chronological reading order (oldest -> newest)
 *  - Centered date-span header (`2026-12-30 ~ 2026-12-31`)
 *  - Toolbar top-right `转发` pill forwards the entire record to 1..9 chats
 *  - Per-sender colored monogram / avatar (with partial payload avatar updates), display name, timestamp
 *  - Renders text (linkified), quotes, stickers, clickable Pixiv illust badges, interactive photo albums
 *    (with graceful fallback when a cross-DM private attachment is inaccessible), and nested clickable
 *    「聊天记录」 cards that drill down via the activity back stack
 *  - Long-press any item to open V3 `MessageActionsSheet` (Copy / Forward single item)
 */
@AndroidEntryPoint
class ChatForwardDetailFragment : Fragment(R.layout.chat_fragment_forward_detail), ForwardPreviewHost {

    @Inject lateinit var gateway: ShaftChatGateway

    @Inject lateinit var forwardManager: ChatForwardManager

    @Inject lateinit var attachmentRepository: ChatAttachmentRepository

    private val binding by viewBinding(ChatFragmentForwardDetailBinding::bind)

    private val detailViewModel: DetailForwardStateViewModel by viewModels()

    private val path: IntArray by lazy { arguments?.getIntArray(ARG_PATH) ?: intArrayOf() }

    private val record: ChatForwardRecord? by lazy {
        ChatForwardRecordCodec.fromJson(arguments?.getString(ARG_RECORD_JSON))
    }

    private val recordOwnerUid: Long by lazy {
        arguments?.getLong(ARG_RECORD_OWNER_UID, 0L) ?: 0L
    }

    private val recordMessageRef: String? by lazy {
        arguments?.getString(ARG_RECORD_MESSAGE_REF)?.takeIf { it.isNotBlank() }
    }

    private val avatarUrls = HashMap<Long, String?>()
    private var bundledPhotosDeferred: CompletableDeferred<List<PlazaImage>>? = null

    private suspend fun loadBundledPhotos(): List<PlazaImage> {
        val owner = recordOwnerUid
        val ref = recordMessageRef ?: return emptyList()
        if (owner <= 0L) return emptyList()
        val existing = bundledPhotosDeferred
        if (existing != null) return existing.await()
        val created = CompletableDeferred<List<PlazaImage>>()
        bundledPhotosDeferred = created
        return try {
            val viewer = SessionManager.loggedInUid
            val loaded = if (viewer > 0L) {
                attachmentRepository.loadPhotos(viewer, owner, ref)
            } else {
                ChatImageViewer.images(owner, ref).take(9)
            }
            created.complete(loaded)
            loaded
        } catch (e: CancellationException) {
            bundledPhotosDeferred = null
            created.cancel(e)
            throw e
        } catch (_: Exception) {
            bundledPhotosDeferred = null
            created.complete(emptyList())
            emptyList()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (childFragmentManager.discardOrphanedForwardDialogs(detailViewModel.pending != null)) {
            Toaster.showShort(getString(R.string.chat_forward_interrupted))
        }
        setupToolbar(title = record?.title ?: getString(R.string.chat_forward_record_badge), showBack = true)
        viewLifecycleOwner.lifecycleScope.launch {
            gateway.accountUids.collect { uid ->
                if (uid != detailViewModel.viewer) {
                    detailViewModel.pending = null
                    detailViewModel.targets = emptyList()
                    activity?.finish()
                }
            }
        }
        launchSuspend { observeForwardResults(forwardManager, binding.root) }
        loadRecord(view)
    }

    private fun loadRecord(view: View) {
        binding.recordStatus.apply {
            isVisible = true
            isEnabled = false
            setText(R.string.chat_state_loading_default)
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val data = try {
                detailViewModel.resolve(checkNotNull(record), path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                binding.recordStatus.apply {
                    if (e.recordUnavailable()) {
                        setText(R.string.chat_forward_source_gone)
                        setOnClickListener(null)
                    } else {
                        isEnabled = true
                        setText(R.string.chat_forward_load_retry)
                        setOnClickListener { loadRecord(view) }
                    }
                }
                return@launch
            }
            binding.recordStatus.isVisible = false
            showRecord(view, data)
        }
    }

    private fun showRecord(view: View, data: ChatForwardRecord) {
        setupToolbar(title = data.title, showBack = true)
        view.findViewById<TextView>(R.id.toolbar_subtitle)?.apply {
            isVisible = true
            text = getString(R.string.chat_forward_record_count, data.totalCount)
        }
        setupForwardWholeRecordAction(view, data)
        setupFragmentResults(data)

        val palette = chatPalette(requireContext())
        val adapter = DetailAdapter(
            palette = palette,
            rows = detailRows(data),
            avatarProvider = { uid -> avatarUrls[uid] },
            recordOwnerUid = recordOwnerUid,
            recordMessageRef = recordMessageRef,
            bundledPhotosLoader = if (recordOwnerUid > 0L && recordMessageRef != null) ::loadBundledPhotos else null,
            attachmentRepository = attachmentRepository,
            onAvatarClick = { uid -> openUserProfile(uid) },
            onIllustClick = { id -> context?.let { openIllust(it, id) } },
            onNestedRecordClick = { index -> openNestedRecord(index) },
            onItemLongClick = { index, item -> showItemActions(index, item) },
        )

        binding.recyclerView.apply {
            layoutManager = LinearLayoutManager(requireContext())
            this.adapter = adapter
            itemAnimator = null
        }

        val baseBottom = binding.recyclerView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.recyclerView) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            v.updatePadding(bottom = baseBottom + bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.recyclerView)

        prefetchSenderAvatars(data, adapter)
    }

    private fun setupForwardWholeRecordAction(root: View, data: ChatForwardRecord) {
        val ctx = requireContext()
        val hostContext = activity ?: ctx
        val onBar = ToolbarThemeColors.foreground(hostContext)
        root.findViewById<TextView>(R.id.toolbar_end_action)?.apply {
            isVisible = true
            text = getString(R.string.chat_action_forward)
            typeface = ctx.v3Font(600)
            setTextColor(onBar)
            background = RippleDrawable(
                ColorStateList.valueOf(V3Palette.withAlpha(onBar, 0.22f)),
                GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(V3Palette.withAlpha(onBar, 0.16f))
                },
                GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.WHITE)
                },
            )
            setOnClickListener { v ->
                WitHaptics.selection(v)
                startForwardWholeRecord(data)
            }
        }
    }

    private fun showItemActions(index: Int, item: ChatForwardItem) {
        val preview = when {
            item.nestedRecord != null -> "${getString(R.string.chat_forward_record_prefix)} ${item.nestedRecord.title}"
            item.hasPhotoAttachment -> getString(R.string.chat_image_message)
            item.stickerId != null -> getString(R.string.sticker_message)
            else -> item.text
        }
        MessageActionsSheet.newInstance(
            localKey = index.toString(),
            content = preview,
            sender = item.displayName,
            canReply = false,
            canForward = true,
            showMultiSelect = false,
            showDelete = false,
        ).show(childFragmentManager, MessageActionsSheet.TAG)
    }

    private fun startForwardWholeRecord(data: ChatForwardRecord) {
        if (gateway.state.value !is WebSocketState.Connected) {
            Toaster.showShort(getString(R.string.chat_forward_not_connected))
            return
        }
        detailViewModel.pending = DetailPendingForward.WholeRecord(data)
        ChatForwardTargetSheet.newInstance(
            modeBadge = getString(R.string.chat_forward_record_badge),
            currentRoom = "",
        ).show(childFragmentManager, ChatForwardTargetSheet.FRAGMENT_TAG)
    }

    private fun startForwardSingleItem(index: Int, item: ChatForwardItem) {
        if (gateway.state.value !is WebSocketState.Connected) {
            Toaster.showShort(getString(R.string.chat_forward_not_connected))
            return
        }
        detailViewModel.pending = DetailPendingForward.SingleItem(item, index)
        ChatForwardTargetSheet.newInstance(
            modeBadge = getString(R.string.chat_forward_single_badge),
            currentRoom = "",
        ).show(childFragmentManager, ChatForwardTargetSheet.FRAGMENT_TAG)
    }

    private fun setupFragmentResults(data: ChatForwardRecord) {
        childFragmentManager.setFragmentResultListener(
            MessageActionsSheet.REQUEST_KEY,
            viewLifecycleOwner,
        ) { _, bundle ->
            val action = bundle.getString(MessageActionsSheet.RESULT_ACTION) ?: return@setFragmentResultListener
            val idx = bundle.getString(MessageActionsSheet.RESULT_LOCAL_KEY)?.toIntOrNull()
                ?: return@setFragmentResultListener
            val item = data.items.getOrNull(idx) ?: return@setFragmentResultListener
            when (action) {
                MessageActionsSheet.ACTION_COPY -> copyItem(item)
                MessageActionsSheet.ACTION_FORWARD -> startForwardSingleItem(idx, item)
            }
        }

        childFragmentManager.setFragmentResultListener(
            ChatForwardTargetSheet.REQUEST_KEY,
            viewLifecycleOwner,
        ) { _, bundle ->
            val pending = detailViewModel.pending ?: return@setFragmentResultListener
            val targets = ChatForwardTargetSheet.parseTargets(
                bundle,
                globalFallbackTitle = getString(R.string.chat_room_global_title),
            )
            if (targets.isEmpty()) return@setFragmentResultListener
            detailViewModel.targets = targets
            showConfirmDialog(pending, targets)
        }

        childFragmentManager.setFragmentResultListener(
            ChatForwardConfirmDialog.REQUEST_KEY,
            viewLifecycleOwner,
        ) { _, bundle ->
            val pending = detailViewModel.pending ?: return@setFragmentResultListener
            val targets = detailViewModel.targets
            detailViewModel.pending = null
            detailViewModel.targets = emptyList()
            if (targets.isEmpty()) return@setFragmentResultListener
            val comment = bundle.getString(ChatForwardConfirmDialog.RESULT_COMMENT)
            (childFragmentManager.findFragmentByTag(ChatForwardTargetSheet.FRAGMENT_TAG) as? ChatForwardTargetSheet)?.dismiss()
            val selfUid = detailViewModel.viewer
            if (selfUid <= 0L || SessionManager.loggedInUid != selfUid) return@setFragmentResultListener
            val sourcePath = if (pending is DetailPendingForward.SingleItem) path + pending.index else path
            forwardManager.forwardFromRecord(
                targets = targets,
                source = ForwardSource(recordOwnerUid, recordMessageRef, record?.recordId),
                path = sourcePath.toList(),
                selfUid = selfUid,
                comment = comment,
                prefix = getString(R.string.chat_forward_record_prefix),
            )
        }
    }

    override fun forwardPreviewAdapter(): RecyclerView.Adapter<*>? {
        val pending = detailViewModel.pending ?: return null
        val data = when (pending) {
            is DetailPendingForward.WholeRecord -> pending.record
            is DetailPendingForward.SingleItem -> ChatForwardRecord("", 1, items = listOf(pending.item.copy(quote = null)))
        }
        return previewAdapter(requireContext(), data, recordOwnerUid, recordMessageRef, ::loadBundledPhotos) { index ->
            openNestedRecord((pending as? DetailPendingForward.SingleItem)?.index ?: index)
        }
    }

    private fun showConfirmDialog(
        pending: DetailPendingForward,
        targets: List<ForwardTarget>,
    ) {
        val previewBadge: String
        val previewLines: List<String>
        val totalCount: Int
        when (pending) {
            is DetailPendingForward.WholeRecord -> {
                previewBadge = "${getString(R.string.chat_forward_record_prefix)} ${pending.record.title}"
                previewLines = pending.record.previewLines(
                    maxLines = 4,
                    imagePlaceholder = getString(R.string.chat_image_message),
                    stickerPlaceholder = getString(R.string.sticker_message),
                    recordPrefix = getString(R.string.chat_forward_record_prefix),
                )
                totalCount = pending.record.totalCount
            }
            is DetailPendingForward.SingleItem -> {
                val item = pending.item
                val nested = item.nestedRecord
                if (nested != null) {
                    previewBadge = "${getString(R.string.chat_forward_record_prefix)} ${nested.title}"
                    previewLines = nested.previewLines(
                        maxLines = 4,
                        imagePlaceholder = getString(R.string.chat_image_message),
                        stickerPlaceholder = getString(R.string.sticker_message),
                        recordPrefix = getString(R.string.chat_forward_record_prefix),
                    )
                    totalCount = nested.totalCount
                } else {
                    previewBadge = ""
                    val snippet = when {
                        item.hasPhotoAttachment -> getString(R.string.chat_image_message)
                        item.stickerId != null -> getString(R.string.sticker_message)
                        else -> item.text.replace('\n', ' ').trim()
                    }
                    previewLines = listOf(snippet)
                    totalCount = 1
                }
            }
        }
        ChatForwardConfirmDialog.newInstance(
            targets = targets,
            previewBadge = previewBadge,
            previewLines = previewLines,
            totalCount = totalCount,
        ).show(childFragmentManager, ChatForwardConfirmDialog.TAG)
    }

    private fun prefetchSenderAvatars(data: ChatForwardRecord, adapter: DetailAdapter) {
        val selfUid = SessionManager.loggedInUid
        SessionManager.loggedInUser?.profile_image_urls?.findMaxSizeUrl()?.let { selfUrl ->
            if (selfUid > 0L) avatarUrls[selfUid] = selfUrl
        }
        val uidsToFetch = data.items
            .filter { it.uid > 0L && it.uid != selfUid && !it.displayName.startsWith("匿名_") }
            .map { it.uid }
            .distinct()
        for (uid in uidsToFetch) {
            viewLifecycleOwner.lifecycleScope.launch {
                val url = try {
                    Client.appApi.getUserProfile(uid).user?.profile_image_urls?.findMaxSizeUrl()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                avatarUrls[uid] = url
                if (url != null) {
                    adapter.notifyAvatarsUpdated()
                }
            }
        }
    }

    private fun openUserProfile(uid: Long) {
        if (uid <= 0L) return
        val ctx = context ?: return
        startActivity(Intent(ctx, UActivity::class.java).putExtra(Params.USER_ID, uid))
    }

    private fun openNestedRecord(index: Int) {
        val ctx = context ?: return
        val preview = record ?: return
        startActivity(buildIntent(ctx, preview, recordOwnerUid, recordMessageRef, path + index))
    }

    private fun copyItem(item: ChatForwardItem) {
        val text = when {
            item.nestedRecord != null -> ChatForwardRecordCodec.formatRecordTranscript(
                record = item.nestedRecord,
                imagePlaceholder = getString(R.string.chat_image_message),
                stickerPlaceholder = getString(R.string.sticker_message),
                recordPrefix = getString(R.string.chat_forward_record_prefix),
            )
            else -> item.text
        }
        if (text.isBlank()) return
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("message", text))
        Toaster.showShort(getString(R.string.chat_copied_toast))
    }

    private sealed interface DetailRow {
        data class DateHeader(val label: String) : DetailRow
        data class Message(
            val index: Int,
            val item: ChatForwardItem,
            val showAvatarAndHeader: Boolean,
            val showDivider: Boolean,
        ) : DetailRow
        data class OmittedFooter(val count: Int) : DetailRow
    }

    private class DetailAdapter(
        private val palette: V3Palette,
        private val rows: List<DetailRow>,
        private val avatarProvider: (Long) -> String?,
        private val recordOwnerUid: Long,
        private val recordMessageRef: String?,
        private val bundledPhotosLoader: (suspend () -> List<PlazaImage>)?,
        private val attachmentRepository: ChatAttachmentRepository? = null,
        private val onAvatarClick: (Long) -> Unit,
        private val onIllustClick: (Long) -> Unit,
        private val onNestedRecordClick: (Int) -> Unit,
        private val onItemLongClick: ((Int, ChatForwardItem) -> Unit)?,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var nameColors: IntArray? = null

        fun notifyAvatarsUpdated() {
            if (rows.isNotEmpty()) notifyItemRangeChanged(0, rows.size, PAYLOAD_AVATAR)
        }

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

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is DetailRow.DateHeader -> TYPE_DATE
            is DetailRow.Message -> TYPE_MESSAGE
            is DetailRow.OmittedFooter -> TYPE_FOOTER
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            return when (viewType) {
                TYPE_DATE -> DateVH(
                    LinearLayout(ctx).apply {
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                    },
                )
                TYPE_FOOTER -> FooterVH(
                    FrameLayout(ctx).apply {
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                    },
                )
                else -> MessageVH(
                    LinearLayout(ctx).apply {
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                    },
                )
            }
        }

        override fun onBindViewHolder(
            holder: RecyclerView.ViewHolder,
            position: Int,
            payloads: MutableList<Any>,
        ) {
            if (payloads.contains(PAYLOAD_AVATAR)) {
                val row = rows[position] as? DetailRow.Message ?: return
                val color = nameColor(holder.itemView.context, row.item.uid)
                (holder as MessageVH).bindAvatarOnly(
                    item = row.item,
                    showAvatarAndHeader = row.showAvatarAndHeader,
                    avatarUrl = avatarProvider(row.item.uid),
                    accentColor = color,
                )
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is DetailRow.DateHeader -> (holder as DateVH).bind(row.label, palette)
                is DetailRow.OmittedFooter -> (holder as FooterVH).bind(row.count, palette)
                is DetailRow.Message -> {
                    val color = nameColor(holder.itemView.context, row.item.uid)
                    (holder as MessageVH).bind(
                        row = row,
                        avatarUrl = avatarProvider(row.item.uid),
                        accentColor = color,
                        palette = palette,
                        recordOwnerUid = recordOwnerUid,
                        recordMessageRef = recordMessageRef,
                        bundledPhotosLoader = bundledPhotosLoader,
                        attachmentRepository = attachmentRepository,
                        onAvatarClick = onAvatarClick,
                        onIllustClick = onIllustClick,
                        onNestedRecordClick = onNestedRecordClick,
                        onLongClick = onItemLongClick,
                    )
                }
            }
        }

        private class DateVH(private val row: LinearLayout) : RecyclerView.ViewHolder(row) {
            fun bind(label: String, palette: V3Palette) {
                val ctx = row.context
                val d = ctx.resources.displayMetrics.density
                fun dp(v: Float): Int = (v * d + 0.5f).toInt()
                row.removeAllViews()
                row.orientation = LinearLayout.HORIZONTAL
                row.gravity = Gravity.CENTER_VERTICAL
                row.setPadding(dp(24f), dp(12f), dp(24f), dp(14f))

                val lineL = View(ctx).apply { setBackgroundColor(palette.cardHairline) }
                val lineR = View(ctx).apply { setBackgroundColor(palette.cardHairline) }
                val pill = TextView(ctx).apply {
                    text = label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = ctx.v3Font(500)
                    fontFeatureSettings = "tnum"
                    setTextColor(ContextCompat.getColor(ctx, R.color.v3_text_2))
                    includeFontPadding = false
                    setPadding(dp(12f), dp(4f), dp(12f), dp(4f))
                    background = GradientDrawable().apply {
                        cornerRadius = 999f
                        setColor(ColorUtils.compositeColors(palette.alpha08, palette.cardFill))
                    }
                }
                row.addView(lineL, LinearLayout.LayoutParams(0, maxOf(1, dp(0.5f)), 1f))
                row.addView(
                    pill,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(10f)
                        marginEnd = dp(10f)
                    },
                )
                row.addView(lineR, LinearLayout.LayoutParams(0, maxOf(1, dp(0.5f)), 1f))
            }
        }

        private class FooterVH(private val host: FrameLayout) : RecyclerView.ViewHolder(host) {
            fun bind(omittedCount: Int, palette: V3Palette) {
                val ctx = host.context
                val d = ctx.resources.displayMetrics.density
                fun dp(v: Float): Int = (v * d + 0.5f).toInt()
                host.removeAllViews()
                host.setPadding(dp(20f), dp(14f), dp(20f), dp(8f))
                val tv = TextView(ctx).apply {
                    text = ctx.getString(R.string.chat_forward_record_omitted, omittedCount)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setTextColor(ContextCompat.getColor(ctx, R.color.v3_text_2))
                    gravity = Gravity.CENTER
                    setPadding(dp(14f), dp(9f), dp(14f), dp(9f))
                    background = GradientDrawable().apply {
                        cornerRadius = 14f * d
                        setColor(ColorUtils.compositeColors(palette.alpha08, palette.cardFill))
                        setStroke(maxOf(1, dp(0.5f)), palette.cardHairline)
                    }
                }
                host.addView(tv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }

        private class MessageVH(private val container: LinearLayout) : RecyclerView.ViewHolder(container) {
            private val d = container.resources.displayMetrics.density
            private fun dp(v: Float): Int = (v * d + 0.5f).toInt()

            private val divider: View
            private val rowBody: LinearLayout
            private val avatarWrap: FrameLayout
            private val ivAvatar: ShapeableImageView
            private val tvMonogram: TextView
            private val headerRow: LinearLayout
            private val tvName: TextView
            private val tvTime: TextView
            private val quoteWrap: LinearLayout
            private val quoteBar: View
            private val tvQuote: TextView
            private val tvContent: TextView
            private val illustChip: TextView
            private val stickerView: StickerImageView
            private val attachmentView: RecordAttachmentView
            private val nestedCardWrap: FrameLayout
            private val nestedCardView: ChatForwardCardView

            init {
                val ctx = container.context
                container.orientation = LinearLayout.VERTICAL
                container.isClickable = true
                container.isFocusable = true

                divider = View(ctx)
                container.addView(
                    divider,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(0.5f))).apply {
                        marginStart = dp(64f)
                        marginEnd = dp(16f)
                    },
                )

                rowBody = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                    setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
                }

                avatarWrap = FrameLayout(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(38f), dp(38f))
                }
                ivAvatar = ShapeableImageView(ctx).apply {
                    layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    shapeAppearanceModel = ShapeAppearanceModel.builder()
                        .setAllCornerSizes(ShapeAppearanceModel.PILL)
                        .build()
                }
                tvMonogram = TextView(ctx).apply {
                    layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = ctx.v3Font(700)
                    includeFontPadding = false
                }
                avatarWrap.addView(ivAvatar)
                avatarWrap.addView(tvMonogram)
                rowBody.addView(avatarWrap)

                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

                headerRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                tvName = TextView(ctx).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = ctx.v3Font(600)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                }
                tvTime = TextView(ctx).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    fontFeatureSettings = "tnum"
                    setTextColor(ContextCompat.getColor(ctx, R.color.v3_text_2))
                    includeFontPadding = false
                }
                headerRow.addView(tvName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                headerRow.addView(
                    tvTime,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(8f)
                    },
                )
                col.addView(headerRow)

                quoteWrap = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10f), dp(6f), dp(12f), dp(6f))
                    visibility = View.GONE
                }
                quoteBar = View(ctx)
                quoteWrap.addView(
                    quoteBar,
                    LinearLayout.LayoutParams(dp(3f), ViewGroup.LayoutParams.MATCH_PARENT),
                )
                tvQuote = TextView(ctx).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                }
                quoteWrap.addView(
                    tvQuote,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(8f)
                    },
                )
                col.addView(
                    quoteWrap,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(6f)
                    },
                )

                tvContent = TextView(ctx).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTextColor(ContextCompat.getColor(ctx, R.color.v3_text_1))
                    setLineSpacing(dp(3f).toFloat(), 1f)
                }
                col.addView(
                    tvContent,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(5f)
                    },
                )

                illustChip = TextView(ctx).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = ctx.v3Font(600)
                    fontFeatureSettings = "tnum"
                    includeFontPadding = false
                    setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
                    visibility = View.GONE
                }
                col.addView(
                    illustChip,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(6f)
                    },
                )

                stickerView = StickerImageView(ctx).apply { visibility = View.GONE }
                col.addView(
                    stickerView,
                    LinearLayout.LayoutParams(dp(64f), dp(64f)).apply { topMargin = dp(6f) },
                )

                attachmentView = RecordAttachmentView(ctx).apply { visibility = View.GONE }
                col.addView(
                    attachmentView,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(6f)
                    },
                )

                nestedCardWrap = FrameLayout(ctx).apply {
                    visibility = View.GONE
                    setPadding(dp(12f), dp(11f), dp(12f), dp(10f))
                }
                nestedCardView = ChatForwardCardView(ctx)
                nestedCardWrap.addView(
                    nestedCardView,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
                col.addView(
                    nestedCardWrap,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(6f)
                    },
                )

                rowBody.addView(
                    col,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(12f)
                    },
                )
                container.addView(rowBody)
            }

            fun bindAvatarOnly(
                item: ChatForwardItem,
                showAvatarAndHeader: Boolean,
                avatarUrl: String?,
                accentColor: Int,
            ) {
                if (!showAvatarAndHeader) return
                if (avatarUrl.isNullOrBlank()) {
                    Glide.with(ivAvatar).clear(ivAvatar)
                    ivAvatar.setImageDrawable(accentColor.toDrawable())
                    tvMonogram.isVisible = true
                    tvMonogram.text = firstGrapheme(item.displayName)
                } else {
                    tvMonogram.isVisible = false
                    Glide.with(ivAvatar)
                        .load(GlideUrlChild(avatarUrl))
                        .placeholder(R.drawable.chat_avatar_placeholder)
                        .into(ivAvatar)
                }
            }

            fun bind(
                row: DetailRow.Message,
                avatarUrl: String?,
                accentColor: Int,
                palette: V3Palette,
                recordOwnerUid: Long,
                recordMessageRef: String?,
                bundledPhotosLoader: (suspend () -> List<PlazaImage>)?,
                attachmentRepository: ChatAttachmentRepository?,
                onAvatarClick: (Long) -> Unit,
                onIllustClick: (Long) -> Unit,
                onNestedRecordClick: (Int) -> Unit,
                onLongClick: ((Int, ChatForwardItem) -> Unit)?,
            ) {
                val item = row.item
                val ctx = container.context
                val text2 = ContextCompat.getColor(ctx, R.color.v3_text_2)

                divider.setBackgroundColor(palette.cardHairline)
                divider.isVisible = row.showDivider

                rowBody.setPadding(
                    dp(16f),
                    if (row.showAvatarAndHeader) dp(12f) else dp(2f),
                    dp(16f),
                    dp(8f),
                )

                if (row.showAvatarAndHeader) {
                    avatarWrap.visibility = View.VISIBLE
                    headerRow.isVisible = true
                    tvName.text = item.displayName
                    tvName.setTextColor(accentColor)
                    tvTime.text = formatTime(item.ts)
                    bindAvatarOnly(item, showAvatarAndHeader = true, avatarUrl = avatarUrl, accentColor = accentColor)
                    avatarWrap.setOnClickListener {
                        if (item.uid > 0L && !item.displayName.startsWith("匿名_")) {
                            onAvatarClick(item.uid)
                        }
                    }
                } else {
                    avatarWrap.visibility = View.INVISIBLE
                    headerRow.isVisible = false
                    avatarWrap.setOnClickListener(null)
                }

                // Quote
                if (item.quote != null) {
                    quoteWrap.isVisible = true
                    quoteWrap.background = GradientDrawable().apply {
                        cornerRadius = 10f * d
                        setColor(V3Palette.withAlpha(accentColor, if (palette.isDark) 0.14f else 0.08f))
                    }
                    quoteBar.background = GradientDrawable().apply {
                        cornerRadius = 999f
                        setColor(accentColor)
                    }
                    val qBody = item.quote.text ?: ctx.getString(R.string.chat_reply_unavailable)
                    tvQuote.text = ctx.getString(R.string.chat_forward_quote_format, item.quote.displayName, qBody)
                    tvQuote.setTextColor(text2)
                } else {
                    quoteWrap.isVisible = false
                }

                // Content body
                val nested = item.nestedRecord
                val stId = item.stickerId

                if (nested != null) {
                    tvContent.isVisible = false
                    stickerView.isVisible = false
                    stickerView.bind(null)
                    attachmentView.bind(null, 0L, palette)
                    nestedCardWrap.isVisible = true
                    nestedCardView.bind(nested, palette)
                    val radius = 16f * d
                    nestedCardWrap.background = RippleDrawable(
                        ColorStateList.valueOf(palette.alpha15),
                        GradientDrawable().apply {
                            cornerRadius = radius
                            setColor(palette.cardFill)
                            setStroke(maxOf(1, dp(0.75f)), palette.cardHairline)
                        },
                        GradientDrawable().apply {
                            cornerRadius = radius
                            setColor(Color.WHITE)
                        },
                    )
                    nestedCardWrap.setOnClickListener { v ->
                        WitHaptics.selection(v)
                        onNestedRecordClick(row.index)
                    }
                    nestedCardWrap.setOnLongClickListener { v ->
                        if (onLongClick == null) return@setOnLongClickListener false
                        WitHaptics.prepareLongClick(v)
                        onLongClick(row.index, item)
                        true
                    }
                } else if (item.hasPhotoAttachment) {
                    tvContent.isVisible = false
                    stickerView.isVisible = false
                    stickerView.bind(null)
                    nestedCardWrap.isVisible = false
                    attachmentView.bind(
                        spec = RecordAttachmentSpec(
                            item = item,
                            recordOwnerUid = recordOwnerUid,
                            recordMessageRef = recordMessageRef,
                            bundledPhotosLoader = bundledPhotosLoader,
                            attachmentRepository = attachmentRepository,
                        ),
                        ts = item.ts,
                        palette = palette,
                        onLongPress = onLongClick?.let { callback -> { callback(row.index, item) } },
                    )
                } else if (stId != null && stId > 0L) {
                    tvContent.isVisible = false
                    attachmentView.bind(null, 0L, palette)
                    nestedCardWrap.isVisible = false
                    stickerView.isVisible = true
                    val isShaftChan = StickerCatalog.isShaftChanStickerId(stId)
                    val sizePx = dp(if (isShaftChan) 116f else 64f)
                    val lp = stickerView.layoutParams
                    if (lp.width != sizePx || lp.height != sizePx) {
                        lp.width = sizePx
                        lp.height = sizePx
                        stickerView.layoutParams = lp
                    }
                    stickerView.bind(stId, resourceSize = if (isShaftChan) 512 else 128)
                } else {
                    stickerView.isVisible = false
                    stickerView.bind(null)
                    attachmentView.bind(null, 0L, palette)
                    nestedCardWrap.isVisible = false
                    tvContent.isVisible = true
                    tvContent.text = item.text
                    tvContent.bindChatLinks(container, true, palette.textAccent)
                }

                // Optional Pixiv artwork reference chip
                val illustId = item.illustId?.takeIf { it > 0L }
                if (illustId != null) {
                    illustChip.isVisible = true
                    illustChip.text = ctx.getString(R.string.chat_forward_illust_chip, illustId)
                    illustChip.setTextColor(palette.textAccent)
                    illustChip.background = RippleDrawable(
                        ColorStateList.valueOf(palette.alpha20),
                        GradientDrawable().apply {
                            cornerRadius = 999f
                            setColor(ColorUtils.compositeColors(palette.alpha10, palette.cardFill))
                            setStroke(maxOf(1, dp(0.5f)), palette.alpha30)
                        },
                        GradientDrawable().apply {
                            cornerRadius = 999f
                            setColor(Color.WHITE)
                        },
                    )
                    illustChip.setOnClickListener { v ->
                        WitHaptics.selection(v)
                        onIllustClick(illustId)
                    }
                } else {
                    illustChip.isVisible = false
                    illustChip.setOnClickListener(null)
                }

                container.setOnLongClickListener { v ->
                    if (onLongClick == null) return@setOnLongClickListener false
                    WitHaptics.prepareLongClick(v)
                    onLongClick(row.index, item)
                    true
                }
            }
        }

        private companion object {
            const val TYPE_DATE = 0
            const val TYPE_MESSAGE = 1
            const val TYPE_FOOTER = 2
            const val PAYLOAD_AVATAR = "avatar"

            fun firstGrapheme(name: String): String {
                if (name.isBlank()) return "?"
                return String(Character.toChars(name.codePointAt(0)))
            }

            fun formatTime(ts: Long): String =
                SimpleDateFormat("M/d HH:mm", Locale.getDefault()).format(Date(ts))
        }
    }

    private data class RecordAttachmentSpec(
        val item: ChatForwardItem,
        val recordOwnerUid: Long,
        val recordMessageRef: String?,
        val bundledPhotosLoader: (suspend () -> List<PlazaImage>)?,
        val attachmentRepository: ChatAttachmentRepository?,
    ) {
        val cacheKey: String
            get() = "${item.bundledMediaIndices}|${item.attachmentRef?.authorUid}:${item.attachmentRef?.messageRef}|$recordOwnerUid:$recordMessageRef"
    }

    /**
     * Photo-album renderer for items inside a combined chat record.
     * Prefers the combined message's bundled media slice (accessible to all recipients in the
     * target room), falling back to the original message's attachment ref, and gracefully
     * degrades to a V3 tonal `[图片]` chip when an unbundled cross-DM attachment is inaccessible.
     */
    private class RecordAttachmentView(context: Context) : FrameLayout(context) {
        private var currentSpec: RecordAttachmentSpec? = null
        private var currentKey: String? = null
        private var currentTs: Long = 0L
        private var onLongPress: (() -> Unit)? = null
        private var loadJob: Job? = null
        private val density get() = resources.displayMetrics.density
        private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

        fun bind(
            spec: RecordAttachmentSpec?,
            ts: Long,
            palette: V3Palette,
            onLongPress: (() -> Unit)? = null,
        ) {
            this.onLongPress = onLongPress
            if (spec == null) {
                loadJob?.cancel()
                clearContent()
                currentSpec = null
                currentKey = null
                tag = null
                visibility = GONE
                return
            }
            val key = spec.cacheKey
            if (currentKey == key && isNotEmpty()) return
            loadJob?.cancel()
            clearContent()
            currentSpec = spec
            currentKey = key
            currentTs = ts
            visibility = VISIBLE

            val viewer = SessionManager.loggedInUid
            val directRef = if (spec.item.bundledMediaIndices.isEmpty()) spec.item.attachmentRef else null
            if (viewer > 0L && directRef != null) {
                val cachedPhotos = spec.attachmentRepository?.peekPhotos(viewer, directRef.authorUid, directRef.messageRef)
                if (!cachedPhotos.isNullOrEmpty()) {
                    tag = STATE_LOADED
                    renderPhotos(directRef, ts, cachedPhotos, viewer, palette)
                    return
                }
                val cachedAspects = spec.attachmentRepository?.peekAspects(viewer, directRef.authorUid, directRef.messageRef)
                showPlaceholder(palette, cachedAspects)
            } else {
                showPlaceholder(palette, null)
            }
            loadIfAttached(spec, key, ts, palette)
        }

        private var placeholderAnimator: android.animation.ValueAnimator? = null

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            val spec = currentSpec ?: return
            val key = currentKey ?: return
            if (loadJob?.isActive != true && tag != STATE_LOADED && tag != STATE_FALLBACK) {
                loadIfAttached(spec, key, currentTs, chatPalette(context))
            }
            startPlaceholderShimmerIfNeeded()
        }

        override fun onDetachedFromWindow() {
            loadJob?.cancel()
            stopPlaceholderShimmer()
            super.onDetachedFromWindow()
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (isShown) startPlaceholderShimmerIfNeeded() else stopPlaceholderShimmer()
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (isShown) startPlaceholderShimmerIfNeeded() else stopPlaceholderShimmer()
        }

        private fun startPlaceholderShimmerIfNeeded() {
            if (!isAttachedToWindow || !isShown || tag == STATE_LOADED || tag == STATE_FALLBACK) return
            val shimmer = (getChildAt(0)?.background as? ChatPhotoShimmerDrawable) ?: return
            val motionOn = android.provider.Settings.Global.getFloat(
                context.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) != 0f
            if (!motionOn) return
            placeholderAnimator?.cancel()
            placeholderAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1300L
                interpolator = android.view.animation.LinearInterpolator()
                repeatCount = android.animation.ValueAnimator.INFINITE
                addUpdateListener { anim ->
                    shimmer.shimmerFraction = anim.animatedFraction
                }
                start()
            }
        }

        private fun stopPlaceholderShimmer() {
            placeholderAnimator?.cancel()
            placeholderAnimator = null
            (getChildAt(0)?.background as? ChatPhotoShimmerDrawable)?.shimmerFraction = -1f
        }

        private fun loadIfAttached(
            spec: RecordAttachmentSpec,
            key: String,
            ts: Long,
            palette: V3Palette,
        ) {
            val viewer = SessionManager.loggedInUid
            val scope = findViewTreeLifecycleOwner()?.lifecycleScope ?: return
            if (viewer <= 0L || !isAttachedToWindow) return
            loadJob = scope.launch {
                try {
                    val resolved = resolvePhotos(spec)
                    if (currentKey == key && isAttachedToWindow && resolved != null && resolved.photos.isNotEmpty()) {
                        tag = STATE_LOADED
                        renderPhotos(resolved.sourceRef, ts, resolved.photos, viewer, palette)
                    } else if (currentKey == key && isAttachedToWindow) {
                        tag = STATE_FALLBACK
                        showFallbackBadge(palette)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (currentKey == key && isAttachedToWindow) {
                        tag = STATE_FALLBACK
                        showFallbackBadge(palette)
                    }
                }
            }
        }

        private data class ResolvedPhotos(
            val sourceRef: ChatForwardAttachmentRef,
            val photos: List<PlazaImage>,
        )

        private suspend fun resolvePhotos(spec: RecordAttachmentSpec): ResolvedPhotos? {
            val viewer = SessionManager.loggedInUid
            val item = spec.item
            if (item.bundledMediaIndices.isNotEmpty() &&
                spec.bundledPhotosLoader != null &&
                spec.recordOwnerUid > 0L &&
                !spec.recordMessageRef.isNullOrBlank()
            ) {
                val allBundled = spec.bundledPhotosLoader.invoke()
                val sliced = item.bundledMediaIndices.mapNotNull { idx -> allBundled.getOrNull(idx) }
                if (sliced.isNotEmpty()) {
                    return ResolvedPhotos(
                        sourceRef = ChatForwardAttachmentRef(spec.recordOwnerUid, spec.recordMessageRef),
                        photos = sliced,
                    )
                }
            }
            val ref = item.attachmentRef ?: return null
            val repo = spec.attachmentRepository
            val photos = if (viewer > 0L && repo != null) {
                repo.loadPhotos(viewer, ref.authorUid, ref.messageRef)
            } else {
                ChatImageViewer.images(ref.authorUid, ref.messageRef).take(9)
            }
            return if (photos.isEmpty()) null else ResolvedPhotos(ref, photos)
        }

        private fun showPlaceholder(palette: V3Palette, knownAspects: List<Float>?) {
            tag = null
            val shimmer = ChatPhotoShimmerDrawable(context, palette)
            val (wPx, hPx) = if (knownAspects != null && knownAspects.size == 1) {
                val spec = layoutSingleChatPhoto(
                    maxWidth = dp(212f),
                    maxHeight = dp(264f),
                    minWidth = dp(108f),
                    minHeight = dp(88f),
                    aspect = knownAspects[0],
                )
                spec.width to spec.height
            } else if (!knownAspects.isNullOrEmpty()) {
                val cells = layoutChatPhotoAlbum(dp(236f), dp(2f), dp(48f), knownAspects)
                val cw = cells.maxOfOrNull { it.x + it.width } ?: dp(236f)
                val ch = cells.maxOfOrNull { it.y + it.height } ?: dp(184f)
                cw to ch
            } else {
                dp(156f) to dp(184f)
            }
            val view = View(context).apply {
                background = shimmer
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(0, 0, v.width, v.height, 14f * density)
                    }
                }
            }
            addView(view, LayoutParams(wPx, hPx))
            startPlaceholderShimmerIfNeeded()
        }

        private fun showFallbackBadge(palette: V3Palette) {
            clearContent()
            val chip = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12f), dp(9f), dp(14f), dp(9f))
                background = GradientDrawable().apply {
                    cornerRadius = 14f * density
                    setColor(ColorUtils.compositeColors(palette.alpha10, palette.cardFill))
                    setStroke(maxOf(1, dp(0.5f)), palette.cardHairline)
                }
            }
            chip.addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_setcat_photo)
                    imageTintList = ColorStateList.valueOf(palette.textAccent)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(dp(18f), dp(18f)),
            )
            chip.addView(
                TextView(context).apply {
                    setText(R.string.chat_forward_photo_unavailable)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(ContextCompat.getColor(context, R.color.v3_text_2))
                    includeFontPadding = false
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(8f)
                },
            )
            addView(chip, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        private fun renderPhotos(
            ref: ChatForwardAttachmentRef,
            ts: Long,
            photos: List<PlazaImage>,
            viewer: Long,
            palette: V3Palette,
        ) {
            clearContent()
            val syntheticEntity = ChatMessageEntity(
                localKey = ref.messageRef,
                clientMsgId = ref.messageRef,
                uid = ref.authorUid,
                room = "",
                ts = ts,
                hasAttachment = true,
                state = SendState.Delivered,
            )
            val album = object : ViewGroup(context) {
                private val repo = currentSpec?.attachmentRepository
                private val ratios = photos.mapIndexed { idx, p ->
                    val persisted = if (currentSpec?.item?.bundledMediaIndices.isNullOrEmpty()) {
                        repo?.peekAspects(viewer, ref.authorUid, ref.messageRef)?.takeIf { it.size == photos.size }
                    } else {
                        null
                    }
                    persisted?.getOrNull(idx)
                        ?: if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height else 1f
                }.toMutableList()
                private var cells = emptyList<ChatPhotoCell>()
                private var showLongBadge = false
                private val overlayPainter = ChatPhotoOverlayPainter(context, palette, 14f * density)

                init {
                    background = GradientDrawable().apply {
                        cornerRadius = 14f * density
                        setColor(if (photos.size > 1) ContextCompat.getColor(context, R.color.v3_bg) else Color.TRANSPARENT)
                    }
                    clipToOutline = true
                    photos.forEachIndexed { index, photo ->
                        val shimmer = ChatPhotoShimmerDrawable(context, palette)
                        val iv = ChatPhotoTileView(context, shimmer, onDrawableChanged = {}).apply {
                            setOnClickListener {
                                ChatImageViewer.open(syntheticEntity, photos, index, this)
                            }
                            setOnLongClickListener { v ->
                                WitHaptics.prepareLongClick(v)
                                onLongPress?.invoke()
                                true
                            }
                        }
                        addView(iv)
                        Glide.with(iv)
                            .load(PlazaMediaUrl(photo, viewer, preview = true))
                            .diskCacheStrategy(DiskCacheStrategy.NONE)
                            .dontTransform()
                            .dontAnimate()
                            .listener(object : RequestListener<Drawable> {
                                override fun onResourceReady(
                                    resource: Drawable,
                                    model: Any,
                                    target: Target<Drawable>?,
                                    dataSource: DataSource,
                                    isFirstResource: Boolean,
                                ): Boolean {
                                    if (resource.intrinsicWidth > 0 && resource.intrinsicHeight > 0) {
                                        val r = resource.intrinsicWidth.toFloat() / resource.intrinsicHeight
                                        if (abs(r / ratios[index] - 1f) > 0.02f) {
                                            ratios[index] = r
                                            if (currentSpec?.item?.bundledMediaIndices.isNullOrEmpty()) {
                                                repo?.recordDecodedAspect(viewer, ref.authorUid, ref.messageRef, index, photos.size, r)
                                            }
                                            requestLayout()
                                        }
                                    }
                                    return false
                                }

                                override fun onLoadFailed(
                                    e: GlideException?,
                                    model: Any?,
                                    target: Target<Drawable>,
                                    isFirstResource: Boolean,
                                ): Boolean = false
                            })
                            .into(iv)
                    }
                }

                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val maxW = dp(236f)
                    val avail = MeasureSpec.getSize(widthMeasureSpec).takeIf { it > 0 }?.let { minOf(it, maxW) } ?: maxW
                    if (photos.size == 1) {
                        val spec = layoutSingleChatPhoto(
                            maxWidth = minOf(avail, dp(212f)),
                            maxHeight = dp(264f),
                            minWidth = minOf(dp(108f), avail),
                            minHeight = dp(88f),
                            aspect = ratios[0],
                        )
                        val tile = getChildAt(0) as? ChatPhotoTileView
                        tile?.topCrop = spec.cropMode == ChatPhotoCropMode.TOP_CROP
                        showLongBadge = spec.isLongImage
                        cells = listOf(ChatPhotoCell(0, 0, spec.width, spec.height))
                        getChildAt(0).measure(
                            MeasureSpec.makeMeasureSpec(spec.width, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(spec.height, MeasureSpec.EXACTLY),
                        )
                        setMeasuredDimension(spec.width, spec.height)
                        return
                    }
                    showLongBadge = false
                    cells = layoutChatPhotoAlbum(avail, dp(2f), dp(48f), ratios)
                    cells.forEachIndexed { i, cell ->
                        getChildAt(i).measure(
                            MeasureSpec.makeMeasureSpec(cell.width, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(cell.height, MeasureSpec.EXACTLY),
                        )
                    }
                    val cw = cells.maxOfOrNull { it.x + it.width } ?: avail
                    val h = cells.maxOfOrNull { it.y + it.height } ?: 0
                    setMeasuredDimension(cw, resolveSize(h, heightMeasureSpec))
                }

                override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                    cells.forEachIndexed { i, cell ->
                        getChildAt(i).layout(cell.x, cell.y, cell.x + cell.width, cell.y + cell.height)
                    }
                }

                override fun dispatchDraw(canvas: android.graphics.Canvas) {
                    super.dispatchDraw(canvas)
                    overlayPainter.draw(
                        canvas = canvas,
                        width = width,
                        height = height,
                        isRtl = layoutDirection == LAYOUT_DIRECTION_RTL,
                        showLongBadge = showLongBadge && photos.size == 1,
                    )
                }
            }
            addView(album, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        private fun clearContent() {
            stopPlaceholderShimmer()
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child is ViewGroup) {
                    for (j in 0 until child.childCount) Glide.with(this).clear(child.getChildAt(j))
                }
            }
            removeAllViews()
        }

        private companion object {
            const val STATE_LOADED = "loaded"
            const val STATE_FALLBACK = "fallback"
        }
    }

    companion object {
        const val ARG_PATH = "chatForwardRecordPath"
        private fun detailRows(data: ChatForwardRecord): List<DetailRow> = buildList {
            val dateLabel = data.dateRangeLabel()
            if (dateLabel.isNotEmpty()) add(DetailRow.DateHeader(dateLabel))
            data.items.forEachIndexed { idx, item ->
                val prev = data.items.getOrNull(idx - 1)
                val sameSenderRun = prev != null && prev.uid == item.uid && prev.displayName == item.displayName
                add(
                    DetailRow.Message(
                        index = idx,
                        item = item,
                        showAvatarAndHeader = !sameSenderRun,
                        showDivider = idx > 0 && !sameSenderRun,
                    ),
                )
            }
            if (data.omittedCount > 0) {
                add(DetailRow.OmittedFooter(data.omittedCount))
            }
        }

        internal fun previewAdapter(
            ctx: Context,
            data: ChatForwardRecord,
            ownerUid: Long = 0,
            messageRef: String? = null,
            bundledPhotos: (suspend () -> List<PlazaImage>)? = null,
            onNestedClick: (Int) -> Unit,
        ): RecyclerView.Adapter<*> = DetailAdapter(
            palette = chatPalette(ctx),
            rows = detailRows(data),
            avatarProvider = { null },
            recordOwnerUid = ownerUid,
            recordMessageRef = messageRef,
            bundledPhotosLoader = bundledPhotos,
            onAvatarClick = { uid ->
                if (uid > 0) ctx.startActivity(Intent(ctx, UActivity::class.java).putExtra(Params.USER_ID, uid))
            },
            onIllustClick = { id -> openIllust(ctx, id) },
            onNestedRecordClick = onNestedClick,
            onItemLongClick = null,
        )

        private fun openIllust(ctx: Context, id: Long) {
            if (id <= 0L) return
            ctx.startActivity(
                Intent(ctx, TemplateActivity::class.java).apply {
                    putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.PLAZA_OPEN_ILLUST.key)
                    putExtra(Params.ILLUST_ID, id)
                },
            )
        }

        const val ARG_RECORD_JSON = "chatForwardRecordJson"
        const val ARG_RECORD_OWNER_UID = "chatForwardRecordOwnerUid"
        const val ARG_RECORD_MESSAGE_REF = "chatForwardRecordMessageRef"

        fun newInstance(
            recordJson: String,
            ownerUid: Long = 0L,
            messageRef: String? = null,
            path: IntArray = intArrayOf(),
        ): ChatForwardDetailFragment =
            ChatForwardDetailFragment().apply {
                arguments = bundleOf(
                    ARG_PATH to path,
                    ARG_RECORD_JSON to recordJson,
                    ARG_RECORD_OWNER_UID to ownerUid,
                    ARG_RECORD_MESSAGE_REF to messageRef.orEmpty(),
                )
            }

        fun buildIntent(
            context: Context,
            record: ChatForwardRecord,
            ownerUid: Long = 0L,
            messageRef: String? = null,
            path: IntArray = intArrayOf(),
        ): Intent =
            Intent(context, TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.CHAT_FORWARD_DETAIL.key)
                putExtra(ARG_PATH, path)
                putExtra(ARG_RECORD_JSON, ChatForwardRecordCodec.toJson(record))
                if (ownerUid > 0L) putExtra(ARG_RECORD_OWNER_UID, ownerUid)
                if (!messageRef.isNullOrBlank()) putExtra(ARG_RECORD_MESSAGE_REF, messageRef)
            }
    }
}

internal sealed interface DetailPendingForward {
    data class WholeRecord(val record: ChatForwardRecord) : DetailPendingForward
    data class SingleItem(val item: ChatForwardItem, val index: Int) : DetailPendingForward
}

@HiltViewModel
internal class DetailForwardStateViewModel @Inject constructor(
    private val repository: ChatRecordRepository,
) : ViewModel() {
    val viewer = SessionManager.loggedInUid
    var pending: DetailPendingForward? = null
    var targets: List<ForwardTarget> = emptyList()
    private var loaded: ChatForwardRecord? = null

    suspend fun resolve(preview: ChatForwardRecord, path: IntArray): ChatForwardRecord {
        check(viewer == SessionManager.loggedInUid)
        loaded?.let { return it }
        var data = repository.load(preview, viewer)
        for (index in path) data = checkNotNull(data.items.getOrNull(index)?.nestedRecord)
        loaded = data
        return data
    }
}
