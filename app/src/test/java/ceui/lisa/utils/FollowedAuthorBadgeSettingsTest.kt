package ceui.lisa.utils

import ceui.lisa.R
import ceui.lisa.fragments.SettingsCatalog
import com.google.gson.Gson
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 「标记已关注画师的作品」（#1417）的设置契约：
 * 1. 新装与旧版升级（JSON 缺失该 key）均默认关闭；
 * 2. 开启后可正确序列化与反序列化持久化；
 * 3. 已注册进 [SettingsCatalog]（外观分类），可通过设置页搜索命中。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi")
class FollowedAuthorBadgeSettingsTest {

    @Test
    fun `新装默认关闭`() {
        assertFalse(Settings().isShowFollowedAuthorBadge)
    }

    @Test
    fun `旧设置缺 key 时升级后保持关闭`() {
        val legacy = Gson().fromJson("{\"showIllustCardBookmarkButton\":true}", Settings::class.java)

        assertFalse(legacy.isShowFollowedAuthorBadge)
        assertTrue(legacy.isShowIllustCardBookmarkButton)
    }

    @Test
    fun `开启后存盘读盘保持开启`() {
        val settings = Settings()
        settings.isShowFollowedAuthorBadge = true

        val restored = Gson().fromJson(Gson().toJson(settings), Settings::class.java)

        assertTrue(restored.isShowFollowedAuthorBadge)
    }

    @Test
    fun `设置搜索可命中已关注画师作品标记开关`() {
        val context = RuntimeEnvironment.getApplication()
        val queries = listOf("已关注", "关注用户标记", "高亮", "边框", "followed", "badge")
        for (query in queries) {
            val hits = SettingsCatalog.search(context, query)
            assertTrue(
                "搜索 '$query' 应命中 show_followed_author_badge，实际命中: ${hits.map { it.rowId }}",
                hits.any { it.rowId == R.id.show_followed_author_badge && it.category === SettingsCatalog.APPEARANCE },
            )
        }
    }
}
