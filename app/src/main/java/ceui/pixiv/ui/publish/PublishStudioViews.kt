package ceui.pixiv.ui.publish

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import ceui.lisa.R
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.rowShape
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * 插画投稿工作台专用 V3 视觉零件：全部从 [V3Palette] 运行时派生，兼容十套预设主题、
 * 自定义 HEX、日夜双模、320dp 窄屏与 200% 字体缩放。
 */
internal class PublishStudioKit(private val context: Context) {

    val palette: V3Palette = V3Palette.from(context)
    val bgColor: Int = context.color(R.color.v3_bg)
    val text1: Int = context.color(R.color.v3_text_1)
    val text2: Int = context.color(R.color.v3_text_2)
    val text3: Int = context.color(R.color.v3_text_3)
    val green: Int = context.color(R.color.v3_green)
    val danger: Int = context.color(R.color.v3_danger)
    val pink: Int = context.color(R.color.v3_pink)
    val surfaceIdleOnCard: Int = ColorUtils.compositeColors(context.color(R.color.v3_surface_2), palette.cardFill)
    val surfaceIdleOnBg: Int = ColorUtils.compositeColors(context.color(R.color.v3_surface_3), bgColor)

    /** 合成后校正至 WCAG ≥ 4.5:1 对比度的前景色（兼顾亮黄/初雪白/夜间暗底）。 */
    @ColorInt
    fun contrastText(@ColorInt seed: Int, @ColorInt background: Int): Int {
        val opaqueBg = ColorUtils.setAlphaComponent(background, 255)
        var candidate = ColorUtils.setAlphaComponent(seed, 255)
        if (ColorUtils.calculateContrast(candidate, opaqueBg) >= 4.5) return candidate
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(candidate, hsl)
        val goLighter = ColorUtils.calculateLuminance(opaqueBg) < 0.35
        repeat(24) {
            hsl[2] = if (goLighter) (hsl[2] + 0.04f).coerceAtMost(0.96f) else (hsl[2] - 0.04f).coerceAtLeast(0.08f)
            candidate = ColorUtils.HSLToColor(hsl)
            if (ColorUtils.calculateContrast(candidate, opaqueBg) >= 4.5) return candidate
        }
        return if (goLighter) Color.WHITE else Color.rgb(26, 26, 46)
    }

