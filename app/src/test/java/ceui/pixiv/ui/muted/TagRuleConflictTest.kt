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
        assertEquals(
            TagRuleConflict.Level.HITS_EACH_OTHER,
            levelOf(rule("[0-9]+users入り", regex = true), rule("5000users入り", regex = true)),
        )
        assertEquals(
            TagRuleConflict.Level.HITS_EACH_OTHER,
            levelOf(rule("(?i)abc", regex = true), rule("ABC", regex = true)),
        )
        // dregex 0.9.0 仅按第 0 个正则决定 Universe 大小写折叠；带 (?i) 的一侧在后也必须对称命中。
        assertEquals(
            TagRuleConflict.Level.HITS_EACH_OTHER,
            levelOf(rule("R-18", regex = true), rule("(?i)r-?18g?", regex = true)),
        )
        assertEquals(
            TagRuleConflict.Level.HITS_EACH_OTHER,
            levelOf(rule("(?i)r-?18g?", regex = true), rule("R-18", regex = true)),
        )
        assertEquals(
            TagRuleConflict.Level.HITS_EACH_OTHER,
            levelOf(rule("[A-Z]+users", regex = true), rule("(?i)[a-z]+users", regex = true)),
        )
        assertEquals(
            TagRuleConflict.Level.HITS_EACH_OTHER,
            levelOf(rule("(?s)A.*", regex = true), rule("(?i)a.*", regex = true)),
        )
        // 常见带小量词的 Pixiv 标签正则仍在 DFA 预算内，可精确判交。
        assertEquals(
            TagRuleConflict.Level.HITS_EACH_OTHER,
            levelOf(rule("[0-9]{3,5}users入り", regex = true), rule("5000users入り", regex = true)),
        )
        assertEquals(
            TagRuleConflict.Level.HITS_EACH_OTHER,
            levelOf(rule(".*[0-9]{4}users入り", regex = true), rule(".*5000users入り", regex = true)),
        )
    }

    @Test
    fun `pathological regexes degrade safely without stack overflow, oom, or hang`() {
        assertFalse(TagRuleConflict.isSafeForDfa("a{50000}"))
        assertFalse(TagRuleConflict.isSafeForDfa(".*a.{8}"))
        assertFalse(TagRuleConflict.isSafeForDfa(".*a........"))
        val deep = "(".repeat(200) + "a" + ")".repeat(200)
        assertFalse(TagRuleConflict.isSafeForDfa(deep))

        // 超出 DFA 预算时退回近似层，不抛 StackOverflowError / OutOfMemoryError、不卡死。
        assertNull(TagRuleConflict.regexIntersects("a{50000}", "a+"))
        assertNull(TagRuleConflict.regexIntersects(".*a.{8}", ".*b.{8}"))
        assertNull(TagRuleConflict.regexIntersects(".*a........", ".*b........"))
        assertNull(TagRuleConflict.regexIntersects(deep, "a"))
        assertNull(levelOf(rule(".*a.{8}", regex = true), rule(".*b.{8}", regex = true)))
    }

    @Test
    fun `disjoint regexes do not falsely conflict with each other`() {
        assertNull(levelOf(rule("初音未来", regex = true), rule("明日方舟", regex = true)))
        assertNull(levelOf(rule("原神.*", regex = true), rule("明日方舟.*", regex = true)))
        assertNull(levelOf(rule("[0-9]+users入り", regex = true), rule("AI生成", regex = true)))
        assertNull(levelOf(rule(".*小黑", regex = true), rule(".*原神", regex = true)))
        val hits = TagRuleConflict.findIncomingConflicts(
            listOf(rule("明日方舟.*", regex = true)),
            false,
            listOf(rule("原神.*", regex = true)),
            listOf(rule("初音未来", regex = true)),
        )
        assertTrue(hits.isEmpty())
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
        // 正则区分大小写：\d 与 \D、[a-z] 与 [A-Z] 语义完全不同。
        assertFalse(TagRuleConflict.isSameRule(rule("\\d+", regex = true), rule("\\D+", regex = true)))
        assertFalse(TagRuleConflict.isSameRule(rule("[a-z]+", regex = true), rule("[A-Z]+", regex = true)))
        assertTrue(TagRuleConflict.isSameRule(rule("\\d+", regex = true), rule("\\d+", regex = true)))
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

    // ── 新增前的冲突预检（弹窗入口用的那个）──────────────────────────

    @Test
    fun `cross list overlap is reported even before anything is written`() {
        // 白名单加「罗小黑」，黑名单已有「罗小黑战记」。
        val hits = TagRuleConflict.findIncomingConflicts(
            listOf(rule("罗小黑")),
            true,
            listOf(rule("罗小黑战记")),
            emptyList(),
        )
        assertEquals(1, hits.size)
        assertFalse(hits[0].sameList())
        assertEquals(TagRuleConflict.Level.SHARED_TOPIC, hits[0].level)
    }

    @Test
    fun `identical rule on the other list still has to be asked about`() {
        // name 与 filter_mode 一模一样，但分属两边——§2.5.4 的「不算冲突」只豁免同名单。
        val hits = TagRuleConflict.findIncomingConflicts(
            listOf(rule("罗小黑")),
            true,
            listOf(rule("罗小黑")),
            emptyList(),
        )
        assertEquals(1, hits.size)
        assertFalse(hits[0].sameList())
    }

    @Test
    fun `identical rule on the same list is the existing toast, not a dialog`() {
        val hits = TagRuleConflict.findIncomingConflicts(
            listOf(rule("罗小黑")),
            true,
            emptyList(),
            listOf(rule("罗小黑")),
        )
        assertTrue(hits.isEmpty())
    }

    @Test
    fun `left button keeps the block list whenever the conflict is cross list`() {
        // 新加的是白名单 → 黑名单是「原有那条」，左按钮留它。
        assertEquals(
            TagRuleConflict.Keep.EXISTING,
            TagRuleConflict.leftKeep(true, false),
        )
        // 新加的是黑名单 → 黑名单是「新加那条」，左按钮留它。
        assertEquals(
            TagRuleConflict.Keep.INCOMING,
            TagRuleConflict.leftKeep(false, false),
        )
        // 同名单：左永远是「保留新增」。
        assertEquals(
            TagRuleConflict.Keep.INCOMING,
            TagRuleConflict.leftKeep(true, true),
        )
    }

    @Test
    fun `batch compares against both lists and reports each pair once`() {
        val hits = TagRuleConflict.findIncomingConflicts(
            listOf(rule("罗小黑战记"), rule("原神5000users入り"), rule("无关的标签")),
            false,
            emptyList(),
            listOf(rule("罗小黑"), rule("原神")),
        )
        // 前两条各撞一条白名单规则，第三条谁都不撞。
        assertEquals(2, hits.size)
        assertTrue(hits.all { !it.sameList() })
    }

    @Test
    fun `rules inside the same batch are not asked about each other`() {
        // 弹窗每颗按钮都是「留哪一边」，而本批两条都还没入库，没有哪边是「原有」。
        // 它们写进去后各自独立判定、互不覆盖，留着不会出功能问题。
        val hits = TagRuleConflict.findIncomingConflicts(
            listOf(rule("罗小黑"), rule("罗小黑战记")),
            false,
            emptyList(),
            emptyList(),
        )
        assertTrue(hits.isEmpty())
    }

    @Test
    fun `blank and null inputs produce no hits`() {
        assertTrue(
            TagRuleConflict.findIncomingConflicts(listOf(rule("")), true, null, null).isEmpty()
        )
        assertTrue(TagRuleConflict.findIncomingConflicts(null, true, null, null).isEmpty())
        assertTrue(TagRuleConflict.findIncomingConflicts(emptyList(), true, null, null).isEmpty())
    }
    // ── 改名：摘掉自己再判 ───────────────────────────────────────────

    @Test
    fun `renaming a rule does not conflict with the line being renamed`() {
        // 白名单 [罗小黑, 罗小黑战记]，把 罗小黑 改成 罗小黑战：
        // 不摘掉自己会同时命中 [罗小黑, 罗小黑战记] 两条，只剩一条才是对的。
        val old = rule("罗小黑")
        val allow = listOf(rule("罗小黑"), rule("罗小黑战记"))
        val hits = TagRuleConflict.findRenameConflicts(old, rule("罗小黑战"), true, null, allow)
        assertEquals(1, hits.size)
        assertEquals("罗小黑战记", TagRuleConflict.displayName(hits[0].existing))
    }

    @Test
    fun `rename only drops the line with the same mode`() {
        // 白名单里 罗小黑 同时有文本和正则两行。改文本那条时，正则那条仍要参与判定——
        // 它跟新名字照样可能重叠，摘掉它就漏报了。
        val old = rule("罗小黑")
        val allow = listOf(rule("罗小黑"), rule("罗小黑", regex = true))
        val hits = TagRuleConflict.findRenameConflicts(old, rule("罗小黑TV"), true, null, allow)
        assertEquals(1, hits.size)
        assertTrue(TagRuleConflict.isRegexRule(hits[0].existing))
    }

    @Test
    fun `renaming onto a rule in the other list is reported`() {
        val hits = TagRuleConflict.findRenameConflicts(
            rule("罗小黑"),
            rule("罗小黑战记"),
            true,
            listOf(rule("罗小黑战记")),
            listOf(rule("罗小黑")),
        )
        assertEquals(1, hits.size)
        assertFalse(hits[0].sameList())
    }

    @Test
    fun `rename without the old rule degrades to a plain add check`() {
        // oldBean 为 null 表示「不知道旧规则」，退化成新增判定，不摘任何东西
        val allow = listOf(rule("罗小黑"), rule("罗小黑战记"))
        assertEquals(
            2,
            TagRuleConflict.findRenameConflicts(null, rule("罗小黑战"), true, null, allow).size,
        )
    }

    @Test
    fun `rename to an unrelated name reports nothing`() {
        val allow = listOf(rule("罗小黑"))
        assertTrue(
            TagRuleConflict.findRenameConflicts(rule("罗小黑"), rule("初音未来"), true, null, allow)
                .isEmpty()
        )
    }
}
