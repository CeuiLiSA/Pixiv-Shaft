package ceui.pixiv.ui.detail

import android.app.Activity
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.activities.ImageDetailActivity
import ceui.lisa.adapters.IllustAdapter
import ceui.pixiv.api.model.Illust
import ceui.pixiv.snapshot.AutoSnapshotEngine

/**
 * 详情页的自动快照计时凭证：什么时候开表、挂起、续算、结算。
 *
 * [ArtworkV3Fragment] 只把生命周期与视口信号转进来；「横滑降级」「旋屏只结算不评估」「同一实例不重复计
 * 进入」这些规则全在这里。快照模式不调用本类（快照页本身不参与自动生成）。
 */
internal class ArtworkAutoSnapshotTracker(
    private val engine: Engine = Engine.Default,
) {
    /** [AutoSnapshotEngine] 里本类用到的那几个入口；单测替换成记录调用的假实现。 */
    interface Engine {
        fun visible(illustId: Long, type: String?, pageCount: Int, countAsEntry: Boolean): AutoSnapshotEngine.ArtworkVisit?
        fun suspended(visit: AutoSnapshotEngine.ArtworkVisit)
        fun resumed(visit: AutoSnapshotEngine.ArtworkVisit)
        fun left(visit: AutoSnapshotEngine.ArtworkVisit, evaluate: Boolean)

        object Default : Engine {
            override fun visible(illustId: Long, type: String?, pageCount: Int, countAsEntry: Boolean) =
                AutoSnapshotEngine.onArtworkPageVisible(illustId, type, pageCount, countAsEntry)

            override fun suspended(visit: AutoSnapshotEngine.ArtworkVisit) =
                AutoSnapshotEngine.onArtworkPageSuspended(visit)

            override fun resumed(visit: AutoSnapshotEngine.ArtworkVisit) =
                AutoSnapshotEngine.onArtworkPageResumed(visit)

            override fun left(visit: AutoSnapshotEngine.ArtworkVisit, evaluate: Boolean) =
                AutoSnapshotEngine.onArtworkPageLeft(visit, evaluate)
        }
    }

    private var visit: AutoSnapshotEngine.ArtworkVisit? = null
    private var viewerReceiver: ResultReceiver? = null

    /**
     * 本页实例是否已经计过一次「进入」：切后台回来、横滑滑回都不重复计。
     * 过 onSaveInstanceState 带过旋屏重建 —— 否则旋几次就能凭空凑满「反复进入」阈值。
     */
    private var entered = false

    /**
     * 本页被横滑降级（onPause 时宿主仍 RESUMED）、还没被滑回来。这样的页视觉上已经离开，
     * 旋屏时也要评估 —— 否则它挂起着的那段停留只结算不评估，触发就丢了。
     */
    private var demoted = false

    fun restore(savedInstanceState: Bundle?) {
        entered = savedInstanceState?.getBoolean(KEY_ENTERED, false) ?: false
    }

    fun save(outState: Bundle) {
        outState.putBoolean(KEY_ENTERED, entered)
    }

    /**
     * 凭证还在手里说明上一次「可见」还没结算（进二级大图页 / 横滑离开 / 滚出作品区再回来）：
     * 表不重开、不重复计进入，只把停过的那一段接着算（续算由随后的 [syncViewport] 按视口决定）。
     */
    fun onResume(illustId: Long, illust: Illust?) {
        demoted = false
        viewerReceiver = null
        if (visit != null) return
        visit =
            engine.visible(
                illustId = illustId,
                type = illust?.type,
                pageCount = illust?.page_count ?: 0,
                countAsEntry = !entered,
            )
        entered = true
    }

    /**
     * 宿主还 RESUMED ⇒ 是「本页被降级」（横滑到相邻作品），宿主还在、随时会滑回来：
     * 挂起表，不结算也不评估。被自家半透明层（二级大图页及更上层）盖住、或切后台时
     * 宿主自己先 paused，这里什么都不做：计时继续走，不结算也不评估。
     */
    fun onPause(hostStillResumed: Boolean) {
        val visit = visit ?: return
        if (!hostStillResumed) return
        engine.suspended(visit)
        demoted = true
    }

    /**
     * 宿主停止 = 切后台 / 页面结束；旋屏也走这里，但不算离开，只结算不评估。
     * 横滑走的页例外：旋屏前它就已经不在视线里了。
     */
    fun onStop(changingConfigurations: Boolean) {
        settle(evaluate = demoted || !changingConfigurations)
    }

    /** 兜底：页面被销毁（pager 页回收 / 进程内导航销毁）时把还没结算的那一段交出去。 */
    fun onDestroyView() {
        settle(evaluate = true)
    }

    /**
     * 按视口把表挂起 / 续算。[artworkInView] 只在真有凭证时才求值 —— 它要遍历列表子 view，
     * 而本方法会在绘制前检查可见页面的出图状态。
     *
     * 绘制监听挂在窗口 observer 上，相邻作品也会收到回调；只有当前页可以更新计时。
     * 横滑走的页归 [onPause] 挂起 / [onResume] 续算；被半透明层盖住时本页也不在 RESUMED，表本来就在走。
     */
    fun syncViewport(
        isResumed: Boolean,
        imageWeight: () -> Float = { 1f },
        artworkInView: () -> Boolean,
    ) {
        val visit = visit ?: return
        if (!isResumed) return
        if (artworkInView()) {
            visit.updateWeight(SystemClock.elapsedRealtime(), imageWeight())
            engine.resumed(visit)
        } else {
            engine.suspended(visit)
        }
    }

    /** 一级被半透明大图盖住时仍走表，使用实际在看的大图页的出图状态。 */
    fun attachViewerVisit(intent: Intent) {
        val activeVisit = visit ?: return
        val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (viewerReceiver !== this) return
                activeVisit.updateWeight(SystemClock.elapsedRealtime(), if (resultCode == Activity.RESULT_OK) 1f else 0f)
            }
        }
        viewerReceiver = receiver
        // 交给 Intent 的是框架 ResultReceiver，跨 Activity 反序列化时使用匹配的 CREATOR。
        val parcel = Parcel.obtain()
        try {
            receiver.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            intent.putExtra(
                ImageDetailActivity.EXTRA_SNAPSHOT_VIEWER_VISIBILITY,
                ResultReceiver.CREATOR.createFromParcel(parcel),
            )
        } finally {
            parcel.recycle()
        }
    }

    /**
     * 结算并停表。凭证只消费一次，所以 onStop 之后接着来的 onDestroyView 是空操作。
     *
     * [evaluate] 为假用于旋屏：视觉没离开，不该触发生成，但停留确实发生了，记下来不丢。
     */
    private fun settle(evaluate: Boolean) {
        val visit = visit ?: return
        this.visit = null
        viewerReceiver = null
        engine.left(visit, evaluate)
    }

    private companion object {
        /** 旋屏重建时把「已计过进入」带过去，见 [entered]。 */
        const val KEY_ENTERED = "auto_snapshot_entered"
    }
}

