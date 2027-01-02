package ceui.pixiv.chat.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withRotation
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import ceui.lisa.R
import ceui.lisa.utils.GlideUrlChild
import ceui.pixiv.sticker.Sticker
import ceui.pixiv.sticker.StickerImageView
import ceui.pixiv.ui.common.renderFollowPill
import ceui.pixiv.utils.clearGlideOnRecycle
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.ShapeAppearanceModel

/**
 * Rich V3 welcome surface shown in [ceui.pixiv.chat.base.widget.StateLayout] when a conversation
 * has no messages yet.
 *
 * Adapts to three real room contexts:
 *  - **1v1 User / Artist DM**: Peer identity card (cover banner or ambient header, avatar,
 *    name, @handle + UID, real badges, Pixiv bio, non-zero Pixiv stats, optional 3-work SFW
 *    mini gallery for creators, Follow + View Profile actions) + interactive icebreaker card.
 *  - **Developer Feedback DM**: Adds developer badge, actionable bug/suggestion guidance,
 *    structured feedback starter chips, and direct screenshot picker.
 *  - **Global Public Room**: Public room emblem card + community starters (hidden when admin
 *    closes global sending).
 *
 * Wrapped in a [NestedScrollView] with `fillViewport = true` so the layout sits centered on
 * idle screens and scrolls gracefully when the keyboard, sticker panel, or 200% font scale
 * shrinks the available viewport.
 */
