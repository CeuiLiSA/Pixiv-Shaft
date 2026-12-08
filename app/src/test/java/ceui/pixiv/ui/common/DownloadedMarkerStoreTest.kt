package ceui.pixiv.ui.common

import ceui.lisa.database.DownloadedIllustSummary
import ceui.pixiv.api.model.Illust
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadedMarkerStoreTest {

    private fun summary(id: Long, pages: Int, hasLegacy: Int = 0) =
        DownloadedIllustSummary().apply {
            illustId = id
            downloadedPages = pages
            hasLegacyPage = hasLegacy
        }

    private fun illust(id: Long, pageCount: Int = 1) =
        Illust(id = id, page_count = pageCount)

    @Test
    fun `单页与多页全下完返回 FULL，未下全返回 PARTIAL，无记录返回 NONE`() {
        var rows = listOf(
            summary(id = 1L, pages = 1),
            summary(id = 2L, pages = 2),
            summary(id = 3L, pages = 5),
            summary(id = 4L, pages = 0, hasLegacy = 1),
        )
        var invalidateCallback: (() -> Unit)? = null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = DownloadedMarkerStore(
                loadSummaries = { rows },
                registerObserver = { cb -> invalidateCallback = cb },
                coalesceDelayMs = 0L,
                scope = scope,
            )
            store.ensureStarted()

            assertEquals(DownloadBadgeState.FULL, store.stateOf(illust(1L, pageCount = 1)))
            assertEquals(DownloadBadgeState.PARTIAL, store.stateOf(illust(2L, pageCount = 4)))
            assertEquals(DownloadBadgeState.FULL, store.stateOf(illust(3L, pageCount = 5)))
            assertEquals(DownloadBadgeState.FULL, store.stateOf(illust(4L, pageCount = 3)))
            assertEquals(DownloadBadgeState.NONE, store.stateOf(illust(99L, pageCount = 1)))

            // 模拟下载表变更：补齐 2L 剩余页、删除 1L
            val revBefore = store.revision.value
            rows = listOf(
                summary(id = 2L, pages = 4),
                summary(id = 3L, pages = 5),
            )
            invalidateCallback?.invoke()

            assertTrue(store.revision.value > revBefore)
            assertEquals(DownloadBadgeState.FULL, store.stateOf(illust(2L, pageCount = 4)))
            assertEquals(DownloadBadgeState.NONE, store.stateOf(illust(1L, pageCount = 1)))
        } finally {
            scope.cancel()
        }
    }
}