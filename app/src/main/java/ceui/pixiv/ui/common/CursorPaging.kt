package ceui.pixiv.ui.common

/**
 * 一页游标分页结果。[nextCursor] 为 null 表示没有下一页。
 */
data class CursorPage<T>(val items: List<T>, val nextCursor: String?)

/**
 * 连续拉页，直到累计够 [minItems] 条、游标走到底，或拉了 [maxPages] 页。
 *
 * 这是游标分页里唯一必须做对、又最容易被各页面各写一遍的事：空页与被本地过滤掉的页
 * 要自动续拉，否则列表会假装「没有更多了」。artlist 的筛选结果与续页各抄过一遍同样的
 * while 循环与计数器。
 *
 * 作品封面选择器的循环没有搬过来：它跨页维护一份 seenIds，去重依赖累积结果，塞进这个
 * 闭包会把跨页去重丢掉。
 *
 * @param cursor 起始游标；首页传 null
 * @param fetch 拉一页并做本地过滤/去重，返回这一页真正要展示的条目与下一页游标
 */
suspend fun <T> fetchCursorBatch(
    cursor: String?,
    minItems: Int = 1,
    maxPages: Int = 4,
    fetch: suspend (cursor: String?) -> CursorPage<T>,
): CursorPage<T> {
    require(minItems >= 1) { "minItems must be >= 1, was $minItems" }
    require(maxPages >= 1) { "maxPages must be >= 1, was $maxPages" }
    var collected: ArrayList<T>? = null
    var next = cursor
    var pages = 0
    while (pages < maxPages) {
        val page = fetch(next)
        next = page.nextCursor
        pages++
        if (collected == null) {
            if (page.items.size >= minItems || next == null || pages >= maxPages) {
                return CursorPage(page.items, next)
            }
            if (page.items.isNotEmpty()) {
                collected = ArrayList<T>(maxOf(minItems, page.items.size)).apply {
                    addAll(page.items)
                }
            }
        } else {
            collected.addAll(page.items)
            if (collected.size >= minItems || next == null) break
        }
    }
    return CursorPage(collected ?: emptyList(), next)
}

/**
 * 「现在还能不能再拉一页」的统一判定：还有下一页、没有正在进行的加载、没有未清除的错误。
 *
 * @param hasNextPage 游标分页传 `cursor != null`；offset 分页传后端的 `hasMore`
 * @param retry 用户主动重试时传 true —— 会忽略上一次的错误重新发起
 */
fun canLoadNextPage(
    hasNextPage: Boolean,
    loading: Boolean = false,
    loadingMore: Boolean = false,
    hasError: Boolean = false,
    retry: Boolean = false,
): Boolean = hasNextPage && !loading && !loadingMore && (retry || !hasError)
