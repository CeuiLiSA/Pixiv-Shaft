package ceui.pixiv.arch

import androidx.fragment.app.Fragment
import ceui.pixiv.community.ui.CommunityFollowsFragment
import ceui.pixiv.plaza.ui.PlazaFragment
import ceui.pixiv.testing.HiltRobolectricTestApplication
import ceui.pixiv.ui.artlist.ArtlistDetailFragment
import ceui.pixiv.ui.artlist.ArtlistsFragment
import ceui.pixiv.ui.home.RecmdIllustFeedFragment
import ceui.pixiv.ui.home.RecmdMangaFeedFragment
import ceui.pixiv.ui.library.FollowingLibraryFragment
import ceui.pixiv.ui.library.NovelBookmarkLibraryFragment
import ceui.pixiv.ui.notification.CommunityNotificationFragment
import ceui.pixiv.ui.prime.CorpusTopicAuthorsFragment
import ceui.pixiv.ui.prime.CorpusTopicUpdatesFragment
import ceui.pixiv.ui.prime.PrimeTagDetailFragment
import ceui.pixiv.ui.prime.PrimeTagsFragment
import ceui.pixiv.ui.search.SearchIllustFeedFragment
import ceui.pixiv.ui.search.SearchNovelFeedFragment
import ceui.pixiv.ui.search.SearchUserFeedFragment
import ceui.pixiv.ui.user.UserCommunityArtlistsFragment
import ceui.pixiv.ui.user.UserCommunityPlazaFragment
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 回归测试：校验 `@AndroidEntryPoint` Feed Fragment 子类构造时确实走过了 `Hilt_*` 基类 `<init>()`，
 * 不会因父类 Kotlin 主构造默认参数生成 `DefaultConstructorMarker` 合成构造而跳过 `Hilt_*` 初始化，
 * 导致 `onAttach` → `componentManager()` 在 `synchronized (componentManagerLock)` 上 NPE。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = HiltRobolectricTestApplication::class)
class HiltFeedFragmentConstructorTest {

    @Test
    fun `Hilt feed fragments initialize componentManagerLock on construction`() {
        val instances: List<Fragment> = listOf(
            SearchNovelFeedFragment.newInstance(),
            SearchIllustFeedFragment.newInstance(),
            SearchUserFeedFragment.newInstance(),
            FollowingLibraryFragment(),
            CorpusTopicAuthorsFragment(),
            CorpusTopicUpdatesFragment(),
            PrimeTagsFragment(),
            PrimeTagDetailFragment(),
            NovelBookmarkLibraryFragment(),
            RecmdIllustFeedFragment(),
            RecmdMangaFeedFragment(),
            CommunityNotificationFragment(),
            CommunityFollowsFragment(),
            PlazaFragment(),
            ArtlistsFragment(),
            ArtlistDetailFragment(),
            UserCommunityArtlistsFragment.newInstance(42L),
            UserCommunityPlazaFragment.newInstance(42L),
        )

        for (fragment in instances) {
            val lock = readHiltComponentManagerLock(fragment)
            assertNotNull(
                "${fragment::class.java.name} skipped Hilt_ <init>(), componentManagerLock is null",
                lock,
            )
        }
    }

    private fun readHiltComponentManagerLock(instance: Any): Any? {
        var cur: Class<*>? = instance.javaClass
        while (cur != null) {
            val field = runCatching { cur.getDeclaredField("componentManagerLock") }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                return field.get(instance)
            }
            cur = cur.superclass
        }
        error("No componentManagerLock field found on ${instance.javaClass.name} hierarchy")
    }
}
