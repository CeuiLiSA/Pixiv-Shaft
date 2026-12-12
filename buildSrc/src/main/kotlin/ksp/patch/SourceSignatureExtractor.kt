package ksp.patch

import java.io.File
import java.security.MessageDigest

internal data class SourceSignatures(
    val strippedHash: String,
    val declHash: String,
)

internal object SourceSignatureExtractor {

    private enum class HeaderKind {
        NONE,
        CLASS_LIKE,
        FUNC_LIKE,
        EXPR_EQ,
    }

    fun compute(file: File): SourceSignatures {
        val text = file.readText(Charsets.UTF_8)
        val isKotlin = file.extension.equals("kt", ignoreCase = true) ||
            file.extension.equals("kts", ignoreCase = true)
        return computeFromText(text, isKotlin)
    }

    fun computeFromText(text: String, isKotlin: Boolean): SourceSignatures {
        val tokens = tokenize(text, isKotlin)
        val strippedDigest = MessageDigest.getInstance("SHA-256")
        for (i in tokens.indices) {
            if (i > 0) strippedDigest.update(' '.code.toByte())
            strippedDigest.update(tokens[i].toByteArray(Charsets.UTF_8))
        }

        val declDigest = MessageDigest.getInstance("SHA-256")
        emitDeclTokens(tokens, isKotlin, declDigest)

        return SourceSignatures(
            strippedHash = toHex(strippedDigest.digest()),
            declHash = toHex(declDigest.digest()),
        )
    }

    private fun emitDeclTokens(tokens: List<String>, isKotlin: Boolean, digest: MessageDigest) {
        var parenDepth = 0
        var headerKind = HeaderKind.NONE
        var sawParenCloseInJava = false
        var sawAnnotationBeforeDecl = false
        var first = true

        fun emit(tok: String) {
            if (!first) digest.update(' '.code.toByte())
            first = false
            digest.update(tok.toByteArray(Charsets.UTF_8))
        }

        var i = 0
        val n = tokens.size
        while (i < n) {
            val tok = tokens[i]
            if (isKotlin && parenDepth == 0 && !sawAnnotationBeforeDecl &&
                tok == "private" && i + 1 < n && tokens[i + 1] == "fun"
            ) {
                val endIdx = trySkipUnannotatedPrivateFun(tokens, i)
                if (endIdx > i) {
                    i = endIdx
                    headerKind = HeaderKind.NONE
                    sawAnnotationBeforeDecl = false
                    continue
                }
            }
            when (tok) {
                "@" -> {
                    if (parenDepth == 0) sawAnnotationBeforeDecl = true
                    emit(tok)
                }
                "(" -> {
                    if (parenDepth == 0 && (tok == "(") && i > 0 && (tokens[i - 1] == "get" || tokens[i - 1] == "set")) {
                        if (headerKind == HeaderKind.NONE) {
                            headerKind = HeaderKind.FUNC_LIKE
                        }
                    }
                    parenDepth++
                    sawParenCloseInJava = false
                    emit(tok)
                }
                ")" -> {
                    if (parenDepth > 0) parenDepth--
                    if (parenDepth == 0 && !isKotlin && headerKind == HeaderKind.NONE) {
                        sawParenCloseInJava = true
                    }
                    emit(tok)
                }
                "{" -> {
                    val shouldElide = parenDepth == 0 && (
                        headerKind == HeaderKind.FUNC_LIKE ||
                            (!isKotlin && sawParenCloseInJava && headerKind == HeaderKind.NONE)
                        )
                    if (shouldElide) {
                        // Scan matching '}' and check if '@' appears inside the body.
                        var depth = 1
                        var j = i + 1
                        var hasAnnotation = false
                        while (j < n && depth > 0) {
                            val inner = tokens[j]
                            if (inner == "{") depth++
                            else if (inner == "}") depth--
                            else if (inner == "@") hasAnnotation = true
                            j++
                        }
                        if (!hasAnnotation && depth == 0) {
                            emit("{")
                            emit("}")
                            i = j
                            headerKind = HeaderKind.NONE
                            sawParenCloseInJava = false
                            sawAnnotationBeforeDecl = false
                            continue
                        }
                    }
                    headerKind = HeaderKind.NONE
                    sawParenCloseInJava = false
                    sawAnnotationBeforeDecl = false
                    emit(tok)
                }
                "}" -> {
                    headerKind = HeaderKind.NONE
                    sawParenCloseInJava = false
                    sawAnnotationBeforeDecl = false
                    emit(tok)
                }
                ";" -> {
                    if (parenDepth == 0) {
                        headerKind = HeaderKind.NONE
                        sawParenCloseInJava = false
                        sawAnnotationBeforeDecl = false
                    }
                    emit(tok)
                }
                "=" -> {
                    if (parenDepth == 0) {
                        headerKind = HeaderKind.EXPR_EQ
                        sawParenCloseInJava = false
                    }
                    emit(tok)
                }
                "class", "interface", "object", "enum", "record" -> {
                    if (parenDepth == 0) {
                        headerKind = HeaderKind.CLASS_LIKE
                        sawParenCloseInJava = false
                        sawAnnotationBeforeDecl = false
                    }
                    emit(tok)
                }
                "fun", "init", "constructor" -> {
                    if (parenDepth == 0 && isKotlin) {
                        headerKind = HeaderKind.FUNC_LIKE
                        sawAnnotationBeforeDecl = false
                    }
                    emit(tok)
                }
                "val", "var" -> {
                    if (parenDepth == 0 && isKotlin) {
                        headerKind = HeaderKind.NONE
                        sawAnnotationBeforeDecl = false
                    }
                    emit(tok)
                }
                "new" -> {
                    if (parenDepth == 0 && !isKotlin) {
                        headerKind = HeaderKind.CLASS_LIKE
                        sawParenCloseInJava = false
                    }
                    emit(tok)
                }
                else -> emit(tok)
            }
            i++
        }
    }

