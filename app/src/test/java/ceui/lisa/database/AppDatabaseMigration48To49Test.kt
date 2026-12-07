package ceui.lisa.database

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 覆盖 [AppDatabase.MIGRATION_48_49]：
 * 1. 为 `discovery_table` 新增 `(shown, score)` 复合索引；
 * 2. 验证 `getUnshownIds` 查询计划命中该索引且不产生临时 B-tree 排序。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppDatabaseMigration48To49Test {

    private lateinit var helper: SupportSQLiteOpenHelper
    private lateinit var db: SupportSQLiteDatabase

    @Before
    fun setUp() {
        val config = SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
            .name(null)
            .callback(object : SupportSQLiteOpenHelper.Callback(48) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(CREATE_DISCOVERY_TABLE_V48)
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        helper = FrameworkSQLiteOpenHelperFactory().create(config)
        db = helper.writableDatabase
    }

    @After
    fun tearDown() {
        helper.close()
    }

    @Test
    fun `migration 48 to 49 adds shown_score index and eliminates temp sort`() {
        db.execSQL(
            "INSERT INTO discovery_table (illustId, illustJson, score, source, collectedTime, shown, authorId) " +
                "VALUES (1001, '{}', 9.5, 'test', 1000, 0, 42)"
        )

        AppDatabase.MIGRATION_48_49.migrate(db)

        assertTrue(hasIndex("discovery_table", "index_discovery_table_shown_score"))

        val plan = queryPlan(
            "SELECT illustId FROM discovery_table WHERE shown = 0 ORDER BY score DESC LIMIT 2000 OFFSET 0"
        )
        assertTrue("Expected index_discovery_table_shown_score in plan: $plan", plan.contains("index_discovery_table_shown_score"))
        assertFalse("Unexpected TEMP B-TREE in plan: $plan", plan.contains("TEMP B-TREE", ignoreCase = true))
    }

    private fun hasIndex(table: String, indexName: String): Boolean {
        db.query("PRAGMA index_list(`$table`)").use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (cursor.getString(nameIdx) == indexName) return true
            }
        }
        return false
    }

    private fun queryPlan(sql: String): String {
        val lines = mutableListOf<String>()
        db.query("EXPLAIN QUERY PLAN $sql").use { cursor ->
            val detailIdx = cursor.getColumnIndex("detail")
            while (cursor.moveToNext()) {
                lines.add(cursor.getString(detailIdx))
            }
        }
        return lines.joinToString("\n")
    }

    private companion object {
        const val CREATE_DISCOVERY_TABLE_V48 =
            "CREATE TABLE IF NOT EXISTS `discovery_table` (" +
                "`illustId` INTEGER NOT NULL, " +
                "`illustJson` TEXT NOT NULL, " +
                "`score` REAL NOT NULL, " +
                "`source` TEXT NOT NULL, " +
                "`collectedTime` INTEGER NOT NULL, " +
                "`shown` INTEGER NOT NULL, " +
                "`authorId` INTEGER NOT NULL, " +
                "PRIMARY KEY(`illustId`))"
    }
}