    /** 4×18dp 主题竖条 + 18sp Bold 分区标题 + 可选右侧小标（如「必填」「已完成」「2 / 10」）。 */
    fun sectionHeader(
        title: CharSequence,
        badgeText: CharSequence? = null,
        @ColorInt badgeSeed: Int? = null,
    ): Pair<LinearLayout, TextView> {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val accentBar = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(palette.primary, palette.scrollProgressMid),
            ).apply { cornerRadius = context.dpF(99f) }
        }
        row.addView(
            accentBar,
            LinearLayout.LayoutParams(context.dp(4), context.dp(18)).apply {
                marginEnd = context.dp(10)
            },
        )
        val titleView = context.label(title, 18f, 700, text1).apply {
            ViewCompat.setAccessibilityHeading(this, true)
        }
        row.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
        val badge = context.label(badgeText ?: "", 12f, 600, palette.textAccent).apply {
            fontFeatureSettings = "tnum"
            setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
            isVisible = !badgeText.isNullOrEmpty()
        }
        if (badgeText != null) {
            styleStatusBadge(badge, badgeText, badgeSeed ?: palette.primary, neutral = false)
        }
        row.addView(badge, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(8) })
        return row to badge
    }

    fun styleStatusBadge(
        badge: TextView,
        text: CharSequence,
        @ColorInt accentSeed: Int = palette.primary,
        neutral: Boolean = false,
    ) {
        badge.text = text
        badge.isVisible = text.isNotEmpty()
        if (neutral) {
            badge.background = shape(context.dpF(999f), surfaceIdleOnBg)
            badge.setTextColor(text2)
        } else {
            val fill = ColorUtils.compositeColors(
                ColorUtils.setAlphaComponent(accentSeed, if (palette.isDark) 0x33 else 0x22),
                bgColor,
            )
            badge.background = shape(context.dpF(999f), fill)
            badge.setTextColor(contrastText(accentSeed, fill))
        }
    }

    /** 22dp V3 内容卡片容器。 */
    fun studioCard(paddingDp: Int = 18): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = context.card(22)
        val p = context.dp(paddingDp)
        setPadding(p, p, p, p)
    }

    /** 带说明图标（48dp 热区）的行头。 */
    fun fieldHeaderRow(
        title: CharSequence,
        badge: TextView? = null,
        infoContentDescription: String? = null,
        onInfoClick: (() -> Unit)? = null,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val titleTv = context.label(title, 15f, 600, text1)
        addView(titleTv, LinearLayout.LayoutParams(-2, -2))
        if (onInfoClick != null) {
            val infoBtn = FrameLayout(context).apply {
                minimumWidth = context.dp(48)
                minimumHeight = context.dp(48)
                isClickable = true
                isFocusable = true
                contentDescription = infoContentDescription ?: title.toString()
                background = context.ripple(null, shape(999f, Color.WHITE))
                setOnClickListener {
                    WitHaptics.tick(it)
                    onInfoClick()
                }
                addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.ic_v3_info_outline_24)
                        imageTintList = ColorStateList.valueOf(text2)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    FrameLayout.LayoutParams(context.dp(18), context.dp(18), Gravity.CENTER),
                )
            }
            addView(infoBtn, LinearLayout.LayoutParams(context.dp(40), context.dp(40)))
        }
        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        if (badge != null) {
            addView(badge, LinearLayout.LayoutParams(-2, -2))
        }
    }

    enum class DockPrimaryButtonStyle {
        /** 不缺失、可正常发布：主题实色胶囊 + `onPrimary` 前景（active）。 */
        ACTIVE,

        /** 存在缺项或待修复错误：日夜 `v3_danger` 语义破坏性配色（destructive，不随用户主色变化）。 */
        DESTRUCTIVE,

        /** 无缺项但正在读取新选图片等短暂等待态：中性柔和胶囊，不误报缺项。 */
        PENDING,
    }

    internal data class DestructivePillColors(
        @ColorInt val fill: Int,
        @ColorInt val stroke: Int,
        @ColorInt val text: Int,
        @ColorInt val ripple: Int,
    )

    /** 缺项提示与未就绪发布按钮共用的日夜破坏性胶囊色板（按合成后背景校正至 WCAG ≥ 4.5:1）。 */
    internal fun destructivePillColors(): DestructivePillColors {
        val fill = ColorUtils.compositeColors(
            ColorUtils.setAlphaComponent(danger, if (palette.isDark) 0x33 else 0x1E),
            palette.cardFill,
        )
        val stroke = ColorUtils.setAlphaComponent(danger, if (palette.isDark) 0x66 else 0x55)
        val text = contrastText(danger, fill)
        val ripple = ColorUtils.setAlphaComponent(danger, 0x30)
        return DestructivePillColors(fill = fill, stroke = stroke, text = text, ripple = ripple)
    }

    /**
     * 整宽 56dp 主操作按钮：
     * - [DockPrimaryButtonStyle.ACTIVE]：复用 `V3Palette.pillPrimary` 实色胶囊（避免 `StateListDrawable` 淡入在 `RippleDrawable` 内丢底色）；
     * - [DockPrimaryButtonStyle.DESTRUCTIVE]：存在缺项时采用日夜 `v3_danger` 破坏性配色；
     * - [DockPrimaryButtonStyle.PENDING]：无缺项但图片读取中时使用中性柔和胶囊。
     */
    fun stylePrimaryDockButton(button: TextView, style: DockPrimaryButtonStyle) {
        button.apply {
            gravity = Gravity.CENTER
            minHeight = context.dp(56)
            textSize = 15.5f
            typeface = context.v3Font(600)
            setPadding(context.dp(20), context.dp(12), context.dp(20), context.dp(12))
            when (style) {
                DockPrimaryButtonStyle.ACTIVE -> {
                    setTextColor(palette.onPrimary)
                    val fill = palette.pillPrimary(context.dpF(28f))
                    background = RippleDrawable(
                        ColorStateList.valueOf(ColorUtils.setAlphaComponent(palette.onPrimary, 0x33)),
                        fill,
                        shape(context.dpF(28f), Color.WHITE),
                    )
                }
                DockPrimaryButtonStyle.DESTRUCTIVE -> {
                    val colors = destructivePillColors()
                    setTextColor(colors.text)
                    background = RippleDrawable(
                        ColorStateList.valueOf(colors.ripple),
                        shape(context.dpF(28f), colors.fill, colors.stroke, context.hairlinePx()),
                        shape(context.dpF(28f), Color.WHITE),
                    )
                }
                DockPrimaryButtonStyle.PENDING -> {
                    val mutedFill = ColorUtils.compositeColors(palette.alpha15, palette.cardFill)
                    setTextColor(contrastText(text2, mutedFill))
                    background = RippleDrawable(
                        ColorStateList.valueOf(palette.alpha20),
                        shape(context.dpF(28f), mutedFill, palette.cardHairline, context.hairlinePx()),
                        shape(context.dpF(28f), Color.WHITE),
                    )
                }
            }
            isClickable = true
            isFocusable = true
        }
    }

    fun stylePrimaryDockButton(button: TextView, enabled: Boolean) {
        stylePrimaryDockButton(
            button,
            if (enabled) DockPrimaryButtonStyle.ACTIVE else DockPrimaryButtonStyle.DESTRUCTIVE,
        )
    }

    /** 48–56dp 浅色次级胶囊按钮（预览 / 重置等）。 */
    fun tonalPill(
        text: CharSequence,
        @DrawableRes iconRes: Int? = null,
        minHeightDp: Int = 56,
        onClick: () -> Unit,
    ): TextView = context.label(text, 14f, 600, palette.textAccent).apply {
        gravity = Gravity.CENTER
        minHeight = context.dp(minHeightDp)
        minWidth = context.dp(48)
        setPadding(context.dp(18), context.dp(10), context.dp(18), context.dp(10))
        val fill = ColorUtils.compositeColors(palette.alpha15, palette.cardFill)
        background = context.ripple(
            shape(context.dpF(28f), fill, palette.alpha30, context.hairlinePx()),
            shape(context.dpF(28f), Color.WHITE),
        )
        setTextColor(contrastText(palette.textAccent, fill))
        if (iconRes != null) {
            ContextCompat.getDrawable(context, iconRes)?.mutate()?.let { d ->
                d.setTint(currentTextColor)
                d.setBounds(0, 0, context.dp(18), context.dp(18))
                setCompoundDrawablesRelative(d, null, null, null)
                compoundDrawablePadding = context.dp(6)
            }
        }
        isClickable = true
        isFocusable = true
        pressScale()
        setOnClickListener {
            WitHaptics.tick(it)
            onClick()
        }
    }

    /**
     * MD3-E 连通分段按钮组：支持为各档位单独指定语义强调色（如 R-18 用 `v3_pink`、R-18G 用 `v3_danger`），
     * 选中段平滑切为全圆胶囊 + 对应语义高对比度配色，未选段保留 20/8 连通形态。
     */
    data class SegmentOption(
        val label: CharSequence,
        @ColorInt val semanticAccent: Int? = null,
    )

    inner class SegmentControl(
        val container: LinearLayout,
        private val views: List<TextView>,
        private val options: List<SegmentOption>,
    ) {
        private var selectedIndex: Int = -1
        private var locked: Boolean = false

        fun select(index: Int, locked: Boolean = false) {
            if (selectedIndex == index && this.locked == locked) return
            selectedIndex = index
            this.locked = locked
            views.forEachIndexed { i, tv ->
                val chosen = i == index
                tv.isSelected = chosen
                tv.isEnabled = !locked
                tv.alpha = when {
                    locked && !chosen -> 0.42f
                    locked -> 0.78f
                    else -> 1f
                }
                val accent = options[i].semanticAccent ?: palette.primary
                if (chosen) {
                    val fill = ColorUtils.compositeColors(
                        ColorUtils.setAlphaComponent(accent, if (palette.isDark) 0x3A else 0x24),
                        palette.cardFill,
                    )
                    val stroke = ColorUtils.setAlphaComponent(accent, if (palette.isDark) 0x70 else 0x55)
                    tv.background = insetNoPadding(
                        RippleDrawable(
                            ColorStateList.valueOf(ColorUtils.setAlphaComponent(accent, 0x30)),
                            shape(context.dpF(999f), fill, stroke, context.dpF(1.2f).toInt().coerceAtLeast(1)),
                            shape(context.dpF(999f), Color.WHITE),
                        ),
                        0,
                        context.dp(4),
                    )
                    tv.setTextColor(contrastText(accent, fill))
                    tv.typeface = context.v3Font(600)
                } else {
                    val outer = context.dpF(20f)
                    val inner = context.dpF(8f)
                    val startR = if (i == 0) outer else inner
                    val endR = if (i == options.lastIndex) outer else inner
                    val idleDrawable = corneredDrawable(surfaceIdleOnCard, startR, endR)
                    val maskDrawable = corneredDrawable(Color.WHITE, startR, endR)
                    tv.background = insetNoPadding(
                        RippleDrawable(ColorStateList.valueOf(palette.alpha20), idleDrawable, maskDrawable),
                        0,
                        context.dp(4),
                    )
                    tv.setTextColor(text1)
                    tv.typeface = context.v3Font(500)
                }
            }
        }
    }

    fun connectedSegments(
        options: List<SegmentOption>,
        onSelect: (Int) -> Unit,
    ): SegmentControl {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val views = options.mapIndexed { idx, opt ->
            context.label(opt.label, 14f, 500, text1).apply {
                gravity = Gravity.CENTER
                minHeight = context.dp(48)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(10))
                isClickable = true
                isFocusable = true
                pressScale()
                setOnClickListener {
                    if (!isSelected && isEnabled) {
                        WitHaptics.selection(it)
                        onSelect(idx)
                    }
                }
                ViewCompat.setAccessibilityDelegate(
                    this,
                    object : AccessibilityDelegateCompat() {
                        override fun onInitializeAccessibilityNodeInfo(
                            host: View,
                            info: AccessibilityNodeInfoCompat,
                        ) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.isCheckable = true
                            info.isChecked = host.isSelected
                            info.className = android.widget.RadioButton::class.java.name
                        }
                    },
                )
            }.also { tv ->
                row.addView(
                    tv,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                        if (idx > 0) marginStart = context.dp(3)
                    },
                )
            }
        }
        return SegmentControl(row, views, options)
    }

    /**
     * 公开范围 2×2 视觉选择卡网格（窄屏 < 340dp 或大字体 ≥ 1.3× 自动切单列防挤字）。
     */
    data class VisibilityCardSpec(
        val value: PublishVisibility,
        @DrawableRes val iconRes: Int,
        val title: CharSequence,
        val subtitle: CharSequence,
    )

    inner class VisibilitySelector(
        val root: LinearLayout,
        private val cards: List<Pair<PublishVisibility, CardHandles>>,
    ) {
        private var currentSelected: PublishVisibility? = null

        fun select(selected: PublishVisibility) {
            if (currentSelected == selected) return
            currentSelected = selected
            cards.forEach { (value, h) ->
                val active = value == selected
                h.root.isSelected = active
                if (active) {
                    val fill = ColorUtils.compositeColors(palette.alpha15, palette.cardFill)
                    val stroke = palette.textAccent
                    h.root.background = context.ripple(
                        shape(context.dpF(18f), fill, stroke, context.dpF(1.5f).toInt().coerceAtLeast(1)),
                        shape(context.dpF(18f), Color.WHITE),
                    )
                    val accentOnFill = contrastText(palette.textAccent, fill)
                    h.iconBg.background = shape(
                        context.dpF(12f),
                        ColorUtils.setAlphaComponent(palette.primary, if (palette.isDark) 0x38 else 0x24),
                    )
                    h.icon.imageTintList = ColorStateList.valueOf(accentOnFill)
                    h.title.setTextColor(accentOnFill)
                    h.title.typeface = context.v3Font(700)
                    h.check.isVisible = true
                } else {
                    h.root.background = context.ripple(
                        shape(context.dpF(18f), palette.cardFill, palette.cardHairline, context.hairlinePx()),
                        shape(context.dpF(18f), Color.WHITE),
                    )
                    h.iconBg.background = shape(context.dpF(12f), surfaceIdleOnCard)
                    h.icon.imageTintList = ColorStateList.valueOf(text2)
                    h.title.setTextColor(text1)
                    h.title.typeface = context.v3Font(600)
                    h.check.isVisible = false
                }
            }
        }
    }

    inner class CardHandles(
        val root: LinearLayout,
        val iconBg: FrameLayout,
        val icon: ImageView,
        val title: TextView,
        val check: FrameLayout,
    )

    fun visibilityCards(
        specs: List<VisibilityCardSpec>,
        onSelect: (PublishVisibility) -> Unit,
    ): VisibilitySelector {
        val dm = context.resources.displayMetrics
        val widthDp = dm.widthPixels / dm.density
        val fontScale = context.resources.configuration.fontScale
        val singleColumn = widthDp < 340f || fontScale >= 1.35f

        val outer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val handles = mutableListOf<Pair<PublishVisibility, CardHandles>>()

        fun buildCard(spec: VisibilityCardSpec): CardHandles {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(14))
                minimumHeight = context.dp(88)
                isClickable = true
                isFocusable = true
                pressScale()
                setOnClickListener {
                    if (!isSelected) {
                        WitHaptics.selection(it)
                        onSelect(spec.value)
                    }
                }
                ViewCompat.setAccessibilityDelegate(
                    this,
                    object : AccessibilityDelegateCompat() {
                        override fun onInitializeAccessibilityNodeInfo(
                            host: View,
                            info: AccessibilityNodeInfoCompat,
                        ) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.isCheckable = true
                            info.isChecked = host.isSelected
                            info.className = android.widget.RadioButton::class.java.name
                        }
                    },
                )
            }
            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val icon = ImageView(context).apply {
                setImageResource(spec.iconRes)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val iconBg = FrameLayout(context).apply {
                addView(icon, FrameLayout.LayoutParams(context.dp(18), context.dp(18), Gravity.CENTER))
            }
            topRow.addView(iconBg, LinearLayout.LayoutParams(context.dp(34), context.dp(34)))
            topRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            val check = FrameLayout(context).apply {
                background = shape(999f, palette.primary)
                isVisible = false
                addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.ic_check_24dp)
                        imageTintList = ColorStateList.valueOf(palette.onPrimary)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    FrameLayout.LayoutParams(context.dp(14), context.dp(14), Gravity.CENTER),
                )
            }
            topRow.addView(check, LinearLayout.LayoutParams(context.dp(20), context.dp(20)))
            card.addView(topRow, LinearLayout.LayoutParams(-1, -2))

            val titleTv = context.label(spec.title, 14f, 600, text1)
            card.addView(titleTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })

            val subTv = context.label(spec.subtitle, 12f, 400, text2).apply {
                lineHeightRatio(1.35f)
            }
            card.addView(subTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(3) })
            return CardHandles(card, iconBg, icon, titleTv, check)
        }

        if (singleColumn) {
            specs.forEachIndexed { idx, spec ->
                val h = buildCard(spec)
                handles += spec.value to h
                outer.addView(
                    h.root,
                    LinearLayout.LayoutParams(-1, -2).apply {
                        if (idx > 0) topMargin = context.dp(10)
                    },
                )
            }
        } else {
            specs.chunked(2).forEachIndexed { rowIdx, pair ->
                val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                pair.forEachIndexed { colIdx, spec ->
                    val h = buildCard(spec)
                    handles += spec.value to h
                    row.addView(
                        h.root,
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                            if (colIdx > 0) marginStart = context.dp(10)
                        },
                    )
                }
                outer.addView(
                    row,
                    LinearLayout.LayoutParams(-1, -2).apply {
                        if (rowIdx > 0) topMargin = context.dp(10)
                    },
                )
            }
        }

        return VisibilitySelector(outer, handles)
    }

    /** 20/5 连通分段开关行（`MaterialSwitch` 局部 M3 主题 + `V3Palette` 染色 + 可选 `?` 详情入口）。 */
    fun connectedSwitchRow(
        index: Int,
        total: Int,
        title: CharSequence,
        subtitle: CharSequence,
        onToggle: (Boolean) -> Unit,
        onInfoClick: (() -> Unit)? = null,
    ): Pair<LinearLayout, MaterialSwitch> {
        val m3 = ContextThemeWrapper(context, com.google.android.material.R.style.Theme_Material3_DayNight_NoActionBar)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        val switch = MaterialSwitch(m3).apply {
            thumbTintList = ColorStateList(states, intArrayOf(palette.onPrimary, text2))
            trackTintList = ColorStateList(states, intArrayOf(palette.primary, surfaceIdleOnCard))
            trackDecorationTintList = ColorStateList(states, intArrayOf(Color.TRANSPARENT, text2))
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(64)
            background = context.ripple(context.rowShape(index, total), context.rowShape(index, total, Color.WHITE))
            setPadding(context.dp(16), context.dp(12), context.dp(14), context.dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val target = !switch.isChecked
                WitHaptics.toggle(it, target)
                onToggle(target)
            }
        }

        val textCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val titleLine = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleLine.addView(context.label(title, 15f, 600, text1), LinearLayout.LayoutParams(-2, -2))
        if (onInfoClick != null) {
            val infoBtn = FrameLayout(context).apply {
                minimumWidth = context.dp(40)
                minimumHeight = context.dp(40)
                isClickable = true
                isFocusable = true
                contentDescription = title.toString()
                background = context.ripple(null, shape(999f, Color.WHITE))
                setOnClickListener {
                    WitHaptics.tick(it)
                    onInfoClick()
                }
                addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.ic_v3_info_outline_24)
                        imageTintList = ColorStateList.valueOf(text2)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    FrameLayout.LayoutParams(context.dp(17), context.dp(17), Gravity.CENTER),
                )
            }
            titleLine.addView(infoBtn, LinearLayout.LayoutParams(context.dp(36), context.dp(36)))
        }
        textCol.addView(titleLine, LinearLayout.LayoutParams(-1, -2))
        textCol.addView(
            context.label(subtitle, 12.5f, 400, text2).apply { lineHeightRatio(1.4f) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) },
        )

        row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(switch, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(12) })

        ViewCompat.setAccessibilityDelegate(
            row,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfoCompat,
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.isCheckable = true
                    info.isChecked = switch.isChecked
                    info.className = android.widget.Switch::class.java.name
                }
            },
        )
        return row to switch
    }

    /**
     * 已添加标签胶囊：原文 +（可选）中文译文 + 末端独立 `×` 删除按钮；
     * 可见胶囊 34dp 高，靠透明上下沿补满 48dp 热区（清除 InsetDrawable padding 避免撑胖胶囊）。
     */
    fun addedTagChip(
        item: PublishTagItem,
        removeDescription: String,
        onRemove: () -> Unit,
    ): LinearLayout {
        val fill = ColorUtils.compositeColors(palette.alpha20, palette.cardFill)
        val stroke = palette.alpha30
        val labelColor = palette.textTag
        val auxColor = palette.textTagAux

        val visibleBg = shape(context.dpF(20f), fill, stroke, context.hairlinePx())
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(48)
            background = insetNoPadding(visibleBg, 0, context.dp(7))
            setPaddingRelative(context.dp(13), context.dp(7), context.dp(2), context.dp(7))
            pressScale()

            val displayText = SpannableStringBuilder("#").apply {
                setSpan(ForegroundColorSpan(auxColor), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                append(item.name)
                if (!item.translatedName.isNullOrBlank()) {
                    append("  ")
                    val start = length
                    append(item.translatedName)
                    setSpan(RelativeSizeSpan(0.88f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(auxColor), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            val tv = context.label(displayText, 13f, 600, labelColor).apply {
                maxLines = 2
            }
            addView(tv, LinearLayout.LayoutParams(-2, -2))

            val removeBtn = FrameLayout(context).apply {
                minimumWidth = context.dp(34)
                minimumHeight = context.dp(34)
                isClickable = true
                isFocusable = true
                contentDescription = removeDescription
                background = context.ripple(null, shape(999f, Color.WHITE))
                setOnClickListener {
                    WitHaptics.tick(it)
                    onRemove()
                }
                addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.ic_close_black_24dp)
                        imageTintList = ColorStateList.valueOf(auxColor)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    FrameLayout.LayoutParams(context.dp(15), context.dp(15), Gravity.CENTER),
                )
            }
            addView(removeBtn, LinearLayout.LayoutParams(context.dp(34), context.dp(34)).apply { marginStart = context.dp(2) })
        }
    }

    /** 推荐标签 / 快捷补充胶囊（48dp 热区，32dp 可见胶囊）。 */
    fun quickAddTagChip(
        item: PublishTagItem,
        onClick: () -> Unit,
    ): TextView {
        val fill = ColorUtils.compositeColors(palette.alpha08, palette.cardFill)
        val displayText = SpannableStringBuilder("+ ").apply {
            setSpan(ForegroundColorSpan(palette.textAccent), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append(item.name)
            if (!item.translatedName.isNullOrBlank()) {
                append(" · ")
                val start = length
                append(item.translatedName)
                setSpan(RelativeSizeSpan(0.88f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(text2), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return context.label(displayText, 13f, 500, text1).apply {
            gravity = Gravity.CENTER_VERTICAL
            minHeight = context.dp(48)
            setPadding(context.dp(13), context.dp(8), context.dp(13), context.dp(8))
            background = insetNoPadding(
                context.ripple(
                    shape(context.dpF(18f), fill, palette.alpha15, context.hairlinePx()),
                    shape(context.dpF(18f), Color.WHITE),
                ),
                0,
                context.dp(8),
            )
            isClickable = true
            isFocusable = true
            pressScale()
            setOnClickListener {
                WitHaptics.selection(it)
                onClick()
            }
        }
    }

    /** 底部缺项提示胶囊：语义为缺失/待补齐，采用日夜 `v3_danger` 破坏性配色（不随主色变化）；点击平滑滚动并聚焦到对应未填字段。 */
    fun readinessIssueChip(
        text: CharSequence,
        onClick: () -> Unit,
    ): TextView {
        val colors = destructivePillColors()
        return context.label(text, 12f, 600, colors.text).apply {
            gravity = Gravity.CENTER_VERTICAL
            minHeight = context.dp(34)
            setPadding(context.dp(11), context.dp(6), context.dp(11), context.dp(6))
            background = RippleDrawable(
                ColorStateList.valueOf(colors.ripple),
                shape(context.dpF(999f), colors.fill, colors.stroke, context.hairlinePx()),
                shape(context.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale()
            setOnClickListener {
                WitHaptics.tick(it)
                onClick()
            }
        }
    }

    private fun corneredDrawable(@ColorInt fill: Int, start: Float, end: Float): GradientDrawable {
        val rtl = context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val left = if (rtl) end else start
        val right = if (rtl) start else end
        return GradientDrawable().apply {
            cornerRadii = floatArrayOf(left, left, right, right, right, right, left, left)
            setColor(fill)
        }
    }

    /** 按 `docs/v3-design-philosophy.md` 约定清空 InsetDrawable 的 getPadding，避免撑胖可见胶囊。 */
    fun insetNoPadding(inner: Drawable, horizontalPx: Int, verticalPx: Int): InsetDrawable =
        object : InsetDrawable(inner, horizontalPx, verticalPx, horizontalPx, verticalPx) {
            override fun getPadding(padding: Rect): Boolean = false
        }

    companion object {
        fun resolveDockButtonStyle(
            isReadyToPublish: Boolean,
            hasIssues: Boolean,
        ): DockPrimaryButtonStyle = when {
            isReadyToPublish -> DockPrimaryButtonStyle.ACTIVE
            hasIssues -> DockPrimaryButtonStyle.DESTRUCTIVE
            else -> DockPrimaryButtonStyle.PENDING
        }
    }
}

/**
 * V3 完成态专属 86dp 异形成功徽章：
 * 遵循 `docs/v3-design-philosophy.md`（32%/44%/34%/44% 圆角、容器轻转 -8°、
 * 语义绿 `v3_green`、正立对勾 + 单次弹性入场，关闭系统动画时静止）。
 */
internal class PublishSuccessBadgeView(context: Context) : View(context) {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = context.color(R.color.v3_green)
    }
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.WHITE
        strokeWidth = context.dpF(5f)
    }
    private val rect = RectF()
    private val badgePath = Path()
    private val checkPath = Path()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = context.dp(92)
        setMeasuredDimension(
            resolveSize(size, widthMeasureSpec),
            resolveSize(size, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val side = minOf(width, height).toFloat() * 0.88f
        val cx = width / 2f
        val cy = height / 2f
        rect.set(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f)

        val radii = floatArrayOf(
            side * 0.32f,
            side * 0.32f,
            side * 0.44f,
            side * 0.44f,
            side * 0.34f,
            side * 0.34f,
            side * 0.44f,
            side * 0.44f,
        )
        badgePath.reset()
        badgePath.addRoundRect(rect, radii, Path.Direction.CW)

        canvas.save()
        canvas.rotate(-8f, cx, cy)
        canvas.drawPath(badgePath, fillPaint)
        canvas.restore()

        checkPath.reset()
        checkPath.moveTo(cx - side * 0.21f, cy + side * 0.02f)
        checkPath.lineTo(cx - side * 0.05f, cy + side * 0.17f)
        checkPath.lineTo(cx + side * 0.23f, cy - side * 0.15f)
        canvas.drawPath(checkPath, checkPaint)
    }

    fun playPopIn() {
        if (!motionEnabled()) {
            scaleX = 1f
            scaleY = 1f
            alpha = 1f
            return
        }
        scaleX = 0.62f
        scaleY = 0.62f
        alpha = 0f
        animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(380L)
            .setInterpolator(OvershootInterpolator(1.35f))
            .start()
    }
}
