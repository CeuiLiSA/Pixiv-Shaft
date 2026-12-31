package ceui.lisa.database;

import android.database.Cursor;
import androidx.annotation.NonNull;
import androidx.room.Dao;
import androidx.room.Delete;
import androidx.room.Ignore;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;
import androidx.room.Transaction;

import java.util.List;
import java.util.Map;

import ceui.lisa.feature.FeatureEntity;
import ceui.pixiv.download.DownloadMetadata;

//保存下载历史记录
// 抽象类而不是接口：Room 2.7 的 KSP 处理器会把 Java 接口里的 default 方法误当成 Kotlin 接口的
// DefaultImpls，生成 DownloadDao.DefaultImpls.xxx(...) 调用而编译失败。抽象类里的具体方法 Room 不碰。
@Dao
public abstract class DownloadDao {
    private static final int RECENT_CARD_WINDOW = 160;
    private static final int RECENT_ROWS_PER_CARD = 12;

    // 仅对 illustId=0 的未回填旧行从 JSON 首个 `"id":数字` 兜底；illustId=-1 是已确认
    // 无顶层 id 的异常行，绝不能回退扫 JSON 把嵌套的 user.id 等误归成作品 id。
    private static final String DONE_ID = "CASE WHEN illustId > 0 THEN illustId " +
            "WHEN illustId = 0 AND instr(illustGson, '\"id\":') > 0 AND " +
            "substr(illustGson, instr(illustGson, '\"id\":') + 5, 1) GLOB '[0-9]' " +
            "THEN CAST(substr(illustGson, instr(illustGson, '\"id\":') + 5) AS INTEGER) " +
            "ELSE -1 END";
    // 已完成 illustId 回填的稳态分组键：完全不引用 illustGson，避免 SQLite 在 GROUP BY
    // 排序器中把全表 GB 级 JSON blob 拷贝进临时 B-tree。
    private static final String DONE_KEY_INDEXED = "CASE WHEN instr(fileName, :novelKey) > 0 " +
            "THEN 'novel:' || fileName WHEN illustId > 0 " +
            "THEN 'illust:' || illustId ELSE 'anon:' || fileName END";
    // 自定义文件名可能不带作品 ID，尚未补全的导入行也没有搜索摘要。
    private static final String DONE_SEARCH = "fileName LIKE :keyword ESCAPE '!' OR " +
            "(illustId > 0 AND CAST(illustId AS TEXT) LIKE :keyword ESCAPE '!') OR " +
            "metadataSearchText LIKE :keyword ESCAPE '!'";
    private static final String DONE_KEY = "CASE WHEN instr(fileName, :novelKey) > 0 " +
            "THEN 'novel:' || fileName WHEN (" + DONE_ID + ") > 0 " +
            "THEN 'illust:' || (" + DONE_ID + ") ELSE 'anon:' || fileName END";

    /**
     * 添加一个下载记录
     *
     * @param illustTask
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public abstract void insert(DownloadEntity illustTask);

    /**
     * 统一的下载记录写入口：插入前若 illustId 未定（<=0），先由 illustGson 顶层 "id" 算出，
     * 保证每条新行都带正确 illustId —— 否则 [DownloadIdBackfill] 跑完后新行 illustId=0，
     * 索引查不到 → “已下载”徽标误判成没下过。调用方若已知 id 可先 {@code setIllustId(...)}
     * 跳过解析（Manager 下载完成分支就直接传 illust.id）。所有往 illust_download_table 写
     * DownloadEntity 的地方都必须走这个而不是裸 {@link #insert(DownloadEntity)}。
     */
    public static String computeCardKey(String fileName, long illustId) {
        String name = fileName == null ? "" : fileName;
        if (name.contains(ceui.lisa.utils.Params.NOVEL_KEY)) {
            return "novel:" + name;
        }
        if (illustId > 0L) {
            return "illust:" + illustId;
        }
        return "anon:" + name;
    }

    public void insertDownload(DownloadEntity entity) {
        if (entity.getIllustId() <= 0L) {
            entity.setIllustId(DownloadIdExtractor.extractIllustId(entity.getIllustGson()));
        }
        entity.setCardKey(computeCardKey(entity.getFileName(), entity.getIllustId()));
        insert(entity);
    }

    /**
     * 批量写入且**不覆盖**已有行 —— 只给 {@code DownloadImporter}（扫描导入本地文件，
     * issue #953）用。
     *
     * 绝不能让导入走 {@link #insertDownload}：那条路是 REPLACE，而本表主键只有
     * fileName。用户盘上一个同名文件就会把真实下载记录整行顶掉（丢 filePath 和完整
     * illustGson），扫一次目录能静默毁掉一大片记录。IGNORE 语义下已有行原样保留，
     * 导入是纯增量的，重复扫同一个目录也是幂等的。
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract void insertIgnoreAllRaw(List<DownloadEntity> entities);

    public void insertIgnoreAll(List<DownloadEntity> entities) {
        if (entities == null || entities.isEmpty()) return;
        for (DownloadEntity entity : entities) {
            if (entity.getCardKey().isEmpty()) {
                entity.setCardKey(computeCardKey(entity.getFileName(), entity.getIllustId()));
            }
        }
        insertIgnoreAllRaw(entities);
    }

    /**
     * 这批 fileName 里哪些已经在库里 —— 导入前算"将跳过多少"用，让用户在真正写库
     * 之前就看到准确的数字。调用方需按 SQLite 变量上限（999）分片。
     */
    @Query("SELECT fileName FROM illust_download_table WHERE fileName IN (:fileNames)")
    public abstract List<String> filterExistingFileNames(List<String> fileNames);


