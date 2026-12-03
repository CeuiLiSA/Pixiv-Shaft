package ceui.pixiv.testing

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertSame
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class AndroidViewModelFactoryResetTest {
    class ProbeViewModel(application: Application) : AndroidViewModel(application) {
        val capturedApplication: Application = application
    }

    class SecondaryApplication : Application()

    @Test
    @Config(sdk = [35], application = Application::class)
    fun `01 populates AndroidViewModelFactory singleton with base Application`() {
        val app = RuntimeEnvironment.getApplication()
        val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(app)
        val vm = factory.create(ProbeViewModel::class.java)
        assertSame(app, vm.capturedApplication)
    }

    @Test
    @Config(sdk = [35], application = SecondaryApplication::class)
    fun `02 subsequent test in same SDK sandbox receives its own Application`() {
        val app = RuntimeEnvironment.getApplication()
        val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(app)
        val vm = factory.create(ProbeViewModel::class.java)
        assertSame(app, vm.capturedApplication)
    }

    @Test
    @Config(sdk = [35], application = Application::class)
    fun `03 explicit reset clears cached Application singleton`() {
        val first = Application()
        val second = SecondaryApplication()
        ViewModelProvider.AndroidViewModelFactory.getInstance(first)

        AndroidViewModelFactoryResetShadowProvider().reset()

        val vm =
            ViewModelProvider.AndroidViewModelFactory
                .getInstance(second)
                .create(ProbeViewModel::class.java)
        assertSame(second, vm.capturedApplication)
    }
}
