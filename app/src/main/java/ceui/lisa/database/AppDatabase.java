package ceui.lisa.database;

import android.content.Context;
import android.database.Cursor;
import android.os.SystemClock;
import android.util.Pair;

import androidx.annotation.NonNull;
import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;
import androidx.sqlite.db.SupportSQLiteStatement;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import ceui.lisa.feature.FeatureEntity;
import ceui.pixiv.db.DiscoveryDao;
import ceui.pixiv.db.DiscoveryEntity;
import ceui.pixiv.db.GeneralDao;
import ceui.pixiv.db.GeneralEntity;
import ceui.pixiv.db.HistoryCloudAttempt;
import ceui.pixiv.db.HistoryCloudCoverage;
import ceui.pixiv.db.HistoryCloudDao;
import ceui.pixiv.db.HistoryCloudDeleteMark;
import ceui.pixiv.db.HistoryCloudMember;
import ceui.pixiv.db.HistoryCloudSyncState;
import ceui.pixiv.db.HistoryCloudVisitAck;
import ceui.pixiv.db.HistoryDeadLetter;
import ceui.pixiv.db.HistoryOperation;
import ceui.pixiv.db.HistoryRecord;
import ceui.pixiv.db.HistoryWorkMetaTask;
import ceui.pixiv.db.LocalHistoryDao;
import ceui.pixiv.db.HistoryImportDao;
import ceui.pixiv.db.HistoryImportGuideChoice;
import ceui.pixiv.db.HistoryImportJob;
import ceui.pixiv.db.HistoryImportSkip;
import ceui.pixiv.db.RemoteKey;
import ceui.pixiv.db.folder.UserFolderDao;
import ceui.pixiv.db.folder.UserFolderEntity;
import ceui.pixiv.db.folder.UserFolderItemEntity;
import ceui.pixiv.db.mirror.BookmarkMirrorDao;
import ceui.pixiv.db.mirror.BookmarkMirrorEntity;
import ceui.pixiv.db.mirror.BookmarkMirrorMapper;
import ceui.pixiv.db.mirror.BookmarkMirrorStateEntity;
import ceui.pixiv.db.mirror.BookmarkMirrorTagEntity;
import ceui.pixiv.db.mirror.FollowingArtistProfileDao;
import ceui.pixiv.db.mirror.FollowingArtistProfileEntity;
import ceui.pixiv.db.mirror.FollowingArtistProfileMapper;
import ceui.pixiv.db.mirror.FollowingArtistTagEntity;
import ceui.pixiv.db.mirror.MigrationArtistSeed;
import ceui.pixiv.db.queue.DownloadQueueDao;
import ceui.pixiv.db.queue.DownloadQueueEntity;
import ceui.pixiv.db.synonym.SynonymDao;
import ceui.pixiv.db.synonym.SynonymTagEntity;
import ceui.pixiv.db.synonym.SynonymTargetEntity;
import timber.log.Timber;

@Database(
        entities = {
                IllustHistoryEntity.class, //浏览历史
                DownloadEntity.class, //下载历史
                UserEntity.class, //多用户保存信息
                SearchEntity.class, //搜索历史
                ImageEntity.class, //用不到
                MuteEntity.class, //记录用户屏蔽的标签
                UUIDEntity.class, //记录用户屏蔽的标签
                FeatureEntity.class, //记录用户收藏的精华列表
                DownloadingEntity.class, //记录用户正在下载中的列表
                GeneralEntity.class, // 新增的 GeneralEntity
                RemoteKey.class,
                DiscoveryEntity.class, // 发现池候选作品
                NovelBookmarkEntity.class, // V3 阅读器书签
                NovelAnnotationEntity.class, // V3 阅读器划线/笔记
                NovelReadingStatsEntity.class, // V3 阅读器单本统计
                DailyReadingStatsEntity.class, // V3 阅读器每日统计
                NovelCustomThemeEntity.class, // V3 阅读器自定义主题
                NovelCustomFontEntity.class, // V3 阅读器自定义字体
                ComicBookmarkEntity.class, // V3 漫画阅读器书签
                ComicReadingStatsEntity.class, // V3 漫画阅读器累计统计
                DownloadQueueEntity.class, // 批量下载队列（v33）
                SynonymTargetEntity.class, // 同义词词典-目标标签（v36 建表 / v37 加 lastUsedAt, issue #904/#910）
                SynonymTagEntity.class, // 同义词词典-同义词（v36, issue #904）
                BookmarkMirrorEntity.class, // 收藏镜像主表（v42）
                BookmarkMirrorTagEntity.class, // 收藏镜像标签倒排表（v42）
                BookmarkMirrorStateEntity.class, // 收藏镜像每书架同步状态（v42）
                FollowingArtistProfileEntity.class, // 已关注画师本地档案缓存（v48，#1418）
                FollowingArtistTagEntity.class, // 已关注画师本地标签缓存（v48，#1418）
                UserFolderEntity.class, // 统一自定义文件夹（v53，#1463）
                UserFolderItemEntity.class, // 统一文件夹成员归属（画师/画单/收藏标签，v53，#1463）
                HistoryRecord.class,
                HistoryImportJob.class,
                HistoryImportGuideChoice.class,
                HistoryImportSkip.class,
                HistoryOperation.class,
                HistoryDeadLetter.class,
                HistoryWorkMetaTask.class,
                HistoryCloudAttempt.class,
                HistoryCloudCoverage.class,
                HistoryCloudDeleteMark.class,
                HistoryCloudMember.class,
                HistoryCloudSyncState.class,
                HistoryCloudVisitAck.class,
        },
        version = AppDatabase.VERSION,
        exportSchema = true
)
public abstract class AppDatabase extends RoomDatabase {

    public static final int VERSION = 55;
    public static final String DATABASE_NAME = "roomDemo-database";

    /** 迁移/开库相关日志的 tag。升级出问题时 `adb logcat -s AppDatabase` 一把抓。 */
    private static final String TAG = "AppDatabase";

