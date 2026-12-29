package ceui.pixiv.ui.constellation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withSave
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.RequestManager
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import java.util.LinkedHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Full-bleed interactive spring-gravity Tag Constellation canvas.
 *
 * Performance architecture:
 * - Zero per-frame heap allocations in `onDraw`: unit-radius [RadialGradient] shaders are cached
 *   once per visual asset / semantic role and positioned via [Matrix.setLocalMatrix]; typefaces,
 *   labels, and paint objects are pre-cached.
 * - Strict Glide [CustomTarget] lifecycle: every completed target stays tracked until LRU eviction
 *   or detach, and `onLoadCleared` immediately removes the cached bitmap so recycled pool bitmaps
 *   are never drawn.
 * - Adaptive frame cadence: full 120Hz during touch/drag/pinch/warp/shockwaves, gracefully dropping
 *   to ~30fps during calm ambient orbit to save GPU and `WitLiquidGlassLayout` backdrop blur power.
 */
class ConstellationCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        fun onSelectNode(node: ConstellationNode?)
        fun onWarpToNode(node: ConstellationNode)
        fun onCoreStarTapped(core: ConstellationNode)
        fun onFuseNodes(starA: ConstellationNode, starB: ConstellationNode)
        fun onFusionPreviewChanged(starA: ConstellationNode?, starB: ConstellationNode?, locked: Boolean)
    }

    var listener: Listener? = null

    private val physics = ConstellationPhysicsEngine()
    private val backdrop = ConstellationBackdropRenderer()
    private val density = resources.displayMetrics.density
    private val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private var glide: RequestManager? = null
    private var currentGraph: ConstellationGraph? = null
    private var focusedTag: String? = null
    private var fogHighlightActive: Boolean = false

    // Smoothly interpolated theme colors for the cosmic backdrop
    private var primaryAccent: Int = V3Palette.from(context).primary
    private var targetPrimaryAccent: Int = primaryAccent
    private var secondaryAccent: Int = 0xFFA855F7.toInt()
    private var targetSecondaryAccent: Int = 0xFFA855F7.toInt()
    private var smoothedFusionIntensity: Float = 0f
    private var warpSurgeIntensity: Float = 0f

    // Pre-allocated Genshin-style shooting star meteor pool (zero allocations in onDraw!)
    private class WishMeteor(
        var x: Float = 0f,
        var y: Float = 0f,
        var vx: Float = 0f,
        var vy: Float = 0f,
        var age: Float = 0f,
        var life: Float = 0f,
        var tailLen: Float = 120f,
        var isGoldFiveStar: Boolean = false,
        var cooldown: Float = 1.5f,
    )

    private val wishMeteors = Array(5) { idx ->
        WishMeteor(
            isGoldFiveStar = idx % 2 == 0,
            cooldown = 0.45f + idx * 1.15f,
        )
    }
    private var meteorSeed = 1

    // Pre-allocated floating luminous bokeh orbs & golden-cyan diamond stardust motes
    private data class AmbientMote(
        val nx: Float,
        val ny: Float,
        val driftX: Float,
        val driftY: Float,
        val depth: Float,
        val radiusPx: Float,
        val phase: Float,
        val isDiamond: Boolean,
        val color: Int,
    )

    private val ambientMotes: List<AmbientMote> = List(42) { i ->
        val h1 = fract(sin((i + 11) * 149.7f) * 43758.5453f)
        val h2 = fract(sin((i + 11) * 293.3f) * 19421.7123f)
        val h3 = fract(sin((i + 11) * 431.9f) * 12839.4123f)
        val isDiamond = i % 3 == 0
        val color = when (i % 5) {
            0 -> 0xFFFEF08A.toInt() // 5-star Genshin wish gold
            1 -> 0xFF7DD3FC.toInt() // celestial cyan
            2 -> 0xFFE9D5FF.toInt() // astral lavender
            3 -> 0xFFFBCFE8.toInt() // sakura rose-gold
            else -> 0xFFE0F2FE.toInt()
        }
        AmbientMote(
            nx = h1,
            ny = h2,
            driftX = (h3 - 0.5f) * 14f * density,
            driftY = -(8f + h1 * 18f) * density,
            depth = 0.18f + h2 * 0.48f,
            radiusPx = (if (isDiamond) (2.2f + h3 * 2.8f) else (4.2f + h3 * 8.5f)) * density,
            phase = h3 * 6.28318f,
            isDiamond = isDiamond,
            color = color,
        )
    }

    // Pre-allocated Wuthering Waves interactive fingertip touch ripples & micro spark pool
    private class TouchRipple(
        var x: Float = 0f,
        var y: Float = 0f,
        var age: Float = 1f,
        var maxLife: Float = 0.65f,
        var color: Int = 0xFF7DD3FC.toInt(),
    )

    private class FxSpark(
        var x: Float = 0f,
        var y: Float = 0f,
        var vx: Float = 0f,
        var vy: Float = 0f,
        var age: Float = 1f,
        var maxLife: Float = 0.55f,
        var sizePx: Float = 3f,
        var color: Int = 0xFFFEF08A.toInt(),
    )

    private val touchRipples = Array(6) { TouchRipple() }
    private var nextRippleIdx = 0
    private val fxSparks = Array(48) { FxSpark() }
    private var nextFxSparkIdx = 0
    private var dragSparkAccum = 0f
    private var hasActiveFxSparks = false
    private var lastVsyncUptimeMs = 0L
    private var smoothedVsyncMs = 16.6f
    private var idleFrameSkipToggle = false

    private val bokehGoldHalo = createUnitHalo(0xFFFDE68A.toInt())
    private val bokehCyanHalo = createUnitHalo(0xFF7DD3FC.toInt())
    private val bokehRoseHalo = createUnitHalo(0xFFF472B6.toInt())
    private val touchRipplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val astrolabeArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val coreCoronaPath = Path().apply {
        val rays = 8
        val halfSpan = (PI.toFloat() / rays) * 0.28f
        for (k in 0 until rays) {
            val a = k * (2f * PI.toFloat() / rays)
            val len = if (k % 2 == 0) UNIT_SHADER_R else UNIT_SHADER_R * 0.74f
            moveTo(0f, 0f)
            lineTo(cos(a - halfSpan) * len, sin(a - halfSpan) * len)
            lineTo(cos(a + halfSpan) * len, sin(a + halfSpan) * len)
            close()
        }
    }
    private val unitStarPath = Path().apply {
        val r = UNIT_STAR_R
        val inner = r * 0.30f
        moveTo(0f, -r)
        lineTo(inner, -inner)
        lineTo(r, 0f)
        lineTo(inner, inner)
        lineTo(0f, r)
        lineTo(-inner, inner)
        lineTo(-r, 0f)
        lineTo(-inner, -inner)
        close()
    }
    private val coreCoronaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = RadialGradient(
            0f,
            0f,
            UNIT_SHADER_R,
            intArrayOf(0x66FEF08A, 0x267DD3FC, Color.TRANSPARENT),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    // Pre-allocated 16-point ring buffer for dragged star 5-star comet ribbon trail
    private val dragTrailX = FloatArray(DRAG_TRAIL_CAP)
    private val dragTrailY = FloatArray(DRAG_TRAIL_CAP)
    private var dragTrailCount = 0
    private var dragTrailHead = 0
    private var dragTrailSampleAccum = 0f

    // Immutable canonical-radius shaders (NEVER call setLocalMatrix per frame — use Canvas transform!)
    private val flarePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = LinearGradient(
            -UNIT_SHADER_R,
            0f,
            UNIT_SHADER_R,
            0f,
            intArrayOf(
                Color.TRANSPARENT,
                0x447DD3FC,
                0xEEFFFFFF.toInt(),
                0x44FDE68A,
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.28f, 0.5f, 0.72f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    private val meteorGoldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = LinearGradient(
            0f,
            0f,
            UNIT_SHADER_R,
            0f,
            intArrayOf(Color.TRANSPARENT, 0x99F59E0B.toInt(), 0xFFFFFBEB.toInt()),
            floatArrayOf(0f, 0.65f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    private val meteorCyanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = LinearGradient(
            0f,
            0f,
            UNIT_SHADER_R,
            0f,
            intArrayOf(Color.TRANSPARENT, 0x88818CF8.toInt(), 0xFFE0F2FE.toInt()),
            floatArrayOf(0f, 0.62f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val warpStreakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    // Cached visual assets + Glide targets with safe LRU eviction & bitmap lifecycle management
    private data class NodeVisualAsset(
        val bitmap: Bitmap,
        val bitmapShader: BitmapShader,
        val haloGradient: RadialGradient,
        @get:ColorInt val accentColor: Int,
    )

    private data class CachedNodeLabel(
        val title: String,
        val coreSubtitle: String?,
    )

    private val assetByUrl = LinkedHashMap<String, NodeVisualAsset>(48, 0.75f, true)
    private val trackedTargets = HashMap<String, CustomTarget<Bitmap>>(48)
    private val labelByTagKey = HashMap<String, CachedNodeLabel>(24)
    private val bitmapInitMatrix = Matrix()

    // Cached Typefaces (never re-queried per frame!)
    private val fontMedium: Typeface = context.v3Font(500)
    private val fontSemiBold: Typeface = context.v3Font(600)
    private val fontBold: Typeface = context.v3Font(700)

    // Immutable canonical-radius (0, 0, UNIT_SHADER_R) RadialGradients — NEVER call setLocalMatrix per frame!
    private val defaultPrimaryHalo = createUnitHalo(primaryAccent)
    private val soulGoldHalo = createUnitHalo(0xFFFBBF24.toInt())
    private val fogVioletHalo = createUnitHalo(0xFFA78BFA.toInt())
    private val fusionGoldHalo = createUnitHalo(0xFFFDE047.toInt())
    private val fusionVortexGradient = RadialGradient(
        0f,
        0f,
        UNIT_SHADER_R,
        intArrayOf(0xB9FEF08A.toInt(), 0x5F38BDF8, Color.TRANSPARENT),
        floatArrayOf(0f, 0.45f, 1f),
        Shader.TileMode.CLAMP,
    )
    private val fallbackJewelGradient = RadialGradient(
        -0.28f * UNIT_SHADER_R,
        -0.28f * UNIT_SHADER_R,
        1.35f * UNIT_SHADER_R,
        intArrayOf(0xFF93C5FD.toInt(), 0xFF1E294A.toInt()),
        null,
        Shader.TileMode.CLAMP,
    )
    private val fogVeilNormalGradient = RadialGradient(
        0f,
        0f,
        UNIT_SHADER_R,
        intArrayOf(0xA5131932.toInt(), 0xDA12162E.toInt()),
        null,
        Shader.TileMode.CLAMP,
    )
    private val fogVeilHighlightGradient = RadialGradient(
        0f,
        0f,
        UNIT_SHADER_R,
        intArrayOf(0xA52B1F46.toInt(), 0xDA12162E.toInt()),
        null,
        Shader.TileMode.CLAMP,
    )

    // Deterministic 3-layer parallax background micro-stars
    private data class BgStar(
        val nx: Float,
        val ny: Float,
        val depth: Float,
        val radiusPx: Float,
        val phase: Float,
        val tint: Int,
    )

    private val bgStars: List<BgStar> = List(96) { i ->
        val h1 = fract(sin((i + 1) * 127.1f) * 43758.5453f)
        val h2 = fract(sin((i + 1) * 269.5f) * 18432.1931f)
        val h3 = fract(sin((i + 1) * 419.2f) * 9213.7123f)
        val depth = when (i % 3) {
            0 -> 0.14f
            1 -> 0.34f
            else -> 0.58f
        }
        val tint = when (i % 5) {
            0 -> 0xFFBAE6FD.toInt()
            1 -> 0xFFE9D5FF.toInt()
            2 -> 0xFFFDE68A.toInt()
            else -> Color.WHITE
        }
        BgStar(
            nx = h1 * 2f - 1f,
            ny = h2 * 2f - 1f,
            depth = depth,
            radiusPx = (0.85f + h3 * 1.45f) * density,
            phase = h3 * 6.28318f,
            tint = tint,
        )
    }

    // Reusable pre-allocated Paints & Paths
    private val bgStarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val radarRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(0.85f)
        color = 0x1A94A3B8
    }
    private val radarDashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(0.85f)
        color = 0x2294A3B8
        pathEffect = DashPathEffect(floatArrayOf(context.dpF(4f), context.dpF(8f)), 0f)
    }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fogEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(context.dpF(5f), context.dpF(6f)), 0f)
    }
    private val photonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val orbFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val orbImgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val orbRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val orbFogRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(context.dpF(4.5f), context.dpF(4.5f)), 0f)
    }
    private val specularPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val badgeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(0.8f)
    }
    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = fontSemiBold
    }
    private val subLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB8E2E8F0.toInt()
        textAlign = Paint.Align.CENTER
        typeface = fontMedium
    }
    private val sigilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val plasmaOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val plasmaCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val shockwavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val workPath = Path()
    private val plasmaPath = Path()
    private val workRect = RectF()
    private val arcRect = RectF()

    // Touch & gesture state
    private var lastFrameUptimeMs = 0L
    private var isLoopRunning = false
    private var velocityTracker: VelocityTracker? = null
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downScreenX = 0f
    private var downScreenY = 0f
    private var lastScreenX = 0f
    private var lastScreenY = 0f
    private var downNodeTag: String? = null
    private var gestureMode = GestureMode.NONE
    private var lastTapUptimeMs = 0L
    private var lastTapTag: String? = null
    private var lastReportedFusionKey: String? = null
    private var lastFusionHapticLocked = false
    private var lastFusionHapticBucket = -1

    private enum class GestureMode {
        NONE,
        POTENTIAL_STAR,
        DRAGGING_STAR,
        PANNING,
        PINCHING,
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (gestureMode == GestureMode.DRAGGING_STAR) {
                    physics.endDrag()
                    clearFusionPreview()
                }
                gestureMode = GestureMode.PINCHING
                wakeHighFrequencyLoop()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                if (factor.isFinite() && factor > 0.2f && factor < 5f) {
                    physics.zoomAroundScreenPoint(
                        scaleFactor = factor,
                        focalScreenX = detector.focusX / density,
                        focalScreenY = detector.focusY / density,
                        viewCenterX = (width * 0.5f) / density,
                        viewCenterY = (height * 0.48f) / density,
                    )
                }
                return true
            }
        },
    )

    private val frameTick = object : Runnable {
        override fun run() {
            if (!isLoopRunning) return
            val now = SystemClock.uptimeMillis()
            if (lastVsyncUptimeMs > 0L) {
                val rawVsync = (now - lastVsyncUptimeMs).toFloat().coerceIn(4f, 34f)
                smoothedVsyncMs += (rawVsync - smoothedVsyncMs) * 0.25f
            }
            lastVsyncUptimeMs = now

            // Strictly VSync-aligned pacing: full native 120Hz when interactive; exact 2:1 VSync 60.0Hz
            // on 90/120Hz panels when calmly orbiting (zero Handler.postDelayed beat-frequency judder!).
            val highHz = isHighFrequencyNeeded()
            val isHighRefreshPanel = smoothedVsyncMs < 11.5f
            val shouldDrawThisVsync = if (highHz || !isHighRefreshPanel) {
                idleFrameSkipToggle = false
                true
            } else {
                idleFrameSkipToggle = !idleFrameSkipToggle
                idleFrameSkipToggle
            }

            if (shouldDrawThisVsync) {
                val dt = if (lastFrameUptimeMs == 0L) 1f / 60f else (now - lastFrameUptimeMs) / 1000f
                lastFrameUptimeMs = now
                stepFrame(dt)
                invalidate()
            }
            postOnAnimation(this)
        }
    }

    init {
        isClickable = true
        isFocusable = true
    }

    fun attachGlide(requestManager: RequestManager) {
        glide = requestManager
        currentGraph?.let(::prefetchNodeBitmaps)
    }

    fun bindGraph(graph: ConstellationGraph, animateWarp: Boolean) {
        val prevCore = currentGraph?.core?.tag
        val isNewCore = prevCore == null || !prevCore.equals(graph.core.tag, ignoreCase = true)
        currentGraph = graph
        rebuildLabelCache(graph)
        if (isNewCore) {
            physics.loadGraph(graph, animateWarp = animateWarp)
            if (animateWarp) {
                warpSurgeIntensity = 0.72f
            }
            dragTrailCount = 0
            val hue = ((graph.core.tag.hashCode() and 0x7FFFFFFF) % 360).toFloat()
            targetSecondaryAccent = ColorUtils.HSLToColor(floatArrayOf(hue, 0.78f, 0.56f))
            graph.core.primaryPreviewUrl?.let { url ->
                assetByUrl[url]?.accentColor?.let { targetPrimaryAccent = it }
            }
        } else {
            for (sat in graph.satellites) {
                if (sat.isExplored) {
                    val body = physics.findBody(sat.tag)
                    if (body != null && !body.isExplored) {
                        physics.markExplored(sat.tag, accentColorForTag(sat.tag))
                    }
                }
            }
        }
        prefetchNodeBitmaps(graph)
        wakeHighFrequencyLoop()
    }

    fun setFocusedTag(tag: String?, focusCamera: Boolean = false) {
        if (focusedTag == tag && !focusCamera) return
        focusedTag = tag
        if (focusCamera) {
            physics.focusCameraOn(tag, zoom = if (tag != null) 1.04f else 0.94f)
            wakeHighFrequencyLoop()
        } else {
            invalidate()
        }
    }

    fun setFogHighlightActive(active: Boolean) {
        if (fogHighlightActive == active) return
        fogHighlightActive = active
        if (active) {
            physics.triggerSonarPing(0xFFFBBF24.toInt())
            wakeHighFrequencyLoop()
        } else {
            invalidate()
        }
    }

    fun triggerFogRevealVfx(tag: String, focusCamera: Boolean = false) {
        physics.markExplored(tag, accentColorForTag(tag))
        if (focusCamera) {
            // Gently lean the camera toward the unveiling fog star during the warp reveal beat
            physics.focusCameraOn(tag, zoom = 0.86f)
        }
        wakeHighFrequencyLoop()
    }

    private fun accentColorForTag(tag: String): Int =
        currentGraph?.findNode(tag)?.primaryPreviewUrl?.let { assetByUrl[it]?.accentColor }
            ?: 0xFF38BDF8.toInt()

    fun triggerFusionVfx(tagA: String, tagB: String) {
        val cA = currentGraph?.findNode(tagA)?.primaryPreviewUrl?.let { assetByUrl[it]?.accentColor }
            ?: primaryAccent
        val cB = currentGraph?.findNode(tagB)?.primaryPreviewUrl?.let { assetByUrl[it]?.accentColor }
            ?: 0xFFF59E0B.toInt()
        physics.triggerFusionBurst(tagA, tagB, cA, cB)
        wakeHighFrequencyLoop()
    }

    fun recenterCamera() {
        physics.resetCamera()
        wakeHighFrequencyLoop()
    }

    fun startSimulation() {
        if (isLoopRunning) return
        isLoopRunning = true
        lastFrameUptimeMs = SystemClock.uptimeMillis()
        lastVsyncUptimeMs = 0L
        idleFrameSkipToggle = false
        postOnAnimation(frameTick)
    }

    fun stopSimulation() {
        isLoopRunning = false
        removeCallbacks(frameTick)
    }

    private fun wakeHighFrequencyLoop() {
        idleFrameSkipToggle = false
        invalidate()
        if (!isLoopRunning) return
        removeCallbacks(frameTick)
        postOnAnimation(frameTick)
    }

    private fun isHighFrequencyNeeded(): Boolean {
        if (gestureMode != GestureMode.NONE ||
            smoothedFusionIntensity > 0.01f ||
            warpSurgeIntensity > 0.01f ||
            dragTrailCount > 0 ||
            hasActiveFxSparks ||
            physics.hasHighFrequencyActivity()
        ) {
            return true
        }
        for (i in touchRipples.indices) {
            if (touchRipples[i].age < touchRipples[i].maxLife) return true
        }
        return false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startSimulation()
    }

    override fun onDetachedFromWindow() {
        stopSimulation()
        velocityTracker?.recycle()
        velocityTracker = null
        clearGlideTargets()
        backdrop.release()
        super.onDetachedFromWindow()
    }

    private fun stepFrame(dtSec: Float) {
        physics.step(dtSec)
        primaryAccent = blendColor(primaryAccent, targetPrimaryAccent, min(1f, dtSec * 3.2f))
        secondaryAccent = blendColor(secondaryAccent, targetSecondaryAccent, min(1f, dtSec * 2.8f))

        val candidate = physics.fusionCandidate
        val targetFusion = candidate?.charge ?: 0f
        smoothedFusionIntensity += (targetFusion - smoothedFusionIntensity) * min(1f, dtSec * 12f)
        if (warpSurgeIntensity > 0f) {
            warpSurgeIntensity = max(0f, warpSurgeIntensity - dtSec * 1.25f)
        }
        stepWishMeteors(dtSec)
        updateDragTrail(dtSec)
        stepTouchRipplesAndSparks(dtSec)

        if (candidate != null) {
            val key = "${candidate.draggedTag}|${candidate.targetTag}|${candidate.isLocked}"
            if (key != lastReportedFusionKey) {
                lastReportedFusionKey = key
                val g = currentGraph
                val nA = g?.findNode(candidate.draggedTag)
                val nB = g?.findNode(candidate.targetTag)
                listener?.onFusionPreviewChanged(nA, nB, candidate.isLocked)
            }
            val bucket = (candidate.charge * 4f).toInt().coerceIn(0, 4)
            if (candidate.isLocked && !lastFusionHapticLocked) {
                lastFusionHapticLocked = true
                WitHaptics.selection(this)
            } else if (!candidate.isLocked) {
                lastFusionHapticLocked = false
                if (bucket > lastFusionHapticBucket && bucket >= 1) {
                    WitHaptics.tick(this)
                }
            }
            lastFusionHapticBucket = bucket
        } else if (lastReportedFusionKey != null) {
            clearFusionPreview()
        }
    }

    private fun clearFusionPreview() {
        lastReportedFusionKey = null
        lastFusionHapticLocked = false
        lastFusionHapticBucket = -1
        listener?.onFusionPreviewChanged(null, null, false)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (velocityTracker == null) velocityTracker = VelocityTracker.obtain()
        velocityTracker?.addMovement(event)

        val centerX = width * 0.5f
        val centerY = height * 0.48f

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                wakeHighFrequencyLoop()
                activePointerId = event.getPointerId(0)
                downScreenX = event.x
                downScreenY = event.y
                lastScreenX = event.x
                lastScreenY = event.y

                val worldX = screenToWorldX(event.x, centerX)
                val worldY = screenToWorldY(event.y, centerY)
                val hit = physics.hitTest(worldX, worldY, hitSlopWorld = 18f)
                spawnTouchRipple(event.x, event.y, if (hit != null) 0xFFFEF08A.toInt() else 0xFF7DD3FC.toInt())
                downNodeTag = hit?.tag
                gestureMode = if (hit != null) GestureMode.POTENTIAL_STAR else GestureMode.PANNING
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (gestureMode == GestureMode.DRAGGING_STAR) {
                    physics.endDrag()
                    clearFusionPreview()
                }
                gestureMode = GestureMode.PINCHING
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (scaleDetector.isInProgress || gestureMode == GestureMode.PINCHING) return true
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return true
                val x = event.getX(idx)
                val y = event.getY(idx)
                val dx = x - lastScreenX
                val dy = y - lastScreenY
                val totalMove = hypot(x - downScreenX, y - downScreenY)

                if (gestureMode == GestureMode.POTENTIAL_STAR && totalMove > touchSlopPx) {
                    val tag = downNodeTag
                    val worldX = screenToWorldX(x, centerX)
                    val worldY = screenToWorldY(y, centerY)
                    if (tag != null && physics.beginDrag(tag, worldX, worldY)) {
                        gestureMode = GestureMode.DRAGGING_STAR
                        WitHaptics.selection(this)
                    } else {
                        gestureMode = GestureMode.PANNING
                    }
                }

                when (gestureMode) {
                    GestureMode.DRAGGING_STAR -> {
                        val worldX = screenToWorldX(x, centerX)
                        val worldY = screenToWorldY(y, centerY)
                        physics.updateDrag(worldX, worldY)
                    }
                    GestureMode.PANNING -> {
                        physics.panByScreenDelta(dx / density, dy / density)
                    }
                    else -> Unit
                }

                lastScreenX = x
                lastScreenY = y
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val upIndex = event.actionIndex
                val upId = event.getPointerId(upIndex)
                if (upId == activePointerId) {
                    val newIndex = if (upIndex == 0) 1 else 0
                    if (newIndex < event.pointerCount) {
                        activePointerId = event.getPointerId(newIndex)
                        lastScreenX = event.getX(newIndex)
                        lastScreenY = event.getY(newIndex)
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                when (gestureMode) {
                    GestureMode.DRAGGING_STAR -> {
                        val locked = physics.endDrag()
                        clearFusionPreview()
                        if (locked != null) {
                            val g = currentGraph
                            val nA = g?.findNode(locked.draggedTag)
                            val nB = g?.findNode(locked.targetTag)
                            if (nA != null && nB != null) {
                                triggerFusionVfx(nA.tag, nB.tag)
                                WitHaptics.confirm(this)
                                listener?.onFuseNodes(nA, nB)
                            }
                        } else {
                            WitHaptics.tick(this)
                        }
                    }

                    GestureMode.POTENTIAL_STAR -> {
                        val tag = downNodeTag
                        val node = tag?.let { currentGraph?.findNode(it) }
                        if (node != null) {
                            handleStarTap(node)
                        }
                    }

                    GestureMode.PANNING -> {
                        val totalMove = hypot(event.x - downScreenX, event.y - downScreenY)
                        if (totalMove <= touchSlopPx) {
                            handleEmptySpaceTap()
                        } else {
                            velocityTracker?.computeCurrentVelocity(1000)
                            val vx = (velocityTracker?.xVelocity ?: 0f) / density
                            val vy = (velocityTracker?.yVelocity ?: 0f) / density
                            physics.flingCamera(vx, vy)
                        }
                    }

                    else -> Unit
                }
                resetTouchTracking()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (gestureMode == GestureMode.DRAGGING_STAR) {
                    physics.endDrag()
                    clearFusionPreview()
                }
                resetTouchTracking()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleStarTap(node: ConstellationNode) {
        val now = SystemClock.uptimeMillis()
        val isDoubleTap = lastTapTag != null &&
            lastTapTag.equals(node.tag, ignoreCase = true) &&
            (now - lastTapUptimeMs) < 340L
        lastTapUptimeMs = now
        lastTapTag = node.tag

        if (node.isCore) {
            WitHaptics.selection(this)
            listener?.onCoreStarTapped(node)
            return
        }

        val alreadyFocused = focusedTag != null && focusedTag.equals(node.tag, ignoreCase = true)
        if (isDoubleTap || alreadyFocused) {
            WitHaptics.confirm(this)
            listener?.onWarpToNode(node)
        } else {
            WitHaptics.selection(this)
            setFocusedTag(node.tag, focusCamera = true)
            listener?.onSelectNode(node)
        }
    }

    private fun handleEmptySpaceTap() {
        val now = SystemClock.uptimeMillis()
        val isDoubleTap = lastTapTag == null && (now - lastTapUptimeMs) < 320L
        lastTapUptimeMs = now
        lastTapTag = null
        if (isDoubleTap) {
            WitHaptics.selection(this)
            recenterCamera()
        } else if (focusedTag != null) {
            WitHaptics.tick(this)
            setFocusedTag(null, focusCamera = false)
            listener?.onSelectNode(null)
        }
    }

    private fun resetTouchTracking() {
        activePointerId = MotionEvent.INVALID_POINTER_ID
        downNodeTag = null
        gestureMode = GestureMode.NONE
        velocityTracker?.recycle()
        velocityTracker = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val cx = w * 0.5f
        val cy = h * 0.48f
        val zoom = physics.cameraZoom
        val t = physics.elapsedTimeSec

        // 0. Throttled AGSL Volumetric Milky Way + WuWa Resonance Ripple Backdrop
        backdrop.draw(
            canvas = canvas,
            width = w,
            height = h,
            timeSec = t,
            cameraX = physics.cameraX,
            cameraY = physics.cameraY,
            zoom = zoom,
            primaryAccent = primaryAccent,
            secondaryAccent = secondaryAccent,
            fusionIntensity = smoothedFusionIntensity,
            warpIntensity = warpSurgeIntensity,
        )

        // 1. 3-Layer Parallax Starfield + Floating Bokeh Stardust + Genshin Wish Meteors
        drawParallaxStars(canvas, w.toFloat(), h.toFloat(), t)
        drawAmbientBokehAndDust(canvas, w.toFloat(), h.toFloat(), t)
        drawWishMeteors(canvas)

        // 2. Polar Observatory Coordinate Rings around Core Star
        drawPolarGrid(canvas, cx, cy, zoom, t)

        // 2b. Hyperspace Warp Speed-Lines during star-jump transitions
        if (warpSurgeIntensity > 0.01f) {
            drawWarpStreaks(canvas, cx, cy, t)
        }

        // 3. Shockwaves
        drawShockwaves(canvas, cx, cy, zoom)

        val graph = currentGraph ?: return

        // 4. Gravity Filaments (zero per-frame Shader allocation)
        drawEdges(canvas, graph, cx, cy, zoom, t)

        // 4b. Dragged Star 5-Star Meteor Ribbon Trail
        if (dragTrailCount >= 2) {
            drawDragTrail(canvas, cx, cy, zoom)
        }

        // 5. Magnetic Fusion Plasma Tether & Capture Vortex
        physics.fusionCandidate?.let { candidate ->
            drawFusionPlasma(canvas, candidate, cx, cy, zoom, t)
        }

        // 6. Star Nodes (satellites -> core -> dragged star on top)
        val draggedTag = physics.draggedTag
        val bodies = physics.bodies
        var coreBody: ConstellationPhysicsEngine.Body? = null
        var draggedBody: ConstellationPhysicsEngine.Body? = null

        for (i in bodies.indices) {
            val b = bodies[i]
            when {
                draggedTag != null && b.tag.equals(draggedTag, ignoreCase = true) -> draggedBody = b
                b.isCore -> coreBody = b
                else -> {
                    val node = graph.findNode(b.tag) ?: continue
                    drawStarNode(canvas, b, node, cx, cy, zoom, t)
                }
            }
        }
        coreBody?.let { cb ->
            drawStarNode(canvas, cb, graph.core, cx, cy, zoom, t)
        }
        draggedBody?.let { db ->
            graph.findNode(db.tag)?.let { node ->
                drawStarNode(canvas, db, node, cx, cy, zoom, t)
            }
        }

        // 7. Sparks + Interactive Fingertip Harmonic Ripples & Drag Dust
        drawSparks(canvas, cx, cy, zoom)
        drawTouchRipplesAndFxSparks(canvas)
    }

    private fun drawParallaxStars(canvas: Canvas, w: Float, h: Float, t: Float) {
        val camPxX = physics.cameraX * density
        val camPxY = physics.cameraY * density
        for (i in bgStars.indices) {
            val star = bgStars[i]
            var sx = (star.nx * 0.55f + 0.5f) * w - camPxX * star.depth
            var sy = (star.ny * 0.55f + 0.5f) * h - camPxY * star.depth
            sx = ((sx % w) + w) % w
            sy = ((sy % h) + h) % h
            val twinkle = 0.42f + 0.58f * (0.5f + 0.5f * sin(t * (1.2f + star.depth * 2.2f) + star.phase))
            val alpha = (twinkle * (95f + star.depth * 135f)).roundToInt().coerceIn(20, 235)
            bgStarPaint.color = Color.argb(
                alpha,
                Color.red(star.tint),
                Color.green(star.tint),
                Color.blue(star.tint),
            )
            canvas.drawCircle(sx, sy, star.radiusPx, bgStarPaint)
        }
    }

    private fun drawPolarGrid(canvas: Canvas, cx: Float, cy: Float, zoom: Float, t: Float) {
        val coreSx = worldToScreenX(0f, cx)
        val coreSy = worldToScreenY(0f, cy)
        val yStretch = ConstellationPhysicsEngine.PORTRAIT_Y_STRETCH
        val maxVisibleR = max(width, height) * 1.6f
        for (idx in RING_RADII.indices) {
            val rxPx = RING_RADII[idx] * density * zoom
            val ryPx = rxPx * yStretch
            if (rxPx < 20f || rxPx > maxVisibleR) continue
            workRect.set(coreSx - rxPx, coreSy - ryPx, coreSx + rxPx, coreSy + ryPx)
            canvas.drawOval(workRect, if (idx == 1) radarDashPaint else radarRingPaint)

            // Luminous Genshin / WuWa sweeping telemetry arc along Ring 1 & Ring 2
            if (idx <= 1) {
                val sweepColor = if (idx == 0) 0x527DD3FC else 0x48FDE68A
                astrolabeArcPaint.color = sweepColor
                astrolabeArcPaint.strokeWidth = context.dpF(if (idx == 0) 1.35f else 1.15f)
                val startDeg = if (idx == 0) (t * 14f) % 360f else (-t * 9f) % 360f
                canvas.drawArc(workRect, startDeg, 58f, false, astrolabeArcPaint)
                canvas.drawArc(workRect, startDeg + 180f, 44f, false, astrolabeArcPaint)
            }
        }
        val midRx = ConstellationPhysicsEngine.RING_2_RADIUS * density * zoom
        val midRy = midRx * yStretch
        if (midRx in 40f..(max(width, height) * 1.4f)) {
            radarRingPaint.color = 0x30BAE6FD
            val baseRot = t * 0.035f
            val majorTick = context.dpF(7f)
            val minorTick = context.dpF(3.2f)
            for (k in 0 until 12) {
                val a = baseRot + k * (PI.toFloat() / 6f)
                val halfTick = if (k % 3 == 0) majorTick else minorTick
                val cosA = cos(a)
                val sinA = sin(a)
                val px = coreSx + cosA * midRx
                val py = coreSy + sinA * midRy
                val len = hypot(cosA / midRx, sinA / midRy).coerceAtLeast(0.0001f)
                val nx = (cosA / midRx) / len
                val ny = (sinA / midRy) / len
                canvas.drawLine(
                    px - nx * halfTick,
                    py - ny * halfTick,
                    px + nx * halfTick,
                    py + ny * halfTick,
                    radarRingPaint,
                )
                // Glowing 4-point celestial compass diamond on the 4 cardinal points
                if (k % 3 == 0) {
                    sigilPaint.color = 0x99FDE68A.toInt()
                    drawFourPointStar(canvas, px, py, context.dpF(4.2f) * zoom.coerceIn(0.7f, 1.2f))
                }
            }
            radarRingPaint.color = 0x1A94A3B8
        }
    }

    private fun drawEdges(
        canvas: Canvas,
        graph: ConstellationGraph,
        cx: Float,
        cy: Float,
        zoom: Float,
        t: Float,
    ) {
        val edges = graph.edges
        val activeFocus = focusedTag
        val activeDrag = physics.draggedTag
        val zoomStrokeScale = zoom.coerceIn(0.7f, 1.4f)

        for (i in edges.indices) {
            val edge = edges[i]
            val bFrom = physics.findBody(edge.fromTag) ?: continue
            val bTo = physics.findBody(edge.toTag) ?: continue
            val x1 = worldToScreenX(bFrom.x, cx)
            val y1 = worldToScreenY(bFrom.y, cy)
            val x2 = worldToScreenX(bTo.x, cx)
            val y2 = worldToScreenY(bTo.y, cy)
            val dist = hypot(x2 - x1, y2 - y1)
            if (dist < 4f) continue

            val midX = (x1 + x2) * 0.5f
            val midY = (y1 + y2) * 0.5f
            val perpX = -(y2 - y1) / dist
            val perpY = (x2 - x1) / dist
            val curveSign = if (i % 2 == 0) 1f else -1f
            val curveOffset = dist * (if (edge.isPrimary) 0.08f else 0.14f) * curveSign
            val ctrlX = midX + perpX * curveOffset
            val ctrlY = midY + perpY * curveOffset

            workPath.reset()
            workPath.moveTo(x1, y1)
            workPath.quadTo(ctrlX, ctrlY, x2, y2)

            val isFocusedEdge = activeFocus != null && (
                edge.fromTag.equals(activeFocus, ignoreCase = true) ||
                    edge.toTag.equals(activeFocus, ignoreCase = true)
                )
            val isDraggedEdge = activeDrag != null && (
                edge.fromTag.equals(activeDrag, ignoreCase = true) ||
                    edge.toTag.equals(activeDrag, ignoreCase = true)
                )

            if (!edge.isPrimary) {
                edgePaint.strokeWidth = context.dpF(0.9f) * zoomStrokeScale
                edgePaint.color = Color.argb(if (isFocusedEdge) 105 else 38, 148, 210, 255)
                canvas.drawPath(workPath, edgePaint)
                continue
            }

            val isFogEdge = !bTo.isExplored
            val baseColor = if (isFogEdge) {
                if (fogHighlightActive) 0xFFFBBF24.toInt() else 0xFFC084FC.toInt()
            } else {
                val targetUrl = graph.findNode(edge.toTag)?.primaryPreviewUrl
                targetUrl?.let { assetByUrl[it]?.accentColor } ?: primaryAccent
            }

            val alpha = when {
                isDraggedEdge -> 215
                isFocusedEdge -> 195
                isFogEdge && fogHighlightActive -> 165
                isFogEdge -> 86
                else -> (68 + edge.weight * 96f).roundToInt().coerceIn(55, 175)
            }
            val stroke = context.dpF(
                when {
                    isDraggedEdge -> 2.4f
                    isFocusedEdge -> 2.1f
                    else -> 1.0f + edge.weight * 1.15f
                },
            ) * zoomStrokeScale

            if (isFogEdge && !isDraggedEdge) {
                fogEdgePaint.strokeWidth = stroke
                fogEdgePaint.color = Color.argb(alpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                canvas.drawPath(workPath, fogEdgePaint)
            } else {
                val blended = ColorUtils.blendARGB(primaryAccent, baseColor, 0.55f)
                // Soft celestial aurora bloom underlay (Genshin Constellation filament glow)
                edgePaint.strokeWidth = stroke * 2.85f
                edgePaint.color = Color.argb((alpha * 0.22f).roundToInt(), Color.red(blended), Color.green(blended), Color.blue(blended))
                canvas.drawPath(workPath, edgePaint)

                edgePaint.strokeWidth = stroke
                edgePaint.color = Color.argb(alpha, Color.red(blended), Color.green(blended), Color.blue(blended))
                canvas.drawPath(workPath, edgePaint)
                if (isDraggedEdge || isFocusedEdge) {
                    edgePaint.strokeWidth = stroke * 0.45f
                    edgePaint.color = Color.argb(175, 245, 250, 255)
                    canvas.drawPath(workPath, edgePaint)
                }
            }

            // Animated light photon + soft trailing comet wake gliding along strong/focused bonds
            if (edge.weight >= 0.42f || isFocusedEdge || isDraggedEdge) {
                val speed = 0.24f + edge.weight * 0.22f
                val u = fract(t * speed + i * 0.23f)
                val fade = sin(u * PI.toFloat())
                val headR = context.dpF(if (isFocusedEdge) 2.6f else 1.95f) * zoom.coerceIn(0.75f, 1.3f)
                for (step in 2 downTo 0) {
                    val su = (u - step * 0.032f).coerceIn(0f, 1f)
                    val inv = 1f - su
                    val px = inv * inv * x1 + 2f * inv * su * ctrlX + su * su * x2
                    val py = inv * inv * y1 + 2f * inv * su * ctrlY + su * su * y2
                    val stepFade = when (step) {
                        0 -> 1f
                        1 -> 0.48f
                        else -> 0.20f
                    }
                    val pAlpha = (fade * stepFade * (if (isFocusedEdge || isDraggedEdge) 245f else 185f)).roundToInt()
                    photonPaint.color = if (step == 0) {
                        Color.argb(pAlpha, 250, 253, 255)
                    } else {
                        Color.argb(pAlpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                    }
                    canvas.drawCircle(px, py, headR * (1f - step * 0.22f), photonPaint)
                }
            }
        }
    }

    private fun drawFusionPlasma(
        canvas: Canvas,
        candidate: ConstellationPhysicsEngine.FusionCandidate,
        cx: Float,
        cy: Float,
        zoom: Float,
        t: Float,
    ) {
        val a = physics.findBody(candidate.draggedTag) ?: return
        val b = physics.findBody(candidate.targetTag) ?: return
        val x1 = worldToScreenX(a.x, cx)
        val y1 = worldToScreenY(a.y, cy)
        val x2 = worldToScreenX(b.x, cx)
        val y2 = worldToScreenY(b.y, cy)
        val dist = hypot(x2 - x1, y2 - y1).coerceAtLeast(1f)
        val nx = -(y2 - y1) / dist
        val ny = (x2 - x1) / dist
        val charge = candidate.charge

        val energyColor = if (candidate.isLocked) 0xFFFDE047.toInt() else 0xFF38BDF8.toInt()
        plasmaOuterPaint.color = Color.argb(
            (110 + charge * 140f).roundToInt().coerceIn(0, 255),
            Color.red(energyColor),
            Color.green(energyColor),
            Color.blue(energyColor),
        )
        plasmaOuterPaint.strokeWidth = context.dpF(3.5f + charge * 4.5f) * zoom.coerceIn(0.8f, 1.4f)
        plasmaCorePaint.strokeWidth = context.dpF(1.3f + charge * 1.4f) * zoom.coerceIn(0.8f, 1.4f)
        plasmaCorePaint.alpha = (160 + charge * 95f).roundToInt().coerceIn(0, 255)

        val steps = 14
        val maxJitter = context.dpF(10.5f * charge)
        for (strand in 0..2) {
            plasmaPath.reset()
            plasmaPath.moveTo(x1, y1)
            val sign = if (strand % 2 == 0) 1f else -1f
            for (s in 1 until steps) {
                val u = s.toFloat() / steps.toFloat()
                val env = sin(u * PI.toFloat())
                val jitter = sin(u * (14f + strand * 3f) + t * 26f * sign + strand * 2.1f) * maxJitter * env
                val px = x1 + (x2 - x1) * u + nx * jitter
                val py = y1 + (y2 - y1) * u + ny * jitter
                plasmaPath.lineTo(px, py)
            }
            plasmaPath.lineTo(x2, y2)
            canvas.drawPath(plasmaPath, plasmaOuterPaint)
            if (strand == 0) canvas.drawPath(plasmaPath, plasmaCorePaint)
        }

        // Midpoint Fusion Capture Vortex Ring + 8 Spiraling Energy Orbs + Locked Anamorphic Flare
        val mx = (x1 + x2) * 0.5f
        val my = (y1 + y2) * 0.5f
        val vortexR = context.dpF(17f + charge * 24f) * zoom
        drawScaledUnitGradient(canvas, fusionVortexGradient, mx, my, vortexR * 2.15f, (charge * 255f).roundToInt())

        arcRect.set(mx - vortexR, my - vortexR, mx + vortexR, my + vortexR)
        orbRimPaint.strokeWidth = context.dpF(if (candidate.isLocked) 2.8f else 1.9f)
        orbRimPaint.color = if (candidate.isLocked) 0xFFFEF08A.toInt() else 0xCC7DD3FC.toInt()
        val spin = t * 240f
        val sweep = 115f + charge * 235f
        canvas.drawArc(arcRect, spin, sweep, false, orbRimPaint)
        canvas.drawArc(arcRect, -spin + 180f, sweep * 0.68f, false, orbRimPaint)

        // 8 Spiraling Stardust Orbs pulling inward toward the fusion singularity
        val spiralAlpha = (charge * 235f).roundToInt().coerceIn(0, 255)
        sigilPaint.color = if (candidate.isLocked) {
            Color.argb(spiralAlpha, 254, 249, 195)
        } else {
            Color.argb(spiralAlpha, 186, 230, 253)
        }
        for (k in 0 until 8) {
            val u = fract(t * 1.45f + k * 0.125f)
            val rad = vortexR * (2.15f - u * 1.65f)
            val ang = k * (PI.toFloat() / 4f) + u * 4.2f
            val orbR = context.dpF(2.8f) * (1f - u * 0.5f) * zoom.coerceIn(0.75f, 1.3f)
            drawFourPointStar(canvas, mx + cos(ang) * rad, my + sin(ang) * rad, orbR)
        }

        if (candidate.isLocked) {
            drawAnamorphicCrossFlare(
                canvas = canvas,
                cx = mx,
                cy = my,
                halfW = width * 0.38f,
                halfH = vortexR * 2.1f,
                alpha = 235,
            )
        }
    }

    private fun drawStarNode(
        canvas: Canvas,
        body: ConstellationPhysicsEngine.Body,
        node: ConstellationNode,
        cx: Float,
        cy: Float,
        zoom: Float,
        t: Float,
    ) {
        val sx = worldToScreenX(body.x, cx)
        val sy = worldToScreenY(body.y, cy)
        val r = body.baseRadius * body.currentScale * density * zoom
        if (r < 2f) return
        if (sx + r * 3f < 0f || sx - r * 3f > width || sy + r * 3f < 0f || sy - r * 3f > height) return

        val asset = node.primaryPreviewUrl?.let { assetByUrl[it] }?.takeUnless { it.bitmap.isRecycled }
        val isFocused = focusedTag != null && focusedTag.equals(node.tag, ignoreCase = true)
        val isFusionTarget = physics.fusionCandidate?.let {
            it.draggedTag.equals(node.tag, ignoreCase = true) ||
                it.targetTag.equals(node.tag, ignoreCase = true)
        } == true

        val fogAlpha = body.fogVeilAlpha.coerceIn(0f, 1f)
        val baseAccent = when {
            isFusionTarget -> 0xFFFDE047.toInt()
            fogAlpha > 0.5f && fogHighlightActive -> 0xFFFBBF24.toInt()
            fogAlpha > 0.5f -> 0xFFA78BFA.toInt()
            node.isSoulTag -> 0xFFFBBF24.toInt()
            else -> asset?.accentColor ?: primaryAccent
        }

        // 1. Chromatic Outer Aura Halo (ZERO per-frame RadialGradient allocation!)
        val breathe = 1f + 0.06f * sin(t * 2.1f + body.phaseOffset)
        val pulseBoost = body.highlightPulse * 0.45f + (if (isFocused) 0.25f else 0f) + body.dragLift * 0.30f
        val haloRadius = (r * (if (body.isCore) 2.25f else 1.85f) * breathe * (1f + pulseBoost)).coerceAtLeast(1f)
        val haloAlphaFrac = when {
            isFusionTarget -> 0.62f
            body.isCore -> 0.48f
            isFocused -> 0.50f
            fogAlpha > 0.5f && fogHighlightActive -> 0.46f
            fogAlpha > 0.5f -> 0.22f
            else -> (0.30f + body.highlightPulse * 0.28f).coerceAtMost(0.85f)
        }
        val haloGradient = when {
            isFusionTarget -> fusionGoldHalo
            fogAlpha > 0.5f && fogHighlightActive -> soulGoldHalo
            fogAlpha > 0.5f -> fogVioletHalo
            node.isSoulTag -> soulGoldHalo
            else -> asset?.haloGradient ?: defaultPrimaryHalo
        }
        drawScaledUnitGradient(canvas, haloGradient, sx, sy, haloRadius, (haloAlphaFrac * 255f).roundToInt())

        // 2. Orb Base Fill + Artwork Portal Shader
        orbFillPaint.shader = null
        orbFillPaint.alpha = 255
        orbFillPaint.color = 0xFF0E1629.toInt()
        canvas.drawCircle(sx, sy, r, orbFillPaint)

        if (asset != null) {
            val bmpMin = min(asset.bitmap.width, asset.bitmap.height).toFloat().coerceAtLeast(1f)
            val imgScale = (r * 2f) / bmpMin
            orbImgPaint.shader = asset.bitmapShader
            orbImgPaint.alpha = ((1f - fogAlpha * 0.72f) * 255f).roundToInt().coerceIn(60, 255)
            // Transform via Canvas instead of BitmapShader.setLocalMatrix to avoid native SkShader churn
            val drawR = (r - 1.2f * density) / imgScale
            canvas.withSave {
                translate(sx, sy)
                scale(imgScale, imgScale)
                drawCircle(0f, 0f, drawR, orbImgPaint)
            }
            orbImgPaint.shader = null
            orbImgPaint.alpha = 255
        } else {
            drawScaledUnitGradient(canvas, fallbackJewelGradient, sx, sy, r - density, 255)
        }

        // 3. Fog-of-War Cosmic Veil Overlay (reuses pre-allocated veil shader!)
        if (fogAlpha > 0.02f) {
            val veilGrad = if (fogHighlightActive) fogVeilHighlightGradient else fogVeilNormalGradient
            drawScaledUnitGradient(canvas, veilGrad, sx, sy, r, (fogAlpha * 255f).roundToInt())

            val sigilPulse = 0.75f + 0.25f * sin(t * 3.2f + body.phaseOffset)
            val sigilColor = if (fogHighlightActive) 0xFFFDE68A.toInt() else 0xFFD8B4FE.toInt()
            sigilPaint.color = Color.argb(
                (fogAlpha * sigilPulse * 235f).roundToInt().coerceIn(0, 255),
                Color.red(sigilColor),
                Color.green(sigilColor),
                Color.blue(sigilColor),
            )
            drawFourPointStar(canvas, sx, sy, r * 0.36f)
        }

        // 4. Precision Glass Catchlight + Luminous Orbital Rim
        specularPaint.strokeWidth = context.dpF(1.3f)
        specularPaint.color = Color.argb(if (fogAlpha > 0.5f) 80 else 155, 255, 255, 255)
        val inset = context.dpF(2f)
        arcRect.set(sx - r + inset, sy - r + inset, sx + r - inset, sy + r - inset)
        canvas.drawArc(arcRect, -142f, 84f, false, specularPaint)

        if (fogAlpha > 0.45f) {
            orbFogRimPaint.strokeWidth = context.dpF(if (fogHighlightActive || isFocused) 2.2f else 1.5f)
            orbFogRimPaint.color = Color.argb(
                if (fogHighlightActive || isFocused) 235 else 175,
                Color.red(baseAccent),
                Color.green(baseAccent),
                Color.blue(baseAccent),
            )
            canvas.withSave {
                rotate(t * 18f + body.phaseOffset * 57f, sx, sy)
                drawCircle(sx, sy, r + context.dpF(2.5f), orbFogRimPaint)
            }
        } else {
            orbRimPaint.strokeWidth = context.dpF(
                when {
                    body.isCore -> 2.6f
                    isFocused || isFusionTarget -> 2.5f
                    else -> 1.7f
                },
            )
            orbRimPaint.color = Color.argb(
                if (body.isCore || isFocused || isFusionTarget) 245 else 205,
                Color.red(baseAccent),
                Color.green(baseAccent),
                Color.blue(baseAccent),
            )
            canvas.drawCircle(sx, sy, r, orbRimPaint)
        }

        // 5. Core Star Rotating 8-Ray Golden Corona + Anamorphic Flare + Telemetry Arcs & Diamond Pins
        if (body.isCore) {
            drawCoreCorona(canvas, sx, sy, r * 2.35f, t)
            // Anamorphic horizontal & vertical diffraction lens-flare behind Core rim
            drawAnamorphicCrossFlare(
                canvas = canvas,
                cx = sx,
                cy = sy,
                halfW = r * (2.85f + 0.25f * sin(t * 2.2f)),
                halfH = r * 1.55f,
                alpha = (130 + (smoothedFusionIntensity * 115f).roundToInt()).coerceIn(0, 248),
            )

            val arcScale = zoom.coerceIn(0.75f, 1.35f)
            val outerR = r + context.dpF(8.5f) * arcScale
            arcRect.set(sx - outerR, sy - outerR, sx + outerR, sy + outerR)
            orbRimPaint.strokeWidth = context.dpF(1.35f)
            orbRimPaint.color = Color.argb(155, 186, 230, 253)
            val rotA = (t * 22f) % 360f
            canvas.drawArc(arcRect, rotA, 78f, false, orbRimPaint)
            canvas.drawArc(arcRect, rotA + 180f, 78f, false, orbRimPaint)

            val outerR2 = r + context.dpF(14.5f) * arcScale
            arcRect.set(sx - outerR2, sy - outerR2, sx + outerR2, sy + outerR2)
            orbRimPaint.strokeWidth = context.dpF(1.0f)
            orbRimPaint.color = Color.argb(105, Color.red(baseAccent), Color.green(baseAccent), Color.blue(baseAccent))
            val rotB = (-t * 14f) % 360f
            canvas.drawArc(arcRect, rotB, 52f, false, orbRimPaint)
            canvas.drawArc(arcRect, rotB + 120f, 52f, false, orbRimPaint)
            canvas.drawArc(arcRect, rotB + 240f, 52f, false, orbRimPaint)

            // 4 Gleaming Diamond Star-Pins orbiting on outer crown
            sigilPaint.color = 0xE6FEF08A.toInt()
            val pinR = context.dpF(3.5f) * arcScale
            for (k in 0 until 4) {
                val pinRad = (rotB + k * 90f) * (PI.toFloat() / 180f)
                drawFourPointStar(canvas, sx + cos(pinRad) * outerR2, sy + sin(pinRad) * outerR2, pinR)
            }
        } else if (isFocused) {
            // Wuthering Waves Diamond Resonance Lock-On Reticle around selected satellite
            drawFocusedReticle(canvas, sx, sy, r + context.dpF(8.5f) * zoom.coerceIn(0.75f, 1.3f), t)
        } else if (fogAlpha < 0.25f) {
            // Crisp Genshin specular 4-point star glint on upper-left rim of lit satellites
            val twinkle = 0.52f + 0.48f * sin(t * 2.8f + body.phaseOffset * 1.7f)
            val gx = sx - r * 0.62f
            val gy = sy - r * 0.62f
            sigilPaint.color = Color.argb((twinkle * 225f).roundToInt().coerceIn(45, 240), 255, 253, 240)
            drawFourPointStar(canvas, gx, gy, context.dpF(4.0f) * zoom.coerceIn(0.72f, 1.25f) * (0.75f + 0.25f * twinkle))

            // Soul Stars carry a gleaming golden mini-satellite orbiting smoothly around their halo
            if (node.isSoulTag) {
                val orbAngle = t * 1.85f + body.phaseOffset
                val orbitDist = r + context.dpF(5.5f) * zoom.coerceIn(0.72f, 1.25f)
                val ox = sx + cos(orbAngle) * orbitDist
                val oy = sy + sin(orbAngle) * orbitDist
                sigilPaint.color = 0xF0FEF08A.toInt()
                drawFourPointStar(canvas, ox, oy, context.dpF(3.2f) * zoom.coerceIn(0.72f, 1.2f))
            }
        }

        // 6. Status Micro-Beacon on top-right rim
        if (!body.isCore && (node.isSoulTag || (node.isExplored && node.historyHits > 0))) {
            val bx = sx + r * 0.72f
            val by = sy - r * 0.72f
            val beaconR = context.dpF(4.4f) * zoom.coerceIn(0.75f, 1.25f)
            badgeFillPaint.color = 0xFF070B18.toInt()
            canvas.drawCircle(bx, by, beaconR + context.dpF(1.5f), badgeFillPaint)
            badgeFillPaint.color = if (node.isSoulTag) 0xFFFBBF24.toInt() else 0xFF38BDF8.toInt()
            canvas.drawCircle(bx, by, beaconR, badgeFillPaint)
        }

        // 7. Crisp Floating Glass Label Pill underneath Orb (zero per-frame String/Typeface allocations!)
        if (zoom >= 0.50f || body.isCore || isFocused) {
            drawNodeLabel(canvas, sx, sy + r + context.dpF(if (body.isCore) 18f else 11f), node, body, isFocused, zoom)
        }
    }

    private fun drawScaledUnitGradient(
        canvas: Canvas,
        gradient: RadialGradient,
        cx: Float,
        cy: Float,
        radius: Float,
        alpha: Int,
    ) {
        if (radius <= 0.5f || alpha <= 0) return
        val s = radius / UNIT_SHADER_R
        haloPaint.shader = gradient
        haloPaint.alpha = alpha.coerceIn(0, 255)
        canvas.withSave {
            translate(cx, cy)
            scale(s, s)
            drawCircle(0f, 0f, UNIT_SHADER_R, haloPaint)
        }
        haloPaint.shader = null
        haloPaint.alpha = 255
    }

    private fun drawNodeLabel(
        canvas: Canvas,
        cx: Float,
        topY: Float,
        node: ConstellationNode,
        body: ConstellationPhysicsEngine.Body,
        isFocused: Boolean,
        zoom: Float,
    ) {
        val cached = labelByTagKey[ConstellationTagNormalizer.canonicalKey(node.tag)]
        val title = cached?.title ?: node.displayTitle
        val textScale = zoom.coerceIn(0.76f, 1.18f)
        labelTextPaint.textSize = context.dpF(if (body.isCore) 13.5f else 11.2f) * textScale
        labelTextPaint.typeface = if (body.isCore || isFocused) fontBold else fontSemiBold
        labelTextPaint.color = when {
            body.isCore || isFocused -> Color.WHITE
            !body.isExplored && fogHighlightActive -> 0xFFFDE68A.toInt()
            !body.isExplored -> 0xE6E9D5FF.toInt()
            else -> 0xF2F8FAFC.toInt()
        }

        val titleWidth = labelTextPaint.measureText(title)
        val subText = when {
            body.isCore -> cached?.coreSubtitle
            !body.isExplored -> SUB_LABEL_FOG
            node.isSoulTag -> SUB_LABEL_SOUL
            else -> null
        }

        val subWidth = if (subText != null) {
            subLabelPaint.textSize = context.dpF(if (body.isCore) 10f else 9.2f) * textScale
            subLabelPaint.measureText(subText)
        } else {
            0f
        }

        val padH = context.dpF(if (body.isCore) 11f else 8f) * textScale
        val padV = context.dpF(if (body.isCore) 5f else 3.5f) * textScale
        val pillW = max(titleWidth, subWidth) + padH * 2f
        val line1H = labelTextPaint.textSize * 1.18f
        val line2H = if (subText != null) subLabelPaint.textSize * 1.25f else 0f
        val pillH = line1H + line2H + padV * 2f

        workRect.set(cx - pillW * 0.5f, topY, cx + pillW * 0.5f, topY + pillH)
        val radius = pillH * 0.5f

        badgeFillPaint.color = when {
            isFocused -> 0xCC1E293B.toInt()
            body.isCore -> 0xC40B1328.toInt()
            !body.isExplored -> 0xB018122E.toInt()
            else -> 0xA80A1022.toInt()
        }
        badgeStrokePaint.color = when {
            isFocused -> 0xB038BDF8.toInt()
            body.isCore -> 0x66FFFFFF
            !body.isExplored && fogHighlightActive -> 0xA8FBBF24.toInt()
            !body.isExplored -> 0x55C084FC
            else -> 0x33FFFFFF
        }
        canvas.drawRoundRect(workRect, radius, radius, badgeFillPaint)
        canvas.drawRoundRect(workRect, radius, radius, badgeStrokePaint)

        val baseline1 = topY + padV + labelTextPaint.textSize * 0.92f
        canvas.drawText(title, cx, baseline1, labelTextPaint)
        if (subText != null) {
            subLabelPaint.color = when {
                !body.isExplored && fogHighlightActive -> 0xFFFBBF24.toInt()
                !body.isExplored -> 0xFFD8B4FE.toInt()
                node.isSoulTag -> 0xFFFDE68A.toInt()
                else -> 0xB8CBD5E1.toInt()
            }
            canvas.drawText(subText, cx, baseline1 + subLabelPaint.textSize * 1.22f, subLabelPaint)
        }
    }

    private fun drawShockwaves(canvas: Canvas, cx: Float, cy: Float, zoom: Float) {
        val waves = physics.shockwaves
        for (i in waves.indices) {
            val sw = waves[i]
            val p = sw.progress.coerceIn(0f, 1f)
            val eased = 1f - (1f - p) * (1f - p) * (1f - p)
            val radius = sw.maxRadius * eased * density * zoom
            val alpha = ((1f - p) * (1f - p) * 230f).roundToInt().coerceIn(0, 255)
            val sx = worldToScreenX(sw.x, cx)
            val sy = worldToScreenY(sw.y, cy)

            shockwavePaint.strokeWidth = context.dpF(
                when (sw.kind) {
                    ConstellationPhysicsEngine.ShockwaveKind.FUSION -> 3.8f * (1f - p * 0.6f)
                    ConstellationPhysicsEngine.ShockwaveKind.FOG_CLEAR -> 3.0f * (1f - p * 0.5f)
                    ConstellationPhysicsEngine.ShockwaveKind.SONAR -> 2.4f
                    ConstellationPhysicsEngine.ShockwaveKind.WARP -> 2.2f
                },
            )
            shockwavePaint.color = Color.argb(alpha, Color.red(sw.color), Color.green(sw.color), Color.blue(sw.color))
            canvas.drawCircle(sx, sy, radius, shockwavePaint)
        }
    }

    private fun drawSparks(canvas: Canvas, cx: Float, cy: Float, zoom: Float) {
        val list = physics.sparks
        val zScale = zoom.coerceIn(0.75f, 1.4f)
        for (i in list.indices) {
            val sp = list[i]
            val frac = (sp.life / sp.maxLife).coerceIn(0f, 1f)
            val sx = worldToScreenX(sp.x, cx)
            val sy = worldToScreenY(sp.y, cy)
            sparkPaint.color = Color.argb(
                (frac * 245f).roundToInt().coerceIn(0, 255),
                Color.red(sp.color),
                Color.green(sp.color),
                Color.blue(sp.color),
            )
            canvas.drawCircle(sx, sy, sp.size * frac * density * zScale, sparkPaint)
        }
    }

    private fun stepWishMeteors(dtSec: Float) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        for (i in wishMeteors.indices) {
            val m = wishMeteors[i]
            if (m.life > 0f) {
                m.age += dtSec
                m.x += m.vx * dtSec
                m.y += m.vy * dtSec
                if (m.age >= m.life) {
                    m.life = 0f
                    m.cooldown = 2.6f + ((meteorSeed++ * 37) % 100) / 28f
                }
            } else {
                m.cooldown -= dtSec
                if (m.cooldown <= 0f) {
                    val s = meteorSeed++
                    val h1 = fract(sin(s * 91.7f) * 43758.5453f)
                    val h2 = fract(sin(s * 173.3f) * 19283.7123f)
                    val fromRight = (s % 2 == 0)
                    m.x = if (fromRight) w * (0.48f + h1 * 0.56f) else w * (h1 * 0.52f)
                    m.y = h * (0.04f + h2 * 0.34f)
                    val speed = (320f + h1 * 210f) * density
                    val angleDeg = if (fromRight) 142f + h2 * 14f else 24f + h2 * 14f
                    val rad = angleDeg * (PI.toFloat() / 180f)
                    m.vx = cos(rad) * speed
                    m.vy = sin(rad) * speed
                    m.age = 0f
                    m.life = 0.72f + h2 * 0.42f
                    m.tailLen = (78f + h1 * 58f) * density
                    m.isGoldFiveStar = (s % 3 == 0)
                }
            }
        }
    }

    private fun drawWishMeteors(canvas: Canvas) {
        for (i in wishMeteors.indices) {
            val m = wishMeteors[i]
            if (m.life <= 0f) continue
            val p = (m.age / m.life).coerceIn(0f, 1f)
            val env = sin(p * PI.toFloat())
            val speed = hypot(m.vx, m.vy).coerceAtLeast(1f)
            val dx = m.vx / speed
            val dy = m.vy / speed
            val len = m.tailLen * (0.45f + 0.55f * env)
            val tx = m.x - dx * len
            val ty = m.y - dy * len
            val deg = kotlin.math.atan2(dy, dx) * (180f / PI.toFloat())
            val sx = (len / UNIT_SHADER_R).coerceAtLeast(0.05f)
            val paint = if (m.isGoldFiveStar) meteorGoldPaint else meteorCyanPaint
            val outerHalf = (if (m.isGoldFiveStar) 3.1f else 2.1f) * density
            val innerHalf = (if (m.isGoldFiveStar) 1.1f else 0.78f) * density

            // Double-layered comet tail drawn via Canvas transform (zero Shader.setLocalMatrix churn!)
            canvas.withSave {
                translate(tx, ty)
                rotate(deg)
                scale(sx, 1f)
                paint.alpha = (env * 82f).roundToInt().coerceIn(0, 255)
                drawRect(0f, -outerHalf, UNIT_SHADER_R, outerHalf, paint)
                paint.alpha = (env * 245f).roundToInt().coerceIn(0, 255)
                drawRect(0f, -innerHalf, UNIT_SHADER_R, innerHalf, paint)
            }

            // 4-point diamond star head glint + 2 trailing embers
            val headAlpha = (env * 255f).roundToInt().coerceIn(0, 255)
            sigilPaint.color = if (m.isGoldFiveStar) {
                Color.argb(headAlpha, 254, 249, 195)
            } else {
                Color.argb(headAlpha, 232, 246, 255)
            }
            drawFourPointStar(canvas, m.x, m.y, (if (m.isGoldFiveStar) 6.4f else 4.2f) * density * env)
            val emberAlpha = (env * 165f).roundToInt().coerceIn(0, 255)
            sparkPaint.color = if (m.isGoldFiveStar) {
                Color.argb(emberAlpha, 253, 224, 71)
            } else {
                Color.argb(emberAlpha, 186, 230, 253)
            }
            canvas.drawCircle(m.x - dx * len * 0.28f + dy * 4f * density, m.y - dy * len * 0.28f - dx * 4f * density, 1.5f * density * env, sparkPaint)
            canvas.drawCircle(m.x - dx * len * 0.52f - dy * 3.5f * density, m.y - dy * len * 0.52f + dx * 3.5f * density, 1.2f * density * env, sparkPaint)
        }
    }

    private fun drawAmbientBokehAndDust(canvas: Canvas, w: Float, h: Float, t: Float) {
        val camPxX = physics.cameraX * density
        val camPxY = physics.cameraY * density
        for (i in ambientMotes.indices) {
            val m = ambientMotes[i]
            var sx = m.nx * w + m.driftX * t - camPxX * m.depth
            var sy = m.ny * h + m.driftY * t - camPxY * m.depth
            sx = ((sx % w) + w) % w
            sy = ((sy % h) + h) % h
            val pulse = 0.42f + 0.58f * (0.5f + 0.5f * sin(t * (1.5f + m.depth * 2.4f) + m.phase))
            if (m.isDiamond) {
                val a = (pulse * 185f).roundToInt().coerceIn(25, 220)
                sigilPaint.color = Color.argb(a, Color.red(m.color), Color.green(m.color), Color.blue(m.color))
                drawFourPointStar(canvas, sx, sy, m.radiusPx * (0.72f + 0.28f * pulse))
            } else {
                val halo = when (i % 3) {
                    0 -> bokehGoldHalo
                    1 -> bokehCyanHalo
                    else -> bokehRoseHalo
                }
                drawScaledUnitGradient(canvas, halo, sx, sy, m.radiusPx, (pulse * 78f).roundToInt())
            }
        }
    }

    private fun spawnTouchRipple(screenX: Float, screenY: Float, color: Int) {
        val r = touchRipples[nextRippleIdx]
        nextRippleIdx = (nextRippleIdx + 1) % touchRipples.size
        r.x = screenX
        r.y = screenY
        r.age = 0f
        r.maxLife = 0.58f
        r.color = color

        // Burst 8 crisp micro stardust sparks from fingertip
        for (k in 0 until 8) {
            val sp = fxSparks[nextFxSparkIdx]
            nextFxSparkIdx = (nextFxSparkIdx + 1) % fxSparks.size
            val ang = k * (2f * PI.toFloat() / 8f) + (meteorSeed++ % 7) * 0.11f
            val speed = (58f + ((k * 29) % 70)) * density
            sp.x = screenX
            sp.y = screenY
            sp.vx = cos(ang) * speed
            sp.vy = sin(ang) * speed
            sp.age = 0f
            sp.maxLife = 0.42f + (k % 3) * 0.08f
            sp.sizePx = (2.4f + (k % 3) * 0.9f) * density
            sp.color = if (k % 2 == 0) color else 0xFFFFFBEB.toInt()
        }
    }

    private fun stepTouchRipplesAndSparks(dtSec: Float) {
        for (i in touchRipples.indices) {
            val r = touchRipples[i]
            if (r.age < r.maxLife) {
                r.age += dtSec
            }
        }
        val drag = (1f - min(1f, dtSec * 3.8f)).coerceAtLeast(0.55f)
        var anySparkActive = false
        for (i in fxSparks.indices) {
            val sp = fxSparks[i]
            if (sp.age < sp.maxLife) {
                sp.age += dtSec
                sp.vx *= drag
                sp.vy = sp.vy * drag - 12f * density * dtSec
                sp.x += sp.vx * dtSec
                sp.y += sp.vy * dtSec
                if (sp.age < sp.maxLife) anySparkActive = true
            }
        }
        hasActiveFxSparks = anySparkActive
        // Shed sparkling 5-star dust particles along dragged star's wake
        val dragged = physics.draggedTag?.let { physics.findBody(it) }
        if (dragged != null && width > 0 && height > 0) {
            dragSparkAccum += dtSec
            if (dragSparkAccum >= 0.022f) {
                dragSparkAccum = 0f
                val sx = worldToScreenX(dragged.x, width * 0.5f)
                val sy = worldToScreenY(dragged.y, height * 0.48f)
                val sp = fxSparks[nextFxSparkIdx]
                nextFxSparkIdx = (nextFxSparkIdx + 1) % fxSparks.size
                val ang = (meteorSeed++ * 2.39996f)
                val speed = (28f + (meteorSeed % 42)) * density
                sp.x = sx + cos(ang) * 10f * density
                sp.y = sy + sin(ang) * 10f * density
                sp.vx = cos(ang) * speed
                sp.vy = sin(ang) * speed
                sp.age = 0f
                sp.maxLife = 0.48f
                sp.sizePx = (2.8f + (meteorSeed % 3) * 0.8f) * density
                sp.color = if (smoothedFusionIntensity > 0.25f) 0xFFFEF08A.toInt() else 0xFF7DD3FC.toInt()
            }
        }
    }

    private fun drawTouchRipplesAndFxSparks(canvas: Canvas) {
        for (i in touchRipples.indices) {
            val r = touchRipples[i]
            if (r.age >= r.maxLife) continue
            val p = (r.age / r.maxLife).coerceIn(0f, 1f)
            val eased = 1f - (1f - p) * (1f - p) * (1f - p)
            val rad = (10f + 62f * eased) * density
            val alpha = ((1f - p) * (1f - p) * 205f).roundToInt().coerceIn(0, 255)
            touchRipplePaint.strokeWidth = (2.2f * (1f - p * 0.65f)) * density
            touchRipplePaint.color = Color.argb(alpha, Color.red(r.color), Color.green(r.color), Color.blue(r.color))
            canvas.drawCircle(r.x, r.y, rad, touchRipplePaint)
        }
        for (i in fxSparks.indices) {
            val sp = fxSparks[i]
            if (sp.age >= sp.maxLife) continue
            val frac = (1f - sp.age / sp.maxLife).coerceIn(0f, 1f)
            sigilPaint.color = Color.argb(
                (frac * 235f).roundToInt().coerceIn(0, 255),
                Color.red(sp.color),
                Color.green(sp.color),
                Color.blue(sp.color),
            )
            drawFourPointStar(canvas, sp.x, sp.y, sp.sizePx * frac)
        }
    }

    private fun drawCoreCorona(canvas: Canvas, cx: Float, cy: Float, radius: Float, t: Float) {
        if (radius <= 8f) return
        val s = radius / UNIT_SHADER_R
        coreCoronaPaint.alpha = (105 + (smoothedFusionIntensity * 110f).roundToInt()).coerceIn(0, 230)
        canvas.withSave {
            translate(cx, cy)
            rotate((t * 8f) % 360f)
            scale(s, s)
            drawPath(coreCoronaPath, coreCoronaPaint)
        }
    }

    private fun updateDragTrail(dtSec: Float) {
        val dragged = physics.draggedTag?.let { physics.findBody(it) }
        if (dragged == null) {
            if (dragTrailCount > 0) {
                dragTrailSampleAccum += dtSec
                if (dragTrailSampleAccum >= 0.018f) {
                    dragTrailSampleAccum = 0f
                    dragTrailCount = max(0, dragTrailCount - 2)
                }
            }
            return
        }
        dragTrailSampleAccum += dtSec
        if (dragTrailSampleAccum >= 0.012f || dragTrailCount == 0) {
            dragTrailSampleAccum = 0f
            dragTrailX[dragTrailHead] = dragged.x
            dragTrailY[dragTrailHead] = dragged.y
            dragTrailHead = (dragTrailHead + 1) % DRAG_TRAIL_CAP
            if (dragTrailCount < DRAG_TRAIL_CAP) dragTrailCount++
        }
    }

    private fun drawDragTrail(canvas: Canvas, cx: Float, cy: Float, zoom: Float) {
        val count = dragTrailCount
        if (count < 2) return
        val startIdx = (dragTrailHead - count + DRAG_TRAIL_CAP) % DRAG_TRAIL_CAP
        val trailColor = ColorUtils.blendARGB(0xFF38BDF8.toInt(), 0xFFFDE047.toInt(), smoothedFusionIntensity)
        val maxW = context.dpF(10f) * zoom.coerceIn(0.7f, 1.3f)
        for (i in 1 until count) {
            val idx0 = (startIdx + i - 1) % DRAG_TRAIL_CAP
            val idx1 = (startIdx + i) % DRAG_TRAIL_CAP
            val frac = i.toFloat() / count.toFloat()
            val x0 = worldToScreenX(dragTrailX[idx0], cx)
            val y0 = worldToScreenY(dragTrailY[idx0], cy)
            val x1 = worldToScreenX(dragTrailX[idx1], cx)
            val y1 = worldToScreenY(dragTrailY[idx1], cy)
            trailPaint.strokeWidth = maxW * frac * frac
            trailPaint.color = Color.argb(
                (frac * frac * 175f).roundToInt().coerceIn(0, 220),
                Color.red(trailColor),
                Color.green(trailColor),
                Color.blue(trailColor),
            )
            canvas.drawLine(x0, y0, x1, y1, trailPaint)
        }
    }

    private fun drawWarpStreaks(canvas: Canvas, cx: Float, cy: Float, t: Float) {
        val p = warpSurgeIntensity.coerceIn(0f, 1f)
        val maxR = hypot(width.toFloat(), height.toFloat()) * 0.58f
        val baseAlpha = (p * p * 185f).roundToInt().coerceIn(0, 220)
        for (k in 0 until 24) {
            val a = k * (2f * PI.toFloat() / 24f) + sin(k * 3.1f) * 0.08f
            val rInner = maxR * (0.14f + (1f - p) * 0.34f + ((k * 17) % 10) * 0.02f)
            val rOuter = rInner + maxR * (0.16f + p * 0.24f)
            val cosA = cos(a)
            val sinA = sin(a)
            val color = if (k % 3 == 0) 0xFFFEF08A.toInt() else 0xFF7DD3FC.toInt()
            warpStreakPaint.strokeWidth = context.dpF(if (k % 3 == 0) 1.7f else 1.15f)
            warpStreakPaint.color = Color.argb(
                (baseAlpha * (0.55f + 0.45f * sin(t * 9f + k))).roundToInt().coerceIn(0, 255),
                Color.red(color),
                Color.green(color),
                Color.blue(color),
            )
            canvas.drawLine(cx + cosA * rInner, cy + sinA * rInner, cx + cosA * rOuter, cy + sinA * rOuter, warpStreakPaint)
        }
    }

    private fun drawAnamorphicCrossFlare(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        halfW: Float,
        halfH: Float,
        alpha: Int,
    ) {
        if (halfW <= 2f || alpha <= 2) return
        val beamThickness = 2.6f * density
        val sx = (halfW / UNIT_SHADER_R).coerceAtLeast(0.05f)
        flarePaint.alpha = alpha
        workRect.set(-UNIT_SHADER_R, -beamThickness, UNIT_SHADER_R, beamThickness)
        canvas.withSave {
            translate(cx, cy)
            scale(sx, 1f)
            drawOval(workRect, flarePaint)
        }

        // Shorter vertical starlight diffraction beam (reuses immutable flarePaint shader!)
        val sy = (halfH / UNIT_SHADER_R).coerceAtLeast(0.05f)
        flarePaint.alpha = (alpha * 0.70f).roundToInt()
        workRect.set(-UNIT_SHADER_R, -beamThickness * 0.78f, UNIT_SHADER_R, beamThickness * 0.78f)
        canvas.withSave {
            translate(cx, cy)
            rotate(90f)
            scale(sy, 1f)
            drawOval(workRect, flarePaint)
        }
        flarePaint.alpha = 255
    }

    private fun drawFocusedReticle(canvas: Canvas, cx: Float, cy: Float, radius: Float, t: Float) {
        val pulse = 1f + 0.05f * sin(t * 4.2f)
        val r = radius * pulse
        val rot = (t * 28f) % 360f
        arcRect.set(cx - r, cy - r, cx + r, cy + r)
        reticlePaint.strokeWidth = 1.65f * density
        reticlePaint.color = 0xE67DD3FC.toInt()
        for (k in 0 until 4) {
            canvas.drawArc(arcRect, rot + k * 90f - 18f, 36f, false, reticlePaint)
        }
        sigilPaint.color = 0xFFFDE68A.toInt()
        val pipR = 3.2f * density
        for (k in 0 until 4) {
            val rad = (rot + k * 90f + 45f) * (PI.toFloat() / 180f)
            drawFourPointStar(canvas, cx + cos(rad) * (r + 2.5f * density), cy + sin(rad) * (r + 2.5f * density), pipR)
        }
    }

    private fun drawFourPointStar(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        if (r <= 0.4f) return
        val s = r / UNIT_STAR_R
        canvas.withSave {
            translate(cx, cy)
            scale(s, s)
            drawPath(unitStarPath, sigilPaint)
        }
    }

    private fun rebuildLabelCache(graph: ConstellationGraph) {
        labelByTagKey.clear()
        for (node in graph.allNodes) {
            val raw = node.displayTitle
            val title = if (raw.length > 12) raw.substring(0, 11) + "…" else raw
            val coreSub = if (node.isCore && node.workCount > 0) {
                val countStr = ConstellationTagNormalizer.formatCompactCount(node.workCount)
                if (node.secondaryLabel != null) "${node.secondaryLabel} · $countStr" else "$countStr 作品"
            } else {
                null
            }
            labelByTagKey[ConstellationTagNormalizer.canonicalKey(node.tag)] = CachedNodeLabel(title, coreSub)
        }
    }

    private fun screenToWorldX(screenX: Float, viewCenterX: Float): Float =
        physics.screenToWorldX(screenX / density, viewCenterX / density)

    private fun screenToWorldY(screenY: Float, viewCenterY: Float): Float =
        physics.screenToWorldY(screenY / density, viewCenterY / density)

    private fun worldToScreenX(worldX: Float, viewCenterX: Float): Float =
        physics.worldToScreenX(worldX, 0f) * density + viewCenterX

    private fun worldToScreenY(worldY: Float, viewCenterY: Float): Float =
        physics.worldToScreenY(worldY, 0f) * density + viewCenterY

    private fun prefetchNodeBitmaps(graph: ConstellationGraph) {
        val rm = glide ?: return
        val sizePx = (144 * density).roundToInt().coerceIn(96, 220)
        for (node in graph.allNodes) {
            val url = node.primaryPreviewUrl ?: continue
            if (assetByUrl.containsKey(url) || trackedTargets.containsKey(url)) continue
            val isCoreNode = node.isCore
            val target = object : CustomTarget<Bitmap>(sizePx, sizePx) {
                override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) {
                    if (resource.isRecycled) return
                    val accent = extractVividAccent(resource)
                    val shader = BitmapShader(resource, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                        // Set centering transform ONCE on load — never mutated again during onDraw!
                        bitmapInitMatrix.setTranslate(-resource.width * 0.5f, -resource.height * 0.5f)
                        setLocalMatrix(bitmapInitMatrix)
                    }
                    val halo = createUnitHalo(accent)
                    if (assetByUrl.size >= MAX_CACHED_ASSETS) {
                        val oldestUrl = assetByUrl.keys.firstOrNull()
                        if (oldestUrl != null && oldestUrl != url) {
                            assetByUrl.remove(oldestUrl)
                            trackedTargets.remove(oldestUrl)?.let { oldTarget ->
                                glide?.clear(oldTarget)
                            }
                        }
                    }
                    assetByUrl[url] = NodeVisualAsset(resource, shader, halo, accent)
                    if (isCoreNode && currentGraph?.core?.primaryPreviewUrl == url) {
                        targetPrimaryAccent = accent
                    }
                    invalidate()
                }

                override fun onLoadCleared(placeholder: Drawable?) {
                    // Glide may return the Bitmap to BitmapPool right here — drop reference immediately!
                    assetByUrl.remove(url)
                    invalidate()
                }

                override fun onLoadFailed(errorDrawable: Drawable?) {
                    trackedTargets.remove(url)
                }
            }
            trackedTargets[url] = target
            rm.asBitmap()
                .load(GlideUtil.getUrl(url))
                .centerCrop()
                .override(sizePx, sizePx)
                .into(target)
        }
    }

    private fun clearGlideTargets() {
        val rm = glide
        if (rm != null) {
            trackedTargets.values.forEach { rm.clear(it) }
        }
        trackedTargets.clear()
        assetByUrl.clear()
    }

    private fun createUnitHalo(@ColorInt color: Int): RadialGradient = RadialGradient(
        0f,
        0f,
        UNIT_SHADER_R,
        intArrayOf(
            Color.argb(255, Color.red(color), Color.green(color), Color.blue(color)),
            Color.TRANSPARENT,
        ),
        floatArrayOf(0.28f, 1f),
        Shader.TileMode.CLAMP,
    )

    private fun extractVividAccent(bitmap: Bitmap): Int {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return 0xFF38BDF8.toInt()
        val hsl = FloatArray(3)
        var bestColor = 0xFF38BDF8.toInt()
        var bestScore = -1f
        val stepX = max(1, w / 6)
        val stepY = max(1, h / 6)
        var y = stepY / 2
        while (y < h) {
            var x = stepX / 2
            while (x < w) {
                val c = bitmap.getPixel(x, y)
                ColorUtils.colorToHSL(c, hsl)
                val sat = hsl[1]
                val lum = hsl[2]
                val score = sat * (1f - abs(lum - 0.56f) * 1.4f)
                if (score > bestScore) {
                    bestScore = score
                    bestColor = c
                }
                x += stepX
            }
            y += stepY
        }
        ColorUtils.colorToHSL(bestColor, hsl)
        if (hsl[1] < 0.25f) {
            return 0xFF38BDF8.toInt()
        }
        hsl[1] = hsl[1].coerceIn(0.55f, 0.92f)
        hsl[2] = hsl[2].coerceIn(0.50f, 0.68f)
        return ColorUtils.HSLToColor(hsl)
    }

    private fun blendColor(@ColorInt from: Int, @ColorInt to: Int, ratio: Float): Int =
        ColorUtils.blendARGB(from, to, ratio.coerceIn(0f, 1f))

    private fun fract(v: Float): Float = v - kotlin.math.floor(v)

    companion object {
        private const val MAX_CACHED_ASSETS = 48
        private const val DRAG_TRAIL_CAP = 16
        private const val UNIT_SHADER_R = 64f
        private const val UNIT_STAR_R = 10f
        private const val SUB_LABEL_FOG = "✦ 未探索"
        private const val SUB_LABEL_SOUL = "★ 灵魂星域"
        private val RING_RADII = floatArrayOf(
            ConstellationPhysicsEngine.RING_1_RADIUS,
            ConstellationPhysicsEngine.RING_2_RADIUS,
            ConstellationPhysicsEngine.RING_3_RADIUS,
        )
    }
}
