package ceui.pixiv.ui.recommend

/**
 * 服务端预览页的翻页衔接（付费榜单服务端鉴权，契约见服务端 `src/rank-ticket.js`）。
 *
 * 没有有效票据时服务端只回首屏前 N 条，并把 `next_url` / `next_cursor` 置 null、带 `preview: true`。
 * 若照原样把 null 交给 FeedViewModel，列表会被当成「已到底」：
 * - 免费用户：[DiscoverRankPolicy.sliceForPreview] 看到 reachedEnd 且未截断，不挂升级卡；
 * - 刚开通 / 冷启动时档位尚未拉到的付费用户：解锁后也翻不动，只能手动刷新。
 *
 * 所以预览页且确实被截断（拿满了预览上限）时，交出一个占位游标 [RESUME_CURSOR]：免费用户因
 * `canLoadMore` 被门控挡住永远不会消费它，只用来让升级卡正常出现；一旦本地放开翻页，数据源拿它
 * **带票重拉首屏**，FeedViewModel 按身份去重后只追加新条目，并接上服务端真正的 `next_url`。
 * 续拉回来仍是预览（票据仍拿不到）就收成到底，不会反复空转。
 */
internal object RankPreviewPaging {

    /** 不是 URL，也不是服务端游标；只在本对象与数据源之间流转，不会被当作请求地址发出。 */
    const val RESUME_CURSOR = "shaft-rank-preview:resume"

    fun isResume(cursor: String?): Boolean = cursor == RESUME_CURSOR

    /**
     * @param serverNext 服务端给的下一页（`next_url` / `next_cursor`），空串按 null 处理
     * @param preview 服务端 `preview` 字段
     * @param itemCount 本页服务端返回的原始条数（本地过滤之前），用来区分「被截断」与「榜单本来就这么短」
     * @param previewLimit 该接口的服务端预览上限
     * @param resumed 本页是不是用 [RESUME_CURSOR] 续拉来的
     */
    fun nextCursor(
        serverNext: String?,
        preview: Boolean?,
        itemCount: Int,
        previewLimit: Int,
        resumed: Boolean,
    ): String? {
        serverNext?.takeIf { it.isNotEmpty() }?.let { return it }
        val truncated = preview == true && previewLimit > 0 && itemCount >= previewLimit
        return if (truncated && !resumed) RESUME_CURSOR else null
    }
}
