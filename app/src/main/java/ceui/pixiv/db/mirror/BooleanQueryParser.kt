package ceui.pixiv.db.mirror

import java.util.Locale

/**
 * 布尔组合检索词法与语法解析引擎（Shunting-Yard，#1418）。
 *
 * 支持语法：
 * - 空格分隔隐式 AND：`原神 雷电将军`
 * - 显式逻辑运算符（大小写不敏感）：`AND`、`OR`、`NOT`
 * - 前缀取反：`-AI`、`- AI`、`-(原神 OR 崩坏)`、`NOT AI`
 * - 括号分组：支持半角 `(` `)` 与全角 `（` `）`
 * - 引号短语：`"fate/grand order"`（词内可含空格）
 *
 * 优先级：`NOT` / `-`（一元，最高） > `AND` > `OR`。
 * 纯 Kotlin，无 Android 依赖，可直接编译为参数化 SQL（绝不拼接用户输入）或内存求值。
 */
object BooleanQueryParser {

    /** 单条表达式最多允许的词项数，防止极端输入拖慢 SQLite 查询。 */
    const val MAX_TERMS = 16

    fun parse(raw: String): BooleanQueryResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return BooleanQueryResult.Empty

        val tokens = tokenize(trimmed)
        if (tokens.isEmpty()) return BooleanQueryResult.Empty

        val normalized = insertImplicitAnd(tokens)
        val termCount = normalized.count { it is Token.Term }
        if (termCount == 0) return BooleanQueryResult.Invalid(BooleanQueryError.EMPTY_GROUP)
        if (termCount > MAX_TERMS) return BooleanQueryResult.Invalid(BooleanQueryError.TOO_MANY_TERMS)

        val rpn = toPostfix(normalized) ?: return BooleanQueryResult.Invalid(BooleanQueryError.UNMATCHED_PAREN)
        val expr = buildAst(rpn) ?: return BooleanQueryResult.Invalid(BooleanQueryError.UNEXPECTED_OPERATOR)
        return BooleanQueryResult.Parsed(expr = expr, positiveTerms = collectPositiveTerms(expr))
    }

    private sealed interface Token {
        data class Term(val text: String, val negated: Boolean = false) : Token
        data object And : Token
        data object Or : Token
        data object Not : Token
        data object LParen : Token
        data object RParen : Token
    }

    private fun tokenize(input: String): List<Token> {
        val out = ArrayList<Token>()
        val n = input.length
        var i = 0
        while (i < n) {
            val ch = input[i]
            when {
                ch.isWhitespace() -> i++
                ch == '(' || ch == '（' -> {
                    out += Token.LParen
                    i++
                }
                ch == ')' || ch == '）' -> {
                    out += Token.RParen
                    i++
                }
                ch == '"' || ch == '“' || ch == '”' -> {
                    val closing = if (ch == '“') '”' else ch
                    i++
                    val start = i
                    while (i < n && input[i] != closing && input[i] != '"') i++
                    val phrase = input.substring(start, i).trim()
                    if (i < n) i++
                    if (phrase.isNotEmpty()) {
                        out += Token.Term(phrase.lowercase(Locale.ROOT))
                    }
                }
                ch == '-' -> {
                    // 连续纯 '-'（如 "--"）或孤立尾部 '-' 按字面词处理，不误判成悬空取反符
                    var j = i + 1
                    while (j < n && input[j].isWhitespace()) j++
                    if (j < n && (input[j] == '(' || input[j] == '（')) {
                        out += Token.Not
                        i = j
                    } else if (j < n && (input[j] == '"' || input[j] == '“')) {
                        out += Token.Not
                        i = j
                    } else {
                        // 检查紧随其后是否还有非 '-' 词字符（支持 "-AI" 与 "- AI"）
                        val afterSpaces = j
                        if (afterSpaces < n && input[afterSpaces] != '-' &&
                            input[afterSpaces] != ')' && input[afterSpaces] != '）'
                        ) {
                            val wordEnd = scanWordEnd(input, afterSpaces)
                            val word = input.substring(afterSpaces, wordEnd)
                            if (word.isNotEmpty() && !word.equals("OR", ignoreCase = true) &&
                                !word.equals("AND", ignoreCase = true) &&
                                !word.equals("NOT", ignoreCase = true)
                            ) {
                                out += Token.Term(word.lowercase(Locale.ROOT), negated = true)
                                i = wordEnd
                            } else {
                                out += Token.Not
                                i = afterSpaces
                            }
                        } else {
                            val wordEnd = scanWordEnd(input, i)
                            val literal = input.substring(i, wordEnd)
                            if (literal.isNotEmpty()) {
                                out += Token.Term(literal.lowercase(Locale.ROOT))
                            }
                            i = wordEnd
                        }
                    }
                }
                else -> {
                    val end = scanWordEnd(input, i)
                    val word = input.substring(i, end)
                    i = end
                    when {
                        word.equals("AND", ignoreCase = true) -> out += Token.And
                        word.equals("OR", ignoreCase = true) -> out += Token.Or
                        word.equals("NOT", ignoreCase = true) -> out += Token.Not
                        else -> out += Token.Term(word.lowercase(Locale.ROOT))
                    }
                }
            }
        }
        return out
    }

    private fun scanWordEnd(input: String, start: Int): Int {
        var i = start
        val n = input.length
        while (i < n) {
            val c = input[i]
            if (c.isWhitespace() || c == '(' || c == ')' || c == '（' || c == '）' || c == '"') {
                break
            }
            i++
        }
        return i
    }

    private fun insertImplicitAnd(tokens: List<Token>): List<Token> {
        val out = ArrayList<Token>(tokens.size * 2)
        for (idx in tokens.indices) {
            val curr = tokens[idx]
            if (idx > 0) {
                val prev = tokens[idx - 1]
                val prevCanEnd = prev is Token.Term || prev is Token.RParen
                val currCanStart = curr is Token.Term || curr is Token.LParen || curr is Token.Not
                if (prevCanEnd && currCanStart) {
                    out += Token.And
                }
            }
            out += curr
        }
        return out
    }

    private fun precedence(token: Token): Int = when (token) {
        Token.Or -> 1
        Token.And -> 2
        Token.Not -> 3
        else -> 0
    }

    private fun isRightAssociative(token: Token): Boolean = token is Token.Not

    private fun toPostfix(tokens: List<Token>): List<Token>? {
        val output = ArrayList<Token>(tokens.size)
        val ops = ArrayDeque<Token>()
        for (token in tokens) {
            when (token) {
                is Token.Term -> output += token
                Token.And, Token.Or, Token.Not -> {
                    while (ops.isNotEmpty()) {
                        val top = ops.last()
                        if (top == Token.LParen) break
                        val topPrec = precedence(top)
                        val curPrec = precedence(token)
                        if (topPrec > curPrec || (topPrec == curPrec && !isRightAssociative(token))) {
                            output += ops.removeLast()
                        } else {
                            break
                        }
                    }
                    ops.addLast(token)
                }
                Token.LParen -> ops.addLast(token)
                Token.RParen -> {
                    while (ops.isNotEmpty() && ops.last() != Token.LParen) {
                        output += ops.removeLast()
                    }
                    if (ops.isEmpty() || ops.last() != Token.LParen) return null
                    ops.removeLast()
                }
            }
        }
        while (ops.isNotEmpty()) {
            val top = ops.removeLast()
            if (top == Token.LParen || top == Token.RParen) return null
            output += top
        }
        return output
    }

    private fun buildAst(rpn: List<Token>): BooleanExpr? {
        val stack = ArrayDeque<BooleanExpr>()
        for (token in rpn) {
            when (token) {
                is Token.Term -> {
                    val base: BooleanExpr = BooleanExpr.Term(token.text)
                    stack.addLast(if (token.negated) BooleanExpr.Not(base) else base)
                }
                Token.Not -> {
                    val operand = stack.removeLastOrNull() ?: return null
                    stack.addLast(BooleanExpr.Not(operand))
                }
                Token.And -> {
                    val right = stack.removeLastOrNull() ?: return null
                    val left = stack.removeLastOrNull() ?: return null
                    stack.addLast(BooleanExpr.And(left, right))
                }
                Token.Or -> {
                    val right = stack.removeLastOrNull() ?: return null
                    val left = stack.removeLastOrNull() ?: return null
                    stack.addLast(BooleanExpr.Or(left, right))
                }
                Token.LParen, Token.RParen -> return null
            }
        }
        return if (stack.size == 1) stack.first() else null
    }

    /** 收集非取反分支中的所有正向关键词（去重保序），供卡片高亮命中标签使用。 */
    private fun collectPositiveTerms(expr: BooleanExpr): List<String> {
        val out = LinkedHashSet<String>()
        fun walk(node: BooleanExpr, negated: Boolean) {
            when (node) {
                is BooleanExpr.Term -> if (!negated) out += node.text
                is BooleanExpr.Not -> walk(node.child, !negated)
                is BooleanExpr.And -> {
                    walk(node.left, negated)
                    walk(node.right, negated)
                }
                is BooleanExpr.Or -> {
                    walk(node.left, negated)
                    walk(node.right, negated)
                }
            }
        }
        walk(expr, negated = false)
        return out.toList()
    }
}

