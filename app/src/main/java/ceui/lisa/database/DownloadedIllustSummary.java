package ceui.lisa.database;

/**
 * 作品级下载状态汇总投影（供卡片角标中枢 {@code DownloadedMarkerStore} 预热使用）。
 *
 * <p>只投影索引列与聚合计数，避免读取 {@code illustGson} 大字段。
 */
public final class DownloadedIllustSummary {

    public long illustId;

    public int downloadedPages;

    public int hasLegacyPage;
}