    @Query("UPDATE illust_download_table SET metadataRevision = '', metadataSearchText = :searchText " +
            "WHERE illustId = :illustId AND instr(fileName, :novelKey) = 0 " +
            "AND (metadataRevision = 'imported' OR (metadataRevision IS NULL AND instr(illustGson, '\"shaft_imported\"') > 0))")
    public abstract void markDownloadMetadataEnriched(long illustId, String novelKey, String searchText);

    @Query("SELECT * FROM illust_download_table WHERE fileName > :after " +
            "AND illustGson IS NOT NULL ORDER BY fileName LIMIT :limit")
    public abstract List<DownloadEntity> legacyMetadataBatch(String after, int limit);

    @Query("UPDATE illust_download_table SET illustGson = NULL, metadataRevision = :revision, " +
            "metadataSearchText = :searchText, illustId = :illustId, cardKey = :cardKey " +
            "WHERE fileName = :fileName AND illustGson = :original AND downloadTime = :downloadTime " +
            "AND metadataRevision IS :previousRevision")
    public abstract int detachDownloadMetadata(String fileName, String original, long downloadTime,
            String previousRevision, long illustId, String cardKey, String revision, String searchText);

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public abstract void insertDownloading(DownloadingEntity entity);

    @Delete
    public abstract void deleteDownloading(DownloadingEntity entity);

    @Query("DELETE FROM illust_downloading_table WHERE fileName = :fileName AND uuid = :taskId")
    public abstract void deleteCompletedDownloadTask(String fileName, String taskId);

    @Transaction
    public void finishDownloadRecord(DownloadEntity record, String taskId) {
        insertDownload(record);
        deleteCompletedDownloadTask(record.getFileName(), taskId);
    }

    /**
     * 删除一条下载记录
     *
     * @param userEntity
     */
    @Delete
    public abstract void delete(DownloadEntity userEntity);

    /**
     * 获取全部下载记录
     *
     * @param limit
     * @param offset
     * @return
     */
    @Query("SELECT * FROM illust_download_table ORDER BY downloadTime DESC LIMIT :limit OFFSET :offset")
    public abstract List<DownloadEntity> getAll(int limit, int offset);

    /**
     * 按作品分页而非按图片行截断。代表文件名属于最大 downloadTime 的行；时间并列时
     * cardKey 保证作品分页顺序稳定。搜索命中任意页即返回整个作品及其完整记录数。
     *
     * <p>按是否存在未回填行（{@code illustId = 0}，走索引 O(log n)）与是否带搜索词分派：
     * 常规路径不引用 {@code illustGson}，搜索路径先在子查询中过滤命中的 {@code cardKey}
     * 再聚合，避免 SQLite 把全表 {@code illustGson} 大字段拷贝进 GROUP BY 排序器。
     */
    public List<DoneDownloadCard> getDoneCards(String novelKey, String keyword, int limit, int offset) {
        boolean idBackfilled = countDownloadsNeedingIdBackfill() == 0;
        boolean cardKeyBackfilled = idBackfilled && !hasRowNeedingCardKeyBackfill();
        if (keyword == null) {
            if (cardKeyBackfilled) {
                long windowEnd = (long) offset + limit;
                if (offset >= 0 && limit > 0 && windowEnd <= RECENT_CARD_WINDOW) {
                    int scanRows = Math.max(256, (int) windowEnd * RECENT_ROWS_PER_CARD);
                    List<DoneDownloadCard> recent = getRecentDoneCardsIndexed(limit, offset, scanRows);
                    if (recent.size() == limit) return recent;
                }
                return getDoneCardsIndexed(limit, offset);
            }
            if (idBackfilled) return getDoneCardsByIllustId(novelKey, limit, offset);
            return getDoneCardsLegacy(novelKey, limit, offset);
        }
        keyword = prepareDoneSearch(keyword);
        if (cardKeyBackfilled) return searchDoneCardsIndexed(keyword, limit, offset);
        if (idBackfilled) return searchDoneCardsByIllustId(novelKey, keyword, limit, offset);
        return searchDoneCardsLegacy(novelKey, keyword, limit, offset);
    }

    public static final class LegacySearchRow {
        public long rowId;
        public long illustId;
        public String illustGson;
        @Ignore public String searchText;
    }

    // 旧 JSON 只用来初筛。转义后的文字可能不含搜索词原文，这类行也需解码后核对。
    @Query("SELECT rowid AS rowId, illustId, illustGson FROM illust_download_table " +
            "WHERE rowid > :after AND metadataSearchText IS NULL AND illustGson IS NOT NULL " +
            "AND (illustGson LIKE :keyword ESCAPE '!' OR instr(illustGson, '\\') > 0) " +
            "ORDER BY rowid LIMIT :limit")
    abstract List<LegacySearchRow> legacySearchCandidates(long after, String keyword, int limit);

