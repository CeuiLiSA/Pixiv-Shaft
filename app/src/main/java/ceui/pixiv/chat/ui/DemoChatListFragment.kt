package ceui.pixiv.chat.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.activities.UActivity
import ceui.lisa.databinding.ChatFragmentDemoListBinding
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.utils.GlideUrlChild
import ceui.lisa.utils.Params
import ceui.lisa.utils.PixivOperate
import ceui.loxia.User
import ceui.pixiv.actions.PixivActions
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.chat.api.ChatConversationsRepository
import ceui.pixiv.chat.api.ChatFrame
import ceui.pixiv.chat.api.ChatThreadId
import ceui.pixiv.chat.api.HttpChatHistorySource
import ceui.pixiv.chat.api.ShaftChatGateway
import ceui.pixiv.chat.base.PageState
import ceui.pixiv.chat.base.PagingFooterAdapter
import ceui.pixiv.chat.base.launchSuspend
import ceui.pixiv.chat.base.setupToolbar
import ceui.pixiv.chat.base.toUserMessage
import ceui.pixiv.chat.base.viewBinding
import ceui.pixiv.chat.base.viewModels
import ceui.pixiv.chat.data.ChatDatabase
import ceui.pixiv.chat.data.ChatMessageDao
import ceui.pixiv.chat.data.ChatMessageEntity
import ceui.pixiv.chat.data.RoomChatMessageStore
import ceui.pixiv.chat.forward.ChatForwardManager
import ceui.pixiv.chat.forward.ChatForwardRecord
import ceui.pixiv.chat.forward.ChatForwardRecordCodec
import ceui.pixiv.chat.forward.ChatRecordRepository
import ceui.pixiv.chat.forward.ForwardMode
import ceui.pixiv.chat.forward.ForwardProgress
import ceui.pixiv.chat.forward.ForwardTarget
import ceui.pixiv.chat.vm.ChatListViewModel
import ceui.pixiv.panel.BottomPanelCoordinator
import ceui.pixiv.panel.PanelHost
import ceui.pixiv.panel.PanelState
import ceui.pixiv.panel.attachBottomPanel
import ceui.pixiv.session.SessionManager
import ceui.pixiv.sticker.Sticker
import ceui.pixiv.sticker.StickerCatalog
import ceui.pixiv.sticker.StickerRepository
import ceui.pixiv.sticker.StickerSource
import ceui.pixiv.sticker.StickerState
import ceui.pixiv.ui.common.IllustMuteStore
import ceui.pixiv.ui.common.MutedUserStore
import ceui.pixiv.ui.common.ToolbarThemeColors
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.utils.clearGlideOnRecycle
import ceui.pixiv.websocket.WebSocketState
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide
import com.google.android.material.imageview.ShapeableImageView
import com.hjq.toast.Toaster
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Chat screen wired to shaft-api-v2's uid-routing chat WebSocket.
 *
 * The WS itself is app-scoped — owned by [ceui.pixiv.chat.api.ShaftChatGateway] on top of
 * [ceui.pixiv.websocket.WebSocketManager]. This fragment opens a per-room
 * view onto the existing connection:
 *
 *  - **Global room** (no [ARG_PEER_UID] argument)
 *  - **1v1 room** with peer uid passed in via [ARG_PEER_UID] — room id
 *    derived locally via `ChatThreadId.oneOnOneThreadId(selfUid, peerUid)`
 *
 *  - history: [HttpChatHistorySource] → `GET /api/v1/chat/history?room=...`
 *  - live:    [ceui.pixiv.chat.api.ShaftChatGateway.chatStream] (filtered by computed room)
 *  - send:    optimistic local write → [ceui.pixiv.chat.api.ShaftChatGateway.send] → WS echo
 *             flips local row Sending → Delivered (doc §4.3)
 *
 * `reverseLayout = true` puts position 0 at the bottom of the screen
 * (newest message). [PagingFooterAdapter] sits at the END of the
 * [ConcatAdapter], which maps to the TOP of the screen with reverse layout
 * — where "loading older…" belongs.
 */
@AndroidEntryPoint
class DemoChatListFragment : Fragment(R.layout.chat_fragment_demo_list), ForwardPreviewHost {
    @Inject lateinit var recordRepository: ChatRecordRepository

    @Inject lateinit var gateway: ShaftChatGateway

    @Inject lateinit var forwardManager: ChatForwardManager

    @Inject lateinit var attachmentRepository: ChatAttachmentRepository

    @Inject lateinit var chatMessageDaoLazy: Lazy<ChatMessageDao>

    @Inject lateinit var stickerRepository: StickerRepository

    @Inject lateinit var objectPool: ObjectPool

    /** `null` → global room. Long > 0 → peer uid for 1v1. */
    private val peerUidArg: Long? by lazy {
        val v = arguments?.getLong(ARG_PEER_UID, 0L) ?: 0L
        if (v > 0L) v else null
    }

    private val roomKind: ChatWelcomeRoomKind by lazy {
        ChatWelcomeModel.resolveRoomKind(peerUidArg)
    }

    private val viewModel: ChatListViewModel by viewModels {
        ChatListViewModel(
            selfUid = SessionManager.loggedInUid,
            toUid = peerUidArg,
            store = RoomChatMessageStore(chatMessageDaoLazy.get()),
            historySource = HttpChatHistorySource(),
            stream = gateway.chatStream,
            sender = object : ceui.pixiv.chat.vm.WsMsgSender {
                override fun send(toUid: Long?, clientMsgId: String, text: String, illustId: Long?, replyTo: ceui.pixiv.chat.api.ChatReplyRef?) =
                    gateway.send(toUid, clientMsgId, text, illustId, replyTo)
                override fun sendSticker(toUid: Long?, clientMsgId: String, text: String, replyTo: ceui.pixiv.chat.api.ChatReplyRef?, stickerId: Long) =
                    gateway.send(toUid, clientMsgId, text, replyTo = replyTo, stickerId = stickerId)
                override fun sendImages(toUid: Long?, clientMsgId: String, text: String, replyTo: ceui.pixiv.chat.api.ChatReplyRef?, mediaIds: List<String>) =
                    gateway.send(toUid, clientMsgId, text, replyTo = replyTo, mediaIds = mediaIds)
            },
            typingSender = gateway::sendTyping,
            typingFrames = gateway.typingFrames,
            attachmentRepository = attachmentRepository,
        )
    }

    private val binding by viewBinding(ChatFragmentDemoListBinding::bind)
    private var photoRetryDialog: WitDialog? = null

