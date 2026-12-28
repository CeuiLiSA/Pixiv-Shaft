package ceui.pixiv.ui.navigation.drawer

import android.animation.Animator
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import ceui.lisa.R
import ceui.pixiv.community.CommunityUnreadObserver
import ceui.pixiv.ui.navigation.DrawerIconCatalog
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.IconButton
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.cardSurface
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.rowSurface
import ceui.pixiv.witstudio.theme.setTextWithIcon
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font

private const val MORPH_MS = 260L
private const val FADE_OUT_MS = 110L
private val MORPH_EASING = PathInterpolator(.2f, .9f, .25f, 1f)

/** 列表条目把用户动作交回宿主；条目自己不碰 ViewModel。 */
internal interface DrawerCellActions {
    fun open(entry: DrawerEntry)
    fun enterEditing()
    fun hide(source: View, entry: DrawerEntry)
    fun show(source: View, entry: DrawerEntry)
    fun pin(source: View, entry: DrawerEntry)
    fun unpin(source: View, entry: DrawerEntry)
    fun reset()

    /** 读屏的「上移 / 下移」，与拖动等价。 */
    fun moveBy(entry: DrawerEntry, delta: Int)
}

private fun View.popIn(animate: Boolean) {
    animate().cancel()
    isVisible = true
    if (!animate) {
        alpha = 1f
        scaleX = 1f
        scaleY = 1f
        return
    }
    alpha = 0f
    scaleX = .4f
    scaleY = .4f
    animate().alpha(1f).scaleX(1f).scaleY(1f)
        .setDuration(MORPH_MS).setInterpolator(OvershootInterpolator(1.8f)).start()
}

private fun View.fadeOut(animate: Boolean) {
    animate().cancel()
    if (!animate || !isVisible) {
        isVisible = false
        return
    }
    animate().alpha(0f).setDuration(FADE_OUT_MS).withEndAction { isVisible = false }.start()
}

/**
 * 拖起来的条目放大一点、浮起一层，松手弹回。
 *
 * 作用在 itemView 上，所以不能用 `View.animate()`：那是和列表的 ItemAnimator 共用的同一个对象，
 * 换位时它会先 cancel 掉在途动画，放大就停在半路、再也回不来。
 */
private class LiftAnimator(private val view: View, private val scale: Float) {
    private var running: Animator? = null

    fun setLifted(lifted: Boolean) {
        running?.cancel()
        val target = if (lifted) scale else 1f
        val z = if (lifted) view.context.dpF(10f) else 0f
        if (!motionEnabled()) {
            view.scaleX = target
            view.scaleY = target
            view.translationZ = z
            return
        }
        running = ObjectAnimator.ofPropertyValuesHolder(
            view,
            PropertyValuesHolder.ofFloat(View.SCALE_X, target),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, target),
            PropertyValuesHolder.ofFloat(View.TRANSLATION_Z, z),
        ).apply {
            duration = if (lifted) 180L else 220L
            interpolator = if (lifted) MORPH_EASING else OvershootInterpolator(1.6f)
            start()
        }
    }
}

/** 编辑态把「拖动」换成读屏能触发的上移 / 下移。 */
private class MoveActionsDelegate(
    private val entry: () -> DrawerEntry?,
    private val actions: DrawerCellActions,
) : AccessibilityDelegateCompat() {

    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        if (entry() == null) return
        info.addAction(
            AccessibilityActionCompat(R.id.drawer_a11y_move_up, host.context.getString(R.string.secure_dns_move_up))
        )
        info.addAction(
            AccessibilityActionCompat(R.id.drawer_a11y_move_down, host.context.getString(R.string.secure_dns_move_down))
        )
    }

    override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
        val target = entry() ?: return super.performAccessibilityAction(host, action, args)
        when (action) {
            R.id.drawer_a11y_move_up -> actions.moveBy(target, -1)
            R.id.drawer_a11y_move_down -> actions.moveBy(target, 1)
            else -> return super.performAccessibilityAction(host, action, args)
        }
        return true
    }
}

