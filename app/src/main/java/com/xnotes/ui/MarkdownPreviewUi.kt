package com.xnotes.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xnotes.core.model.Rgba
import com.xnotes.core.pal.MathBox
import com.xnotes.core.pal.MathSize
import com.xnotes.core.text.MarkdownMathNormalizer
import com.xnotes.core.text.MarkdownMathNormalizer.InlineToken
import com.xnotes.platform.AndroidText
import com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec
import com.xnotes.platform.InlineSvgRenderer
import com.xnotes.platform.MathRendering
import com.xnotes.platform.PdfFigureCropper
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

// --- Pure JVM-Testable Formatted Markdown Preview Parser (Shared by Item 23 & Item 27) ---

internal sealed class MdPreviewBlock {
    data class Heading(val level: Int, val text: String) : MdPreviewBlock()
    data class BulletItem(val indent: Int, val marker: String, val text: String) : MdPreviewBlock()
    data class Callout(val tag: String?, val lines: List<String>) : MdPreviewBlock()
    data class CodeBlock(val language: String, val code: String) : MdPreviewBlock()
    data class MathBlock(val latex: String) : MdPreviewBlock()
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MdPreviewBlock()
    data class PdfFigure(val tag: PdfFigureCropper.FigureTag) : MdPreviewBlock()
    object Rule : MdPreviewBlock()
    data class Paragraph(val text: String) : MdPreviewBlock()
}

private val MD_HEADING_RE = Regex("^\\s*(#{1,6})\\s+(.+?)\\s*#*$")
private val MD_BULLET_RE = Regex("^([ \\t]*)(?:[-*•+]|(\\d+[.)]))\\s+(.+)$")
private val MD_TABLE_SEP_RE = Regex("^\\|?(?:\\s*:?-{3,}:?\\s*\\|)+\\s*:?-{3,}:?\\s*\\|?$")
private val MD_CALLOUT_TAG_RE = Regex("^\\[!([A-Za-z]+)\\]\\s*$")

