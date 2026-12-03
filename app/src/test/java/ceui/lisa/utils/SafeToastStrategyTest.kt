package ceui.lisa.utils

import android.app.Activity
import android.app.Application
import android.widget.Toast
import com.hjq.toast.ActivityToast
import com.hjq.toast.SystemToast
import com.hjq.toast.ToastParams
import com.hjq.toast.style.BlackToastStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SafeToastStrategyTest {

    /**
     * 显式钉死 `getToastActivity() == null`（无可用前台 Activity，如切页/后台/手表场景），
     * 让测试不受同进程其他测试遗留的 `ActivityStack` 状态影响。
     */
    private class TestSafeToastStrategy(
        app: Application,
        private val activity: Activity? = null,
        private val systemOnly: Boolean = false,
    ) : SafeToastStrategy(app) {
        override fun getToastActivity(): Activity? = activity
        override fun onlyShowSystemToastStyle(): Boolean = systemOnly
    }

    @Test
    @Config(sdk = [35])
    fun `api 35 viewless SystemToast falls back to MakeTextSystemToast and shows without crashing`() {
        val app = RuntimeEnvironment.getApplication()
        val strategy = TestSafeToastStrategy(app, activity = null, systemOnly = true)
        val params = ToastParams().apply {
            text = "download started"
            duration = Toast.LENGTH_SHORT
            style = BlackToastStyle()
        }

        val toast = strategy.createToast(params)
        assertTrue(
            "expected MakeTextSystemToast, got ${toast.javaClass.name}",
            toast is SafeToastStrategy.MakeTextSystemToast,
        )

        toast.setDuration(Toast.LENGTH_LONG)
        toast.setText("download started")
        toast.show()

        assertEquals("download started", ShadowToast.getTextOfLatestToast())
        assertEquals(Toast.LENGTH_LONG, ShadowToast.getLatestToast().duration)
        toast.cancel()
    }

    @Test
    @Config(sdk = [28])
    fun `api 28 SystemToast with custom view is preserved untouched`() {
        val app = RuntimeEnvironment.getApplication()
        val strategy = TestSafeToastStrategy(app, activity = null, systemOnly = false)
        val params = ToastParams().apply {
            text = "legacy toast"
            duration = Toast.LENGTH_SHORT
            style = BlackToastStyle()
        }

        val toast = strategy.createToast(params)
        assertTrue(
            "expected SystemToast with custom view, got ${toast.javaClass.name}",
            toast is SystemToast,
        )
        @Suppress("DEPRECATION")
        assertTrue(toast.view != null)
        assertFalse(toast is SafeToastStrategy.MakeTextSystemToast)
    }

    @Test
    @Config(sdk = [35])
    fun `foreground ActivityToast is preserved untouched`() {
        val app = RuntimeEnvironment.getApplication()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val strategy = TestSafeToastStrategy(app, activity = activity, systemOnly = true)
        val params = ToastParams().apply {
            text = "foreground toast"
            duration = Toast.LENGTH_SHORT
            style = BlackToastStyle()
        }

        val toast = strategy.createToast(params)
        assertTrue(
            "expected ActivityToast, got ${toast.javaClass.name}",
            toast is ActivityToast,
        )
    }

    @Test
    @Config(sdk = [35])
    fun `MakeTextSystemToast ignores blank or null text without invoking Toast factory`() {
        val app = RuntimeEnvironment.getApplication()
        var factoryCalls = 0
        val toast = SafeToastStrategy.MakeTextSystemToast(app) { ctx, text, dur ->
            factoryCalls++
            Toast.makeText(ctx, text, dur)
        }

        toast.show()
        toast.setText("")
        toast.show()
        toast.setText(null)
        toast.show()

        assertEquals(0, factoryCalls)
    }
}