@SuppressLint("ViewConstructor")
internal class ChatEmptyWelcomeView(
    context: Context,
    private val roomKind: ChatWelcomeRoomKind,
    private val callbacks: Callbacks,
) : NestedScrollView(context) {

    interface Callbacks {
        fun onOpenProfile()
        fun onToggleFollow(anchor: View)
        fun onLongPressFollow(anchor: View)
        fun onOpenIllust(illustId: Long)
        fun onSelectPrompt(text: String)
        fun onSendSticker(stickerId: Long)
        fun onOpenStickerPanel()
        fun onPickPhotos()
        fun onBlankAreaTap()
    }

    private val palette: V3Palette = chatPalette(context)
    private val hairline: Int = context.hairlinePx()
    private val text1: Int = ContextCompat.getColor(context, R.color.v3_text_1)
    private val text2: Int = ContextCompat.getColor(context, R.color.v3_text_2)

    private var currentPeer: ChatWelcomePeerSnapshot? = null
    private var currentStickers: List<Sticker> = emptyList()
    private var canSendSticker: Boolean = true
    private var canSendPhotos: Boolean = true
    private var globalSendClosed: Boolean = false
    private var lastLoadedAvatarUrl: String? = null
    private var lastLoadedBannerUrl: String? = null
    private var lastWorkIds: List<Long> = emptyList()
    private var lastStickerIds: List<Long> = emptyList()
    private var lastPromptArtistMode: Boolean? = null

    // Hero card views
    private val coverContainer: FrameLayout
    private val coverImageView: ImageView
    private val coverScrimView: View
    private val coverDecorView: HeroAmbientCoverView
    private val avatarCutout: FrameLayout
    private val avatarImage: ShapeableImageView
    private val avatarMonogram: TextView
    private val globalEmblem: FrameLayout
    private val nameView: TextView
    private val identityLineView: TextView
    private val badgesFlow: WrapFlowLayout
    private val bioView: TextView
    private val statsDivider: View
    private val statsRow: LinearLayout
    private val worksSection: LinearLayout
    private val worksGrid: LinearLayout
    private val actionsFlow: WrapFlowLayout
    private val followBtn: TextView
    private val profileBtn: TextView

    // Icebreaker card views
    private val icebreakerCard: LinearLayout
    private val icebreakerTitle: TextView
    private val icebreakerSubtitle: TextView
    private val quickStickerLabel: TextView
    private val quickStickerRow: LinearLayout
    private val promptFlow: WrapFlowLayout
    private val mediaActionRow: LinearLayout
    private val btnQuickSticker: LinearLayout
    private val btnQuickPhoto: LinearLayout

    init {
        isFillViewport = true
        clipToPadding = false
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS

        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(context.dp(20), context.dp(18), context.dp(20), context.dp(22))
            setOnClickListener { callbacks.onBlankAreaTap() }
        }

        val column = MaxWidthLinearLayout(context, context.dp(440)).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        // ── Card 1: Hero Identity Card (26dp) ────────────────────────
        val heroCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardSurface(26f)
            clipToOutline = true
        }

        coverContainer = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                context.dp(74),
            )
        }
        coverDecorView = HeroAmbientCoverView(context, palette)
        coverContainer.addView(
            coverDecorView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        coverImageView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        coverContainer.addView(
            coverImageView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        coverScrimView = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    V3Palette.withAlpha(palette.cardFill, 0.10f),
                    V3Palette.withAlpha(palette.cardFill, 0.55f),
                    palette.cardFill,
                ),
            )
            visibility = View.GONE
        }
        coverContainer.addView(
            coverScrimView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        heroCard.addView(coverContainer)

        // Overlapping avatar / global emblem container
        val avatarSize = context.dp(76)
        avatarCutout = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(avatarSize, avatarSize).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = -context.dp(38)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.cardFill)
            }
            val inset = context.dp(3)
            setPadding(inset, inset, inset, inset)
        }

        avatarImage = ShapeableImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            shapeAppearanceModel = ShapeAppearanceModel.builder()
                .setAllCornerSizes(ShapeAppearanceModel.PILL)
                .build()
            strokeWidth = context.dpF(1.75f)
            strokeColor = ColorStateList.valueOf(palette.primary)
            val pad = context.dp(1)
            setPadding(pad, pad, pad, pad)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        avatarCutout.addView(
            avatarImage,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        avatarMonogram = TextView(context).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            typeface = context.v3Font(700)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(palette.onPrimary)
            background = palette.seriesIconBg(context.dpF(36f))
            visibility = View.GONE
        }
        avatarCutout.addView(
            avatarMonogram,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        globalEmblem = FrameLayout(context).apply {
            background = palette.seriesIconBg(context.dpF(36f))
            visibility = View.GONE
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_setcat_globe)
                    imageTintList = ColorStateList.valueOf(palette.onPrimary)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(context.dp(30), context.dp(30), Gravity.CENTER),
            )
        }
        avatarCutout.addView(
            globalEmblem,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        heroCard.addView(avatarCutout)

        // Identity text stack
        val identityBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(context.dp(20), context.dp(10), context.dp(20), 0)
        }

        nameView = TextView(context).apply {
            gravity = Gravity.CENTER
            typeface = context.v3Font(700)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(text1)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        identityBlock.addView(
            nameView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        identityLineView = TextView(context).apply {
            gravity = Gravity.CENTER
            typeface = context.v3Font(500)
            fontFeatureSettings = "tnum"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(text2)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        identityBlock.addView(
            identityLineView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(3) },
        )

        badgesFlow = WrapFlowLayout(
            context = context,
            horizontalSpacingPx = context.dp(6),
            verticalSpacingPx = context.dp(6),
            centerItems = true,
        ).apply {
            visibility = View.GONE
        }
        identityBlock.addView(
            badgesFlow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(8) },
        )

        bioView = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(text2)
            setLineSpacing(0f, 1.28f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        identityBlock.addView(
            bioView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(10) },
        )

        heroCard.addView(identityBlock)

        // Real Pixiv stats strip
        statsDivider = View(context).apply {
            setBackgroundColor(palette.cardHairline)
            visibility = View.GONE
        }
        heroCard.addView(
            statsDivider,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, hairline).apply {
                marginStart = context.dp(20)
                marginEnd = context.dp(20)
                topMargin = context.dp(14)
            },
        )

        statsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(4))
            visibility = View.GONE
        }
        heroCard.addView(
            statsRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Mini artist works preview (only for creators with clean SFW works)
        worksSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(16), context.dp(10), context.dp(16), context.dp(2))
            visibility = View.GONE
        }
        val worksLabel = TextView(context).apply {
            text = context.getString(R.string.chat_welcome_recent_works)
            typeface = context.v3Font(600)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(text2)
        }
        worksSection.addView(
            worksLabel,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(8) },
        )
        worksGrid = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        worksSection.addView(
            worksGrid,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        heroCard.addView(worksSection)

        // Card Actions Row (1v1 only: Follow + View Profile)
        actionsFlow = WrapFlowLayout(
            context = context,
            horizontalSpacingPx = context.dp(10),
            verticalSpacingPx = context.dp(4),
            centerItems = true,
        ).apply {
            setPadding(context.dp(16), context.dp(8), context.dp(16), context.dp(12))
            visibility = View.GONE
        }

        followBtn = TextView(context).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            typeface = context.v3Font(600)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            minHeight = context.dp(48)
            minWidth = context.dp(92)
            setPadding(context.dp(18), 0, context.dp(18), 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            attachPressScale(this)
            setOnClickListener { v -> callbacks.onToggleFollow(v) }
            setOnLongClickListener { v ->
                callbacks.onLongPressFollow(v)
                true
            }
        }
        profileBtn = TextView(context).apply {
            text = context.getString(R.string.chat_welcome_view_profile)
            gravity = Gravity.CENTER
            includeFontPadding = false
            typeface = context.v3Font(600)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(palette.textTagAux)
            minHeight = context.dp(48)
            minWidth = context.dp(96)
            setPadding(context.dp(16), 0, context.dp(12), 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            val chevron = ContextCompat.getDrawable(context, R.drawable.ic_v3_chevron_24)
                ?.mutate()?.apply {
                    val iconSize = context.dp(16)
                    setBounds(0, 0, iconSize, iconSize)
                    setTint(palette.textTagAux)
                }
            setCompoundDrawablesRelative(null, null, chevron, null)
            compoundDrawablePadding = context.dp(2)
            background = insetCapsuleRipple(
                fillColor = ColorUtils.compositeColors(palette.alpha10, palette.cardFill),
                strokeColor = palette.alpha20,
                rippleColor = palette.alpha20,
                verticalInsetPx = context.dp(6),
            )
            attachPressScale(this)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                callbacks.onOpenProfile()
            }
        }
        actionsFlow.addView(followBtn)
        actionsFlow.addView(profileBtn)
        heroCard.addView(actionsFlow)

        // Tap avatar or name to open profile in 1v1 modes
        if (roomKind != ChatWelcomeRoomKind.GLOBAL_ROOM) {
            val openProfileClick = OnClickListener { v ->
                WitHaptics.tick(v)
                callbacks.onOpenProfile()
            }
            attachPressScale(avatarCutout)
            avatarCutout.setOnClickListener(openProfileClick)
            nameView.setOnClickListener(openProfileClick)
        } else {
            // Extra bottom spacing inside Hero card when action row is hidden (Global room)
            identityBlock.setPadding(context.dp(20), context.dp(10), context.dp(20), context.dp(20))
        }

        column.addView(
            heroCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // ── Card 2: Interactive Icebreaker Card (22dp) ───────────────
        icebreakerCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardSurface(22f)
            setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(14))
        }

        val iceHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val badgeIconBox = FrameLayout(context).apply {
            val boxSize = context.dp(36)
            layoutParams = LinearLayout.LayoutParams(boxSize, boxSize)
            val r = context.dpF(14f)
            val corner = context.dpF(6f)
            background = GradientDrawable().apply {
                cornerRadii = floatArrayOf(r, r, r, r, corner, corner, r, r)
                setColor(ColorUtils.compositeColors(palette.alpha15, palette.cardFill))
                setStroke(hairline, palette.alpha20)
            }
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_setcat_sparkle)
                    imageTintList = ColorStateList.valueOf(palette.textAccent)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(context.dp(19), context.dp(19), Gravity.CENTER),
            )
        }
        iceHeader.addView(badgeIconBox)

        val iceHeaderText = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(12)
            }
        }
        icebreakerTitle = TextView(context).apply {
            typeface = context.v3Font(600)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(text1)
        }
        icebreakerSubtitle = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(text2)
            setLineSpacing(0f, 1.2f)
        }
        iceHeaderText.addView(icebreakerTitle)
        iceHeaderText.addView(
            icebreakerSubtitle,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(2) },
        )
        iceHeader.addView(iceHeaderText)
        icebreakerCard.addView(iceHeader)

        // Curated Shaft-chan quick-send stickers (only visible when pack is already Ready)
        quickStickerLabel = TextView(context).apply {
            text = context.getString(R.string.chat_welcome_quick_sticker_hint)
            typeface = context.v3Font(600)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(text2)
            visibility = View.GONE
        }
        icebreakerCard.addView(
            quickStickerLabel,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) },
        )

        quickStickerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        icebreakerCard.addView(
            quickStickerRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(8) },
        )

        // Quick starter phrases
        promptFlow = WrapFlowLayout(
            context = context,
            horizontalSpacingPx = context.dp(8),
            verticalSpacingPx = context.dp(2),
            centerItems = false,
        )
        icebreakerCard.addView(
            promptFlow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(10) },
        )

        // Quick media tools (Sticker panel + Photo picker)
        val largeFont = resources.configuration.fontScale >= 1.35f
        mediaActionRow = LinearLayout(context).apply {
            orientation = if (largeFont) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val stickerTool = buildMediaActionPill(
            iconRes = R.drawable.chat_ic_emoji,
            label = context.getString(R.string.chat_welcome_action_sticker),
        ) {
            WitHaptics.tick(it)
            callbacks.onOpenStickerPanel()
        }
        btnQuickSticker = stickerTool.first

        val photoLabelRes = if (roomKind == ChatWelcomeRoomKind.DEVELOPER_FEEDBACK) {
            R.string.chat_welcome_action_screenshot
        } else {
            R.string.chat_welcome_action_photo
        }
        val photoTool = buildMediaActionPill(
            iconRes = R.drawable.ic_setcat_photo,
            label = context.getString(photoLabelRes),
        ) {
            WitHaptics.tick(it)
            callbacks.onPickPhotos()
        }
        btnQuickPhoto = photoTool.first

        if (largeFont) {
            mediaActionRow.addView(
                btnQuickSticker,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            mediaActionRow.addView(
                btnQuickPhoto,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = context.dp(2) },
            )
        } else {
            mediaActionRow.addView(
                btnQuickSticker,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            mediaActionRow.addView(
                btnQuickPhoto,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = context.dp(10) },
            )
        }
        icebreakerCard.addView(
            mediaActionRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(8) },
        )

        column.addView(
            icebreakerCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(12) },
        )

        outer.addView(
            column,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        addView(
            outer,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        bindRoomStaticDefaults()
    }

    // ── Public binding API ──────────────────────────────────────────

    fun bindPeer(snapshot: ChatWelcomePeerSnapshot) {
        currentPeer = snapshot
        if (roomKind == ChatWelcomeRoomKind.GLOBAL_ROOM) return

        globalEmblem.isVisible = false
        nameView.text = snapshot.displayName

        val idLine = ChatWelcomeModel.formatIdentityLine(snapshot.handle, snapshot.uid)
        identityLineView.isVisible = idLine.isNotEmpty()
        identityLineView.text = idLine

        // Avatar + Premium ring
        val ringColor = if (snapshot.isPremium) {
            ContextCompat.getColor(context, R.color.v3_gold)
        } else {
            palette.primary
        }
        avatarImage.strokeColor = ColorStateList.valueOf(ringColor)
        bindAvatar(snapshot.avatarUrl, snapshot.displayName)
        bindCoverBanner(snapshot.bannerUrl)
        bindBadges(snapshot)

        // Bio / Feedback note
        val bioText = when (roomKind) {
            ChatWelcomeRoomKind.DEVELOPER_FEEDBACK ->
                context.getString(R.string.chat_welcome_dev_desc)
            else -> snapshot.bio
        }
        bioView.isVisible = !bioText.isNullOrBlank()
        bioView.text = bioText.orEmpty()

        // Real Pixiv stats strip
        bindStats(snapshot.stats)

        // Artist mini works strip
        bindRecentWorks(snapshot.recentWorks)

        // Follow + Profile actions: only show Follow pill once authoritative follow state is known
        // (prevents flashing "Follow" before getUserProfile resolves for already-followed peers).
        actionsFlow.isVisible = true
        val knownFollowed = snapshot.isFollowed
        followBtn.isVisible = snapshot.uid > 0L && knownFollowed != null
        if (knownFollowed != null && snapshot.uid > 0L) {
            followBtn.renderFollowPill(palette, snapshot.uid, knownFollowed)
        }

        // Refresh icebreaker starters if artist vs non-artist changed
        if (roomKind == ChatWelcomeRoomKind.PEER_DM && lastPromptArtistMode != snapshot.hasWorks) {
            lastPromptArtistMode = snapshot.hasWorks
            rebuildPromptChips(isArtist = snapshot.hasWorks)
        }
    }

    fun updateFollowState(uid: Long, followed: Boolean) {
        val current = currentPeer
        if (current != null && current.uid == uid) {
            currentPeer = current.copy(isFollowed = followed)
        }
        if (roomKind != ChatWelcomeRoomKind.GLOBAL_ROOM && uid > 0L) {
            followBtn.isVisible = true
            followBtn.renderFollowPill(palette, uid, followed)
        }
    }

    fun bindQuickStickers(stickers: List<Sticker>) {
        val picked = ChatWelcomeModel.pickGreetingStickers(stickers)
        currentStickers = picked
        val ids = picked.map { it.stickerId }
        if (ids == lastStickerIds) {
            refreshSendInteractivity()
            return
        }
        lastStickerIds = ids
        quickStickerRow.removeAllViews()

        if (picked.isEmpty()) {
            quickStickerLabel.isVisible = false
            quickStickerRow.isVisible = false
            return
        }

        quickStickerLabel.isVisible = true
        quickStickerRow.isVisible = true
        val gap = context.dp(8)
        val tileBgColor = ColorUtils.compositeColors(palette.alpha08, palette.cardFill)

        picked.forEachIndexed { idx, sticker ->
            val tile = SquareTileFrameLayout(context, maxSizePx = context.dp(68)).apply {
                background = RippleDrawable(
                    ColorStateList.valueOf(palette.alpha20),
                    GradientDrawable().apply {
                        cornerRadius = context.dpF(16f)
                        setColor(tileBgColor)
                        setStroke(hairline, palette.alpha15)
                    },
                    GradientDrawable().apply {
                        cornerRadius = context.dpF(16f)
                        setColor(Color.WHITE)
                    },
                )
                val pad = context.dp(6)
                setPadding(pad, pad, pad, pad)
                contentDescription = sticker.name.ifBlank { context.getString(R.string.sticker_title) }
                isClickable = true
                isFocusable = true
                attachPressScale(this)
                setOnClickListener { v ->
                    WitHaptics.confirm(v)
                    callbacks.onSendSticker(sticker.stickerId)
                }
                addView(
                    StickerImageView(context).apply {
                        bind(sticker.stickerId, sticker.name, resourceSize = 256)
                    },
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
            quickStickerRow.addView(
                tile,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = gap
                },
            )
        }
        refreshSendInteractivity()
    }

    fun setComposerAvailability(
        canSendSticker: Boolean,
        canSendPhotos: Boolean,
        globalClosed: Boolean,
    ) {
        val effectiveClosed = roomKind == ChatWelcomeRoomKind.GLOBAL_ROOM && globalClosed
        this.canSendSticker = canSendSticker && !effectiveClosed
        this.canSendPhotos = canSendPhotos && !effectiveClosed
        globalSendClosed = globalClosed
        if (roomKind == ChatWelcomeRoomKind.GLOBAL_ROOM) {
            bindGlobalRoomState()
        }
        refreshSendInteractivity()
    }

    fun releaseImages() {
        avatarImage.clearGlideOnRecycle()
        coverImageView.clearGlideOnRecycle()
        clearWorksGridImages()
        lastLoadedAvatarUrl = null
        lastLoadedBannerUrl = null
        lastWorkIds = emptyList()
    }

    private fun clearWorksGridImages() {
        for (i in 0 until worksGrid.childCount) {
            val child = worksGrid.getChildAt(i)
            if (child is ImageView) child.clearGlideOnRecycle()
        }
    }

    // ── Private binding helpers ─────────────────────────────────────

    private fun bindRoomStaticDefaults() {
        when (roomKind) {
            ChatWelcomeRoomKind.GLOBAL_ROOM -> {
                avatarImage.isVisible = false
                avatarMonogram.isVisible = false
                globalEmblem.isVisible = true
                actionsFlow.isVisible = false
                statsDivider.isVisible = false
                statsRow.isVisible = false
                worksSection.isVisible = false
                bindGlobalRoomState()
                icebreakerTitle.text = context.getString(R.string.chat_welcome_global_ice_title)
                icebreakerSubtitle.text = context.getString(R.string.chat_welcome_global_ice_sub)
                rebuildPromptChips(isArtist = false)
            }
            ChatWelcomeRoomKind.DEVELOPER_FEEDBACK -> {
                icebreakerTitle.text = context.getString(R.string.chat_welcome_dev_ice_title)
                icebreakerSubtitle.text = context.getString(R.string.chat_welcome_dev_ice_sub)
                rebuildPromptChips(isArtist = false)
            }
            ChatWelcomeRoomKind.PEER_DM -> {
                icebreakerTitle.text = context.getString(R.string.chat_welcome_dm_ice_title)
                icebreakerSubtitle.text = context.getString(R.string.chat_welcome_dm_ice_sub)
                lastPromptArtistMode = false
                rebuildPromptChips(isArtist = false)
            }
        }
    }

    private fun bindGlobalRoomState() {
        nameView.text = context.getString(R.string.chat_room_global_title)
        identityLineView.isVisible = true
        identityLineView.text = context.getString(
            if (globalSendClosed) {
                R.string.chat_welcome_global_closed_tag
            } else {
                R.string.chat_welcome_global_tag
            },
        )
        bioView.isVisible = true
        bioView.text = context.getString(
            if (globalSendClosed) {
                R.string.chat_welcome_global_closed_desc
            } else {
                R.string.chat_welcome_global_desc
            },
        )
        icebreakerCard.isVisible = !globalSendClosed
    }

    private fun bindAvatar(url: String?, displayName: String) {
        if (url.isNullOrBlank()) {
            if (lastLoadedAvatarUrl != null) {
                Glide.with(avatarImage).clear(avatarImage)
                lastLoadedAvatarUrl = null
            }
            avatarImage.isVisible = false
            avatarMonogram.isVisible = true
            avatarMonogram.text = ChatWelcomeModel.monogramOf(displayName)
            return
        }
        avatarImage.isVisible = true
        avatarMonogram.isVisible = false
        if (url == lastLoadedAvatarUrl) return
        lastLoadedAvatarUrl = url
        Glide.with(avatarImage)
            .load(GlideUrlChild(url))
            .placeholder(R.drawable.chat_avatar_placeholder)
            .error(R.drawable.chat_avatar_placeholder)
            .transition(DrawableTransitionOptions.withCrossFade(160))
            .into(avatarImage)
    }

    private fun bindCoverBanner(bannerUrl: String?) {
        if (bannerUrl.isNullOrBlank()) {
            if (lastLoadedBannerUrl != null) {
                Glide.with(coverImageView).clear(coverImageView)
                lastLoadedBannerUrl = null
            }
            coverImageView.isVisible = false
            coverScrimView.isVisible = false
            coverDecorView.isVisible = true
            return
        }
        coverImageView.isVisible = true
        coverScrimView.isVisible = true
        coverDecorView.isVisible = false
        if (bannerUrl == lastLoadedBannerUrl) return
        lastLoadedBannerUrl = bannerUrl
        Glide.with(coverImageView)
            .load(GlideUrlChild(bannerUrl))
            .transition(DrawableTransitionOptions.withCrossFade(200))
            .into(coverImageView)
    }

    private fun bindBadges(snapshot: ChatWelcomePeerSnapshot) {
        badgesFlow.removeAllViews()
        val badges = mutableListOf<Pair<String, BadgeTone>>()
        if (roomKind == ChatWelcomeRoomKind.DEVELOPER_FEEDBACK) {
            badges.add(context.getString(R.string.chat_welcome_badge_developer) to BadgeTone.ACCENT)
        }
        if (snapshot.isOfficial) {
            badges.add(context.getString(R.string.chat_welcome_badge_official) to BadgeTone.BLUE)
        }
        if (snapshot.isVolunteer && roomKind != ChatWelcomeRoomKind.DEVELOPER_FEEDBACK) {
            badges.add(context.getString(R.string.chat_welcome_badge_volunteer) to BadgeTone.GREEN)
        }
        if (snapshot.isAcceptRequest) {
            badges.add(context.getString(R.string.chat_welcome_badge_request) to BadgeTone.ACCENT)
        }
        badgesFlow.isVisible = badges.isNotEmpty()
        for ((label, tone) in badges) {
            badgesFlow.addView(buildBadgePill(label, tone))
        }
    }

    private fun bindStats(stats: List<ChatWelcomeStat>) {
        statsRow.removeAllViews()
        if (stats.isEmpty()) {
            statsDivider.isVisible = false
            statsRow.isVisible = false
            return
        }
        statsDivider.isVisible = true
        statsRow.isVisible = true

        stats.forEachIndexed { idx, stat ->
            if (idx > 0) {
                statsRow.addView(
                    View(context).apply {
                        setBackgroundColor(palette.cardHairline)
                    },
                    LinearLayout.LayoutParams(hairline, context.dp(22)),
                )
            }
            val labelRes = when (stat.kind) {
                ChatStatKind.WORKS -> R.string.chat_welcome_stat_works
                ChatStatKind.FOLLOWING -> R.string.chat_welcome_stat_following
                ChatStatKind.BOOKMARKS -> R.string.chat_welcome_stat_bookmarks
            }
            val cell = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                addView(
                    TextView(context).apply {
                        text = ChatWelcomeModel.formatCompactCount(stat.count)
                        typeface = context.v3Font(700)
                        fontFeatureSettings = "tnum"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                        setTextColor(text1)
                        includeFontPadding = false
                    },
                )
                addView(
                    TextView(context).apply {
                        text = context.getString(labelRes)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        setTextColor(text2)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = context.dp(2) },
                )
            }
            statsRow.addView(
                cell,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
    }

    private fun bindRecentWorks(works: List<ChatWelcomeWorkThumb>) {
        val ids = works.map { it.illustId }
        if (ids == lastWorkIds) return
        lastWorkIds = ids
        clearWorksGridImages()
        worksGrid.removeAllViews()

        if (works.isEmpty()) {
            worksSection.isVisible = false
            return
        }
        worksSection.isVisible = true

        val gap = context.dp(6)
        val placeholderBg = ContextCompat.getColor(context, R.color.v3_surface_2)
        val cornerModel = ShapeAppearanceModel.builder()
            .setAllCorners(CornerFamily.ROUNDED, context.dpF(12f))
            .build()

        works.forEachIndexed { idx, work ->
            val thumb = SquareShapeableImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                shapeAppearanceModel = cornerModel
                setBackgroundColor(placeholderBg)
                contentDescription = work.title.ifBlank { context.getString(R.string.chat_welcome_recent_works) }
                isClickable = true
                isFocusable = true
                attachPressScale(this)
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    callbacks.onOpenIllust(work.illustId)
                }
            }
            Glide.with(thumb)
                .load(GlideUrlChild(work.imageUrl))
                .transition(DrawableTransitionOptions.withCrossFade(180))
                .into(thumb)

            worksGrid.addView(
                thumb,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = gap
                },
            )
        }
        // Pad up to MAX_PREVIEW_WORKS slots so 1 or 2 works keep crisp 1/3 thumbnails instead of expanding full-width.
        for (idx in works.size until ChatWelcomeModel.MAX_PREVIEW_WORKS) {
            val spacer = View(context).apply { visibility = View.INVISIBLE }
            worksGrid.addView(
                spacer,
                LinearLayout.LayoutParams(0, 1, 1f).apply {
                    if (idx > 0) marginStart = gap
                },
            )
        }
    }

    private fun rebuildPromptChips(isArtist: Boolean) {
        promptFlow.removeAllViews()
        val promptResList = when (roomKind) {
            ChatWelcomeRoomKind.DEVELOPER_FEEDBACK -> listOf(
                R.string.chat_welcome_prompt_dev_bug,
                R.string.chat_welcome_prompt_dev_feature,
                R.string.chat_welcome_prompt_dev_question,
            )
            ChatWelcomeRoomKind.GLOBAL_ROOM -> listOf(
                R.string.chat_welcome_prompt_global_1,
                R.string.chat_welcome_prompt_global_2,
                R.string.chat_welcome_prompt_global_3,
            )
            ChatWelcomeRoomKind.PEER_DM -> if (isArtist) {
                listOf(
                    R.string.chat_welcome_prompt_hi,
                    R.string.chat_welcome_prompt_artist_love,
                    R.string.chat_welcome_prompt_artist_next,
                )
            } else {
                listOf(
                    R.string.chat_welcome_prompt_hi,
                    R.string.chat_welcome_prompt_dm_meet,
                    R.string.chat_welcome_prompt_dm_how,
                )
            }
        }

        val chipFill = ColorUtils.compositeColors(palette.alpha08, palette.cardFill)
        val chipBgFactory = {
            insetCapsuleRipple(
                fillColor = chipFill,
                strokeColor = palette.alpha15,
                rippleColor = palette.alpha20,
                verticalInsetPx = context.dp(6),
            )
        }

        for (resId in promptResList) {
            val phrase = context.getString(resId)
            val chip = TextView(context).apply {
                text = phrase
                gravity = Gravity.CENTER_VERTICAL
                typeface = context.v3Font(500)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(palette.textTagAux)
                minHeight = context.dp(48)
                setPadding(context.dp(14), 0, context.dp(14), 0)
                background = chipBgFactory()
                isClickable = true
                isFocusable = true
                attachPressScale(this)
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    callbacks.onSelectPrompt(phrase)
                }
            }
            promptFlow.addView(chip)
        }
    }

    private fun buildMediaActionPill(
        @DrawableRes iconRes: Int,
        label: String,
        onClick: (View) -> Unit,
    ): Pair<LinearLayout, TextView> {
        val labelView = TextView(context).apply {
            text = label
            typeface = context.v3Font(600)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.textTagAux)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = context.dp(48)
            setPadding(context.dp(14), 0, context.dp(14), 0)
            background = insetCapsuleRipple(
                fillColor = ColorUtils.compositeColors(palette.alpha10, palette.cardFill),
                strokeColor = palette.alpha20,
                rippleColor = palette.alpha20,
                verticalInsetPx = context.dp(5),
            )
            isClickable = true
            isFocusable = true
            attachPressScale(this)
            setOnClickListener(onClick)

            addView(
                ImageView(context).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(palette.textAccent)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(context.dp(18), context.dp(18)),
            )
            addView(
                labelView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = context.dp(7) },
            )
        }
        return pill to labelView
    }

    private enum class BadgeTone { ACCENT, BLUE, GREEN }

    private fun buildBadgePill(label: String, tone: BadgeTone): TextView {
        val (fill, fg) = when (tone) {
            BadgeTone.ACCENT -> ColorUtils.compositeColors(palette.alpha15, palette.cardFill) to palette.textTagAux
            BadgeTone.BLUE -> {
                val c = ContextCompat.getColor(context, R.color.v3_blue)
                val bg = ColorUtils.compositeColors(V3Palette.withAlpha(c, 0.14f), palette.cardFill)
                bg to ChatWelcomeModel.ensureBadgeContrast(c, bg, goLighter = palette.isDark)
            }
            BadgeTone.GREEN -> {
                val c = ContextCompat.getColor(context, R.color.v3_green)
                val bg = ColorUtils.compositeColors(V3Palette.withAlpha(c, 0.14f), palette.cardFill)
                bg to ChatWelcomeModel.ensureBadgeContrast(c, bg, goLighter = palette.isDark)
            }
        }
        return TextView(context).apply {
            text = label
            typeface = context.v3Font(600)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(fg)
            includeFontPadding = false
            setPadding(context.dp(9), context.dp(4), context.dp(9), context.dp(4))
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(fill)
            }
        }
    }

    private fun refreshSendInteractivity() {
        quickStickerRow.alpha = if (canSendSticker) 1f else 0.48f
        for (i in 0 until quickStickerRow.childCount) {
            quickStickerRow.getChildAt(i).isEnabled = canSendSticker
        }
        btnQuickPhoto.isEnabled = canSendPhotos
        btnQuickPhoto.alpha = if (canSendPhotos) 1f else 0.48f
        val canOpenStickers = !(roomKind == ChatWelcomeRoomKind.GLOBAL_ROOM && globalSendClosed)
        btnQuickSticker.isEnabled = canOpenStickers
        btnQuickSticker.alpha = if (canOpenStickers) 1f else 0.48f
    }

    private fun cardSurface(radiusDp: Float): GradientDrawable = GradientDrawable().apply {
        cornerRadius = context.dpF(radiusDp)
        setColor(palette.cardFill)
        setStroke(hairline, palette.cardHairline)
    }

    private fun insetCapsuleRipple(
        fillColor: Int,
        strokeColor: Int,
        rippleColor: Int,
        verticalInsetPx: Int,
    ): Drawable {
        val content = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(fillColor)
            setStroke(hairline, strokeColor)
        }
        val mask = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(Color.WHITE)
        }
        return RippleDrawable(
            ColorStateList.valueOf(rippleColor),
            zeroPaddingInset(content, verticalInsetPx),
            zeroPaddingInset(mask, verticalInsetPx),
        )
    }

    private fun zeroPaddingInset(drawable: Drawable, verticalInsetPx: Int): Drawable =
        object : InsetDrawable(drawable, 0, verticalInsetPx, 0, verticalInsetPx) {
            override fun getPadding(padding: Rect): Boolean {
                padding.setEmpty()
                return false
            }
        }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPressScale(target: View) {
        target.setOnTouchListener { v, ev ->
            if (!v.isEnabled || !areSystemAnimatorsEnabled(v.context)) return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(80L).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(130L).start()
            }
            false
        }
    }

    private fun areSystemAnimatorsEnabled(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ValueAnimator.areAnimatorsEnabled()
        } else {
            runCatching {
                Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
            }.getOrDefault(true)
        }

    // ── Internal lightweight views ──────────────────────────────────

    @SuppressLint("ViewConstructor")
    private class MaxWidthLinearLayout(
        context: Context,
        private val maxWidthPx: Int,
    ) : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val widthSize = MeasureSpec.getSize(widthMeasureSpec)
            val widthMode = MeasureSpec.getMode(widthMeasureSpec)
            val boundedSpec = if (widthSize > maxWidthPx && widthMode != MeasureSpec.UNSPECIFIED) {
                MeasureSpec.makeMeasureSpec(maxWidthPx, widthMode)
            } else {
                widthMeasureSpec
            }
            super.onMeasure(boundedSpec, heightMeasureSpec)
        }
    }

    private class SquareShapeableImageView(context: Context) : ShapeableImageView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val exact = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
            super.onMeasure(exact, exact)
        }
    }

    @SuppressLint("ViewConstructor")
    private class SquareTileFrameLayout(
        context: Context,
        private val maxSizePx: Int,
    ) : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val size = MeasureSpec.getSize(widthMeasureSpec).coerceAtMost(maxSizePx)
            val exact = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
            super.onMeasure(exact, exact)
        }
    }

    /**
     * Soft thematic header band for the welcome Hero card when the peer has no custom Pixiv cover.
     * Echoes [ceui.pixiv.ui.discovery.DiscoverSocialArtView]'s orbital arc & sparkle language.
     */
    @SuppressLint("ViewConstructor")
    private class HeroAmbientCoverView(
        context: Context,
        private val palette: V3Palette,
    ) : View(context) {

        private val d = resources.displayMetrics.density
        private val bgDrawable = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                ColorUtils.compositeColors(
                    V3Palette.withAlpha(palette.textAccent, if (palette.isDark) 0.24f else 0.14f),
                    palette.cardFill,
                ),
                ColorUtils.compositeColors(
                    V3Palette.withAlpha(palette.textAccent, if (palette.isDark) 0.10f else 0.06f),
                    palette.cardFill,
                ),
                palette.cardFill,
            ),
        )
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * d
            color = V3Palette.withAlpha(palette.textAccent, if (palette.isDark) 0.22f else 0.18f)
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = V3Palette.withAlpha(palette.textAccent, if (palette.isDark) 0.28f else 0.22f)
        }
        private val orbitRect = RectF()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            bgDrawable.setBounds(0, 0, width, height)
            bgDrawable.draw(canvas)

            // Soft concentric decorative orbit centered above the avatar
            val cx = w * 0.5f
            val cy = h * 0.92f
            orbitRect.set(cx - 88f * d, cy - 54f * d, cx + 88f * d, cy + 54f * d)
            canvas.withRotation(-8f, cx, cy) {
                drawOval(orbitRect, strokePaint)
            }

            // Two balanced sparkle accents
            drawSpark(canvas, cx - 72f * d, h * 0.40f, 5.5f * d)
            drawSpark(canvas, cx + 74f * d, h * 0.34f, 4.5f * d)
            canvas.drawCircle(cx - 48f * d, h * 0.26f, 2f * d, fillPaint)
            canvas.drawCircle(cx + 52f * d, h * 0.62f, 1.8f * d, fillPaint)
        }

        private fun drawSpark(canvas: Canvas, x: Float, y: Float, r: Float) {
            canvas.drawLine(x - r, y, x + r, y, strokePaint)
            canvas.drawLine(x, y - r, x, y + r, strokePaint)
        }
    }

    /**
     * Minimal RTL-aware horizontal wrap-flow container used for badges, starter chips,
     * and card action pills so long translations and 200% font scale never truncate or collide.
     */
    @SuppressLint("ViewConstructor")
    private class WrapFlowLayout(
        context: Context,
        private val horizontalSpacingPx: Int,
        private val verticalSpacingPx: Int,
        private val centerItems: Boolean,
    ) : ViewGroup(context) {

        private class Row {
            val children = mutableListOf<View>()
            var width: Int = 0
            var height: Int = 0

            fun reset() {
                children.clear()
                width = 0
                height = 0
            }
        }

        private val rowPool = mutableListOf<Row>()
        private var rowCount = 0

        private fun acquireRow(index: Int): Row {
            while (rowPool.size <= index) {
                rowPool.add(Row())
            }
            return rowPool[index].also { it.reset() }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxW = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
            val widthMode = MeasureSpec.getMode(widthMeasureSpec)
            rowCount = 0
            var current = acquireRow(0)
            var maxLineWidth = 0

            val childWSpec = if (widthMode == MeasureSpec.UNSPECIFIED) {
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            } else {
                MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST)
            }
            val childHSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.isGone) continue
                child.measure(childWSpec, childHSpec)
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                val nextW = if (current.children.isEmpty()) cw else current.width + horizontalSpacingPx + cw
                if (current.children.isNotEmpty() && widthMode != MeasureSpec.UNSPECIFIED && nextW > maxW) {
                    maxLineWidth = maxOf(maxLineWidth, current.width)
                    rowCount++
                    current = acquireRow(rowCount)
                }
                if (current.children.isNotEmpty()) current.width += horizontalSpacingPx
                current.children.add(child)
                current.width += cw
                current.height = maxOf(current.height, ch)
            }
            if (current.children.isNotEmpty()) {
                maxLineWidth = maxOf(maxLineWidth, current.width)
                rowCount++
            }

            var totalH = paddingTop + paddingBottom
            for (idx in 0 until rowCount) {
                totalH += rowPool[idx].height
                if (idx > 0) totalH += verticalSpacingPx
            }
            val resolvedW = resolveSize(maxLineWidth + paddingLeft + paddingRight, widthMeasureSpec)
            val resolvedH = resolveSize(totalH, heightMeasureSpec)
            setMeasuredDimension(resolvedW, resolvedH)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val availW = (r - l) - paddingLeft - paddingRight
            val isRtl = layoutDirection == LAYOUT_DIRECTION_RTL
            var y = paddingTop

            for (idx in 0 until rowCount) {
                val row = rowPool[idx]
                var x = if (centerItems) {
                    paddingLeft + ((availW - row.width) / 2).coerceAtLeast(0)
                } else {
                    paddingLeft
                }
                for (child in row.children) {
                    val cw = child.measuredWidth
                    val ch = child.measuredHeight
                    val top = y + (row.height - ch) / 2
                    val left = if (isRtl) (r - l) - x - cw else x
                    child.layout(left, top, left + cw, top + ch)
                    x += cw + horizontalSpacingPx
                }
                y += row.height + verticalSpacingPx
            }
        }
    }
}
