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
 * 覆盖 [AppDatabase.MIGRATION_47_48]（#1418）：
 * 1. 创建 `following_artist_profile_table` 与 `following_artist_tag_table` 及对应索引；
 * 2. 离线从存量 `bookmark_mirror_table WHERE contentType = 2` 的 `UserPreview` JSON 回填画师属性与预览标签；
 * 3. 非关注行（插画/小说）与损坏 JSON 不崩溃、不误写入；
 * 4. 零网络请求。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppDatabaseMigration47To48Test {

    private lateinit var helper: SupportSQLiteOpenHelper
    private lateinit var db: SupportSQLiteDatabase

    @Before
    fun setUp() {
        val config = SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
            .name(null)
            .callback(object : SupportSQLiteOpenHelper.Callback(47) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(CREATE_BOOKMARK_MIRROR_TABLE_V47)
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
    fun `migration 47 to 48 creates tables and offline-backfills profiles and tags from mirror previews`() {
        // 1. 关注画师：含手绘全年龄插画 + R-18 动图 + AI R-18G 小说
        insertMirrorRow(
            shelfKey = "2:0:100",
            ownerUid = 100L,
            targetId = 2001L,
            contentType = 2,
            payload = """
                {
                  "user": {"id": 2001, "name": "Alice", "account": "alice_px", "comment": "Commission open"},
                  "illusts": [
                    {
                      "id": 10, "type": "illust", "visible": true, "illust_ai_type": 1, "x_restrict": 0,
                      "tags": [{"name": "Genshin", "translated_name": "原神"}]
                    },
                    {
                      "id": 11, "type": "ugoira", "visible": true, "illust_ai_type": 1, "x_restrict": 1,
                      "tags": [{"name": "うごイラ", "translated_name": "动图"}]
                    }
                  ],
                  "novels": [
                    {
                      "id": 12, "visible": true, "novel_ai_type": 2, "x_restrict": 2,
                      "tags": [{"name": "NovelTag", "translated_name": "小说标签"}]
                    }
                  ]
                }
            """.trimIndent(),
        )

        // 2. 损坏 JSON 的关注行：不得导致迁移失败
        insertMirrorRow(
            shelfKey = "2:1:100",
            ownerUid = 100L,
            targetId = 2002L,
            contentType = 2,
            payload = "not-valid-json",
        )

        // 3. 插画收藏行（contentType = 0）：不得写入画师档案表
        insertMirrorRow(
            shelfKey = "0:0:100",
            ownerUid = 100L,
            targetId = 3001L,
            contentType = 0,
            payload = """{"id": 3001, "visible": true}""",
        )

        AppDatabase.MIGRATION_47_48.migrate(db)

        // 验证表与索引创建
        assertTrue(hasIndex("following_artist_profile_table", "index_following_artist_profile_table_ownerUid_hasProfileDetail"))
        assertTrue(hasIndex("following_artist_tag_table", "index_following_artist_tag_table_ownerUid_artistId_workCount"))
        assertTrue(hasIndex("following_artist_tag_table", "index_following_artist_tag_table_ownerUid_tagName"))

        // 验证画师 2001 的属性与简介回填
        db.query(
            """
            SELECT comment, bioSearchText, hasIllust, hasManga, hasUgoira, hasNovel,
                   hasHandDrawn, hasAi, hasSfw, hasR18, hasR18G, hasProfileDetail, hasFullTags
            FROM following_artist_profile_table
            WHERE ownerUid = 100 AND artistId = 2001
            """.trimIndent(),
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Commission open", c.getString(0))
            assertTrue(c.getString(1).contains("alice"))
            assertTrue(c.getString(1).contains("commission open"))
            assertEquals(1, c.getInt(2)) // hasIllust
            assertEquals(0, c.getInt(3)) // hasManga
            assertEquals(1, c.getInt(4)) // hasUgoira
            assertEquals(1, c.getInt(5)) // hasNovel
            assertEquals(1, c.getInt(6)) // hasHandDrawn
            assertEquals(1, c.getInt(7)) // hasAi
            assertEquals(1, c.getInt(8)) // hasSfw
            assertEquals(1, c.getInt(9)) // hasR18
            assertEquals(1, c.getInt(10)) // hasR18G
            assertEquals(0, c.getInt(11)) // hasProfileDetail (仅来自预览，不是完整主页)
            assertEquals(0, c.getInt(12)) // hasFullTags
        }

        // 验证预览标签回填
        val tags = mutableMapOf<String, Pair<String, Int>>()
        db.query(
            "SELECT tagName, translatedName, categoryMask FROM following_artist_tag_table WHERE ownerUid = 100 AND artistId = 2001",
        ).use { c ->
            while (c.moveToNext()) {
                tags[c.getString(0)] = c.getString(1) to c.getInt(2)
            }
        }
        assertEquals("原神" to 1, tags["genshin"])
        assertEquals("动图" to 1, tags["うごイラ"])
        assertEquals("小说标签" to 2, tags["noveltag"])

        // 验证插画行与损坏 JSON 行未误写档案
        db.query("SELECT artistId FROM following_artist_profile_table WHERE ownerUid = 100 AND artistId IN (2002, 3001)").use { c ->
            assertFalse(c.moveToFirst())
        }
    }

    private fun insertMirrorRow(
        shelfKey: String,
        ownerUid: Long,
        targetId: Long,
        contentType: Int,
        payload: String,
    ) {
        db.execSQL(
            """
            INSERT INTO bookmark_mirror_table (
                shelfKey, targetId, ownerUid, contentType, restrictCode, bookmarkSeq,
                payloadJson, title, authorId, authorName, workType, pageCount, width, height,
                aspectRatio, orientation, totalBookmarks, totalView, textLength, createDateMs,
                aiType, xRestrict, sanityLevel, isVisible, isMuted, seriesId, tagCount,
                searchText, syncedAt, generation
            ) VALUES (?, ?, ?, ?, 0, ?, ?, '', ?, '', 'user', 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, '', 0, 1)
            """.trimIndent(),
            arrayOf<Any>(shelfKey, targetId, ownerUid, contentType, -targetId, payload, targetId),
        )
    }

    private fun hasIndex(table: String, index: String): Boolean =
        db.query("PRAGMA index_list('$table')").use { cursor ->
            val nameCol = cursor.getColumnIndexOrThrow("name")
            while (cursor.moveToNext()) {
                if (cursor.getString(nameCol) == index) return true
            }
            false
        }

    private companion object {
        const val CREATE_BOOKMARK_MIRROR_TABLE_V47 =
            "CREATE TABLE IF NOT EXISTS `bookmark_mirror_table` (" +
                "`shelfKey` TEXT NOT NULL, `targetId` INTEGER NOT NULL, `ownerUid` INTEGER NOT NULL, " +
                "`contentType` INTEGER NOT NULL, `restrictCode` INTEGER NOT NULL, `bookmarkSeq` INTEGER NOT NULL, " +
                "`payloadJson` TEXT NOT NULL, `title` TEXT NOT NULL, `authorId` INTEGER NOT NULL, " +
                "`authorName` TEXT NOT NULL, `workType` TEXT NOT NULL, `pageCount` INTEGER NOT NULL, " +
                "`width` INTEGER NOT NULL, `height` INTEGER NOT NULL, `aspectRatio` REAL NOT NULL, " +
                "`orientation` INTEGER NOT NULL, `totalBookmarks` INTEGER NOT NULL, `totalView` INTEGER NOT NULL, " +
                "`textLength` INTEGER NOT NULL, `createDateMs` INTEGER NOT NULL, `aiType` INTEGER NOT NULL, " +
                "`xRestrict` INTEGER NOT NULL, `sanityLevel` INTEGER NOT NULL, `isVisible` INTEGER NOT NULL, " +
                "`isMuted` INTEGER NOT NULL, `seriesId` INTEGER NOT NULL, `tagCount` INTEGER NOT NULL, " +
                "`searchText` TEXT NOT NULL, `syncedAt` INTEGER NOT NULL, `generation` INTEGER NOT NULL, " +
                "PRIMARY KEY(`shelfKey`, `targetId`))"
    }
}