    @Query("UPDATE illust_download_table SET metadataSearchText = :text " +
            "WHERE rowid = :rowId AND metadataSearchText IS NULL AND illustGson = :original")
    abstract void fillSearchText(long rowId, String original, String text);

    @Transaction
    public void fillSearchBatch(List<LegacySearchRow> rows) {
        for (LegacySearchRow row : rows) fillSearchText(row.rowId, row.illustGson, row.searchText);
    }

    private String prepareDoneSearch(String keyword) {
        String pattern = "%" + keyword.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        long after = 0;
        final int batchSize = 32;
        while (true) {
            List<LegacySearchRow> rows = legacySearchCandidates(after, pattern, batchSize);
            if (rows.isEmpty()) break;
            // 在事务外解析，避免批量下载期间长时间占用写连接。
            for (LegacySearchRow row : rows) {
                row.searchText = DownloadMetadata.legacySearchText(row.illustGson, row.illustId);
            }
            fillSearchBatch(rows);
            if (rows.size() < batchSize) break;
            after = rows.get(rows.size() - 1).rowId;
        }
        return pattern;
    }

    // Exclude the whole timestamp at the scan boundary so equal-time groups cannot straddle it.
    @Query("SELECT d.cardKey, d.fileName, d.downloadTime, " +
            "(SELECT COUNT(*) FROM illust_download_table c WHERE c.cardKey = d.cardKey) AS pageCount " +
            "FROM illust_download_table d INDEXED BY index_illust_download_table_downloadTime " +
            "WHERE d.downloadTime > COALESCE((SELECT downloadTime FROM illust_download_table " +
            "ORDER BY downloadTime DESC LIMIT 1 OFFSET :scanRows), -9223372036854775808) " +
            "AND NOT EXISTS (SELECT 1 FROM illust_download_table n " +
            "WHERE n.cardKey = d.cardKey AND n.downloadTime > d.downloadTime) " +
            "AND d.fileName = (SELECT MIN(n.fileName) FROM illust_download_table n " +
            "WHERE n.cardKey = d.cardKey AND n.downloadTime = d.downloadTime) " +
            "ORDER BY d.downloadTime DESC, d.cardKey DESC LIMIT :limit OFFSET :offset")
    abstract List<DoneDownloadCard> getRecentDoneCardsIndexed(int limit, int offset, int scanRows);

    @Query("SELECT cardKey, fileName, COUNT(*) AS pageCount, " +
            "MAX(downloadTime) AS downloadTime FROM illust_download_table GROUP BY cardKey " +
            "ORDER BY downloadTime DESC, cardKey DESC LIMIT :limit OFFSET :offset")
    abstract List<DoneDownloadCard> getDoneCardsIndexed(int limit, int offset);

    @Query("SELECT cardKey, fileName, COUNT(*) AS pageCount, " +
            "MAX(downloadTime) AS downloadTime FROM illust_download_table " +
            "WHERE cardKey IN (" +
            "SELECT cardKey FROM illust_download_table " +
            "WHERE " + DONE_SEARCH + ") " +
            "GROUP BY cardKey ORDER BY downloadTime DESC, cardKey DESC LIMIT :limit OFFSET :offset")
    abstract List<DoneDownloadCard> searchDoneCardsIndexed(String keyword, int limit, int offset);

    @Query("SELECT " + DONE_KEY_INDEXED + " AS cardKey, fileName, COUNT(*) AS pageCount, " +
            "MAX(downloadTime) AS downloadTime FROM illust_download_table GROUP BY (" + DONE_KEY_INDEXED + ") " +
            "ORDER BY downloadTime DESC, (" + DONE_KEY_INDEXED + ") DESC LIMIT :limit OFFSET :offset")
    abstract List<DoneDownloadCard> getDoneCardsByIllustId(String novelKey, int limit, int offset);

    @Query("SELECT " + DONE_KEY_INDEXED + " AS cardKey, fileName, COUNT(*) AS pageCount, " +
            "MAX(downloadTime) AS downloadTime FROM illust_download_table " +
            "WHERE (" + DONE_KEY_INDEXED + ") IN (" +
            "SELECT " + DONE_KEY_INDEXED + " FROM illust_download_table " +
            "WHERE " + DONE_SEARCH + ") " +
            "GROUP BY (" + DONE_KEY_INDEXED + ") ORDER BY downloadTime DESC, (" + DONE_KEY_INDEXED + ") DESC LIMIT :limit OFFSET :offset")
    abstract List<DoneDownloadCard> searchDoneCardsByIllustId(String novelKey, String keyword, int limit, int offset);

