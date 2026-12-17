package ceui.pixiv.ui.developer

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import ceui.lisa.R
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.motionEnabled
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import kotlin.math.hypot

/**
 * 可直接拖拽、抛甩与点击翻面的 3D Shaft 开发者工牌交互画布（基于 [GLSurfaceView] + OpenGL ES 2.0）。
 */
class LanyardSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : GLSurfaceView(context, attrs) {

    private val simLock = Any()
    private val physics = LanyardPhysics()
    private val renderer: LanyardGlRenderer
    private val touchSlopPx: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat().coerceAtLeast(16f)

    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var downTimeMs: Long = 0L
    private var pressWorldPoint: Vec3? = null
    private var isTapCandidate: Boolean = false

    init {
        val palette = V3Palette.from(context)
        val bgColor = ContextCompat.getColor(context, R.color.v3_bg)
        val accentColor = palette.primary

        setEGLContextClientVersion(2)
        setEGLConfigChooser(MultisampleEglConfigChooser())
        preserveEGLContextOnPause = true

        renderer = LanyardGlRenderer(
            context = context,
            physics = physics,
            simLock = simLock,
            isDarkTheme = palette.isDark,
            bgColor = bgColor,
            accentColor = accentColor,
            motionEnabledProvider = ::motionEnabled,
            onIdleStateChanged = { isCalm ->
                post {
                    renderMode = if (isCalm) RENDERMODE_WHEN_DIRTY else RENDERMODE_CONTINUOUSLY
                }
            },
        )
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    internal var cardFinish: LanyardFinish
        get() = renderer.finish
        set(value) {
            renderer.finish = value
            wake()
        }

    fun replayIntro() {
        renderer.requestReplayIntro()
        wake()
    }

    fun flipCard() {
        synchronized(simLock) {
            physics.flipCenter()
        }
        WitHaptics.springLift(this)
        wake()
    }

    override fun onPause() {
        if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
            finishGrab(allowFlip = false)
        }
        super.onPause()
    }

    override fun onResume() {
        renderer.markClockResetForWake()
        super.onResume()
    }

    private fun wake() {
        if (renderMode != RENDERMODE_CONTINUOUSLY) {
            renderer.markClockResetForWake()
            renderMode = RENDERMODE_CONTINUOUSLY
            requestRender()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val ndcX = (event.x / w) * 2f - 1f
                val ndcY = -((event.y / h) * 2f - 1f)
                val hit = synchronized(simLock) {
                    physics.beginGrab(ndcX, ndcY)
                }
                if (hit != null) {
                    activePointerId = event.getPointerId(0)
                    downX = event.x
                    downY = event.y
                    downTimeMs = SystemClock.uptimeMillis()
                    pressWorldPoint = hit.worldPoint
                    isTapCandidate = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    WitHaptics.selection(this)
                    wake()
                    return true
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return false
                val x = event.getX(idx)
                val y = event.getY(idx)
                if (isTapCandidate && hypot(x - downX, y - downY) > touchSlopPx) {
                    isTapCandidate = false
                }
                val ndcX = (x / w) * 2f - 1f
                val ndcY = -((y / h) * 2f - 1f)
                synchronized(simLock) {
                    physics.moveGrab(ndcX, ndcY)
                }
                wake()
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val upIndex = event.actionIndex
                if (event.getPointerId(upIndex) == activePointerId) {
                    finishGrab(allowFlip = false)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val elapsed = SystemClock.uptimeMillis() - downTimeMs
                val shouldFlip = isTapCandidate && elapsed < TAP_FLIP_MAX_MS
                finishGrab(allowFlip = shouldFlip)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                finishGrab(allowFlip = false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun finishGrab(allowFlip: Boolean) {
        val hitPoint = pressWorldPoint
        synchronized(simLock) {
            physics.endGrab(shouldFlip = allowFlip, pressWorldPoint = hitPoint)
        }
        if (allowFlip) {
            WitHaptics.springLift(this)
        }
        activePointerId = MotionEvent.INVALID_POINTER_ID
        pressWorldPoint = null
        isTapCandidate = false
        parent?.requestDisallowInterceptTouchEvent(false)
        wake()
    }

    /** 优先 4x MSAA 抗锯齿配置，不支持时无缝回落到标准 RGBA8888 + Depth16。 */
    private class MultisampleEglConfigChooser : EGLConfigChooser {
        override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
            val msaaAttribs = intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, 16,
                EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                EGL10.EGL_SAMPLE_BUFFERS, 1,
                EGL10.EGL_SAMPLES, 4,
                EGL10.EGL_NONE,
            )
            chooseFirst(egl, display, msaaAttribs)?.let { return it }

            val fallbackAttribs = intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, 16,
                EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                EGL10.EGL_NONE,
            )
            return chooseFirst(egl, display, fallbackAttribs)
                ?: throw IllegalStateException("No compatible EGLConfig found for LanyardSurfaceView")
        }

        private fun chooseFirst(egl: EGL10, display: EGLDisplay, attribs: IntArray): EGLConfig? {
            val count = IntArray(1)
            if (!egl.eglChooseConfig(display, attribs, null, 0, count) || count[0] <= 0) {
                return null
            }
            val configs = arrayOfNulls<EGLConfig>(count[0])
            if (!egl.eglChooseConfig(display, attribs, configs, count[0], count)) {
                return null
            }
            return configs.firstOrNull()
        }

        private companion object {
            private const val EGL_OPENGL_ES2_BIT = 4
        }
    }

    companion object {
        private const val TAP_FLIP_MAX_MS = 450L
    }
}
