package com.xnotes.platform

import com.xnotes.core.text.CalloutKind
import com.xnotes.core.text.CellIndex
import com.xnotes.core.text.ListKind
import com.xnotes.core.text.Paragraph
import com.xnotes.core.text.TextFlow
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.text.Normalizer
import java.util.Locale

/**
 * Pure JVM-testable utilities for Universal Markdown Extraction (Idea 5) and AI Study Generation (Idea 6):
 * - Natural Sort (handles multi-digit numbers and Arabic-Indic digits cleanly).
 * - Unicode NFKC normalization + garbled/broken Arabic & scan quality detection.
 * - Arabic-aware token estimator (`chars / 2.0` Arabic, `chars / 3.5` Latin/other).
 * - Rich [TextFlow] -> Markdown serializer (headings, lists, code, callouts, GFM tables, LaTeX, highlights).
 * - Lightweight streaming `.docx` `word/document.xml` -> Markdown extractor.
 * - Multi-page Vision batch output parser (`<<<PAGE N>>> ... <<<END_PAGE N>>>`).
 */
object DocumentMarkdownUtils {

    private val ARABIC_PRESENTATION_RANGES = listOf(
        0xFB50..0xFDFF, // Arabic Presentation Forms-A
        0xFE70..0xFEFF, // Arabic Presentation Forms-B
    )

    // --- 1. Natural Sort ---

    /**
     * Compares two filenames naturally so `Lec 2.pdf` < `Lec 10.pdf` and `محاضرة ٢.pdf` < `محاضرة ١٠.pdf`.
     */
    fun naturalCompare(a: String, b: String): Int {
        val na = normalizeDigits(a).lowercase(Locale.ROOT)
        val nb = normalizeDigits(b).lowercase(Locale.ROOT)
        var ia = 0
        var ib = 0
        while (ia < na.length && ib < nb.length) {
            val ca = na[ia]
            val cb = nb[ib]
            if (ca.isDigit() && cb.isDigit()) {
                val sa = ia
                while (ia < na.length && na[ia].isDigit()) ia++
                val sb = ib
                while (ib < nb.length && nb[ib].isDigit()) ib++
                val numA = na.substring(sa, ia).trimStart('0').ifEmpty { "0" }
                val numB = nb.substring(sb, ib).trimStart('0').ifEmpty { "0" }
                if (numA.length != numB.length) return numA.length.compareTo(numB.length)
                val cmp = numA.compareTo(numB)
                if (cmp != 0) return cmp
                // Tie-break on leading zeros length (e.g. "01" vs "1")
                val rawLenCmp = (ia - sa).compareTo(ib - sb)
                if (rawLenCmp != 0) return rawLenCmp
            } else {
                if (ca != cb) return ca.compareTo(cb)
                ia++
                ib++
            }
        }
        return na.length.compareTo(nb.length)
    }

