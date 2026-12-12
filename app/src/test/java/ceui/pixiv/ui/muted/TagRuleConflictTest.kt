package ceui.pixiv.ui.muted

import ceui.lisa.models.TagsBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 两条标签规则的重叠判定。
 *
 * 口径见 [TagRuleConflict]：第一层与线上判定同口径（真会打架），第二层是名字互为子串的提示。
 * 这里只覆盖纯 JVM 能跑的部分；dregex 参与的那一档（双方都是正则）需要它的 jar 在测试
 * classpath 上——随 implementation 依赖一起进 unit test，正常跑就行。
 */
class TagRuleConflictTest {

    private fun rule(name: String, regex: Boolean = false) =
        TagsBean().apply {
            this.name = name
            filter_mode = if (regex) 1 else 0
        }

    private fun levelOf(a: TagsBean, b: TagsBean) = TagRuleConflict.level(a, b)

    // ── 第一层：真实对抗 ───────────────────────────────────────────────

    @Test
    fun `regex rule that hits the other name is a real conflict`() {
        assertEquals(
            TagRuleConflict.Level.HITS_EACH_OTHER,
            levelOf(rule("罗小黑.*", regex = true), rule("罗小黑战记")),
        )
        assertEquals(
            TagRuleConflict.Level.HITS_EACH_OTHER,
            levelOf(rule("罗小黑战记"), rule(".*小黑", regex = true)),
        )
    }

    @Test
    fun `bare regex matches as a substring, exactly like find on tag strings`() {
        // 线上判定是 find(*#name,)，不是整串匹配：不带 .* 的正则照样能命中。
        assertEquals(
            TagRuleConflict.Level.HITS_EACH_OTHER,
            levelOf(rule("小黑", regex = true), rule("罗小黑")),
        )
    }

    @Test
    fun `regex that does not hit the other name is not a level one conflict`() {
        assertNull(levelOf(rule(".*战记", regex = true), rule("罗小黑")))
    }

    @Test
    fun `two regexes are decided by language intersection`() {
        // 名字互相都不命中，但存在「罗小黑战记」同时被两条规则匹配。
        assertEquals(
            TagRuleConflict.Level.HITS_EACH_OTHER,
            levelOf(rule("罗小黑.*", regex = true), rule(".*战记", regex = true)),
        )
    }

    // ── 第二层：语义重叠 ─────────────────────────────────────────────

    @Test
    fun `plain rules that contain each other are a topic overlap`() {
        assertEquals(
            TagRuleConflict.Level.SHARED_TOPIC,
            levelOf(rule("罗小黑"), rule("罗小黑战记")),
        )
    }

    @Test
    fun `topic overlap ignores case`() {
        assertEquals(TagRuleConflict.Level.SHARED_TOPIC, levelOf(rule("ABC"), rule("abcdef")))
    }

    @Test
    fun `unrelated rules do not overlap`() {
        assertNull(levelOf(rule("初音未来"), rule("罗小黑战记")))
    }

    // ── 同一条记录 ──────────────────────────────────────────────────

    @Test
    fun `same name and same mode is the same record, not a conflict`() {
        assertTrue(TagRuleConflict.isSameRule(rule("罗小黑"), rule("罗小黑")))
        assertTrue(TagRuleConflict.isSameRule(rule("ABC"), rule("abc")))
        // 同名字但一个当文本一个当正则，是两条不同的规则。
        assertFalse(TagRuleConflict.isSameRule(rule("罗小黑"), rule("罗小黑", regex = true)))
    }

    // ── 不支持的语法必须降级，不抛 ────────────────────────────────────

    @Test
    fun `regex syntax dregex rejects falls back instead of throwing`() {
        // 锚点：dregex 编译不过；退回近似层，两条名字互不命中，于是落到文本层。
        assertEquals(
            TagRuleConflict.Level.SHARED_TOPIC,
            levelOf(rule("^罗小黑.*$", regex = true), rule("罗小黑")),
        )
    }

    @Test
    fun `broken regex never throws and never claims a level one conflict`() {
        assertNull(levelOf(rule("罗小黑(", regex = true), rule("罗小黑战记")))
        // 但文本层的子串关系仍然成立，提示照给。
        assertEquals(
            TagRuleConflict.Level.SHARED_TOPIC,
            levelOf(rule("罗小黑(", regex = true), rule("罗小黑( 战记")),
        )
    }

    @Test
    fun `blank names never conflict`() {
        assertNull(levelOf(rule(""), rule("罗小黑")))
        assertNull(levelOf(rule("   "), rule("罗小黑")))
    }

    // ── 批量入口 ─────────────────────────────────────────────────────

    @Test
    fun `batch reports each pair once`() {
        val batch = listOf(rule("罗小黑"), rule("罗小黑战记"), rule("初音未来"))
        val conflicts = TagRuleConflict.findConflicts(batch, emptyList())
        // 只有「罗小黑 ↔ 罗小黑战记」这一对，且只报一次。
        assertEquals(1, conflicts.size)
        assertEquals(TagRuleConflict.Level.SHARED_TOPIC, conflicts[0].level)
    }

    @Test
    fun `single rule is compared against the whole opposite list`() {
        val existing = listOf(rule("罗小黑"), rule("初音未来"))
        val conflicts = TagRuleConflict.findConflicts(rule("罗小黑战记"), existing)
        assertEquals(1, conflicts.size)
        assertEquals("罗小黑", conflicts[0].existing.name)
    }
}
