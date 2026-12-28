package ceui.pixiv.db

import android.app.Application
import android.app.Dialog
import android.os.Looper
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import androidx.core.view.isVisible
import androidx.room.Room
import ceui.lisa.R
import ceui.lisa.database.AppDatabase
import ceui.lisa.fragments.HistoryImportUi
import ceui.lisa.utils.Settings
import ceui.pixiv.session.SessionManager
import com.google.gson.JsonParser
import dagger.Lazy
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class BrowseHistoryImportTest {
    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var history: BrowseHistory
    private lateinit var imports: BrowseHistoryImport
    private val dao get() = db.historyImportDao()
    private var signedInUid = UID
    private val settings = Settings().apply { isCloudHistoryConsentShown = true }

    @Before
    fun open() {
        app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(DB_NAME)
        openDatabase()
    }

    @After
    fun close() {
        db.close()
        app.deleteDatabase(DB_NAME)
    }

    @Test
    fun importedSnapshotIsSanitizedOnlyForUpload() {
        val payload = """{"title":"a\u0000b","tags":[{"na\u0000me":"\uD800tag\uDC00"}],"user":{"name":"\uD83D\uDE00\n\\u0000","is_followed":false},"null_value":null}"""
        val owner = history.viewer.value

        assertTrue(history.mergeImportedHistory(owner, HistoryRecord(0, "illust", 1, 100, null, payload), sync = true))

        assertEquals(payload, accountRows(UID).single().payload)
        db.openHelper.readableDatabase.query("SELECT payload FROM browse_history_operation").use { cursor ->
            assertTrue(cursor.moveToFirst())
            val snapshot = JsonParser.parseString(cursor.getString(0)).asJsonObject
            assertEquals("ab", snapshot["title"].asString)
            assertEquals("\uFFFDtag\uFFFD", snapshot.getAsJsonArray("tags")[0].asJsonObject["name"].asString)
            val user = snapshot.getAsJsonObject("user")
            assertEquals("\uD83D\uDE00\n\\u0000", user["name"].asString)
            assertFalse(user["is_followed"].asBoolean)
            assertTrue(snapshot["null_value"].isJsonNull)
        }
    }

    @Test
    fun collisionAfterCleaningKeysKeepsLocalHistoryAndIsolatesUpload() {
        val payload = """{"tags":[{"na\u0000me":"first","name\u0000":"second"}]}"""
        val owner = history.viewer.value

        assertTrue(history.mergeImportedHistory(owner, HistoryRecord(0, "illust", 1, 100, null, payload), sync = true))

        assertEquals(payload, accountRows(UID).single().payload)
        assertEquals(0, queuedVisits(UID))
        reopen()
        db.openHelper.readableDatabase.query(
            "SELECT viewer_uid, target_id, stage, error FROM browse_history_dead_letter",
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(UID, cursor.getLong(0))
            assertEquals(1L, cursor.getLong(1))
            assertEquals("enqueue", cursor.getString(2))
            assertEquals("invalid_payload_key", cursor.getString(3))
            assertFalse(cursor.moveToNext())
        }
    }

    @Test
    fun migrationFrom53CleansUnsentPayloadButPreservesAttemptedRequest() {
        val cloud = db.cloudHistoryDao()
        assertTrue(cloud.applyChanges(UID, "generation", null, "change", 4, "base", true, emptyList()))
        val local = db.localHistoryDao()
        local.enqueue(HistoryOperation("attempted", UID, "session", 10, "upsert", "illust", 1, 10, "{}"))
        local.enqueue(HistoryOperation("legacy-collision", UID, "session", 20, "upsert", "illust", 2, 20, "{}"))
        local.enqueue(HistoryOperation("unsent", UID, "session", 30, "upsert", "illust", 3, 30, "{}"))
        val raw = """{"title":"a\u0000b","nested":["\uD800","\uD83D\uDE00","\\u0000"]}"""
        val collision = """{"ti\u0000tle":"first","title":"second"}"""
        val sqlite = db.openHelper.writableDatabase
        db.runInTransaction {
            sqlite.execSQL("UPDATE browse_history_operation SET payload = ?", arrayOf(raw))
            sqlite.execSQL("UPDATE browse_history_operation SET payload = ? WHERE operation_id = 'legacy-collision'", arrayOf(collision))
            sqlite.execSQL(
                "UPDATE browse_history_cloud_attempt SET attempted = 1 WHERE order_id = " +
                    "(SELECT order_id FROM browse_history_operation WHERE operation_id = 'attempted')",
            )
            sqlite.execSQL("DROP TABLE browse_history_dead_letter")
            sqlite.execSQL("DROP TABLE browse_history_work_meta_queue")
            sqlite.version = 53
        }
        reopen()

        val migratedCloud = db.cloudHistoryDao()
        val attempted = migratedCloud.prepareNextOperation(UID, 0) as HistoryOperationPreparation.Ready
        assertEquals("attempted", attempted.operation.operationId)
        assertEquals(raw, attempted.operation.payload)
        assertEquals("base", attempted.base)
        assertEquals(1, migratedCloud.discardOperation(UID, "attempted", attempted.operation.orderId))
        assertEquals(HistoryOperationPreparation.Quarantined, migratedCloud.prepareNextOperation(UID, 0))

        val unsent = migratedCloud.prepareNextOperation(UID, 0) as HistoryOperationPreparation.Ready
        assertEquals("unsent", unsent.operation.operationId)
        assertEquals("base", unsent.base)
        val snapshot = JsonParser.parseString(unsent.operation.payload).asJsonObject
        assertEquals("ab", snapshot["title"].asString)
        val nested = snapshot.getAsJsonArray("nested")
        assertEquals("\uFFFD", nested[0].asString)
        assertEquals("\uD83D\uDE00", nested[1].asString)
        assertEquals("\\u0000", nested[2].asString)
        reopen()
        assertEquals(unsent, db.cloudHistoryDao().prepareNextOperation(UID, 0))
        db.openHelper.readableDatabase.query("SELECT operation_id, stage, error FROM browse_history_dead_letter").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("legacy-collision", cursor.getString(0))
            assertEquals("prepare", cursor.getString(1))
            assertEquals("invalid_payload_key", cursor.getString(2))
            assertFalse(cursor.moveToNext())
        }
    }

    @Test
    fun migrationFrom53AddsPayloadModeWithoutLosingQueuedState() {
        val cloud = db.cloudHistoryDao()
        assertTrue(cloud.applyChanges(UID, "generation", null, "change", 4, "base", true, emptyList()))
        val payload = """{"id":42,"title":"work"}"""
        val local = db.localHistoryDao()
        local.record(
            HistoryRecord(UID, "illust", 42, 10, "work", payload),
            HistoryOperation("visit-42", UID, "session", 10, "upsert", "illust", 42, 10, payload),
        )
        val sqlite = db.openHelper.writableDatabase
        // Simulate a real v53 schema (e.g. v4.9.16) where browse_history_cloud_attempt had no payload_mode column.
        db.runInTransaction {
            sqlite.execSQL(
                "CREATE TABLE browse_history_cloud_attempt_v53 (" +
                    "order_id INTEGER NOT NULL PRIMARY KEY, generation TEXT NOT NULL, base TEXT NOT NULL, " +
                    "bound_through INTEGER NOT NULL, attempted INTEGER NOT NULL, " +
                    "FOREIGN KEY (order_id) REFERENCES browse_history_operation(order_id) ON DELETE CASCADE)",
            )
            sqlite.execSQL(
                "INSERT INTO browse_history_cloud_attempt_v53 (order_id, generation, base, bound_through, attempted) " +
                    "SELECT order_id, generation, base, bound_through, attempted FROM browse_history_cloud_attempt",
            )
            sqlite.execSQL("DROP TABLE browse_history_cloud_attempt")
            sqlite.execSQL("ALTER TABLE browse_history_cloud_attempt_v53 RENAME TO browse_history_cloud_attempt")
            sqlite.execSQL("DROP TABLE browse_history_dead_letter")
            sqlite.execSQL("DROP TABLE browse_history_work_meta_queue")
            sqlite.version = 53
        }
        reopen()

        assertEquals(1, accountRows(UID).size)
        val head = db.cloudHistoryDao().inspectNextOperation(UID, 0) as HistoryQueueHead.NeedsPrecheck
        assertEquals("visit-42", head.operation.operationId)
        val ready = db.cloudHistoryDao().prepareNextOperation(UID, 0) as HistoryOperationPreparation.Ready
        assertEquals("visit-42", ready.operation.operationId)
        assertNull(ready.payloadMode)
        assertEquals(ready, db.cloudHistoryDao().prepareNextOperation(UID, 0))
    }

    @Test
    fun viewerStatePrecheckPersistsPayloadModeAcrossReopenAndMarksWorkMetaNeedsSubmit() {
        val cloud = db.cloudHistoryDao()
        assertTrue(cloud.applyChanges(UID, "generation", null, "change", 4, "base", true, emptyList()))
        val fullPayload = """{"id":42,"title":"work","is_bookmarked":true,"user":{"id":7,"is_followed":false}}"""
        val local = db.localHistoryDao()
        local.record(
            HistoryRecord(UID, "illust", 42, 10, "work", fullPayload),
            HistoryOperation("visit-viewer-state", UID, "session", 10, "upsert", "illust", 42, 10, fullPayload),
        )
        local.record(
            HistoryRecord(UID, "illust", 43, 20, "work2", """{"id":43,"title":"work2"}"""),
            HistoryOperation("visit-needs-submit", UID, "session", 20, "upsert", "illust", 43, 20, """{"id":43,"title":"work2"}"""),
        )

        val firstHead = cloud.inspectNextOperation(UID, 0) as HistoryQueueHead.NeedsPrecheck
        assertEquals("visit-viewer-state", firstHead.operation.operationId)
        val viewerState = extractHistoryViewerState(JsonParser.parseString(firstHead.operation.payload).asJsonObject)
        val committed = requireNotNull(
            cloud.commitPrecheckedOperation(
                UID,
                firstHead.operation.operationId,
                firstHead.operation.orderId,
                viewerState?.toString(),
                useViewerState = true,
            ),
        )
        assertEquals("viewer_state", committed.payloadMode)
        assertEquals(viewerState.toString(), committed.operation.payload)

        reopen()
        val replayedHead = db.cloudHistoryDao().inspectNextOperation(UID, 0) as HistoryQueueHead.Ready
        assertEquals(committed, replayedHead.prepared)
        assertEquals(committed, db.cloudHistoryDao().prepareNextOperation(UID, 0))
        assertTrue(
            db.cloudHistoryDao().finishOperation(
                UID,
                committed.operation.operationId,
                committed.operation.orderId,
                "generation",
                5,
                "base5",
                accepted = true,
            ),
        )
        assertNull(db.cloudHistoryDao().nextWorkMeta(UID))

        val secondHead = db.cloudHistoryDao().inspectNextOperation(UID, 0) as HistoryQueueHead.NeedsPrecheck
        val secondReady = requireNotNull(
            db.cloudHistoryDao().commitPrecheckedOperation(
                UID,
                secondHead.operation.operationId,
                secondHead.operation.orderId,
                viewerStatePayload = null,
                useViewerState = false,
            ),
        )
        assertNull(secondReady.payloadMode)
        assertTrue(
            db.cloudHistoryDao().finishOperation(
                UID,
                secondReady.operation.operationId,
                secondReady.operation.orderId,
                "generation",
                6,
                "base6",
                accepted = true,
                workMetaPayload = """{"id":43,"title":"work2"}""",
                workMetaNeedsSubmit = true,
            ),
        )
        reopen()
        val task = requireNotNull(db.cloudHistoryDao().nextWorkMeta(UID))
        assertTrue(task.needsSubmit)
        assertEquals(43L, task.targetId)
    }

    @Test
    fun extractHistoryViewerStateHandlesNullAndNonObjectUser() {
        val nullUser = JsonParser.parseString("""{"id":1,"is_bookmarked":true,"user":null}""").asJsonObject
        val extractedNullUser = requireNotNull(extractHistoryViewerState(nullUser))
        assertTrue(extractedNullUser["is_bookmarked"].asBoolean)
        assertFalse(extractedNullUser.has("user"))

        val primitiveUser = JsonParser.parseString("""{"id":2,"is_muted":false,"user":"invalid"}""").asJsonObject
        val extractedPrimitiveUser = requireNotNull(extractHistoryViewerState(primitiveUser))
        assertFalse(extractedPrimitiveUser["is_muted"].asBoolean)
        assertFalse(extractedPrimitiveUser.has("user"))

        val onlyNullUser = JsonParser.parseString("""{"id":3,"user":null}""").asJsonObject
        assertNull(extractHistoryViewerState(onlyNullUser))
    }

    @Test
    fun workMetaQueueStartsAfterAcceptedVisitAndKeepsSubmitProgressAcrossReopen() {
        val cloud = db.cloudHistoryDao()
        assertTrue(cloud.applyChanges(UID, "generation", null, "change", 4, "base", true, emptyList()))
        val payload = """{"id":42,"title":"work"}"""
        val local = db.localHistoryDao()
        val visit = HistoryRecord(UID, "illust", 42, 10, "work", payload)
        local.record(visit, HistoryOperation("visit", UID, "session", 10, "upsert", "illust", 42, 10, payload))
        val sqlite = db.openHelper.writableDatabase
        db.runInTransaction {
            sqlite.execSQL("DROP TABLE browse_history_dead_letter")
            sqlite.execSQL("DROP TABLE browse_history_work_meta_queue")
            sqlite.version = 53
        }
        reopen()

        val migratedCloud = db.cloudHistoryDao()
        assertNull(migratedCloud.nextWorkMeta(UID))
        val ready = migratedCloud.prepareNextOperation(UID, 0) as HistoryOperationPreparation.Ready
        assertTrue(migratedCloud.finishOperation(UID, "visit", ready.operation.orderId, "generation", 5, "base5", true, payload))
        val task = requireNotNull(migratedCloud.nextWorkMeta(UID))
        assertFalse(task.needsSubmit)
        assertEquals(payload, task.payload)
        assertNull(migratedCloud.prepareNextOperation(UID, 0))
        assertEquals(0, migratedCloud.markWorkMetaNeeded(OTHER_UID, task.orderId))
        assertEquals(1, migratedCloud.markWorkMetaNeeded(UID, task.orderId))
        reopen()

        assertEquals(task.copy(needsSubmit = true), db.cloudHistoryDao().nextWorkMeta(UID))
        assertNull(db.cloudHistoryDao().nextWorkMeta(OTHER_UID))
        assertEquals("base5", db.cloudHistoryDao().syncState(UID)?.mutationBase)
    }

    @Test
    fun committedBatchResumesAfterReopenAndRollsBackWhenInterrupted() = runBlocking {
        db.runInTransaction {
            for (id in 2L..131L) putWork(id)
            putWork(200, type = 1)
            putWork(201, payload = """{"type":"manga"}""")
            putUser(880)
            putUser(881, recordType = RecordType.WATCH_LATER)
            db.localHistoryDao().record(HistoryRecord(UID, "illust", 2, 300, "newer", "{}"), null)
            db.localHistoryDao().record(HistoryRecord(UID, "illust", 3, 100, "same time", "{}"), null)
            db.localHistoryDao().record(HistoryRecord(0, "illust", 4, 200, "device only", "{}"), null)
        }
        val firstOwner = history.viewer.value
        assertEquals(HistoryImportGuide.Offer, imports.guide(firstOwner).first())
        assertEquals(HistoryImportEnqueueResult.Queued, imports.enqueue(firstOwner, allDevice = false, allowCloud = false))
        val job = requireNotNull(dao.job(UID))

        try {
            db.runInTransaction<Unit> {
                assertEquals(98, imports.runBatch(firstOwner, job.requestId)?.copied)
                throw SimulatedInterruption()
            }
            fail("Expected the outer transaction to roll back")
        } catch (_: SimulatedInterruption) {
            assertEquals(job, dao.job(UID))
            assertEquals(2, accountRows(UID).size)
        }
        assertEquals(98, imports.runBatch(firstOwner, job.requestId)?.copied)
        assertEquals(101L, dao.job(UID)?.lastId)
        assertEquals(100L, dao.job(UID)?.processed)

        signedInUid = OTHER_UID
        assertNull(imports.runBatch(firstOwner, job.requestId))
        reopen()
        assertNull(imports.runBatch(history.viewer.value, job.requestId))
        assertTrue(accountRows(OTHER_UID).isEmpty())

        signedInUid = UID
        reopen()
        val restoredOwner = history.viewer.value
        assertNotEquals(firstOwner, restoredOwner)
        assertEquals(101L, dao.job(UID)?.lastId)
        // A restore can insert an earlier key after its batch has already committed.
        putWork(1)
        db.runInTransaction {
            dao.skip(HistoryImportSkip(UID, "illust", 5))
            db.localHistoryDao().delete(UID, "illust", 5)
        }

        finish(restoredOwner, job.requestId)
        val rows = accountRows(UID).associateBy { it.targetId }
        assertEquals(133, rows.size)
        assertEquals("newer", rows[2]?.title)
        assertEquals("same time", rows[3]?.title)
        assertEquals(100L, rows[4]?.viewedAt)
        assertNull(rows[5])
        assertEquals("novel", rows[200]?.targetType)
        assertEquals("manga", rows[201]?.targetType)
        assertEquals("user", rows[880]?.targetType)
        assertNull(rows[881])
        assertEquals(HistoryImportGuide.Hidden, imports.guide(restoredOwner).first())
        assertEquals(134, history.page(0, BrowseHistory.TYPES, null, null, 200).size)
        assertEquals(0, queuedVisits(UID))

        reopen()
        assertTrue(requireNotNull(dao.job(UID)).completed)
        assertEquals(rows, accountRows(UID).associateBy { it.targetId })
    }

    @Test
    fun laterSurvivesReopenAndManualImportKeepsDevicePrecedence() = runBlocking {
        var owner = history.viewer.value
        assertEquals(HistoryImportGuide.Hidden, imports.guide(owner).first())
        putUser(100)
        db.localHistoryDao().record(HistoryRecord(UID, "user", 100, 120, "existing", "{}"), null)
        assertEquals(HistoryImportGuide.Hidden, imports.guide(owner).first())
        putUser(110)
        assertEquals(HistoryImportGuide.Offer, imports.guide(owner).first())
        assertTrue(imports.deferGuide(owner))
        assertNull(dao.job(UID))

        reopen()
        owner = history.viewer.value
        assertEquals(HistoryImportGuide.EntryHint, imports.guide(owner).first())
        assertTrue(imports.acknowledgeHint(owner))
        assertEquals(HistoryImportGuide.Hidden, imports.guide(owner).first())

        putWork(50)
        db.localHistoryDao().record(HistoryRecord(0, "illust", 50, 80, "device", "{}"), null)
        db.localHistoryDao().record(HistoryRecord(0, "manga", 60, 130, "device manga", "{}"), null)
        assertEquals(HistoryImportEnqueueResult.Queued, imports.enqueue(owner, allDevice = true, allowCloud = false))
        val request = requireNotNull(dao.job(UID)).requestId
        assertEquals(HistoryImportEnqueueResult.AlreadyPending, imports.enqueue(owner, allDevice = true, allowCloud = false))
        assertEquals(request, dao.job(UID)?.requestId)
        finish(owner, request)

        val rows = accountRows(UID).associateBy { it.targetId }
        assertEquals(setOf(50L, 60L, 100L, 110L), rows.keys)
        assertEquals("device", rows[50]?.title)
        assertEquals("existing", rows[100]?.title)
        assertEquals(1, db.generalDao().getAllIdsByRecordType(RecordType.VIEW_USER_HISTORY).count { it == 110L })
    }

    @Test
    fun cloudEligibilityIsFixedAtConfirmationAndCheckedForEachBatch() = runBlocking {
        for (id in 1L..101L) putWork(id)
        val owner = history.viewer.value
        settings.isCloudHistorySync = false
        assertEquals(HistoryImportEnqueueResult.Queued, imports.enqueue(owner, allDevice = false, allowCloud = true))
        settings.isCloudHistorySync = true
        finish(owner, requireNotNull(dao.job(UID)).requestId)
        assertEquals(0, queuedVisits(UID))

        signedInUid = OTHER_UID
        reopen()
        val other = history.viewer.value
        assertEquals(HistoryImportEnqueueResult.Queued, imports.enqueue(other, allDevice = true, allowCloud = true))
        val requestId = requireNotNull(dao.job(OTHER_UID)).requestId
        assertTrue(requireNotNull(imports.runBatch(other, requestId)).queued)
        settings.isCloudHistorySync = false
        assertFalse(requireNotNull(imports.runBatch(other, requestId)).queued)
        finish(other, requestId)
        assertEquals(100, queuedVisits(OTHER_UID))
        assertEquals(101, accountRows(OTHER_UID).size)
    }

    @Test
    fun fullDeviceImportReportsPendingLegacyJobThenCanBeQueued() = runBlocking {
        putWork(1)
        val deviceOnly = HistoryRecord(0, "manga", 2, 120, "device only", "{}")
        db.localHistoryDao().record(deviceOnly, null)
        val owner = history.viewer.value
        assertEquals(HistoryImportEnqueueResult.Queued, imports.enqueue(owner, allDevice = false, allowCloud = false))
        val legacy = requireNotNull(dao.job(UID))
        assertEquals(HistoryImportEnqueueResult.AlreadyPending, imports.enqueue(owner, allDevice = true, allowCloud = true))
        assertEquals(legacy, dao.job(UID))
        finish(owner, legacy.requestId)
        assertEquals(listOf(1L), accountRows(UID).map { it.targetId })

        assertEquals(HistoryImportEnqueueResult.Queued, imports.enqueue(owner, allDevice = true, allowCloud = false))
        val full = requireNotNull(dao.job(UID))
        assertNotEquals(legacy.requestId, full.requestId)
        finish(owner, full.requestId)
        assertEquals(setOf(1L, 2L), accountRows(UID).map { it.targetId }.toSet())
    }

    @Test
    fun migrationFrom51PreservesHistoryAndCreatesEmptyImportState() = runBlocking {
        putUser(320)
        db.localHistoryDao().record(HistoryRecord(UID, "manga", 10, 200, "existing", "{}"), null)
        val sqlite = db.openHelper.writableDatabase
        db.runInTransaction {
            sqlite.execSQL("DROP TABLE browse_history_import_skip")
            sqlite.execSQL("DROP TABLE browse_history_import_guide")
            sqlite.execSQL("DROP TABLE browse_history_import")
            sqlite.version = 51
        }
        reopen()

        val owner = history.viewer.value
        assertEquals(HistoryImportGuide.Offer, imports.guide(owner).first())
        assertNull(dao.job(UID))
        assertNull(dao.guideChoice())
        assertEquals(10L, accountRows(UID).single().targetId)
        assertEquals(320L, history.page(0, listOf("user"), null, null, 10).single().targetId)
    }

    @Test
    fun upgradePromptRequiresAChoiceAndLaterExplainsTheManualEntry() {
        putUser(101)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        controller.setup()
        val appBar = LinearLayout(activity)
        activity.setContentView(appBar)
        try {
            val ui = HistoryImportUi(activity, appBar, history, imports, SessionManager)
            waitUntil { ShadowDialog.getLatestDialog()?.isShowing == true }
            val offer = requireNotNull(ShadowDialog.getLatestDialog())
            assertTrue(offer.hasText(R.string.history_import_legacy_title))
            offer.onBackPressed()
            val outside = MotionEvent.obtain(0, 0, MotionEvent.ACTION_OUTSIDE, -1f, -1f, 0)
            try {
                offer.onTouchEvent(outside)
            } finally {
                outside.recycle()
            }
            assertTrue(offer.isShowing)
            offer.clickAction(R.string.update_later)

            waitUntil { !offer.isShowing && ShadowDialog.getLatestDialog()?.hasText(R.string.history_import_hint_title) == true }
            val hint = requireNotNull(ShadowDialog.getLatestDialog())
            assertTrue(
                hint.textViews().any {
                    it.text.contains(activity.getString(R.string.import_device_history_to_account))
                },
            )
            assertNull(dao.job(UID))
            hint.clickAction(R.string.inapp_push_dismiss)
            waitUntil { !hint.isShowing }

            ui.confirmDeviceImport()
            val confirm = requireNotNull(ShadowDialog.getLatestDialog())
            confirm.clickAction(R.string.sure)
            waitUntil { !confirm.isShowing && appBar.getChildAt(0).isVisible }
            assertTrue(requireNotNull(dao.job(UID)).allDevice)
            assertFalse(ShadowDialog.getLatestDialog().isShowing)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun Dialog.textViews() = (window?.decorView as ViewGroup).descendants.filterIsInstance<TextView>()

    private fun Dialog.hasText(label: Int) = textViews().any { it.text == context.getString(label) }

    private fun Dialog.clickAction(label: Int) {
        assertTrue(textViews().first { it.isClickable && it.text == context.getString(label) }.performClick())
    }

    private fun waitUntil(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(10)
        }
        fail("Timed out waiting for the history import screen")
    }

    private fun openDatabase() {
        db = Room.databaseBuilder(app, AppDatabase::class.java, DB_NAME)
            .addMigrations(*AppDatabase.migrations())
            .allowMainThreadQueries()
            .build()
        history = BrowseHistory(
            Lazy { db },
            { settings },
            Lazy { error("Tests drive individual batches without starting network sync") },
            { signedInUid },
            emptyFlow(),
        )
        imports = BrowseHistoryImport(Lazy { db }, history)
    }

    private fun reopen() {
        db.close()
        openDatabase()
    }

    private fun putWork(id: Long, type: Int = 0, payload: String = "{}") =
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO illust_table (illustID, type, time, illustJson) VALUES (?, ?, 100, ?)",
            arrayOf<Any>(id, type, payload),
        )

    private fun putUser(id: Long, recordType: Int = RecordType.VIEW_USER_HISTORY) =
        db.generalDao().insert(GeneralEntity(id, "{}", EntityType.USER, recordType, 100))

    private fun accountRows(uid: Long) = history.page(uid, BrowseHistory.TYPES, null, null, 200)

    private fun queuedVisits(uid: Long) = db.openHelper.readableDatabase.query(
        "SELECT COUNT(*) FROM browse_history_operation WHERE viewer_uid = ? AND op = 'upsert'",
        arrayOf(uid),
    ).use { cursor ->
        assertTrue(cursor.moveToFirst())
        cursor.getInt(0)
    }

    private fun finish(owner: HistoryViewer, requestId: String) {
        repeat(25) {
            if (imports.runBatch(owner, requestId) == null) {
                assertTrue(requireNotNull(dao.job(owner.uid)).completed)
                return
            }
        }
        fail("The import did not finish within the expected batch count")
    }

    private class SimulatedInterruption : RuntimeException()

    private companion object {
        const val DB_NAME = "browse-history-import-test.db"
        const val UID = 42L
        const val OTHER_UID = 74L
    }
}
