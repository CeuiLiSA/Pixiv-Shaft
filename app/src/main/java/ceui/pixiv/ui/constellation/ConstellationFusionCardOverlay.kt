package ceui.pixiv.ui.constellation

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import ceui.lisa.R
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure deterministic math for the Cardcaptor Sakura / Clow-Card-inspired 3D Fusion Summoning ritual.
 */
internal object ClowCardRitualMath {
    const val SUMMON_DURATION_SEC = 1.06f
    const val IMPACT_TIME_SEC = 0.80f
    const val MIN_TAP_READY_SEC = 0.36f

    data class SummonPose(
        val scale: Float,
        val rotationYDeg: Float,
        val rotationZDeg: Float,
        val translationYFrac: Float,
        val flashAlpha: Float,
        val circleScale: Float,
        val circleAlpha: Float,
        val isSettled: Boolean,
    )

    /**
     * Returns true when a 3D card rotated by [rotationYDeg] around the Y-axis faces the viewer.
     */
    fun isFrontFaceVisible(rotationYDeg: Float): Boolean {
        val norm = ((rotationYDeg % 360f) + 360f) % 360f
        return norm < 90f || norm > 270f
    }

    fun evaluateSummonPose(elapsedSec: Float): SummonPose {
        val t = max(0f, elapsedSec)
        val p = (t / SUMMON_DURATION_SEC).coerceIn(0f, 1f)
        val inv = 1f - p
        val easeOutCubic = 1f - inv * inv * inv
        val easeOutQuint = 1f - inv.pow(5)

        // Heroic zoom with delicate collector-card overshoot
        val scale = if (p < 1f) {
            val c1 = 1.35f
            val c3 = c1 + 1f
            val u = p - 1f
            val back = 1f + c3 * u * u * u + c1 * u * u
            (0.08f + 0.92f * back).coerceAtLeast(0.06f)
        } else {
            1f
        }

        // Two full 360° 3D spins (Back -> Front -> Back -> Front) settling face-forward at 0°
        val rotationY = if (p < 1f) -720f * (1f - easeOutCubic) else 0f
        val rotationZ = if (p < 1f) -15f * (1f - easeOutQuint) else 0f
        val translationYFrac = if (p < 1f) 1f - easeOutCubic else 0f

        // Brief white-gold flash peak right as the card locks face-forward
        val flashAlpha = if (t >= IMPACT_TIME_SEC && t <= IMPACT_TIME_SEC + 0.42f) {
            val fp = (t - IMPACT_TIME_SEC) / 0.42f
            (1f - fp) * (1f - fp) * 0.72f
        } else {
            0f
        }

        val circleP = (t / 0.36f).coerceIn(0f, 1f)
        val circleEase = 1f - (1f - circleP).pow(3)
        val circleScale = 0.24f + 0.76f * circleEase
        val circleAlpha = circleEase

        return SummonPose(
            scale = scale,
            rotationYDeg = rotationY,
            rotationZDeg = rotationZ,
            translationYFrac = translationYFrac,
            flashAlpha = flashAlpha,
            circleScale = circleScale,
            circleAlpha = circleAlpha,
            isSettled = p >= 1f,
        )
    }
}

/**
 * Fullscreen theatrical **Clow-Card Dual-Star Fusion Summoning Overlay**.
 *
 * Plays a 120Hz golden astral magic circle + 3D multi-turn spinning tarot card materialization
 * when two constellation stars fuse. Tapping the revealed card opens the dual-tag fusion works
 * stream immediately while background fetching runs concurrently during the reveal animation.
 */
class ConstellationFusionCardOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Listener {
        fun onOpenFusionResults()
        fun onDismissOverlay()
    }

    var listener: Listener? = null

    private var glide: RequestManager? = null
    private val density = resources.displayMetrics.density
    private val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val magicStage = MagicCircleStageView(context)
    private val card3DHost = FrameLayout(context)
    private val cardBackView = ClowCardBackView(context)
    private val cardFrontContainer = FrameLayout(context)
    private val cardArtImage = ImageView(context)
    private val cardFrameOverlay = ClowCardFrontFrameView(context)
    private val cardTitleView: TextView
    private val cardMetaView: TextView
    private val cardCtaView: TextView
    private val dismissButton: TextView

    private var isActive = false
    private var isClosing = false
    private var animRunning = false
    private var startUptimeMs = 0L
    private var elapsedSec = 0f
    private var impactHapticFired = false
    private var activePairKey: String? = null
    private var loadedArtUrl: String? = null

    // Interactive 3D foil tilt state
    private var isTouchingCard = false
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var targetTiltX = 0f
    private var targetTiltY = 0f
    private var currentTiltX = 0f
    private var currentTiltY = 0f
    private var lastFrameMs = 0L
    private var lastVsyncMs = 0L
    private var smoothedVsyncMs = 16.6f
    private var idleSkipToggle = false

    private val frameRunnable = object : Runnable {
        override fun run() {
            if (!animRunning) return
            val now = SystemClock.uptimeMillis()
            if (lastVsyncMs > 0L) {
                val rawVsync = (now - lastVsyncMs).toFloat().coerceIn(4f, 34f)
                smoothedVsyncMs += (rawVsync - smoothedVsyncMs) * 0.25f
            }
            lastVsyncMs = now

            val needsHighHz = elapsedSec < ClowCardRitualMath.SUMMON_DURATION_SEC + 0.55f || isTouchingCard
            val isHighRefresh = smoothedVsyncMs < 11.5f
            val shouldDraw = if (needsHighHz || !isHighRefresh) {
                idleSkipToggle = false
                true
            } else {
                idleSkipToggle = !idleSkipToggle
                idleSkipToggle
            }

            if (shouldDraw) {
                val dt = if (lastFrameMs == 0L) 1f / 60f else ((now - lastFrameMs) / 1000f).coerceIn(0.001f, 0.05f)
                lastFrameMs = now
                elapsedSec = (now - startUptimeMs) / 1000f
                updateRitualFrame(dt)
            }
            postOnAnimation(this)
        }
    }

    init {
        isVisible = false
        isClickable = true
        isFocusable = true
        clipChildren = false
        clipToPadding = false

        // 1. Background Scrim + Rotating Golden Clow Magic Circle + Floating Starlight Motes
        addView(magicStage, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // Tapping outside the card dismisses smoothly
        setOnClickListener {
            if (isActive && !isClosing && elapsedSec >= ClowCardRitualMath.MIN_TAP_READY_SEC) {
                WitHaptics.tick(this)
                dismissAnimated(openResults = false)
            }
        }

        // 2. Centered 3D Card Container (tarot/Clow proportions ~ 262dp x 412dp)
        val screenW = resources.displayMetrics.widthPixels
        val cardW = min(context.dp(266), (screenW * 0.69f).roundToInt())
        val cardH = (cardW * 1.56f).roundToInt()

        card3DHost.apply {
            clipChildren = false
            clipToPadding = false
            cameraDistance = 14_500f * density
            isClickable = true
            isFocusable = true
        }

        // 2a. Ornate Crimson-Gold Clow Card Back
        cardBackView.apply {
            scaleX = -1f // Un-mirror when viewed at rotationY ≈ 180°
            clipToOutline = true
            outlineProvider = RoundedCardOutline(context.dpF(18f))
            isVisible = true
        }
        card3DHost.addView(cardBackView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 2b. Ornate Art-Nouveau Illustrated Card Front
        cardFrontContainer.apply {
            setBackgroundColor(0xFF0C1022.toInt())
            clipToOutline = true
            outlineProvider = RoundedCardOutline(context.dpF(18f))
            isVisible = false
        }

        // Full-bleed fused artwork window (upper 74% with soft fade into dark Clow nameplate)
        cardArtImage.apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF121833.toInt())
        }
        cardFrontContainer.addView(
            cardArtImage,
            LayoutParams(LayoutParams.MATCH_PARENT, (cardH * 0.74f).roundToInt()).apply {
                gravity = Gravity.TOP
            },
        )

        // Seamless bottom dark-cosmos vignette over lower edge of artwork
        val artScrim = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    0x000B0F20,
                    0x990B0F20.toInt(),
                    0xEE0B0F20.toInt(),
                    0xFF0A0E1E.toInt(),
                ),
            )
        }
        cardFrontContainer.addView(
            artScrim,
            LayoutParams(LayoutParams.MATCH_PARENT, (cardH * 0.56f).roundToInt()).apply {
                gravity = Gravity.BOTTOM
            },
        )

        // Top subtle vignette for the golden crest engraving
        val topScrim = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xB8080C1C.toInt(), 0x00080C1C),
            )
        }
        cardFrontContainer.addView(
            topScrim,
            LayoutParams(LayoutParams.MATCH_PARENT, context.dp(56)).apply {
                gravity = Gravity.TOP
            },
        )

        // Engraved Top Crest Label
        val crestLabel = context.label(
            context.getString(R.string.tag_constellation_card_crest),
            9.5f,
            700,
            0xFFFDE68A.toInt(),
        ).apply {
            letterSpacing = 0.14f
            gravity = Gravity.CENTER
            setShadowLayer(context.dpF(4f), 0f, context.dpF(1f), 0xCC000000.toInt())
        }
        cardFrontContainer.addView(
            crestLabel,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = context.dp(15)
            },
        )

        // Bottom Clow Nameplate + Telemetry + Golden CTA Pill
        val plaque = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(context.dp(18), context.dp(6), context.dp(18), context.dp(18))
        }

        cardTitleView = context.label("", 16f, 700, 0xFFFFFBEB.toInt()).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(context.dpF(2f), 1f)
            setShadowLayer(context.dpF(6f), 0f, context.dpF(1.5f), 0xDD000000.toInt())
        }
        plaque.addView(cardTitleView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        cardMetaView = context.label(
            context.getString(R.string.tag_constellation_card_summoning),
            11f,
            500,
            0xD9FDE68A.toInt(),
        ).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        plaque.addView(
            cardMetaView,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(5)
            },
        )

        cardCtaView = context.label(
            context.getString(R.string.tag_constellation_card_cta),
            12f,
            700,
            0xFF1F1403.toInt(),
        ).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(context.dp(16), context.dp(9), context.dp(16), context.dp(9))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xFFFEF08A.toInt(), 0xFFF59E0B.toInt(), 0xFFFDE68A.toInt()),
            ).apply {
                cornerRadius = context.dpF(999f)
                setStroke(context.dp(1), 0xCCFFFFFF.toInt())
            }
        }
        plaque.addView(
            cardCtaView,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(12)
            },
        )

        cardFrontContainer.addView(
            plaque,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM
            },
        )

        // Razor-sharp Art-Nouveau Gold Frame + Holographic Foil Sheen + Impact Flash on top of card front
        cardFrontContainer.addView(
            cardFrameOverlay,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        card3DHost.addView(cardFrontContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // Interactive 3D touch tilt + tap-to-open
        attachCardTouchHandler()

        val centerStack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        centerStack.addView(card3DHost, LinearLayout.LayoutParams(cardW, cardH))

        dismissButton = context.label(
            context.getString(R.string.tag_constellation_card_dismiss),
            12.5f,
            600,
            0xD9E2E8F0.toInt(),
        ).apply {
            setPadding(context.dp(20), context.dp(9), context.dp(20), context.dp(9))
            background = context.ripple(
                shape(context.dpF(999f), 0x8C0B1226.toInt(), 0x44FDE68A, context.hairlinePx()),
                shape(context.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            alpha = 0f
            pressScale(0.94f)
            setOnClickListener { v ->
                if (isActive && !isClosing) {
                    WitHaptics.tick(v)
                    dismissAnimated(openResults = false)
                }
            }
        }
        centerStack.addView(
            dismissButton,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(22)
            },
        )

        addView(
            centerStack,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER
            },
        )
    }

    fun attachGlide(requestManager: RequestManager) {
        glide = requestManager
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachCardTouchHandler() {
        card3DHost.setOnTouchListener { v, event ->
            if (!isActive || isClosing) return@setOnTouchListener true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isTouchingCard = true
                    touchDownX = event.x
                    touchDownY = event.y
                    updateInteractiveTilt(event.x, event.y, v.width, v.height)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    updateInteractiveTilt(event.x, event.y, v.width, v.height)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    isTouchingCard = false
                    targetTiltX = 0f
                    targetTiltY = 0f
                    val move = hypot(event.x - touchDownX, event.y - touchDownY)
                    if (move <= touchSlopPx * 1.5f && elapsedSec >= ClowCardRitualMath.MIN_TAP_READY_SEC) {
                        v.performClick()
                        WitHaptics.confirm(v)
                        dismissAnimated(openResults = true)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    isTouchingCard = false
                    targetTiltX = 0f
                    targetTiltY = 0f
                    true
                }
                else -> false
            }
        }
    }

    /**
     * Binds or updates the live [FusionFeedState] into the Clow Card reveal stage.
     * Starts the 3D spinning summon ritual on a new pair; updates hero artwork & work count smoothly
     * as results arrive from the network.
     */
    fun bindFusionState(state: FusionFeedState) {
        val pair = when (state) {
            is FusionFeedState.Loading -> state.pair
            is FusionFeedState.Ready -> state.pair
            is FusionFeedState.Empty -> state.pair
            is FusionFeedState.Error -> state.pair
            FusionFeedState.Idle -> {
                hideImmediately()
                return
            }
        }

        val pairKey = "${pair.starA.tag}|${pair.starB.tag}"
        if (isClosing && pairKey == activePairKey) return
        val isNewSummon = !isActive || pairKey != activePairKey
        activePairKey = pairKey

        cardTitleView.text = "${pair.starA.displayTitle} × ${pair.starB.displayTitle}"
        cardMetaView.text = when (state) {
            is FusionFeedState.Loading -> context.getString(R.string.tag_constellation_card_summoning)
            is FusionFeedState.Ready -> context.getString(
                R.string.tag_constellation_card_found,
                state.illusts.size,
            )
            is FusionFeedState.Empty -> context.getString(R.string.tag_constellation_fusion_zero)
            is FusionFeedState.Error -> context.getString(R.string.tag_constellation_error)
            FusionFeedState.Idle -> ""
        }

        // Prefer the #1 live dual-tag intersection artwork; pre-seed with Star A/B preview while fetching
        val heroArtUrl = when (state) {
            is FusionFeedState.Ready -> {
                val first = state.illusts.firstOrNull()
                first?.image_urls?.large?.takeIf { it.startsWith("https://") }
                    ?: first?.image_urls?.medium?.takeIf { it.startsWith("https://") }
                    ?: first?.image_urls?.square_medium?.takeIf { it.startsWith("https://") }
                    ?: pair.starA.primaryPreviewUrl
                    ?: pair.starB.primaryPreviewUrl
            }
            else -> pair.starA.primaryPreviewUrl ?: pair.starB.primaryPreviewUrl
        }
        if (heroArtUrl != null && heroArtUrl != loadedArtUrl) {
            loadedArtUrl = heroArtUrl
            glide?.load(GlideUtil.getUrl(heroArtUrl))
                ?.centerCrop()
                ?.transition(DrawableTransitionOptions.withCrossFade(280))
                ?.into(cardArtImage)
        }

        if (isNewSummon) {
            startSummonRitual()
        }
    }

    fun hideImmediately() {
        isActive = false
        isClosing = false
        activePairKey = null
        loadedArtUrl = null
        stopLoop()
        animate().cancel()
        card3DHost.animate().cancel()
        dismissButton.animate().cancel()
        isVisible = false
    }

    private fun startSummonRitual() {
        isActive = true
        isClosing = false
        impactHapticFired = false
        elapsedSec = 0f
        startUptimeMs = SystemClock.uptimeMillis()
        lastFrameMs = startUptimeMs
        targetTiltX = 0f
        targetTiltY = 0f
        currentTiltX = 0f
        currentTiltY = 0f

        animate().cancel()
        card3DHost.animate().cancel()
        dismissButton.animate().cancel()

        alpha = 1f
        dismissButton.alpha = 0f
        card3DHost.alpha = 1f
        isVisible = true

        magicStage.resetRitual()
        cardFrameOverlay.updateFrame(elapsedSec = 0f, flashAlpha = 0f, tiltBias = 0f)
        WitHaptics.thresholdActivate(this)
        updateRitualFrame(1f / 60f)
        startLoop()
    }

    private fun dismissAnimated(openResults: Boolean) {
        if (isClosing) return
        isClosing = true
        stopLoop()
        val endScale = if (openResults) 1.14f else 0.86f
        val duration = if (openResults) 190L else 210L
        card3DHost.animate()
            .scaleX(endScale)
            .scaleY(endScale)
            .alpha(0f)
            .setDuration(duration)
            .start()
        animate()
            .alpha(0f)
            .setDuration(duration)
            .withEndAction {
                isActive = false
                isClosing = false
                activePairKey = null
                loadedArtUrl = null
                isVisible = false
                alpha = 1f
                card3DHost.alpha = 1f
                if (openResults) {
                    listener?.onOpenFusionResults()
                } else {
                    listener?.onDismissOverlay()
                }
            }
            .start()
    }

    private fun updateInteractiveTilt(x: Float, y: Float, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val nx = ((x / w) * 2f - 1f).coerceIn(-1f, 1f)
        val ny = ((y / h) * 2f - 1f).coerceIn(-1f, 1f)
        targetTiltY = nx * 11f
        targetTiltX = -ny * 9f
    }

    private fun updateRitualFrame(dt: Float) {
        val pose = ClowCardRitualMath.evaluateSummonPose(elapsedSec)

        if (!impactHapticFired && elapsedSec >= ClowCardRitualMath.IMPACT_TIME_SEC) {
            impactHapticFired = true
            WitHaptics.confirm(card3DHost)
            magicStage.triggerImpactBurst()
        }

        val tiltLerp = min(1f, dt * 12f)
        currentTiltX += (targetTiltX - currentTiltX) * tiltLerp
        currentTiltY += (targetTiltY - currentTiltY) * tiltLerp

        val idleTime = max(0f, elapsedSec - ClowCardRitualMath.SUMMON_DURATION_SEC)
        val idleLevitatePx = if (pose.isSettled) sin(idleTime * 2.1f) * context.dpF(5.5f) else 0f
        val idleRotY = if (pose.isSettled && !isTouchingCard) sin(idleTime * 1.15f) * 4.2f else 0f
        val idleRotX = if (pose.isSettled && !isTouchingCard) cos(idleTime * 0.9f) * 2.6f else 0f

        val finalRotY = pose.rotationYDeg + idleRotY + currentTiltY
        val finalRotX = idleRotX + currentTiltX

        card3DHost.scaleX = pose.scale
        card3DHost.scaleY = pose.scale
        card3DHost.rotationY = finalRotY
        card3DHost.rotationX = finalRotX
        card3DHost.rotation = pose.rotationZDeg
        card3DHost.translationY = pose.translationYFrac * context.dpF(74f) + idleLevitatePx

        val showFront = ClowCardRitualMath.isFrontFaceVisible(finalRotY)
        if (cardFrontContainer.isVisible != showFront) {
            cardFrontContainer.isVisible = showFront
            cardBackView.isVisible = !showFront
        }

        // Smoothly reveal dismiss button once card settles
        if (elapsedSec > 0.85f && dismissButton.alpha < 1f) {
            dismissButton.alpha = ((elapsedSec - 0.85f) / 0.30f).coerceIn(0f, 1f)
        }

        cardFrameOverlay.updateFrame(
            elapsedSec = elapsedSec,
            flashAlpha = pose.flashAlpha,
            tiltBias = (finalRotY / 16f).coerceIn(-1f, 1f),
        )
        magicStage.updateFrame(
            dt = dt,
            elapsedSec = elapsedSec,
            circleScale = pose.circleScale,
            circleAlpha = pose.circleAlpha,
        )
    }

    private fun startLoop() {
        if (animRunning) return
        animRunning = true
        lastFrameMs = SystemClock.uptimeMillis()
        lastVsyncMs = 0L
        idleSkipToggle = false
        postOnAnimation(frameRunnable)
    }

    private fun stopLoop() {
        animRunning = false
        removeCallbacks(frameRunnable)
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        animate().cancel()
        card3DHost.animate().cancel()
        dismissButton.animate().cancel()
        super.onDetachedFromWindow()
    }

    private class RoundedCardOutline(private val radiusPx: Float) : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }

    /**
     * Fullscreen cosmic scrim + Cardcaptor-Sakura-inspired rotating golden magic circle +
     * impact shockwave + drifting starlight motes. Zero per-frame allocations in [onDraw].
     */
    private class MagicCircleStageView(context: Context) : View(context) {

        private class Mote(
            var x: Float = 0f,
            var y: Float = 0f,
            var vx: Float = 0f,
            var vy: Float = 0f,
            var radius: Float = 2f,
            var phase: Float = 0f,
            var alpha: Float = 0f,
            var isStar: Boolean = false,
            var color: Int = 0xFFFDE68A.toInt(),
        )

        private val density = resources.displayMetrics.density
        private var elapsedSec = 0f
        private var circleScale = 0.24f
        private var circleAlpha = 0f
        private var burstAgeSec = -1f

        private val motes = Array(52) { Mote() }
        private var motesInitialized = false

        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                0f,
                0f,
                CANONICAL_R,
                intArrayOf(0xD90E1028.toInt(), 0xEB050814.toInt()),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                0f,
                0f,
                CANONICAL_R,
                intArrayOf(0xB8FEF08A.toInt(), 0x5CF59E0B, Color.TRANSPARENT),
                floatArrayOf(0f, 0.42f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        private val goldRayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = RadialGradient(
                0f,
                0f,
                CANONICAL_R,
                intArrayOf(0x70FEF9C3, 0x33FDE047, Color.TRANSPARENT),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        private val violetRayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = RadialGradient(
                0f,
                0f,
                CANONICAL_R,
                intArrayOf(0x4D7DD3FC, 0x26A855F7, Color.TRANSPARENT),
                floatArrayOf(0f, 0.50f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        private val flarePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = LinearGradient(
                -CANONICAL_R,
                0f,
                CANONICAL_R,
                0f,
                intArrayOf(
                    Color.TRANSPARENT,
                    0x557DD3FC,
                    0xFFFFFBEB.toInt(),
                    0x55FDE047,
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.30f, 0.5f, 0.70f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        private val gatherPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val goldStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val goldFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val shockwavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val motePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        private val flareRect = RectF()

        // All complex vector paths built ONCE at canonical radius = CANONICAL_R (zero rebuilds per frame!)
        private val godRayPath = Path().apply {
            val rayCount = 12
            val halfSpan = (PI.toFloat() / rayCount) * 0.34f
            for (k in 0 until rayCount) {
                val a = k * (2f * PI.toFloat() / rayCount)
                val len = if (k % 2 == 0) CANONICAL_R else CANONICAL_R * 0.78f
                moveTo(0f, 0f)
                lineTo(cos(a - halfSpan) * len, sin(a - halfSpan) * len)
                lineTo(cos(a + halfSpan) * len, sin(a + halfSpan) * len)
                close()
            }
        }
        private val hexPath = Path().apply {
            for (tri in 0..1) {
                val startAngle = if (tri == 0) -PI.toFloat() / 2f else PI.toFloat() / 2f
                for (v in 0 until 3) {
                    val a = startAngle + v * (2f * PI.toFloat() / 3f)
                    val x = cos(a) * CANONICAL_R
                    val y = sin(a) * CANONICAL_R
                    if (v == 0) moveTo(x, y) else lineTo(x, y)
                }
                close()
            }
            val sqR = CANONICAL_R * 0.72f
            for (v in 0 until 4) {
                val a = (PI.toFloat() / 4f) + v * (PI.toFloat() / 2f)
                val x = cos(a) * sqR
                val y = sin(a) * sqR
                if (v == 0) moveTo(x, y) else lineTo(x, y)
            }
            close()
        }
        private val unitStarPath = Path().apply {
            val r = UNIT_STAR_R
            val inner = r * 0.28f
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

        fun resetRitual() {
            elapsedSec = 0f
            circleScale = 0.24f
            circleAlpha = 0f
            burstAgeSec = -1f
            motesInitialized = false
            invalidate()
        }

        fun triggerImpactBurst() {
            burstAgeSec = 0f
            val cx = width * 0.5f
            val cy = height * 0.48f
            for (i in motes.indices) {
                val m = motes[i]
                val frac = i.toFloat() / motes.size.toFloat()
                val angle = frac * (2f * PI.toFloat()) + sin(i * 2.1f) * 0.18f
                val speed = (120f + ((i * 47) % 190)) * density
                m.x = cx + cos(angle) * 28f * density
                m.y = cy + sin(angle) * 28f * density
                m.vx = cos(angle) * speed
                m.vy = sin(angle) * speed - 24f * density
                m.radius = (1.8f + ((i * 17) % 5) * 0.65f) * density
                m.phase = i * 0.73f
                m.alpha = 1f
                m.isStar = i % 3 == 0
                m.color = when (i % 4) {
                    0 -> 0xFFFFFBEB.toInt()
                    1 -> 0xFFFDE68A.toInt()
                    2 -> 0xFFFBCFE8.toInt() // delicate sakura-blossom gold tint
                    else -> 0xFFBAE6FD.toInt()
                }
            }
            motesInitialized = true
        }

        fun updateFrame(dt: Float, elapsedSec: Float, circleScale: Float, circleAlpha: Float) {
            this.elapsedSec = elapsedSec
            this.circleScale = circleScale
            this.circleAlpha = circleAlpha
            if (burstAgeSec >= 0f) {
                burstAgeSec += dt
            }
            if (motesInitialized) {
                val drag = (1f - min(1f, dt * 2.4f)).coerceAtLeast(0.7f)
                val w = width.toFloat().coerceAtLeast(1f)
                val h = height.toFloat().coerceAtLeast(1f)
                for (i in motes.indices) {
                    val m = motes[i]
                    m.vx *= drag
                    m.vy = m.vy * drag - 10f * density * dt
                    m.x += m.vx * dt + sin(elapsedSec * 1.8f + m.phase) * 14f * density * dt
                    m.y += m.vy * dt
                    if (m.y < -24f * density) m.y = h + 16f * density
                    if (m.x < -24f * density) m.x = w + 16f * density
                    if (m.x > w + 24f * density) m.x = -16f * density
                }
            }
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w * 0.5f
            val cy = h * 0.47f

            // 1. Deep Cosmic Radial Scrim (immutable shader + Canvas transform — zero native SkShader churn!)
            val scrimS = (max(w, h) * 0.78f) / CANONICAL_R
            scrimPaint.alpha = (circleAlpha * 240f).roundToInt().coerceIn(0, 255)
            canvas.save()
            canvas.translate(cx, cy)
            canvas.scale(scrimS, scrimS)
            canvas.drawRect(-w / scrimS, -h / scrimS, w / scrimS, h / scrimS, scrimPaint)
            canvas.restore()

            // 2. Radiant Golden Halo + Rotating Genshin 5-Star Sunburst God-Rays Behind Card
            val haloS = (min(w, h) * 0.56f * circleScale * (1f + 0.04f * sin(elapsedSec * 2.4f))) / CANONICAL_R
            if (haloS > 0.02f) {
                glowPaint.alpha = (circleAlpha * 185f).roundToInt().coerceIn(0, 255)
                canvas.save()
                canvas.translate(cx, cy)
                canvas.scale(haloS, haloS)
                canvas.drawCircle(0f, 0f, CANONICAL_R, glowPaint)
                canvas.restore()
            }

            val rayS = (max(w, h) * 0.56f * circleScale) / CANONICAL_R
            if (rayS > 0.1f && circleAlpha > 0.01f) {
                goldRayPaint.alpha = (circleAlpha * (160f + 50f * sin(elapsedSec * 2.1f))).roundToInt().coerceIn(0, 235)
                canvas.save()
                canvas.translate(cx, cy)
                canvas.rotate(elapsedSec * 7.5f)
                canvas.scale(rayS, rayS)
                canvas.drawPath(godRayPath, goldRayPaint)
                canvas.restore()

                // Secondary counter-rotating cyan-violet prism rays (Genshin/WuWa layered aura)
                violetRayPaint.alpha = (circleAlpha * 115f).roundToInt().coerceIn(0, 180)
                canvas.save()
                canvas.translate(cx, cy)
                canvas.rotate(-elapsedSec * 5.2f + 15f)
                canvas.scale(rayS, rayS)
                canvas.drawPath(godRayPath, violetRayPaint)
                canvas.restore()
            }

            // 2b. Pre-Impact Converging 5-Star Wish Light Streams rushing into the summon circle
            if (elapsedSec < ClowCardRitualMath.IMPACT_TIME_SEC) {
                val gp = (elapsedSec / ClowCardRitualMath.IMPACT_TIME_SEC).coerceIn(0f, 1f)
                val maxR = max(w, h) * 0.62f
                val alpha = (sin(gp * PI.toFloat()) * 210f).roundToInt().coerceIn(0, 240)
                for (k in 0 until 18) {
                    val ang = k * (2f * PI.toFloat() / 18f) + elapsedSec * 0.45f
                    val phase = (gp * 1.45f + (k % 5) * 0.14f).coerceIn(0f, 1f)
                    val rHead = maxR * (1f - phase * 0.88f)
                    val rTail = rHead + maxR * 0.19f * (1f - phase * 0.5f)
                    val c = cos(ang)
                    val s = sin(ang)
                    gatherPaint.strokeWidth = (if (k % 2 == 0) 2.2f else 1.4f) * density
                    gatherPaint.color = if (k % 2 == 0) {
                        Color.argb(alpha, 254, 240, 138)
                    } else {
                        Color.argb((alpha * 0.85f).roundToInt(), 125, 211, 252)
                    }
                    canvas.drawLine(cx + c * rHead, cy + s * rHead, cx + c * rTail, cy + s * rTail, gatherPaint)
                }
            }

            // 3. Clow-Style Golden Astral Magic Circle
            val baseR = min(w, h) * 0.44f * circleScale
            if (baseR > 12f && circleAlpha > 0.01f) {
                drawMagicCircle(canvas, cx, cy, baseR, circleAlpha)
            }

            // 4. Triple-Layer Expanding Harmonic Shockwaves + WuWa Diamond Echo + Full-Width Prism Flare
            if (burstAgeSec in 0f..0.88f) {
                val p = (burstAgeSec / 0.78f).coerceIn(0f, 1f)
                val eased = 1f - (1f - p).pow(3)
                val swR = (54f + 335f * eased) * density
                val swAlpha = ((1f - p) * (1f - p) * 245f).roundToInt().coerceIn(0, 255)
                shockwavePaint.strokeWidth = (4.5f * (1f - p * 0.65f)) * density
                shockwavePaint.color = Color.argb(swAlpha, 254, 240, 138)
                canvas.drawCircle(cx, cy, swR, shockwavePaint)

                // WuWa 45-degree rotated golden diamond echo wave
                val diaR = (42f + 260f * eased) * density
                shockwavePaint.strokeWidth = (2.0f * (1f - p * 0.6f)) * density
                shockwavePaint.color = Color.argb((swAlpha * 0.75f).roundToInt(), 254, 249, 195)
                canvas.save()
                canvas.translate(cx, cy)
                canvas.rotate(45f + p * 18f)
                flareRect.set(-diaR, -diaR, diaR, diaR)
                canvas.drawRect(flareRect, shockwavePaint)
                canvas.restore()

                // Secondary delayed cyan-white WuWa harmonic sonic ring
                if (burstAgeSec > 0.08f) {
                    val p2 = ((burstAgeSec - 0.08f) / 0.70f).coerceIn(0f, 1f)
                    val e2 = 1f - (1f - p2).pow(3)
                    val swR2 = (40f + 275f * e2) * density
                    val swAlpha2 = ((1f - p2) * (1f - p2) * 195f).roundToInt().coerceIn(0, 255)
                    shockwavePaint.strokeWidth = (2.2f * (1f - p2 * 0.6f)) * density
                    shockwavePaint.color = Color.argb(swAlpha2, 186, 230, 253)
                    canvas.drawCircle(cx, cy, swR2, shockwavePaint)
                }

                // Blazing horizontal 5-star Genshin/WuWa anamorphic lens-flare streak at impact peak
                if (burstAgeSec < 0.56f) {
                    val fp = burstAgeSec / 0.56f
                    val fEnv = (1f - fp) * (1f - fp)
                    val halfW = w * (0.48f + 0.14f * fp)
                    val halfH = (11f * fEnv + 1.8f) * density
                    val sx = (halfW / CANONICAL_R).coerceAtLeast(0.05f)
                    flarePaint.alpha = (fEnv * 245f).roundToInt().coerceIn(0, 255)
                    flareRect.set(-CANONICAL_R, -halfH, CANONICAL_R, halfH)
                    canvas.save()
                    canvas.translate(cx, cy)
                    canvas.scale(sx, 1f)
                    canvas.drawOval(flareRect, flarePaint)
                    canvas.restore()
                }
            }

            // 5. Floating Golden Starlight & Sakura-Gold Motes
            if (motesInitialized) {
                for (i in motes.indices) {
                    val m = motes[i]
                    val twinkle = 0.48f + 0.52f * sin(elapsedSec * 3.6f + m.phase)
                    val a = (m.alpha * twinkle * 230f).roundToInt().coerceIn(0, 255)
                    motePaint.color = Color.argb(a, Color.red(m.color), Color.green(m.color), Color.blue(m.color))
                    if (m.isStar) {
                        drawFourPointStar(canvas, m.x, m.y, m.radius * 2.1f, motePaint)
                    } else {
                        canvas.drawCircle(m.x, m.y, m.radius, motePaint)
                    }
                }
            }
        }

        private fun drawMagicCircle(canvas: Canvas, cx: Float, cy: Float, radius: Float, alphaFrac: Float) {
            val aMain = (alphaFrac * 175f).roundToInt().coerceIn(0, 255)
            val aSoft = (alphaFrac * 105f).roundToInt().coerceIn(0, 255)

            // Outer clockwise zodiac ring
            canvas.save()
            canvas.rotate(elapsedSec * 14f, cx, cy)
            goldStrokePaint.color = Color.argb(aMain, 253, 230, 138)
            goldStrokePaint.strokeWidth = 1.6f * density
            canvas.drawCircle(cx, cy, radius, goldStrokePaint)

            val innerRingR = radius * 0.87f
            goldStrokePaint.color = Color.argb(aSoft, 245, 158, 11)
            goldStrokePaint.strokeWidth = 1.1f * density
            canvas.drawCircle(cx, cy, innerRingR, goldStrokePaint)

            // 12 zodiac divisions + alternating tiny stars and gold orbs between rings
            val midRingR = (radius + innerRingR) * 0.5f
            goldFillPaint.color = Color.argb(aMain, 254, 240, 138)
            for (k in 0 until 12) {
                val a = k * (PI.toFloat() / 6f)
                val cosA = cos(a)
                val sinA = sin(a)
                canvas.drawLine(
                    cx + cosA * innerRingR,
                    cy + sinA * innerRingR,
                    cx + cosA * radius,
                    cy + sinA * radius,
                    goldStrokePaint,
                )
                val midA = a + (PI.toFloat() / 12f)
                val gx = cx + cos(midA) * midRingR
                val gy = cy + sin(midA) * midRingR
                if (k % 2 == 0) {
                    drawFourPointStar(canvas, gx, gy, 4.2f * density, goldFillPaint)
                } else {
                    canvas.drawCircle(gx, gy, 2.2f * density, goldFillPaint)
                }
            }
            canvas.restore()

            // Counter-rotating inscribed 8-point celestial star (pre-built hexPath scaled via Canvas!)
            val starR = radius * 0.84f
            val hexScale = (starR / CANONICAL_R).coerceAtLeast(0.05f)
            canvas.save()
            canvas.translate(cx, cy)
            canvas.rotate(-elapsedSec * 9f)
            canvas.save()
            canvas.scale(hexScale, hexScale)
            goldStrokePaint.color = Color.argb(aMain, 253, 224, 71)
            goldStrokePaint.strokeWidth = (1.35f * density) / hexScale
            canvas.drawPath(hexPath, goldStrokePaint)
            canvas.restore()

            // Inner 24 sunbeams
            val sunInner = starR * 0.36f
            val sunOuter = starR * 0.52f
            goldStrokePaint.color = Color.argb(aSoft, 254, 243, 199)
            goldStrokePaint.strokeWidth = 1.0f * density
            for (k in 0 until 24) {
                val a = k * (PI.toFloat() / 12f)
                val rEnd = if (k % 2 == 0) sunOuter else sunOuter * 0.86f
                canvas.drawLine(cos(a) * sunInner, sin(a) * sunInner, cos(a) * rEnd, sin(a) * rEnd, goldStrokePaint)
            }
            canvas.drawCircle(0f, 0f, sunInner, goldStrokePaint)
            canvas.restore()
        }

        private fun drawFourPointStar(canvas: Canvas, cx: Float, cy: Float, r: Float, paint: Paint) {
            if (r <= 0.4f) return
            val s = r / UNIT_STAR_R
            canvas.save()
            canvas.translate(cx, cy)
            canvas.scale(s, s)
            canvas.drawPath(unitStarPath, paint)
            canvas.restore()
        }
    }

    /**
     * Ornate crimson-and-gold Clow Card reverse face visible during the 3D spinning materialization.
     */
    private class ClowCardBackView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val goldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val goldFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val rect = RectF()
        private val starPath = Path()
        private var cachedW = 0
        private var cachedH = 0

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            if (width != cachedW || height != cachedH) {
                cachedW = width
                cachedH = height
                bgPaint.shader = LinearGradient(
                    0f,
                    0f,
                    w,
                    h,
                    intArrayOf(0xFF541028.toInt(), 0xFF280A23.toInt(), 0xFF140921.toInt()),
                    floatArrayOf(0f, 0.52f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }

            // Card base fill
            canvas.drawRect(0f, 0f, w, h, bgPaint)

            // Double engraved gold Art-Nouveau border
            val pad1 = 7f * density
            val pad2 = 13f * density
            goldPaint.color = 0xFFFDE68A.toInt()
            goldPaint.strokeWidth = 2.0f * density
            rect.set(pad1, pad1, w - pad1, h - pad1)
            canvas.drawRoundRect(rect, 13f * density, 13f * density, goldPaint)

            goldPaint.color = 0xB8F59E0B.toInt()
            goldPaint.strokeWidth = 1.0f * density
            rect.set(pad2, pad2, w - pad2, h - pad2)
            canvas.drawRoundRect(rect, 9f * density, 9f * density, goldPaint)

            // Vertical celestial spear axis + top & bottom diamonds
            val cx = w * 0.5f
            val cy = h * 0.5f
            goldPaint.color = 0x88FDE68A.toInt()
            canvas.drawLine(cx, pad2 + 12f * density, cx, h - pad2 - 12f * density, goldPaint)

            // Radiant Central Clow Sun & Star Seal
            val sealR = w * 0.27f
            goldPaint.color = 0xFFFDE68A.toInt()
            goldPaint.strokeWidth = 1.8f * density
            canvas.drawCircle(cx, cy, sealR, goldPaint)
            goldPaint.strokeWidth = 1.0f * density
            canvas.drawCircle(cx, cy, sealR * 0.78f, goldPaint)

            // 16 sunburst rays around central seal
            for (k in 0 until 16) {
                val a = k * (PI.toFloat() / 8f)
                val rOut = if (k % 2 == 0) sealR * 1.32f else sealR * 1.15f
                canvas.drawLine(
                    cx + cos(a) * sealR,
                    cy + sin(a) * sealR,
                    cx + cos(a) * rOut,
                    cy + sin(a) * rOut,
                    goldPaint,
                )
            }

            // Central 8-point star crest
            goldFillPaint.color = 0xFFFEF08A.toInt()
            drawStar(canvas, cx, cy, sealR * 0.54f)

            // Top & bottom crescent moons on vertical axis
            val moonOffset = h * 0.30f
            drawStar(canvas, cx, cy - moonOffset, 9f * density)
            drawStar(canvas, cx, cy + moonOffset, 9f * density)

            // Four corner medallions
            val cornerOff = 23f * density
            drawStar(canvas, cornerOff, cornerOff, 6f * density)
            drawStar(canvas, w - cornerOff, cornerOff, 6f * density)
            drawStar(canvas, cornerOff, h - cornerOff, 6f * density)
            drawStar(canvas, w - cornerOff, h - cornerOff, 6f * density)
        }

        private fun drawStar(canvas: Canvas, cx: Float, cy: Float, r: Float) {
            val inner = r * 0.28f
            starPath.reset()
            starPath.moveTo(cx, cy - r)
            starPath.lineTo(cx + inner, cy - inner)
            starPath.lineTo(cx + r, cy)
            starPath.lineTo(cx + inner, cy + inner)
            starPath.lineTo(cx, cy + r)
            starPath.lineTo(cx - inner, cy + inner)
            starPath.lineTo(cx - r, cy)
            starPath.lineTo(cx - inner, cy - inner)
            starPath.close()
            canvas.drawPath(starPath, goldFillPaint)
        }
    }

    /**
     * Art-Nouveau champagne-gold double frame, celestial arch, sweeping holographic foil sheen,
     * and summon impact flash drawn crisp over the Clow Card front. Zero allocations in [onDraw].
     */
    private class ClowCardFrontFrameView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private var elapsedSec = 0f
        private var flashAlpha = 0f
        private var tiltBias = 0f

        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val accentFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                -50f,
                -50f,
                50f,
                50f,
                intArrayOf(
                    Color.TRANSPARENT,
                    0x2A7DD3FC,
                    0x6EFFFBEB,
                    0x36F9A8D4,
                    0x28FDE68A,
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.28f, 0.48f, 0.64f, 0.80f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFFFFFBEB.toInt()
        }

        private val rect = RectF()
        private val archPath = Path()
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
        private var cachedW = 0
        private var cachedH = 0
        private var metallicGoldShader: LinearGradient? = null

        fun updateFrame(elapsedSec: Float, flashAlpha: Float, tiltBias: Float) {
            this.elapsedSec = elapsedSec
            this.flashAlpha = flashAlpha
            this.tiltBias = tiltBias
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            if (width != cachedW || height != cachedH) {
                cachedW = width
                cachedH = height
                metallicGoldShader = LinearGradient(
                    0f,
                    0f,
                    w,
                    h,
                    intArrayOf(
                        0xFFFEF08A.toInt(),
                        0xFFD97706.toInt(),
                        0xFFFDE68A.toInt(),
                        0xFFB45309.toInt(),
                        0xFFFEF9C3.toInt(),
                    ),
                    floatArrayOf(0f, 0.28f, 0.54f, 0.78f, 1f),
                    Shader.TileMode.CLAMP,
                )
                rebuildArchPath(w, h)
            }

            // 1. Diagonal Iridescent Holographic Foil Sheen (Canvas transform — zero setLocalMatrix churn!)
            val cycle = ((elapsedSec * 0.36f) + tiltBias * 0.18f) % 1.45f
            val sweepPos = (cycle - 0.25f) * (w + h)
            val sheenScale = (w * 0.68f) / 100f
            canvas.save()
            canvas.clipRect(0f, 0f, w, h)
            canvas.translate(sweepPos * 0.65f, sweepPos * 0.55f)
            canvas.scale(sheenScale, sheenScale)
            canvas.drawRect(-140f, -140f, 140f, 140f, sheenPaint)
            canvas.restore()

            // 2. Outer Beveled Metallic Gold Border
            val padOuter = 5.5f * density
            val padInner = 10.5f * density
            borderPaint.shader = metallicGoldShader
            borderPaint.strokeWidth = 2.4f * density
            rect.set(padOuter, padOuter, w - padOuter, h - padOuter)
            canvas.drawRoundRect(rect, 14f * density, 14f * density, borderPaint)

            // 3. Inner Delicate Gold Filigree Border & Celestial Top Arch
            borderPaint.strokeWidth = 1.05f * density
            rect.set(padInner, padInner, w - padInner, h - padInner)
            canvas.drawRoundRect(rect, 10f * density, 10f * density, borderPaint)
            canvas.drawPath(archPath, borderPaint)

            // 4. Corner Star Medallions with Living Crystal Twinkle + Nameplate Divider Star
            borderPaint.shader = null
            val cOff = 17.5f * density
            val twA = 0.72f + 0.28f * sin(elapsedSec * 3.4f)
            val twB = 0.72f + 0.28f * sin(elapsedSec * 3.4f + 1.9f)
            accentFillPaint.color = Color.argb((twA * 255f).roundToInt().coerceIn(140, 255), 254, 249, 195)
            drawStar(canvas, cOff, cOff, (4.8f + 1.8f * twA) * density)
            drawStar(canvas, w - cOff, h - cOff, (4.8f + 1.8f * twA) * density)
            accentFillPaint.color = Color.argb((twB * 255f).roundToInt().coerceIn(140, 255), 254, 240, 138)
            drawStar(canvas, w - cOff, cOff, (4.8f + 1.8f * twB) * density)
            drawStar(canvas, cOff, h - cOff, (4.8f + 1.8f * twB) * density)

            val divY = h * 0.655f
            borderPaint.color = 0x66FDE68A
            borderPaint.strokeWidth = 0.9f * density
            canvas.drawLine(padInner + 14f * density, divY, w * 0.5f - 14f * density, divY, borderPaint)
            canvas.drawLine(w * 0.5f + 14f * density, divY, w - padInner - 14f * density, divY, borderPaint)
            drawStar(canvas, w * 0.5f, divY, 5.2f * density)

            // 5. Summon Impact White-Gold Prismatic Flash
            if (flashAlpha > 0.01f) {
                flashPaint.alpha = (flashAlpha * 255f).roundToInt().coerceIn(0, 255)
                canvas.drawRect(0f, 0f, w, h, flashPaint)
            }
        }

        private fun rebuildArchPath(w: Float, h: Float) {
            archPath.reset()
            val inset = 15f * density
            val archTop = 34f * density
            val archShoulder = 66f * density
            val archBottom = h * 0.64f
            archPath.moveTo(inset, archBottom)
            archPath.lineTo(inset, archShoulder)
            archPath.quadTo(inset, archTop, w * 0.5f, archTop)
            archPath.quadTo(w - inset, archTop, w - inset, archShoulder)
            archPath.lineTo(w - inset, archBottom)
        }

        private fun drawStar(canvas: Canvas, cx: Float, cy: Float, r: Float) {
            if (r <= 0.4f) return
            val s = r / UNIT_STAR_R
            canvas.save()
            canvas.translate(cx, cy)
            canvas.scale(s, s)
            canvas.drawPath(unitStarPath, accentFillPaint)
            canvas.restore()
        }
    }

    companion object {
        private const val CANONICAL_R = 100f
        private const val UNIT_STAR_R = 10f
    }
}
