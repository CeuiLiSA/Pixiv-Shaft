package ceui.pixiv.imageloader

import android.graphics.Rect
import android.view.View
import android.view.ViewTreeObserver
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

/**
 * 生命周期安全地观察一个 [ImageLoadTask]。返回 [Disposable] 可主动取消;观察本身随 [owner] 的
 * STARTED 生命周期自动挂起/恢复、DESTROYED 后结束——结构上根治了 ui/task(issue #912)那种
 * observer 绑生命周期却不摘、随复用无上限堆积的泄漏。
 */
@JvmOverloads
fun ImageLoadTask.observeState(
    owner: LifecycleOwner,
    viewport: View? = null,
    onState: (ImageLoadState) -> Unit,
): Disposable {
    retainForView(owner, lifecycleTracksViewport = viewport == null)
    val visibility = viewport?.let { observeViewport(owner, it) }
    val job = owner.lifecycleScope.launch {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            state.collect { onState(it) }
        }
    }
    return Disposable {
        visibility?.dispose()
        job.cancel()
    }
}

private fun ImageLoadTask.observeViewport(owner: LifecycleOwner, view: View): Disposable {
    if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED) return Disposable {}
    val binding = object : View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener, DefaultLifecycleObserver, Disposable {
        private val rect = Rect()
        private var observer: ViewTreeObserver? = null
        private var visible = false

        private fun report(next: Boolean) {
            if (visible == next) return
            visible = next
            updateViewport(next)
        }

        override fun onPreDraw(): Boolean {
            report(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && view.isShown && view.getGlobalVisibleRect(rect))
            return true
        }

        override fun onViewAttachedToWindow(v: View) {
            observer = v.viewTreeObserver.also { it.addOnPreDrawListener(this) }
            onPreDraw()
        }

        override fun onViewDetachedFromWindow(v: View) {
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            observer = null
            report(false)
        }

        override fun onResume(owner: LifecycleOwner) {
            if (view.isAttachedToWindow) onPreDraw()
        }

        override fun onPause(owner: LifecycleOwner) = report(false)

        override fun onDestroy(owner: LifecycleOwner) = dispose()

        override fun dispose() {
            onViewDetachedFromWindow(view)
            view.removeOnAttachStateChangeListener(this)
            owner.lifecycle.removeObserver(this)
        }
    }
    view.addOnAttachStateChangeListener(binding)
    if (view.isAttachedToWindow) binding.onViewAttachedToWindow(view)
    owner.lifecycle.addObserver(binding)
    return binding
}