    @Query("SELECT " + DONE_KEY + " AS cardKey, fileName, COUNT(*) AS pageCount, " +
            "MAX(downloadTime) AS downloadTime FROM illust_download_table GROUP BY (" + DONE_KEY + ") " +
            "ORDER BY downloadTime DESC, (" + DONE_KEY + ") DESC LIMIT :limit OFFSET :offset")
    abstract List<DoneDownloadCard> getDoneCardsLegacy(String novelKey, int limit, int offset);

    @Query("SELECT " + DONE_KEY + " AS cardKey, fileName, COUNT(*) AS pageCount, " +
            "MAX(downloadTime) AS downloadTime FROM illust_download_table " +
            "WHERE (" + DONE_KEY + ") IN (" +
            "SELECT " + DONE_KEY + " FROM illust_download_table " +
            "WHERE " + DONE_SEARCH + ") " +
            "GROUP BY (" + DONE_KEY + ") ORDER BY downloadTime DESC, (" + DONE_KEY + ") DESC LIMIT :limit OFFSET :offset")
    abstract List<DoneDownloadCard> searchDoneCardsLegacy(String novelKey, String keyword, int limit, int offset);

    /** 全库作品计数，和作品分页、搜索使用同一个分组键。 */
    public int countDoneCards(String novelKey, String keyword) {
        boolean indexedOnly = countDownloadsNeedingIdBackfill() == 0;
        if (keyword == null) {
            return indexedOnly
                    ? countDoneCardsIndexed(novelKey)
                    : countDoneCardsLegacy(novelKey);
        }
        keyword = prepareDoneSearch(keyword);
        return indexedOnly
                ? countSearchDoneCardsIndexed(novelKey, keyword)
                : countSearchDoneCardsLegacy(novelKey, keyword);
    }

    // 稳态路径只扫 (illustId, fileName) 覆盖索引：小说与未知 id 每行一张卡，
    // 其余插画按 illustId 分组。索引顺序天然完成去重，不再构造全表字符串键和临时 B-tree。
    @Query("SELECT (SELECT COUNT(*) FROM illust_download_table " +
            "INDEXED BY index_illust_download_table_illustId_fileName " +
            "WHERE instr(fileName, :novelKey) > 0 OR illustId <= 0) + " +
            "(SELECT COUNT(*) FROM (SELECT illustId FROM illust_download_table " +
            "INDEXED BY index_illust_download_table_illustId_fileName " +
            "WHERE illustId > 0 AND instr(fileName, :novelKey) = 0 GROUP BY illustId))")
    abstract int countDoneCardsIndexed(String novelKey);

    @Query("SELECT COUNT(DISTINCT " + DONE_KEY_INDEXED + ") FROM illust_download_table " +
            "WHERE " + DONE_SEARCH)
    abstract int countSearchDoneCardsIndexed(String novelKey, String keyword);

    @Query("SELECT COUNT(DISTINCT " + DONE_KEY + ") FROM illust_download_table")
    abstract int countDoneCardsLegacy(String novelKey);

    @Query("SELECT COUNT(DISTINCT " + DONE_KEY + ") FROM illust_download_table " +
            "WHERE " + DONE_SEARCH)
    abstract int countSearchDoneCardsLegacy(String novelKey, String keyword);

    /** 只投影路径与页码，不重复读取每一页的巨大 illustGson。 */
    @Query("SELECT fileName, filePath, page FROM illust_download_table " +
            "WHERE instr(fileName, :novelKey) = 0 AND " +
            "(illustId = :illustId OR (illustId = 0 AND (" + DONE_ID + ") = :illustId))")
    public abstract List<DownloadedPage> getDoneIllustPages(long illustId, String novelKey);

    /** 删除作品的全部下载记录，且不删除同 id 的小说记录或磁盘文件。 */
    @Query("DELETE FROM illust_download_table WHERE instr(fileName, :novelKey) = 0 AND " +
            "(illustId = :illustId OR (illustId = 0 AND (" + DONE_ID + ") = :illustId))")
    public abstract void deleteDoneIllust(long illustId, String novelKey);

    @Query("SELECT EXISTS(SELECT 1 FROM illust_download_table WHERE illustId = :illustId " +
            "AND (instr(fileName, :novelKey) > 0) = :novel AND metadataRevision IS NOT NULL)")
    public abstract boolean hasDownloadMetadataReference(long illustId, String novelKey, boolean novel);

    @Query("SELECT DISTINCT illustId, instr(fileName, :novelKey) > 0 AS novel, metadataRevision AS revision " +
            "FROM illust_download_table WHERE illustId IN (:ids) AND metadataRevision IS NOT NULL")
    public abstract List<DownloadMetadata.StoredReference> downloadMetadataReferences(List<Long> ids, String novelKey);

    @Query("SELECT EXISTS(SELECT 1 FROM illust_download_table WHERE illustId = :id " +
            "AND (instr(fileName, :novelKey) > 0) = :novel)")
    public abstract boolean hasDownloadWork(long id, String novelKey, boolean novel);

    @Query("SELECT DISTINCT illustId FROM illust_download_table WHERE illustId IN (:ids)")
    public abstract List<Long> downloadWorkIdsAmong(List<Long> ids);