sealed interface BooleanQueryResult {
    data object Empty : BooleanQueryResult
    data class Parsed(
        val expr: BooleanExpr,
        val positiveTerms: List<String>,
    ) : BooleanQueryResult
    data class Invalid(val error: BooleanQueryError) : BooleanQueryResult
}

enum class BooleanQueryError {
    UNMATCHED_PAREN,
    UNEXPECTED_OPERATOR,
    EMPTY_GROUP,
    TOO_MANY_TERMS,
}

sealed interface BooleanExpr {
    data class Term(val text: String) : BooleanExpr
    data class Not(val child: BooleanExpr) : BooleanExpr
    data class And(val left: BooleanExpr, val right: BooleanExpr) : BooleanExpr
    data class Or(val left: BooleanExpr, val right: BooleanExpr) : BooleanExpr

    /** 内存求值：供卡片标签匹配与单元测试使用。 */
    fun evaluate(matchesTerm: (String) -> Boolean): Boolean = when (this) {
        is Term -> matchesTerm(text)
        is Not -> !child.evaluate(matchesTerm)
        is And -> left.evaluate(matchesTerm) && right.evaluate(matchesTerm)
        is Or -> left.evaluate(matchesTerm) || right.evaluate(matchesTerm)
    }

    /** 编译为参数化 SQL WHERE 子句；用户输入一律经 [args] 绑定，绝不拼接裸文本。 */
    fun toSql(
        args: MutableList<Any?>,
        compileTerm: (term: String, args: MutableList<Any?>) -> String,
    ): String = when (this) {
        is Term -> compileTerm(text, args)
        is Not -> "NOT (${child.toSql(args, compileTerm)})"
        is And -> "(${left.toSql(args, compileTerm)} AND ${right.toSql(args, compileTerm)})"
        is Or -> "(${left.toSql(args, compileTerm)} OR ${right.toSql(args, compileTerm)})"
    }
}
