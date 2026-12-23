package com.xnotes.core.text

/**
 * Pure-Kotlin utilities for normalizing AI-generated Markdown math delimiters and tokenizing
 * Markdown blocks/inlines safely for both live preview (Item 23 / Item 27) and document saving.
 *
 * Design guarantees:
 * - Converts `\[...\]` -> `$$...$$`, `\(...\)` -> `$...$`, and ```` ```latex ```` / ```` ```math ```` / ```` ```tex ````
 *   fences -> `$$...$$`.
 * - Never touches regular fenced code blocks (e.g. ```` ```kotlin ````, ```` ```bash ````) or inline code spans (`` `...` ``).
 * - Never corrupts currency values (`$50`, `$10 and $20`, `$10-$20`) or shell variables (`$HOME`, `$1`).
 */
object MarkdownMathNormalizer {

    private val MATH_FENCE_LANGS = setOf("latex", "math", "tex")

    /**
     * Normalizes common AI LaTeX math wrappers into clean `$...$` and `$$...$$` delimiters while
     * strictly leaving code blocks, inline code spans, prices, and shell variables intact.
     */
    fun normalizeAiMarkdownMath(markdown: String): String {
        if (markdown.isEmpty()) return ""
        val clean = markdown.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val lines = clean.split('\n')
        val out = ArrayList<String>(lines.size)
        var i = 0

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()

            // 1. Fenced code block (``` or ~~~)
            val fence = parseFenceOpen(trimmed)
            if (fence != null) {
                val (fenceChar, fenceLen, lang) = fence
                val innerLines = ArrayList<String>()
                var j = i + 1
                var closed = false
                while (j < lines.size) {
                    if (isFenceClose(lines[j].trim(), fenceChar, fenceLen)) {
                        closed = true
                        break
                    }
                    innerLines.add(lines[j])
                    j++
                }

                if (closed && lang in MATH_FENCE_LANGS) {
                    val expr = stripOuterMathDelimiters(innerLines.joinToString("\n").trim())
                    if (expr.isNotBlank()) {
                        out.add("$$")
                        out.add(expr)
                        out.add("$$")
                    }
                    i = j + 1
                    continue
                } else {
                    // Regular code block (or unclosed fence): emit verbatim untouched.
                    val endIdx = if (closed) j else lines.lastIndex
                    for (k in i..endIdx) out.add(lines[k])
                    i = endIdx + 1
                    continue
                }
            }

            // 2. Multi-line block `\[ ... \]` starting at line start (not inside blockquote/table)
            if (trimmed.startsWith("\\[") && !line.trimStart().startsWith(">")) {
                val afterOpen = trimmed.substring(2)
                val closeOnSame = findUnescapedSequence(afterOpen, "\\]", 0)
                if (closeOnSame < 0) {
                    val body = ArrayList<String>()
                    if (afterOpen.isNotBlank()) body.add(afterOpen.trim())
                    var j = i + 1
                    var foundClose = -1
                    var trailingAfterClose = ""
                    while (j < lines.size) {
                        val candidate = lines[j]
                        // Stop if we hit a code fence so we don't swallow the whole document.
                        if (parseFenceOpen(candidate.trimStart()) != null) break
                        val pos = findUnescapedSequence(candidate, "\\]", 0)
                        if (pos >= 0) {
                            val before = candidate.substring(0, pos).trim()
                            if (before.isNotEmpty()) body.add(before)
                            trailingAfterClose = candidate.substring(pos + 2).trim()
                            foundClose = j
                            break
                        }
                        body.add(candidate)
                        j++
                    }
                    if (foundClose >= 0) {
                        val expr = body.joinToString("\n").trim()
                        if (expr.isNotEmpty()) {
                            out.add("$$")
                            out.add(expr)
                            out.add("$$")
                        }
                        if (trailingAfterClose.isNotEmpty()) {
                            out.add(normalizeInlineBracketMath(trailingAfterClose))
                        }
                        i = foundClose + 1
                        continue
                    }
                }
            }

            // 3. Single-line `\[ ... \]` standing alone on a line (not blockquote / table)
            val fullTrimmed = line.trim()
            if (fullTrimmed.startsWith("\\[") && fullTrimmed.endsWith("\\]") &&
                !fullTrimmed.startsWith(">") && !fullTrimmed.contains('|') &&
                findUnescapedSequence(fullTrimmed, "\\]", 2) == fullTrimmed.length - 2
            ) {
                val expr = fullTrimmed.substring(2, fullTrimmed.length - 2).trim()
                if (expr.isNotEmpty()) {
                    out.add("$$")
                    out.add(expr)
                    out.add("$$")
                    i++
                    continue
                }
            }

            // 4. Normal line: normalize inline `\(...\)` and inline `\[...\]` outside backtick code spans
            out.add(normalizeInlineBracketMath(line))
            i++
        }