    @Query("SELECT metadataRevision AS revision, illustGson AS inlineJson, MAX(downloadTime) AS recordedAt " +
            "FROM illust_download_table WHERE illustId = :id AND (instr(fileName, :novelKey) > 0) = :novel " +
            "GROUP BY metadataRevision, illustGson")
    public abstract List<DownloadMetadata.ShareSource> metadataShareSources(long id, String novelKey, boolean novel);

    @Query("UPDATE illust_download_table SET metadataRevision = :revision, illustGson = NULL, " +
            "metadataSearchText = COALESCE(metadataSearchText, :searchText) " +
            "WHERE illustId = :id AND (instr(fileName, :novelKey) > 0) = :novel " +
            "AND metadataRevision IS :oldRevision AND illustGson IS :oldInline")
    abstract int repointMetadataSource(long id, String novelKey, boolean novel, String revision, String searchText,
            String oldRevision, String oldInline);

    @Transaction
    public int repointDownloadMetadata(long id, String novelKey, boolean novel, String revision,
            Map<DownloadMetadata.ShareSource, String> searchBySource) {
        int changed = 0;
        for (Map.Entry<DownloadMetadata.ShareSource, String> entry : searchBySource.entrySet()) {
            DownloadMetadata.ShareSource source = entry.getKey();
            changed += repointMetadataSource(id, novelKey, novel, revision, entry.getValue(),
                    source.getRevision(), source.getInlineJson());
        }
        return changed;
    }

    /**
     * 判断是否存在指定插画 id 的下载记录（通过 illustGson 中的 "id":xxx 片段匹配）。
     * 兼容 id 作为最后一个字段（以 `}` 结尾）和非末尾字段（以 `,` 结尾）两种 Gson 序列化顺序。
     */
    @Query("SELECT COUNT(*) > 0 FROM illust_download_table WHERE " +
            "illustGson LIKE '%\"id\":' || :illustId || ',%' OR " +
            "illustGson LIKE '%\"id\":' || :illustId || '}%'")
    public abstract boolean hasDownloadRecordByIllustId(long illustId);

    /**
     * illustId 走索引的 O(log n) 版本，取代 {@link #hasDownloadRecordByIllustId} 对 illustGson
     * blob 的全表 LIKE 扫描（2GB+ 库单次几百 ms~秒级、还烧 CPU 占读连接 → 详情/头像页发涩）。
     * v38 起 illust_download_table 有 illustId 索引列（插入即算、存量后台回填）。回填未完成
     * 期间仍需 LIKE 版兜底，统一入口见 {@code DownloadStateProbeKt.hasDownloadRecord}。
     */
    @Query("SELECT COUNT(*) > 0 FROM illust_download_table WHERE illustId = :illustId")
    public abstract boolean hasDownloadRecordByIllustIdIndexed(long illustId);

    // ---- v38 illustId 索引列的存量回填（DownloadIdBackfill 用）----

    /** 还有多少行没回填（illustId 仍是初始的 0）。 */
    @Query("SELECT COUNT(*) FROM illust_download_table WHERE illustId = 0")
    public abstract int countDownloadsNeedingIdBackfill();

    /** 取一批未回填的行（只带回填要用的 fileName + illustGson）。WHERE illustId=0 走索引，不全表扫。 */
    @Query("SELECT fileName, illustGson FROM illust_download_table WHERE illustId = 0 LIMIT :limit")
    public abstract List<DownloadIdRow> getDownloadsNeedingIdBackfill(int limit);

    /** 回填单行的 illustId（按主键 fileName 定位）。 */
    @Query("UPDATE illust_download_table SET illustId = :illustId, " +
            "cardKey = CASE WHEN instr(fileName, 'pixiv_shaft_novel_') > 0 THEN 'novel:' || fileName " +
            "WHEN :illustId > 0 THEN 'illust:' || :illustId ELSE 'anon:' || fileName END " +
            "WHERE fileName = :fileName")
    public abstract void setDownloadIllustId(String fileName, long illustId);

    /** 是否仍有尚未回填 cardKey 的存量行（走 cardKey 索引 O(1)）。 */
    @Query("SELECT EXISTS(SELECT 1 FROM illust_download_table WHERE cardKey = '')")
    public abstract boolean hasRowNeedingCardKeyBackfill();

    /** 取一批尚未回填 cardKey 的老行文件名。 */
    @Query("SELECT fileName FROM illust_download_table WHERE cardKey = '' LIMIT :limit")
    public abstract List<String> getFileNamesNeedingCardKeyBackfill(int limit);

    /**
     * 在事务内按当前列值回填单行 cardKey，并限定 {@code cardKey = ''}：
     * 避免与并发跑着的 DownloadIdBackfill 交错时，用旧的 illustId=0 快照把已回填的 illust:id 覆盖成 anon。
     */
    @Query("UPDATE illust_download_table SET " +
            "cardKey = CASE WHEN instr(fileName, 'pixiv_shaft_novel_') > 0 THEN 'novel:' || fileName " +
            "WHEN illustId > 0 THEN 'illust:' || illustId ELSE 'anon:' || fileName END " +
            "WHERE fileName = :fileName AND cardKey = ''")
    public abstract void backfillDownloadCardKey(String fileName);

