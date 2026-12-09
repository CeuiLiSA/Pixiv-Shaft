package ceui.pixiv.ui.user

import android.app.Application
import ceui.lisa.models.ObjectSpec
import ceui.loxia.Novel
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.NovelFeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class UserWorksBookmarkFilterTest {

    @Test
    fun `hides bookmarked works and restores the original entries when disabled`() {
        val works = listOf(
            IllustFeedItem(Illust(id = 1, is_bookmarked = true)),
            NovelFeedItem(Novel(id = 2, is_bookmarked = true)),
        )
        for (work in works) {
            val hidden = work.withUserWorksBookmarkFilter(enabled = true)
            assertTrue(hidden.hidden)
            assertEquals(work, hidden.withUserWorksBookmarkFilter(enabled = false))
        }
    }

    @Test
    fun `web works use confirmed bookmark state from the current account`() {
        val id = 910_001_435L
        val work = IllustFeedItem(Illust(id = id))
        assertFalse(work.withUserWorksBookmarkFilter(enabled = true, preferPool = true).hidden)

        ObjectPool.updateIllustTrusted(Illust(id = id, is_bookmarked = true))
        assertTrue(work.withUserWorksBookmarkFilter(enabled = true, preferPool = true).hidden)

        ObjectPool.markViewerStateUntrusted(id, ObjectSpec.Illust)
        assertFalse(work.withUserWorksBookmarkFilter(enabled = true, preferPool = true).hidden)
    }
}