/** 「NEW」与未读数共用的小胶囊。 */
@SuppressLint("ViewConstructor")
private class DrawerBadgeView(context: Context, private val palette: V3Palette) : AppCompatTextView(context) {

    init {
        textSize = 10f
        typeface = context.v3Font(700)
        fontFeatureSettings = "tnum"
        includeFontPadding = false
        gravity = Gravity.CENTER
        minWidth = context.dp(18)
        maxLines = 1
        setPadding(context.dp(6), context.dp(3), context.dp(6), context.dp(3))
    }

    fun show(badge: DrawerBadge?) {
        isVisible = badge != null
        when (badge) {
            DrawerBadge.New -> {
                text = "NEW"
                setTextColor(palette.onPrimary)
                background = palette.pillPrimary()
            }
            is DrawerBadge.Unread -> {
                text = if (badge.count > 99) "99+" else badge.count.toString()
                setTextColor(Color.WHITE)
                background = shape(context.dpF(99f), CommunityUnreadObserver.BADGE_RED_COLOR)
            }
            null -> Unit
        }
    }
}

/**
 * 一行入口。浏览态整行可点；编辑态行首长出隐藏键、行尾长出固定键与拖动手柄。
 *
 * 切换时内边距一次到位，再用 translationX 把内容从旧位置滑过来——整屏十几行一起变，
 * 逐帧改 padding 会逐帧重新测量。
 */
