package ceui.pixiv.ui.common

import ceui.lisa.database.DownloadedIllustSummary
import ceui.pixiv.api.model.Illust
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadedMarkerStoreTest {

    private fun pageRow(id: Long, page: Int) =
        DownloadedIllustSummary().apply {
            illustId = id
            this.page = page
        }

    private fun illust(id: Long, pageCount: Int = 1) =
        Illust(id = id, page_count = pageCount)

    @Test
    fun `单页全下完返回 FULL，多页全下完返回 FULL，未下全或越界页码或旧记录返回 PARTIAL，无记录返回 NONE`() {
        var pages = listOf(
            pageRow(id = 1L, page = 0),
            pageRow(id = 2L, page = 0),
            pageRow(id = 2L, page = 1),
            // 越界页码 page=9 不计入 3P 作品的有效页，应判为 PARTIAL 而非 FULL
            pageRow(id = 2L, page = 9),
            pageRow(id = 3L, page = 0),
            pageRow(id = 3L, page = 1),
            pageRow(id = 3L, page = 2),
            pageRow(id = 4L, page = -1),
            pageRow(id = 5L, page = -2),
        )
        var legacyQueryCount = 0
        var invalidateCallback: (() -> Unit)? = null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = DownloadedMarkerStore(
                loadIndexedPages = { pages },
                loadLegacyIllustIds = { ids ->
                    legacyQueryCount++
                    ids
                },
                registerObserver = { cb -> invalidateCallback = cb },
                coalesceDelayMs = 0L,
                scope = scope,
            )
            // 模拟存在活跃订阅者，使失效回调可立即触发刷新
            val collector = scope.launch { store.revision.collect {} }
            store.ensureStarted()

            assertEquals(1, legacyQueryCount)
            assertEquals(DownloadBadgeState.FULL, store.stateOf(illust(1L, pageCount = 1)))
            assertEquals(DownloadBadgeState.PARTIAL, store.stateOf(illust(2L, pageCount = 3)))
            assertEquals(DownloadBadgeState.FULL, store.stateOf(illust(3L, pageCount = 3)))
            assertEquals(DownloadBadgeState.PARTIAL, store.stateOf(illust(4L, pageCount = 3)))
            assertEquals(DownloadBadgeState.FULL, store.stateOf(illust(5L, pageCount = 1)))
            assertEquals(DownloadBadgeState.NONE, store.stateOf(illust(99L, pageCount = 1)))

            // 模拟下载表变更且无负页码：不应再触发 legacy 回表查询，且精准记录变更 ID
            val revBefore = store.revision.value
            pages = listOf(
                pageRow(id = 2L, page = 0),
                pageRow(id = 2L, page = 1),
                pageRow(id = 2L, page = 2),
                pageRow(id = 3L, page = 0),
                pageRow(id = 3L, page = 1),
                pageRow(id = 3L, page = 2),
            )
            invalidateCallback?.invoke()

            assertEquals(1, legacyQueryCount)
            assertTrue(store.revision.value > revBefore)
            assertEquals(setOf(1L, 2L, 4L, 5L), store.changedIdsBetween(revBefore, store.revision.value))
            assertEquals(DownloadBadgeState.FULL, store.stateOf(illust(2L, pageCount = 3)))
            assertEquals(DownloadBadgeState.NONE, store.stateOf(illust(1L, pageCount = 1)))

            // 模拟 4P 作品从 1 页变成 2 页：仍为 PARTIAL，未跨越 PARTIAL 筛选边界
            val revBeforePartial = store.revision.value
            pages = pages + pageRow(id = 20L, page = 0)
            invalidateCallback?.invoke()
            val revAfterOnePage = store.revision.value
            pages = pages + pageRow(id = 20L, page = 1)
            invalidateCallback?.invoke()
            val revAfterTwoPages = store.revision.value
            val diffs = store.changedEntriesBetween(revAfterOnePage, revAfterTwoPages)!!
            val (before20, after20) = diffs[20L]!!
            assertEquals(DownloadBadgeState.PARTIAL, store.stateOf(before20, pageCount = 4))
            assertEquals(DownloadBadgeState.PARTIAL, store.stateOf(after20, pageCount = 4))
            assertEquals(
                store.stateOf(before20, 4).matchesFilter(ceui.pixiv.db.mirror.DownloadFilter.PARTIAL),
                store.stateOf(after20, 4).matchesFilter(ceui.pixiv.db.mirror.DownloadFilter.PARTIAL),
            )
            assertTrue(revAfterOnePage > revBeforePartial)

            // 保存的版本区间不能混入随后发布的新状态。
            val onePageDiff = store.changedEntriesBetween(revBeforePartial, revAfterOnePage)!!.getValue(20L)
            assertEquals(1, onePageDiff.second!!.countInRange(4))

            // 模拟退到后台（无订阅者）后发生下载变更，通过 observeRevision 重订阅应自动补刷
            collector.cancel()
            val revWhileIdle = store.revision.value
            pages = pages + pageRow(id = 10L, page = 0)
            invalidateCallback?.invoke()
            assertEquals(revWhileIdle, store.revision.value)

            val collector2 = scope.launch { store.observeRevision().collect {} }
            assertTrue(store.revision.value > revWhileIdle)
            assertEquals(setOf(10L), store.changedIdsBetween(revWhileIdle, store.revision.value))
            collector2.cancel()
        } finally {
            scope.cancel()
        }
    }
}
