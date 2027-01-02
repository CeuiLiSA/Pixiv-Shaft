package ceui.lisa.database

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ceui.pixiv.db.HistoryOperation
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.HistoryTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies the complete main-database migration chain covered by the committed schemas. */
@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrate54To55PreservesWorkSnapshotsInAllFiveConsumers() {
        val name = "history-shared-values-migration"
        val payload = """{"id":42,"title":"Legacy"}"""
        helper.createDatabase(name, 54).use { old ->
            old.execSQL(
                "INSERT INTO illust_download_table (fileName, downloadTime, illustGson) VALUES ('legacy.png', 3, ?)",
                arrayOf(payload),
            )
            for ((entityType, recordType) in listOf(1 to 7, 3 to 8)) {
                old.execSQL(
                    "INSERT INTO general_table (id, json, entityType, recordType, updatedTime) VALUES (42, ?, ?, ?, 3)",
                    arrayOf(payload, entityType, recordType),
                )
            }
            old.execSQL(
                "INSERT INTO bookmark_mirror_table (shelfKey, targetId, ownerUid, contentType, restrictCode, " +
                    "bookmarkSeq, payloadJson, title, authorId, authorName, workType, pageCount, width, height, " +
                    "aspectRatio, orientation, totalBookmarks, totalView, textLength, createDateMs, aiType, xRestrict, " +
                    "sanityLevel, isVisible, isMuted, seriesId, tagCount, searchText, syncedAt, generation) " +
                    "VALUES ('0:0:12', 42, 12, 0, 0, -3, ?, 'Legacy', 7, 'Author', 'manga', 2, 10, 20, " +
                    "0.5, 2, 1, 2, 0, 0, 0, 0, 0, 1, 0, 0, 0, 'legacy', 3, 1)",
                arrayOf(payload),
            )
            old.execSQL(
                "INSERT INTO discovery_table (illustId, illustJson, score, source, collectedTime, shown, authorId) " +
                    "VALUES (42, ?, 2.5, 'legacy', 3, 1, 7)",
                arrayOf(payload),
            )
            old.execSQL(
                "INSERT INTO browse_history (viewer_uid, target_type, target_id, viewed_at, payload) " +
                    "VALUES (12, 'illust', 42, 3, ?)",
                arrayOf(payload),
            )
            old.execSQL(
                "INSERT INTO browse_history_operation " +
                    "(operation_id, viewer_uid, captured_generation, created_at, op, target_type, target_id, viewed_at, payload) " +
                    "VALUES ('legacy-op', 12, 'session', 3, 'upsert', 'illust', 42, 3, ?)",
                arrayOf(payload),
            )
            old.execSQL(
                "INSERT INTO browse_history_work_meta_queue " +
                    "(viewer_uid, target_type, target_id, operation_id, order_id, created_at, viewed_at, payload, needs_submit) " +
                    "VALUES (12, 'illust', 42, 'legacy-op', 1, 3, 3, ?, 1)",
                arrayOf(payload),
            )
            old.execSQL(
                "INSERT INTO browse_history_cloud_member " +
                    "(viewer_uid, target_type, target_id, viewed_at, payload, row_version, observed_through) " +
                    "VALUES (12, 'illust', 42, 3, ?, 1, 1)",
                arrayOf(payload),
            )
        }
        helper.runMigrationsAndValidate(name, AppDatabase.VERSION, true, *AppDatabase.migrations()).use { updated ->
            updated.query(
                "SELECT illustGson, metadataRevision, metadataSearchText FROM illust_download_table WHERE fileName = 'legacy.png'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(payload, cursor.getString(0))
                assertNull(cursor.getString(1))
                assertNull(cursor.getString(2))
            }
            updated.query(
                "SELECT json, updatedTime, metadataRevision FROM general_table WHERE id = 42 ORDER BY recordType",
            ).use { cursor ->
                assertEquals(2, cursor.count)
                while (cursor.moveToNext()) {
                    assertEquals(payload, cursor.getString(0))
                    assertEquals(3L, cursor.getLong(1))
                    assertNull(cursor.getString(2))
                }
            }
            updated.query(
                "SELECT payloadJson, bookmarkSeq, metadataRevision, previewUrl FROM bookmark_mirror_table WHERE targetId = 42",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(payload, cursor.getString(0))
                assertEquals(-3L, cursor.getLong(1))
                assertNull(cursor.getString(2))
                assertNull(cursor.getString(3))
            }
            updated.query(
                "SELECT illustJson, score, source, collectedTime, shown, authorId, metadataRevision FROM discovery_table WHERE illustId = 42",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(payload, cursor.getString(0))
                assertEquals(2.5f, cursor.getFloat(1))
                assertEquals("legacy", cursor.getString(2))
                assertEquals(3L, cursor.getLong(3))
                assertEquals(1, cursor.getInt(4))
                assertEquals(7L, cursor.getLong(5))
                assertNull(cursor.getString(6))
            }
            for (table in listOf(
                "browse_history",
                "browse_history_operation",
                "browse_history_work_meta_queue",
                "browse_history_cloud_member",
            )) {
                updated.query("SELECT payload, metadata_revision FROM $table WHERE viewer_uid = 12").use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals(payload, cursor.getString(0))
                    assertNull(cursor.getString(1))
                }
            }
            for (table in listOf("browse_history", "browse_history_cloud_member")) {
                updated.query("SELECT metadata_viewer_state FROM $table WHERE viewer_uid = 12").use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertNull(cursor.getString(0))
                }
            }
        }
    }

    @Test
    fun migrateEarliestCommittedSchemaToLatest() {
        helper.createDatabase(DB_NAME, EARLIEST_SCHEMA_VERSION).use { db ->
            db.execSQL(
                "INSERT INTO search_table (id, keyword, searchTime, searchType, pinned) " +
                    "VALUES (42, 'migration-sentinel', 1234, 1, 1)",
            )
            // v44 只加索引，不动数据。这里放一条下载记录当「迁移没把行删掉」的哨兵
            // （v25 的 illust_download_table 还没有 illustId / page 列，只填老列）。
            db.execSQL(
                "INSERT INTO illust_download_table (fileName, filePath, illustGson, downloadTime) " +
                    "VALUES ('migration-sentinel.png', '/x', '{}', 5678)",
            )
        }

        val db = helper.runMigrationsAndValidate(
            DB_NAME,
            AppDatabase.VERSION,
            true,
            *AppDatabase.migrations(),
        )

        db.query(
            "SELECT keyword, searchTime, searchType, pinned, previewIllustsJson " +
                "FROM search_table WHERE id = 42",
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("migration-sentinel", cursor.getString(0))
            assertEquals(1234L, cursor.getLong(1))
            assertEquals(1, cursor.getInt(2))
            assertEquals(1, cursor.getInt(3))
            assertNull(cursor.getString(4))
        }

        db.query(
            "SELECT downloadTime, illustGson, metadataRevision, metadataSearchText FROM illust_download_table " +
                "WHERE fileName = 'migration-sentinel.png'",
        ).use { cursor ->
            assertTrue("下载记录在 schema 升级后仍然存在", cursor.moveToFirst())
            assertEquals(5678L, cursor.getLong(0))
            assertEquals("{}", cursor.getString(1))
            assertNull(cursor.getString(2))
            assertNull(cursor.getString(3))
        }

        // v44 的六条索引必须真的建出来了。Room 的 onValidateSchema 也会查一遍，但那条失败信息
        // 只说「哪张表不对」；这里逐条点名，索引名写错时能立刻知道是哪一个。
        V44_INDICES.forEach { (table, index) ->
            assertTrue("缺少索引 $index（表 $table）", hasIndex(db, table, index))
        }
        assertTrue(
            "缺少 v46 索引 index_bookmark_mirror_table_shelfKey_isVisible_bookmarkSeq",
            hasIndex(db, "bookmark_mirror_table", "index_bookmark_mirror_table_shelfKey_isVisible_bookmarkSeq"),
        )
        assertTrue(
            "缺少 v47 索引 index_illust_download_table_illustId_fileName",
            hasIndex(db, "illust_download_table", "index_illust_download_table_illustId_fileName"),
        )

        db.close()
    }

    @Test
    fun browseHistoryMigratesFromReleasedV49AndPreservesTheDiscoveryIndex() {
        val databaseName = "browse-history-released-v49-test.db"
        helper.createDatabase(databaseName, 49).close()
        helper.runMigrationsAndValidate(databaseName, AppDatabase.VERSION, true, *AppDatabase.migrations()).use { db ->
            assertTrue(hasIndex(db, "discovery_table", "index_discovery_table_shown_score"))
        }
    }

    @Test
    fun browseHistoryMigratesFromReleasedV50AndPreservesDownloadCardKeys() {
        val databaseName = "browse-history-released-v50-test.db"
        helper.createDatabase(databaseName, 50).use { db ->
            db.execSQL(
                "INSERT INTO illust_download_table (fileName, downloadTime, cardKey) VALUES ('cover.png', 10, 'work:42')",
            )
        }
        helper.runMigrationsAndValidate(databaseName, AppDatabase.VERSION, true, *AppDatabase.migrations()).use { db ->
            db.query("SELECT cardKey FROM illust_download_table WHERE fileName = 'cover.png'").use {
                assertTrue(it.moveToFirst())
                assertEquals("work:42", it.getString(0))
            }
        }
    }

    @Test
    fun browseHistoryMigratesFromPreviewV49WithoutLosingHistory() = checkHistoryPreviewMigration(49)

    @Test
    fun browseHistoryMigratesFromPreviewV50WithoutLosingHistory() = checkHistoryPreviewMigration(50)

    private fun checkHistoryPreviewMigration(version: Int) {
        val databaseName = "browse-history-preview-v$version-test.db"
        helper.createDatabase(databaseName, 49).use { db ->
            AppDatabase.createBrowseHistoryTables(db)
            if (version == 49) db.execSQL("DROP INDEX index_discovery_table_shown_score")
            db.version = version
            db.execSQL(
                "INSERT INTO browse_history (viewer_uid, target_type, target_id, viewed_at, payload) " +
                    "VALUES (42, 'manga', 99, 100, '{}')",
            )
        }
        helper.runMigrationsAndValidate(databaseName, AppDatabase.VERSION, true, *AppDatabase.migrations()).use { db ->
            assertTrue(hasIndex(db, "discovery_table", "index_discovery_table_shown_score"))
            db.query("SELECT target_id FROM browse_history WHERE viewer_uid = 42 AND target_type = 'manga'").use {
                assertTrue(it.moveToFirst())
                assertEquals(99L, it.getLong(0))
            }
        }
    }

    @Test
    fun browseHistoryMigratesAndPagesWithinViewer() {
        val databaseName = "browse-history-v48-test.db"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        helper.createDatabase(databaseName, 48).use { legacy ->
            legacy.execSQL(
                "INSERT INTO illust_table (illustID, type, time, illustJson) VALUES (99, 0, 100, ?)",
                arrayOf("{\"type\":\"manga\",\"title\":\"legacy\"}"),
            )
        }
        val db = Room.databaseBuilder(context, AppDatabase::class.java, databaseName)
            .addMigrations(*AppDatabase.migrations())
            .build()
        try {
            val dao = db.localHistoryDao()
            val types = listOf("illust", "manga", "novel", "user")
            val legacy = dao.devicePage(0, types, "legacy", null, null, null, 31).single()
            assertEquals(HistoryTarget("manga", 99), legacy.target)
            assertTrue(dao.accountPage(10, types, null, null, null, null, 31).isEmpty())

            val illust = HistoryRecord(10, "illust", 22, 200L, "first author", "{}")
            val novel = illust.copy(targetType = "novel", title = "second author")
            dao.record(illust, HistoryOperation("op-10", 10, "generation-10", 200L, "upsert"))
            dao.record(novel, null)
            dao.record(illust.copy(viewerUid = 11), null)
            val first = dao.accountPage(10, types, "author", null, null, null, 1).single()
            val next = dao.accountPage(10, types, "author", first.viewedAt, first.targetType, first.targetId, 1).single()
            assertEquals(illust, first)
            assertEquals(novel, next)
            assertEquals(illust.copy(viewerUid = 11), dao.accountPage(11, types, null, null, null, null, 1).single())
            assertEquals(legacy, dao.devicePage(0, types, null, null, null, null, 31).single())

            dao.removePendingVisits(11)
            db.openHelper.readableDatabase.query("SELECT viewer_uid FROM browse_history_operation").use { pending ->
                assertTrue(pending.moveToFirst())
                assertEquals(10L, pending.getLong(0))
            }
            dao.delete(10, first.targetType, first.targetId)
            assertEquals(novel, dao.accountPage(10, types, null, null, null, null, 1).single())
        } finally {
            db.close()
        }
    }

    private fun hasIndex(db: SupportSQLiteDatabase, table: String, index: String): Boolean =
        db.query("PRAGMA index_list('$table')").use { cursor ->
            val nameColumn = cursor.getColumnIndexOrThrow("name")
            while (cursor.moveToNext()) {
                if (cursor.getString(nameColumn) == index) return true
            }
            false
        }

    private companion object {
        const val DB_NAME = "app-database-migration-test.db"
        const val EARLIEST_SCHEMA_VERSION = 25

        /** 与 MIGRATION_43_44 里的 CREATE INDEX 一一对应。 */
        val V44_INDICES = listOf(
            "tag_mute_table" to "index_tag_mute_table_type_searchTime_id",
            "search_table" to "index_search_table_pinned_searchTime",
            "feature_table" to "index_feature_table_dateTime",
            "illust_table" to "index_illust_table_time",
            "general_table" to "index_general_table_recordType_updatedTime_id",
            "illust_download_table" to "index_illust_download_table_downloadTime",
        )
    }
}
