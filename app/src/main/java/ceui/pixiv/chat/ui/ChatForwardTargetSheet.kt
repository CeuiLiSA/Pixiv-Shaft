package ceui.pixiv.chat.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.TextUtils
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.utils.GlideUrlChild
import ceui.pixiv.api.Client
import ceui.pixiv.chat.api.ChatConversationsRepository
import ceui.pixiv.chat.api.ChatThreadId
import ceui.pixiv.chat.api.ShaftChatGateway
import ceui.pixiv.chat.forward.ChatForwardRecordCodec
import ceui.pixiv.chat.forward.ForwardTarget
import ceui.pixiv.session.SessionManager
import ceui.pixiv.witstudio.dialog.WitBottomSheet
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.shape.ShapeAppearanceModel
import com.hjq.toast.Toaster
import dagger.hilt.android.AndroidEntryPoint
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * WeChat-exact target conversation picker ("选择聊天") in V3 design language:
 *  - Single-pick by default (1-tap straight to confirm dialog)
 *  - Top-right `多选` toggle enables WeChat-style multi-recipient picking (up to 9 chats),
 *    with animated bottom send bar (`发送 · N`)
 *  - Instant search across recent conversations + direct Pixiv UID lookup
 *  - Pinned 公屏闲聊 gradient card (respects `gateway.globalSendEnabled`)
 *  - Safe lifecycle management: pre-captured localized strings, cancellable load/avatar jobs,
 *    and `repeatOnLifecycle(STARTED)` for gateway state so dismissing mid-load can never crash.
 */
@AndroidEntryPoint
class ChatForwardTargetSheet : AppCompatDialogFragment() {

    @Inject lateinit var gateway: ShaftChatGateway

    private val repo = ChatConversationsRepository()
    private val avatarCache = HashMap<Long, String?>()
    private val nameCache = HashMap<Long, String?>()
    private val pendingAvatars = HashSet<Long>()
    private val avatarJobs = ArrayList<Job>()

    private var allEntries: List<ChatRoomEntry> = emptyList()
    private var currentQuery: String = ""
    private var globalSendEnabled: Boolean = true
    private var multiSelectTargets: Boolean = false
    private val selectedTargets = LinkedHashMap<String, ForwardTarget>()
    private var directLookupEntry: TargetRow.DirectUid? = null
    private var loadJob: Job? = null
    private var directLookupJob: Job? = null

    // Pre-captured localized strings (safe to read after async completion without requiring attached Context)
    private var strGlobalTitle: String = ""
    private var strGlobalSubtitle: String = ""
    private var strGlobalClosed: String = ""
    private var strRecentSection: String = ""
    private var strMultiToggle: String = ""
    private var strSingleToggle: String = ""
    private var strMaxTargetsToast: String = ""
    private var strSendConfirm: String = ""
    private var strSendWithCountFmt: String = ""
    private var strSelectedSummaryFmt: String = ""

    private var targetAdapter: TargetAdapter? = null
    private var loadingView: View? = null
    private var emptyView: TextView? = null
    private var errorGroup: View? = null
    private var recyclerView: RecyclerView? = null
    private var multiToggleBtn: TextView? = null
    private var multiConfirmBar: View? = null
    private var multiSummaryTv: TextView? = null
    private var multiSendBtn: TextView? = null
    private var cachedPalette: V3Palette? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val palette = chatPalette(ctx).also { cachedPalette = it }
        val d = resources.displayMetrics.density
        fun dp(v: Float): Int = (v * d + 0.5f).toInt()

        strGlobalTitle = ctx.getString(R.string.chat_room_global_title)
        strGlobalSubtitle = ctx.getString(R.string.chat_forward_global_subtitle)
        strGlobalClosed = ctx.getString(R.string.chat_global_closed_hint)
        strRecentSection = ctx.getString(R.string.chat_forward_recent_section)
        strMultiToggle = ctx.getString(R.string.chat_action_multi_select)
        strSingleToggle = ctx.getString(R.string.chat_forward_single_select)
        strMaxTargetsToast = ctx.getString(
            R.string.chat_forward_max_targets_toast,
            ChatForwardRecordCodec.MAX_FORWARD_TARGETS,
        )
        strSendConfirm = ctx.getString(R.string.chat_forward_confirm_send)
        strSendWithCountFmt = ctx.getString(R.string.chat_forward_send_multi_targets)
        strSelectedSummaryFmt = ctx.getString(R.string.chat_forward_selected_targets_summary)

        val args = requireArguments()
        val modeBadge = args.getString(ARG_MODE_BADGE).orEmpty()
        val currentRoom = args.getString(ARG_CURRENT_ROOM).orEmpty()

        val text1 = ContextCompat.getColor(ctx, R.color.v3_text_1)
        val text2 = ContextCompat.getColor(ctx, R.color.v3_text_2)
        val hairline = maxOf(1, dp(0.5f))
        val listHeight = minOf((resources.displayMetrics.heightPixels * 0.52f).toInt(), dp(420f))