@SuppressLint("ViewConstructor")
internal class DrawerRowView(
    context: Context,
    private val palette: V3Palette,
    private val actions: DrawerCellActions,
) : FrameLayout(context) {

    private val icon = ImageView(context).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val title = context.label("", 15f, 500)
    private val badge = DrawerBadgeView(context, palette)
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(52)
        addView(icon, LinearLayout.LayoutParams(context.dp(22), context.dp(22)).apply { marginEnd = context.dp(14) })
        addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(
            badge,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(8)
            }
        )
    }
    private val toggle = IconButton(context, R.drawable.ic_drawer_hide_24, "")
    private val pin = IconButton(context, R.drawable.ic_pin_outline_24, "")
    private val handle = IconButton(context, R.drawable.ic_drag_handle_24, "", context.color(R.color.v3_text_2)).apply {
        // 拖动对读屏没有意义，等价操作是整行上的「上移 / 下移」
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val tools = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(pin, LinearLayout.LayoutParams(context.dp(48), context.dp(48)))
        addView(handle, LinearLayout.LayoutParams(context.dp(44), context.dp(48)))
        isVisible = false
    }

    private var item: DrawerItem.Row? = null
    private var segment = -1
    private var dragging = false
    private val lift = LiftAnimator(this, 1.03f)

    init {
        toggle.isVisible = false
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(toggle, LayoutParams(context.dp(48), context.dp(48), Gravity.START or Gravity.CENTER_VERTICAL))
        addView(tools, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL))
        setContentInsets(start = 16, end = 16)
        ViewCompat.setAccessibilityDelegate(
            this,
            MoveActionsDelegate({ item?.takeIf { it.editing && !it.hidden }?.entry }, actions)
        )
        ViewCompat.setScreenReaderFocusable(this, true)
    }

    @SuppressLint("ClickableViewAccessibility")
    fun setOnHandleDown(onDown: () -> Unit) {
        handle.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) onDown()
            false
        }
    }

    fun bind(next: DrawerItem.Row, animate: Boolean) {
        val previous = item
        item = next
        val entry = next.entry
        val name = context.getString(entry.titleRes)
        if (previous?.entry != entry) {
            icon.setImageResource(DrawerIconCatalog.iconFor(entry.actionId))
            title.text = name
        }
        icon.imageTintList = tint(if (next.hidden) context.color(R.color.v3_text_2) else palette.floatingPillContent)
        title.setTextColor(context.color(if (next.hidden) R.color.v3_text_2 else R.color.v3_text_1))
        badge.show(next.badge)
        // 200% 字体下标题只剩两三个字宽，编辑态先让出图标
        icon.isVisible = !next.editing || resources.configuration.fontScale < 1.5f
        setSegment(next.index, next.total)

        val morph = animate && motionEnabled() && previous != null &&
            (previous.editing != next.editing || previous.hidden != next.hidden)
        val oldStart = content.paddingStart
        when {
            !next.editing -> setContentInsets(start = 16, end = 16)
            next.hidden -> setContentInsets(start = 50, end = 16)
            else -> setContentInsets(start = 50, end = 96)
        }
        content.animate().cancel()
        if (morph && oldStart != content.paddingStart) {
            val direction = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1 else 1
            content.translationX = (oldStart - content.paddingStart).toFloat() * direction
            content.animate().translationX(0f).setDuration(MORPH_MS).setInterpolator(MORPH_EASING).start()
        } else {
            content.translationX = 0f
        }

        bindToggle(next, name, morph && previous?.editing != next.editing)
        bindTools(next, name, morph)
        bindGestures(next, name)
    }

    private fun bindToggle(next: DrawerItem.Row, name: String, morph: Boolean) {
        if (!next.editing) {
            toggle.fadeOut(morph)
            return
        }
        toggle.icon.setImageResource(if (next.hidden) R.drawable.ic_drawer_show_24 else R.drawable.ic_drawer_hide_24)
        toggle.icon.imageTintList = tint(if (next.hidden) palette.textAccent else palette.floatingPillContent)
        toggle.contentDescription =
            context.getString(if (next.hidden) R.string.drawer_cd_show else R.string.drawer_cd_hide, name)
        toggle.setOnClickListener {
            if (next.hidden) actions.show(it, next.entry) else actions.hide(it, next.entry)
        }
        // 已隐藏的行整行就是「恢复」，读屏不必再念一遍行首的加号
        toggle.importantForAccessibility =
            if (next.hidden) IMPORTANT_FOR_ACCESSIBILITY_NO else IMPORTANT_FOR_ACCESSIBILITY_YES
        toggle.popIn(morph)
    }

    private fun bindTools(next: DrawerItem.Row, name: String, morph: Boolean) {
        if (!next.editing || next.hidden) {
            tools.fadeOut(morph)
            return
        }
        pin.contentDescription = context.getString(R.string.drawer_cd_pin, name)
        pin.setOnClickListener { actions.pin(it, next.entry) }
        tools.popIn(morph)
    }

    private fun bindGestures(next: DrawerItem.Row, name: String) {
        when {
            !next.editing -> {
                setOnClickListener { actions.open(next.entry) }
                setOnLongClickListener {
                    WitHaptics.prepareLongClick(it)
                    actions.enterEditing()
                    true
                }
            }
            next.hidden -> {
                setOnClickListener { actions.show(it, next.entry) }
                setOnLongClickListener(null)
            }
            else -> {
                setOnClickListener(null)
                setOnLongClickListener(null)
            }
        }
        isClickable = !next.editing || next.hidden
        isLongClickable = !next.editing
        contentDescription = if (next.hidden) context.getString(R.string.drawer_cd_show, name) else null
    }

    /** 连通分段的圆角跟着位置走；拖动过程中邻居换位也只改这里。 */
    fun setSegment(index: Int, total: Int) {
        val segment = when {
            total <= 1 -> 0
            index == 0 -> 1
            index == total - 1 -> 2
            else -> 3
        }
        item = item?.copy(index = index, total = total)
        // 拖在手里时四角都圆，位置先记下，落定再换成对应的分段
        if (dragging || this.segment == segment) return
        this.segment = segment
        background = context.rowSurface(index, total)
    }

    fun setDragging(value: Boolean) {
        dragging = value
        if (value) {
            segment = -1
            background = context.rowSurface(0, 1)
        } else {
            item?.let { setSegment(it.index, it.total) }
        }
        lift.setLifted(value)
    }

    private fun setContentInsets(start: Int, end: Int) {
        content.setPaddingRelative(context.dp(start), context.dp(12), context.dp(end), context.dp(12))
    }
}