internal fun parseMarkdownPreviewBlocks(markdown: String): List<MdPreviewBlock> {
    if (markdown.isBlank()) return emptyList()
    val normalized = MarkdownMathNormalizer.normalizeAiMarkdownMath(markdown)
    val lines = normalized.lines()
    val out = ArrayList<MdPreviewBlock>()
    var i = 0

    fun splitTableRow(raw: String): List<String> {
        var s = raw.trim()
        if (s.startsWith("|")) s = s.drop(1)
        if (s.endsWith("|")) s = s.dropLast(1)
        return s.split(Regex("(?<!\\\\)\\|")).map { it.replace("\\|", "|").trim() }
    }

    fun findMathBlockEnd(startIdx: Int): Int {
        val t = lines[startIdx].trim()
        if (!t.startsWith("$$")) return -1
        // Single-line display math: $$expr$$ with no intermediate $$ (so "$$a$$ and $$b$$" stays inline).
        if (t.endsWith("$$") && t.length > 4 && t.indexOf("$$", 2) == t.length - 2) {
            return startIdx
        }
        // Another $$ on the same line (e.g. "$$a$$ and $$b$$" or "$$$$") is not a multi-line block opener.
        if (t.indexOf("$$", 2) >= 0) return -1
        // Multi-line opener ("$$" or "$$formula"): require an actual closing "$$" before code fence / EOF.
        var j = startIdx + 1
        while (j < lines.size) {
            val nextTrim = lines[j].trim()
            if (nextTrim.startsWith("```") || nextTrim.startsWith("~~~")) return -1
            if (nextTrim.endsWith("$$") && nextTrim.indexOf("$$") == nextTrim.length - 2) {
                return j
            }
            j++
        }
        return -1
    }

    while (i < lines.size) {
        val raw = lines[i]
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            i++
            continue
        }

        // Code fence ``` or ~~~
        if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
            val fenceChar = trimmed[0]
            var fenceLen = 0
            while (fenceLen < trimmed.length && trimmed[fenceLen] == fenceChar) fenceLen++
            val lang = trimmed.substring(fenceLen).trim()
            val codeBuf = StringBuilder()
            i++
            while (i < lines.size) {
                val closeTrim = lines[i].trim()
                if (closeTrim.length >= fenceLen && closeTrim.all { it == fenceChar }) break
                if (codeBuf.isNotEmpty()) codeBuf.append('\n')
                codeBuf.append(lines[i])
                i++
            }
            if (i < lines.size) i++
            out.add(MdPreviewBlock.CodeBlock(lang, codeBuf.toString()))
            continue
        }

        // Display math block $$ ... $$ (single-line without inner $$, or multi-line with matching close)
        val mathEnd = findMathBlockEnd(i)
        if (mathEnd >= i) {
            if (mathEnd == i) {
                val expr = trimmed.removePrefix("$$").removeSuffix("$$").trim()
                if (expr.isNotEmpty()) out.add(MdPreviewBlock.MathBlock(expr))
                i++
            } else {
                val mathBuf = StringBuilder()
                val firstBody = trimmed.removePrefix("$$").trim()
                if (firstBody.isNotEmpty()) mathBuf.append(firstBody)
                for (k in (i + 1) until mathEnd) {
                    val mid = lines[k].trim()
                    if (mid.isNotEmpty()) {
                        if (mathBuf.isNotEmpty()) mathBuf.append('\n')
                        mathBuf.append(mid)
                    }
                }
                val lastBody = lines[mathEnd].trim().removeSuffix("$$").trim()
                if (lastBody.isNotEmpty()) {
                    if (mathBuf.isNotEmpty()) mathBuf.append('\n')
                    mathBuf.append(lastBody)
                }
                val expr = mathBuf.toString().trim()
                if (expr.isNotEmpty()) out.add(MdPreviewBlock.MathBlock(expr))
                i = mathEnd + 1
            }
            continue
        }

        // Horizontal rule
        if (trimmed == "---" || trimmed == "***" || trimmed == "___") {
            out.add(MdPreviewBlock.Rule)
            i++
            continue
        }

        // Heading
        val hm = MD_HEADING_RE.matchEntire(raw)
        if (hm != null) {
            out.add(MdPreviewBlock.Heading(hm.groupValues[1].length.coerceIn(1, 6), hm.groupValues[2].trim()))
            i++
            continue
        }

        // GFM Table (header row + separator row)
        if (trimmed.contains('|') && i + 1 < lines.size && MD_TABLE_SEP_RE.matches(lines[i + 1].trim())) {
            val headers = splitTableRow(trimmed)
            i += 2
            val rows = ArrayList<List<String>>()
            while (i < lines.size) {
                val r = lines[i].trim()
                if (r.isEmpty() || !r.contains('|')) break
                rows.add(splitTableRow(r))
                i++
            }
            out.add(MdPreviewBlock.Table(headers, rows))
            continue
        }

        // Blockquote / GitHub Callout
        if (trimmed.startsWith(">")) {
            var tag: String? = null
            val qLines = ArrayList<String>()
            while (i < lines.size && lines[i].trim().startsWith(">")) {
                val body = lines[i].trim().removePrefix(">").trim()
                val tagMatch = if (qLines.isEmpty() && tag == null) MD_CALLOUT_TAG_RE.matchEntire(body) else null
                if (tagMatch != null) {
                    tag = tagMatch.groupValues[1].uppercase()
                } else if (body.isNotEmpty()) {
                    qLines.add(body)
                }
                i++
            }
            if (tag != null || qLines.isNotEmpty()) {
                out.add(MdPreviewBlock.Callout(tag, qLines))
            }
            continue
        }

        // Bullet or numbered list item
        val bm = MD_BULLET_RE.matchEntire(raw)
        if (bm != null) {
            val ws = bm.groupValues[1]
            val indent = (ws.count { it == '\t' } * 2 + ws.count { it == ' ' } / 2).coerceIn(0, 4)
            val orderedMarker = bm.groupValues[2]
            val marker = if (orderedMarker.isNotEmpty()) orderedMarker else "•"
            val figExt = PdfFigureCropper.extractFigureTags(bm.groupValues[3].trim())
            if (figExt.cleanedText.isNotEmpty()) {
                out.add(MdPreviewBlock.BulletItem(indent, marker, figExt.cleanedText))
            }
            for (tag in figExt.tags) out.add(MdPreviewBlock.PdfFigure(tag))
            i++
            continue
        }

        if (trimmed.contains("[figure:", ignoreCase = true)) {
            val figExt = PdfFigureCropper.extractFigureTags(trimmed)
            if (figExt.tags.isNotEmpty()) {
                if (figExt.cleanedText.isNotEmpty()) {
                    out.add(MdPreviewBlock.Paragraph(figExt.cleanedText))
                }
                for (tag in figExt.tags) out.add(MdPreviewBlock.PdfFigure(tag))
                i++
                continue
            }
        }

        // Regular paragraph (coalesce consecutive plain lines)
        val paraBuf = StringBuilder(trimmed)
        i++
        while (i < lines.size) {
            val next = lines[i].trim()
            if (next.isEmpty() ||
                next.startsWith("#") ||
                next.startsWith(">") ||
                next.startsWith("```") ||
                next.startsWith("~~~") ||
                next.contains("[figure:", ignoreCase = true) ||
                findMathBlockEnd(i) >= 0 ||
                next == "---" ||
                MD_BULLET_RE.matches(lines[i]) ||
                (next.contains('|') && i + 1 < lines.size && MD_TABLE_SEP_RE.matches(lines[i + 1].trim()))
            ) break
            paraBuf.append(' ').append(next)
            i++
        }
        out.add(MdPreviewBlock.Paragraph(paraBuf.toString()))
    }
    return out
}

/** Returns 0-based indices of blocks matching [query] (case-insensitive) for reader search jump. */
internal fun findMatchingMarkdownBlockIndices(blocks: List<MdPreviewBlock>, query: String): List<Int> {
    val q = query.trim()
    if (q.isEmpty()) return emptyList()
    val out = ArrayList<Int>()
    blocks.forEachIndexed { idx, block ->
        val matched = when (block) {
            is MdPreviewBlock.Heading -> block.text.contains(q, ignoreCase = true)
            is MdPreviewBlock.BulletItem -> block.text.contains(q, ignoreCase = true)
            is MdPreviewBlock.Callout -> (block.tag?.contains(q, ignoreCase = true) == true) ||
                block.lines.any { it.contains(q, ignoreCase = true) }
            is MdPreviewBlock.CodeBlock -> block.code.contains(q, ignoreCase = true)
            is MdPreviewBlock.MathBlock -> block.latex.contains(q, ignoreCase = true)
            is MdPreviewBlock.Table -> block.headers.any { it.contains(q, ignoreCase = true) } ||
                block.rows.any { row -> row.any { it.contains(q, ignoreCase = true) } }
            is MdPreviewBlock.PdfFigure -> block.tag.toTagString().contains(q, ignoreCase = true)
            is MdPreviewBlock.Paragraph -> block.text.contains(q, ignoreCase = true)
            MdPreviewBlock.Rule -> false
        }
        if (matched) out.add(idx)
    }
    return out
}