    private val choosePhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(9)) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        viewModel.selectPhotos(requireContext().applicationContext.contentResolver, uris, getString(R.string.chat_image_message))
    }

    private suspend fun observePhotoUpload() {
        viewModel.photoState.collect { state ->
            refreshSendEnabled()
            if (state != ChatListViewModel.PhotoState.Failed) {
                photoRetryDialog?.dismiss()
                photoRetryDialog = null
            }
            when (state) {
                is ChatListViewModel.PhotoState.Uploading -> binding.composer.photoUploadProgress.apply {
                    max = state.total
                    progress = state.completed
                    contentDescription = getString(R.string.chat_image_upload_progress, state.completed, state.total)
                }
                ChatListViewModel.PhotoState.SelectionTooMany -> {
                    Toaster.showShort(getString(R.string.plaza_photo_limit, 9))
                    viewModel.dismissPhotoState()
                }
                ChatListViewModel.PhotoState.SelectionTooLarge -> {
                    Toaster.showShort(getString(R.string.media_selection_too_large))
                    viewModel.dismissPhotoState()
                }
                ChatListViewModel.PhotoState.Failed -> showPhotoUploadRetry()
                ChatListViewModel.PhotoState.Idle -> Unit
            }
        }
    }

    private fun showPhotoUploadRetry() {
        if (photoRetryDialog?.isShowing == true) return
        val ctx = requireContext()
        val resolver = ctx.applicationContext.contentResolver
        photoRetryDialog = WitDialog.MessageDialogBuilder(ctx)
            .setMessage(getString(R.string.chat_image_failed))
            .addAction(getString(R.string.chat_image_retry)) { dialog, _ ->
                dialog.dismiss()
                viewModel.retryPhotos(resolver)
            }
            .addAction(getString(android.R.string.cancel)) { dialog, _ ->
                dialog.dismiss()
                viewModel.dismissPhotoState()
            }
            .show().apply { setOnCancelListener { viewModel.dismissPhotoState() } }
    }

    private var chatAdapter: ChatMessageAdapter? = null
    private var scrollToBottomOnNextUpdate = false

    /** Emoji ↔ keyboard coordinator; kept so "reply" can pop the keyboard through the same state machine. */
    private var panelCoordinator: BottomPanelCoordinator? = null
    private var inlineStickers: ceui.pixiv.sticker.InlineStickerPicker? = null

    /** Whether the composer's reply strip is currently shown (drives the show/hide animation). */
    private var replyBarShown = false

    /** "N 条新消息" pill state — only shown when a new message lands while the
     *  user is scrolled up reading history. */
    private var newMsgCount = 0
    private var lastNewestKey: String? = null

    /**
     * 当前 toolbar 标题的"非 typing"基线 —— typing 期间 title 被替换成
     * "对方正在输入…"(微信式),停止打字时恢复到这个值。
     * 初值 = initialTitle("uid=..." 或 "聊天室");fetchPeerProfile 成功后
     * 升级到真实 peer name。
     */
    private var baseTitle: String = ""

    /** Toolbar 主标题 view 引用,避开每次 typing emit 都 findViewById。 */
    private val titleView: TextView?
        get() = view?.findViewById(R.id.toolbar_title)

    private val subtitleView: TextView?
        get() = view?.findViewById(R.id.toolbar_subtitle)

    private val toolbarEndAction: TextView?
        get() = view?.findViewById(R.id.toolbar_end_action)

    private val toolbarPeerAvatarBtn: View?
        get() = view?.findViewById(R.id.toolbar_peer_avatar_btn)

    private val toolbarPeerAvatar: ShapeableImageView?
        get() = view?.findViewById(R.id.toolbar_peer_avatar)

    private val toolbarPeerMonogram: TextView?
        get() = view?.findViewById(R.id.toolbar_peer_monogram)

    private var welcomeView: ChatEmptyWelcomeView? = null
    private var peerSnapshot: ChatWelcomePeerSnapshot? = null
    private var latestQuickStickers: List<Sticker> = emptyList()
    private var peerVisualWorkType: String? = null
    private var recentWorksRequested: Boolean = false
    private var followToggledLocally: Boolean = false
    private var lastToolbarAvatarUrl: String? = null

    private var multiSelectBackCallback: OnBackPressedCallback? = null
    private var multiSelectBarVisible = false
    private var lastToolbarMultiSelectActive: Boolean? = null

    /** Send button gating (doc §12): WS Connected + has text + not rate-limited. */
    private var wsConnected = false
    private var rateLimitCoolDown = false
    // Public room closed by admin (global_send_enabled=false). Only gates the
    // global room; 1v1 always sends. Tracked from ShaftChatGateway.globalSendEnabled.
    private var globalSendClosed = false

    /** null peer arg ⇒ the public broadcast room. */
    private val isGlobalRoom: Boolean get() = peerUidArg == null

    /**
     * TemplateActivity declares `windowSoftInputMode="adjustPan"` in the
     * manifest — fine for most fragments but breaks the chat screen:
     * `adjustPan` translates the **entire window** upward to keep the
     * focused EditText above the keyboard, which scrolls the toolbar off
     * the top and leaves a black band at the bottom where the window
     * used to be.
     *
     * We need `adjustResize` so that:
     *  - parent ConstraintLayout's height shrinks by the IME inset
     *  - bottom-anchored `emoji_panel` / `input_bar` lift up
     *  - top-anchored `app_bar_layout` (toolbar) **stays put**
     *
     * Set on fragment resume, restore on pause — local to the chat screen
     * so we don't change behavior for other fragments TemplateActivity hosts.
     */
    private var previousSoftInputMode: Int = INVALID_SOFT_INPUT_MODE

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Title: 1v1 seeds synchronously from ObjectPool when available (zero "uid=…" flash
        // when navigating from UserActivityV3 / user lists), then refreshes via getUserProfile().
        val cachedPeer = peerUidArg?.let { objectPool.current<User>(it) }
        val initialTitle = when {
            peerUidArg == null -> getString(R.string.chat_drawer_entry)
            !cachedPeer?.name.isNullOrBlank() -> cachedPeer!!.name!!.trim()
            else -> "UID $peerUidArg"
        }
        baseTitle = initialTitle
        setupToolbar(title = initialTitle, showBack = true)
        setupToolbarPeerChrome()

        // ── Bottom panel (emoji ↔ keyboard) ──────────────────────────
        val inline = ceui.pixiv.sticker.InlineStickerPicker(
            requireContext(), binding.emojiPanel, viewLifecycleOwner,
        ) { sticker -> sendSticker(sticker.stickerId) }
        inlineStickers = inline
        // Keep the grid until the coordinator actually hides the panel after IME animation.
        binding.emojiPanel.onPanelVisibilityChanged = inline::setActive
        panelCoordinator = attachBottomPanel(
            host = object : PanelHost {
                override val panelRoot get() = binding.root
                override val panelView get() = binding.emojiPanel
                override val panelComposerView get() = binding.composer.root
                override val panelInputView get() = binding.composer.etInput
                override val panelContentView get() = binding.recyclerView
                override val panelToggleButton get() = binding.composer.btnEmoji
                override val panelToggleIconRes get() = R.drawable.chat_ic_emoji
                override val keyboardToggleIconRes get() = R.drawable.chat_ic_keyboard
                override fun onAnchorContent() {
                    binding.recyclerView.scrollToPosition(0)
                }
            },
        )

        // ── Input & Multi-select dock ────────────────────────────────
        setupInput()
        setupReplyBar()
        setupMultiSelectBar()
        setupForwardProgressPill()

        val backCb = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                viewModel.exitMultiSelect()
            }
        }
        multiSelectBackCallback = backCb
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCb)

        // ── RecyclerView ─────────────────────────────────────────────
        // Adapter compares msg.uid against selfUid for right-vs-left bubble.
        // selfUid = pixiv SessionManager.loggedInUid — same identity the WS
        // handshake authenticates with, so echoes line up.
        val chatAdapter = ChatMessageAdapter(
            selfUid = SessionManager.loggedInUid,
            isGlobal = isGlobalRoom,
            onLongClick = { msg -> showMessageActions(msg) },
            onAvatarClick = { uid -> openUserProfile(uid) },
            onQuoteClick = { quotedKey -> jumpToMessage(quotedKey) },
            onSelectionToggle = { msg ->
                when (viewModel.toggleSelection(msg)) {
                    ChatListViewModel.ToggleOutcome.SELECTED -> WitHaptics.toggle(binding.recyclerView, true)
                    ChatListViewModel.ToggleOutcome.DESELECTED -> WitHaptics.toggle(binding.recyclerView, false)
                    ChatListViewModel.ToggleOutcome.LIMIT_REACHED -> {
                        WitHaptics.reject(binding.recyclerView)
                        Toaster.showShort(
                            getString(
                                R.string.chat_multi_select_limit_toast,
                                ChatForwardRecordCodec.MAX_MULTI_SELECT_COUNT,
                            ),
                        )
                    }
                    ChatListViewModel.ToggleOutcome.IGNORED -> Unit
                }
            },
            onRangeSelect = { msg ->
                val (added, hitLimit) = viewModel.selectRangeTo(msg)
                if (hitLimit) {
                    WitHaptics.reject(binding.recyclerView)
                    Toaster.showShort(
                        getString(
                            R.string.chat_multi_select_limit_toast,
                            ChatForwardRecordCodec.MAX_MULTI_SELECT_COUNT,
                        ),
                    )
                } else if (added > 0) {
                    WitHaptics.confirm(binding.recyclerView)
                    Toaster.showShort(getString(R.string.chat_multi_range_selected, added))
                }
            },
            onForwardRecordClick = { msg, record -> openForwardRecordDetail(msg, record) },
            attachmentRepository = attachmentRepository,
        ).also { this.chatAdapter = it }
        val footerAdapter = PagingFooterAdapter().apply {
            onRetry = { viewModel.retryPaging() }
        }

        val layoutManager = LinearLayoutManager(requireContext()).apply {
            reverseLayout = true
            stackFromEnd = true
        }

        binding.recyclerView.apply {
            this.layoutManager = layoutManager
            adapter = ConcatAdapter(chatAdapter, footerAdapter)
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy != 0) paginateIfNeeded()
                    if (newMsgCount > 0 && layoutManager.findFirstVisibleItemPosition() <= 0) {
                        resetNewMsgPill()
                    }
                }
                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState != RecyclerView.SCROLL_STATE_IDLE) return
                    if (layoutManager.findFirstVisibleItemPosition() <= 1) {
                        viewModel.trimWindow()
                    } else {
                        paginateIfNeeded()
                    }
                }
            })
        }

        binding.newMsgPill.setOnClickListener {
            binding.recyclerView.scrollToPosition(0)
            resetNewMsgPill()
        }

        binding.stateLayout.setOnRetryClickListener { viewModel.retry() }
        val interrupted = childFragmentManager.discardOrphanedForwardDialogs(
            hasSelection = viewModel.pendingForward != null,
            hasCheckedMessages = viewModel.multiSelect.value.count > 0,
        )
        if (interrupted) Toaster.showShort(getString(R.string.chat_forward_interrupted))
        setupMessageActionResult()
        setupForwardSheetResults()
        viewLifecycleOwner.lifecycleScope.launch {
            gateway.accountUids.collect { uid ->
                if (uid != viewModel.selfUid) {
                    viewModel.pendingForward = null
                    viewModel.exitMultiSelect()
                    activity?.finish()
                }
            }
        }

        // Self avatar — available synchronously from the cached profile.
        // Peer profile — seeded from ObjectPool synchronously, then enriched lazily (1v1 only).
        bindSelfAvatar(chatAdapter)
        val peerUid = peerUidArg
        if (peerUid != null) {
            val openProfile: (View) -> Unit = {
                if (!viewModel.multiSelect.value.active) {
                    openUserProfile(peerUid)
                }
            }
            view.findViewById<View>(R.id.toolbar_title)?.setOnClickListener(openProfile)
            view.findViewById<View>(R.id.toolbar_subtitle)?.setOnClickListener(openProfile)
            toolbarPeerAvatarBtn?.setOnClickListener { v ->
                if (!viewModel.multiSelect.value.active) {
                    WitHaptics.tick(v)
                    openUserProfile(peerUid)
                }
            }

            val seedSnapshot = ChatWelcomeModel.fromUser(
                peerUid = peerUid,
                user = cachedPeer,
                fallbackName = baseTitle,
                followedOverride = objectPool.currentUserFollowed(peerUid),
            )
            applyPeerSnapshot(seedSnapshot, chatAdapter)
            fetchPeerProfile(peerUid, chatAdapter)
        } else {
            refreshNormalToolbarSubtitle()
        }

        launchSuspend {
            launch { observePageState() }
            launch { observePagingFooter(footerAdapter) }
            launch { observeMessages(chatAdapter, footerAdapter, layoutManager) }
            launch { observeConnection() }
            launch { observeServerErrors() }
            launch { observePhotoUpload() }
            launch { observeGlobalSendState() }
            launch { observeReplacedByOtherDevice() }
            launch { observeFatalAuth() }
            launch { observeMarkRead() }
            launch { observePeerTyping() }
            launch { observeReplyTarget() }
            launch { observeMultiSelect(chatAdapter) }
            launch { observeForwardProgress() }
            launch { observeForwardResults(forwardManager, binding.root) }
            launch { observeQuickStickers() }
            launch { observePeerFollowState() }
        }
    }

    /**
     * DM-only: every time the visible messages list bumps the max server id,
     * POST /api/v1/chat/conversations/<room>/read so the conversation list's
     * unread badge can decay authoritatively.
     *
     * Skipped for the global room (server returns 400 read_not_supported_for_global)
     * and for WS-only pushes that don't carry an `id` field — those messages
     * are read once /history backfills them with a real id, at which point
     * this effect picks up the new max and fires.
     *
     * Strict-monotonic dedup (`maxServerId > lastSentReadId`) keeps us from
     * spamming /read on every list re-emit when nothing has actually
     * advanced (e.g. pagination loading older rows, optimistic-send rows
     * flipping state).
     */
    private suspend fun observeMarkRead() {
        val peerUid = peerUidArg ?: return
        val selfUid = SessionManager.loggedInUid
        if (selfUid <= 0L) return
        val room = runCatching { ChatThreadId.oneOnOneThreadId(selfUid, peerUid) }
            .getOrElse {
                Timber.tag("Chat-Read").w(it, "skip markRead: cannot derive room for self=%d peer=%d", selfUid, peerUid)
                return
            }
        val repo = ChatConversationsRepository()
        var lastSentReadId = 0L
        viewModel.messages.collect { messages ->
            val maxServerId = messages.maxOfOrNull { it.serverId ?: 0L } ?: 0L
            if (maxServerId > lastSentReadId) {
                lastSentReadId = maxServerId
                try {
                    repo.markRead(selfUid, room, maxServerId)
                } catch (t: Throwable) {
                    // Network errors / 404 not_a_member shouldn't break the
                    // chat UI; user can keep reading either way.
                    Timber.tag("Chat-Read").w(
                        t, "markRead failed room=%s id=%d", room, maxServerId,
                    )
                }
            }
        }
    }

    // ── Avatar / peer-profile wiring ────────────────────────────────────

    private fun bindSelfAvatar(adapter: ChatMessageAdapter) {
        val url = SessionManager.loggedInUser?.profile_image_urls?.findMaxSizeUrl()
        adapter.selfAvatarUrl = url
    }

    /**
     * Routes every avatar tap (toolbar + bubbles) into [UActivity], which
     * is the canonical entry for profile pages — it forwards to
     * [ceui.lisa.activities.UserActivityV3] when the user has v3 settings
     * enabled, so we don't have to branch here.
     *
     * UActivity reads the uid as Long. Uid 0 means "unknown" — bail out.
     */
    private fun openUserProfile(uid: Long) {
        if (uid <= 0L) return
        val ctx = context ?: return
        val intent = Intent(ctx, UActivity::class.java).apply {
            putExtra(Params.USER_ID, uid)
        }
        ctx.startActivity(intent)
    }

    private fun resolvedPeerDisplayName(): String? {
        if (isGlobalRoom) return null
        val uid = peerUidArg
        return baseTitle.takeIf {
            it.isNotBlank() &&
                !it.startsWith("uid=") &&
                (uid == null || it != "UID $uid")
        }
    }

    private fun openIllustDetail(illustId: Long) {
        if (illustId <= 0L) return
        val ctx = context ?: return
        startActivity(
            Intent(ctx, TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.PLAZA_OPEN_ILLUST.key)
                putExtra(Params.ILLUST_ID, illustId)
            },
        )
    }

    private fun setupToolbarPeerChrome() {
        val hostContext = activity ?: requireContext()
        val onBar = ToolbarThemeColors.foreground(hostContext)
        toolbarPeerAvatar?.strokeColor = ColorStateList.valueOf(V3Palette.withAlpha(onBar, 0.48f))
        toolbarPeerMonogram?.apply {
            typeface = requireContext().v3Font(700)
            setTextColor(onBar)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(V3Palette.withAlpha(onBar, 0.22f))
                setStroke(maxOf(1, (1.25f * resources.displayMetrics.density).toInt()), V3Palette.withAlpha(onBar, 0.48f))
            }
        }
        toolbarPeerAvatarBtn?.isVisible = !isGlobalRoom
    }

    private fun ensureEmptyWelcomeView(): ChatEmptyWelcomeView {
        welcomeView?.let { return it }
        val emptyView = ChatEmptyWelcomeView(
            context = requireContext(),
            roomKind = roomKind,
            callbacks = object : ChatEmptyWelcomeView.Callbacks {
                override fun onOpenProfile() {
                    peerUidArg?.let(::openUserProfile)
                }

                override fun onToggleFollow(anchor: View) {
                    val peerUid = peerUidArg ?: return
                    val currentlyFollowed = objectPool.currentUserFollowed(peerUid)
                        ?: peerSnapshot?.isFollowed ?: return
                    val target = !currentlyFollowed
                    followToggledLocally = true
                    WitHaptics.toggle(anchor, target)
                    if (target) {
                        PixivOperate.postFollowUser(peerUid, PixivActions.defaultFollowRestrict())
                    } else {
                        PixivOperate.postUnFollowUser(peerUid)
                    }
                    welcomeView?.updateFollowState(peerUid, target)
                }

                override fun onLongPressFollow(anchor: View) {
                    val peerUid = peerUidArg ?: return
                    val currentlyFollowed = objectPool.currentUserFollowed(peerUid)
                        ?: peerSnapshot?.isFollowed ?: return
                    followToggledLocally = true
                    if (currentlyFollowed) {
                        PixivActions.switchFollowVisibility(peerUid)
                    } else {
                        WitHaptics.toggle(anchor, true)
                        PixivOperate.postFollowUser(peerUid, Params.TYPE_PRIVATE)
                        welcomeView?.updateFollowState(peerUid, true)
                    }
                    WitHaptics.prepareLongClick(anchor)
                }

                override fun onOpenIllust(illustId: Long) {
                    openIllustDetail(illustId)
                }

                override fun onSelectPrompt(text: String) {
                    val editText = binding.composer.etInput
                    val existing = editText.text?.toString().orEmpty()
                    val next = if (existing.isBlank()) text else "$existing $text"
                    editText.setText(next)
                    editText.setSelection(editText.text?.length ?: 0)
                    panelCoordinator?.switchToKeyboard() ?: editText.requestFocus()
                }

                override fun onSendSticker(stickerId: Long) {
                    sendSticker(stickerId)
                }

                override fun onOpenStickerPanel() {
                    if (isGlobalRoom && globalSendClosed) return
                    if (panelCoordinator?.state != PanelState.PANEL) {
                        panelCoordinator?.toggle()
                    }
                }

                override fun onPickPhotos() {
                    val uploadingImage = viewModel.photoState.value is ChatListViewModel.PhotoState.Uploading
                    if (!wsConnected || rateLimitCoolDown || uploadingImage || (isGlobalRoom && globalSendClosed)) {
                        Toaster.showShort(getString(R.string.chat_welcome_send_unavailable))
                        return
                    }
                    choosePhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }

                override fun onBlankAreaTap() {
                    panelCoordinator?.dismiss()
                }
            },
        )
        welcomeView = emptyView
        binding.stateLayout.setCustomEmptyView(emptyView)
        peerSnapshot?.let(emptyView::bindPeer)
        if (latestQuickStickers.isNotEmpty()) {
            emptyView.bindQuickStickers(latestQuickStickers)
        }
        syncWelcomeComposerAvailability(emptyView)
        return emptyView
    }

    private fun releaseEmptyWelcomeView() {
        val current = welcomeView ?: return
        current.releaseImages()
        binding.stateLayout.setCustomEmptyView(null)
        welcomeView = null
    }

    private fun syncWelcomeComposerAvailability(target: ChatEmptyWelcomeView? = welcomeView) {
        val view = target ?: return
        val uploadingImage = viewModel.photoState.value is ChatListViewModel.PhotoState.Uploading
        val baseReady = wsConnected && !rateLimitCoolDown
        view.setComposerAvailability(
            canSendSticker = baseReady,
            canSendPhotos = baseReady && !uploadingImage,
            globalClosed = globalSendClosed,
        )
    }

    private fun applyPeerSnapshot(snapshot: ChatWelcomePeerSnapshot, adapter: ChatMessageAdapter) {
        peerSnapshot = snapshot
        if (snapshot.displayName.isNotBlank()) {
            baseTitle = snapshot.displayName
            if (!viewModel.peerTyping.value.isTyping && !viewModel.multiSelect.value.active) {
                titleView?.text = snapshot.displayName
            }
        }
        adapter.peerAvatarUrl = snapshot.avatarUrl
        welcomeView?.bindPeer(snapshot)
        updateToolbarPeerAvatar(snapshot)
        refreshNormalToolbarSubtitle()
    }

    private fun updateToolbarPeerAvatar(snapshot: ChatWelcomePeerSnapshot) {
        val avatar = toolbarPeerAvatar ?: return
        val monogram = toolbarPeerMonogram ?: return
        val url = snapshot.avatarUrl
        if (url.isNullOrBlank()) {
            if (lastToolbarAvatarUrl != null) {
                Glide.with(avatar).clear(avatar)
                lastToolbarAvatarUrl = null
            }
            avatar.isVisible = false
            monogram.isVisible = true
            monogram.text = ChatWelcomeModel.monogramOf(snapshot.displayName)
        } else {
            avatar.isVisible = true
            monogram.isVisible = false
            if (url != lastToolbarAvatarUrl) {
                lastToolbarAvatarUrl = url
                Glide.with(avatar)
                    .load(GlideUrlChild(url))
                    .placeholder(R.drawable.chat_avatar_placeholder)
                    .error(R.drawable.chat_avatar_placeholder)
                    .into(avatar)
            }
        }
    }

    private fun refreshNormalToolbarSubtitle() {
        if (viewModel.multiSelect.value.active) return
        val sub = subtitleView ?: return
        val text = ChatWelcomeModel.formatToolbarSubtitle(
            kind = roomKind,
            handle = peerSnapshot?.handle,
            uid = peerUidArg,
            developerLabel = getString(R.string.chat_welcome_badge_developer),
            globalLabel = getString(R.string.chat_welcome_global_tag),
            globalClosedLabel = getString(R.string.chat_welcome_global_closed_tag),
            globalSendClosed = globalSendClosed,
        )
        sub.isVisible = text.isNotBlank()
        sub.text = text
    }

    /**
     * Resolve the peer's full profile (name, handle, avatar, cover banner, bio, Pixiv stats)
     * and, for creators, a small SFW preview strip of recent works for the empty welcome card.
     *
     * Errors are swallowed — the screen stays usable with cached/fallback metadata.
     */
    private fun fetchPeerProfile(peerUid: Long, adapter: ChatMessageAdapter) {
        viewLifecycleOwner.lifecycleScope.launch {
            val response = try {
                Client.appApi.getUserProfile(peerUid)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: return@launch
            val sameSession = SessionManager.loggedInUid == viewModel.selfUid
            val localFollowed = objectPool.currentUserFollowed(peerUid)
            val resolvedFollowed = if (followToggledLocally && localFollowed != null) {
                localFollowed
            } else {
                response.user?.is_followed ?: localFollowed
            }
            if (sameSession) {
                response.user?.let { freshUser ->
                    val mergedUser = if (followToggledLocally && localFollowed != null) {
                        freshUser.copy(is_followed = localFollowed)
                    } else {
                        freshUser
                    }
                    objectPool.updateUser(mergedUser)
                }
            }
            val existingWorks = peerSnapshot?.recentWorks.orEmpty()
            val snapshot = ChatWelcomeModel.fromUserResponse(
                peerUid = peerUid,
                response = response,
                fallbackName = baseTitle,
                followedOverride = resolvedFollowed,
                recentWorks = existingWorks,
            )
            applyPeerSnapshot(snapshot, adapter)

            peerVisualWorkType = ChatWelcomeModel.preferredVisualWorkType(response.profile)
            if (viewModel.pageState.value is PageState.Empty) {
                maybeFetchPeerRecentWorks(peerUid)
            }
        }
    }

    private fun maybeFetchPeerRecentWorks(peerUid: Long) {
        val workType = peerVisualWorkType ?: return
        if (recentWorksRequested) return
        recentWorksRequested = true
        viewLifecycleOwner.lifecycleScope.launch {
            val illusts = try {
                Client.appApi.getUserCreatedIllusts(peerUid, workType).illusts
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            val safeWorks = ChatWelcomeModel.pickSafePreviewWorks(
                candidates = illusts,
                isAllowed = ::isSafeWelcomeWork,
            )
            if (safeWorks.isNotEmpty()) {
                val latest = peerSnapshot?.copy(recentWorks = safeWorks) ?: return@launch
                peerSnapshot = latest
                welcomeView?.bindPeer(latest)
            }
        }
    }

    private fun isSafeWelcomeWork(illust: Illust): Boolean {
        if (runCatching { IllustMuteStore.isMuted(illust.id) }.getOrDefault(false)) return false
        val authorId = illust.user?.id ?: 0L
        if (authorId > 0L && runCatching { MutedUserStore.isMuted(authorId) }.getOrDefault(false)) return false
        val aiBlocked = runCatching {
            IllustNovelFilter.shouldHideAi(illust) || IllustNovelFilter.shouldBlurAi(illust)
        }.getOrDefault(false)
        return !aiBlocked
    }

    private suspend fun observeQuickStickers() {
        stickerRepository.state(StickerSource.SHAFT_CHAN).collect { state ->
            val stickers = (state as? StickerState.Ready)
                ?.data
                ?.catalog
                ?.packs
                ?.get(StickerCatalog.SHAFT_CHAN_TYPE)
                ?.stickers()
                .orEmpty()
            latestQuickStickers = stickers
            welcomeView?.bindQuickStickers(stickers)
        }
    }

    private suspend fun observePeerFollowState() {
        val peerUid = peerUidArg ?: return
        objectPool.observeFollowState(peerUid).collect { followState ->
            val followed = followState.isFollowed ?: return@collect
            peerSnapshot = peerSnapshot?.copy(isFollowed = followed)
            welcomeView?.updateFollowState(peerUid, followed)
        }
    }

    // ── Message actions ─────────────────────────────────────────────────

    private fun showMessageActions(msg: ChatMessageEntity) {
        MessageActionsSheet.newInstance(
            localKey = msg.localKey,
            content = msg.text,
            // Own messages need no name; others show who is being quoted, as on the bubble.
            sender = msg.displayName.takeIf { msg.uid != SessionManager.loggedInUid },
            canReply = ChatListViewModel.canReplyTo(msg),
            canForward = ChatListViewModel.canForward(msg),
        ).show(childFragmentManager, MessageActionsSheet.TAG)
    }

    private fun setupMessageActionResult() {
        childFragmentManager.setFragmentResultListener(
            MessageActionsSheet.REQUEST_KEY, viewLifecycleOwner
        ) { _, bundle ->
            val action = bundle.getString(MessageActionsSheet.RESULT_ACTION) ?: return@setFragmentResultListener
            val localKey = bundle.getString(MessageActionsSheet.RESULT_LOCAL_KEY) ?: return@setFragmentResultListener
            handleMessageAction(action, localKey)
        }
    }

    private fun handleMessageAction(action: String, localKey: String) {
        when (action) {
            MessageActionsSheet.ACTION_COPY -> copyMessage(localKey)
            MessageActionsSheet.ACTION_REPLY -> startReply(localKey)
            MessageActionsSheet.ACTION_FORWARD -> startSingleMessageForward(localKey)
            MessageActionsSheet.ACTION_MULTI_SELECT -> startMultiSelect(localKey)
            MessageActionsSheet.ACTION_DELETE -> confirmDeleteMessage(localKey)
        }
    }

    private fun copyMessage(localKey: String) {
        val msg = viewModel.messages.value.find { it.localKey == localKey } ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val record = ChatForwardRecordCodec.card(msg)
            val text = if (record != null) {
                val full = try {
                    recordRepository.load(record, viewModel.selfUid)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Toaster.showShort(
                        if (e.recordUnavailable()) getString(R.string.chat_forward_source_gone) else e.toUserMessage(requireContext()),
                    )
                    return@launch
                }
                ChatForwardRecordCodec.formatRecordTranscript(
                    full,
                    getString(R.string.chat_image_message),
                    getString(R.string.sticker_message),
                    getString(R.string.chat_forward_record_prefix),
                )
            } else {
                msg.text ?: return@launch
            }
            if (SessionManager.loggedInUid != viewModel.selfUid) return@launch
            val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("message", text))
            Toaster.showShort(getString(R.string.chat_copied_toast))
        }
    }

    // ── Multi-select & Forwarding (WeChat-exact flow + V3 UI) ───────────

    private fun startMultiSelect(initialLocalKey: String) {
        val msg = viewModel.messages.value.find { it.localKey == initialLocalKey } ?: return
        panelCoordinator?.dismiss()
        WitHaptics.contextOpen(binding.root)
        viewModel.enterMultiSelect(msg)
    }

    private fun startSingleMessageForward(localKey: String) {
        val msg = viewModel.messages.value.find { it.localKey == localKey } ?: return
        if (!ChatListViewModel.canForward(msg)) {
            Toaster.showShort(getString(R.string.chat_forward_unsent_blocked))
            return
        }
        if (!wsConnected) {
            Toaster.showShort(getString(R.string.chat_forward_not_connected))
            return
        }
        viewModel.pendingForward = ChatListViewModel.PendingForwardState(
            messages = listOf(msg),
            mode = ForwardMode.ONE_BY_ONE,
            isSingleDirect = true,
        )
        ChatForwardTargetSheet.newInstance(
            modeBadge = getString(R.string.chat_forward_single_badge),
            currentRoom = viewModel.room,
        ).show(childFragmentManager, ChatForwardTargetSheet.FRAGMENT_TAG)
    }

    private fun startMultiSelectForward() {
        val selected = viewModel.selectedMessagesChronologically()
        if (selected.isEmpty()) return
        if (selected.any { !ChatListViewModel.canForward(it) }) {
            WitHaptics.reject(binding.btnMultiForward)
            Toaster.showShort(getString(R.string.chat_forward_unsent_blocked))
            return
        }
        if (!wsConnected) {
            Toaster.showShort(getString(R.string.chat_forward_not_connected))
            return
        }
        val recordTitle = buildCombinedRecordTitle()
        val preview = buildChronologicalPreviewLines(selected, maxLines = 3)
        ChatForwardModeSheet.newInstance(
            count = selected.size,
            recordTitle = recordTitle,
            previewLines = preview,
        ).show(childFragmentManager, ChatForwardModeSheet.TAG)
    }

    private fun setupForwardSheetResults() {
        childFragmentManager.setFragmentResultListener(
            ChatForwardModeSheet.REQUEST_KEY, viewLifecycleOwner,
        ) { _, bundle ->
            val modeName = bundle.getString(ChatForwardModeSheet.RESULT_MODE)
                ?: return@setFragmentResultListener
            val mode = runCatching { ForwardMode.valueOf(modeName) }.getOrNull()
                ?: return@setFragmentResultListener
            val selected = viewModel.selectedMessagesChronologically()
            if (selected.isEmpty()) return@setFragmentResultListener
            if (selected.any { !ChatListViewModel.canForward(it) }) {
                Toaster.showShort(getString(R.string.chat_forward_unsent_blocked))
                return@setFragmentResultListener
            }
            val limit = ChatForwardRecordCodec.MAX_ONE_BY_ONE_FORWARD_COUNT
            if (mode == ForwardMode.ONE_BY_ONE && selected.size > limit) {
                Toaster.showShort(getString(R.string.chat_forward_one_by_one_limit_toast, limit))
                return@setFragmentResultListener
            }
            viewModel.pendingForward = ChatListViewModel.PendingForwardState(
                messages = selected,
                mode = mode,
                isSingleDirect = false,
            )
            val badge = when (mode) {
                ForwardMode.ONE_BY_ONE -> getString(R.string.chat_forward_mode_badge_one_by_one, selected.size)
                ForwardMode.COMBINED -> getString(R.string.chat_forward_mode_badge_combined, selected.size)
            }
            ChatForwardTargetSheet.newInstance(
                modeBadge = badge,
                currentRoom = viewModel.room,
            ).show(childFragmentManager, ChatForwardTargetSheet.FRAGMENT_TAG)
        }

        childFragmentManager.setFragmentResultListener(
            ChatForwardTargetSheet.REQUEST_KEY, viewLifecycleOwner,
        ) { _, bundle ->
            val pending = viewModel.pendingForward ?: return@setFragmentResultListener
            val targets = ChatForwardTargetSheet.parseTargets(
                bundle,
                globalFallbackTitle = getString(R.string.chat_room_global_title),
            )
            if (targets.isEmpty()) return@setFragmentResultListener
            val updated = pending.copy(targets = targets)
            viewModel.pendingForward = updated
            showForwardConfirmDialog(updated)
        }

        childFragmentManager.setFragmentResultListener(
            ChatForwardConfirmDialog.REQUEST_KEY, viewLifecycleOwner,
        ) { _, bundle ->
            val pending = viewModel.pendingForward ?: return@setFragmentResultListener
            viewModel.pendingForward = null
            if (pending.targets.isEmpty()) return@setFragmentResultListener
            val comment = bundle.getString(ChatForwardConfirmDialog.RESULT_COMMENT)
            (childFragmentManager.findFragmentByTag(ChatForwardTargetSheet.FRAGMENT_TAG) as? ChatForwardTargetSheet)?.dismiss()
            executeForward(pending, pending.targets, comment)
        }
    }

    private fun showForwardConfirmDialog(pending: ChatListViewModel.PendingForwardState) {
        if (pending.targets.isEmpty()) return
        val messages = pending.messages
        val recordTitle = buildCombinedRecordTitle()
        val previewBadge: String
        val previewLines: List<String>
        val totalCount: Int

        if (pending.isSingleDirect && messages.size == 1) {
            val single = messages.first()
            val nested = ChatForwardRecordCodec.card(single)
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
                previewLines = listOf(singlePreviewSnippet(single))
                totalCount = 1
            }
        } else if (pending.mode == ForwardMode.COMBINED) {
            previewBadge = "${getString(R.string.chat_forward_record_prefix)} $recordTitle"
            previewLines = buildChronologicalPreviewLines(messages, maxLines = 4)
            totalCount = messages.size
        } else {
            previewBadge = getString(R.string.chat_forward_confirm_one_by_one_badge, messages.size)
            previewLines = buildChronologicalPreviewLines(messages, maxLines = 4)
            totalCount = messages.size
        }

        ChatForwardConfirmDialog.newInstance(
            targets = pending.targets,
            previewBadge = previewBadge,
            previewLines = previewLines,
            totalCount = totalCount,
        ).show(childFragmentManager, ChatForwardConfirmDialog.TAG)
    }

    private fun executeForward(
        pending: ChatListViewModel.PendingForwardState,
        targets: List<ForwardTarget>,
        comment: String?,
    ) {
        val selfUid = viewModel.selfUid
        if (selfUid <= 0L || selfUid != SessionManager.loggedInUid) return
        val selfDisplayName = SessionManager.loggedInUser?.name?.takeIf { it.isNotBlank() }
        val peerDisplayName = resolvedPeerDisplayName()
        val newestFirst = pending.messages.asReversed()

        if (viewModel.multiSelect.value.active) {
            viewModel.exitMultiSelect()
        }

        forwardManager.forward(
            targets = targets,
            messages = pending.messages,
            newestFirst = newestFirst,
            mode = pending.mode,
            selfUid = selfUid,
            comment = comment,
            title = buildCombinedRecordTitle(),
            prefix = getString(R.string.chat_forward_record_prefix),
            names = buildMap {
                if (!isGlobalRoom) {
                    if (selfDisplayName != null) put(selfUid, selfDisplayName)
                    if (peerDisplayName != null) peerUidArg?.let { put(it, peerDisplayName) }
                }
            },
        )
        if (targets.any { it.peerUid != selfUid && it.roomId(selfUid) == viewModel.room }) {
            scrollToBottomOnNextUpdate = true
        }
    }

    override fun forwardPreviewAdapter(): RecyclerView.Adapter<*>? {
        val pending = viewModel.pendingForward ?: return null
        val record = ChatForwardRecordCodec.buildRecord(
            title = buildCombinedRecordTitle(),
            messages = pending.messages,
            newestFirstOrder = pending.messages.asReversed(),
            selfUid = viewModel.selfUid,
            selfDisplayName = SessionManager.loggedInUser?.name,
            peerDisplayName = resolvedPeerDisplayName(),
            isGlobalRoom = isGlobalRoom,
            imagePlaceholder = getString(R.string.chat_image_message),
            stickerPlaceholder = getString(R.string.sticker_message),
        )
        val preview = if (pending.mode == ForwardMode.COMBINED) {
            record
        } else {
            record.copy(items = record.items.map { it.copy(quote = null) })
        }
        return ChatForwardDetailFragment.previewAdapter(requireContext(), preview) { index ->
            val item = preview.items[index]
            val nested = item.nestedRecord ?: return@previewAdapter
            openForwardRecordDetail(pending.messages[index], nested)
        }
    }

    private fun buildCombinedRecordTitle(): String {
        val selfUid = SessionManager.loggedInUid
        val selfName = SessionManager.loggedInUser?.name?.takeIf { it.isNotBlank() }
            ?: viewModel.messages.value.firstOrNull { it.uid == selfUid }?.displayName
        return ChatForwardRecordCodec.buildCombinedTitle(
            isGlobalRoom = isGlobalRoom,
            selfUid = selfUid,
            selfDisplayName = selfName,
            peerUid = peerUidArg,
            peerDisplayName = resolvedPeerDisplayName(),
            globalTitle = getString(R.string.chat_forward_record_title_global),
            dmTitleBuilder = { s, p -> getString(R.string.chat_forward_record_title_dm, s, p) },
        )
    }

    private fun buildChronologicalPreviewLines(
        orderedMessages: List<ChatMessageEntity>,
        maxLines: Int,
    ): List<String> {
        val selfUid = SessionManager.loggedInUid
        val selfName = SessionManager.loggedInUser?.name?.takeIf { it.isNotBlank() }
            ?: getString(R.string.chat_self_label)
        val peerName = resolvedPeerDisplayName()
        return orderedMessages.take(maxLines).map { msg ->
            val raw = msg.displayName?.takeIf { it.isNotBlank() }
            val custom = raw?.takeUnless { ChatForwardRecordCodec.isDefaultAnonymousName(it, msg.uid) }
            val sender = when {
                msg.uid == selfUid -> if (!isGlobalRoom) custom ?: selfName else raw ?: selfName
                !isGlobalRoom -> custom ?: peerName ?: raw ?: "匿名_${msg.uid}"
                else -> raw ?: "匿名_${msg.uid}"
            }
            "$sender: ${singlePreviewSnippet(msg)}"
        }
    }

    private fun singlePreviewSnippet(msg: ChatMessageEntity): String = when {
        msg.forwardPreview != null || ChatForwardRecordCodec.isForwardRecord(msg.text) -> ChatForwardRecordCodec.displaySummary(msg.text)
        msg.hasAttachment -> getString(R.string.chat_image_message)
        msg.stickerId != null -> getString(R.string.sticker_message)
        else -> msg.text.orEmpty().replace('\n', ' ').trim()
    }

    private fun copySelectedMessages() {
        val selected = viewModel.selectedMessagesChronologically()
        if (selected.isEmpty()) return
        val selfUid = SessionManager.loggedInUid
        val selfName = SessionManager.loggedInUser?.name?.takeIf { it.isNotBlank() }
        val peerName = resolvedPeerDisplayName()
        val text = ChatForwardRecordCodec.formatCopyTranscript(
            messages = selected,
            newestFirstOrder = viewModel.messages.value,
            selfUid = selfUid,
            selfDisplayName = selfName,
            peerDisplayName = peerName,
            isGlobalRoom = isGlobalRoom,
            imagePlaceholder = getString(R.string.chat_image_message),
            stickerPlaceholder = getString(R.string.sticker_message),
            recordPrefix = getString(R.string.chat_forward_record_prefix),
        )
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("messages", text))
        WitHaptics.confirm(binding.root)
        Toaster.showShort(getString(R.string.chat_multi_copied_toast, selected.size))
        viewModel.exitMultiSelect()
    }

    private fun confirmDeleteSelectedMessages() {
        val count = viewModel.multiSelect.value.count
        if (count <= 0) return
        WitDialog.MessageDialogBuilder(requireContext())
            .setTitle(getString(R.string.chat_multi_delete_title))
            .setMessage(getString(R.string.chat_multi_delete_message, count))
            .addAction(getString(android.R.string.cancel)) { d, _ -> d.dismiss() }
            .addAction(0, getString(R.string.chat_action_delete), WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                viewModel.deleteSelectedMessages()
                Toaster.showShort(getString(R.string.chat_multi_deleted_toast, count))
            }
            .create()
            .show()
    }

    private fun openForwardRecordDetail(msg: ChatMessageEntity, record: ChatForwardRecord) {
        val ctx = context ?: return
        startActivity(
            ChatForwardDetailFragment.buildIntent(
                context = ctx,
                record = record,
                ownerUid = msg.uid,
                messageRef = msg.clientMsgId,
            ),
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupMultiSelectBar() {
        val ctx = requireContext()
        val palette = chatPalette(ctx)
        val d = resources.displayMetrics.density
        val hairline = maxOf(1, (0.5f * d).toInt())
        val surface = palette.chatComposerSurface()

        binding.multiSelectBar.background = LayerDrawable(
            arrayOf(
                GradientDrawable().apply { setColor(palette.cardHairline) },
                GradientDrawable().apply { setColor(surface) },
            ),
        ).apply { setLayerInset(1, 0, hairline, 0, 0) }

        val baseBottom = binding.multiSelectBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.multiSelectBar) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            v.updatePadding(bottom = baseBottom + bottom)
            insets
        }

        binding.tvMultiForward.typeface = ctx.v3Font(600)

        fun attachPressScale(v: View) {
            v.setOnTouchListener { target, ev ->
                if (!target.isEnabled) return@setOnTouchListener false
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> target.animate().scaleX(0.95f).scaleY(0.95f).setDuration(80L).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        target.animate().scaleX(1f).scaleY(1f).setDuration(130L).start()
                }
                false
            }
        }
        attachPressScale(binding.btnMultiForward)
        attachPressScale(binding.btnMultiCopy)
        attachPressScale(binding.btnMultiDelete)

        binding.btnMultiForward.setOnClickListener { v ->
            WitHaptics.selection(v)
            startMultiSelectForward()
        }
        binding.btnMultiCopy.setOnClickListener { v ->
            WitHaptics.selection(v)
            copySelectedMessages()
        }
        binding.btnMultiDelete.setOnClickListener { v ->
            WitHaptics.selection(v)
            confirmDeleteSelectedMessages()
        }

        // Toolbar "清空" pill setup
        val hostContext = activity ?: ctx
        val onBar = ToolbarThemeColors.foreground(hostContext)
        toolbarEndAction?.apply {
            text = getString(R.string.chat_multi_clear_selection)
            typeface = ctx.v3Font(600)
            setTextColor(onBar)
            background = RippleDrawable(
                ColorStateList.valueOf(V3Palette.withAlpha(onBar, 0.22f)),
                GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(V3Palette.withAlpha(onBar, 0.16f))
                },
                GradientDrawable().apply { cornerRadius = 999f; setColor(Color.WHITE) },
            )
            setOnClickListener { v ->
                WitHaptics.tick(v)
                viewModel.clearSelection()
            }
        }

        refreshMultiSelectBarVisuals(count = 0)
    }

    private fun refreshMultiSelectBarVisuals(count: Int) {
        val ctx = requireContext()
        val palette = chatPalette(ctx)
        val d = resources.displayMetrics.density
        val surface = palette.chatComposerSurface()
        val hasSelection = count > 0

        binding.btnMultiForward.isEnabled = hasSelection
        binding.btnMultiCopy.isEnabled = hasSelection
        binding.btnMultiDelete.isEnabled = hasSelection

        val forwardBg = if (hasSelection) {
            palette.pillPrimary(999f)
        } else {
            GradientDrawable().apply {
                cornerRadius = 999f
                setColor(ColorUtils.compositeColors(palette.alpha15, surface))
            }
        }
        val forwardFg = if (hasSelection) {
            palette.onPrimary
        } else {
            V3Palette.withAlpha(palette.textAccent, 0.45f)
        }
        binding.btnMultiForward.background = RippleDrawable(
            ColorStateList.valueOf(V3Palette.withAlpha(forwardFg, 0.22f)),
            forwardBg,
            GradientDrawable().apply { cornerRadius = 999f; setColor(Color.WHITE) },
        )
        binding.ivMultiForward.imageTintList = ColorStateList.valueOf(forwardFg)
        binding.tvMultiForward.setTextColor(forwardFg)
        binding.tvMultiForward.text = if (hasSelection) {
            getString(R.string.chat_multi_forward_with_count, count)
        } else {
            getString(R.string.chat_action_forward)
        }

        val squircle = 16f * d
        val copyAccent = palette.textAccent
        binding.btnMultiCopy.background = RippleDrawable(
            ColorStateList.valueOf(palette.alpha20),
            GradientDrawable().apply {
                cornerRadius = squircle
                setColor(ColorUtils.compositeColors(palette.alpha15, surface))
            },
            GradientDrawable().apply { cornerRadius = squircle; setColor(Color.WHITE) },
        )
        binding.ivMultiCopy.imageTintList = ColorStateList.valueOf(copyAccent)
        binding.btnMultiCopy.alpha = if (hasSelection) 1f else 0.42f

        val danger = ContextCompat.getColor(ctx, R.color.v3_danger)
        binding.btnMultiDelete.background = RippleDrawable(
            ColorStateList.valueOf(V3Palette.withAlpha(danger, 0.20f)),
            GradientDrawable().apply {
                cornerRadius = squircle
                setColor(ColorUtils.compositeColors(V3Palette.withAlpha(danger, 0.14f), surface))
            },
            GradientDrawable().apply { cornerRadius = squircle; setColor(Color.WHITE) },
        )
        binding.ivMultiDelete.imageTintList = ColorStateList.valueOf(danger)
        binding.btnMultiDelete.alpha = if (hasSelection) 1f else 0.42f
    }

    private fun setupForwardProgressPill() {
        val ctx = requireContext()
        val palette = chatPalette(ctx)
        val d = resources.displayMetrics.density
        binding.forwardProgressPill.background = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(palette.cardFill)
            setStroke(maxOf(1, (0.75f * d).toInt()), palette.cardHairline)
        }
        binding.forwardProgressSpinner.setIndicatorColor(palette.textAccent)
        binding.forwardProgressSpinner.trackColor = palette.alpha15
        binding.tvForwardProgress.typeface = ctx.v3Font(600)
    }

    private suspend fun observeMultiSelect(adapter: ChatMessageAdapter) {
        viewModel.multiSelect.collect { state ->
            multiSelectBackCallback?.isEnabled = state.active
            adapter.updateSelection(state.active, state.selectedKeys)
            applyMultiSelectChrome(state)
        }
    }

    private fun applyMultiSelectChrome(state: ChatListViewModel.MultiSelectState) {
        val hostContext = activity ?: requireContext()
        val onBar = ToolbarThemeColors.foreground(hostContext)
        val toolbar = view?.findViewById<Toolbar>(R.id.toolbar)
        val d = resources.displayMetrics.density
        val modeChanged = lastToolbarMultiSelectActive != state.active
        lastToolbarMultiSelectActive = state.active

        if (state.active) {
            titleView?.text = if (state.count > 0) {
                getString(R.string.chat_multi_selected_count, state.count)
            } else {
                getString(R.string.chat_multi_select_title)
            }
            subtitleView?.apply {
                isVisible = true
                text = getString(R.string.chat_multi_range_hint)
            }
            toolbarEndAction?.isVisible = state.count > 0
            toolbarPeerAvatarBtn?.isVisible = false
            if (modeChanged) {
                toolbar?.apply {
                    navigationIcon = ContextCompat.getDrawable(hostContext, R.drawable.ic_close_black_24dp)
                        ?.mutate()?.apply { setTint(onBar) }
                    setNavigationOnClickListener {
                        WitHaptics.tick(this)
                        viewModel.exitMultiSelect()
                    }
                }
            }
            refreshMultiSelectBarVisuals(state.count)

            if (!multiSelectBarVisible) {
                multiSelectBarVisible = true
                binding.composer.root.visibility = View.GONE
                binding.emojiPanel.visibility = View.GONE
                binding.multiSelectBar.apply {
                    animate().cancel()
                    alpha = 0f
                    translationY = 22f * d
                    visibility = View.VISIBLE
                    ViewCompat.requestApplyInsets(this)
                    animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(200L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                }
            }
        } else {
            toolbarEndAction?.isVisible = false
            toolbarPeerAvatarBtn?.isVisible = !isGlobalRoom
            refreshNormalToolbarSubtitle()
            if (modeChanged) {
                toolbar?.apply {
                    navigationIcon = ContextCompat.getDrawable(hostContext, R.drawable.ic_toolbar_back_24)
                        ?.mutate()?.apply { setTint(onBar) }
                    setNavigationOnClickListener {
                        requireActivity().onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
            // Restore normal toolbar title (respecting active peer typing state)
            val typing = viewModel.peerTyping.value
            titleView?.text = if (typing.isTyping) {
                val name = typing.displayName?.takeIf { it.isNotBlank() }
                if (name != null) getString(R.string.chat_peer_typing, name)
                else getString(R.string.chat_peer_typing_anon)
            } else {
                baseTitle
            }

            if (multiSelectBarVisible) {
                multiSelectBarVisible = false
                binding.multiSelectBar.apply {
                    animate().cancel()
                    animate()
                        .alpha(0f)
                        .translationY(18f * d)
                        .setDuration(150L)
                        .withEndAction {
                            if (!multiSelectBarVisible) visibility = View.GONE
                        }
                        .start()
                }
                binding.composer.root.apply {
                    animate().cancel()
                    alpha = 0f
                    visibility = View.VISIBLE
                    animate().alpha(1f).setDuration(170L).start()
                }
            }
        }
    }

    private suspend fun observeForwardProgress() {
        forwardManager.progress.collect { state ->
            when (state) {
                ForwardProgress.Idle -> {
                    binding.forwardProgressPill.isVisible = false
                }
                is ForwardProgress.Sending -> {
                    binding.forwardProgressPill.isVisible = true
                    binding.tvForwardProgress.text = getString(
                        R.string.chat_forward_sending_progress,
                        state.targetTitle,
                        (state.completed + 1).coerceAtMost(state.total),
                        state.total,
                    )
                }
            }
        }
    }

    private fun confirmDeleteMessage(localKey: String) {
        WitDialog.MessageDialogBuilder(requireContext())
            .setTitle("删除消息")
            .setMessage("确定要删除这条消息吗？")
            .addAction("取消") { d, _ -> d.dismiss() }
            .addAction(0, "删除", WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                deleteMessage(localKey)
            }
            .create()
            .show()
    }

    private fun deleteMessage(localKey: String) {
        val dao = ChatDatabase.getInstance(requireContext()).chatMessageDao()
        viewLifecycleOwner.lifecycleScope.launch {
            dao.deleteByLocalKey(localKey)
            Toaster.showShort("已删除")
        }
    }

    // ── Reply (quote) ───────────────────────────────────────────────────

    /**
     * Long-press → 回复: arm the VM's reply target (it owns the state so the
     * strip survives rotation) and pop the keyboard so the user can type
     * straight away. The strip itself is bound reactively in [observeReplyTarget].
     */
    private fun startReply(localKey: String) {
        val msg = viewModel.messages.value.find { it.localKey == localKey } ?: return
        viewModel.setReplyTarget(msg)
        panelCoordinator?.switchToKeyboard() ?: binding.composer.etInput.requestFocus()
    }

    private fun setupReplyBar() {
        replyBarShown = false
        binding.composer.replyBar.visibility = View.GONE
        binding.composer.btnReplyBarClose.setOnClickListener {
            WitHaptics.tick(it)
            viewModel.clearReplyTarget()
        }
    }

    /** Bind the composer's quote strip to the VM's reply target (show / update / hide). */
    private suspend fun observeReplyTarget() {
        viewModel.replyTarget.collect { target ->
            if (target == null) {
                hideReplyBar()
                return@collect
            }
            val name = when {
                target.uid == SessionManager.loggedInUid -> getString(R.string.chat_self_label)
                !target.displayName.isNullOrBlank() -> target.displayName
                else -> "匿名_${target.uid}"
            }
            binding.composer.tvReplyBarName.text = getString(R.string.chat_reply_bar_title, name)
            binding.composer.tvReplyBarText.text =
                ChatForwardRecordCodec.displaySummary(target.text).replace('\n', ' ')
            showReplyBar()
        }
    }

    private fun showReplyBar() {
        if (replyBarShown) return
        replyBarShown = true
        val d = resources.displayMetrics.density
        binding.composer.replyBar.apply {
            animate().cancel()
            alpha = 0f
            translationY = 8 * d
            visibility = View.VISIBLE
            animate().alpha(1f).translationY(0f)
                .setDuration(180L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun hideReplyBar() {
        if (!replyBarShown) {
            binding.composer.replyBar.visibility = View.GONE
            return
        }
        replyBarShown = false
        val d = resources.displayMetrics.density
        binding.composer.replyBar.apply {
            animate().cancel()
            animate().alpha(0f).translationY(6 * d)
                .setDuration(140L)
                .withEndAction {
                    // The VM may have armed a new target during the fade.
                    if (!replyBarShown) visibility = View.GONE
                }
                .start()
        }
    }

    /**
     * Tap on a quote → scroll to the original message and flash it. The
     * quoted key is the original's localKey (= its client_msg_id); if it's
     * older than what's loaded, say so rather than silently doing nothing.
     */
    private fun jumpToMessage(localKey: String) {
        val adapter = chatAdapter ?: return
        val rv = binding.recyclerView
        if (!adapter.flashMessage(localKey, rv)) {
            Toaster.showShort(getString(R.string.chat_reply_original_not_loaded))
            return
        }
        val pos = adapter.positionOf(localKey)
        if (pos >= 0) rv.smoothScrollToPosition(pos)
    }

    // ── Input bar ───────────────────────────────────────────────────────

    private fun setupInput() {
        binding.composer.applyChatComposerStyle()
        binding.emojiPanel.setBackgroundColor(chatPalette(requireContext()).chatComposerSurface())
        binding.composer.etInput.doAfterTextChanged { text ->
            refreshSendEnabled()
            // Outbound typing signal — DM-only, VM short-circuits global.
            // VM debounces internally (~4s between start frames), so it's
            // safe to call on every keystroke. Empty input → explicit stop
            // so peer's indicator clears the instant the user deletes
            // everything, not after the 5s timeout on their end.
            if (text.isNullOrEmpty()) {
                viewModel.notifyTypingStop()
            } else {
                viewModel.notifyTyping()
            }
        }
        binding.composer.btnSend.setOnClickListener { sendMessage() }
        binding.composer.photoAction.isVisible = true
        binding.composer.btnPhoto.setOnClickListener {
            choosePhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        refreshSendEnabled()
    }

    private fun refreshSendEnabled() {
        // Public room closed by admin → lock the input entirely so a rejected
        // message is never optimistically appended in the first place (vs the
        // reactive removal fallback in observeServerErrors). 1v1 is never gated.
        val closed = isGlobalRoom && globalSendClosed
        val uploadingImage = viewModel.photoState.value is ChatListViewModel.PhotoState.Uploading
        val hasText = !binding.composer.etInput.text.isNullOrBlank()
        binding.composer.btnSend.isEnabled = hasText && wsConnected && !rateLimitCoolDown && !closed
        binding.composer.btnPhoto.isEnabled = wsConnected && !rateLimitCoolDown && !closed && !uploadingImage
        binding.composer.btnPhoto.visibility = if (uploadingImage) View.INVISIBLE else View.VISIBLE
        binding.composer.photoUploadProgress.isVisible = uploadingImage
        binding.composer.etInput.isEnabled = !closed
        binding.composer.etInput.hint = getString(
            if (closed) R.string.chat_global_closed_hint else R.string.chat_input_hint
        )
        syncWelcomeComposerAvailability()
    }

    /**
     * Track the public-room send switch (gateway merges hello + live
     * `global_send_state` pushes). When it closes while the user sits in the
     * global room, lock input immediately — no flash, nothing appended. Reopens
     * re-enable live. Tracked for all rooms but only *gates* the global room.
     */
    private suspend fun observeGlobalSendState() {
        gateway.globalSendEnabled.collect { enabled ->
            globalSendClosed = !enabled
            refreshSendEnabled()
            if (isGlobalRoom) refreshNormalToolbarSubtitle()
        }
    }

    private fun sendSticker(stickerId: Long) {
        if (!wsConnected || rateLimitCoolDown || (isGlobalRoom && globalSendClosed)) {
            Toaster.showShort("发送失败,请稍后重试")
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            if (!viewModel.sendText(getString(R.string.sticker_message), stickerId = stickerId)) {
                Toaster.showShort("发送失败,请稍后重试")
                return@launch
            }
            WitHaptics.tick(binding.composer.btnEmoji)
            scrollToBottomOnNextUpdate = true
        }
    }

    /**
     * VM owns the full optimistic-send lifecycle (doc §4.3):
     * generates `client_msg_id`, writes the local row `state=Sending`,
     * dispatches via gateway, and listens for the WS echo to flip
     * `state=Delivered`. UI here just collects the boolean accept signal
     * for the immediate Toast + input clear.
     */
    private fun sendMessage() {
        val text = binding.composer.etInput.text?.toString()?.trim() ?: return
        if (text.isEmpty()) return
        viewLifecycleOwner.lifecycleScope.launch {
            val accepted = viewModel.sendText(text)
            if (!accepted) {
                Toaster.showShort("发送失败,请稍后重试")
                return@launch
            }
            WitHaptics.tick(binding.composer.btnSend)
            // `.clear()` triggers TextWatcher synchronously → the
            // doAfterTextChanged listener calls notifyTypingStop() in the
            // same call stack. No explicit follow-up call needed here.
            binding.composer.etInput.text?.clear()
            scrollToBottomOnNextUpdate = true
        }
    }

    // ── Observers ───────────────────────────────────────────────────────

    private suspend fun observePageState() {
        viewModel.pageState.collect { state ->
            if (state is PageState.Empty) {
                ensureEmptyWelcomeView()
                peerUidArg?.let(::maybeFetchPeerRecentWorks)
            } else {
                releaseEmptyWelcomeView()
            }
            binding.stateLayout.setState(state)
        }
    }

    private suspend fun observePagingFooter(footerAdapter: PagingFooterAdapter) {
        viewModel.pagingState.collect { state ->
            footerAdapter.setPagingState(state)
        }
    }

    private suspend fun observeConnection() {
        gateway.state.collect { state ->
            wsConnected = state is WebSocketState.Connected
            refreshSendEnabled()
        }
    }

    /**
     * Per doc §3.2 / §12: server `err` frames with `client_msg_id` anchor
     * to a specific local row (mark Failed); without cmid, the VM
     * falls back to "most recent Sending". Additionally, `rate_limited`
     * triggers the 1-second input cool-down.
     *
     * `collectLatest` cancels the prior body on each new err so a back-to-
     * back rate_limited resets the cool-down timer rather than stacking.
     */
    private suspend fun observeServerErrors() {
        forwardManager.composerErrors.collectLatest { err ->
            val photoError = viewModel.rejectPhotoSend(err.clientMsgId)
            // global_send_disabled = 管理员关闭了公共聊天室发言:重试无意义,这条
            // 消息从未被接受,直接移除该乐观行(否则会留一条看着像已发的气泡)。
            // 其余错误维持"标记 Failed"语义(用户可重试),cmid==null 时 VM 兜底
            // 锚定到最近一条 Sending 行。
            if (!photoError && err.code == "global_send_disabled") {
                viewModel.removeByClientMsgId(err.clientMsgId)
            } else if (!photoError) {
                viewModel.markFailedByClientMsgId(err.clientMsgId)
            }

            if (err.code == "rate_limited") {
                rateLimitCoolDown = true
                refreshSendEnabled()
                Toaster.showShort("发送太频繁,请稍候")
                delay(1_000)
                rateLimitCoolDown = false
                refreshSendEnabled()
            } else if (!photoError) {
                Toaster.showShort(friendlyChatErrorMessage(err))
            }
        }
    }

    /**
     * 把服务端 err 帧转成用户能看懂的中文提示,绝不把机器码(如
     * `global_send_disabled`)直接甩给用户。优先级:
     *   1. 服务端下发的 [ChatFrame.Err.message](策略类错误会带,服务端可改词
     *      而不用发版);
     *   2. 客户端按 code 的兜底映射;
     *   3. 通用文案。
     */
    private fun friendlyChatErrorMessage(err: ChatFrame.Err): String {
        err.message?.takeIf { it.isNotBlank() }?.let { return it }
        return when (err.code) {
            "global_send_disabled"  -> "聊天室已关闭发言"
            "room_forbidden"        -> "无法发送到该聊天"
            "self_chat_not_allowed" -> "不能给自己发消息"
            "bad_text_length"       -> "消息为空或过长"
            "bad_text"              -> "消息内容无效"
            "bad_illust_id"         -> "插画 ID 无效"
            "bad_client_msg_id"     -> "消息标识无效"
            "frame_too_large"       -> "消息过大"
            "bad_reply_to"          -> "回复目标无效"
            "reply_target_not_found" -> "原消息已不存在,无法回复"
            else                    -> "发送失败,请稍后重试"
        }
    }

    /**
     * Doc §1.1 "同 uid 顶号": server sent close(1008, "replaced") because
     * the same uid logged in on another device and pushed the max-5
     * per-uid connection cap over. Show a dedicated toast — do NOT
     * trigger reconnect (`DEFAULT_SHOULD_RECONNECT` already excludes 1008
     * from FATAL_CLOSE_CODES; user must explicitly come back).
     */
    private suspend fun observeReplacedByOtherDevice() {
        gateway.replacedByOtherDevice.collect {
            Toaster.showLong("账号在其它设备登录,聊天已断开")
        }
    }

    /**
     * Doc §2.2 / §7.3: 401 on the handshake (`bad_sig` / `bad_ts` /
     * `ts_skew` / `bad_uid`) is **fatal** — retrying with the same
     * credentials won't help. Surface a concrete user-actionable message
     * so they aren't left wondering why the input is greyed out forever.
     */
    private suspend fun observeFatalAuth() {
        gateway.fatalAuth.collect {
            Toaster.showLong("聊天认证失败 — 请检查系统时间是否正确,或重新登录")
        }
    }

    /**
     * 微信式 typing 指示:对方打字期间 toolbar title 整个替换成
     * 「xxx 正在输入…」/「对方正在输入…」,停止打字立即恢复到 [baseTitle]
     * (=peer 真实昵称 / 全员公屏标题)。
     *
     * Server 只在 DM 房间转发 typing 帧,VM 已经在 global 短路 —— 这个
     * collector 在 global 房里 peerTyping 恒为 Idle,无副作用。
     *
     * Display name 优先取 typing 帧自带的 display_name (canonical,跟
     * msg-bubble 命名一致);缺省时回退到 anon 文案。
     */
    private suspend fun observePeerTyping() {
        viewModel.peerTyping.collect { state ->
            if (viewModel.multiSelect.value.active) return@collect
            val tv = titleView ?: return@collect
            tv.text = if (state.isTyping) {
                val name = state.displayName?.takeIf { it.isNotBlank() }
                if (name != null) getString(R.string.chat_peer_typing, name)
                else getString(R.string.chat_peer_typing_anon)
            } else {
                baseTitle
            }
        }
    }

    private suspend fun observeMessages(
        chatAdapter: ChatMessageAdapter,
        footerAdapter: PagingFooterAdapter,
        layoutManager: LinearLayoutManager,
    ) {
        viewModel.messages.collect { messages ->
            val wasAtBottom = layoutManager.findFirstVisibleItemPosition() <= 1
            val ownSend = scrollToBottomOnNextUpdate
            // A brand-new newest row (position 0 changed) means an inbound/own
            // message — NOT a pagination load, which only grows the older tail.
            val newestKey = messages.firstOrNull()?.localKey
            val isNewIncoming = lastNewestKey != null &&
                newestKey != null && newestKey != lastNewestKey
            lastNewestKey = newestKey

            chatAdapter.submitList(messages) {
                footerAdapter.setPagingState(viewModel.pagingState.value)

                if ((wasAtBottom || ownSend) && messages.isNotEmpty()) {
                    binding.recyclerView.scrollToPosition(0)
                    scrollToBottomOnNextUpdate = false
                    resetNewMsgPill()
                    if (isNewIncoming || ownSend) animateNewestBubbleIn()
                } else if (isNewIncoming) {
                    // New message while the user is reading older history →
                    // surface the "N 条新消息" pill instead of yanking them down.
                    newMsgCount++
                    showNewMsgPill()
                }

                binding.recyclerView.post { paginateIfNeeded() }
            }
        }
    }

    private fun showNewMsgPill() {
        binding.newMsgPill.visibility = View.VISIBLE
        binding.newMsgPill.text = getString(R.string.chat_new_messages, newMsgCount)
    }

    private fun resetNewMsgPill() {
        newMsgCount = 0
        binding.newMsgPill.visibility = View.GONE
    }

    /** Subtle fade + rise on the newest bubble when it lands at the bottom. */
    private fun animateNewestBubbleIn() {
        binding.recyclerView.post {
            val vh = binding.recyclerView.findViewHolderForLayoutPosition(0) ?: return@post
            val v = vh.itemView
            v.translationY = 14f * resources.displayMetrics.density
            v.alpha = 0f
            v.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(240L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun paginateIfNeeded() {
        val lm = binding.recyclerView.layoutManager as? LinearLayoutManager ?: return
        val total = chatAdapter?.itemCount ?: return
        if (total == 0) return
        val lastVisible = lm.findLastVisibleItemPosition()
        if (lastVisible >= 0 && total - 1 - lastVisible <= PREFETCH_THRESHOLD) {
            viewModel.loadOlder()
        }
    }

    override fun onResume() {
        super.onResume()
        // Authoritatively tell ChatBannerBridge which room is foreground so it
        // suppresses banners for it (vs the bridge guessing from Activity state).
        gateway.enterChatRoom(viewModel.room)
        val window = requireActivity().window
        previousSoftInputMode = window.attributes.softInputMode
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    override fun onPause() {
        super.onPause()
        // Guarded exit tolerates resume/pause reordering across a room switch.
        gateway.exitChatRoom(viewModel.room)
        if (previousSoftInputMode != INVALID_SOFT_INPUT_MODE) {
            requireActivity().window.setSoftInputMode(previousSoftInputMode)
            previousSoftInputMode = INVALID_SOFT_INPUT_MODE
        }
    }

    override fun onDestroyView() {
        photoRetryDialog?.dismiss()
        photoRetryDialog = null
        multiSelectBackCallback = null
        multiSelectBarVisible = false
        lastToolbarMultiSelectActive = null
        toolbarPeerAvatar?.clearGlideOnRecycle()
        lastToolbarAvatarUrl = null
        releaseEmptyWelcomeView()
        peerSnapshot = null
        peerVisualWorkType = null
        latestQuickStickers = emptyList()
        recentWorksRequested = false
        followToggledLocally = false
        view?.findViewById<RecyclerView>(R.id.recycler_view)?.adapter = null
        chatAdapter = null
        inlineStickers?.setActive(false)
        inlineStickers = null
        panelCoordinator = null
        super.onDestroyView()
    }

    companion object {
        private const val PREFETCH_THRESHOLD = 5
        /** Sentinel — softInputMode is a packed int; -1 is never a valid combo. */
        private const val INVALID_SOFT_INPUT_MODE = -1

        /** Fragment-arg key: peer pixiv uid for 1v1; absent / 0 → global room. */
        const val ARG_PEER_UID = "peerUid"

        /** Builder for the global chat fragment (default). */
        fun newInstanceGlobal(): DemoChatListFragment = DemoChatListFragment()

        /** Builder for a 1v1 chat fragment with the given peer pixiv uid. */
        fun newInstanceForPeer(peerUid: Long): DemoChatListFragment =
            DemoChatListFragment().apply { arguments = bundleOf(ARG_PEER_UID to peerUid) }
    }
}