/**
 * 常用快捷卡（2 列 Bento 布局）：左 30dp V3 异形图标块 + 右标题，整卡 52dp 起可点。
 * 相比四列纵向小磁贴，抽屉可收窄至 296dp 且右列左缘落在屏幕中线左侧，兼顾单手可达与首屏密度；
 * 编辑态行尾长出减号，整块点按即移出常用，长按拖动排序。
 */
@SuppressLint("ViewConstructor")
internal class DrawerTileView(
    context: Context,
    private val palette: V3Palette,
    private val actions: DrawerCellActions,
) : FrameLayout(context) {

    private val icon = ImageView(context).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val tile = FrameLayout(context).apply {
        val r = context.dpF(10f)
        val cut = context.dpF(4f)
        background = GradientDrawable().apply {
            cornerRadii = floatArrayOf(r, r, r, r, r, r, cut, cut)
            setColor(palette.alpha15)
        }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(icon, LayoutParams(context.dp(17), context.dp(17), Gravity.CENTER))
    }

    /** 紧凑卡里不塞「NEW」胶囊，沿用图标块右上带底色描边的圆点。 */
    private val newDot = View(context).apply {
        background = shape(context.dpF(99f), palette.primary, palette.cardFill, context.dp(2))
        isVisible = false
    }
    private val iconStage = FrameLayout(context).apply {
        clipChildren = false
        clipToPadding = false
        addView(tile, LayoutParams(context.dp(30), context.dp(30), Gravity.CENTER))
        addView(
            newDot,
            LayoutParams(context.dp(10), context.dp(10), Gravity.TOP or Gravity.END).apply {
                translationX = context.dpF(2f)
                translationY = -context.dpF(2f)
            }
        )
    }
    private val title = context.label("", 13f, 500).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val badge = DrawerBadgeView(context, palette)
    private val removeMark = ImageView(context).apply {
        setImageResource(R.drawable.ic_drawer_hide_24)
        imageTintList = tint(palette.textAccent)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isVisible = false
    }
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(52)
        clipChildren = false
        clipToPadding = false
        setPaddingRelative(context.dp(8), context.dp(8), context.dp(8), context.dp(8))
        background = context.cardSurface(16)
        addView(
            iconStage,
            LinearLayout.LayoutParams(context.dp(30), context.dp(30)).apply {
                marginEnd = context.dp(7)
            }
        )
        addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(
            badge,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(4)
            }
        )
        addView(
            removeMark,
            LinearLayout.LayoutParams(context.dp(20), context.dp(20)).apply {
                marginStart = context.dp(4)
            }
        )
        isClickable = true
        isFocusable = true
        pressScale()
    }

    private var item: DrawerItem.Tile? = null
    private var singleColumn = false
    private val lift = LiftAnimator(this, 1.04f)

    init {
        clipChildren = false
        clipToPadding = false
        // MATCH_PARENT 高度配合 GridLayoutManager 同行二轮测量，同行两张卡自动齐高
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        ViewCompat.setAccessibilityDelegate(
            content,
            MoveActionsDelegate({ item?.takeIf { it.editing }?.entry }, actions)
        )
    }

    fun setSingleColumn(value: Boolean) {
        if (singleColumn == value) return
        singleColumn = value
        if (value) {
            title.maxLines = Int.MAX_VALUE
            title.ellipsize = null
        } else {
            title.maxLines = 2
            title.ellipsize = TextUtils.TruncateAt.END
        }
    }

    fun bind(next: DrawerItem.Tile, animate: Boolean, singleColumn: Boolean) {
        val previous = item
        item = next
        setSingleColumn(singleColumn)
        val entry = next.entry
        val name = context.getString(entry.titleRes)
        if (previous?.entry != entry) {
            icon.setImageResource(DrawerIconCatalog.iconFor(entry.actionId))
            icon.imageTintList = tint(palette.textAccent)
            title.text = name
        }
        badge.show(next.badge as? DrawerBadge.Unread)
        newDot.isVisible = next.badge == DrawerBadge.New

        val morph = animate && motionEnabled() && previous?.editing != next.editing
        if (next.editing) {
            removeMark.popIn(morph)
            content.contentDescription = context.getString(R.string.drawer_cd_unpin, name)
            content.setOnClickListener { actions.unpin(it, entry) }
            content.setOnLongClickListener(null)
            content.isLongClickable = false
        } else {
            removeMark.fadeOut(morph)
            val unread = (next.badge as? DrawerBadge.Unread)?.count
            content.contentDescription = if (unread == null) name else "$name, $unread"
            content.setOnClickListener { actions.open(entry) }
            content.setOnLongClickListener {
                WitHaptics.prepareLongClick(it)
                actions.enterEditing()
                true
            }
        }
    }

    fun setDragging(dragging: Boolean) {
        content.background = if (dragging) {
            shape(context.dpF(16f), palette.cardFill, palette.alpha30, context.hairlinePx())
        } else {
            context.cardSurface(16)
        }
        content.elevation = if (dragging) context.dpF(6f) else 0f
        lift.setLifted(dragging)
    }
}

