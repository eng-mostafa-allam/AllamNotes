package com.xnotes.platform

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight, zero-dependency `.docx` to real `.pdf` converter designed for low-RAM devices.
 *
 * Uses Android's native `PdfDocument` + `StaticLayout` so Arabic RTL shaping, bidirectional
 * Arabic/English text, bold/italic/underline runs, headings, lists, tables, page breaks, and
 * embedded images render crisply into a real PDF file with minimal memory footprint.
 *
 * Never modifies the source `.docx` file.
 */
object DocxToPdfConverter {

    private const val PAGE_W = 595 // A4 width in PostScript points (72 DPI)
    private const val PAGE_H = 842 // A4 height in PostScript points
    private const val MARGIN_X = 48f
    private const val MARGIN_TOP = 50f
    private const val MARGIN_BOTTOM = 50f
    private const val CONTENT_W = PAGE_W - MARGIN_X * 2f
    private const val DEFAULT_TEXT_PT = 11.5f
    private const val MAX_IMAGE_DIM = 1200
    private const val MAX_SINGLE_IMAGE_BYTES = 6 * 1024 * 1024
    private const val MAX_TOTAL_MEDIA_BYTES = 24 * 1024 * 1024

    private sealed class Block {
        data class Paragraph(
            val text: SpannableStringBuilder,
            val align: Layout.Alignment,
            val rtl: Boolean,
            val spaceBefore: Float,
            val spaceAfter: Float,
            val leftIndent: Float,
            val isHeading: Boolean,
            val pageBreakBefore: Boolean,
        ) : Block()

        data class ImageBlock(
            val mediaPath: String,
            val align: Layout.Alignment,
        ) : Block()

        data class TableBlock(
            val rows: List<List<Paragraph>>,
        ) : Block()

        object PageBreak : Block()
    }

    /**
     * Reads [docxInput] (streamed from a `.docx` file without altering the source) and writes a
     * real A4 PDF into [outPdfFile]. Returns true on success.
     */
    fun convert(
        docxInput: InputStream,
        outPdfFile: File,
        isCancelled: () -> Boolean = { false },
    ): Boolean {
        var documentXml: ByteArray? = null
        var relsXml: ByteArray? = null
        val mediaBytes = HashMap<String, ByteArray>()
        var totalMediaBytes = 0

        // Stream only the needed parts out of the .docx ZIP archive with strict RAM caps.
        ZipInputStream(docxInput).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (isCancelled()) return false
                val name = entry.name.replace('\\', '/').trimStart('/')
                val lower = name.lowercase()
                when {
                    lower == "word/document.xml" -> documentXml = zis.readBytes()
                    lower == "word/_rels/document.xml.rels" -> relsXml = zis.readBytes()
                    lower.startsWith("word/media/") && !entry.isDirectory -> {
                        val remaining = MAX_TOTAL_MEDIA_BYTES - totalMediaBytes
                        val limit = min(MAX_SINGLE_IMAGE_BYTES, remaining)
                        if (limit > 0) {
                            val bytes = readBounded(zis, limit)
                            if (bytes != null) {
                                mediaBytes[lower.removePrefix("word/")] = bytes
                                totalMediaBytes += bytes.size
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val docBytes = documentXml ?: return false
        val rels = relsXml?.let { parseRels(it) }.orEmpty()
        val blocks = parseDocument(docBytes, rels)

        val pdf = PdfDocument()
        try {
            renderBlocks(pdf, blocks, mediaBytes, isCancelled)
            if (isCancelled()) return false
            FileOutputStream(outPdfFile).use { pdf.writeTo(it) }
            return outPdfFile.length() > 0L
        } finally {
            pdf.close()
        }
    }

    private fun parseRels(xml: ByteArray): Map<String, String> {
        val map = HashMap<String, String>()
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(ByteArrayInputStream(xml), "UTF-8")
        var ev = parser.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && localName(parser.name) == "Relationship") {
                val id = parser.getAttributeValue(null, "Id")
                val rawTarget = parser.getAttributeValue(null, "Target")
                val target = rawTarget?.replace('\\', '/')?.trimStart('/')?.removePrefix("../")?.lowercase()?.removePrefix("word/")
                if (id != null && !target.isNullOrEmpty()) map[id] = target
            }
            ev = parser.next()
        }
        return map
    }

    private fun parseDocument(xml: ByteArray, rels: Map<String, String>): List<Block> {
        val blocks = ArrayList<Block>()
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(ByteArrayInputStream(xml), "UTF-8")
        var ev = parser.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                when (localName(parser.name)) {
                    "p" -> parseParagraphInto(parser, rels, blocks)
                    "tbl" -> parseTableInto(parser, rels, blocks)
                }
            }
            ev = parser.next()
        }
        if (blocks.isEmpty()) {
            blocks.add(
                Block.Paragraph(
                    text = SpannableStringBuilder(""),
                    align = Layout.Alignment.ALIGN_NORMAL,
                    rtl = false,
                    spaceBefore = 0f,
                    spaceAfter = 6f,
                    leftIndent = 0f,
                    isHeading = false,
                    pageBreakBefore = false,
                ),
            )
        }
        return blocks
    }

