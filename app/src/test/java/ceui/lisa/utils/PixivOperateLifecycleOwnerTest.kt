package ceui.lisa.utils

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PixivOperateLifecycleOwnerTest {

    private class FakeLifecycleContext(base: Context) : ContextWrapper(base), LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test
    fun `findLifecycleOwner resolves direct and nested ContextWrapper hosts`() {
        val app = RuntimeEnvironment.getApplication()
        val host = FakeLifecycleContext(app)
        val wrapped = ContextWrapper(ContextWrapper(host))

        assertSame(host, PixivOperate.findLifecycleOwner(host))
        assertSame(host, PixivOperate.findLifecycleOwner(wrapped))
    }

    @Test
    fun `findLifecycleOwner returns null for application, null, and self-wrapping contexts`() {
        val app = RuntimeEnvironment.getApplication()
        val cyclic = object : ContextWrapper(null) {
            override fun getBaseContext(): Context = this
        }

        assertNull(PixivOperate.findLifecycleOwner(null))
        assertNull(PixivOperate.findLifecycleOwner(app))
        assertNull(PixivOperate.findLifecycleOwner(cyclic))
    }
}