/** 「常用」标题行：浏览态行尾是「自定义」，编辑态换成已固定数。 */
@SuppressLint("ViewConstructor")
internal class DrawerQuickHeaderView(
    context: Context,
    palette: V3Palette,
    actions: DrawerCellActions,
) : LinearLayout(context) {

    private val count = context.label("", 12f, 500, context.color(R.color.v3_text_2)).apply {
        fontFeatureSettings = "tnum"
        setPadding(0, 0, context.dp(8), 0)
    }
    private val customize = context.label("", 13f, 600, palette.textAccent).apply {
        setTextWithIcon(context.getString(R.string.drawer_customize), R.drawable.ic_drawer_customize_24, 16, 6)
        gravity = Gravity.CENTER
        minHeight = context.dp(48)
        // 可见胶囊 32dp，上下各 8dp 透明沿凑满 48dp 热区
        val gap = context.dp(8)
        background = context.ripple(
            InsetDrawable(shape(context.dpF(99f), palette.alpha08), 0, gap, 0, gap),
            InsetDrawable(shape(context.dpF(99f), Color.WHITE), 0, gap, 0, gap),
        )
        setPadding(context.dp(12), 0, context.dp(12), 0)
        contentDescription = context.getString(R.string.drawer_customize_title)
        isFocusable = true
        setOnClickListener {
            WitHaptics.contextOpen(it)
            actions.enterEditing()
        }
        pressScale()
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(48)
        addView(
            sectionTitle(context, palette).apply { setText(R.string.me_section_quick) },
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(8)
            }
        )
        addView(customize, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(count, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    fun bind(item: DrawerItem.QuickHeader) {
        customize.isVisible = !item.editing
        count.isVisible = item.editing
        count.text = "${item.pinned} / ${DrawerCustomization.MAX_QUICK}"
    }
}

internal fun sectionTitle(context: Context, palette: V3Palette): TextView =
    context.label("", 13f, 700, palette.textAccent).apply { ViewCompat.setAccessibilityHeading(this, true) }

/** 分区空态：虚线框里一句话说明怎么把东西放进来。 */
internal fun drawerHint(context: Context, palette: V3Palette): TextView =
    context.label("", 13f, 400, context.color(R.color.v3_text_2)).apply {
        gravity = Gravity.CENTER
        minHeight = context.dp(64)
        setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
        background = GradientDrawable().apply {
            cornerRadius = context.dpF(20f)
            setStroke(context.hairlinePx(), palette.alpha30, context.dpF(5f), context.dpF(4f))
        }
    }

private fun tint(color: Int): ColorStateList = ColorStateList.valueOf(color)