        lateinit var contentHost: FrameLayout
        val root = object : LinearLayout(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                    val avail = MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom
                    var fixed = 0
                    for (i in 0 until childCount) {
                        val child = getChildAt(i)
                        if (child === contentHost || child.visibility == GONE) continue
                        measureChildWithMargins(
                            child,
                            widthMeasureSpec,
                            0,
                            MeasureSpec.makeMeasureSpec(avail.coerceAtLeast(0), MeasureSpec.AT_MOST),
                            0,
                        )
                        val lp = child.layoutParams as MarginLayoutParams
                        fixed += child.measuredHeight + lp.topMargin + lp.bottomMargin
                    }
                    val remaining = (avail - fixed).coerceAtLeast(dp(120f))
                    val targetHeight = minOf(listHeight, remaining)
                    if (contentHost.layoutParams.height != targetHeight) {
                        contentHost.layoutParams.height = targetHeight
                    }
                } else if (contentHost.layoutParams.height != listHeight) {
                    contentHost.layoutParams.height = listHeight
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(2f), dp(16f), dp(14f))
        }

        // Header row: Title + mode badge + Multi-select toggle + Close
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(ctx).apply {
                setText(R.string.chat_forward_target_title)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                typeface = ctx.v3Font(700)
                setTextColor(text1)
                includeFontPadding = false
            },
        )
        if (modeBadge.isNotEmpty()) {
            header.addView(
                TextView(ctx).apply {
                    text = modeBadge
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = ctx.v3Font(600)
                    fontFeatureSettings = "tnum"
                    setTextColor(palette.textAccent)
                    includeFontPadding = false
                    setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
                    background = GradientDrawable().apply {
                        cornerRadius = 999f
                        setColor(ColorUtils.compositeColors(palette.alpha15, palette.cardFill))
                    }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(10f)
                },
            )
        }
        header.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))

        val toggleBtn = TextView(ctx).apply {
            text = strMultiToggle
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = ctx.v3Font(600)
            setTextColor(palette.textAccent)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
            isClickable = true
            isFocusable = true
            background = RippleDrawable(
                ColorStateList.valueOf(palette.alpha20),
                GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(ColorUtils.compositeColors(palette.alpha10, palette.cardFill))
                },
                GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.WHITE)
                },
            )
            setOnClickListener { v ->
                WitHaptics.selection(v)
                toggleMultiRecipientMode(currentRoom)
            }
        }.also { multiToggleBtn = it }
        header.addView(
            toggleBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)).apply {
                marginEnd = dp(8f)
            },
        )

        val closeBtn = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f))
            isClickable = true
            isFocusable = true
            contentDescription = getString(android.R.string.cancel)
            background = RippleDrawable(
                ColorStateList.valueOf(palette.alpha20),
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ColorUtils.compositeColors(palette.alpha10, palette.cardFill))
                },
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                },
            )
            setOnClickListener {
                WitHaptics.tick(it)
                dismiss()
            }
        }
        closeBtn.addView(
            ImageView(ctx).apply {
                setImageResource(R.drawable.ic_close_black_24dp)
                imageTintList = ColorStateList.valueOf(text2)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.CENTER),
        )
        header.addView(closeBtn)
        root.addView(header)

        // Search bar
        val searchBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(4f), dp(8f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = 20f * d
                setColor(
                    ColorUtils.compositeColors(
                        V3Palette.withAlpha(palette.primary, if (palette.isDark) 0.14f else 0.06f),
                        palette.cardFill,
                    ),
                )
                setStroke(hairline, palette.cardHairline)
            }
        }
        searchBox.addView(
            ImageView(ctx).apply {
                setImageResource(R.drawable.ic_search_black_24dp)
                imageTintList = ColorStateList.valueOf(text2)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(18f), dp(18f)),
        )
        val searchInput = EditText(ctx).apply {
            hint = getString(R.string.chat_forward_search_hint)
            setTextColor(text1)
            setHintTextColor(text2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            isSingleLine = true
            background = null
            setPadding(dp(10f), dp(8f), dp(6f), dp(8f))
        }
        val clearSearchBtn = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_close_black_24dp)
            imageTintList = ColorStateList.valueOf(text2)
            setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
            isVisible = false
            contentDescription = getString(R.string.chat_forward_clear_search)
            setOnClickListener {
                WitHaptics.tick(it)
                searchInput.text?.clear()
            }
        }
        searchInput.doAfterTextChanged { editable ->
            val q = editable?.toString()?.trim().orEmpty()
            clearSearchBtn.isVisible = q.isNotEmpty()
            currentQuery = q
            updateDirectUidCandidate(q, currentRoom)
            rebuildRows(currentRoom)
        }
        searchBox.addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        searchBox.addView(clearSearchBtn, LinearLayout.LayoutParams(dp(30f), dp(30f)))
        root.addView(
            searchBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12f)
            },
        )

        // Content stack (List / Loading / Empty / Error)
        contentHost = FrameLayout(ctx)

        val adapter = TargetAdapter(
            palette = palette,
            currentRoom = currentRoom,
            onPickGlobal = { title, view ->
                if (!globalSendEnabled) return@TargetAdapter
                handleTargetPicked(ForwardTarget.Global(title), view, currentRoom)
            },
            onPickDm = { peerUid, title, avatarUrl, view ->
                handleTargetPicked(ForwardTarget.DirectMessage(peerUid, title, avatarUrl), view, currentRoom)
            },
        ).also { targetAdapter = it }

        val rv = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            this.adapter = adapter
            itemAnimator = null
            clipToPadding = false
            setPadding(0, dp(10f), 0, dp(6f))
        }.also { recyclerView = it }
        contentHost.addView(rv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val spinner = CircularProgressIndicator(ctx).apply {
            isIndeterminate = true
            indicatorSize = dp(28f)
            trackThickness = dp(3f)
            setIndicatorColor(palette.textAccent)
            trackColor = palette.alpha15
        }
        val loadingWrap = FrameLayout(ctx).apply {
            addView(spinner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }.also { loadingView = it }
        contentHost.addView(loadingWrap, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val emptyTv = TextView(ctx).apply {
            setText(R.string.chat_forward_target_empty)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(text2)
            gravity = Gravity.CENTER
            isVisible = false
        }.also { emptyView = it }
        contentHost.addView(emptyTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val errCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isVisible = false
        }.also { errorGroup = it }
        errCol.addView(
            TextView(ctx).apply {
                setText(R.string.chat_state_error_default)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(text2)
            },
        )
        errCol.addView(
            TextView(ctx).apply {
                setText(R.string.chat_state_retry)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = ctx.v3Font(600)
                setTextColor(palette.onPrimary)
                setPadding(dp(20f), dp(10f), dp(20f), dp(10f))
                background = palette.pillPrimary(999f)
                setOnClickListener { loadConversations(currentRoom) }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12f)
            },
        )
        contentHost.addView(errCol, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(contentHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listHeight))

        // Multi-recipient confirmation bar (shown only when `多选` mode is active)
        val confirmBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2f), dp(10f), dp(2f), dp(2f))
            isVisible = false
        }.also { multiConfirmBar = it }

        val summaryTv = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = ctx.v3Font(500)
            setTextColor(text2)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }.also { multiSummaryTv = it }
        confirmBar.addView(summaryTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val sendBtn = TextView(ctx).apply {
            text = strSendConfirm
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = ctx.v3Font(600)
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(20f), dp(11f), dp(20f), dp(11f))
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                if (selectedTargets.isEmpty()) return@setOnClickListener
                WitHaptics.selection(v)
                deliverTargets(selectedTargets.values.toList())
            }
        }.also { multiSendBtn = it }
        confirmBar.addView(
            sendBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48f)).apply {
                marginStart = dp(12f)
            },
        )
        root.addView(confirmBar)
        globalSendEnabled = gateway.globalSendEnabled.value
        if (savedInstanceState != null) {
            multiSelectTargets = savedInstanceState.getBoolean(STATE_MULTI)
            selectedTargets.clear()
            parseTargets(savedInstanceState, strGlobalTitle).forEach { selectedTargets[targetKey(it)] = it }
            currentQuery = savedInstanceState.getString(STATE_QUERY).orEmpty()
        }
        if (!globalSendEnabled) selectedTargets.remove(KEY_GLOBAL)
        multiToggleBtn?.text = if (multiSelectTargets) strSingleToggle else strMultiToggle
        confirmBar.isVisible = multiSelectTargets
        refreshMultiBar(palette)
        if (currentQuery.isNotEmpty()) {
            searchInput.setText(currentQuery)
            searchInput.setSelection(searchInput.length())
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                gateway.globalSendEnabled.collect { enabled ->
                    if (globalSendEnabled != enabled) {
                        globalSendEnabled = enabled
                        if (!enabled) {
                            selectedTargets.remove(KEY_GLOBAL)
                            cachedPalette?.let(::refreshMultiBar)
                        }
                        rebuildRows(currentRoom)
                    }
                }
            }
        }
        loadConversations(currentRoom)

        return WitBottomSheet(ctx, cornerRadiusDp = 24).apply {
            setSheetContent(root)
        }
    }

    private fun targetKey(target: ForwardTarget): String = when (target) {
        is ForwardTarget.Global -> KEY_GLOBAL
        is ForwardTarget.DirectMessage -> "dm:${target.peerUid}"
    }

    private fun toggleMultiRecipientMode(currentRoom: String) {
        multiSelectTargets = !multiSelectTargets
        if (!multiSelectTargets) selectedTargets.clear()
        multiToggleBtn?.text = if (multiSelectTargets) strSingleToggle else strMultiToggle
        val bar = multiConfirmBar
        if (bar != null) {
            if (multiSelectTargets) {
                bar.alpha = 0f
                bar.translationY = 14f * resources.displayMetrics.density
                bar.isVisible = true
                bar.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(180L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            } else {
                bar.isVisible = false
            }
        }
        cachedPalette?.let(::refreshMultiBar)
        rebuildRows(currentRoom)
    }

    private fun handleTargetPicked(target: ForwardTarget, view: View, currentRoom: String) {
        if (!multiSelectTargets) {
            WitHaptics.selection(view)
            deliverTargets(listOf(target))
            return
        }
        val key = targetKey(target)
        if (selectedTargets.remove(key) != null) {
            WitHaptics.toggle(view, false)
        } else {
            if (selectedTargets.size >= ChatForwardRecordCodec.MAX_FORWARD_TARGETS) {
                WitHaptics.reject(view)
                Toaster.showShort(strMaxTargetsToast)
                return
            }
            selectedTargets[key] = target
            WitHaptics.toggle(view, true)
        }
        cachedPalette?.let(::refreshMultiBar)
        rebuildRows(currentRoom)
    }

    private fun refreshMultiBar(palette: V3Palette) {
        val count = selectedTargets.size
        val hasAny = count > 0
        val names = selectedTargets.values.map { it.title }
        multiSummaryTv?.text = when {
            !hasAny -> strMultiToggle
            count <= 2 -> names.joinToString("、")
            else -> String.format(
                Locale.getDefault(),
                strSelectedSummaryFmt,
                names.take(2).joinToString("、"),
                count,
            )
        }
        val btn = multiSendBtn ?: return
        btn.isEnabled = hasAny
        btn.text = if (hasAny) {
            String.format(Locale.getDefault(), strSendWithCountFmt, count)
        } else {
            strSendConfirm
        }
        val fg = if (hasAny) palette.onPrimary else V3Palette.withAlpha(palette.textAccent, 0.45f)
        val bg = if (hasAny) {
            palette.pillPrimary(999f)
        } else {
            GradientDrawable().apply {
                cornerRadius = 999f
                setColor(ColorUtils.compositeColors(palette.alpha15, palette.cardFill))
            }
        }
        btn.setTextColor(fg)
        btn.background = RippleDrawable(
            ColorStateList.valueOf(V3Palette.withAlpha(fg, 0.22f)),
            bg,
            GradientDrawable().apply {
                cornerRadius = 999f
                setColor(Color.WHITE)
            },
        )
    }

    private fun loadConversations(currentRoom: String) {
        val uid = SessionManager.loggedInUid
        if (uid <= 0L) {
            loadingView?.isVisible = false
            emptyView?.isVisible = true
            return
        }
        loadingView?.isVisible = true
        errorGroup?.isVisible = false
        emptyView?.isVisible = false
        recyclerView?.isVisible = false

        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            try {
                val page = repo.load(uid = uid, cursor = null, limit = 80)
                if (!isAdded) return@launch
                val localized = page.items.map { entry ->
                    val peerUid = entry.peerUid
                    var updated = if (entry.title == ChatConversationsRepository.CONVENTION_GLOBAL_TITLE) {
                        entry.copy(title = strGlobalTitle)
                    } else {
                        entry
                    }
                    if (peerUid != null) {
                        val cachedAvatar = avatarCache[peerUid]
                        val cachedName = nameCache[peerUid]
                        if (cachedAvatar != null) updated = updated.copy(avatarUrl = cachedAvatar)
                        if (!cachedName.isNullOrBlank() && ChatForwardRecordCodec.isDefaultAnonymousName(updated.title, peerUid)) {
                            updated = updated.copy(title = cachedName)
                        }
                    }
                    updated
                }
                allEntries = localized
                loadingView?.isVisible = false
                recyclerView?.isVisible = true
                updateDirectUidCandidate(currentQuery, currentRoom)
                rebuildRows(currentRoom)
                fetchMissingAvatars(localized, currentRoom)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isAdded) return@launch
                Timber.tag(TAG).w(e, "loadConversations failed")
                loadingView?.isVisible = false
                errorGroup?.isVisible = true
            }
        }
    }

    private fun fetchMissingAvatars(entries: List<ChatRoomEntry>, currentRoom: String) {
        val peers = entries.mapNotNull { it.peerUid }
            .distinct()
            .filter { it !in avatarCache && it !in pendingAvatars }
        for (peer in peers) {
            pendingAvatars += peer
            val job = lifecycleScope.launch {
                val user = try {
                    Client.appApi.getUserProfile(peer).user
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                val url = user?.profile_image_urls?.findMaxSizeUrl()
                val realName = user?.name?.takeIf { it.isNotBlank() }
                pendingAvatars -= peer
                avatarCache[peer] = url
                nameCache[peer] = realName
                if ((url != null || realName != null) && isAdded) {
                    allEntries = allEntries.map { e ->
                        if (e.peerUid != peer) {
                            e
                        } else {
                            val nextAvatar = if (e.avatarUrl == null && url != null) url else e.avatarUrl
                            val nextTitle = if (realName != null && ChatForwardRecordCodec.isDefaultAnonymousName(e.title, peer)) {
                                realName
                            } else {
                                e.title
                            }
                            if (nextAvatar != e.avatarUrl || nextTitle != e.title) {
                                e.copy(avatarUrl = nextAvatar, title = nextTitle)
                            } else {
                                e
                            }
                        }
                    }
                    val dmKey = "dm:$peer"
                    (selectedTargets[dmKey] as? ForwardTarget.DirectMessage)?.let { existing ->
                        val nextAvatar = if (existing.avatarUrl == null && url != null) url else existing.avatarUrl
                        val nextTitle = if (realName != null && ChatForwardRecordCodec.isDefaultAnonymousName(existing.title, peer)) {
                            realName
                        } else {
                            existing.title
                        }
                        if (nextAvatar != existing.avatarUrl || nextTitle != existing.title) {
                            selectedTargets[dmKey] = existing.copy(avatarUrl = nextAvatar, title = nextTitle)
                            cachedPalette?.let(::refreshMultiBar)
                        }
                    }
                    rebuildRows(currentRoom)
                }
            }
            avatarJobs += job
        }
    }

    private fun updateDirectUidCandidate(query: String, currentRoom: String) {
        directLookupJob?.cancel()
        val parsedUid = query.toLongOrNull()
        val selfUid = SessionManager.loggedInUid
        if (parsedUid == null || parsedUid <= 0L || parsedUid == selfUid ||
            allEntries.any { it.peerUid == parsedUid }
        ) {
            directLookupEntry = null
            return
        }
        directLookupEntry = TargetRow.DirectUid(
            peerUid = parsedUid,
            displayName = "UID $parsedUid",
            avatarUrl = avatarCache[parsedUid],
            selected = "dm:$parsedUid" in selectedTargets,
        )
        directLookupJob = lifecycleScope.launch {
            val user = try {
                Client.appApi.getUserProfile(parsedUid).user
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (user != null && currentQuery == query && isAdded) {
                val name = user.name?.takeIf { it.isNotBlank() } ?: "UID $parsedUid"
                val avatar = user.profile_image_urls?.findMaxSizeUrl()
                avatarCache[parsedUid] = avatar
                directLookupEntry = TargetRow.DirectUid(
                    peerUid = parsedUid,
                    displayName = name,
                    avatarUrl = avatar,
                    selected = "dm:$parsedUid" in selectedTargets,
                )
                rebuildRows(currentRoom)
            }
        }
    }

    private fun rebuildRows(currentRoom: String) {
        val q = currentQuery.lowercase()
        val rows = ArrayList<TargetRow>()

        directLookupEntry?.let { entry ->
            rows.add(entry.copy(selected = "dm:${entry.peerUid}" in selectedTargets))
        }

        val globalEntry = allEntries.firstOrNull { it.kind == ChatRoomEntry.Kind.GLOBAL }
        val globalTitle = globalEntry?.title ?: strGlobalTitle
        val matchesGlobal = q.isEmpty() ||
            globalTitle.lowercase().contains(q) ||
            "global".contains(q)
        if (matchesGlobal) {
            rows.add(
                TargetRow.GlobalRoom(
                    title = globalTitle,
                    subtitle = if (globalSendEnabled) strGlobalSubtitle else strGlobalClosed,
                    enabled = globalSendEnabled,
                    isCurrent = currentRoom == ChatThreadId.ROOM_GLOBAL,
                    selected = KEY_GLOBAL in selectedTargets,
                ),
            )
        }

        val dms = allEntries.filter { entry ->
            entry.kind == ChatRoomEntry.Kind.ONE_ON_ONE &&
                entry.peerUid != null &&
                (
                    q.isEmpty() ||
                        entry.title.lowercase().contains(q) ||
                        entry.peerUid.toString().contains(q)
                    )
        }
        if (dms.isNotEmpty()) {
            rows.add(TargetRow.SectionHeader(strRecentSection))
            dms.forEach { entry ->
                rows.add(
                    TargetRow.DirectMessage(
                        entry = entry,
                        selected = "dm:${entry.peerUid}" in selectedTargets,
                    ),
                )
            }
        }

        targetAdapter?.submit(rows, multiSelect = multiSelectTargets)
        val isEmpty = rows.isEmpty() && loadingView?.isVisible != true && errorGroup?.isVisible != true
        emptyView?.isVisible = isEmpty
        recyclerView?.isVisible = !isEmpty && loadingView?.isVisible != true && errorGroup?.isVisible != true
    }

    private fun deliverTargets(targets: List<ForwardTarget>) {
        if (targets.isEmpty() || !isAdded) return
        // Leave the picker in place until the user confirms sending.
        setFragmentResult(REQUEST_KEY, targetBundle(targets))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_MULTI, multiSelectTargets)
        outState.putString(STATE_QUERY, currentQuery)
        outState.putAll(targetBundle(selectedTargets.values.toList()))
    }

    private fun targetBundle(targets: List<ForwardTarget>): Bundle {
        val isGlobals = BooleanArray(targets.size) { targets[it] is ForwardTarget.Global }
        val peerUids = LongArray(targets.size) { targets[it].peerUid ?: 0L }
        val titles = ArrayList<String>(targets.size).apply {
            targets.forEach { add(it.title) }
        }
        val avatars = ArrayList<String>(targets.size).apply {
            targets.forEach { add((it as? ForwardTarget.DirectMessage)?.avatarUrl.orEmpty()) }
        }
        return bundleOf(
            RESULT_IS_GLOBAL_LIST to isGlobals,
            RESULT_PEER_UID_LIST to peerUids,
            RESULT_TITLE_LIST to titles,
            RESULT_AVATAR_LIST to avatars,
        )
    }

    override fun onDestroyView() {
        loadJob?.cancel()
        loadJob = null
        directLookupJob?.cancel()
        directLookupJob = null
        avatarJobs.forEach { it.cancel() }
        avatarJobs.clear()
        targetAdapter = null
        loadingView = null
        emptyView = null
        errorGroup = null
        recyclerView = null
        multiToggleBtn = null
        multiConfirmBar = null
        multiSummaryTv = null
        multiSendBtn = null
        super.onDestroyView()
    }

    private sealed interface TargetRow {
        data class GlobalRoom(
            val title: String,
            val subtitle: String,
            val enabled: Boolean,
            val isCurrent: Boolean,
            val selected: Boolean,
        ) : TargetRow

        data class SectionHeader(val label: String) : TargetRow

        data class DirectMessage(
            val entry: ChatRoomEntry,
            val selected: Boolean,
        ) : TargetRow

        data class DirectUid(
            val peerUid: Long,
            val displayName: String,
            val avatarUrl: String?,
            val selected: Boolean,
        ) : TargetRow
    }

    private class TargetAdapter(
        private val palette: V3Palette,
        private val currentRoom: String,
        private val onPickGlobal: (String, View) -> Unit,
        private val onPickDm: (Long, String, String?, View) -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var items: List<TargetRow> = emptyList()
        private var multiSelect: Boolean = false

        @SuppressLint("NotifyDataSetChanged")
        fun submit(newItems: List<TargetRow>, multiSelect: Boolean) {
            items = newItems
            this.multiSelect = multiSelect
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun getItemViewType(position: Int): Int = when (items[position]) {
            is TargetRow.GlobalRoom -> TYPE_GLOBAL
            is TargetRow.SectionHeader -> TYPE_SECTION
            is TargetRow.DirectMessage -> TYPE_DM
            is TargetRow.DirectUid -> TYPE_DIRECT_UID
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            return when (viewType) {
                TYPE_GLOBAL -> GlobalVH(
                    FrameLayout(ctx).apply {
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                    },
                )
                TYPE_SECTION -> SectionVH(
                    TextView(ctx).apply {
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                    },
                )
                else -> DmVH(
                    LinearLayout(ctx).apply {
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                    },
                )
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = items[position]) {
                is TargetRow.GlobalRoom -> (holder as GlobalVH).bind(row, multiSelect, palette, onPickGlobal)
                is TargetRow.SectionHeader -> (holder as SectionVH).bind(row)
                is TargetRow.DirectMessage -> (holder as DmVH).bindEntry(row, multiSelect, currentRoom, palette, onPickDm)
                is TargetRow.DirectUid -> (holder as DmVH).bindDirectUid(row, multiSelect, palette, onPickDm)
            }
        }

        private class GlobalVH(private val host: FrameLayout) : RecyclerView.ViewHolder(host) {
            @SuppressLint("ClickableViewAccessibility")
            fun bind(
                row: TargetRow.GlobalRoom,
                multiSelect: Boolean,
                palette: V3Palette,
                onPick: (String, View) -> Unit,
            ) {
                val ctx = host.context
                val d = ctx.resources.displayMetrics.density
                fun dp(v: Float): Int = (v * d + 0.5f).toInt()
                host.removeAllViews()
                host.setPadding(0, dp(2f), 0, dp(6f))

                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
                    alpha = if (row.enabled) 1f else 0.52f
                    val bg = if (row.enabled) {
                        palette.seriesIconBg(20f * d)
                    } else {
                        GradientDrawable().apply {
                            cornerRadius = 20f * d
                            setColor(palette.cardFill)
                            setStroke(maxOf(1, dp(0.5f)), palette.cardHairline)
                        }
                    }
                    background = RippleDrawable(
                        ColorStateList.valueOf(V3Palette.withAlpha(palette.onPrimary, 0.2f)),
                        bg,
                        GradientDrawable().apply {
                            cornerRadius = 20f * d
                            setColor(Color.WHITE)
                        },
                    )
                    isClickable = row.enabled
                    isFocusable = row.enabled
                }

                val fg = if (row.enabled) palette.onPrimary else ContextCompat.getColor(ctx, R.color.v3_text_2)
                val iconCircle = FrameLayout(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(40f), dp(40f))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(V3Palette.withAlpha(fg, 0.16f))
                    }
                }
                iconCircle.addView(
                    ImageView(ctx).apply {
                        setImageResource(R.drawable.ic_chat_black_24dp)
                        imageTintList = ColorStateList.valueOf(fg)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    FrameLayout.LayoutParams(dp(20f), dp(20f), Gravity.CENTER),
                )
                card.addView(iconCircle)

                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val titleRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                titleRow.addView(
                    TextView(ctx).apply {
                        text = row.title
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                        typeface = ctx.v3Font(700)
                        setTextColor(fg)
                        includeFontPadding = false
                    },
                )
                if (row.isCurrent) {
                    titleRow.addView(
                        TextView(ctx).apply {
                            setText(R.string.chat_forward_current_room_badge)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                            typeface = ctx.v3Font(600)
                            setTextColor(fg)
                            includeFontPadding = false
                            setPadding(dp(7f), dp(2.5f), dp(7f), dp(2.5f))
                            background = GradientDrawable().apply {
                                cornerRadius = 999f
                                setColor(V3Palette.withAlpha(fg, 0.2f))
                            }
                        },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = dp(8f)
                        },
                    )
                }
                col.addView(titleRow)
                col.addView(
                    TextView(ctx).apply {
                        text = row.subtitle
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setTextColor(V3Palette.withAlpha(fg, 0.82f))
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        includeFontPadding = false
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(3f)
                    },
                )
                card.addView(
                    col,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(12f)
                    },
                )

                if (multiSelect && row.enabled) {
                    val checkCircle = FrameLayout(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(22f), dp(22f)).apply {
                            marginStart = dp(10f)
                        }
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            if (row.selected) {
                                setColor(fg)
                            } else {
                                setColor(Color.TRANSPARENT)
                                setStroke(maxOf(2, dp(1.8f)), V3Palette.withAlpha(fg, 0.72f))
                            }
                        }
                    }
                    if (row.selected) {
                        checkCircle.addView(
                            ImageView(ctx).apply {
                                setImageResource(R.drawable.ic_check_24dp)
                                imageTintList = ColorStateList.valueOf(palette.primary)
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                            },
                            FrameLayout.LayoutParams(dp(14f), dp(14f), Gravity.CENTER),
                        )
                    }
                    card.addView(checkCircle)
                }

                if (row.enabled) {
                    card.setOnTouchListener { v, ev ->
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.98f).scaleY(0.98f).setDuration(80L).start()
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                                v.animate().scaleX(1f).scaleY(1f).setDuration(130L).start()
                        }
                        false
                    }
                    card.setOnClickListener { v -> onPick(row.title, v) }
                }
                host.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }

        private class SectionVH(private val tv: TextView) : RecyclerView.ViewHolder(tv) {
            fun bind(row: TargetRow.SectionHeader) {
                val ctx = tv.context
                val d = ctx.resources.displayMetrics.density
                tv.text = row.label
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                tv.typeface = ctx.v3Font(600)
                tv.setTextColor(ContextCompat.getColor(ctx, R.color.v3_text_2))
                tv.setPadding((4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt(), (6 * d).toInt())
            }
        }

        private class DmVH(private val rowView: LinearLayout) : RecyclerView.ViewHolder(rowView) {
            private val d = rowView.resources.displayMetrics.density
            private fun dp(v: Float): Int = (v * d + 0.5f).toInt()
            private val checkCircle: FrameLayout
            private val checkTick: ImageView
            private val avatar: ShapeableImageView
            private val titleTv: TextView
            private val currentBadge: TextView
            private val subtitleTv: TextView
            private val timeTv: TextView

            init {
                val ctx = rowView.context
                rowView.orientation = LinearLayout.HORIZONTAL
                rowView.gravity = Gravity.CENTER_VERTICAL
                rowView.minimumHeight = dp(62f)
                rowView.setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                rowView.isClickable = true
                rowView.isFocusable = true

                checkCircle = FrameLayout(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(22f), dp(22f)).apply {
                        marginEnd = dp(12f)
                    }
                    visibility = View.GONE
                }
                checkTick = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_check_24dp)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    visibility = View.GONE
                }
                checkCircle.addView(checkTick, FrameLayout.LayoutParams(dp(14f), dp(14f), Gravity.CENTER))
                rowView.addView(checkCircle)

                avatar = ShapeableImageView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f))
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    shapeAppearanceModel = ShapeAppearanceModel.builder()
                        .setAllCornerSizes(ShapeAppearanceModel.PILL)
                        .build()
                    strokeWidth = 1f * d
                }
                rowView.addView(avatar)

                val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val topLine = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                titleTv = TextView(ctx).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                    typeface = ctx.v3Font(600)
                    setTextColor(ContextCompat.getColor(ctx, R.color.v3_text_1))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                }
                currentBadge = TextView(ctx).apply {
                    setText(R.string.chat_forward_current_room_badge)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = ctx.v3Font(600)
                    includeFontPadding = false
                    setPadding(dp(7f), dp(2.5f), dp(7f), dp(2.5f))
                    isVisible = false
                }
                timeTv = TextView(ctx).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(ContextCompat.getColor(ctx, R.color.v3_text_2))
                    includeFontPadding = false
                }
                topLine.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                topLine.addView(
                    currentBadge,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(6f)
                    },
                )
                topLine.addView(
                    timeTv,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(8f)
                    },
                )
                col.addView(topLine)

                subtitleTv = TextView(ctx).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(ContextCompat.getColor(ctx, R.color.v3_text_2))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                }
                col.addView(
                    subtitleTv,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(4f)
                    },
                )
                rowView.addView(
                    col,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(12f)
                    },
                )
            }

            fun bindEntry(
                row: TargetRow.DirectMessage,
                multiSelect: Boolean,
                currentRoom: String,
                palette: V3Palette,
                onPick: (Long, String, String?, View) -> Unit,
            ) {
                val entry = row.entry
                val peerUid = entry.peerUid ?: return
                bindCommon(
                    title = entry.title,
                    subtitle = ChatForwardRecordCodec.displaySummary(entry.previewText).ifBlank { "UID $peerUid" },
                    timeText = if (entry.lastTs > 0L) {
                        DateUtils.getRelativeTimeSpanString(
                            entry.lastTs,
                            System.currentTimeMillis(),
                            DateUtils.MINUTE_IN_MILLIS,
                            DateUtils.FORMAT_ABBREV_RELATIVE,
                        ).toString()
                    } else {
                        ""
                    },
                    avatarUrl = entry.avatarUrl,
                    isCurrent = entry.room == currentRoom,
                    multiSelect = multiSelect,
                    selected = row.selected,
                    palette = palette,
                    onClick = { v -> onPick(peerUid, entry.title, entry.avatarUrl, v) },
                )
            }

            fun bindDirectUid(
                row: TargetRow.DirectUid,
                multiSelect: Boolean,
                palette: V3Palette,
                onPick: (Long, String, String?, View) -> Unit,
            ) {
                bindCommon(
                    title = row.displayName,
                    subtitle = rowView.context.getString(R.string.chat_forward_direct_uid_subtitle, row.peerUid),
                    timeText = "",
                    avatarUrl = row.avatarUrl,
                    isCurrent = false,
                    multiSelect = multiSelect,
                    selected = row.selected,
                    palette = palette,
                    onClick = { v -> onPick(row.peerUid, row.displayName, row.avatarUrl, v) },
                )
            }

            private fun bindCommon(
                title: String,
                subtitle: String,
                timeText: String,
                avatarUrl: String?,
                isCurrent: Boolean,
                multiSelect: Boolean,
                selected: Boolean,
                palette: V3Palette,
                onClick: (View) -> Unit,
            ) {
                val ctx = rowView.context
                val baseFill = if (multiSelect && selected) {
                    GradientDrawable().apply {
                        cornerRadius = 16f * d
                        setColor(V3Palette.withAlpha(palette.primary, if (palette.isDark) 0.14f else 0.08f))
                    }
                } else {
                    null
                }
                rowView.background = RippleDrawable(
                    ColorStateList.valueOf(palette.alpha15),
                    baseFill,
                    GradientDrawable().apply {
                        cornerRadius = 16f * d
                        setColor(Color.WHITE)
                    },
                )

                checkCircle.isVisible = multiSelect
                if (multiSelect) {
                    if (selected) {
                        checkCircle.background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(palette.primary)
                        }
                        checkTick.isVisible = true
                        checkTick.imageTintList = ColorStateList.valueOf(palette.onPrimary)
                    } else {
                        checkCircle.background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.TRANSPARENT)
                            setStroke(maxOf(2, dp(1.8f)), ContextCompat.getColor(ctx, R.color.v3_border_1))
                        }
                        checkTick.isVisible = false
                    }
                }

                avatar.strokeColor = ColorStateList.valueOf(
                    if (isCurrent) palette.primary else ContextCompat.getColor(ctx, R.color.v3_border_2),
                )
                if (avatarUrl.isNullOrBlank()) {
                    Glide.with(avatar).clear(avatar)
                    avatar.setImageResource(R.drawable.chat_avatar_placeholder)
                } else {
                    Glide.with(avatar)
                        .load(GlideUrlChild(avatarUrl))
                        .placeholder(R.drawable.chat_avatar_placeholder)
                        .into(avatar)
                }
                titleTv.text = title
                subtitleTv.text = subtitle
                timeTv.text = timeText
                timeTv.isVisible = timeText.isNotEmpty()
                currentBadge.isVisible = isCurrent
                if (isCurrent) {
                    currentBadge.setTextColor(palette.textAccent)
                    currentBadge.background = GradientDrawable().apply {
                        cornerRadius = 999f
                        setColor(ColorUtils.compositeColors(palette.alpha15, palette.cardFill))
                    }
                }
                rowView.setOnClickListener { v -> onClick(v) }
            }
        }

        private companion object {
            const val TYPE_GLOBAL = 0
            const val TYPE_SECTION = 1
            const val TYPE_DM = 2
            const val TYPE_DIRECT_UID = 3
        }
    }

    companion object {
        private const val TAG = "ChatForwardTarget"
        const val FRAGMENT_TAG = "ChatForwardTargetSheet"
        const val REQUEST_KEY = "ChatForwardTargetSheet:result"

        private const val STATE_MULTI = "multi"
        private const val STATE_QUERY = "query"
        private const val KEY_GLOBAL = "global"
        private const val RESULT_IS_GLOBAL_LIST = "isGlobalList"
        private const val RESULT_PEER_UID_LIST = "peerUidList"
        private const val RESULT_TITLE_LIST = "titleList"
        private const val RESULT_AVATAR_LIST = "avatarList"

        private const val ARG_MODE_BADGE = "modeBadge"
        private const val ARG_CURRENT_ROOM = "currentRoom"

        fun newInstance(
            modeBadge: String,
            currentRoom: String,
        ): ChatForwardTargetSheet = ChatForwardTargetSheet().apply {
            arguments = bundleOf(
                ARG_MODE_BADGE to modeBadge,
                ARG_CURRENT_ROOM to currentRoom,
            )
        }

        fun parseTargets(bundle: Bundle, globalFallbackTitle: String): List<ForwardTarget> {
            val isGlobals = bundle.getBooleanArray(RESULT_IS_GLOBAL_LIST) ?: return emptyList()
            val peerUids = bundle.getLongArray(RESULT_PEER_UID_LIST) ?: return emptyList()
            val titles = bundle.getStringArrayList(RESULT_TITLE_LIST).orEmpty()
            val avatars = bundle.getStringArrayList(RESULT_AVATAR_LIST).orEmpty()
            val count = minOf(isGlobals.size, peerUids.size)
            return buildList(count) {
                for (i in 0 until count) {
                    val title = titles.getOrNull(i).orEmpty()
                    if (isGlobals[i]) {
                        add(ForwardTarget.Global(title.ifEmpty { globalFallbackTitle }))
                    } else if (peerUids[i] > 0L) {
                        add(
                            ForwardTarget.DirectMessage(
                                peerUid = peerUids[i],
                                title = title.ifEmpty { "UID ${peerUids[i]}" },
                                avatarUrl = avatars.getOrNull(i)?.takeIf { it.isNotBlank() },
                            ),
                        )
                    }
                }
            }
        }
    }
}