/** 下一个绘制帧同时反映出图和视口变化，静止时不主动请求帧。 */
internal fun View.observeSnapshotFrames(lifecycle: Lifecycle, update: () -> Unit) {
    val listener = ViewTreeObserver.OnPreDrawListener {
        update()
        true
    }
    val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            view.viewTreeObserver.addOnPreDrawListener(listener)
        }

        override fun onViewDetachedFromWindow(view: View) {
            view.viewTreeObserver.removeOnPreDrawListener(listener)
        }
    }
    lifecycle.addObserver(object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            addOnAttachStateChangeListener(attachment)
            if (isAttachedToWindow) attachment.onViewAttachedToWindow(this@observeSnapshotFrames)
        }

        override fun onStop(owner: LifecycleOwner) {
            if (isAttachedToWindow) attachment.onViewDetachedFromWindow(this@observeSnapshotFrames)
            removeOnAttachStateChangeListener(attachment)
        }
    })
}

/** 只平均真正进入视口的页；[emptyWeight] 为视口内无页图时的回退权重（阅读详情文字区用 1f，空白舞台用 0f）。 */
internal inline fun RecyclerView.visiblePageWeight(
    emptyWeight: Float = 1f,
    page: (View) -> Pair<View, Float>?,
): Float {
    val viewport = Rect()
    if (!getGlobalVisibleRect(viewport)) return emptyWeight
    val rect = Rect()
    var weight = 0f
    var count = 0
    for (index in 0 until childCount) {
        val (image, imageWeight) = page(getChildAt(index)) ?: continue
        if (!image.isShown || !image.getGlobalVisibleRect(rect) || !Rect.intersects(rect, viewport)) continue
        weight += imageWeight
        count++
    }
    return if (count == 0) emptyWeight else weight / count
}

internal inline fun RecyclerView.visibleIllustPageWeight(
    adapter: IllustAdapter?,
    emptyWeight: Float = 1f,
    pageIndex: (View) -> Int,
): Float {
    if (adapter == null) return emptyWeight
    return visiblePageWeight(emptyWeight) { child ->
        val index = pageIndex(child)
        val binding = adapter.boundBinding(index) ?: return@visiblePageWeight null
        if (binding.root !== child) return@visiblePageWeight null
        binding.illust to adapter.snapshotPageWeight(binding, index)
    }
}
