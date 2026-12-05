package ceui.lisa.database

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import ceui.lisa.utils.Params
import org.junit.After
import org.junit.Assert.assertEquals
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
 * 1. `illust_table` 建立 `(type, time)` 复合索引并被按类型计数命中；
 * 2. `illust_download_table` 新增 `cardKey` 列、按规则回填存量行并建立 `(cardKey, downloadTime)` 索引；
 * 3. `EXPLAIN QUERY PLAN` 验证 `getDoneCardsIndexed` 走索引分组，无 `TEMP B-TREE FOR GROUP BY`。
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
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `illust_table` (
                            `illustID` INTEGER NOT NULL,
                            `illustJson` TEXT,
                            `time` INTEGER NOT NULL,
                            `type` INTEGER NOT NULL,
                            PRIMARY KEY(`illustID`)
                        )
                        """.trimIndent(),
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `illust_download_table` (
                            `fileName` TEXT NOT NULL,
                            `filePath` TEXT,
                            `taskGson` TEXT,
                            `illustGson` TEXT,
                            `downloadTime` INTEGER NOT NULL,
                            `illustId` INTEGER NOT NULL DEFAULT 0,
                            `page` INTEGER NOT NULL DEFAULT -1,
                            PRIMARY KEY(`fileName`)
                        )
                        """.trimIndent(),
                    )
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
    fun `migration 48 to 49 creates indices, backfills cardKey, and avoids group by temp b-tree`() {
        db.execSQL("INSERT INTO illust_table (illustID, illustJson, time, type) VALUES (1, '{}', 100, 0)")
        db.execSQL("INSERT INTO illust_download_table (fileName, filePath, illustGson, downloadTime, illustId, page) VALUES ('100_p0.png', 'p0', '{}', 10, 100, 0)")
        db.execSQL("INSERT INTO illust_download_table (fileName, filePath, illustGson, downloadTime, illustId, page) VALUES ('${Params.NOVEL_KEY}200', 'n1', '{}', 20, 200, -2)")
        db.execSQL("INSERT INTO illust_download_table (fileName, filePath, illustGson, downloadTime, illustId, page) VALUES ('broken.png', 'b1', '{}', 30, -1, -2)")

        AppDatabase.MIGRATION_48_49.migrate(db)

        val keys = mutableMapOf<String, String>()
        db.query("SELECT fileName, cardKey FROM illust_download_table").use { c ->
            while (c.moveToNext()) {
                keys[c.getString(0)] = c.getString(1)
            }
        }
        assertEquals("illust:100", keys["100_p0.png"])
        assertEquals("novel:${Params.NOVEL_KEY}200", keys["${Params.NOVEL_KEY}200"])
        assertEquals("anon:broken.png", keys["broken.png"])

        val donePlan = explain(
            "SELECT cardKey, fileName, COUNT(*) AS pageCount, MAX(downloadTime) AS downloadTime " +
                "FROM illust_download_table GROUP BY cardKey " +
                "ORDER BY downloadTime DESC, cardKey DESC LIMIT 30 OFFSET 0",
        )
        assertTrue("expected cardKey index in plan: $donePlan", donePlan.any { it.contains("index_illust_download_table_cardKey_downloadTime") })
        assertFalse("unexpected TEMP B-TREE FOR GROUP BY: $donePlan", donePlan.any { it.contains("USE TEMP B-TREE FOR GROUP BY") })

        val countPlan = explain("SELECT COUNT(*) FROM illust_table WHERE type = 0")
        assertTrue("expected type_time index in plan: $countPlan", countPlan.any { it.contains("index_illust_table_type_time") })
    }

    private fun explain(sql: String): List<String> {
        val out = ArrayList<String>()
        db.query("EXPLAIN QUERY PLAN $sql").use { c ->
            val detailIdx = c.getColumnIndex("detail")
            while (c.moveToNext()) {
                out += if (detailIdx >= 0) c.getString(detailIdx) else c.getString(c.columnCount - 1)
            }
        }
        return out
    }
}