package ceui.lisa.fragments

import android.os.Bundle
import android.os.Looper
import ceui.lisa.update.GitHubRelease
import ceui.pixiv.testing.HiltRobolectricTestApplication
import ceui.pixiv.testing.HiltTestHostActivity
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * 回归测试（Crashlytics 4.9.13 issue bd0898a7）：
 * 关于页异步检查更新返回时，若用户已跳去版本历史或退后台触发 onSaveInstanceState，
 * [FragmentAboutApp.showUpdateDialog] 不能继续调 DialogFragment.show() 触发 checkStateLoss 崩溃。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = HiltRobolectricTestApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
class FragmentAboutAppUpdateDialogTest {

    private var hostController: ActivityController<HiltTestHostActivity>? = null

    private val sampleRelease = GitHubRelease(
        tagName = "v4.9.14",
        name = "Shaft 4.9.14",
        body = "release notes",
        publishedAt = "2026-12-10T15:00:00Z",
        htmlUrl = "https://github.com/CeuiLiSA/Pixiv-Shaft/releases/tag/v4.9.14",
        assets = emptyList(),
    )

    @After
    fun tearDown() {
        hostController?.destroy()
        hostController = null
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `showUpdateDialog skips cleanly after onSaveInstanceState`() {
        val controller = Robolectric.buildActivity(HiltTestHostActivity::class.java).setup()
        hostController = controller
        val fragment = FragmentAboutApp()
        controller.get().supportFragmentManager.beginTransaction()
            .add(fragment, "about")
            .commitNow()

        controller.pause().saveInstanceState(Bundle()).stop()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(fragment.isAdded)
        assertTrue(fragment.childFragmentManager.isStateSaved)

        fragment.showUpdateDialog(sampleRelease)
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(fragment.childFragmentManager.findFragmentByTag("update_dialog"))
    }

    @Test
    fun `showUpdateDialog shows dialog when active and avoids duplicates`() {
        val controller = Robolectric.buildActivity(HiltTestHostActivity::class.java).setup()
        hostController = controller
        val fragment = FragmentAboutApp()
        controller.get().supportFragmentManager.beginTransaction()
            .add(fragment, "about")
            .commitNow()

        fragment.showUpdateDialog(sampleRelease)
        shadowOf(Looper.getMainLooper()).idle()

        val firstDialog = fragment.childFragmentManager.findFragmentByTag("update_dialog")
        assertNotNull(firstDialog)

        // 重复触发不能叠加第二个 dialog 或抛异常
        fragment.showUpdateDialog(sampleRelease)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(fragment.childFragmentManager.findFragmentByTag("update_dialog"))
    }
}