    private fun normalizeDigits(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when (ch) {
                in '\u0660'..'\u0669' -> sb.append(('0'.code + (ch.code - 0x0660)).toChar())
                in '\u06F0'..'\u06F9' -> sb.append(('0'.code + (ch.code - 0x06F0)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    // --- 2. NFKC Normalization & Garbled Arabic / Scan Quality Detector ---

    /**
     * Normalizes extracted PDF text using Unicode NFKC (converts Arabic Presentation Forms back
     * into standard Unicode letters, normalizes ligatures & widths) and cleans control noise.
     */
    fun normalizeExtractedText(raw: String): String {
        if (raw.isEmpty()) return ""
        val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        return nfkc
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace('\u00A0', ' ')
            .replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]"), "")
            .replace(Regex("[ \\t]+\n"), "\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    /**
     * Returns `true` when extracted PDF text looks corrupted/garbled — commonly caused by
     * broken PDF ToUnicode CMap tables for Arabic fonts (disconnected single letters separated by
     * spaces, excessive replacement chars `U+FFFD`, private-use glyphs, or unreadable symbols).
     */
    fun isGarbledText(raw: String): Boolean {
        if (raw.isBlank()) return false
        val rawNonSpace = raw.count { !it.isWhitespace() }
        if (rawNonSpace == 0) return false

        // 1. High replacement character (U+FFFD) or Private Use Area (U+E000..U+F8FF) ratio
        var badChars = 0
        var rawPresentationForms = 0
        for (ch in raw) {
            val code = ch.code
            if (code == 0xFFFD || code in 0xE000..0xF8FF) badChars++
            if (ARABIC_PRESENTATION_RANGES.any { code in it }) rawPresentationForms++
        }
        if (badChars >= 3 && badChars.toDouble() / rawNonSpace >= 0.04) return true

        val normalized = normalizeExtractedText(raw)
        val tokens = normalized.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false

        // 2. Broken / disconnected Arabic letters (e.g. "ا ل ف ي ز ي ا ء" or reversed presentation fragments)
        val arabicTokens = tokens.filter { tok -> tok.any { isArabicLetter(it) } }
        if (arabicTokens.size >= 8) {
            val singleCharArabic = arabicTokens.count { tok ->
                tok.count { isArabicLetter(it) } == 1 && tok.length <= 2
            }
            if (singleCharArabic.toDouble() / arabicTokens.size >= 0.45) return true
        }

        // 3. Reversed/broken Arabic from legacy PDFs where Presentation Forms dominate AND
        //    common Arabic prefix "ال" appears reversed as suffix "لا" with broken spacing,
        //    or very high presentation forms + many tiny 1-2 letter fragments.
        if (rawPresentationForms >= 10 && rawPresentationForms.toDouble() / rawNonSpace >= 0.30) {
            val shortTokens = arabicTokens.count { it.length <= 2 }
            if (arabicTokens.size >= 6 && shortTokens.toDouble() / arabicTokens.size >= 0.40) return true
            // Check if presentation-form Arabic words end with isolated Lam-Alef or start with Alef-Lam reversed
            val reversedDefinite = arabicTokens.count { it.length >= 4 && it.endsWith("لا") && !it.startsWith("ال") }
            if (arabicTokens.size >= 6 && reversedDefinite >= 3) return true
        }

        // 4. Excessive non-letter/non-digit gibberish symbols (e.g. broken custom font encoding like "¤§¶¥¢£")
        val meaningful = normalized.count { it.isLetterOrDigit() }
        val nonSpace = normalized.count { !it.isWhitespace() }
        if (nonSpace >= 30 && meaningful.toDouble() / nonSpace < 0.35) return true

        return false
    }

    /**
     * Heuristic deciding whether a PDF page needs Vision AI in `SMART_HYBRID` mode:
     * - Very sparse text (< 35 meaningful alphanumeric chars — likely a scanned page or diagram slide), OR
     * - Corrupted/garbled Arabic or font-encoding text, OR
     * - Contains a prominent embedded image/diagram covering >= 18% of page area (or >= 30_000 pt²).
     */
    fun pageNeedsVisionHybrid(
        rawPageText: String,
        imageRectsPts: FloatArray?,
        pageWidthPts: Float,
        pageHeightPts: Float,
    ): Boolean {
        val norm = normalizeExtractedText(rawPageText)
        val meaningful = norm.count { it.isLetterOrDigit() }
        if (meaningful < 35) return true
        if (isGarbledText(rawPageText)) return true
        if (hasSignificantImage(imageRectsPts, pageWidthPts, pageHeightPts)) return true
        return false
    }

    fun hasSignificantImage(
        imageRectsPts: FloatArray?,
        pageWidthPts: Float,
        pageHeightPts: Float,
    ): Boolean {
        if (imageRectsPts == null || imageRectsPts.size < 4) return false
        val pageArea = (pageWidthPts.toDouble() * pageHeightPts.toDouble()).coerceAtLeast(1.0)
        var maxRatio = 0.0
        var totalImgArea = 0.0
        var i = 0
        while (i + 3 < imageRectsPts.size) {
            val w = kotlin.math.abs(imageRectsPts[i + 2] - imageRectsPts[i]).toDouble()
            val h = kotlin.math.abs(imageRectsPts[i + 3] - imageRectsPts[i + 1]).toDouble()
            if (w >= 40.0 && h >= 40.0) {
                val area = w * h
                totalImgArea += area
                val ratio = area / pageArea
                if (ratio > maxRatio) maxRatio = ratio
            }
            i += 4
        }
        return maxRatio >= 0.16 || (totalImgArea / pageArea) >= 0.22
    }

    fun isArabicLetter(ch: Char): Boolean {
        val c = ch.code
        return c in 0x0600..0x06FF || c in 0x0750..0x077F || c in 0x08A0..0x08FF ||
            c in 0xFB50..0xFDFF || c in 0xFE70..0xFEFF
    }

    /** True when the text contains a substantial proportion of Arabic script (for auto RTL layout). */
    fun isPredominantlyArabic(text: String): Boolean {
        var arabic = 0
        var latin = 0
        for (ch in text) {
            when {
                isArabicLetter(ch) -> arabic++
                ch in 'A'..'Z' || ch in 'a'..'z' -> latin++
            }
        }
        if (arabic == 0) return false
        return arabic >= latin || (arabic >= 8 && arabic.toDouble() / (arabic + latin).coerceAtLeast(1) >= 0.35)
    }

    // --- 3. Arabic-Aware Token Estimator ---

    /**
     * Estimates LLM token count accurately across Arabic and English text:
     * - Arabic characters average ~2.0 chars per token.
     * - English/Latin/code characters average ~3.5 chars per token.
     */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var arabicChars = 0
        var otherChars = 0
        for (ch in text) {
            if (isArabicLetter(ch)) arabicChars++ else otherChars++
        }
        val tokens = (arabicChars / 2.0) + (otherChars / 3.5)
        return kotlin.math.ceil(tokens).toInt().coerceAtLeast(1)
    }

    // --- 4. TextFlow -> Markdown Serializer ---

    /**
     * Serializes a [TextFlow] (used by `Document.flow` and `TextItem.flow`) into clean Markdown,
     * preserving headings, lists, code blocks, callouts/quotes, GFM tables, highlights, and LaTeX.
     */
    fun flowToMarkdown(flow: TextFlow): String {
        if (flow.isEmpty) return ""
        val paras = flow.paragraphs
        val cellIndex = CellIndex(paras)
        val sb = StringBuilder()
        var i = 0
        var inCodeBlock = false
        var orderedCounter = 0

        while (i < paras.size) {
            val tableBlock = cellIndex.blockAt(i)
            if (tableBlock != null) {
                if (inCodeBlock) {
                    sb.append("```\n\n")
                    inCodeBlock = false
                }
                orderedCounter = 0
                val grid = tableBlock.grid(paras)
                for (r in 0 until tableBlock.rows) {
                    sb.append('|')
                    for (c in 0 until tableBlock.cols) {
                        val cellText = grid[r][c]
                            .joinToString(" ") { runsToMarkdown(it).trim() }
                            .replace("|", "\\|")
                            .replace("\n", " ")
                            .trim()
                        sb.append(' ').append(cellText).append(" |")
                    }
                    sb.append('\n')
                    if (r == 0) {
                        sb.append('|')
                        repeat(tableBlock.cols) { sb.append(" --- |") }
                        sb.append('\n')
                    }
                }
                sb.append('\n')
                i = tableBlock.last + 1
                continue
            }

            val p = paras[i]
            if (p.codeLang != null) {
                if (!inCodeBlock) {
                    sb.append("```").append(p.codeLang.orEmpty()).append('\n')
                    inCodeBlock = true
                }
                sb.append(p.plainText()).append('\n')
                i++
                continue
            } else if (inCodeBlock) {
                sb.append("```\n\n")
                inCodeBlock = false
            }

            if (p.rule) {
                orderedCounter = 0
                sb.append("\n---\n\n")
                i++
                continue
            }

            val line = runsToMarkdown(p).trim()
            if (line.isEmpty()) {
                orderedCounter = 0
                if (sb.isNotEmpty() && !sb.endsWith("\n\n")) sb.append('\n')
                i++
                continue
            }

            val quotePrefix = if (p.quote != null) {
                val prevSameQuote = i > 0 && paras[i - 1].quote === p.quote
                if (!prevSameQuote) {
                    val tag = when (p.quote?.kind) {
                        CalloutKind.NOTE -> "NOTE"
                        CalloutKind.TIP -> "TIP"
                        CalloutKind.IMPORTANT -> "IMPORTANT"
                        CalloutKind.WARNING -> "WARNING"
                        CalloutKind.CAUTION -> "CAUTION"
                        null -> null
                    }
                    if (tag != null) sb.append("> [!").append(tag).append("]\n")
                }
                "> "
            } else {
                ""
            }

            val indentStr = "  ".repeat(p.indent.coerceIn(0, 6))
            when {
                p.headingLevel in 1..6 -> {
                    orderedCounter = 0
                    sb.append(quotePrefix).append("#".repeat(p.headingLevel)).append(' ').append(line).append("\n\n")
                }
                p.list == ListKind.BULLET -> {
                    orderedCounter = 0
                    sb.append(quotePrefix).append(indentStr).append("- ").append(line).append('\n')
                }
                p.list == ListKind.ORDERED -> {
                    orderedCounter = p.listStart ?: (orderedCounter + 1)
                    sb.append(quotePrefix).append(indentStr).append(orderedCounter).append(". ").append(line).append('\n')
                }
                p.list == ListKind.CHECK -> {
                    orderedCounter = 0
                    val box = if (p.checked) "[x]" else "[ ]"
                    sb.append(quotePrefix).append(indentStr).append("- ").append(box).append(' ').append(line).append('\n')
                }
                else -> {
                    orderedCounter = 0
                    sb.append(quotePrefix).append(line).append("\n\n")
                }
            }
            i++
        }
        if (inCodeBlock) sb.append("```\n")
        return sb.toString().replace(Regex("\n{3,}"), "\n\n").trim()
    }

    private fun runsToMarkdown(p: Paragraph): String {
        if (p.runs.isEmpty()) return ""
        val sb = StringBuilder()
        for (run in p.runs) {
            val t = run.text
            if (t.isEmpty()) continue
            val s = run.style
            val formatted = when {
                s.math && s.mathDisplay -> "\n$$\n${t.trim()}\n$$\n"
                s.math -> "$${t.trim()}$"
                s.code -> "`$t`"
                else -> {
                    var out = t
                    if (s.highlight != null) out = "==$out=="
                    if (s.strike) out = "~~$out~~"
                    if (s.bold && s.italic) out = "***$out***"
                    else if (s.bold) out = "**$out**"
                    else if (s.italic) out = "*$out*"
                    if (!s.link.isNullOrBlank()) out = "[$out](${s.link})"
                    out
                }
            }
            sb.append(formatted)
        }
        return sb.toString()
    }

    // --- 5. DOCX word/document.xml -> Markdown Extractor ---

    /**
     * Extracts clean Markdown (headings, paragraphs, list items, and GFM tables) from a `.docx`'s
     * `word/document.xml` stream using Android's standard `XmlPullParser` (low RAM, streaming).
     */
    fun parseDocxDocumentXmlToMarkdown(xmlStream: InputStream): String {
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser().apply { setInput(xmlStream, "UTF-8") }

        val sb = StringBuilder()
        var inPara = false
        var paraStyle = ""
        var paraIsList = false
        val paraText = StringBuilder()

        var tableDepth = 0
        var inRow = false
        var inCell = false
        val currentTableRows = ArrayList<List<String>>()
        var currentRowCells = ArrayList<String>()
        val currentCellText = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            val tag = parser.name.orEmpty()
            when (event) {
                XmlPullParser.START_TAG -> when (tag) {
                    "tbl" -> {
                        tableDepth++
                        if (tableDepth == 1) currentTableRows.clear()
                    }
                    "tr" -> if (tableDepth == 1) {
                        inRow = true
                        currentRowCells = ArrayList()
                    }
                    "tc" -> if (tableDepth == 1 && inRow) {
                        inCell = true
                        currentCellText.setLength(0)
                    }
                    "p" -> {
                        inPara = true
                        paraStyle = ""
                        paraIsList = false
                        paraText.setLength(0)
                    }
                    "pStyle" -> if (inPara) {
                        paraStyle = parser.getAttributeValue(null, "val")
                            ?: (0 until parser.attributeCount).firstNotNullOfOrNull { idx ->
                                if (parser.getAttributeName(idx) == "val") parser.getAttributeValue(idx) else null
                            }.orEmpty()
                    }
                    "numPr" -> if (inPara) {
                        paraIsList = true
                    }
                    "tab" -> if (inPara) paraText.append('\t')
                    "br" -> if (inPara) paraText.append('\n')
                }

                XmlPullParser.TEXT -> {
                    if (inPara) {
                        val txt = parser.text
                        if (!txt.isNullOrEmpty()) paraText.append(txt)
                    }
                }

                XmlPullParser.END_TAG -> when (tag) {
                    "p" -> {
                        val line = normalizeExtractedText(paraText.toString())
                        if (inCell && tableDepth == 1) {
                            if (line.isNotEmpty()) {
                                if (currentCellText.isNotEmpty()) currentCellText.append(' ')
                                currentCellText.append(line.replace("\n", " "))
                            }
                        } else if (line.isNotEmpty()) {
                            val headingLevel = parseHeadingLevel(paraStyle)
                            when {
                                headingLevel in 1..6 -> sb.append("#".repeat(headingLevel)).append(' ').append(line).append("\n\n")
                                paraIsList -> sb.append("- ").append(line).append('\n')
                                else -> sb.append(line).append("\n\n")
                            }
                        }
                        inPara = false
                    }
                    "tc" -> if (tableDepth == 1 && inCell) {
                        currentRowCells.add(currentCellText.toString().replace("|", "\\|").trim())
                        inCell = false
                    }
                    "tr" -> if (tableDepth == 1 && inRow) {
                        if (currentRowCells.isNotEmpty()) currentTableRows.add(currentRowCells)
                        inRow = false
                    }
                    "tbl" -> {
                        if (tableDepth == 1 && currentTableRows.isNotEmpty()) {
                            val cols = currentTableRows.maxOf { it.size }.coerceAtLeast(1)
                            for ((rIdx, row) in currentTableRows.withIndex()) {
                                sb.append('|')
                                for (c in 0 until cols) {
                                    sb.append(' ').append(row.getOrElse(c) { "" }).append(" |")
                                }
                                sb.append('\n')
                                if (rIdx == 0) {
                                    sb.append('|')
                                    repeat(cols) { sb.append(" --- |") }
                                    sb.append('\n')
                                }
                            }
                            sb.append('\n')
                            currentTableRows.clear()
                        }
                        if (tableDepth > 0) tableDepth--
                    }
                }
            }
            event = parser.next()
        }
        return sb.toString().replace(Regex("\n{3,}"), "\n\n").trim()
    }

    private fun parseHeadingLevel(style: String): Int {
        if (style.isBlank()) return 0
        val lower = style.lowercase(Locale.ROOT)
        if (lower == "title") return 1
        if (lower == "subtitle") return 2
        val m = Regex("heading\\s*([1-6])").find(lower)
        return m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }

    // --- 6. Multi-Page Vision Batch Output Parser ---

    /**
     * Parses Vision AI batched response delimited by `<<<PAGE N>>>` ... `<<<END_PAGE N>>>`.
     *
     * Safety invariant (Item 11):
     * - For a single-page request (`requestedPageNumbers1Based.size == 1`), strips optional markers
     *   and returns an entry ONLY if non-blank.
     * - For a multi-page batch (`size > 1`), ONLY pages whose explicit `<<<PAGE N>>>` marker
     *   appeared in the response (and matched `requestedPageNumbers1Based` with non-blank text)
     *   are returned. If markers are omitted completely, returns `emptyMap()` instead of stuffing
     *   all pages into the first page — allowing the caller to retry missing pages individually.
     */
    fun parseVisionBatchResponse(rawResponse: String, requestedPageNumbers1Based: List<Int>): Map<Int, String> {
        val trimmed = rawResponse.trim()
        if (requestedPageNumbers1Based.isEmpty() || trimmed.isEmpty()) return emptyMap()
        val headerRegex = Regex("<<<PAGE\\s+(\\d+)>>>", RegexOption.IGNORE_CASE)
        val endRegex = Regex("<<<END_PAGE\\s+(\\d+)>>>", RegexOption.IGNORE_CASE)

        fun extractBody(slice: String): String {
            val endMatch = endRegex.find(slice)
            val body = if (endMatch != null) {
                slice.substring(0, endMatch.range.first)
            } else {
                slice
            }
            return body
                .replace(endRegex, "")
                .trim()
        }

        if (requestedPageNumbers1Based.size == 1) {
            val singlePage = requestedPageNumbers1Based[0]
            val matches = headerRegex.findAll(trimmed).toList()
            val stripped = if (matches.isNotEmpty()) {
                val chosen = matches.firstOrNull { it.groupValues[1].toIntOrNull() == singlePage } ?: matches[0]
                val idx = matches.indexOf(chosen)
                val start = chosen.range.last + 1
                val end = if (idx + 1 < matches.size) matches[idx + 1].range.first else trimmed.length
                extractBody(trimmed.substring(start, end))
            } else {
                extractBody(trimmed)
            }
            return if (stripped.isNotEmpty()) mapOf(singlePage to stripped) else emptyMap()
        }

        val requestedSet = requestedPageNumbers1Based.toSet()
        val out = LinkedHashMap<Int, String>()
        val matches = headerRegex.findAll(trimmed).toList()
        if (matches.isEmpty()) {
            return emptyMap()
        }

        for (i in matches.indices) {
            val pageNum = matches[i].groupValues[1].toIntOrNull() ?: continue
            if (pageNum !in requestedSet) continue
            val start = matches[i].range.last + 1
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else trimmed.length
            val chunk = extractBody(trimmed.substring(start, end))
            if (chunk.isNotEmpty()) {
                val prev = out[pageNum]
                out[pageNum] = if (prev.isNullOrEmpty()) chunk else "$prev\n\n$chunk"
            }
        }
        return out
    }
}
