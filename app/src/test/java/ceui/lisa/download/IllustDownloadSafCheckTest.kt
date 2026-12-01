package ceui.lisa.download

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.BaseActivity
import ceui.lisa.activities.Shaft
import ceui.lisa.interfaces.FeedBack
import ceui.lisa.utils.Settings
import ceui.pixiv.download.DownloadsRegistry
import ceui.pixiv.witstudio.dialog.WitDialog
import com.blankj.utilcode.util.Utils
import com.hjq.toast.Toaster
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BiPredicate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class IllustDownloadSafCheckTest {

    private var prevSettings: Settings? = null
    private var prevContext: Context? = null
    private lateinit var prevProbe: BiPredicate<Context, Uri>

    class DummyBinding(private val rootView: View) : ViewBinding {
        override fun getRoot(): View = rootView
    }

    class TestBaseActivity : BaseActivity<DummyBinding>() {
        override fun initLayout(): Int = android.R.layout.list_content
        override fun bindView(root: View): DummyBinding = DummyBinding(FrameLayout(this))
        override fun initView() = Unit
        override fun initData() = Unit
    }

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        Utils.init(app)
        Toaster.init(app)
        prevSettings = Shaft.sSettings
        prevContext = Shaft.getContext()
        prevProbe = IllustDownload.safTreeProbe
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
    }

    @After
    fun tearDown() {
        ShadowDialog.getLatestDialog()?.dismiss()
        ShadowDialog.reset()
        IllustDownload.safTreeProbe = prevProbe
        DownloadsRegistry.invalidateBackends()
        Shaft.sSettings = prevSettings
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", prevContext)
    }

    @Test
    fun `SAF tree probe runs off main thread and invokes feedback on main thread when valid`() {
        Shaft.sSettings = Settings().apply {
            downloadWay = 1
            rootPathUri = "content://com.android.externalstorage.documents/tree/primary%3APictures"
        }
        val activity = Robolectric.buildActivity(TestBaseActivity::class.java).setup().get()
        activity.setTheme(R.style.AppTheme)

        val probeRanOnMain = AtomicBoolean(true)
        val probeCompleted = CountDownLatch(1)
        val feedbackRan = AtomicBoolean(false)
        val feedbackThread = AtomicReference<Thread>()

        IllustDownload.safTreeProbe = BiPredicate { _, _ ->
            probeRanOnMain.set(Looper.myLooper() == Looper.getMainLooper())
            probeCompleted.countDown()
            true
        }

        IllustDownload.check(activity, FeedBack {
            feedbackThread.set(Thread.currentThread())
            feedbackRan.set(true)
        })

        assertTrue("probe should finish on IO thread", probeCompleted.await(5, TimeUnit.SECONDS))
        assertFalse("SAF probe must not run on main thread", probeRanOnMain.get())

        drainMainUntil { feedbackRan.get() }
        assertTrue("feedback must run when SAF tree is valid", feedbackRan.get())
        assertEquals(Looper.getMainLooper().thread, feedbackThread.get())
        assertNull(ShadowDialog.getLatestDialog())
    }

    @Test
    fun `SAF tree probe shows re-authorization dialog on main thread when invalid`() {
        Shaft.sSettings = Settings().apply {
            downloadWay = 1
            rootPathUri = "content://com.android.externalstorage.documents/tree/primary%3APictures"
        }
        val activity = Robolectric.buildActivity(TestBaseActivity::class.java).setup().get()
        activity.setTheme(R.style.AppTheme)

        val probeCompleted = CountDownLatch(1)
        val feedbackRan = AtomicBoolean(false)
        IllustDownload.safTreeProbe = BiPredicate { _, _ ->
            probeCompleted.countDown()
            false
        }

        IllustDownload.check(activity, FeedBack { feedbackRan.set(true) })

        assertTrue(probeCompleted.await(5, TimeUnit.SECONDS))
        drainMainUntil { ShadowDialog.getLatestDialog() != null }

        assertFalse("feedback must not run when SAF tree is invalid", feedbackRan.get())
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        assertTrue(dialog is WitDialog)
        assertTrue(dialog.isShowing)
    }

    @Test
    fun `MediaStore storage runs feedback synchronously without invoking SAF probe`() {
        Shaft.sSettings = Settings().apply {
            downloadWay = 0
        }
        val activity = Robolectric.buildActivity(TestBaseActivity::class.java).setup().get()
        val probeCalled = AtomicBoolean(false)
        val feedbackRan = AtomicBoolean(false)

        IllustDownload.safTreeProbe = BiPredicate { _, _ ->
            probeCalled.set(true)
            true
        }

        IllustDownload.check(activity, FeedBack { feedbackRan.set(true) })

        assertTrue(feedbackRan.get())
        assertFalse(probeCalled.get())
    }

    @Test
    fun `SAF valid feedback still runs if activity is destroyed while probe is in flight`() {
        Shaft.sSettings = Settings().apply {
            downloadWay = 1
            rootPathUri = "content://com.android.externalstorage.documents/tree/primary%3APictures"
        }
        val controller = Robolectric.buildActivity(TestBaseActivity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)

        val probeStarted = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val feedbackRan = AtomicBoolean(false)

        IllustDownload.safTreeProbe = BiPredicate { _, _ ->
            probeStarted.countDown()
            releaseProbe.await(5, TimeUnit.SECONDS)
            true
        }

        IllustDownload.check(activity, FeedBack { feedbackRan.set(true) })
        assertTrue(probeStarted.await(5, TimeUnit.SECONDS))

        controller.pause().stop().destroy()
        releaseProbe.countDown()

        drainMainUntil { feedbackRan.get() }
        assertTrue("valid SAF download must not be dropped when activity exits", feedbackRan.get())
        assertNull(ShadowDialog.getLatestDialog())
    }

    @Test
    fun `SAF invalid probe does not show dialog or crash if activity is already destroyed`() {
        Shaft.sSettings = Settings().apply {
            downloadWay = 1
            rootPathUri = "content://com.android.externalstorage.documents/tree/primary%3APictures"
        }
        val controller = Robolectric.buildActivity(TestBaseActivity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)

        val probeStarted = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val probeFinished = CountDownLatch(1)
        val feedbackRan = AtomicBoolean(false)

        IllustDownload.safTreeProbe = BiPredicate { _, _ ->
            probeStarted.countDown()
            releaseProbe.await(5, TimeUnit.SECONDS)
            probeFinished.countDown()
            false
        }

        IllustDownload.check(activity, FeedBack { feedbackRan.set(true) })
        assertTrue(probeStarted.await(5, TimeUnit.SECONDS))

        controller.pause().stop().destroy()
        releaseProbe.countDown()
        assertTrue(probeFinished.await(5, TimeUnit.SECONDS))

        // 排空主线程回调：不应抛 BadTokenException，也不应弹出对话框或执行 feedback。
        Thread.sleep(50)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(feedbackRan.get())
        assertNull(ShadowDialog.getLatestDialog())
    }

    private fun drainMainUntil(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!predicate() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }
}