/** Returns true when the first strong directional character in [text] is RTL (Arabic/Hebrew). */
internal fun isRtlDominant(text: String): Boolean {
    for (ch in text) {
        when (Character.getDirectionality(ch)) {
            Character.DIRECTIONALITY_RIGHT_TO_LEFT,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_EMBEDDING,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_OVERRIDE -> return true
            Character.DIRECTIONALITY_LEFT_TO_RIGHT,
            Character.DIRECTIONALITY_LEFT_TO_RIGHT_EMBEDDING,
            Character.DIRECTIONALITY_LEFT_TO_RIGHT_OVERRIDE -> return false
        }
    }
    return false
}

// --- Unified Reusable Compose Markdown + Real LaTeX Renderer (Items 23 & 27) ---

/**
 * Memory-safe (`LazyColumn`) Markdown + real LaTeX viewer powered by the app's native [MathRendering]
 * engine. Supports Display (`$$...$$`) and Inline (`$...$`) formulas, Light & Dark Mode tinting,
 * Arabic RTL / BiDi text, GFM tables, GitHub callouts, code blocks, graceful fallback on malformed
 * LaTeX, adjustable font scale, and search match highlighting.
 *
 * Shared between AI Study Summary Preview (Item 23) and the direct `.md` file reader (Item 27).
 */
