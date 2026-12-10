package ceui.pixiv.ui.recommend

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import ceui.lisa.R
import ceui.pixiv.ui.common.ToolbarThemeColors
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font

/**
 * 榜单顶栏筛选胶囊的统一状态模型，供宿主（[YearRankFragment] / [MonthRankFragment] /
 * [FragmentRecentRecommend]）把当前年份、月份或时间窗口渲染到 [RankToolbarPickerPill]。
 */
sealed interface RankSelectorState {
    /** 选项列表尚未就绪（首装网络往返中）：胶囊平滑隐藏，避免出现空白框。 */
    data object Loading : RankSelectorState

    /** 已确定当前选项（或从重建状态恢复）：在顶栏右侧以胶囊展示当前值与可选的 PRO/MAX 微标。 */
    data class Ready(
        val label: CharSequence,
        val badgeTier: MembershipTier = MembershipTier.FREE,
        val unlocked: Boolean = true,
        val contentDescription: CharSequence = label,
    ) : RankSelectorState

    /** 首装拉取失败且无当前选项：展示紧凑重试标签，点按直接重新拉取。 */
    data class Error(
        val label: CharSequence,
        val contentDescription: CharSequence = label,
    ) : RankSelectorState
}

/**
 * 宿主（如 [YearRankFragment]）与子页（[RankPickerPageFragment]）的顶栏筛选胶囊同步契约：
 * 子页不再在 TabLayout 下方自绘丑陋的第二条紫栏，而是把状态同步给宿主顶栏右侧的胶囊。
 */
interface RankSelectorHost {
    fun onPageSelectorStateChanged(type: String, state: RankSelectorState)
    fun onPagePickerExpandedChanged(type: String, expanded: Boolean)
}

/**
 * 榜单顶栏右侧的现代磨砂胶囊选择器（取代旧版 TabLayout 下方拉通一整行的丑陋下拉条）。
 *
 * 视觉与交互遵循 `docs/v3-design-philosophy.md`：
 * - 外层保持至少 48dp 触控热区，内层可见胶囊为 34dp 全圆胶囊（999dp），垂直居中于 Toolbar；
 * - 配色从 [ToolbarThemeColors] 实时派生：十档彩色与深色顶栏上呈通透磨砂白胶囊，
 *   「初雪白」浅色瓷白顶栏上自动切换为深墨轻底与细描边，确保所有主题对比度清晰；
 * - 数字使用 Montserrat SemiBold + `tnum` 等宽数字，切换年份/月份时胶囊宽度稳健不抖动；
 * - 展开底部 Bento 面板或 Liquid Glass 菜单时箭头平滑旋转 `0° → 180°`（关闭动画时直接到位），
 *   按压带 0.95 轻缩与语义轻震。
 */
class RankToolbarPickerPill @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val surface: LinearLayout
    private val labelView: TextView
    private val chevronView: ImageView
    private var expanded: Boolean = false
    private var hasRenderedContent: Boolean = false

    /** 供 [ceui.pixiv.witstudio.widget.WitLiquidGlassMenu] 锚定到精确的可见胶囊轮廓。 */
    val anchorSurface: View get() = surface

    init {
        minimumHeight = context.dp(48)
        minimumWidth = context.dp(48)
        isClickable = true
        isFocusable = true
        clipChildren = false
        clipToPadding = false

        val barBg = ToolbarThemeColors.background(context)
        val fg = ToolbarThemeColors.foreground(context)
        val isLightBar = ToolbarThemeColors.isLightBackground(barBg)

        val fillColor = ColorUtils.setAlphaComponent(fg, if (isLightBar) 0x12 else 0x29)
        val strokeColor = ColorUtils.setAlphaComponent(fg, if (isLightBar) 0x26 else 0x47)
        val rippleColor = ColorUtils.setAlphaComponent(fg, if (isLightBar) 0x1F else 0x3D)

        val pillShape = GradientDrawable().apply {
            cornerRadius = context.dpF(999f)
            setColor(fillColor)
            setStroke(context.hairlinePx(), strokeColor)
        }
        val pillMask = shape(context.dpF(999f), Color.WHITE)

        labelView = TextView(context).apply {
            textSize = 13.5f
            typeface = context.v3Font(600)
            fontFeatureSettings = "tnum"
            setTextColor(fg)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        chevronView = ImageView(context).apply {
            setImageResource(R.drawable.ic_baseline_keyboard_arrow_down_24)
            imageTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(fg, 0xE6))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        surface = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(34)
            setPaddingRelative(context.dp(12), context.dp(5), context.dp(8), context.dp(5))
            background = RippleDrawable(ColorStateList.valueOf(rippleColor), pillShape, pillMask)
            isDuplicateParentStateEnabled = true
            addView(
                labelView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                chevronView,
                LinearLayout.LayoutParams(context.dp(16), context.dp(16)).apply {
                    marginStart = context.dp(3)
                },
            )
        }

        addView(
            surface,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )

        pressScale(scale = 0.95f)
        ViewCompat.setAccessibilityDelegate(
            this,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfoCompat,
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            },
        )
    }

    override fun performClick(): Boolean {
        WitHaptics.selection(this)
        return super.performClick()
    }

    fun render(state: RankSelectorState) {
        when (state) {
            RankSelectorState.Loading -> {
                animate().cancel()
                visibility = INVISIBLE
                alpha = 0f
                isEnabled = false
                hasRenderedContent = false
                setExpanded(false, animate = false)
            }

            is RankSelectorState.Ready -> {
                labelView.text = RankChipBadges.formatSelectorLabel(
                    context = context,
                    baseText = state.label,
                    requiredTier = state.badgeTier,
                    unlocked = state.unlocked,
                )
                chevronView.isVisible = true
                contentDescription = state.contentDescription
                isEnabled = true
                revealIfNeeded()
            }

            is RankSelectorState.Error -> {
                labelView.text = state.label
                chevronView.isVisible = false
                contentDescription = state.contentDescription
                isEnabled = true
                setExpanded(false, animate = false)
                revealIfNeeded()
            }
        }
    }

    fun setExpanded(expanded: Boolean, animate: Boolean = true) {
        if (this.expanded == expanded && animate) return
        this.expanded = expanded
        val target = if (expanded) 180f else 0f
        chevronView.animate().cancel()
        if (animate && motionEnabled()) {
            chevronView.animate()
                .rotation(target)
                .setDuration(CHEVRON_ANIM_MS)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            chevronView.rotation = target
        }
    }

    private fun revealIfNeeded() {
        val wasHidden = visibility != VISIBLE || !hasRenderedContent
        hasRenderedContent = true
        visibility = VISIBLE
        if (wasHidden && motionEnabled()) {
            animate().cancel()
            alpha = 0f
            animate()
                .alpha(1f)
                .setDuration(REVEAL_ANIM_MS)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            animate().cancel()
            alpha = 1f
        }
    }

    private companion object {
        private const val CHEVRON_ANIM_MS = 200L
        private const val REVEAL_ANIM_MS = 180L
    }
}