    /**
     * 按 fileName(主键)精确取一条下载记录。详情页把每页用 FileCreator.customFileName
     * 算出的文件名直接拿来查,命中就读本地文件复用下载,不回 pixiv 重新下。走主键索引,
     * 30000+ 条下载库下也是 O(log n),不像 illustGson LIKE 那样全表扫 blob。
     */
    @Query("SELECT * FROM illust_download_table WHERE fileName = :fileName LIMIT 1")
    public abstract DownloadEntity getDownloadByFileName(String fileName);

    @Query("SELECT EXISTS(SELECT 1 FROM illust_download_table WHERE fileName = :fileName " +
            "AND downloadTime >= :time UNION ALL SELECT 1 FROM illust_download_table " +
            "WHERE illustId = :illustId AND page = :page AND downloadTime = :time " +
            "AND (instr(fileName, :novelKey) > 0) = :novel)")
    abstract boolean hasPublishedDownload(String fileName, long time, long illustId, int page,
            String novelKey, boolean novel);

    /** An already applied receipt can survive process death, including after a file rename. */
    @Transaction
    public int restoreDownloadRecords(List<DownloadEntity> records, Map<String, String> taskIds) {
        int restored = 0;
        String novelKey = ceui.lisa.utils.Params.NOVEL_KEY;
        for (DownloadEntity record : records) {
            String name = record.getFileName();
            if (!hasPublishedDownload(name, record.getDownloadTime(), record.getIllustId(),
                    record.getPage(), novelKey, name.contains(novelKey))) {
                insertDownload(record);
                restored++;
            }
            String taskId = taskIds.get(name);
            if (taskId != null) deleteCompletedDownloadTask(name, taskId);
        }
        return restored;
    }

    /**
     * 详情页一次取回本作品所有候选页。fileName 是主键，IN 查询仍走主键索引；相比逐页调用
     * {@link #getDownloadByFileName}，多 P 作品从 N 次 Room/SQLite 往返降为 1 次。
     */
    @Query("SELECT * FROM illust_download_table WHERE fileName IN (:fileNames)")
    public abstract List<DownloadEntity> getDownloadsByFileNames(List<String> fileNames);

    /**
     * 按 (作品, 页码) 取这个作品已下载的页。v41 的 {@code (illustId, page)} 复合索引，O(log n)。
     *
     * <p>取代 {@link #getDownloadsByFileNames} 那条"先用当前模板算出文件名再查主键"的路：
     * 用户换过命名模板、或记录是 {@code DownloadImporter} 从旧版命名的文件扫进来的
     * （issue #953），文件名根本对不上，只有按 id + 页码查才命中。调用方仍应在这里落空时
     * 退回 fileName 查询 —— v41 之前的存量行 page 是 -1，回填跑完前查不到。
     *
     * <p>投影成 {@link DownloadedPage} 而不是 {@code SELECT *}：illustGson 单行几 KB，
     * 172P 的作品一次就是近 1MB 无谓 blob 读，而 feed 里每张卡片都会建一个
     * {@code IllustAdapter} 调这里。理由详见 {@link DownloadedPage}。
     */
    @Query("SELECT fileName, filePath, page FROM illust_download_table " +
            "WHERE illustId = :illustId AND page >= 0 ORDER BY downloadTime DESC")
    public abstract List<DownloadedPage> getDownloadedPages(long illustId);

    /**
     * 走 {@code (illustId, page)} 覆盖索引读取全部正 ID 记录的页码（零回表、零临时 B-tree）。
     */
    @Query("SELECT illustId, page FROM illust_download_table WHERE illustId > 0")
    public abstract List<DownloadedIllustSummary> getDownloadedIllustPages();

    /**
     * 仅在覆盖索引扫出 {@code page < 0} 候选 ID 时按需回表过滤小说记录（无负页码时不执行）。
     */
    @Query("SELECT DISTINCT illustId FROM illust_download_table " +
            "WHERE illustId IN (:illustIds) AND page < 0 AND instr(fileName, :novelKey) = 0")
    public abstract List<Long> getLegacyDownloadedIllustIds(List<Long> illustIds, String novelKey);

    /**
     * 同一页的全部候选，新的记录优先。不能 {@code LIMIT 1}：用户换模板、重复下载或导入
     * 旧目录后，同一个 (illustId,page) 可能有多行；任取一行若刚好已删除/失权，会无视
     * 另一条仍可读的记录而再次下载。只投影三列，避免批量下载逐页探测时读取
     * {@code illustGson} 大字段。
     */
    @Query("SELECT fileName, filePath, page FROM illust_download_table " +
            "WHERE illustId = :illustId AND page = :page ORDER BY downloadTime DESC")
    public abstract List<DownloadedPage> getDownloadedPageCandidates(long illustId, int page);

    /**
     * {@code since} 及之后写下的页记录。批量队列重试补页用：只认这一行入队之后落盘的页，
     * 入队前就有的旧文件仍交给 {@code Manager.downloadOne} 按用户的覆盖策略处理。
     */
    @Query("SELECT fileName, filePath, page FROM illust_download_table " +
            "WHERE illustId = :illustId AND page >= 0 AND downloadTime >= :since " +
            "ORDER BY downloadTime DESC")
    public abstract List<DownloadedPage> getDownloadedPagesSince(long illustId, long since);

