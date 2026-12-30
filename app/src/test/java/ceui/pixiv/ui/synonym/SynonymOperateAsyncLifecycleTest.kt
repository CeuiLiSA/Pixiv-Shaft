package ceui.pixiv.ui.synonym

import android.app.Dialog
import android.content.Context
import android.os.Looper
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.descendants
import androidx.room.Room
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.utils.LocalRuleDb
import ceui.lisa.utils.Settings
import ceui.pixiv.db.synonym.SynonymTagEntity
import ceui.pixiv.db.synonym.SynonymTargetEntity
import ceui.pixiv.testing.HiltRobolectricTestApplication
import ceui.pixiv.testing.HiltTestHostActivity
import com.hjq.toast.Toaster
import com.hjq.toast.config.IToastInterceptor
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = HiltRobolectricTestApplication::class,
)
class SynonymOperateAsyncLifecycleTest {

    private lateinit var hostController: ActivityController<HiltTestHostActivity>
    private lateinit var host: HiltTestHostActivity
    private lateinit var db: AppDatabase
    private var prevSettings: Settings? = null
    private var prevContext: Context? = null
    private var prevToastInterceptor: IToastInterceptor? = null

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        Toaster.init(app)
        prevToastInterceptor = Toaster.getInterceptor()
        Toaster.setInterceptor { true }
        prevSettings = Shaft.sSettings
        prevContext = Shaft.getContext()
        Shaft.sSettings = Settings()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
        hostController = Robolectric.buildActivity(HiltTestHostActivity::class.java).setup()
        host = hostController.get()
        host.setTheme(R.style.AppTheme)
    }

    @After
    fun tearDown() {
        ShadowDialog.getLatestDialog()?.dismiss()
        drainExecutor()
        shadowOf(Looper.getMainLooper()).idle()
        hostController.pause().stop().destroy()
        Toaster.setInterceptor(prevToastInterceptor)
        AppDatabase.destroyInstance()
        db.close()
        Shaft.sSettings = prevSettings
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", prevContext)
    }

    @Test
    fun `showDeleteTargetDialog dismisses immediately and deletes target asynchronously`() {
        val targetId = db.synonymDao().insertTarget(SynonymTargetEntity(name = "target_del"))
        val target = requireNotNull(db.synonymDao().getTargetById(targetId))

        SynonymOperate.showDeleteTargetDialog(host, target, 0)
        val dialog = requireNotNull(ShadowDialog.getLatestDialog())
        assertTrue(dialog.isShowing)

        actionButton(dialog, R.string.synonym_delete).performClick()
        assertFalse("confirm dialog must dismiss immediately on click", dialog.isShowing)

        drainExecutor()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(db.synonymDao().getTargetById(targetId))
    }

    @Test
    fun `showRenameTargetDialog skips secondary dialog when host finishes while dbExecutor is busy`() {
        val targetId = db.synonymDao().insertTarget(SynonymTargetEntity(name = "old_name"))
        val target = requireNotNull(db.synonymDao().getTargetById(targetId))

        SynonymOperate.showRenameTargetDialog(host, target)
        val renameDialog = requireNotNull(ShadowDialog.getLatestDialog())
        val edit = (renameDialog.window!!.decorView as ViewGroup).descendants
            .filterIsInstance<EditText>()
            .first()
        edit.setText("new_name")

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        synonymExecutor().execute {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            actionButton(renameDialog, R.string.sure).performClick()
            renameDialog.dismiss()
            host.finish()
        } finally {
            release.countDown()
        }

        drainExecutor()
        shadowOf(Looper.getMainLooper()).idle()
        val latest = ShadowDialog.getLatestDialog()
        assertTrue(latest == null || !latest.isShowing)
        assertEquals("old_name", db.synonymDao().getTargetById(targetId)?.name)
    }

    @Test
    fun `showRenameTargetDialog skips confirm dialog when user cancels before dbExecutor finishes`() {
        val targetId = db.synonymDao().insertTarget(SynonymTargetEntity(name = "keep_name"))
        val target = requireNotNull(db.synonymDao().getTargetById(targetId))

        SynonymOperate.showRenameTargetDialog(host, target)
        val renameDialog = requireNotNull(ShadowDialog.getLatestDialog())
        val edit = (renameDialog.window!!.decorView as ViewGroup).descendants
            .filterIsInstance<EditText>()
            .first()
        edit.setText("cancelled_name")

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        synonymExecutor().execute {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            actionButton(renameDialog, R.string.sure).performClick()
            actionButton(renameDialog, R.string.cancel).performClick()
            assertFalse(renameDialog.isShowing)
        } finally {
            release.countDown()
        }

        drainExecutor()
        shadowOf(Looper.getMainLooper()).idle()
        val latest = ShadowDialog.getLatestDialog()
        assertTrue("cancelled rename must not pop confirm dialog", latest == null || !latest.isShowing)
        assertEquals("keep_name", db.synonymDao().getTargetById(targetId)?.name)
    }

    @Test
    fun `addSynonymChecked skips conflict dialog when host finishes while dbExecutor is busy`() {
        val destId = db.synonymDao().insertTarget(SynonymTargetEntity(name = "dest_target"))
        val otherId = db.synonymDao().insertTarget(SynonymTargetEntity(name = "other_target"))
        db.synonymDao().insertSynonym(SynonymTagEntity(targetId = otherId, name = "shared_syn"))
        val dest = requireNotNull(db.synonymDao().getTargetById(destId))

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        synonymExecutor().execute {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            ReflectionHelpers.callInstanceMethod<Void>(
                SynonymOperate,
                "addSynonymChecked",
                ReflectionHelpers.ClassParameter.from(Context::class.java, host),
                ReflectionHelpers.ClassParameter.from(SynonymTargetEntity::class.java, dest),
                ReflectionHelpers.ClassParameter.from(String::class.java, "shared_syn"),
                ReflectionHelpers.ClassParameter.from(String::class.java, null),
                ReflectionHelpers.ClassParameter.from(Function0::class.java, null),
            )
            host.finish()
        } finally {
            release.countDown()
        }

        drainExecutor()
        shadowOf(Looper.getMainLooper()).idle()
        val latest = ShadowDialog.getLatestDialog()
        assertTrue(latest == null || !latest.isShowing)
        assertTrue(db.synonymDao().getSynonymsOfTarget(destId).isEmpty())
    }

    @Test
    fun `local rule db submit executes fifo off main thread`() {
        val mainThread = Looper.getMainLooper().thread
        val executed = Collections.synchronizedList(mutableListOf<Int>())
        val ranOnMain = Collections.synchronizedList(mutableListOf<Boolean>())
        val done = CountDownLatch(3)

        for (index in 1..3) {
            LocalRuleDb.submit {
                executed.add(index)
                ranOnMain.add(Thread.currentThread() === mainThread)
                done.countDown()
            }
        }

        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(1, 2, 3), executed)
        assertTrue("LocalRuleDb.submit must not run on main thread", ranOnMain.none { it })
        assertNotNull(db)
    }

    private fun synonymExecutor(): ExecutorService =
        ReflectionHelpers.getField(SynonymOperate, "dbExecutor")

    private fun drainExecutor() {
        val latch = CountDownLatch(1)
        synonymExecutor().execute { latch.countDown() }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
    }

    private fun actionButton(dialog: Dialog, labelRes: Int): TextView =
        (dialog.window!!.decorView as ViewGroup).descendants
            .filterIsInstance<TextView>()
            .first { it.isClickable && it.text.toString() == host.getString(labelRes) }
}
