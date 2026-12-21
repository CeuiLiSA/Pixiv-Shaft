package ceui.pixiv.ui.common

import android.graphics.Rect
import android.os.Build
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import ceui.lisa.BuildConfig
import ceui.lisa.R
import com.bumptech.glide.load.DataSource
import timber.log.Timber

internal class FeedImageDisplayTrace private constructor(private val view: View) :
    View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {
    private val bounds = Rect()
    private val boundAtNs = System.nanoTime()
    val id = "${boundAtNs.toString(36)}-${System.identityHashCode(view).toString(36)}"
    private var observer: ViewTreeObserver? = null
    private var commitCallback: Runnable? = null
    private var visibleAtNs: Long? = null
    private var readyAtNs: Long? = null
    private var readyFrameAtNs: Long? = null
    private var dataSource: DataSource? = null
    private var finished = false

    init {
        view.addOnAttachStateChangeListener(this)
        if (view.isAttachedToWindow) onViewAttachedToWindow(view)
    }

    fun resourceReady(source: DataSource) {
        if (finished) return
        dataSource = source
        readyAtNs = System.nanoTime()
    }

    fun loadFailed() {
        finish("load_failed")
    }

    override fun onViewAttachedToWindow(v: View) {
        observer = v.viewTreeObserver.also { it.addOnPreDrawListener(this) }
    }

    override fun onViewDetachedFromWindow(v: View) {
        if (visibleAtNs != null) {
            finish("detached")
        } else {
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            observer = null
        }
    }

    override fun onPreDraw(): Boolean {
        val visible = view.isShown && view.windowVisibility == View.VISIBLE && view.alpha > 0f &&
            view.getGlobalVisibleRect(bounds)
        if (!visible) {
            if (visibleAtNs != null) finish("left_viewport")
            return true
        }

        val nowNs = System.nanoTime()
        if (visibleAtNs == null) visibleAtNs = nowNs
        if (readyAtNs == null || readyFrameAtNs != null) return true

        readyFrameAtNs = nowNs
        val drawObserver = observer
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && view.isHardwareAccelerated && drawObserver != null) {
            val callback = Runnable {
                val submittedNs = System.nanoTime()
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    finish("frame_submitted", submittedNs)
                } else {
                    view.post { finish("frame_submitted", submittedNs) }
                }
            }
            commitCallback = callback
            drawObserver.removeOnPreDrawListener(this)
            drawObserver.registerFrameCommitCallback(callback)
        } else {
            finish("ready_pre_draw")
        }
        return true
    }

    private fun finish(result: String, submittedAtNs: Long? = null) {
        if (finished) return
        finished = true
        observer?.takeIf { it.isAlive }?.let { currentObserver ->
            currentObserver.removeOnPreDrawListener(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                commitCallback?.let(currentObserver::unregisterFrameCommitCallback)
            }
        }
        observer = null
        commitCallback = null
        view.removeOnAttachStateChangeListener(this)
        if (view.getTag(R.id.tag_feed_image_display_trace) === this) {
            view.setTag(R.id.tag_feed_image_display_trace, null)
        }
        val visibleToFrame = visibleAtNs?.let { visible ->
            (submittedAtNs ?: readyFrameAtNs)?.let { (it - visible) / 1_000_000 }
        }
        Timber.tag("PixivImageDisplay").d(
            "trace=$id result=$result source=${dataSource ?: "-"} " +
                "bindAtMs=${millis(boundAtNs)} visibleAtMs=${millis(visibleAtNs)} " +
                "readyAtMs=${millis(readyAtNs)} readyFrameAtMs=${millis(readyFrameAtNs)} " +
                "submittedAtMs=${millis(submittedAtNs)} visibleToFrameMs=${visibleToFrame ?: "-"}",
        )
    }

    private fun millis(timeNs: Long?): String = timeNs?.let { (it / 1_000_000).toString() } ?: "-"

    companion object {
        fun start(view: View): FeedImageDisplayTrace? {
            if (!BuildConfig.IS_DEBUG_MODE) return null
            clear(view, "rebound")
            return FeedImageDisplayTrace(view).also { view.setTag(R.id.tag_feed_image_display_trace, it) }
        }

        fun clear(view: View, reason: String = "recycled") {
            if (!BuildConfig.IS_DEBUG_MODE) return
            (view.getTag(R.id.tag_feed_image_display_trace) as? FeedImageDisplayTrace)?.finish(reason)
        }
    }
}