    // ---- v41 page 列的存量回填（DownloadPageBackfill 用）----

    /**
     * 取一批还有行没回填 page 的作品 id。
     *
     * <p><b>按作品取而不是按行取</b>：页码基准（文件名里的 {@code p0} 起还是 {@code p1} 起）
     * 单看一个文件名判不出来，必须拿同一作品所有页一起推（见
     * {@code PageBaseInference}）。逐行回填会在基准判错时把第 N 页的本地图错配到第 N±1 页
     * —— 那比"查不到"还糟。
     *
     * <p>只投影 illustId，不碰 illustGson 那个 blob 列（30000+ 行 2GB+，扫它正是 v38 一路
     * 在躲的事）。{@code (illustId, page)} 复合索引覆盖了整个查询。
     */
    @Query("SELECT DISTINCT illustId FROM illust_download_table WHERE page = -1 AND illustId > 0 LIMIT :limit")
    public abstract List<Long> getIllustIdsNeedingPageBackfill(int limit);

    /** 某个作品还没回填 page 的全部文件名。走 {@code (illustId, page)} 索引。 */
    @Query("SELECT fileName FROM illust_download_table WHERE illustId = :illustId AND page = -1")
    public abstract List<String> getFileNamesNeedingPageBackfill(long illustId);

    /** 回填单行的 page（按主键 fileName 定位）。 */
    @Query("UPDATE illust_download_table SET page = :page WHERE fileName = :fileName")
    public abstract void setDownloadPage(String fileName, int page);

    /**
     * 重命名一条下载记录（issue #567 的批量重命名）：文件在磁盘上改名成功后，把主键
     * fileName 和 filePath（SAF 重命名后 document uri 会变）一起改过来。fileName 是主键，
     * 目标名已存在时 SQLite 抛 constraint 异常 —— 调用方（RenameSweeper）在计划阶段已
     * 去重，仍冲突则捕获并把磁盘文件名改回去，保持记录与磁盘一致。
     */
    @Query("UPDATE illust_download_table SET fileName = :newFileName, filePath = :newFilePath, " +
            "cardKey = CASE WHEN instr(:newFileName, 'pixiv_shaft_novel_') > 0 THEN 'novel:' || :newFileName " +
            "WHEN illustId > 0 THEN 'illust:' || illustId ELSE 'anon:' || :newFileName END " +
            "WHERE fileName = :oldFileName")
    public abstract void renameDownload(String oldFileName, String newFileName, String newFilePath);

    @Query("SELECT IFNULL(MAX(rowid), 0) FROM illust_downloading_table")
    public abstract long getDownloadingHighWaterMark();

    /**
     * Keyset paging keeps enqueue order when earlier rows are deleted during recovery.
     *
     * <p>{@code @NonNull} 不能省：Room 的 KSP 处理器只把「非空的 Cursor」认作原生游标返回，
     * 未标注的 Java 返回类型在 KSP 里是可空平台类型，会被当成实体去解析而编译失败。
     */
    @NonNull
    @Query("SELECT rowid, taskGson FROM illust_downloading_table "
            + "WHERE rowid > :after AND rowid <= :through ORDER BY rowid ASC LIMIT :limit")
    public abstract Cursor getDownloadingBatch(long after, long through, int limit);

    /**
     * 整表删除拆成小事务逐批提交，每批 {@link #DELETE_BATCH} 行。
     *
     * <p>单条 {@code DELETE FROM} 在 GB 级表上是一个巨型事务：实测 1.3GB 表删除时 WAL 涨到
     * 1.3GB（库是 auto_vacuum=FULL），COMMIT 跑几十秒到几分钟，期间独占写连接；这段时间进程一被杀（等不及 / ANR / 没电）整批回滚，数据原样回来（#1192）。
     * 分批后每批几 MB、几百毫秒提交，被杀也只丢最后一批，再点一次就接着删。
     */
    public void deleteAllDownload() {
        while (deleteDownloadBatch(DELETE_BATCH) > 0) { }
    }

    public static final int DELETE_BATCH = 200;

    @Query("DELETE FROM illust_download_table WHERE rowid IN " +
            "(SELECT rowid FROM illust_download_table LIMIT :limit)")
    public abstract int deleteDownloadBatch(int limit);

    /**
     * 给 BulkDownloadCacheCleaner 估"清出来多少字节"用 —— 单 illustGson 列就是占用大头,
     * 元数据/index 不算在用户感知的"瘦身额度"里。
     */
    @Query("SELECT IFNULL(SUM(LENGTH(CAST(illustGson AS BLOB))), 0) FROM illust_download_table")
    public abstract long sumIllustGsonBytes();

    /** 分批删，理由同 {@link #deleteAllDownload()}（taskGson 单行 ~80KB）。 */
    public void deleteAllDownloading() {
        while (deleteDownloadingBatch(DELETE_BATCH) > 0) { }
    }