        return out.joinToString("\n")
    }

    /**
     * Replaces `\(...\)` -> `$...$` and `\[...\]` -> `$$...$$` on a single line while leaving
     * inline code spans (`` `...` ``) and literal `$` prices/variables completely untouched.
     */
    internal fun normalizeInlineBracketMath(line: String): String {
        if (!line.contains("\\(") && !line.contains("\\[")) return line
        val sb = StringBuilder(line.length + 8)
        var i = 0
        val n = line.length

        while (i < n) {
            val ch = line[i]

            // Skip inline code span (`...`, ``...``, etc.) verbatim
            if (ch == '`') {
                var tickCount = 0
                while (i + tickCount < n && line[i + tickCount] == '`') tickCount++
                val closePos = findClosingBackticks(line, i + tickCount, tickCount)
                if (closePos >= 0) {
                    sb.append(line, i, closePos + tickCount)
                    i = closePos + tickCount
                    continue
                } else {
                    sb.append(line, i, i + tickCount)
                    i += tickCount
                    continue
                }
            }

            // Check for unescaped `\(` or `\[`
            if (ch == '\\' && i + 1 < n && (line[i + 1] == '(' || line[i + 1] == '[') && !isEscaped(line, i)) {
                val isDisplay = line[i + 1] == '['
                val closeSeq = if (isDisplay) "\\]" else "\\)"
                val closePos = findUnescapedSequence(line, closeSeq, i + 2)
                if (closePos >= 0) {
                    val inner = line.substring(i + 2, closePos).trim()
                    if (inner.isNotEmpty()) {
                        if (isDisplay) {
                            sb.append("$$").append(inner).append("$$")
                        } else {
                            sb.append('$').append(inner).append('$')
                        }
                    } else {
                        sb.append(line, i, closePos + 2)
                    }
                    i = closePos + 2
                    continue
                }
            }

            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun parseFenceOpen(trimmedStart: String): Triple<Char, Int, String>? {
        if (trimmedStart.length < 3) return null
        val ch = trimmedStart[0]
        if (ch != '`' && ch != '~') return null
        var count = 0
        while (count < trimmedStart.length && trimmedStart[count] == ch) count++
        if (count < 3) return null
        val info = trimmedStart.substring(count).trim()
        // Backtick info strings cannot contain backticks (CommonMark rule)
        if (ch == '`' && info.contains('`')) return null
        val lang = info.split(Regex("\\s+"), limit = 2).firstOrNull().orEmpty().lowercase()
        return Triple(ch, count, lang)
    }

    private fun isFenceClose(trimmed: String, fenceChar: Char, minLen: Int): Boolean {
        if (trimmed.length < minLen) return false
        var count = 0
        while (count < trimmed.length && trimmed[count] == fenceChar) count++
        return count >= minLen && count == trimmed.length
    }

    private fun stripOuterMathDelimiters(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("$$") && s.endsWith("$$") && s.length > 4) {
            s = s.removePrefix("$$").removeSuffix("$$").trim()
        } else if (s.startsWith("\\[") && s.endsWith("\\]") && s.length > 4) {
            s = s.removePrefix("\\[").removeSuffix("\\]").trim()
        }
        return s
    }

    private fun findClosingBackticks(s: String, from: Int, tickCount: Int): Int {
        var i = from
        val n = s.length
        while (i < n) {
            if (s[i] == '`') {
                var run = 0
                while (i + run < n && s[i + run] == '`') run++
                if (run == tickCount) return i
                i += run
            } else {
                i++
            }
        }
        return -1
    }

    private fun isEscaped(s: String, index: Int): Boolean {
        var backslashes = 0
        var j = index - 1
        while (j >= 0 && s[j] == '\\') {
            backslashes++
            j--
        }
        return (backslashes % 2) == 1
    }

    private fun findUnescapedSequence(s: String, seq: String, from: Int): Int {
        var idx = s.indexOf(seq, from)
        while (idx >= 0) {
            if (!isEscaped(s, idx)) return idx
            idx = s.indexOf(seq, idx + 1)
        }
        return -1
    }

    // --- Pure JVM-testable Inline Markdown + Math Tokenizer ---

    sealed class InlineToken {
        data class Plain(val text: String) : InlineToken()
        data class Bold(val text: String) : InlineToken()
        data class Italic(val text: String) : InlineToken()
        data class BoldItalic(val text: String) : InlineToken()
        data class Highlight(val text: String) : InlineToken()
        data class Strike(val text: String) : InlineToken()
        data class Code(val text: String) : InlineToken()
        data class Link(val label: String, val url: String) : InlineToken()
        data class Math(val latex: String, val display: Boolean) : InlineToken()
    }

    /**
     * Tokenizes a single inline Markdown string into styled spans and LaTeX math tokens.
     *
     * Strictly protects:
     * - Inline code spans (`` `...` ``) from bold/italic/math parsing.
     * - Currency amounts (`$50`, `$10 and $20`, `$10-$20`, `($10/$20)`) and shell variables (`$HOME`).
     * - Escaped dollar signs (`\$`).
     */
    fun tokenizeInlineMarkdown(text: String): List<InlineToken> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<InlineToken>()
        val plain = StringBuilder()
        val n = text.length
        var i = 0

        fun flushPlain() {
            if (plain.isNotEmpty()) {
                out.add(InlineToken.Plain(plain.toString()))
                plain.setLength(0)
            }
        }

        while (i < n) {
            val ch = text[i]

            // Escaped dollar `\$` -> literal `$`
            if (ch == '\\' && i + 1 < n && text[i + 1] == '$') {
                plain.append('$')
                i += 2
                continue
            }

            // 1. Inline code span (`...`, ``...``)
            if (ch == '`') {
                var ticks = 0
                while (i + ticks < n && text[i + ticks] == '`') ticks++
                val close = findClosingBackticks(text, i + ticks, ticks)
                if (close >= 0) {
                    val inner = text.substring(i + ticks, close).let { raw ->
                        if (raw.length >= 2 && raw.startsWith(' ') && raw.endsWith(' ') && raw.any { it != ' ' }) {
                            raw.substring(1, raw.length - 1)
                        } else raw
                    }
                    flushPlain()
                    out.add(InlineToken.Code(inner))
                    i = close + ticks
                    continue
                }
            }

            // 2. Inline math `$$...$$` or `$...$`
            if (ch == '$' && !isEscaped(text, i)) {
                if (i + 1 < n && text[i + 1] == '$') {
                    // Display math inline `$$...$$`
                    val close = findUnescapedSequence(text, "$$", i + 2)
                    if (close > i + 2) {
                        val inner = text.substring(i + 2, close).trim()
                        if (inner.isNotEmpty()) {
                            flushPlain()
                            out.add(InlineToken.Math(inner, display = true))
                            i = close + 2
                            continue
                        }
                    }
                } else {
                    // Inline math `$...$` with strict currency & shell-variable guards
                    val mathMatch = tryMatchInlineDollarMath(text, i)
                    if (mathMatch != null) {
                        val (latex, nextIdx) = mathMatch
                        flushPlain()
                        out.add(InlineToken.Math(latex, display = false))
                        i = nextIdx
                        continue
                    }
                }
            }

            // 3. Bold+Italic `***...***`
            if (text.startsWith("***", i)) {
                val close = text.indexOf("***", i + 3)
                if (close > i + 3) {
                    flushPlain()
                    out.add(InlineToken.BoldItalic(text.substring(i + 3, close)))
                    i = close + 3
                    continue
                }
            }

            // 4. Bold `**...**`
            if (text.startsWith("**", i)) {
                val close = text.indexOf("**", i + 2)
                if (close > i + 2) {
                    flushPlain()
                    out.add(InlineToken.Bold(text.substring(i + 2, close)))
                    i = close + 2
                    continue
                }
            }

            // 5. Highlight `==...==`
            if (text.startsWith("==", i)) {
                val close = text.indexOf("==", i + 2)
                if (close > i + 2) {
                    flushPlain()
                    out.add(InlineToken.Highlight(text.substring(i + 2, close)))
                    i = close + 2
                    continue
                }
            }

            // 6. Strikethrough `~~...~~`
            if (text.startsWith("~~", i)) {
                val close = text.indexOf("~~", i + 2)
                if (close > i + 2) {
                    flushPlain()
                    out.add(InlineToken.Strike(text.substring(i + 2, close)))
                    i = close + 2
                    continue
                }
            }

            // 7. Markdown link `[label](url)`
            if (ch == '[') {
                val closeBracket = text.indexOf(']', i + 1)
                if (closeBracket > i + 1 && closeBracket + 1 < n && text[closeBracket + 1] == '(') {
                    val closeParen = text.indexOf(')', closeBracket + 2)
                    if (closeParen > closeBracket + 2) {
                        val label = text.substring(i + 1, closeBracket)
                        val url = text.substring(closeBracket + 2, closeParen)
                        flushPlain()
                        out.add(InlineToken.Link(label, url))
                        i = closeParen + 1
                        continue
                    }
                }
            }

            // 8. Italic `*...*` (single asterisk, not followed by space or another `*`)
            if (ch == '*' && i + 1 < n && text[i + 1] != '*' && !text[i + 1].isWhitespace()) {
                var close = text.indexOf('*', i + 1)
                while (close > i + 1 && text[close - 1].isWhitespace()) {
                    close = text.indexOf('*', close + 1)
                }
                if (close > i + 1 && (close + 1 >= n || text[close + 1] != '*')) {
                    flushPlain()
                    out.add(InlineToken.Italic(text.substring(i + 1, close)))
                    i = close + 1
                    continue
                }
            }

            plain.append(ch)
            i++
        }
        flushPlain()
        return out
    }

    /**
     * Matches `$...$` starting at [start] only when it is genuine inline math rather than currency
     * or shell variables. Returns `(trimmedLatex, indexAfterClosingDollar)` or null.
     */
    private fun tryMatchInlineDollarMath(text: String, start: Int): Pair<String, Int>? {
        val n = text.length
        var j = start + 1
        while (j < n) {
            val c = text[j]
            if (c == '\n') return null
            if (c == '$' && !isEscaped(text, j)) {
                // Single `$` cannot close on the first half of `$$`
                if (j + 1 < n && text[j + 1] == '$') return null
                // Closing `$` followed immediately by a digit indicates currency like `$10-$20` or `$10/$20`
                if (j + 1 < n && text[j + 1] in '0'..'9') return null
                val raw = text.substring(start + 1, j)
                if (raw.isBlank()) return null
                // Pandoc / MarkdownParser symmetry rule: rejects `$10 and $20`, `$HOME and $PATH`
                if (raw.first().isWhitespace() != raw.last().isWhitespace()) return null
                // Extra guard: if inner starts with a digit and has no math operators/backslashes/letters
                // after a currency separator like `$10, $20` (already caught by trailing space, but safe)
                return raw.trim() to (j + 1)
            }
            j++
        }
        return null
    }
}
