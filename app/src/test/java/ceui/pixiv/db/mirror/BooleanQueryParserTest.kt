package ceui.pixiv.db.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BooleanQueryParser] 的布尔优先级、排除语法、中文括号、引号短语与非法表达式测试（#1418）。
 */
class BooleanQueryParserTest {

    private fun parseOk(raw: String): BooleanQueryResult.Parsed {
        val result = BooleanQueryParser.parse(raw)
        assertTrue("预期解析成功: '$raw' -> $result", result is BooleanQueryResult.Parsed)
        return result as BooleanQueryResult.Parsed
    }

    private fun eval(raw: String, haystacks: Set<String>): Boolean =
        parseOk(raw).expr.evaluate { term -> haystacks.any { it.contains(term, ignoreCase = true) } }

    @Test
    fun `空串返回 Empty`() {
        assertEquals(BooleanQueryResult.Empty, BooleanQueryParser.parse(""))
        assertEquals(BooleanQueryResult.Empty, BooleanQueryParser.parse("   "))
    }

    @Test
    fun `空格隐式 AND 与显式 OR 优先级正确`() {
        // AND 优先级高于 OR：A OR B C == A OR (B AND C)
        assertTrue(eval("原神 OR 崩坏 雷电", setOf("原神")))
        assertTrue(eval("原神 OR 崩坏 雷电", setOf("崩坏", "雷电")))
        assertFalse(eval("原神 OR 崩坏 雷电", setOf("崩坏")))

        // 显式括号改写优先级：(A OR B) C
        assertTrue(eval("(原神 OR 崩坏) 雷电", setOf("原神", "雷电")))
        assertFalse(eval("(原神 OR 崩坏) 雷电", setOf("原神")))
    }

    @Test
    fun `支持前缀减号、空格减号、NOT 与取反括号组`() {
        assertTrue(eval("原神 -AI", setOf("原神", "手绘")))
        assertFalse(eval("原神 -AI", setOf("原神", "AI")))

        assertTrue(eval("原神 - AI", setOf("原神")))
        assertFalse(eval("原神 - AI", setOf("原神", "AI")))

        assertTrue(eval("原神 NOT r-18g", setOf("原神", "r-18")))
        assertFalse(eval("原神 NOT r-18g", setOf("原神", "r-18g")))

        assertTrue(eval("（白丝 OR 黑丝） -(AI OR 猎奇)", setOf("白丝")))
        assertFalse(eval("（白丝 OR 黑丝） -(AI OR 猎奇)", setOf("黑丝", "猎奇")))
    }

    @Test
    fun `引号短语保留内部空格且全角半角括号通用`() {
        val parsed = parseOk("（\"fate/grand order\" OR 原神） -\"ai generated\"")
        assertTrue(parsed.expr.evaluate { term -> setOf("fate/grand order").any { it.contains(term) } })
        assertFalse(parsed.expr.evaluate { term -> setOf("fate/grand order", "ai generated").any { it.contains(term) } })
        assertEquals(listOf("fate/grand order", "原神"), parsed.positiveTerms)
    }

    @Test
    fun `非法语法返回明确错误码`() {
        assertEquals(
            BooleanQueryResult.Invalid(BooleanQueryError.UNMATCHED_PAREN),
            BooleanQueryParser.parse("(原神 OR 崩坏"),
        )
        assertEquals(
            BooleanQueryResult.Invalid(BooleanQueryError.UNMATCHED_PAREN),
            BooleanQueryParser.parse("原神)"),
        )
        assertEquals(
            BooleanQueryResult.Invalid(BooleanQueryError.EMPTY_GROUP),
            BooleanQueryParser.parse("()"),
        )
        assertEquals(
            BooleanQueryResult.Invalid(BooleanQueryError.UNEXPECTED_OPERATOR),
            BooleanQueryParser.parse("OR 原神"),
        )
        assertEquals(
            BooleanQueryResult.Invalid(BooleanQueryError.UNEXPECTED_OPERATOR),
            BooleanQueryParser.parse("原神 OR"),
        )
        val tooMany = (1..17).joinToString(" ") { "tag$it" }
        assertEquals(
            BooleanQueryResult.Invalid(BooleanQueryError.TOO_MANY_TERMS),
            BooleanQueryParser.parse(tooMany),
        )
    }

    @Test
    fun `连续双减号作为字面词处理不误报错`() {
        val parsed = parseOk("'; DROP TABLE x; --")
        assertTrue(parsed.positiveTerms.contains("--"))
    }

    @Test
    fun `toSql 始终只通过参数绑定传词，不拼接用户输入`() {
        val parsed = parseOk("(原神 OR 'drop) -AI")
        val args = mutableListOf<Any?>()
        val sql = parsed.expr.toSql(args) { term, out ->
            out += "%$term%"
            "col LIKE ?"
        }
        assertFalse(sql, sql.contains("drop"))
        assertFalse(sql, sql.contains("原神"))
        assertEquals(3, sql.count { it == '?' })
        assertEquals(listOf("%原神%", "%'drop%", "%ai%"), args)
    }
}