    @Query("DELETE FROM illust_downloading_table WHERE rowid IN " +
            "(SELECT rowid FROM illust_downloading_table LIMIT :limit)")
    public abstract int deleteDownloadingBatch(int limit);


    /**
     * 新增一个浏览历史
     *
     * @param illustHistoryEntity
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public abstract void insert(IllustHistoryEntity illustHistoryEntity);

    /**
     * 批量写入浏览历史。备份还原走这里:一批一个事务,几千上万行逐条 insert
     * (每条一个事务)在低端机上要跑几十秒(#981)。
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public abstract void insertHistories(List<IllustHistoryEntity> illustHistoryEntities);

    /**
     * 删除一个浏览历史
     *
     * @param userEntity
     */
    @Delete
    public abstract void delete(IllustHistoryEntity userEntity);

    /**
     *
     */
    @Query("DELETE FROM illust_table")
    public abstract void deleteAllHistory();

    /**
     * 分页查询所有浏览历史
     *
     * @param limit
     * @param offset
     * @return
     */
    @Query("SELECT * FROM illust_table ORDER BY time DESC LIMIT :limit OFFSET :offset")
    public abstract List<IllustHistoryEntity> getAllViewHistory(int limit, int offset);

    /**
     * 只取 illustID 列,给 DiscoveryPool 之类只需要 id 集合的调用方用。
     * 全表 SELECT * 会把每行 illustJson 一起塞进 CursorWindow,历史攒多了就 OOM。
     */
    @Query("SELECT illustID FROM illust_table")
    public abstract List<Long> getAllViewHistoryIds();

    /**
     * 浏览历史总条数
     */
    @Query("SELECT COUNT(*) FROM illust_table")
    public abstract int getViewHistoryCount();

    /**
     * 按 type 分页查询浏览历史（0=插画/漫画, 1=小说）
     */
    @Query("SELECT * FROM illust_table WHERE type = :type ORDER BY time DESC LIMIT :limit OFFSET :offset")
    public abstract List<IllustHistoryEntity> getViewHistoryByType(int type, int limit, int offset);

    @Query("SELECT COUNT(*) FROM illust_table WHERE type = :type")
    public abstract int getViewHistoryCountByType(int type);

    /**
     * 按 id 批量取 (illustID, time, type) 投影,云端历史物化回写(#989)用来做 LWW 比较。
     * type 必须带上:本表主键只有 illustID,小说与插画同号会同槽,物化侧靠它拒绝跨类覆盖。
     * 调用方一次最多传一页(≤100 个 id),不会撞 SQLite 999 变量上限。
     */
    @Query("SELECT illustID, time, type FROM illust_table WHERE illustID IN (:ids)")
    public abstract List<HistoryIdTime> getViewHistoryTimes(List<Long> ids);

    /**
     * 云端回填(#989)用的 keyset 分页:严格按 time 递减往老走。不能用 LIMIT/OFFSET——
     * 回填期间用户继续浏览会往表头插新行,offset 整体后移,页边界的老记录会被跳过,
     * 而回填按 uid 只跑一次,漏了就永远漏了。同一毫秒的并列行会被 &lt; 略过,可忽略。
     */
    @Query("SELECT * FROM illust_table WHERE type = :type AND time < :beforeTime ORDER BY time DESC LIMIT :limit")
    public abstract List<IllustHistoryEntity> getViewHistoryByTypeBefore(int type, long beforeTime, int limit);

    /**
     * type-aware 全库模糊搜索：浏览历史 tabs 的「插画」「小说」分 tab 各自要
     * 按 type 单独过滤。LIKE illustJson 命中 title/user.name 等子串。
     */
    @Query("SELECT * FROM illust_table WHERE type = :type AND illustJson LIKE '%' || :keyword || '%' ORDER BY time DESC LIMIT 200")
    public abstract List<IllustHistoryEntity> searchViewHistoryByType(String keyword, int type);


    /**
     * 新增一个用户
     *
     * @param userEntity
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public abstract void insertUser(UserEntity userEntity);


    /**
     * 删除一个用户
     *
     * @param userEntity
     */
    @Delete
    public abstract void deleteUser(UserEntity userEntity);

    @Query("SELECT * FROM user_table ORDER BY loginTime DESC")
    public abstract List<UserEntity> getAllUser();

    /** 按 uid 取账号表里的一行；没有就返回 null（调用方据此判断「这个号没在本机登录过」）。 */
    @Query("SELECT * FROM user_table WHERE userID = :uid limit 1")
    public abstract UserEntity getUserByUid(long uid);

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    public abstract void insertFeature(FeatureEntity holder);

    @Query("SELECT * FROM feature_table ORDER BY dateTime DESC LIMIT :limit OFFSET :offset")
    public abstract List<FeatureEntity> getFeatureList(int limit, int offset);

    @Delete
    public abstract void deleteFeature(FeatureEntity userEntity);

    @Query("DELETE FROM feature_table")
    public abstract void deleteAllFeature();

    @Query("SELECT * FROM feature_table")
    public abstract List<FeatureEntity> getAllFeatureEntities();
}
