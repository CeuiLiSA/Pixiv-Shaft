package ceui.lisa.database

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 覆盖 [AppDatabase.MIGRATION_52_53]（#1463 统一自定义文件夹）：
 * 1. 创建 `user_folder_table` 与 `user_folder_item_table` 及全部复合索引；
 * 2. 开启外键约束时删除文件夹自动 `ON DELETE CASCADE` 级联删除成员归属；
 * 3. `EXPLAIN QUERY PLAN` 验证按 `(folderId, itemKey)` 与 `(ownerUid, itemKey)` 走索引，无全表扫。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppDatabaseMigration52To53Test {

    private lateinit var helper: SupportSQLiteOpenHelper
    private lateinit var db: SupportSQLiteDatabase

    @Before
    fun setUp() {
        val config = SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
            .name(null)
            .callback(object : SupportSQLiteOpenHelper.Callback(52) {
                override fun onCreate(db: SupportSQLiteDatabase) = Unit
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        helper = FrameworkSQLiteOpenHelperFactory().create(config)
        db = helper.writableDatabase
        db.execSQL("PRAGMA foreign_keys = ON")
    }

    @After
    fun tearDown() {
        helper.close()
    }

    @Test
    fun `migration 52 to 53 creates folder tables indices and cascades item deletes`() {
        AppDatabase.MIGRATION_52_53.migrate(db)

        db.execSQL(
            "INSERT INTO user_folder_table (id, ownerUid, name, description, colorHex, material, sortOrder, createdAt, updatedAt) " +
                "VALUES (10, 1001, '灵感库', '画师与收藏', '#5227FF', 1, 0, 1000, 1000)",
        )
        db.execSQL(
            "INSERT INTO user_folder_item_table " +
                "(folderId, ownerUid, itemKey, itemType, targetId, title, subtitle, avatarUrl, previewImageUrl, metaJson, addedAt) " +
                "VALUES (10, 1001, 'artist:88881', 'artist', '88881', '米山舞', '@yoneyamai', '', '', '{}', 1001), " +
                "(10, 1001, 'artlist:4201', 'artlist', '4201', '蓝调精选', 'CeuiLiSA', '', '', '{}', 1002), " +
                "(10, 1001, 'btag:illust:public:R-18G / 风景 #光影', 'bookmark_tag', 'R-18G / 风景 #光影', 'R-18G / 风景 #光影', '', '', '', '{\"workType\":\"illust\",\"restrict\":\"public\"}', 1003)",
        )

        db.query("SELECT COUNT(*) FROM user_folder_item_table WHERE folderId = 10").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(3, c.getInt(0))
        }

        // 验证核心索引存在并被查询计划命中
        val byOwnerKeyPlan = explain(
            "SELECT 1 FROM user_folder_item_table WHERE ownerUid = 1001 AND itemKey = 'artist:88881'",
        )
        assertTrue(
            "expected ownerUid_itemKey index in plan: $byOwnerKeyPlan",
            byOwnerKeyPlan.any { it.contains("index_user_folder_item_table_ownerUid_itemKey") },
        )

        val byFolderOrderPlan = explain(
            "SELECT * FROM user_folder_table WHERE ownerUid = 1001 ORDER BY sortOrder ASC, updatedAt DESC",
        )
        assertTrue(
            "expected ownerUid_sortOrder_updatedAt index in plan: $byFolderOrderPlan",
            byFolderOrderPlan.any { it.contains("index_user_folder_table_ownerUid_sortOrder_updatedAt") },
        )

        // 删除父文件夹级联删除全部成员行
        db.execSQL("DELETE FROM user_folder_table WHERE id = 10")
        db.query("SELECT COUNT(*) FROM user_folder_item_table WHERE folderId = 10").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
        }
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