    private fun trySkipUnannotatedPrivateFun(tokens: List<String>, startIdx: Int): Int {
        // Expect: private fun [typeParams] name (...) [: ReturnType] { ... }
        val n = tokens.size
        var j = startIdx + 2
        var pDepth = 0
        var seenParen = false
        while (j < n) {
            val t = tokens[j]
            if (t == "@") return -1
            if (t == "(") {
                pDepth++
                seenParen = true
            } else if (t == ")") {
                if (pDepth > 0) pDepth--
            } else if (pDepth == 0) {
                if (t == "=" || t == ";") return -1
                if (t == "{") {
                    if (!seenParen) return -1
                    var bDepth = 1
                    var k = j + 1
                    while (k < n && bDepth > 0) {
                        val inner = tokens[k]
                        if (inner == "@") return -1
                        if (inner == "{") bDepth++
                        else if (inner == "}") bDepth--
                        k++
                    }
                    return if (bDepth == 0) k else -1
                }
            }
            j++
        }
        return -1
    }

    private fun tokenize(text: String, nestedBlockComments: Boolean): List<String> {
        val out = ArrayList<String>(text.length / 6 + 16)
        val n = text.length
        var i = 0
        while (i < n) {
            val c = text[i]
            when {
                c.isWhitespace() -> i++
                c == '/' && i + 1 < n && text[i + 1] == '/' -> {
                    i += 2
                    while (i < n && text[i] != '\n') i++
                }
                c == '/' && i + 1 < n && text[i + 1] == '*' -> {
                    i += 2
                    var depth = 1
                    while (i < n && depth > 0) {
                        if (nestedBlockComments && text[i] == '/' && i + 1 < n && text[i + 1] == '*') {
                            depth++
                            i += 2
                        } else if (text[i] == '*' && i + 1 < n && text[i + 1] == '/') {
                            depth--
                            i += 2
                        } else {
                            i++
                        }
                    }
                }
                c == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"' -> {
                    val start = i
                    i += 3
                    while (i < n) {
                        if (text[i] == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                            i += 3
                            break
                        }
                        i++
                    }
                    out.add(text.substring(start, i))
                }
                c == '"' -> {
                    val start = i
                    i++
                    while (i < n) {
                        val ch = text[i]
                        if (ch == '\\' && i + 1 < n) {
                            i += 2
                        } else if (ch == '"') {
                            i++
                            break
                        } else {
                            i++
                        }
                    }
                    out.add(text.substring(start, i))
                }
                c == '\'' -> {
                    val start = i
                    i++
                    while (i < n) {
                        val ch = text[i]
                        if (ch == '\\' && i + 1 < n) {
                            i += 2
                        } else if (ch == '\'') {
                            i++
                            break
                        } else {
                            i++
                        }
                    }
                    out.add(text.substring(start, i))
                }
                c == '`' -> {
                    val start = i
                    i++
                    while (i < n && text[i] != '`') i++
                    if (i < n) i++
                    out.add(text.substring(start, i))
                }
                isIdentStart(c) -> {
                    val start = i
                    i++
                    while (i < n && isIdentPart(text[i])) i++
                    out.add(text.substring(start, i))
                }
                c.isDigit() -> {
                    val start = i
                    i++
                    while (i < n && (text[i].isLetterOrDigit() || text[i] == '_')) i++
                    out.add(text.substring(start, i))
                }
                else -> {
                    out.add(c.toString())
                    i++
                }
            }
        }
        return out
    }

    private fun isIdentStart(c: Char): Boolean = c == '_' || Character.isLetter(c)
    private fun isIdentPart(c: Char): Boolean = c == '_' || Character.isLetterOrDigit(c)

    private fun toHex(bytes: ByteArray): String {
        val hex = CharArray(bytes.size * 2)
        val chars = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hex[i * 2] = chars[v ushr 4]
            hex[i * 2 + 1] = chars[v and 0x0F]
        }
        return String(hex)
    }
}
