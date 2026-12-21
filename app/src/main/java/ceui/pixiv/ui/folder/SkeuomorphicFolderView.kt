package ceui.pixiv.ui.folder

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.view.isVisible
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.db.folder.FolderItemPreview
import ceui.pixiv.db.folder.FolderItemType
import ceui.pixiv.db.folder.FolderMaterial
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 原生 Android 拟物化 3D 文件夹组件（致敬 React Bits `Folder`）。
 *
 * 完整层次与交互：
 * 1. **地面接触影**：椭圆形径向柔和投影，随前盖翻折柔和延展；
 * 2. **有机贝塞尔曲线标签背板 + 袋内暗影**：100% 复刻 React Bits 弧形肩部标签，内嵌对比度自适应数字徽标；
 * 3. **最多 5 张真实纸质插片卡（`dispatchDraw`）**：每张卡加载画师作品/画单封面/收藏标签作品真图与标题，
 *    空文件夹则呈现 2 张拟物白纸卡片，按下偷看、点开呈扇形物理弹开且每张卡片均可直接点入；
 * 4. **3D 底部铰链前盖（`dispatchDraw` 后覆盖绘制）**：通过 `android.graphics.Camera` 沿底边轴做透视 3D
 *    翻折（`0° → -15° 偷看 → -64° 展开`），支持 **立体 Solid / 磨砂玻璃 Glass / 哑光 Matte** 三种材质，
 *    叠加随翻折角度实时变化的 `glint` 镜面高光与 `dim` 背光压暗；
 * 5. **零分配绘制循环**：全部 `Paint / Path / Matrix / Camera / RectF` 预分配复用，`Choreographer` 仅在弹簧
 *    运动期运行，静止态 0% CPU/GPU 消耗，离屏即停。
 */
class SkeuomorphicFolderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var onOpenStateChanged: ((Boolean) -> Unit)? = null
    var onPreviewCardClick: ((FolderItemPreview) -> Unit)? = null
    var onFolderLongClick: ((View) -> Unit)? = null

    /** 二次点击已展开文件夹本体时的回调（通常用于直接进入文件夹详情页）。 */
    var onOpenFolderBodyClick: (() -> Unit)? = null

    private val engine = FolderSpringEngine(bounce = 0.26f, maxCards = MAX_SLOTS)
    private var visualState: FolderVisualState = FolderVisualState.REST
    private var isOpenState: Boolean = false

    private var customColorHex: String = ""
    private var material: FolderMaterial = FolderMaterial.SOLID
    private var tabLabelText: String = ""
    private var previewItems: List<FolderItemPreview> = emptyList()
    private var showingBlankSheets: Boolean = true

    private var palette: FolderColorPalette = computePalette()
    private var geometry: FolderGeometry = FolderGeometry.compute(0f, 0f, 224f)

    // 预分配绘图对象（零 draw-loop 分配）
    private val backPath = Path()
    private val frontPath = Path()
    private val frontSheenPath = Path()
    private val backRect = RectF()
    private val frontRect = RectF()
    private val shadowRect = RectF()

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val backFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pocketDepthPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tabTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = context.v3Font(700)
        textAlign = Paint.Align.CENTER
    }
    private val frontFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val frontStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val frontTopHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val frontGlintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val frontDimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glassSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val camera = Camera()
    private val cameraMatrix = Matrix()

    private var shadersDirty = true
    private var lastFrameNanos = 0L
    private var animRunning = false
    private var lastLayoutW = 0
    private var lastLayoutH = 0

    private val slots: List<FolderCardSlotView>

    // 手势状态
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private var downX = 0f
    private var downY = 0f
    private var touchActive = false
    private var longPressTriggered = false
    private val longPressRunnable = Runnable {
        if (touchActive) {
            longPressTriggered = true
            touchActive = false
            engine.setPressed(false, shouldAnimate())
            if (!isOpenState) {
                setVisualStateInternal(FolderVisualState.REST, shouldAnimate())
            }
            WitHaptics.longPress(this)
            onFolderLongClick?.invoke(this)
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!animRunning) return
            val dt = if (lastFrameNanos == 0L) {
                FolderSpringEngine.FIXED_STEP
            } else {
                ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0).toFloat()
            }
            lastFrameNanos = frameTimeNanos
            val keepGoing = engine.step(dt, geometry)
            applyCardTransforms()
            invalidate()
            if (keepGoing) {
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                animRunning = false
                lastFrameNanos = 0L
            }
        }
    }

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
        isClickable = true
        isFocusable = true

        slots = List(MAX_SLOTS) { index ->
            FolderCardSlotView(context).apply {
                isVisible = false
                setOnClickListener {
                    if (isOpenState) {
                        val item = boundPreview
                        if (item != null) {
                            WitHaptics.selection(this)
                            onPreviewCardClick?.invoke(item)
                        } else {
                            setOpen(false, animate = true, fromUser = true)
                        }
                    }
                }
            }.also { addView(it) }
        }
        bindBlankSheets()
    }

    /** 绑定文件夹外观、标签徽标与插片预览数据。 */
    fun bindFolder(
        colorHex: String,
        material: FolderMaterial,
        tabBadgeText: String,
        previews: List<FolderItemPreview>,
        isOpen: Boolean = false,
        animateStateChange: Boolean = false,
    ) {
        val colorChanged = customColorHex != colorHex
        val materialChanged = this.material != material
        val labelChanged = tabLabelText != tabBadgeText
        val prevSlotCount = activeSlotCount()
        customColorHex = colorHex
        this.material = material
        tabLabelText = tabBadgeText

        if (colorChanged || materialChanged) {
            palette = computePalette()
            shadersDirty = true
        }

        val capped = previews.take(MAX_SLOTS)
        previewItems = capped
        showingBlankSheets = capped.isEmpty()

        if (showingBlankSheets) {
            bindBlankSheets()
        } else {
            val count = capped.size
            for (i in 0 until MAX_SLOTS) {
                val slot = slots[i]
                if (i < count) {
                    slot.isVisible = true
                    slot.bindPreview(capped[i], palette)
                } else {
                    slot.isVisible = false
                    slot.clearBinding()
                }
            }
        }

        if (labelChanged && width > 0 && height > 0) {
            recomputeGeometry(width, height)
        }

        val nextVisual = if (isOpen) FolderVisualState.OPEN else FolderVisualState.REST
        val nextSlotCount = activeSlotCount()
        val alreadyTargeting = isOpenState == isOpen && visualState == nextVisual && prevSlotCount == nextSlotCount
        isOpenState = isOpen
        if (!alreadyTargeting || !animateStateChange) {
            setVisualStateInternal(nextVisual, animate = animateStateChange && shouldAnimate())
        } else {
            updateSlotInteractivity()
        }
        applyCardTransforms()
        invalidate()
    }

    fun isOpen(): Boolean = isOpenState

    fun setOpen(open: Boolean, animate: Boolean = true, fromUser: Boolean = false) {
        if (isOpenState == open && visualState == if (open) FolderVisualState.OPEN else FolderVisualState.REST) {
            return
        }
        isOpenState = open
        val next = if (open) FolderVisualState.OPEN else FolderVisualState.REST
        setVisualStateInternal(next, animate = animate && shouldAnimate())
        if (fromUser) {
            if (open) WitHaptics.springLift(this) else WitHaptics.softBump(this, 0.28f)
            onOpenStateChanged?.invoke(open)
        }
    }

    private fun activeSlotCount(): Int =
        if (showingBlankSheets) BLANK_SHEET_COUNT else previewItems.size.coerceAtMost(MAX_SLOTS)

    private fun bindBlankSheets() {
        val isDark = isDarkMode()
        for (i in 0 until MAX_SLOTS) {
            val slot = slots[i]
            if (i < BLANK_SHEET_COUNT) {
                slot.isVisible = true
                slot.bindBlankSheet(isDark, index = i)
            } else {
                slot.isVisible = false
                slot.clearBinding()
            }
        }
    }

    private fun setVisualStateInternal(state: FolderVisualState, animate: Boolean) {
        visualState = state
        engine.setState(state, activeSlotCount(), geometry, animate)
        updateSlotInteractivity()
        if (animate && !engine.isSettled()) {
            startAnimLoop()
        } else {
            applyCardTransforms()
            invalidate()
        }
    }

    private fun updateSlotInteractivity() {
        val clickableCards = isOpenState && !showingBlankSheets
        for (i in 0 until MAX_SLOTS) {
            slots[i].isClickable = clickableCards && slots[i].isVisible
        }
    }

    private fun startAnimLoop() {
        if (animRunning || !isAttachedToWindow) return
        animRunning = true
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopAnimLoop() {
        if (!animRunning) return
        animRunning = false
        lastFrameNanos = 0L
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        palette = computePalette()
        shadersDirty = true
        if (!engine.isSettled()) {
            startAnimLoop()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressRunnable)
        stopAnimLoop()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val defaultW = context.dp(156)
        val measuredW = when (widthMode) {
            MeasureSpec.EXACTLY -> widthSize
            MeasureSpec.AT_MOST -> minOf(defaultW, widthSize)
            else -> defaultW
        }.coerceAtLeast(context.dp(88))

        // 上方预留约 26% 视觉溢出呼吸区（供展开卡片上浮）+ 文件夹本体 + 底部投影区
        val innerW = (measuredW - paddingLeft - paddingRight).coerceAtLeast(1)
        val folderW = innerW * FOLDER_WIDTH_FRACTION
        val folderScale = folderW / FolderGeometry.BASE_WIDTH
        val folderTotalH = FolderGeometry.BASE_TOTAL_HEIGHT * folderScale
        val topBreath = folderTotalH * TOP_BREATH_FRACTION
        val bottomShadowSpace = folderTotalH * BOTTOM_SHADOW_FRACTION
        val desiredH = (topBreath + folderTotalH + bottomShadowSpace + paddingTop + paddingBottom).roundToInt()

        val heightMode = MeasureSpec.getMode(heightMeasureSpec)
        val heightSize = MeasureSpec.getSize(heightMeasureSpec)
        val measuredH = when (heightMode) {
            MeasureSpec.EXACTLY -> heightSize
            MeasureSpec.AT_MOST -> minOf(desiredH, heightSize)
            else -> desiredH
        }
        setMeasuredDimension(measuredW, measuredH)

        recomputeGeometry(measuredW, measuredH)

        val cardWSpec = MeasureSpec.makeMeasureSpec(geometry.docW.roundToInt().coerceAtLeast(1), MeasureSpec.EXACTLY)
        val cardHSpec = MeasureSpec.makeMeasureSpec(geometry.docH.roundToInt().coerceAtLeast(1), MeasureSpec.EXACTLY)
        for (slot in slots) {
            slot.measure(cardWSpec, cardHSpec)
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = right - left
        val h = bottom - top
        recomputeGeometry(w, h)

        val cardLeft = (geometry.centerX - geometry.docW * 0.5f).roundToInt()
        val restBaselineTop = (geometry.bodyTopY + geometry.bodyH * 0.14f).roundToInt()
        val cardW = geometry.docW.roundToInt()
        val cardH = geometry.docH.roundToInt()
        for (slot in slots) {
            slot.layout(cardLeft, restBaselineTop, cardLeft + cardW, restBaselineTop + cardH)
            slot.pivotX = cardW * 0.5f
            slot.pivotY = cardH * 0.72f
        }

        val sizeChanged = w != lastLayoutW || h != lastLayoutH
        lastLayoutW = w
        lastLayoutH = h
        if (sizeChanged) {
            engine.setState(visualState, activeSlotCount(), geometry, animate = false)
            applyCardTransforms()
        }
    }

    private fun recomputeGeometry(viewW: Int, viewH: Int) {
        val availW = (viewW - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        val availH = (viewH - paddingTop - paddingBottom).coerceAtLeast(1).toFloat()

        // 依据宽高较小轴等比适配，保证 224:196 本体绝不变形
        val maxWByWidth = availW * FOLDER_WIDTH_FRACTION
        val heightRatio = (FolderGeometry.BASE_TOTAL_HEIGHT / FolderGeometry.BASE_WIDTH) *
            (1f + TOP_BREATH_FRACTION + BOTTOM_SHADOW_FRACTION)
        val maxWByHeight = availH / heightRatio
        val folderW = minOf(maxWByWidth, maxWByHeight).coerceAtLeast(24f)

        val scale = folderW / FolderGeometry.BASE_WIDTH
        val estimatedTabH = FolderGeometry.BASE_TAB_HEIGHT * scale
        tabTextPaint.textSize = (estimatedTabH * 0.56f)
            .coerceIn(context.dpF(8.5f), context.dpF(13f))
        val textW = if (tabLabelText.isNotEmpty()) tabTextPaint.measureText(tabLabelText) else 0f

        val totalFolderH = FolderGeometry.BASE_TOTAL_HEIGHT * scale
        val folderLeft = paddingLeft + (availW - folderW) * 0.5f
        val folderTop = paddingTop + availH - totalFolderH - totalFolderH * BOTTOM_SHADOW_FRACTION

        geometry = FolderGeometry.compute(
            left = folderLeft,
            top = folderTop,
            width = folderW,
            preferredTabTextWidth = textW,
        )
        rebuildPaths()
        shadersDirty = true
    }

    private fun rebuildPaths() {
        val g = geometry
        val r = g.cornerR
        val tabRight = g.tabX + g.tabW
        val shoulderRight = (tabRight + g.shoulder).coerceAtMost(g.right - r)

        // 1. 有机曲线背板路径（完整复刻 React Bits 弧形肩部标签）
        backPath.reset()
        backPath.moveTo(g.left + r, g.bodyTopY)
        val tabStartShoulder = (g.tabX - g.shoulder * 0.45f).coerceAtLeast(g.left + r)
        if (tabStartShoulder > g.left + r) {
            backPath.lineTo(tabStartShoulder, g.bodyTopY)
        }
        // 左肩三次贝塞尔曲线平滑上扬至标签顶边
        backPath.cubicTo(
            g.tabX,
            g.bodyTopY,
            g.tabX,
            g.top,
            g.tabX + g.shoulder,
            g.top,
        )
        backPath.lineTo((tabRight - g.shoulder * 0.25f).coerceAtLeast(g.tabX + g.shoulder), g.top)
        // 右肩镜像三次贝塞尔曲线平滑落回背板上沿
        backPath.cubicTo(
            tabRight,
            g.top,
            tabRight,
            g.bodyTopY,
            shoulderRight,
            g.bodyTopY,
        )
        backPath.lineTo(g.right - r, g.bodyTopY)
        backPath.quadTo(g.right, g.bodyTopY, g.right, g.bodyTopY + r)
        backPath.lineTo(g.right, g.bottomY - r)
        backPath.quadTo(g.right, g.bottomY, g.right - r, g.bottomY)
        backPath.lineTo(g.left + r, g.bottomY)
        backPath.quadTo(g.left, g.bottomY, g.left, g.bottomY - r)
        backPath.lineTo(g.left, g.bodyTopY + r)
        backPath.quadTo(g.left, g.bodyTopY, g.left + r, g.bodyTopY)
        backPath.close()

        backRect.set(g.left, g.top, g.right, g.bottomY)

        // 2. 前盖路径（与背板同宽，顶部略高微圆角）
        frontRect.set(g.left, g.frontTopY, g.right, g.bottomY)
        val frontR = g.cornerR * 0.92f
        frontPath.reset()
        frontPath.addRoundRect(frontRect, frontR, frontR, Path.Direction.CW)

        // 3. Glass 材质斜向高光带路径
        frontSheenPath.reset()
        frontSheenPath.moveTo(g.left + g.bodyW * 0.08f, g.frontTopY)
        frontSheenPath.lineTo(g.left + g.bodyW * 0.44f, g.frontTopY)
        frontSheenPath.lineTo(g.left + g.bodyW * 0.16f, g.bottomY)
        frontSheenPath.lineTo(g.left - g.bodyW * 0.06f, g.bottomY)
        frontSheenPath.close()
    }

    private fun refreshShadersIfNeeded() {
        if (!shadersDirty) return
        shadersDirty = false
        val g = geometry
        val p = palette

        backFillPaint.shader = LinearGradient(
            g.left,
            g.top,
            g.left,
            g.bottomY,
            p.insideTop,
            p.insideBottom,
            Shader.TileMode.CLAMP,
        )

        pocketDepthPaint.shader = LinearGradient(
            g.left,
            g.frontTopY - g.bodyH * 0.18f,
            g.left,
            g.bottomY,
            Color.TRANSPARENT,
            p.pocketShadowColor,
            Shader.TileMode.CLAMP,
        )

        when (material) {
            FolderMaterial.SOLID -> {
                // 160° 斜向立体质感渐变
                frontFillPaint.shader = LinearGradient(
                    g.left + g.bodyW * 0.18f,
                    g.frontTopY,
                    g.right - g.bodyW * 0.10f,
                    g.bottomY,
                    p.frontTop,
                    p.frontBottom,
                    Shader.TileMode.CLAMP,
                )
                frontStrokePaint.color = p.solidBorderStroke
                frontStrokePaint.strokeWidth = context.dpF(1f)
                frontTopHighlightPaint.color = p.solidTopHighlight
                frontTopHighlightPaint.strokeWidth = context.dpF(1.25f)
            }

            FolderMaterial.GLASS -> {
                frontFillPaint.shader = LinearGradient(
                    g.left,
                    g.frontTopY,
                    g.right,
                    g.bottomY,
                    p.glassFillTop,
                    p.glassFillBottom,
                    Shader.TileMode.CLAMP,
                )
                frontStrokePaint.color = p.glassRimStroke
                frontStrokePaint.strokeWidth = context.dpF(1.25f)
                frontTopHighlightPaint.color = FolderColorPalette.withAlpha(Color.WHITE, 0.72f)
                frontTopHighlightPaint.strokeWidth = context.dpF(1.5f)
                glassSheenPaint.shader = LinearGradient(
                    g.left,
                    g.frontTopY,
                    g.left + g.bodyW * 0.55f,
                    g.bottomY,
                    intArrayOf(
                        FolderColorPalette.withAlpha(Color.WHITE, 0.34f),
                        FolderColorPalette.withAlpha(Color.WHITE, 0.08f),
                        Color.TRANSPARENT,
                    ),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }

            FolderMaterial.MATTE -> {
                frontFillPaint.shader = null
                frontFillPaint.color = p.frontMatte
                frontStrokePaint.color = FolderColorPalette.withAlpha(
                    if (isDarkMode()) Color.WHITE else Color.BLACK,
                    0.08f,
                )
                frontStrokePaint.strokeWidth = context.dpF(0.9f)
                frontTopHighlightPaint.color = FolderColorPalette.withAlpha(Color.WHITE, 0.14f)
                frontTopHighlightPaint.strokeWidth = context.dpF(1f)
            }
        }

        val shadowRadius = (g.bodyW * 0.52f).coerceAtLeast(1f)
        shadowPaint.shader = RadialGradient(
            g.centerX,
            g.bottomY + g.bodyH * 0.03f,
            shadowRadius,
            intArrayOf(p.contactShadowColor, FolderColorPalette.withAlpha(Color.BLACK, 0f)),
            floatArrayOf(0.15f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    private fun applyCardTransforms() {
        val count = activeSlotCount()
        for (i in 0 until count) {
            val slot = slots[i]
            val sp = engine.cards[i]
            slot.translationX = sp.x.value
            slot.translationY = sp.y.value
            slot.rotation = sp.rot.value
            slot.scaleX = sp.scale.value
            slot.scaleY = sp.scale.value
        }
    }

    override fun draw(canvas: Canvas) {
        val pScale = engine.pressScale.value
        if (abs(pScale - 1f) > 0.001f) {
            val save = canvas.save()
            canvas.scale(pScale, pScale, geometry.centerX, geometry.bottomY)
            super.draw(canvas)
            canvas.restoreToCount(save)
        } else {
            super.draw(canvas)
        }
    }

    override fun onDraw(canvas: Canvas) {
        refreshShadersIfNeeded()
        val g = geometry

        // 1. 底部柔和接触影（展开时向两侧微扩散）
        val openFactor = (abs(engine.flapAngle.value) / abs(FolderPoseMath.ANGLE_OPEN)).coerceIn(0f, 1f)
        val shadowSave = canvas.save()
        canvas.scale(1f + 0.08f * openFactor, 0.24f + 0.04f * openFactor, g.centerX, g.bottomY + g.bodyH * 0.03f)
        shadowRect.set(
            g.left - g.bodyW * 0.06f,
            g.bottomY - g.bodyW * 0.50f,
            g.right + g.bodyW * 0.06f,
            g.bottomY + g.bodyW * 0.54f,
        )
        canvas.drawOval(shadowRect, shadowPaint)
        canvas.restoreToCount(shadowSave)

        // 2. 有机贝塞尔背板 + 袋内暗影
        canvas.drawPath(backPath, backFillPaint)
        canvas.drawPath(backPath, pocketDepthPaint)

        // 3. 标签顶耳上的计数徽标（展开越过 -18° 后平滑淡出，不与弹起插片打架）
        if (tabLabelText.isNotEmpty()) {
            val labelFade = (1f - (abs(engine.flapAngle.value) - 14f) / 22f).coerceIn(0f, 1f)
            if (labelFade > 0.02f) {
                tabTextPaint.color = FolderColorPalette.withAlpha(
                    palette.tabInkColor,
                    ((palette.tabInkColor ushr 24) / 255f) * labelFade,
                )
                val tabCenterX = g.tabX + g.tabW * 0.52f
                val fm = tabTextPaint.fontMetrics
                val tabCenterY = g.top + g.tabH * 0.56f - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText(tabLabelText, tabCenterX, tabCenterY, tabTextPaint)
            }
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        // 先绘制口袋中的真实纸质/照片插片卡（Layer 2）
        super.dispatchDraw(canvas)

        // 再绘制 3D 底部铰链前盖（Layer 3），物理遮住插片下半部分并在展开时朝向用户倾倒！
        draw3dFrontFlap(canvas)
    }

    private fun draw3dFrontFlap(canvas: Canvas) {
        refreshShadersIfNeeded()
        val g = geometry
        val angle = engine.flapAngle.value // 0° 闭合，负值向前翻开（如 -64°）

        val save = canvas.save()
        if (abs(angle) > 0.05f) {
            camera.save()
            // Android Camera 默认焦距为 -8 * 72px，按文件夹尺寸缩放以精准匹配 React Bits 5× 透视深度
            val zLoc = -(g.perspectiveDepth / 72f).coerceAtLeast(8f)
            camera.setLocation(0f, 0f, zLoc)
            // 正 rotateX 将绕 X 轴上沿朝观察者倾倒（与 CSS rotateX(-64deg) 视觉方向一致）
            camera.rotateX(-angle)
            camera.getMatrix(cameraMatrix)
            camera.restore()

            cameraMatrix.preTranslate(-g.centerX, -g.bottomY)
            cameraMatrix.postTranslate(g.centerX, g.bottomY)
            canvas.concat(cameraMatrix)
        }

        // 前盖主体填充（Solid 渐变 / Glass 半透 / Matte 哑光）
        canvas.drawPath(frontPath, frontFillPaint)

        // Glass 材质专属斜向镜面光带
        if (material == FolderMaterial.GLASS) {
            val clipSave = canvas.save()
            canvas.clipPath(frontPath)
            canvas.drawPath(frontSheenPath, glassSheenPaint)
            canvas.restoreToCount(clipSave)
        }

        // 实时角度受光（glint 高光 / dim 背光压暗）
        val lighting = FolderPoseMath.computeFlapLighting(angle)
        if (lighting.glintAlpha > 0.004f) {
            frontGlintPaint.color = FolderColorPalette.withAlpha(Color.WHITE, lighting.glintAlpha)
            canvas.drawPath(frontPath, frontGlintPaint)
        }
        if (lighting.dimAlpha > 0.004f) {
            frontDimPaint.color = FolderColorPalette.withAlpha(Color.BLACK, lighting.dimAlpha)
            canvas.drawPath(frontPath, frontDimPaint)
        }

        // 顶部 1.25dp 镜面高光棱线
        val inset = g.cornerR * 0.9f
        val lineY = g.frontTopY + context.dpF(1f)
        canvas.drawLine(g.left + inset, lineY, g.right - inset, lineY, frontTopHighlightPaint)

        // 外轮廓细描边
        canvas.drawPath(frontPath, frontStrokePaint)

        canvas.restoreToCount(save)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                touchActive = true
                longPressTriggered = false
                engine.setPressed(true, shouldAnimate())
                if (!isOpenState) {
                    setVisualStateInternal(FolderVisualState.PEEK, shouldAnimate())
                    WitHaptics.tick(this)
                }
                if (onFolderLongClick != null) {
                    postDelayed(longPressRunnable, longPressTimeout)
                }
                startAnimLoop()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (touchActive && hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > touchSlop) {
                    cancelPendingTouch()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelPendingTouch()
                return true
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                val wasActive = touchActive
                touchActive = false
                engine.setPressed(false, shouldAnimate())
                if (wasActive && !longPressTriggered) {
                    performClick()
                } else if (!isOpenState) {
                    setVisualStateInternal(FolderVisualState.REST, shouldAnimate())
                }
                startAnimLoop()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (!isOpenState) {
            setOpen(true, animate = true, fromUser = true)
        } else if (onOpenFolderBodyClick != null) {
            WitHaptics.selection(this)
            onOpenFolderBodyClick?.invoke()
        } else {
            setOpen(false, animate = true, fromUser = true)
        }
        return true
    }

    private fun cancelPendingTouch() {
        removeCallbacks(longPressRunnable)
        if (!touchActive) return
        touchActive = false
        engine.setPressed(false, shouldAnimate())
        if (!isOpenState) {
            setVisualStateInternal(FolderVisualState.REST, shouldAnimate())
        }
        startAnimLoop()
    }

    private fun computePalette(): FolderColorPalette {
        val v3 = V3Palette.from(context)
        val base = FolderColorPresets.parseHexOrNull(customColorHex) ?: v3.primary
        return FolderColorPalette.derive(base, isDarkMode())
    }

    private fun isDarkMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun shouldAnimate(): Boolean {
        if (!motionEnabled()) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            val scale = runCatching {
                Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            }.getOrDefault(1f)
            if (scale <= 0f) return false
        }
        return true
    }

    companion object {
        const val MAX_SLOTS = 5
        private const val BLANK_SHEET_COUNT = 2
        private const val FOLDER_WIDTH_FRACTION = 0.84f
        private const val TOP_BREATH_FRACTION = 0.28f
        private const val BOTTOM_SHADOW_FRACTION = 0.08f
    }
}

/**
 * 文件夹口袋中的单张拟物纸质/照片插片卡（复用视图，零滚动重分配）。
 *
 * 有内容时显示：白纸边框 + 作品/封面真图（或类型专属渐变占位）+ 底部柔和渐变蒙版 + 类型角标/标题；
 * 空文件夹时显示：纯白/象牙白拟物文档纸张（带 2 条极淡文字排布线，致敬 React Bits 纸片感）。
 */
internal class FolderCardSlotView(context: Context) : FrameLayout(context) {

    var boundPreview: FolderItemPreview? = null
        private set

    private val imageView: ImageView
    private val scrimView: View
    private val blankLinesContainer: LinearLayout
    private val typeBadgeView: TextView
    private val titleView: TextView
    private val fallbackGlyphView: TextView

    private var loadedUrl: String? = null
    private val cardBackgroundDrawable = GradientDrawable().apply {
        cornerRadius = context.dpF(8f)
        setColor(0xFFFAFBFD.toInt())
        setStroke(context.dp(1).coerceAtLeast(1), 0x22000000)
    }

    init {
        val radius = context.dpF(8f)
        val borderPx = context.dp(2).coerceAtLeast(1)
        setPadding(borderPx, borderPx, borderPx, borderPx)
        background = cardBackgroundDrawable
        elevation = context.dpF(3f)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }

        imageView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            val innerR = context.dpF(6.5f)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, innerR)
                }
            }
        }
        addView(imageView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        fallbackGlyphView = TextView(context).apply {
            gravity = Gravity.CENTER
            typeface = context.v3Font(800)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            isVisible = false
        }
        addView(fallbackGlyphView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        scrimView = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, 0xB8090B12.toInt()),
            )
            isVisible = false
        }
        addView(
            scrimView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        typeBadgeView = TextView(context).apply {
            typeface = context.v3Font(700)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8f)
            setTextColor(Color.WHITE)
            setPadding(context.dp(4), context.dp(1), context.dp(4), context.dp(1))
            background = GradientDrawable().apply {
                cornerRadius = context.dpF(99f)
                setColor(0x9912151E.toInt())
            }
            isVisible = false
        }
        addView(
            typeBadgeView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                setMargins(context.dp(4), context.dp(4), 0, 0)
            },
        )

        titleView = TextView(context).apply {
            typeface = context.v3Font(600)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(context.dp(4), 0, context.dp(4), context.dp(3))
            isVisible = false
        }
        addView(
            titleView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
        )

        // 空文件夹拟物文档纸张的极淡排布线条
        blankLinesContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(7), context.dp(9), context.dp(7), context.dp(7))
            isVisible = false
            val lineColor = 0x1A64748B
            val widths = floatArrayOf(0.58f, 0.85f, 0.70f)
            widths.forEachIndexed { idx, wFrac ->
                addView(
                    View(context).apply {
                        background = GradientDrawable().apply {
                            cornerRadius = context.dpF(2f)
                            setColor(lineColor)
                        }
                    },
                    LinearLayout.LayoutParams(
                        (context.dp(46) * wFrac).roundToInt(),
                        context.dp(3).coerceAtLeast(2),
                    ).apply {
                        if (idx > 0) topMargin = context.dp(5)
                    },
                )
            }
        }
        addView(blankLinesContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun bindBlankSheet(isDark: Boolean, index: Int) {
        boundPreview = null
        clearGlide()
        imageView.isVisible = false
        scrimView.isVisible = false
        typeBadgeView.isVisible = false
        titleView.isVisible = false
        fallbackGlyphView.isVisible = false
        blankLinesContainer.isVisible = true

        val paperColor = when {
            isDark && index == 0 -> 0xFFEDEFF7.toInt()
            isDark -> 0xFFE2E6F2.toInt()
            index == 0 -> 0xFFFFFFFF.toInt()
            else -> 0xFFF4F6FB.toInt()
        }
        cardBackgroundDrawable.setColor(paperColor)
        cardBackgroundDrawable.setStroke(context.dp(1).coerceAtLeast(1), if (isDark) 0x33FFFFFF else 0x1F000000)
    }

    fun bindPreview(item: FolderItemPreview, palette: FolderColorPalette) {
        boundPreview = item
        blankLinesContainer.isVisible = false
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        cardBackgroundDrawable.setColor(if (isDark) 0xFF1F2330.toInt() else 0xFFFAFBFD.toInt())
        cardBackgroundDrawable.setStroke(context.dp(1).coerceAtLeast(1), if (isDark) 0x38FFFFFF else 0x22000000)

        val url = item.displayImageUrl
        if (url.isNotBlank()) {
            imageView.isVisible = true
            fallbackGlyphView.isVisible = false
            scrimView.isVisible = true
            if (loadedUrl != url) {
                loadedUrl = url
                runCatching {
                    Glide.with(this)
                        .load(GlideUtil.getUrl(url))
                        .transition(DrawableTransitionOptions.withCrossFade(140))
                        .centerCrop()
                        .into(imageView)
                }
            }
        } else {
            clearGlide()
            imageView.isVisible = false
            scrimView.isVisible = true
            fallbackGlyphView.isVisible = true
            val tintBg = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(palette.frontTop, palette.insideBottom),
            ).apply {
                cornerRadius = context.dpF(6.5f)
            }
            fallbackGlyphView.background = tintBg
            fallbackGlyphView.setTextColor(palette.tabInkColor)
            fallbackGlyphView.text = when (item.itemType) {
                FolderItemType.BOOKMARK_TAG -> "#"
                FolderItemType.ARTLIST -> "✦"
                FolderItemType.ARTIST -> item.title.trim().take(1).ifBlank { "@" }
            }
        }

        typeBadgeView.isVisible = item.itemType != FolderItemType.ARTIST
        typeBadgeView.text = when (item.itemType) {
            FolderItemType.ARTIST -> ""
            FolderItemType.ARTLIST -> "LIST"
            FolderItemType.BOOKMARK_TAG -> "#TAG"
        }

        val label = item.title.ifBlank { item.targetId }
        titleView.isVisible = label.isNotBlank()
        titleView.text = if (item.itemType == FolderItemType.BOOKMARK_TAG && !label.startsWith("#")) {
            "#$label"
        } else {
            label
        }
    }

    fun clearBinding() {
        boundPreview = null
        clearGlide()
    }

    private fun clearGlide() {
        if (loadedUrl != null) {
            loadedUrl = null
            runCatching { Glide.with(this).clear(imageView) }
            imageView.setImageDrawable(null)
        }
    }
}