    private fun parseTableInto(
        parser: XmlPullParser,
        rels: Map<String, String>,
        out: MutableList<Block>,
    ) {
        val rows = ArrayList<List<Block.Paragraph>>()
        val cellImages = ArrayList<Block.ImageBlock>()
        var currentRow: ArrayList<Block.Paragraph>? = null
        var inCell = false
        var cellBlocks: ArrayList<Block>? = null
        val startDepth = parser.depth
        val rowDepth = startDepth + 1
        val cellDepth = startDepth + 2
        var ev = parser.next()
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.END_TAG && parser.depth == startDepth && localName(parser.name) == "tbl") break
            if (ev == XmlPullParser.START_TAG) {
                when (localName(parser.name)) {
                    "tr" -> if (parser.depth == rowDepth) {
                        currentRow = ArrayList()
                    }
                    "tc" -> if (parser.depth == cellDepth) {
                        inCell = true
                        cellBlocks = ArrayList()
                    }
                    "p" -> if (inCell) {
                        parseParagraphInto(parser, rels, cellBlocks!!)
                    }
                }
            } else if (ev == XmlPullParser.END_TAG) {
                when (localName(parser.name)) {
                    "tc" -> if (parser.depth == cellDepth) {
                        inCell = false
                        val allCellBlocks = cellBlocks.orEmpty()
                        val paras = allCellBlocks.filterIsInstance<Block.Paragraph>()
                        cellImages.addAll(allCellBlocks.filterIsInstance<Block.ImageBlock>())
                        val merged = SpannableStringBuilder()
                        var rtl = false
                        var align = Layout.Alignment.ALIGN_NORMAL
                        paras.forEachIndexed { i, p ->
                            if (i > 0) merged.append('\n')
                            merged.append(p.text)
                            if (p.rtl) rtl = true
                            if (i == 0) align = p.align
                        }
                        currentRow?.add(
                            Block.Paragraph(
                                text = merged,
                                align = align,
                                rtl = rtl,
                                spaceBefore = 0f,
                                spaceAfter = 0f,
                                leftIndent = 0f,
                                isHeading = false,
                                pageBreakBefore = false,
                            ),
                        )
                        cellBlocks = null
                    }
                    "tr" -> if (parser.depth == rowDepth) {
                        if (!currentRow.isNullOrEmpty()) rows.add(currentRow)
                        currentRow = null
                    }
                }
            }
            ev = parser.next()
        }
        if (rows.isNotEmpty()) out.add(Block.TableBlock(rows))
        out.addAll(cellImages)
    }

    private fun parseParagraphInto(
        parser: XmlPullParser,
        rels: Map<String, String>,
        out: MutableList<Block>,
    ) {
        val startDepth = parser.depth
        val ssb = SpannableStringBuilder()
        var jcVal: String? = null
        var rtl = false
        var headingLevel = 0
        var isListItem = false
        var listLevel = 0
        var spaceBefore = 0f
        var spaceAfter = 6f
        var pageBreakBefore = false
        val images = ArrayList<String>()

        var inRun = false
        var runBold = false
        var runItalic = false
        var runUnderline = false
        var runSizePt: Float? = null
        var runColor: Int? = null
        var hasExplicitBreak = false

        var ev = parser.next()
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.END_TAG && parser.depth == startDepth && localName(parser.name) == "p") break
            when (ev) {
                XmlPullParser.START_TAG -> {
                    when (localName(parser.name)) {
                        "pStyle" -> {
                            val styleVal = attr(parser, "val").orEmpty()
                            val low = styleVal.lowercase()
                            headingLevel = when {
                                low.startsWith("heading1") || low == "title" || low == "1" -> 1
                                low.startsWith("heading2") || low == "subtitle" || low == "2" -> 2
                                low.startsWith("heading3") || low == "3" -> 3
                                low.startsWith("heading") -> 4
                                else -> headingLevel
                            }
                        }
                        "jc" -> {
                            jcVal = attr(parser, "val")?.lowercase()
                        }
                        "bidi" -> {
                            val v = attr(parser, "val")?.lowercase()
                            rtl = v != "0" && v != "false"
                        }
                        "pageBreakBefore" -> {
                            val v = attr(parser, "val")?.lowercase()
                            pageBreakBefore = v != "0" && v != "false"
                        }
                        "numPr" -> isListItem = true
                        "ilvl" -> listLevel = attr(parser, "val")?.toIntOrNull()?.coerceIn(0, 6) ?: 0
                        "spacing" -> {
                            attr(parser, "before")?.toFloatOrNull()?.let { spaceBefore = (it / 20f).coerceIn(0f, 36f) }
                            attr(parser, "after")?.toFloatOrNull()?.let { spaceAfter = (it / 20f).coerceIn(0f, 28f) }
                        }
                        "r" -> {
                            inRun = true
                            runBold = false
                            runItalic = false
                            runUnderline = false
                            runSizePt = null
                            runColor = null
                        }
                        "b" -> if (inRun) {
                            val v = attr(parser, "val")?.lowercase()
                            runBold = v != "0" && v != "false"
                        }
                        "i" -> if (inRun) {
                            val v = attr(parser, "val")?.lowercase()
                            runItalic = v != "0" && v != "false"
                        }
                        "u" -> if (inRun) {
                            val v = attr(parser, "val")?.lowercase()
                            runUnderline = v != "none" && v != "0" && v != "false"
                        }
                        "sz" -> if (inRun) {
                            // OOXML half-points
                            attr(parser, "val")?.toFloatOrNull()?.let { runSizePt = (it / 2f).coerceIn(7f, 36f) }
                        }
                        "color" -> if (inRun) {
                            val hex = attr(parser, "val")
                            if (hex != null && hex.length == 6 && !hex.equals("auto", ignoreCase = true)) {
                                runCatching { Color.parseColor("#$hex") }.getOrNull()?.let { runColor = it }
                            }
                        }
                        "t" -> if (inRun) {
                            val text = parser.nextText()
                            if (text.isNotEmpty()) {
                                val start = ssb.length
                                ssb.append(text)
                                val end = ssb.length
                                val styleFlags = when {
                                    runBold && runItalic -> Typeface.BOLD_ITALIC
                                    runBold -> Typeface.BOLD
                                    runItalic -> Typeface.ITALIC
                                    else -> Typeface.NORMAL
                                }
                                if (styleFlags != Typeface.NORMAL) {
                                    ssb.setSpan(StyleSpan(styleFlags), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                }
                                if (runUnderline) {
                                    ssb.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                }
                                runSizePt?.let { pt ->
                                    ssb.setSpan(AbsoluteSizeSpan(pt.toInt(), false), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                }
                                runColor?.let { c ->
                                    ssb.setSpan(ForegroundColorSpan(c), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                }
                            }
                        }
                        "tab" -> if (inRun) ssb.append("    ")
                        "br" -> if (inRun) {
                            if (attr(parser, "type").equals("page", ignoreCase = true)) {
                                hasExplicitBreak = true
                            } else {
                                ssb.append('\n')
                            }
                        }
                        "blip" -> {
                            val relId = attr(parser, "embed")
                            val target = relId?.let { rels[it] }
                            if (target != null) images.add(target)
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (localName(parser.name) == "r") inRun = false
                }
            }
            ev = parser.next()
        }

        // Detect Arabic/RTL automatically if paragraph has Arabic script and no explicit bidi tag.
        if (!rtl && containsRtlChars(ssb)) rtl = true

        // Resolve OOXML justification AFTER rtl is finalized (in StaticLayout RTL, NORMAL=right, OPPOSITE=left).
        val align = when (jcVal) {
            "center" -> Layout.Alignment.ALIGN_CENTER
            "right" -> if (rtl) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_OPPOSITE
            "left" -> if (rtl) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL
            "end" -> Layout.Alignment.ALIGN_OPPOSITE
            "start" -> Layout.Alignment.ALIGN_NORMAL
            else -> Layout.Alignment.ALIGN_NORMAL
        }

        if (headingLevel > 0 && ssb.isNotEmpty()) {
            val hSize = when (headingLevel) {
                1 -> 18
                2 -> 15
                3 -> 13
                else -> 12
            }
            ssb.setSpan(StyleSpan(Typeface.BOLD), 0, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ssb.setSpan(AbsoluteSizeSpan(hSize, false), 0, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            spaceBefore = max(spaceBefore, if (headingLevel == 1) 12f else 8f)
            spaceAfter = max(spaceAfter, 6f)
        }

        if (isListItem && ssb.isNotEmpty()) {
            ssb.insert(0, "•  ")
        }

        if (ssb.isNotEmpty() || images.isEmpty()) {
            out.add(
                Block.Paragraph(
                    text = ssb,
                    align = align,
                    rtl = rtl,
                    spaceBefore = spaceBefore,
                    spaceAfter = spaceAfter,
                    leftIndent = if (isListItem) 14f + listLevel * 12f else 0f,
                    isHeading = headingLevel > 0,
                    pageBreakBefore = pageBreakBefore,
                ),
            )
        }
        for (img in images) out.add(Block.ImageBlock(img, align))
        if (hasExplicitBreak) out.add(Block.PageBreak)
    }

    private fun renderBlocks(
        pdf: PdfDocument,
        blocks: List<Block>,
        media: Map<String, ByteArray>,
        isCancelled: () -> Boolean,
    ) {
        val basePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(32, 35, 42)
            textSize = DEFAULT_TEXT_PT
            typeface = Typeface.DEFAULT
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(190, 196, 206)
            style = Paint.Style.STROKE
            strokeWidth = 0.7f
        }
        val headerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(242, 245, 249)
            style = Paint.Style.FILL
        }

        var pageNum = 0
        var page: PdfDocument.Page? = null
        var canvas: Canvas? = null
        var y = MARGIN_TOP

        fun startPage() {
            page?.let { pdf.finishPage(it) }
            pageNum++
            val info = PdfDocument.PageInfo.Builder(PAGE_W, PAGE_H, pageNum).create()
            page = pdf.startPage(info)
            canvas = page!!.canvas
            canvas!!.drawColor(Color.WHITE)
            y = MARGIN_TOP
        }

        fun ensureSpace(needed: Float) {
            if (canvas == null) {
                startPage()
            } else if (y + needed > PAGE_H - MARGIN_BOTTOM && y > MARGIN_TOP + 2f) {
                startPage()
            }
        }

        startPage()

        for (block in blocks) {
            if (isCancelled()) break
            when (block) {
                is Block.PageBreak -> startPage()

                is Block.Paragraph -> {
                    if (block.pageBreakBefore && y > MARGIN_TOP + 2f) startPage()
                    y += block.spaceBefore
                    val availW = max(80, (CONTENT_W - block.leftIndent).toInt())
                    if (block.text.isEmpty()) {
                        y += 8f
                        continue
                    }
                    val layout = buildStaticLayout(block.text, basePaint, availW, block.align, block.rtl)
                    // Draw line-by-line so long paragraphs flow cleanly across page breaks.
                    val x = if (block.rtl) MARGIN_X else MARGIN_X + block.leftIndent
                    var lineIdx = 0
                    while (lineIdx < layout.lineCount) {
                        val lineTop = layout.getLineTop(lineIdx).toFloat()
                        val lineBottom = layout.getLineBottom(lineIdx).toFloat()
                        val lineH = lineBottom - lineTop
                        ensureSpace(lineH)
                        // Fit as many consecutive lines as fit on this page in one clipped pass.
                        val startLine = lineIdx
                        var endLine = lineIdx
                        var chunkH = lineH
                        while (endLine + 1 < layout.lineCount) {
                            val nextH = (layout.getLineBottom(endLine + 1) - layout.getLineTop(endLine + 1)).toFloat()
                            if (y + chunkH + nextH > PAGE_H - MARGIN_BOTTOM) break
                            endLine++
                            chunkH += nextH
                        }
                        val clipTop = layout.getLineTop(startLine).toFloat()
                        val clipBottom = layout.getLineBottom(endLine).toFloat()
                        val c = canvas!!
                        c.save()
                        c.translate(x, y - clipTop)
                        c.clipRect(0f, clipTop, availW.toFloat(), clipBottom)
                        layout.draw(c)
                        c.restore()
                        y += (clipBottom - clipTop)
                        lineIdx = endLine + 1
                    }
                    y += block.spaceAfter
                }

                is Block.ImageBlock -> {
                    val bytes = media[block.mediaPath] ?: continue
                    val bmp = decodeSampledBitmap(bytes, MAX_IMAGE_DIM) ?: continue
                    try {
                        val maxW = CONTENT_W
                        val maxH = (PAGE_H - MARGIN_TOP - MARGIN_BOTTOM) * 0.72f
                        val scale = min(1f, min(maxW / bmp.width.toFloat(), maxH / bmp.height.toFloat()))
                        val drawW = bmp.width * scale
                        val drawH = bmp.height * scale
                        ensureSpace(drawH + 8f)
                        val x = when (block.align) {
                            Layout.Alignment.ALIGN_CENTER -> MARGIN_X + (CONTENT_W - drawW) / 2f
                            Layout.Alignment.ALIGN_OPPOSITE -> MARGIN_X + CONTENT_W - drawW
                            else -> MARGIN_X
                        }
                        canvas!!.drawBitmap(bmp, null, RectF(x, y, x + drawW, y + drawH), null)
                        y += drawH + 8f
                    } finally {
                        bmp.recycle()
                    }
                }

                is Block.TableBlock -> {
                    val cols = block.rows.maxOfOrNull { it.size } ?: continue
                    if (cols <= 0) continue
                    val cellPad = 5f
                    val colW = CONTENT_W / cols.toFloat()
                    val textW = max(24, (colW - cellPad * 2f).toInt())
                    block.rows.forEachIndexed { rIdx, row ->
                        val layouts = row.map { cell ->
                            buildStaticLayout(cell.text, basePaint, textW, cell.align, cell.rtl)
                        }
                        val rawRowH = max(18f, (layouts.maxOfOrNull { it.height } ?: 0).toFloat() + cellPad * 2f)
                        ensureSpace(rawRowH)
                        val maxAvailH = max(24f, PAGE_H - MARGIN_BOTTOM - y)
                        val rowH = min(rawRowH, maxAvailH)
                        val c = canvas!!
                        for (ci in 0 until cols) {
                            val left = MARGIN_X + ci * colW
                            val rect = RectF(left, y, left + colW, y + rowH)
                            if (rIdx == 0) c.drawRect(rect, headerBgPaint)
                            c.drawRect(rect, borderPaint)
                            layouts.getOrNull(ci)?.let { l ->
                                c.save()
                                c.translate(left + cellPad, y + cellPad)
                                c.clipRect(0f, 0f, textW.toFloat(), rowH - cellPad * 2f)
                                l.draw(c)
                                c.restore()
                            }
                        }
                        y += rowH
                    }
                    y += 8f
                }
            }
        }

        page?.let { pdf.finishPage(it) }
    }

    private fun buildStaticLayout(
        text: CharSequence,
        paint: TextPaint,
        width: Int,
        align: Layout.Alignment,
        rtl: Boolean,
    ): StaticLayout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
        .setAlignment(align)
        .setTextDirection(if (rtl) TextDirectionHeuristics.RTL else TextDirectionHeuristics.FIRSTSTRONG_LTR)
        .setLineSpacing(2.5f, 1.15f)
        .setIncludePad(false)
        .build()

    private fun decodeSampledBitmap(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun containsRtlChars(cs: CharSequence): Boolean {
        for (i in 0 until cs.length) {
            val dir = Character.getDirectionality(cs[i])
            if (dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT || dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) {
                return true
            }
        }
        return false
    }

    private fun localName(raw: String?): String = raw?.substringAfterLast(':') ?: ""

    private fun attr(parser: XmlPullParser, local: String): String? {
        for (i in 0 until parser.attributeCount) {
            if (localName(parser.getAttributeName(i)) == local) return parser.getAttributeValue(i)
        }
        return null
    }
}
