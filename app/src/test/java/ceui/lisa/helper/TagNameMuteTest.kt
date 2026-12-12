package ceui.lisa.helper

import ceui.lisa.models.TagsBean
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 热门标签 / 搜索页推荐标签按屏蔽规则过滤（pixez#1182），以及白名单的短路放行。
 *
 * 打的是 [IllustNovelFilter.isTagNameMuted] 的三参版本：黑白两份名单都由调用方传入，不经过读库的
 * getMutedTags() / getAllowTags()——后两者要 Shaft.getContext()，在单元测试里直接炸。
 */
class TagNameMuteTest {

    private fun rule(name: String, regex: Boolean = false, effective: Boolean = true) =
        TagsBean().apply {
            this.name = name
            filter_mode = if (regex) 1 else 0
            isEffective = effective
        }

    /** 没有白名单时的判定，等价于旧的两参口径。 */
    private fun muted(tagName: String?, rules: List<TagsBean>) =
        IllustNovelFilter.isTagNameMuted(tagName, rules, emptyList())

    @Test
    fun `exact rule hides the same tag`() {
        assertTrue(muted("原神", listOf(rule("原神"))))
    }

    @Test
    fun `exact rule does not hide tags that merely contain it`() {
        val rules = listOf(rule("原神"))
        assertFalse(muted("原神5000users入り", rules))
        assertFalse(muted("新原神", rules))
    }

    @Test
    fun `regex rule matches like it does on artwork tag strings`() {
        val rules = listOf(rule("users入り", regex = true))
        assertTrue(muted("原神5000users入り", rules))
        assertFalse(muted("原神", rules))
    }

    @Test
    fun `disabled rule is ignored`() {
        assertFalse(muted("原神", listOf(rule("原神", effective = false))))
    }

    @Test
    fun `blank tag name is never muted`() {
        val rules = listOf(rule(".*", regex = true))
        assertFalse(muted(null, rules))
        assertFalse(muted("", rules))
    }

    // ── 白名单：命中即放行 ────────────────────────────────────────────────────

    @Test
    fun `allow rule wins over a mutes rule that hits the same tag`() {
        val muted = listOf(rule("原神"))
        val allow = listOf(rule("原神"))
        assertFalse(IllustNovelFilter.isTagNameMuted("原神", muted, allow))
        // 拿掉白名单，同一份黑名单照旧命中——证明是白名单让它放行的。
        assertTrue(IllustNovelFilter.isTagNameMuted("原神", muted, emptyList()))
    }

    @Test
    fun `disabled allow rule does not rescue anything`() {
        assertTrue(
            IllustNovelFilter.isTagNameMuted(
                "原神",
                listOf(rule("原神")),
                listOf(rule("原神", effective = false)),
            )
        )
    }

    @Test
    fun `regex allow rule rescues the tags it matches`() {
        val muted = listOf(rule("users入り", regex = true))
        val allow = listOf(rule("users入り", regex = true))
        assertFalse(IllustNovelFilter.isTagNameMuted("原神5000users入り", muted, allow))
        // 白名单只放行它自己命中的标签，不是整个门类。
        assertTrue(IllustNovelFilter.isTagNameMuted("初音未来5000users入り", muted, emptyList()))
        assertFalse(IllustNovelFilter.isTagNameMuted("初音未来5000users入り", muted, allow))
    }

    @Test
    fun `allow rule that hits nothing changes nothing`() {
        // 白名单里有规则，但没命中这个标签：黑名单该怎么算还怎么算。
        assertTrue(
            IllustNovelFilter.isTagNameMuted(
                "原神",
                listOf(rule("原神")),
                listOf(rule("明日方舟")),
            )
        )
        assertFalse(
            IllustNovelFilter.isTagNameMuted(
                "原神",
                emptyList(),
                listOf(rule("明日方舟")),
            )
        )
    }

    @Test
    fun `blank allow list is the old semantics`() {
        // 没配白名单的用户，判定必须和加白名单之前逐字节一致。
        val rules = listOf(rule("原神"), rule("users入り", regex = true))
        assertTrue(muted("原神", rules))
        assertTrue(muted("原神5000users入り", rules))
        assertFalse(muted("初音未来", rules))
    }
}