    private static final Migration MIGRATION_23_24 = new Migration(23, 24) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE feature_table ADD COLUMN seriesId INTEGER NOT NULL DEFAULT 0");
        }
    };
    private static final Migration MIGRATION_24_25 = new Migration(24, 25) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE search_table ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0");
        }
    };
    // 迁移 25 -> 26 (创建 general_table)
    private static final Migration MIGRATION_25_26 = new Migration(25, 26) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS general_table (" +
                            "id INTEGER NOT NULL, " +  // id 字段，非空
                            "recordType INTEGER NOT NULL, " +  // recordType 字段，非空
                            "json TEXT NOT NULL, " +
                            "entityType INTEGER NOT NULL, " +
                            "updatedTime INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000), " +
                            "PRIMARY KEY(id, recordType)" +  // 复合主键
                            ")"
            );
        }
    };
    private static final Migration MIGRATION_26_27 = new Migration(26, 27) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            // 创建 remote_keys 表，带 lastUpdatedTime 字段
            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS remote_keys (" +
                            "recordType INTEGER NOT NULL PRIMARY KEY, " +
                            "nextPageUrl TEXT, " +
                            "lastUpdatedTime INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)" +
                            ")"
            );
        }
    };
    private static final Migration MIGRATION_27_28 = new Migration(27, 28) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            // 创建 discovery_table 发现池表
            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS discovery_table (" +
                            "illustId INTEGER NOT NULL PRIMARY KEY, " +
                            "illustJson TEXT NOT NULL, " +
                            "score REAL NOT NULL, " +
                            "source TEXT NOT NULL, " +
                            "collectedTime INTEGER NOT NULL, " +
                            "shown INTEGER NOT NULL DEFAULT 0" +
                            ")"
            );
        }
    };
    private static final Migration MIGRATION_28_29 = new Migration(28, 29) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            // discovery_table 新增 authorId 列，用于采样时的画师去重（避免逐条 JSON 反序列化）
            database.execSQL(
                    "ALTER TABLE discovery_table ADD COLUMN authorId INTEGER NOT NULL DEFAULT 0"
            );
        }
    };
    // 迁移 29 -> 30：V3 阅读器新增 6 张表（书签、划线/笔记、单本统计、每日统计、自定义主题、自定义字体）
    private static final Migration MIGRATION_29_30 = new Migration(29, 30) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS novel_bookmark_table (" +
                            "bookmarkId INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                            "novelId INTEGER NOT NULL, " +
                            "charIndex INTEGER NOT NULL, " +
                            "pageIndex INTEGER NOT NULL, " +
                            "preview TEXT NOT NULL, " +
                            "note TEXT NOT NULL DEFAULT '', " +
                            "createdTime INTEGER NOT NULL" +
                            ")"
            );
            database.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_novel_bookmark_table_novelId ON novel_bookmark_table(novelId)"
            );
            database.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_novel_bookmark_table_createdTime ON novel_bookmark_table(createdTime)"
            );

            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS novel_annotation_table (" +
                            "annotationId INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                            "novelId INTEGER NOT NULL, " +
                            "charStart INTEGER NOT NULL, " +
                            "charEnd INTEGER NOT NULL, " +
                            "excerpt TEXT NOT NULL, " +
                            "note TEXT NOT NULL DEFAULT '', " +
                            "color INTEGER NOT NULL, " +
                            "kind INTEGER NOT NULL DEFAULT 0, " +
                            "createdTime INTEGER NOT NULL, " +
                            "updatedTime INTEGER NOT NULL" +
                            ")"
            );
            database.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_novel_annotation_table_novelId ON novel_annotation_table(novelId)"
            );
            database.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_novel_annotation_table_novelId_charStart ON novel_annotation_table(novelId, charStart)"
            );

            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS novel_reading_stats_table (" +
                            "novelId INTEGER NOT NULL PRIMARY KEY, " +
                            "lastCharIndex INTEGER NOT NULL DEFAULT 0, " +
                            "lastPageIndex INTEGER NOT NULL DEFAULT 0, " +
                            "totalPageCount INTEGER NOT NULL DEFAULT 0, " +
                            "lastReadTime INTEGER NOT NULL DEFAULT 0, " +
                            "firstReadTime INTEGER NOT NULL DEFAULT 0, " +
                            "openCount INTEGER NOT NULL DEFAULT 0, " +
                            "totalDurationMs INTEGER NOT NULL DEFAULT 0, " +
                            "totalFlips INTEGER NOT NULL DEFAULT 0, " +
                            "totalCharsRead INTEGER NOT NULL DEFAULT 0, " +
                            "completed INTEGER NOT NULL DEFAULT 0" +
                            ")"
            );

            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS novel_daily_reading_stats_table (" +
                            "dayEpoch INTEGER NOT NULL PRIMARY KEY, " +
                            "durationMs INTEGER NOT NULL DEFAULT 0, " +
                            "charsRead INTEGER NOT NULL DEFAULT 0, " +
                            "flipCount INTEGER NOT NULL DEFAULT 0, " +
                            "novelsTouched INTEGER NOT NULL DEFAULT 0" +
                            ")"
            );

            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS novel_custom_theme_table (" +
                            "themeId INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                            "name TEXT NOT NULL, " +
                            "backgroundColor INTEGER NOT NULL, " +
                            "textColor INTEGER NOT NULL, " +
                            "secondaryTextColor INTEGER NOT NULL, " +
                            "accentColor INTEGER NOT NULL, " +
                            "linkColor INTEGER NOT NULL, " +
                            "selectionColor INTEGER NOT NULL, " +
                            "highlightColor INTEGER NOT NULL, " +
                            "dividerColor INTEGER NOT NULL, " +
                            "chapterTitleColor INTEGER NOT NULL, " +
                            "isDark INTEGER NOT NULL, " +
                            "backgroundImagePath TEXT, " +
                            "createdTime INTEGER NOT NULL" +
                            ")"
            );

            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS novel_custom_font_table (" +
                            "fontId INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                            "displayName TEXT NOT NULL, " +
                            "relativePath TEXT NOT NULL, " +
                            "originalUri TEXT NOT NULL, " +
                            "byteSize INTEGER NOT NULL, " +
                            "installedTime INTEGER NOT NULL" +
                            ")"
            );
        }
    };
    private static final Migration MIGRATION_31_32 = new Migration(31, 32) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS comic_reading_stats_table (" +
                            "illustId INTEGER NOT NULL PRIMARY KEY, " +
                            "lastPageIndex INTEGER NOT NULL DEFAULT 0, " +
                            "totalPageCount INTEGER NOT NULL DEFAULT 0, " +
                            "lastReadTime INTEGER NOT NULL DEFAULT 0, " +
                            "firstReadTime INTEGER NOT NULL DEFAULT 0, " +
                            "openCount INTEGER NOT NULL DEFAULT 0, " +
                            "totalDurationMs INTEGER NOT NULL DEFAULT 0, " +
                            "totalFlips INTEGER NOT NULL DEFAULT 0, " +
                            "completed INTEGER NOT NULL DEFAULT 0" +
                            ")"
            );
        }
    };
    private static final Migration MIGRATION_30_31 = new Migration(30, 31) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS comic_bookmark_table (" +
                            "bookmarkId INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                            "illustId INTEGER NOT NULL, " +
                            "pageIndex INTEGER NOT NULL, " +
                            "totalPages INTEGER NOT NULL, " +
                            "preview_url TEXT NOT NULL, " +
                            "note TEXT NOT NULL, " +
                            "createdTime INTEGER NOT NULL" +
                            ")"
            );
            database.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_comic_bookmark_table_illustId " +
                            "ON comic_bookmark_table (illustId)"
            );
        }
    };
    // 迁移 32 -> 33：批量下载持久化队列表
    private static final Migration MIGRATION_32_33 = new Migration(32, 33) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS download_queue (" +
                            "id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                            "illustId INTEGER NOT NULL, " +
                            "type TEXT NOT NULL, " +
                            "seq INTEGER NOT NULL, " +
                            "sourceTag TEXT NOT NULL, " +
                            "status TEXT NOT NULL, " +
                            "errorMsg TEXT, " +
                            "retryCount INTEGER NOT NULL DEFAULT 0, " +
                            "createdAt INTEGER NOT NULL, " +
                            "finishedAt INTEGER" +
                            ")"
            );
            database.execSQL("CREATE INDEX IF NOT EXISTS index_download_queue_status ON download_queue(status)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_download_queue_seq ON download_queue(seq)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_download_queue_illustId ON download_queue(illustId)");
        }
    };
    // 关于 "ONE downloading" 不变量：原本计划用 partial unique index 在 DB 层强制
    //   CREATE UNIQUE INDEX uniq_download_queue_one_downloading ON download_queue(status) WHERE status = 'DOWNLOADING'
    // 但 androidx.room.Index 不支持 partial 索引（无 where 子句），手写 migration 加索引会让
    // Room 启动时 validateMigration 失败。改为 QueueDownloadManager.consumeUntilEmpty 里
    // mark DOWNLOADING 前 count 一次的运行时检查；reasonable，因为只有一个 consumer 写状态。

    // 迁移 33 -> 34：download_queue 加 illustGson 列。入队时序列化 Illust 进 DB，
    // 让 consumer / 队列 tab 显示 都不必再打 getIllustByID（冷启动 100+ PENDING 一拥而上
    // 会被 pixiv 429）。老行的 illustGson 为 null，consumer 会 fallback 到 API。
    private static final Migration MIGRATION_33_34 = new Migration(33, 34) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE download_queue ADD COLUMN illustGson TEXT");
        }
    };
    // 迁移 34 -> 35：固定标签存预览 illust json（shape 见 SearchEntity.previewIllustsJson）
    private static final Migration MIGRATION_34_35 = new Migration(34, 35) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE search_table ADD COLUMN previewIllustsJson TEXT");
        }
    };
    // 迁移 35 -> 36：同义词词典两张表（issue #904 按标签收藏优化）
    // 目标标签（收藏夹标签）<- 1:N -> 同义词标签（作品标签别名，备注不参与匹配）
    private static final Migration MIGRATION_35_36 = new Migration(35, 36) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS synonym_target_table (" +
                            "id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                            "name TEXT NOT NULL, " +
                            "createdAt INTEGER NOT NULL" +
                            ")"
            );
            database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_synonym_target_table_name ON synonym_target_table(name)");
            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS synonym_tag_table (" +
                            "id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                            "targetId INTEGER NOT NULL, " +
                            "name TEXT NOT NULL, " +
                            "remark TEXT, " +
                            "createdAt INTEGER NOT NULL" +
                            ")"
            );
            database.execSQL("CREATE INDEX IF NOT EXISTS index_synonym_tag_table_targetId ON synonym_tag_table(targetId)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_synonym_tag_table_name ON synonym_tag_table(name)");
        }
    };
    // 迁移 36 -> 37：目标标签加 lastUsedAt（issue #910）。「添加为同义词」/「移动」菜单改按最近使用排序，
    // 旧行回填为 createdAt（与原「按创建时间倒序」行为一致，不会打乱已有顺序）。
    private static final Migration MIGRATION_36_37 = new Migration(36, 37) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE synonym_target_table ADD COLUMN lastUsedAt INTEGER NOT NULL DEFAULT 0");
            database.execSQL("UPDATE synonym_target_table SET lastUsedAt = createdAt");
        }
    };

    /**
     * v37 -> v38：给 illust_download_table 加索引列 illustId。
     * hasDownloadRecordByIllustId 从对 illustGson blob 的全表 LIKE 扫描（30000+ 行、2GB+，
     * 单次几百 ms~秒级、烧 CPU 又占读连接 → 详情/头像页发涩）改走索引 O(log n)。
     * ADD COLUMN 是 O(1) 不重写行；存量行 illustId 先留 0，由 DownloadIdBackfill 后台一次性
     * 回填。索引名必须与 Room 由 @Index("illustId") 生成的一致：index_<table>_<column>。
     */
    private static final Migration MIGRATION_37_38 = new Migration(37, 38) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE illust_download_table ADD COLUMN illustId INTEGER NOT NULL DEFAULT 0");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_illust_download_table_illustId ON illust_download_table(illustId)");
        }
    };

    // 迁移 38 -> 39：feeds 框架「本地优先」首屏快照表。一个可缓存 feed 一行、自我覆盖，
    // 只存首屏原始响应 JSON（往后翻页仍走网络）。cacheKey 含账号命名空间；savedAt 建索引
    // 供 LRU 淘汰 / 过期判定排序。v45 起快照改存文件，这张表已删除。
    private static final Migration MIGRATION_38_39 = new Migration(38, 39) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS feed_cache_table (" +
                            "cacheKey TEXT NOT NULL PRIMARY KEY, " +
                            "schemaVersion INTEGER NOT NULL, " +
                            "payloadJson TEXT NOT NULL, " +
                            "nextCursor TEXT, " +
                            "savedAt INTEGER NOT NULL" +
                            ")"
            );
            database.execSQL("CREATE INDEX IF NOT EXISTS index_feed_cache_table_savedAt ON feed_cache_table(savedAt)");
        }
    };

    // 迁移 39 -> 40：删掉 illust_recmd_table（五年前的简陋版"本地优先"调试表——localData()/
    // showDataBase() 从未被真正触发过，已被 feeds 框架的 FeedFirstPageCache 取代）。
    private static final Migration MIGRATION_39_40 = new Migration(39, 40) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("DROP TABLE IF EXISTS illust_recmd_table");
        }
    };

    /**
     * v40 -> v41：给 illust_download_table 加 page 列 + (illustId, page) 复合索引。
     *
     * 之前"这一页下过没"只能用 FileCreator.customFileName 算出**当前模板**下的文件名去查
     * 主键 —— 用户换过命名模板、或记录是 DownloadImporter 从旧版命名的文件扫进来的
     * （issue #953），就永远查不中：徽标显示未下载、「已存在则跳过」失效、详情页也复用不了
     * 本地文件。加这一列后按 (作品, 页码) 查，跟文件叫什么名字彻底解耦。
     *
     * ADD COLUMN 是 O(1) 不重写行；存量行 page 先留 -1（= 未知，查询自然落空并退回旧的
     * fileName 路径，无回归），由 DownloadPageBackfill 后台一次性回填。
     * 索引名必须与 Room 由 @Index({"illustId","page"}) 生成的一致：index_<table>_<col>_<col>。
     */
    private static final Migration MIGRATION_40_41 = new Migration(40, 41) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE illust_download_table ADD COLUMN page INTEGER NOT NULL DEFAULT -1");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_illust_download_table_illustId_page ON illust_download_table(illustId, page)");
        }
    };

    /**
     * v41 -> v42：收藏镜像三张表（主表 / 标签倒排表 / 每书架同步状态）。
     *
     * 建表而不改表，所以对存量数据零影响；建完是空的，由
     * {@link ceui.pixiv.db.mirror.BookmarkMirrorService} 在用户第一次打开收藏页时
     * 限速后台回填。索引数量偏多是**故意的**：这张表存在的全部意义就是让「按收藏顺序倒序 /
     * 按作者 / 按热度 / 按年份 / 按标签」这些服务端给不了的排序筛选在本地即时出结果，
     * 而写入只发生在每 5 秒一页的后台回填里，写放大完全不在用户感知路径上。
     *
     * 索引名必须与 Room 由 @Index 生成的一致：index_&lt;table&gt;_&lt;col&gt;_&lt;col&gt;…
     */
    private static final Migration MIGRATION_41_42 = new Migration(41, 42) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS bookmark_mirror_table (" +
                            "shelfKey TEXT NOT NULL, " +
                            "targetId INTEGER NOT NULL, " +
                            "ownerUid INTEGER NOT NULL, " +
                            "contentType INTEGER NOT NULL, " +
                            "restrictCode INTEGER NOT NULL, " +
                            "bookmarkSeq INTEGER NOT NULL, " +
                            "payloadJson TEXT NOT NULL, " +
                            "title TEXT NOT NULL, " +
                            "authorId INTEGER NOT NULL, " +
                            "authorName TEXT NOT NULL, " +
                            "workType TEXT NOT NULL, " +
                            "pageCount INTEGER NOT NULL, " +
                            "width INTEGER NOT NULL, " +
                            "height INTEGER NOT NULL, " +
                            "aspectRatio REAL NOT NULL, " +
                            "orientation INTEGER NOT NULL, " +
                            "totalBookmarks INTEGER NOT NULL, " +
                            "totalView INTEGER NOT NULL, " +
                            "textLength INTEGER NOT NULL, " +
                            "createDateMs INTEGER NOT NULL, " +
                            "aiType INTEGER NOT NULL, " +
                            "xRestrict INTEGER NOT NULL, " +
                            "sanityLevel INTEGER NOT NULL, " +
                            "isVisible INTEGER NOT NULL, " +
                            "isMuted INTEGER NOT NULL, " +
                            "seriesId INTEGER NOT NULL, " +
                            "tagCount INTEGER NOT NULL, " +
                            "searchText TEXT NOT NULL, " +
                            "syncedAt INTEGER NOT NULL, " +
                            "generation INTEGER NOT NULL, " +
                            "PRIMARY KEY(shelfKey, targetId)" +
                            ")"
            );
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_bookmarkSeq ON bookmark_mirror_table(shelfKey, bookmarkSeq)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_createDateMs ON bookmark_mirror_table(shelfKey, createDateMs)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_totalBookmarks ON bookmark_mirror_table(shelfKey, totalBookmarks)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_totalView ON bookmark_mirror_table(shelfKey, totalView)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_textLength ON bookmark_mirror_table(shelfKey, textLength)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_title ON bookmark_mirror_table(shelfKey, title)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_authorId_bookmarkSeq ON bookmark_mirror_table(shelfKey, authorId, bookmarkSeq)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_seriesId ON bookmark_mirror_table(shelfKey, seriesId)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_workType_bookmarkSeq ON bookmark_mirror_table(shelfKey, workType, bookmarkSeq)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_xRestrict_bookmarkSeq ON bookmark_mirror_table(shelfKey, xRestrict, bookmarkSeq)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_aiType_bookmarkSeq ON bookmark_mirror_table(shelfKey, aiType, bookmarkSeq)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_pageCount_bookmarkSeq ON bookmark_mirror_table(shelfKey, pageCount, bookmarkSeq)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_orientation_bookmarkSeq ON bookmark_mirror_table(shelfKey, orientation, bookmarkSeq)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_generation ON bookmark_mirror_table(shelfKey, generation)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_targetId ON bookmark_mirror_table(targetId)");

            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS bookmark_mirror_tag_table (" +
                            "shelfKey TEXT NOT NULL, " +
                            "targetId INTEGER NOT NULL, " +
                            "tagName TEXT NOT NULL, " +
                            "displayName TEXT NOT NULL, " +
                            "translatedName TEXT NOT NULL, " +
                            "PRIMARY KEY(shelfKey, targetId, tagName)" +
                            ")"
            );
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_tag_table_shelfKey_tagName ON bookmark_mirror_tag_table(shelfKey, tagName)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_tag_table_shelfKey_targetId ON bookmark_mirror_tag_table(shelfKey, targetId)");
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_tag_table_targetId ON bookmark_mirror_tag_table(targetId)");

            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS bookmark_mirror_state_table (" +
                            "shelfKey TEXT NOT NULL, " +
                            "ownerUid INTEGER NOT NULL, " +
                            "contentType INTEGER NOT NULL, " +
                            "restrictCode INTEGER NOT NULL, " +
                            "phase INTEGER NOT NULL, " +
                            "nextUrl TEXT, " +
                            "generation INTEGER NOT NULL, " +
                            "nextBackfillSeq INTEGER NOT NULL, " +
                            "headSeqCursor INTEGER NOT NULL, " +
                            "headBlockCeiling INTEGER NOT NULL, " +
                            "pagesThisRun INTEGER NOT NULL, " +
                            "itemsThisRun INTEGER NOT NULL, " +
                            "firstCompletedAt INTEGER NOT NULL, " +
                            "lastSyncedAt INTEGER NOT NULL, " +
                            "lastFullSweepAt INTEGER NOT NULL, " +
                            "lastErrorAt INTEGER NOT NULL, " +
                            "lastError TEXT, " +
                            "consecutiveFailures INTEGER NOT NULL, " +
                            "cooldownUntil INTEGER NOT NULL, " +
                            "updatedAt INTEGER NOT NULL, " +
                            "PRIMARY KEY(shelfKey)" +
                            ")"
            );
        }
    };

    /**
     * v42 -> v43：收藏镜像主表补 (shelfKey, aspectRatio) 索引，给「宽高比 · 最竖长 / 最横扁」
     * 两个排序用。只加索引不动数据；索引名必须与 Room 由 @Index 生成的一致。
     */
    private static final Migration MIGRATION_42_43 = new Migration(42, 43) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_aspectRatio ON bookmark_mirror_table(shelfKey, aspectRatio)");
        }
    };

    /**
     * v43 -> v44：给「按时间倒序取最新 N 条」这一族热查询补索引，**只加索引不动数据**。
     *
     * 这批表此前一个索引都没有，而查询形如 `WHERE <非索引列> ORDER BY <非索引列> LIMIT n`：
     * 执行计划是 `SCAN` + `USE TEMP B-TREE FOR ORDER BY`，代价正比于**表体积**，
     * LIMIT 帮不上忙（扫完排完才取前 n 行）。实测 1.02GB / 5.3 万行：
     * <pre>
     *   SELECT * FROM illust_download_table ORDER BY downloadTime DESC LIMIT 100
     *     无索引 2636 ms   →   有索引 6 ms
     * </pre>
     *
     * 为什么会变成用户可感的卡顿：`ProfileManager.buildProfile` 在**每次冷启动**都对下载表连做
     * 5 次这种查询（paginate(500) / PAGE_SIZE=100），库大了就是几十秒的连续全表扫描；这段时间
     * 磁盘与 CPU 被占满，用户此时点搜索 / 滑动，主线程被饿住，表现为「交互卡顿迟滞」。
     * 实测：3.44GB 库冷启动 buildProfile 23.5 秒，期间开搜索页 2116 ms、掉 235 帧；
     * 同一份库等它跑完再开搜索页只要 369 ms。瓶颈是那段扫描，不是搜索页自己的查询。
     *
     * 代价（真机实测，vivo V2361A）：1.05GB / 5.3 万行的库建这六条索引共 **555 ms**，
     * 20MB 的库 45 ms。建索引本质是一次顺序扫描 + 写一份很小的索引（约 16 字节/行），
     * 不需要额外的空间预算，也不需要进度页。**一次性**，之后永久 O(log n)。
     *
     * 索引名必须与 Room 由 {@code @Index} 生成的完全一致，否则 onValidateSchema 会判不通过。
     */
    private static final Migration MIGRATION_43_44 = new Migration(43, 44) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            final long start = SystemClock.elapsedRealtime();
            // 顺序按「表体积从小到大」：便宜的先落地，日志能看出进展，
            // 真机上万一慢，一眼知道卡在哪张表。
            createIndexGuarded(database, "index_tag_mute_table_type_searchTime_id",
                    "CREATE INDEX IF NOT EXISTS index_tag_mute_table_type_searchTime_id ON tag_mute_table(type, searchTime, id)");
            createIndexGuarded(database, "index_search_table_pinned_searchTime",
                    "CREATE INDEX IF NOT EXISTS index_search_table_pinned_searchTime ON search_table(pinned, searchTime)");
            createIndexGuarded(database, "index_feature_table_dateTime",
                    "CREATE INDEX IF NOT EXISTS index_feature_table_dateTime ON feature_table(dateTime)");
            createIndexGuarded(database, "index_illust_table_time",
                    "CREATE INDEX IF NOT EXISTS index_illust_table_time ON illust_table(time)");
            createIndexGuarded(database, "index_general_table_recordType_updatedTime_id",
                    "CREATE INDEX IF NOT EXISTS index_general_table_recordType_updatedTime_id ON general_table(recordType, updatedTime, id)");
            createIndexGuarded(database, "index_illust_download_table_downloadTime",
                    "CREATE INDEX IF NOT EXISTS index_illust_download_table_downloadTime ON illust_download_table(downloadTime)");
            Timber.tag(TAG).i("MIGRATION_43_44 done in %d ms", SystemClock.elapsedRealtime() - start);
        }
    };

    /**
     * 逐条建索引，失败时把「哪一条、跑了多久、什么错」写清楚再抛。
     *
     * <p>为什么要单独包一层：迁移跑在 Room 的事务里，任何一条抛都会**整体回滚、版本停在 43**，
     * 而 Room 随后会因为 schema 校验不过而让整个库打不开 —— 用户看到的是「App 一开就崩」。
     * 到那一步，日志里唯一能救场的就是「FAILED at index_xxx」这一句，所以必须点名，
     * 不能只丢一个裸栈。异常包成 IllegalStateException 是为了让调用栈第一行就是结论。
     *
     * <p>所有语句都带 {@code IF NOT EXISTS}，所以重复执行是幂等的：上一次因进程被杀回滚、
     * 或者手工补建过其中几条，都不会因此失败。
     *
     * <p><b>失败时为什么不「自动修复」</b>（删库重建 / 把库挪成 .corrupt 换新库）：
     * 那样一个写错的迁移就会把**所有用户的库**清掉，代价远大于崩。崩是可修的热修复 + 用户重试，
     * 删数据不可逆。{@code NonDestructiveOpenHelperFactory} 只在 SQLite 主动报 corruption 时
     * 隔离库，迁移失败不归它管 —— 这是刻意的。
     * 真要救场：{@code adb logcat -s AppDatabase} 看 `MIGRATION_43_44 FAILED at <索引名>`，
     * 版本仍停在 43，下一次启动会原样重试。
     */
    private static void createIndexGuarded(@NonNull SupportSQLiteDatabase database,
                                           @NonNull String indexName,
                                           @NonNull String sql) {
        final long t0 = SystemClock.elapsedRealtime();
        try {
            database.execSQL(sql);
        } catch (RuntimeException e) {
            Timber.tag(TAG).e(e,
                    "MIGRATION_43_44 FAILED at %s after %d ms（迁移将整体回滚，库版本停在 43）",
                    indexName, SystemClock.elapsedRealtime() - t0);
            throw new IllegalStateException("MIGRATION_43_44 failed at " + indexName, e);
        }
        Timber.tag(TAG).i("MIGRATION_43_44 %s ok in %d ms", indexName, SystemClock.elapsedRealtime() - t0);
    }

    /**
     * 迁移 44 -> 45：feeds 首屏快照搬到文件（见 FileFeedCacheBackend），这张表再没有读写方。
     * 不删的话旧行永远留在库里，账号清除时也不会被碰到。内容可由网络重建，直接丢弃。
     */
    private static final Migration MIGRATION_44_45 = new Migration(44, 45) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("DROP TABLE IF EXISTS feed_cache_table");
        }
    };

    /**
     * 迁移 45 -> 46：
     * 1. 回填存量关注镜像（contentType = 2）的 isVisible：此前恒写 1，现按「无可见预览作品即视为已失效」
     *    对齐。除 createDateMs = 0 的空预览行外，也覆盖 v45 写入过 createDateMs > 0 但预览作品全为
     *    visible=false 的行，按 JSON 树精确判定后批量更新；
     * 2. 给 (shelfKey, isVisible, bookmarkSeq) 补复合索引，支撑「已失效作品 / 已失效关注」纯索引扫描。
     */
    static final Migration MIGRATION_45_46 = new Migration(45, 46) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            final long start = SystemClock.elapsedRealtime();
            List<Pair<String, Long>> invisibleRows = new ArrayList<>();
            try (Cursor cursor = database.query(
                    "SELECT shelfKey, targetId, payloadJson FROM bookmark_mirror_table " +
                            "WHERE contentType = 2 AND isVisible = 1 " +
                            "AND (createDateMs = 0 OR payloadJson LIKE '%\"visible\":false%' " +
                            "OR payloadJson LIKE '%\"visible\": false%')")) {
                while (cursor.moveToNext()) {
                    String payload = cursor.getString(2);
                    if (payload != null && !BookmarkMirrorMapper.hasVisiblePreviewWorks(payload)) {
                        invisibleRows.add(new Pair<>(cursor.getString(0), cursor.getLong(1)));
                    }
                }
            }
            if (!invisibleRows.isEmpty()) {
                try (SupportSQLiteStatement stmt = database.compileStatement(
                        "UPDATE bookmark_mirror_table SET isVisible = 0 WHERE shelfKey = ? AND targetId = ?")) {
                    for (Pair<String, Long> row : invisibleRows) {
                        stmt.bindString(1, row.first);
                        stmt.bindLong(2, row.second);
                        stmt.executeUpdateDelete();
                    }
                } catch (IOException e) {
                    Timber.tag(TAG).w(e, "MIGRATION_45_46 close statement failed");
                }
            }
            database.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_bookmark_mirror_table_shelfKey_isVisible_bookmarkSeq " +
                            "ON bookmark_mirror_table(shelfKey, isVisible, bookmarkSeq)");
            Timber.tag(TAG).i("MIGRATION_45_46 done in %d ms (marked %d followings invalid)",
                    SystemClock.elapsedRealtime() - start, invisibleRows.size());
        }
    };

    /** 为已完成作品计数补 (illustId, fileName) 覆盖索引，让全量计数只读较小的索引页。 */
    static final Migration MIGRATION_46_47 = new Migration(46, 47) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("CREATE INDEX IF NOT EXISTS index_illust_download_table_illustId_fileName " +
                    "ON illust_download_table(illustId, fileName)");
        }
    };

    /**
     * 新增已关注画师本地档案表与标签缓存表（#1418），并纯离线从存量关注镜像
     * （`bookmark_mirror_table.contentType = 2`）回填基础作品类型/AI/分级与预览标签，零网络请求。
     */
    static final Migration MIGRATION_47_48 = new Migration(47, 48) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            long start = SystemClock.elapsedRealtime();
            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `following_artist_profile_table` (" +
                            "`ownerUid` INTEGER NOT NULL, " +
                            "`artistId` INTEGER NOT NULL, " +
                            "`comment` TEXT NOT NULL, " +
                            "`bioSearchText` TEXT NOT NULL, " +
                            "`illustCount` INTEGER NOT NULL, " +
                            "`mangaCount` INTEGER NOT NULL, " +
                            "`novelCount` INTEGER NOT NULL, " +
                            "`hasIllust` INTEGER NOT NULL, " +
                            "`hasManga` INTEGER NOT NULL, " +
                            "`hasUgoira` INTEGER NOT NULL, " +
                            "`hasNovel` INTEGER NOT NULL, " +
                            "`hasHandDrawn` INTEGER NOT NULL, " +
                            "`hasAi` INTEGER NOT NULL, " +
                            "`hasSfw` INTEGER NOT NULL, " +
                            "`hasR18` INTEGER NOT NULL, " +
                            "`hasR18G` INTEGER NOT NULL, " +
                            "`hasProfileDetail` INTEGER NOT NULL, " +
                            "`hasFullTags` INTEGER NOT NULL, " +
                            "`updatedAt` INTEGER NOT NULL, " +
                            "PRIMARY KEY(`ownerUid`, `artistId`)" +
                            ")"
            );
            database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_following_artist_profile_table_ownerUid_hasProfileDetail` " +
                            "ON `following_artist_profile_table` (`ownerUid`, `hasProfileDetail`)"
            );
            database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `following_artist_tag_table` (" +
                            "`ownerUid` INTEGER NOT NULL, " +
                            "`artistId` INTEGER NOT NULL, " +
                            "`tagName` TEXT NOT NULL, " +
                            "`displayName` TEXT NOT NULL, " +
                            "`translatedName` TEXT NOT NULL, " +
                            "`workCount` INTEGER NOT NULL, " +
                            "`categoryMask` INTEGER NOT NULL, " +
                            "`searchText` TEXT NOT NULL, " +
                            "PRIMARY KEY(`ownerUid`, `artistId`, `tagName`)" +
                            ")"
            );
            database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_following_artist_tag_table_ownerUid_artistId_workCount` " +
                            "ON `following_artist_tag_table` (`ownerUid`, `artistId`, `workCount`)"
            );
            database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_following_artist_tag_table_ownerUid_tagName` " +
                            "ON `following_artist_tag_table` (`ownerUid`, `tagName`)"
            );

            List<MigrationArtistSeed> seeds = new ArrayList<>();
            long now = System.currentTimeMillis();
            try (Cursor cursor = database.query(
                    "SELECT ownerUid, targetId, authorName, payloadJson " +
                            "FROM bookmark_mirror_table WHERE contentType = 2")) {
                while (cursor.moveToNext()) {
                    long ownerUid = cursor.getLong(0);
                    long artistId = cursor.getLong(1);
                    String authorName = cursor.isNull(2) ? "" : cursor.getString(2);
                    String payload = cursor.isNull(3) ? null : cursor.getString(3);
                    if (payload == null) continue;
                    MigrationArtistSeed seed = FollowingArtistProfileMapper.parsePreviewProfileForMigration(
                            ownerUid, artistId, payload, authorName, now);
                    if (seed != null) {
                        seeds.add(seed);
                    }
                }
            }
            if (!seeds.isEmpty()) {
                try (SupportSQLiteStatement profileStmt = database.compileStatement(
                        "INSERT OR REPLACE INTO following_artist_profile_table (" +
                                "ownerUid, artistId, comment, bioSearchText, " +
                                "illustCount, mangaCount, novelCount, " +
                                "hasIllust, hasManga, hasUgoira, hasNovel, " +
                                "hasHandDrawn, hasAi, hasSfw, hasR18, hasR18G, " +
                                "hasProfileDetail, hasFullTags, updatedAt" +
                                ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
                     SupportSQLiteStatement tagStmt = database.compileStatement(
                             "INSERT OR REPLACE INTO following_artist_tag_table (" +
                                     "ownerUid, artistId, tagName, displayName, " +
                                     "translatedName, workCount, categoryMask, searchText" +
                                     ") VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                    for (MigrationArtistSeed seed : seeds) {
                        FollowingArtistProfileEntity p = seed.getProfile();
                        profileStmt.bindLong(1, p.getOwnerUid());
                        profileStmt.bindLong(2, p.getArtistId());
                        profileStmt.bindString(3, p.getComment());
                        profileStmt.bindString(4, p.getBioSearchText());
                        profileStmt.bindLong(5, p.getIllustCount());
                        profileStmt.bindLong(6, p.getMangaCount());
                        profileStmt.bindLong(7, p.getNovelCount());
                        profileStmt.bindLong(8, p.getHasIllust() ? 1 : 0);
                        profileStmt.bindLong(9, p.getHasManga() ? 1 : 0);
                        profileStmt.bindLong(10, p.getHasUgoira() ? 1 : 0);
                        profileStmt.bindLong(11, p.getHasNovel() ? 1 : 0);
                        profileStmt.bindLong(12, p.getHasHandDrawn() ? 1 : 0);
                        profileStmt.bindLong(13, p.getHasAi() ? 1 : 0);
                        profileStmt.bindLong(14, p.getHasSfw() ? 1 : 0);
                        profileStmt.bindLong(15, p.getHasR18() ? 1 : 0);
                        profileStmt.bindLong(16, p.getHasR18G() ? 1 : 0);
                        profileStmt.bindLong(17, p.getHasProfileDetail() ? 1 : 0);
                        profileStmt.bindLong(18, p.getHasFullTags() ? 1 : 0);
                        profileStmt.bindLong(19, p.getUpdatedAt());
                        profileStmt.executeInsert();

                        for (FollowingArtistTagEntity t : seed.getTags()) {
                            tagStmt.bindLong(1, t.getOwnerUid());
                            tagStmt.bindLong(2, t.getArtistId());
                            tagStmt.bindString(3, t.getTagName());
                            tagStmt.bindString(4, t.getDisplayName());
                            tagStmt.bindString(5, t.getTranslatedName());
                            tagStmt.bindLong(6, t.getWorkCount());
                            tagStmt.bindLong(7, t.getCategoryMask());
                            tagStmt.bindString(8, t.getSearchText());
                            tagStmt.executeInsert();
                        }
                    }
                } catch (IOException e) {
                    Timber.tag(TAG).w(e, "MIGRATION_47_48 close statement failed");
                }
            }
            Timber.tag(TAG).i("MIGRATION_47_48 done in %d ms (seeded %d following artist profiles)",
                    SystemClock.elapsedRealtime() - start, seeds.size());
        }
    };

    /**
     * v48 → v49：为 discovery_table 补充 (shown, score) 复合索引，
     * 消除冷启动 getUnshownIds (WHERE shown = 0 ORDER BY score DESC) 的全表扫描与临时排序。
     */
    static final Migration MIGRATION_48_49 = new Migration(48, 49) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_discovery_table_shown_score` " +
                            "ON `discovery_table` (`shown`, `score`)"
            );
        }
    };

    /**
     * v49 → v50：为 `illust_table` 补充 `(type, time)` 索引，并为 `illust_download_table`
     * 新增持久化 `cardKey` 列与 `(cardKey, downloadTime, fileName)` 覆盖索引（存量行由
     * {@code DownloadCardKeyBackfill} 后台分批回填，不在开库事务内重写整表）。
     */
    static final Migration MIGRATION_49_50 = new Migration(49, 50) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("CREATE INDEX IF NOT EXISTS `index_illust_table_type_time` " +
                    "ON `illust_table` (`type`, `time`)");

            database.execSQL("ALTER TABLE `illust_download_table` " +
                    "ADD COLUMN `cardKey` TEXT NOT NULL DEFAULT ''");
            database.execSQL("CREATE INDEX IF NOT EXISTS `index_illust_download_table_cardKey_downloadTime_fileName` " +
                    "ON `illust_download_table` (`cardKey`, `downloadTime`, `fileName`)");
        }
    };

    static final Migration MIGRATION_50_51 = new Migration(50, 51) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            // History preview builds also used v49 and v50 before these versions were assigned on classic.
            MIGRATION_48_49.migrate(db);
            if (!hasDownloadCardKey(db)) {
                MIGRATION_49_50.migrate(db);
            }
            createBrowseHistoryTables(db);
        }
    };

    private static boolean hasDownloadCardKey(SupportSQLiteDatabase db) {
        try (Cursor columns = db.query("PRAGMA table_info(`illust_download_table`)")) {
            int name = columns.getColumnIndexOrThrow("name");
            while (columns.moveToNext()) {
                if ("cardKey".equalsIgnoreCase(columns.getString(name))) {
                    return true;
                }
            }
            return false;
        }
    }

    static void createBrowseHistoryTables(SupportSQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS browse_history (" +
                "viewer_uid INTEGER NOT NULL, target_type TEXT NOT NULL, target_id INTEGER NOT NULL, " +
                "viewed_at INTEGER NOT NULL, title TEXT, payload TEXT NOT NULL, thumbnail_url TEXT, name TEXT, " +
                "PRIMARY KEY (viewer_uid, target_type, target_id))");
        db.execSQL("CREATE INDEX IF NOT EXISTS index_browse_history_viewer_uid_viewed_at_target_type_target_id " +
                "ON browse_history (viewer_uid ASC, viewed_at DESC, target_type ASC, target_id DESC)");
        db.execSQL("CREATE TABLE IF NOT EXISTS browse_history_operation (" +
                "operation_id TEXT NOT NULL, viewer_uid INTEGER NOT NULL, " +
                "captured_generation TEXT NOT NULL, created_at INTEGER NOT NULL, op TEXT NOT NULL, " +
                "target_type TEXT, target_id INTEGER, viewed_at INTEGER, payload TEXT, enabled INTEGER, " +
                "order_id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS index_browse_history_operation_viewer_uid_order_id " +
                "ON browse_history_operation (viewer_uid, order_id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS index_browse_history_operation_viewer_uid_op_target_type_target_id " +
                "ON browse_history_operation (viewer_uid, op, target_type, target_id)");
        db.execSQL("CREATE TABLE IF NOT EXISTS browse_history_cloud_member (" +
                "viewer_uid INTEGER NOT NULL, target_type TEXT NOT NULL, target_id INTEGER NOT NULL, " +
                "viewed_at INTEGER NOT NULL, title TEXT, name TEXT, thumb_url TEXT, payload TEXT, " +
                "row_version INTEGER NOT NULL, observed_through INTEGER NOT NULL, " +
                "PRIMARY KEY (viewer_uid, target_type, target_id))");
        db.execSQL("CREATE INDEX IF NOT EXISTS index_browse_history_cloud_member_viewer_uid_viewed_at_target_type_target_id " +
                "ON browse_history_cloud_member (viewer_uid ASC, viewed_at DESC, target_type ASC, target_id DESC)");
        db.execSQL("CREATE TABLE IF NOT EXISTS browse_history_cloud_coverage (" +
                "viewer_uid INTEGER NOT NULL, scope_types TEXT NOT NULL, next_cursor TEXT, " +
                "end_of_cloud INTEGER NOT NULL, boundary_time INTEGER, boundary_type TEXT, boundary_id INTEGER, " +
                "observed_through INTEGER NOT NULL, checked_at INTEGER NOT NULL, dirty INTEGER NOT NULL, " +
                "PRIMARY KEY (viewer_uid, scope_types))");
        db.execSQL("CREATE TABLE IF NOT EXISTS browse_history_cloud_sync (" +
                "viewer_uid INTEGER NOT NULL PRIMARY KEY, generation TEXT NOT NULL, changes_cursor TEXT NOT NULL, " +
                "through INTEGER NOT NULL, mutation_base TEXT NOT NULL, mutation_through INTEGER NOT NULL, cloud_enabled INTEGER)");
        db.execSQL("CREATE TABLE IF NOT EXISTS browse_history_cloud_delete (" +
                "viewer_uid INTEGER NOT NULL, target_type TEXT NOT NULL, target_id INTEGER NOT NULL, seq INTEGER NOT NULL, " +
                "PRIMARY KEY (viewer_uid, target_type, target_id))");
        db.execSQL("CREATE TABLE IF NOT EXISTS browse_history_cloud_ack (" +
                "viewer_uid INTEGER NOT NULL, target_type TEXT NOT NULL, target_id INTEGER NOT NULL, " +
                "viewed_at INTEGER NOT NULL, seq INTEGER NOT NULL, PRIMARY KEY (viewer_uid, target_type, target_id))");
        db.execSQL("CREATE TABLE IF NOT EXISTS browse_history_cloud_attempt (" +
                "order_id INTEGER NOT NULL PRIMARY KEY, generation TEXT NOT NULL, base TEXT NOT NULL, " +
                "bound_through INTEGER NOT NULL, attempted INTEGER NOT NULL, " +
                "FOREIGN KEY (order_id) REFERENCES browse_history_operation(order_id) ON DELETE CASCADE)");
    }

    static final Migration MIGRATION_51_52 = new Migration(51, 52) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("CREATE TABLE IF NOT EXISTS browse_history_import (" +
                    "viewer_uid INTEGER NOT NULL PRIMARY KEY, request_id TEXT NOT NULL, " +
                    "all_device INTEGER NOT NULL, allow_cloud INTEGER NOT NULL, stage INTEGER NOT NULL, " +
                    "last_id INTEGER NOT NULL, processed INTEGER NOT NULL, copied INTEGER NOT NULL, " +
                    "failure TEXT, completed INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE IF NOT EXISTS browse_history_import_guide (" +
                    "id INTEGER NOT NULL PRIMARY KEY, hint_pending INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE IF NOT EXISTS browse_history_import_skip (" +
                    "viewer_uid INTEGER NOT NULL, target_type TEXT NOT NULL, target_id INTEGER NOT NULL, " +
                    "PRIMARY KEY (viewer_uid, target_type, target_id))");
        }
    };

    /**
     * v52 → v53：新增统一自定义文件夹与成员归属表（#1463，支持画师 / 画单 / 收藏标签）。
     */
    static final Migration MIGRATION_52_53 = new Migration(52, 53) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("CREATE TABLE IF NOT EXISTS `user_folder_table` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`ownerUid` INTEGER NOT NULL, " +
                    "`name` TEXT NOT NULL, " +
                    "`description` TEXT NOT NULL, " +
                    "`colorHex` TEXT NOT NULL, " +
                    "`material` INTEGER NOT NULL, " +
                    "`sortOrder` INTEGER NOT NULL, " +
                    "`createdAt` INTEGER NOT NULL, " +
                    "`updatedAt` INTEGER NOT NULL)");
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_folder_table_ownerUid_sortOrder_updatedAt` " +
                    "ON `user_folder_table` (`ownerUid`, `sortOrder`, `updatedAt`)");
            db.execSQL("CREATE TABLE IF NOT EXISTS `user_folder_item_table` (" +
                    "`folderId` INTEGER NOT NULL, " +
                    "`ownerUid` INTEGER NOT NULL, " +
                    "`itemKey` TEXT NOT NULL, " +
                    "`itemType` TEXT NOT NULL, " +
                    "`targetId` TEXT NOT NULL, " +
                    "`title` TEXT NOT NULL, " +
                    "`subtitle` TEXT NOT NULL, " +
                    "`avatarUrl` TEXT NOT NULL, " +
                    "`previewImageUrl` TEXT NOT NULL, " +
                    "`metaJson` TEXT NOT NULL, " +
                    "`addedAt` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`folderId`, `itemKey`), " +
                    "FOREIGN KEY(`folderId`) REFERENCES `user_folder_table`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)");
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_folder_item_table_ownerUid_itemKey` " +
                    "ON `user_folder_item_table` (`ownerUid`, `itemKey`)");
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_folder_item_table_ownerUid_itemType_targetId` " +
                    "ON `user_folder_item_table` (`ownerUid`, `itemType`, `targetId`)");
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_folder_item_table_folderId_addedAt` " +
                    "ON `user_folder_item_table` (`folderId`, `addedAt`)");
        }
    };

    private static boolean hasColumn(SupportSQLiteDatabase db, String table, String column) {
        try (Cursor columns = db.query("PRAGMA table_info(`" + table + "`)")) {
            int name = columns.getColumnIndexOrThrow("name");
            while (columns.moveToNext()) {
                if (column.equalsIgnoreCase(columns.getString(name))) {
                    return true;
                }
            }
            return false;
        }
    }

    private static final Migration MIGRATION_53_54 = new Migration(53, 54) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            if (!hasColumn(db, "browse_history_cloud_attempt", "payload_mode")) {
                db.execSQL("ALTER TABLE browse_history_cloud_attempt ADD COLUMN payload_mode TEXT");
            }
            db.execSQL("CREATE TABLE IF NOT EXISTS browse_history_dead_letter (" +
                    "viewer_uid INTEGER NOT NULL, operation_id TEXT NOT NULL, op TEXT NOT NULL, " +
                    "target_type TEXT, target_id INTEGER, viewed_at INTEGER, stage TEXT NOT NULL, " +
                    "error TEXT NOT NULL, rejected_at INTEGER NOT NULL, PRIMARY KEY (viewer_uid, operation_id))");
            db.execSQL("CREATE TABLE IF NOT EXISTS browse_history_work_meta_queue (" +
                    "viewer_uid INTEGER NOT NULL, target_type TEXT NOT NULL, target_id INTEGER NOT NULL, " +
                    "operation_id TEXT NOT NULL, order_id INTEGER NOT NULL, created_at INTEGER NOT NULL, " +
                    "viewed_at INTEGER NOT NULL, payload TEXT NOT NULL, needs_submit INTEGER NOT NULL, " +
                    "PRIMARY KEY (viewer_uid, target_type, target_id))");
            db.execSQL("CREATE INDEX IF NOT EXISTS index_browse_history_work_meta_queue_viewer_uid_order_id " +
                    "ON browse_history_work_meta_queue (viewer_uid, order_id)");
        }
    };

    static final Migration MIGRATION_54_55 = new Migration(54, 55) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            addMetadataColumn(db, "general_table", "metadataRevision");
            addMetadataColumn(db, "bookmark_mirror_table", "metadataRevision");
            addMetadataColumn(db, "bookmark_mirror_table", "previewUrl");
            addMetadataColumn(db, "discovery_table", "metadataRevision");
            addMetadataColumn(db, "illust_download_table", "metadataRevision");
            addMetadataColumn(db, "illust_download_table", "metadataSearchText");
            addMetadataColumn(db, "browse_history", "metadata_revision");
            addMetadataColumn(db, "browse_history", "metadata_viewer_state");
            addMetadataColumn(db, "browse_history_operation", "metadata_revision");
            addMetadataColumn(db, "browse_history_work_meta_queue", "metadata_revision");
            addMetadataColumn(db, "browse_history_cloud_member", "metadata_revision");
            addMetadataColumn(db, "browse_history_cloud_member", "metadata_viewer_state");
        }
    };

    private static void addMetadataColumn(SupportSQLiteDatabase db, String table, String column) {
        if (!hasColumn(db, table, column)) {
            db.execSQL("ALTER TABLE `" + table + "` ADD COLUMN `" + column + "` TEXT");
        }
    }

    private static final Migration[] ALL_MIGRATIONS = {
            MIGRATION_23_24,
            MIGRATION_24_25,
            MIGRATION_25_26,
            MIGRATION_26_27,
            MIGRATION_27_28,
            MIGRATION_28_29,
            MIGRATION_29_30,
            MIGRATION_30_31,
            MIGRATION_31_32,
            MIGRATION_32_33,
            MIGRATION_33_34,
            MIGRATION_34_35,
            MIGRATION_35_36,
            MIGRATION_36_37,
            MIGRATION_37_38,
            MIGRATION_38_39,
            MIGRATION_39_40,
            MIGRATION_40_41,
            MIGRATION_41_42,
            MIGRATION_42_43,
            MIGRATION_43_44,
            MIGRATION_44_45,
            MIGRATION_45_46,
            MIGRATION_46_47,
            MIGRATION_47_48,
            MIGRATION_48_49,
            MIGRATION_49_50,
            MIGRATION_50_51,
            MIGRATION_51_52,
            MIGRATION_52_53,
            MIGRATION_53_54,
            MIGRATION_54_55,
    };

    /**
     * Production and migration tests share one registry so adding a migration cannot update one
     * path while silently leaving the other stale.
     */
    public static Migration[] migrations() {
        return ALL_MIGRATIONS.clone();
    }

    private static AppDatabase INSTANCE;

    // synchronized：同义词词典（issue #904）让后台线程（SelectTagFeedSource 的同义词勾选）也会触发
    // 首次初始化，与主线程并发 check-then-act 会 double-build 两个 RoomDatabase 实例写同一文件。
    public static synchronized AppDatabase getAppDatabase(Context context) {
        if (INSTANCE == null) {
            INSTANCE =
                    Room.databaseBuilder(context.getApplicationContext(), AppDatabase.class, DATABASE_NAME)
                            // allow queries on the main thread.
                            // Don't do this on a real app! See PersistenceBasicSample for an example.
                            //.fallbackToDestructiveMigration()
                            // #1261：默认的 corrupt 处理会把整个库删掉，换成不删数据的版本。
                            // 外面再套一层计时：所有库调用都从这一个咽喉过，卡住时能报出
                            // 「是哪条 SQL、卡了多久」（见 DbCallTracker）。
                            .openHelperFactory(new ceui.pixiv.db.DbTimingHelperFactory(
                                    new NonDestructiveOpenHelperFactory()))
                            .allowMainThreadQueries()
                            .addMigrations(ALL_MIGRATIONS)
                            .build();
        }
        return INSTANCE;
    }

    public static void destroyInstance() {
        INSTANCE = null;
    }

    public abstract DownloadDao downloadDao();

    public abstract SearchDao searchDao();

    public abstract GeneralDao generalDao();

    public abstract LocalHistoryDao localHistoryDao();

    public abstract HistoryImportDao historyImportDao();

    public abstract HistoryCloudDao cloudHistoryDao();

    public abstract DiscoveryDao discoveryDao();

    public abstract NovelBookmarkDao novelBookmarkDao();

    public abstract NovelAnnotationDao novelAnnotationDao();

    public abstract NovelReadingStatsDao novelReadingStatsDao();

    public abstract DailyReadingStatsDao dailyReadingStatsDao();

    public abstract NovelCustomThemeDao novelCustomThemeDao();

    public abstract NovelCustomFontDao novelCustomFontDao();

    public abstract ComicBookmarkDao comicBookmarkDao();

    /** 收藏镜像（v42）：本地整份镜像收藏列表，支撑倒序与花式筛选。 */
    public abstract BookmarkMirrorDao bookmarkMirrorDao();

    /** 已关注画师本地档案与标签缓存（v48，#1418）：纯被动沉淀，零额外批量请求。 */
    public abstract FollowingArtistProfileDao followingArtistProfileDao();

    /** 统一自定义文件夹与成员归属（v53，#1463）。 */
    public abstract UserFolderDao userFolderDao();

    public abstract ComicReadingStatsDao comicReadingStatsDao();

    public abstract DownloadQueueDao downloadQueueDao();

    public abstract SynonymDao synonymDao();


}