@Composable
internal fun MarkdownMathDocumentView(
    markdown: String,
    modifier: Modifier = Modifier,
    fontScale: Float = 1f,
    searchQuery: String = "",
    contentPadding: PaddingValues = PaddingValues(12.dp),
    listState: LazyListState = rememberLazyListState(),
    preParsedBlocks: List<MdPreviewBlock>? = null,
    scrollable: Boolean = true,
    pdfSources: List<SourceSpec> = emptyList(),
) {
    val palette = LocalPalette.current
    val blocks = preParsedBlocks ?: remember(markdown) { parseMarkdownPreviewBlocks(markdown) }
    val scale = fontScale.coerceIn(0.75f, 1.8f)

    // Subscribe to MathRendering worker completions so queued formulas recompose cleanly when ready.
    var mathTick by remember { mutableIntStateOf(0) }
    val mathInk = remember { MathRendering.Ink() }
    DisposableEffect(Unit) {
        val listener = MathRendering.Listener { _, _ -> mathTick++ }
        MathRendering.addListener(listener)
        onDispose { MathRendering.removeListener(listener) }
    }

    val accentColor = palette.accent.toComposeColor()
    val textColor = palette.text.toComposeColor()
    val dimColor = palette.textDim.toComposeColor()
    val borderColor = palette.border.toComposeColor()
    val codeBg = palette.border.toComposeColor().copy(alpha = 0.25f)
    val highlightBg = Color(0x55F5C542)
    val searchHitBg = Color(0x88FF9800)
    val textRgba = palette.text
    val accentRgba = palette.accent
    val trimmedQuery = searchQuery.trim()

    BoxWithConstraints(modifier = modifier) {
        val maxContentWidthDp = (maxWidth - 28.dp).coerceAtLeast(180.dp)
        val blockSpacing = (8f * scale.coerceAtMost(1.25f)).dp

        val renderBlock: @Composable (MdPreviewBlock) -> Unit = { block ->
            when (block) {
                        is MdPreviewBlock.Heading -> {
                            val fontSizeSp = when (block.level) {
                                1 -> 18f * scale
                                2 -> 16f * scale
                                3 -> 14.5f * scale
                                else -> 13.5f * scale
                            }
                            val color = if (block.level <= 2) accentColor else textColor
                            val mathRgba = if (block.level <= 2) accentRgba else textRgba
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = if (block.level <= 2) 6.dp else 3.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                SelectionContainer {
                                    MathAwareInlineText(
                                        text = block.text,
                                        fontSizeSp = fontSizeSp,
                                        lineHeightSp = fontSizeSp + 6f,
                                        color = color,
                                        mathColorRgba = mathRgba,
                                        accentColor = accentColor,
                                        codeBg = codeBg,
                                        highlightBg = highlightBg,
                                        searchHitBg = searchHitBg,
                                        searchQuery = trimmedQuery,
                                        fontWeight = FontWeight.Bold,
                                        maxInlineWidthDp = maxContentWidthDp,
                                        mathInk = mathInk,
                                        mathTick = mathTick,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                if (block.level <= 2) {
                                    HorizontalDivider(color = borderColor.copy(alpha = 0.6f))
                                }
                            }
                        }

                        is MdPreviewBlock.BulletItem -> {
                            val isRtl = isRtlDominant(block.text)
                            val bodySp = 13.5f * scale
                            CompositionLocalProvider(
                                LocalLayoutDirection provides if (isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = (block.indent * 14).dp),
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Text(
                                        text = block.marker,
                                        color = accentColor,
                                        fontSize = bodySp.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    SelectionContainer(modifier = Modifier.weight(1f)) {
                                        MathAwareInlineText(
                                            text = block.text,
                                            fontSizeSp = bodySp,
                                            lineHeightSp = bodySp + 7f,
                                            color = textColor,
                                            mathColorRgba = textRgba,
                                            accentColor = accentColor,
                                            codeBg = codeBg,
                                            highlightBg = highlightBg,
                                            searchHitBg = searchHitBg,
                                            searchQuery = trimmedQuery,
                                            fontWeight = FontWeight.Normal,
                                            maxInlineWidthDp = (maxContentWidthDp - (block.indent * 14 + 24).dp).coerceAtLeast(120.dp),
                                            mathInk = mathInk,
                                            mathTick = mathTick,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                        }

                        is MdPreviewBlock.Callout -> {
                            val barColor = when (block.tag) {
                                "WARNING", "CAUTION" -> palette.danger.toComposeColor()
                                else -> accentColor
                            }
                            val isRtl = block.lines.firstOrNull()?.let { isRtlDominant(it) } == true
                            val bodySp = 13f * scale
                            CompositionLocalProvider(
                                LocalLayoutDirection provides if (isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(IntrinsicSize.Min)
                                        .clip(MaterialTheme.shapes.extraSmall)
                                        .background(barColor.copy(alpha = 0.08f))
                                        .border(1.dp, barColor.copy(alpha = 0.30f), MaterialTheme.shapes.extraSmall),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .width(3.5.dp)
                                            .fillMaxHeight()
                                            .background(barColor),
                                    )
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(horizontal = 10.dp, vertical = 7.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        if (!block.tag.isNullOrBlank()) {
                                            Text(
                                                text = block.tag,
                                                color = barColor,
                                                fontSize = (11.5f * scale).sp,
                                                fontWeight = FontWeight.Bold,
                                            )
                                        }
                                        block.lines.forEach { ln ->
                                            SelectionContainer {
                                                MathAwareInlineText(
                                                    text = ln,
                                                    fontSizeSp = bodySp,
                                                    lineHeightSp = bodySp + 6.5f,
                                                    color = textColor,
                                                    mathColorRgba = textRgba,
                                                    accentColor = accentColor,
                                                    codeBg = codeBg,
                                                    highlightBg = highlightBg,
                                                    searchHitBg = searchHitBg,
                                                    searchQuery = trimmedQuery,
                                                    fontWeight = FontWeight.Normal,
                                                    maxInlineWidthDp = (maxContentWidthDp - 32.dp).coerceAtLeast(120.dp),
                                                    mathInk = mathInk,
                                                    mathTick = mathTick,
                                                    modifier = Modifier.fillMaxWidth(),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        is MdPreviewBlock.CodeBlock -> {
                            if (block.language.trim().equals("svg", ignoreCase = true)) {
                                InlineSvgPreviewCard(
                                    svgXml = block.code,
                                    maxWidthDp = maxContentWidthDp,
                                    textRgba = textRgba,
                                    borderColor = borderColor,
                                    surfaceColor = codeBg.copy(alpha = 0.22f),
                                )
                            } else {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.extraSmall)
                                        .background(codeBg)
                                        .border(1.dp, borderColor, MaterialTheme.shapes.extraSmall),
                                ) {
                                    if (block.language.isNotBlank()) {
                                        Text(
                                            text = block.language,
                                            color = dimColor,
                                            fontSize = (10.5f * scale).sp,
                                            fontFamily = FontFamily.Monospace,
                                            modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 5.dp),
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState())
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                    ) {
                                        SelectionContainer {
                                            Text(
                                                text = highlightSearchInPlain(block.code, trimmedQuery, searchHitBg),
                                                color = textColor,
                                                fontSize = (12f * scale).sp,
                                                fontFamily = FontFamily.Monospace,
                                                lineHeight = (17f * scale).sp,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        is MdPreviewBlock.PdfFigure -> {
                            PdfFigurePreviewCard(
                                tag = block.tag,
                                pdfSources = pdfSources,
                                borderColor = borderColor,
                                dimColor = dimColor,
                            )
                        }

                        is MdPreviewBlock.MathBlock -> {
                            DisplayMathCard(
                                latex = block.latex,
                                fontSizeSp = 15.5f * scale,
                                colorRgba = textRgba,
                                accentColor = accentColor,
                                mathInk = mathInk,
                                mathTick = mathTick,
                            )
                        }

                        is MdPreviewBlock.Table -> {
                            val colCount = maxOf(block.headers.size, block.rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)
                            val colWidth = (132f * scale.coerceAtMost(1.25f)).dp
                            val colGap = 8.dp
                            val hPad = 8.dp
                            val tableWidth = colWidth * colCount + colGap * (colCount - 1) + hPad * 2
                            val cellSp = 12f * scale
                            val firstText = block.headers.firstOrNull { it.isNotBlank() }
                                ?: block.rows.firstOrNull()?.firstOrNull { it.isNotBlank() }
                                ?: ""
                            val isRtlTable = isRtlDominant(firstText)

                            CompositionLocalProvider(
                                LocalLayoutDirection provides if (isRtlTable) LayoutDirection.Rtl else LayoutDirection.Ltr,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.extraSmall)
                                        .border(1.dp, borderColor, MaterialTheme.shapes.extraSmall)
                                        .horizontalScroll(rememberScrollState()),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .width(tableWidth)
                                            .background(accentColor.copy(alpha = 0.12f))
                                            .padding(horizontal = hPad, vertical = 7.dp),
                                        horizontalArrangement = Arrangement.spacedBy(colGap),
                                    ) {
                                        for (c in 0 until colCount) {
                                            MathAwareInlineText(
                                                text = block.headers.getOrElse(c) { "" },
                                                fontSizeSp = cellSp,
                                                lineHeightSp = cellSp + 5f,
                                                color = textColor,
                                                mathColorRgba = textRgba,
                                                accentColor = accentColor,
                                                codeBg = codeBg,
                                                highlightBg = highlightBg,
                                                searchHitBg = searchHitBg,
                                                searchQuery = trimmedQuery,
                                                fontWeight = FontWeight.Bold,
                                                maxInlineWidthDp = colWidth,
                                                mathInk = mathInk,
                                                mathTick = mathTick,
                                                modifier = Modifier.width(colWidth),
                                            )
                                        }
                                    }
                                    block.rows.forEachIndexed { rIdx, row ->
                                        HorizontalDivider(
                                            modifier = Modifier.width(tableWidth),
                                            color = borderColor.copy(alpha = 0.6f),
                                        )
                                        Row(
                                            modifier = Modifier
                                                .width(tableWidth)
                                                .background(if (rIdx % 2 == 1) codeBg.copy(alpha = 0.35f) else Color.Transparent)
                                                .padding(horizontal = hPad, vertical = 6.dp),
                                            horizontalArrangement = Arrangement.spacedBy(colGap),
                                        ) {
                                            for (c in 0 until colCount) {
                                                MathAwareInlineText(
                                                    text = row.getOrElse(c) { "" },
                                                    fontSizeSp = cellSp,
                                                    lineHeightSp = cellSp + 5f,
                                                    color = textColor,
                                                    mathColorRgba = textRgba,
                                                    accentColor = accentColor,
                                                    codeBg = codeBg,
                                                    highlightBg = highlightBg,
                                                    searchHitBg = searchHitBg,
                                                    searchQuery = trimmedQuery,
                                                    fontWeight = FontWeight.Normal,
                                                    maxInlineWidthDp = colWidth,
                                                    mathInk = mathInk,
                                                    mathTick = mathTick,
                                                    modifier = Modifier.width(colWidth),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        MdPreviewBlock.Rule -> HorizontalDivider(color = borderColor)

                        is MdPreviewBlock.Paragraph -> {
                            val bodySp = 13.5f * scale
                            SelectionContainer {
                                MathAwareInlineText(
                                    text = block.text,
                                    fontSizeSp = bodySp,
                                    lineHeightSp = bodySp + 7.5f,
                                    color = textColor,
                                    mathColorRgba = textRgba,
                                    accentColor = accentColor,
                                    codeBg = codeBg,
                                    highlightBg = highlightBg,
                                    searchHitBg = searchHitBg,
                                    searchQuery = trimmedQuery,
                                    fontWeight = FontWeight.Normal,
                                    maxInlineWidthDp = maxContentWidthDp,
                                    mathInk = mathInk,
                                    mathTick = mathTick,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
            }
        }

        if (scrollable) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth(),
                contentPadding = contentPadding,
                verticalArrangement = Arrangement.spacedBy(blockSpacing),
            ) {
                if (blocks.isEmpty()) {
                    item(key = "empty_fallback") {
                        Text(
                            text = markdown,
                            color = dimColor,
                            fontSize = (13f * scale).sp,
                            style = TextStyle(textDirection = TextDirection.Content),
                        )
                    }
                } else {
                    itemsIndexed(blocks, key = { idx, _ -> idx }) { _, block ->
                        renderBlock(block)
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(contentPadding),
                verticalArrangement = Arrangement.spacedBy(blockSpacing),
            ) {
                if (blocks.isEmpty()) {
                    Text(
                        text = markdown,
                        color = dimColor,
                        fontSize = (13f * scale).sp,
                        style = TextStyle(textDirection = TextDirection.Content),
                    )
                } else {
                    blocks.forEach { block ->
                        renderBlock(block)
                    }
                }
            }
        }
    }
}

@Composable
private fun InlineSvgPreviewCard(
    svgXml: String,
    maxWidthDp: Dp,
    textRgba: Rgba,
    borderColor: Color,
    surfaceColor: Color,
) {
    val doc = remember(svgXml) { InlineSvgRenderer.parseSvg(svgXml) } ?: return
    val aspect = (doc.viewWidth / doc.viewHeight.coerceAtLeast(1f)).coerceIn(0.25f, 5f)
    val cardWidth = maxWidthDp.coerceAtMost(480.dp)
    val cardHeight = (cardWidth / aspect).coerceIn(72.dp, 340.dp)
    val defaultTextArgb = (textRgba.a shl 24) or (textRgba.r shl 16) or (textRgba.g shl 8) or textRgba.b

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.extraSmall)
            .background(surfaceColor)
            .border(1.dp, borderColor, MaterialTheme.shapes.extraSmall)
            .padding(10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(width = cardWidth, height = cardHeight)) {
            drawIntoCanvas { canvas ->
                InlineSvgRenderer.drawDocument(
                    doc = doc,
                    canvas = canvas.nativeCanvas,
                    targetW = size.width,
                    targetH = size.height,
                    defaultTextColor = defaultTextArgb,
                )
            }
        }
    }
}

@Composable
private fun PdfFigurePreviewCard(
    tag: PdfFigureCropper.FigureTag,
    pdfSources: List<SourceSpec>,
    borderColor: Color,
    dimColor: Color,
) {
    val context = LocalContext.current
    val availablePdfs = remember(pdfSources) { PdfFigureCropper.pdfSourcesOf(pdfSources) }
    var previewBmp by remember(tag, availablePdfs) { mutableStateOf<Bitmap?>(null) }
    val disposed = remember(tag, availablePdfs) { AtomicBoolean(false) }

    LaunchedEffect(tag, availablePdfs) {
        if (availablePdfs.isEmpty()) return@LaunchedEffect
        val rendered = withContext(Dispatchers.IO) {
            PdfFigureCropper.renderPreviewBitmapRgb565(
                context = context,
                sources = availablePdfs,
                page1Based = tag.page1Based,
                sourceIndex = tag.sourceIndex,
                cropTag = tag,
                maxDimPx = 520,
            )
        }
        if (disposed.get()) {
            rendered?.let { if (!it.isRecycled) it.recycle() }
        } else {
            val old = previewBmp
            previewBmp = rendered
            if (old != null && old !== rendered && !old.isRecycled) old.recycle()
        }
    }

    DisposableEffect(tag, availablePdfs) {
        onDispose {
            disposed.set(true)
            val bmp = previewBmp
            previewBmp = null
            if (bmp != null && !bmp.isRecycled) bmp.recycle()
        }
    }

    val imageBitmap = remember(previewBmp) {
        previewBmp?.takeIf { !it.isRecycled }?.asImageBitmap()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.extraSmall)
            .background(Color.White.copy(alpha = 0.04f))
            .border(1.dp, borderColor, MaterialTheme.shapes.extraSmall)
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (imageBitmap != null) {
            Image(
                bitmap = imageBitmap,
                contentDescription = tag.toTagString(),
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(210.dp)
                    .clip(MaterialTheme.shapes.extraSmall)
                    .background(Color.White),
            )
        }
        Text(
            text = "PDF Figure · p. ${tag.page1Based}",
            color = dimColor,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

/**
 * Renders a Display LaTeX equation block (`$$...$$`) using [MathRendering], with horizontal scroll
 * for wide formulas, theme-aware ink tinting, and a clean readable fallback if LaTeX is malformed.
 */
@Composable
private fun DisplayMathCard(
    latex: String,
    fontSizeSp: Float,
    colorRgba: Rgba,
    accentColor: Color,
    mathInk: MathRendering.Ink,
    mathTick: Int,
) {
    val density = LocalDensity.current
    val sizePt = fontSizeSp.toDouble()
    val mathSize = remember(latex, sizePt, mathTick) {
        runCatching { MathRendering.size(latex, sizePt, display = true) }.getOrDefault(MathSize.Refused)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.extraSmall)
            .background(accentColor.copy(alpha = 0.06f))
            .border(1.dp, accentColor.copy(alpha = 0.25f), MaterialTheme.shapes.extraSmall)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        when (mathSize) {
            is MathBox -> {
                val screenFontPx = with(density) { fontSizeSp.sp.toPx() }
                val pxScale = (screenFontPx / (sizePt.toFloat() * AndroidText.POINTS_TO_PX)).coerceAtLeast(0.25f)
                val wPx = (mathSize.width * pxScale).toFloat().coerceAtLeast(1f)
                val hPx = (mathSize.height * pxScale).toFloat().coerceAtLeast(1f)
                val wDp = with(density) { wPx.toDp() }
                val hDp = with(density) { hPx.toDp() }
                Canvas(modifier = Modifier.size(width = wDp, height = hDp)) {
                    @Suppress("UNUSED_VARIABLE")
                    val invalidate = mathTick
                    drawIntoCanvas { c ->
                        val nc = c.nativeCanvas
                        nc.save()
                        nc.scale(pxScale, pxScale)
                        val drawn = runCatching {
                            MathRendering.draw(
                                canvas = nc,
                                ink = mathInk,
                                latex = latex,
                                x = 0.0,
                                baseline = mathSize.ascent,
                                sizePt = sizePt,
                                color = colorRgba,
                                display = true,
                                scale = pxScale,
                                pace = MathRendering.Pace.LIVE,
                            )
                        }.getOrDefault(false)
                        if (!drawn) {
                            MathRendering.drawStandIn(nc, mathInk, 0.0, 0.0, mathSize.width, mathSize.height, colorRgba, still = true)
                        }
                        nc.restore()
                    }
                }
            }

            MathSize.Pending -> {
                val estW = (latex.length.coerceIn(6, 40) * fontSizeSp * 0.55f).dp
                val estH = (fontSizeSp * 2.1f).dp
                Canvas(modifier = Modifier.size(width = estW, height = estH)) {
                    @Suppress("UNUSED_VARIABLE")
                    val invalidate = mathTick
                    drawIntoCanvas { c ->
                        MathRendering.drawStandIn(
                            c.nativeCanvas,
                            mathInk,
                            0.0,
                            0.0,
                            size.width.toDouble(),
                            size.height.toDouble(),
                            colorRgba,
                            still = true,
                        )
                    }
                }
            }

            MathSize.Refused -> {
                // Graceful fallback: never crash or vanish when LaTeX is malformed.
                SelectionContainer {
                    Text(
                        text = latex,
                        color = accentColor,
                        fontSize = (fontSizeSp * 0.88f).sp,
                        fontFamily = FontFamily.Monospace,
                        fontStyle = FontStyle.Italic,
                    )
                }
            }
        }
    }
}

/**
 * Renders inline Markdown (bold, italic, highlight, strike, code, links) interleaved with REAL
 * typeset inline LaTeX formulas (`InlineTextContent` + [MathRendering]), plus RTL BiDi support
 * and optional search-hit highlighting.
 */
@Composable
private fun MathAwareInlineText(
    text: String,
    fontSizeSp: Float,
    lineHeightSp: Float,
    color: Color,
    mathColorRgba: Rgba,
    accentColor: Color,
    codeBg: Color,
    highlightBg: Color,
    searchHitBg: Color,
    searchQuery: String,
    fontWeight: FontWeight,
    maxInlineWidthDp: Dp,
    mathInk: MathRendering.Ink,
    mathTick: Int,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val tokens = remember(text) { MarkdownMathNormalizer.tokenizeInlineMarkdown(text) }
    val maxInlineWidthPx = with(density) { maxInlineWidthDp.toPx() }.coerceAtLeast(80f)
    val screenFontPx = with(density) { fontSizeSp.sp.toPx() }
    val sizePt = fontSizeSp.toDouble()
    val basePxScale = (screenFontPx / (sizePt.toFloat() * AndroidText.POINTS_TO_PX)).coerceAtLeast(0.25f)

    val inlineContentMap = LinkedHashMap<String, InlineTextContent>()

    val annotated = buildAnnotatedString {
        var mathIndex = 0

        fun appendWithSearchHighlight(raw: String, baseSpan: SpanStyle?) {
            if (raw.isEmpty()) return
            if (searchQuery.isEmpty()) {
                if (baseSpan != null) withStyle(baseSpan) { append(raw) } else append(raw)
                return
            }
            var pos = 0
            while (pos < raw.length) {
                val hit = raw.indexOf(searchQuery, pos, ignoreCase = true)
                if (hit < 0) {
                    val tail = raw.substring(pos)
                    if (baseSpan != null) withStyle(baseSpan) { append(tail) } else append(tail)
                    break
                }
                if (hit > pos) {
                    val before = raw.substring(pos, hit)
                    if (baseSpan != null) withStyle(baseSpan) { append(before) } else append(before)
                }
                val hitSpan = (baseSpan ?: SpanStyle()).merge(SpanStyle(background = searchHitBg))
                withStyle(hitSpan) { append(raw.substring(hit, hit + searchQuery.length)) }
                pos = hit + searchQuery.length
            }
        }

        fun appendMathToken(latex: String, display: Boolean) {
            val mathSize = runCatching { MathRendering.size(latex, sizePt, display) }.getOrDefault(MathSize.Refused)
            if (mathSize == MathSize.Refused) {
                // Readable fallback for malformed inline LaTeX
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontStyle = FontStyle.Italic,
                        color = accentColor,
                        background = accentColor.copy(alpha = 0.08f),
                    ),
                ) {
                    append(" $latex ")
                }
                return
            }

            val id = "math_${mathIndex++}"
            val padPx = with(density) { 4.dp.toPx() }
            val (wPx, hPx, drawScale, boxOrNull) = when (mathSize) {
                is MathBox -> {
                    val fitScale = if (mathSize.width > 0.0) {
                        min(basePxScale, ((maxInlineWidthPx - padPx) / mathSize.width).toFloat())
                            .coerceAtLeast(0.2f)
                    } else {
                        basePxScale
                    }
                    val rw = (mathSize.width * fitScale + padPx).toFloat().coerceAtLeast(8f)
                    val rh = (mathSize.height * fitScale + padPx).toFloat().coerceAtLeast(screenFontPx)
                    InlineMathMetrics(rw, rh, fitScale, mathSize)
                }
                else -> {
                    val estW = (latex.length.coerceIn(2, 22) * screenFontPx * 0.52f).coerceAtMost(maxInlineWidthPx)
                    val estH = screenFontPx * (if (display) 1.8f else 1.25f)
                    InlineMathMetrics(estW, estH, basePxScale, null)
                }
            }

            val widthSp = with(density) { wPx.toSp() }
            val heightSp = with(density) { hPx.toSp() }
            inlineContentMap[id] = InlineTextContent(
                placeholder = Placeholder(
                    width = widthSp,
                    height = heightSp,
                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                ),
            ) {
                // Inline math itself always draws LTR even inside Arabic RTL prose.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Box(contentAlignment = Alignment.Center) {
                        val wDp = with(density) { wPx.toDp() }
                        val hDp = with(density) { hPx.toDp() }
                        Canvas(modifier = Modifier.size(width = wDp, height = hDp)) {
                            @Suppress("UNUSED_VARIABLE")
                            val invalidate = mathTick
                            drawIntoCanvas { c ->
                                val nc = c.nativeCanvas
                                if (boxOrNull != null) {
                                    val xOff = ((wPx - (boxOrNull.width * drawScale).toFloat()) * 0.5f).coerceAtLeast(0f)
                                    val yOff = ((hPx - (boxOrNull.height * drawScale).toFloat()) * 0.5f).coerceAtLeast(0f)
                                    nc.save()
                                    nc.translate(xOff, yOff)
                                    nc.scale(drawScale, drawScale)
                                    val drawn = runCatching {
                                        MathRendering.draw(
                                            canvas = nc,
                                            ink = mathInk,
                                            latex = latex,
                                            x = 0.0,
                                            baseline = boxOrNull.ascent,
                                            sizePt = sizePt,
                                            color = mathColorRgba,
                                            display = display,
                                            scale = drawScale,
                                            pace = MathRendering.Pace.LIVE,
                                        )
                                    }.getOrDefault(false)
                                    if (!drawn) {
                                        MathRendering.drawStandIn(nc, mathInk, 0.0, 0.0, boxOrNull.width, boxOrNull.height, mathColorRgba, still = true)
                                    }
                                    nc.restore()
                                } else {
                                    MathRendering.drawStandIn(nc, mathInk, 0.0, 0.0, size.width.toDouble(), size.height.toDouble(), mathColorRgba, still = true)
                                }
                            }
                        }
                    }
                }
            }
            appendInlineContent(id, alternateText = if (display) "\$\$$latex\$\$" else "\$$latex\$")
        }

        fun emitStyledTextOrNestedMath(raw: String, spanStyle: SpanStyle) {
            if (raw.contains('$')) {
                for (sub in MarkdownMathNormalizer.tokenizeInlineMarkdown(raw)) {
                    when (sub) {
                        is InlineToken.Math -> appendMathToken(sub.latex, sub.display)
                        is InlineToken.Code -> withStyle(spanStyle.merge(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg))) {
                            append(" ${sub.text} ")
                        }
                        is InlineToken.Plain -> appendWithSearchHighlight(sub.text, spanStyle)
                        is InlineToken.Bold -> appendWithSearchHighlight(sub.text, spanStyle.merge(SpanStyle(fontWeight = FontWeight.Bold)))
                        is InlineToken.Italic -> appendWithSearchHighlight(sub.text, spanStyle.merge(SpanStyle(fontStyle = FontStyle.Italic)))
                        is InlineToken.BoldItalic -> appendWithSearchHighlight(sub.text, spanStyle.merge(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)))
                        is InlineToken.Highlight -> appendWithSearchHighlight(sub.text, spanStyle.merge(SpanStyle(background = highlightBg)))
                        is InlineToken.Strike -> appendWithSearchHighlight(sub.text, spanStyle.merge(SpanStyle(textDecoration = TextDecoration.LineThrough)))
                        is InlineToken.Link -> appendWithSearchHighlight(sub.label, spanStyle.merge(SpanStyle(color = accentColor, textDecoration = TextDecoration.Underline)))
                    }
                }
            } else {
                appendWithSearchHighlight(raw, spanStyle)
            }
        }

        for (tok in tokens) {
            when (tok) {
                is InlineToken.Plain -> appendWithSearchHighlight(tok.text, null)
                is InlineToken.BoldItalic -> emitStyledTextOrNestedMath(tok.text, SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic))
                is InlineToken.Bold -> emitStyledTextOrNestedMath(tok.text, SpanStyle(fontWeight = FontWeight.Bold))
                is InlineToken.Italic -> emitStyledTextOrNestedMath(tok.text, SpanStyle(fontStyle = FontStyle.Italic))
                is InlineToken.Highlight -> emitStyledTextOrNestedMath(tok.text, SpanStyle(background = highlightBg, fontWeight = FontWeight.Medium))
                is InlineToken.Strike -> appendWithSearchHighlight(tok.text, SpanStyle(textDecoration = TextDecoration.LineThrough))
                is InlineToken.Code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg)) {
                    append(" ")
                    appendWithSearchHighlight(tok.text, null)
                    append(" ")
                }
                is InlineToken.Link -> appendWithSearchHighlight(
                    tok.label,
                    SpanStyle(color = accentColor, textDecoration = TextDecoration.Underline),
                )
                is InlineToken.Math -> appendMathToken(tok.latex, tok.display)
            }
        }
    }

    Text(
        text = annotated,
        inlineContent = inlineContentMap,
        color = color,
        fontSize = fontSizeSp.sp,
        fontWeight = fontWeight,
        lineHeight = lineHeightSp.sp,
        style = TextStyle(textDirection = TextDirection.Content),
        modifier = modifier,
    )
}

private data class InlineMathMetrics(
    val widthPx: Float,
    val heightPx: Float,
    val scale: Float,
    val box: MathBox?,
)

private fun highlightSearchInPlain(text: String, query: String, hitBg: Color): AnnotatedString {
    if (query.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        var pos = 0
        while (pos < text.length) {
            val hit = text.indexOf(query, pos, ignoreCase = true)
            if (hit < 0) {
                append(text.substring(pos))
                break
            }
            if (hit > pos) append(text.substring(pos, hit))
            withStyle(SpanStyle(background = hitBg)) {
                append(text.substring(hit, hit + query.length))
            }
            pos = hit + query.length
        }
    }
}
