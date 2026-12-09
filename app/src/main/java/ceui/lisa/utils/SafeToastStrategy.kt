package ceui.lisa.utils

import android.app.Application
import android.content.Context
import android.view.View
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import com.hjq.toast.SystemToast
import com.hjq.toast.ToastParams
import com.hjq.toast.ToastStrategy
import com.hjq.toast.config.IToast

/**
 * 兜住 Toaster 15.0 在 Android 11+ 无前台可用 Activity 时的系统 Toast 崩溃：
 *
 * `ToastStrategy.createToast` 回落到 `new SystemToast(application)` 且 `onlyShowSystemToastStyle()`
 * 为 true 时，会跳过 `setView()`；随后 `SystemToast.setText` 调 `super.setText(text)`，在仍依赖
 * `mNextView` 的系统/ROM（如 Wear OS / 部分 Android 16 设备）上抛
 * `This Toast was not created with Toast.makeText()` 并被其内部吞掉，紧接着下一行 `toast.show()`
 * 便因 `mNextView == null && mText == null` 抛出 `RuntimeException: setView must have been called`。
 *
 * 对「未挂自定义视图的 `SystemToast`」路径，改为通过公开 API `Toast.makeText(application, text, duration)`
 * 创建并展示：在支持系统文本 Toast 的设备上同样渲染原生文本 Toast，在需要视图的 ROM 上由系统自行
 * inflate 视图，不再触发 `setView must have been called`。有自定义视图或走 `ActivityToast` /
 * `GlobalToast` 的路径原样不动。
 */
open class SafeToastStrategy(application: Application) : ToastStrategy(application) {

    override fun createToast(params: ToastParams): IToast {
        val toast = super.createToast(params)
        @Suppress("DEPRECATION")
        if (toast is SystemToast && toast.view == null) {
            return MakeTextSystemToast(application)
        }
        return toast
    }

    @VisibleForTesting
    internal class MakeTextSystemToast(
        private val app: Application,
        private val factory: (Context, CharSequence, Int) -> Toast = { ctx, text, dur ->
            Toast.makeText(ctx, text, dur)
        },
    ) : IToast {

        private var text: CharSequence? = null
        private var toastDuration: Int = Toast.LENGTH_SHORT
        private var activeToast: Toast? = null

        override fun getContext(): Context = app

        override fun show() {
            val content = text
            if (content.isNullOrEmpty()) return
            activeToast?.cancel()
            activeToast = factory(app, content, toastDuration).also { it.show() }
        }

        override fun cancel() {
            activeToast?.cancel()
            activeToast = null
        }

        override fun setText(id: Int) {
            text = app.getText(id)
        }

        override fun setText(text: CharSequence?) {
            this.text = text
        }

        override fun setView(view: View?) = Unit

        override fun getView(): View? = null

        override fun setDuration(duration: Int) {
            toastDuration = duration
        }

        override fun getDuration(): Int = toastDuration

        override fun setGravity(gravity: Int, xOffset: Int, yOffset: Int) = Unit

        override fun getGravity(): Int = 0

        override fun getXOffset(): Int = 0

        override fun getYOffset(): Int = 0

        override fun setMargin(horizontalMargin: Float, verticalMargin: Float) = Unit

        override fun getHorizontalMargin(): Float = 0f

        override fun getVerticalMargin(): Float = 0f
    }
}
