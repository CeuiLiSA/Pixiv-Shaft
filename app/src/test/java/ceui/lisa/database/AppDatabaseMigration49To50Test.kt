package ceui.lisa.database

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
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
 * 覆盖 [AppDatabase.MIGRATION_49_50]：
 * 1. `illust_table` 建立 `(type, time)` 复合索引并被按类型计数命中；
 * 2. `illust_download_table` 新增 `cardKey` 列（默认 `''`，不在迁移事务内重写存量行）并建立
 *    `(cardKey, downloadTime, fileName)` 覆盖索引；
 * 3. `EXPLAIN QUERY PLAN` 验证 `getDoneCardsIndexed` 走覆盖索引分组，无回表与 `TEMP B-TREE FOR GROUP BY`。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppDatabaseMigration49To50Test {

    private lateinit var helper: SupportSQLiteOpenHelper
    private lateinit var db: SupportSQLiteDatabase

    @Before
    fun setUp() {
        val config = SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
            .name(null)
            .callback(object : SupportSQLiteOpenHelper.Callback(49) {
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
    fun `migration 49 to 50 creates indices without rewriting rows and uses covering index for group by`() {
        db.execSQL("INSERT INTO illust_table (illustID, illustJson, time, type) VALUES (1, '{}', 100, 0)")
        db.execSQL("INSERT INTO illust_download_table (fileName, filePath, illustGson, downloadTime, illustId, page) VALUES ('100_p0.png', 'p0', '{}', 10, 100, 0)")

        AppDatabase.MIGRATION_49_50.migrate(db)

        db.query("SELECT cardKey FROM illust_download_table WHERE fileName = '100_p0.png'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("", c.getString(0))
        }

        val donePlan = explain(
            "SELECT cardKey, fileName, COUNT(*) AS pageCount, MAX(downloadTime) AS downloadTime " +
                "FROM illust_download_table GROUP BY cardKey " +
                "ORDER BY downloadTime DESC, cardKey DESC LIMIT 30 OFFSET 0",
        )
        assertTrue(
            "expected covering cardKey index in plan: $donePlan",
            donePlan.any {
                it.contains("USING COVERING INDEX index_illust_download_table_cardKey_downloadTime_fileName")
            },
        )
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
