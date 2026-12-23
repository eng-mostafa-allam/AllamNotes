package com.xnotes.platform

import com.xnotes.canvas.ResizeMath
import com.xnotes.core.FakeTextMeasurer
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.history.History
import com.xnotes.core.history.MoveItems
import com.xnotes.core.history.SetStickyCollapsed
import com.xnotes.core.infinite.CanvasPdfLayout
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.infinite.OnCanvas
import com.xnotes.core.infinite.OverlayTessellator
import com.xnotes.core.infinite.StrokeTessellator
import com.xnotes.core.model.ImageItem
import com.xnotes.core.model.PageSize
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.ShapeItem
import com.xnotes.core.model.StickyNoteItem
import com.xnotes.core.model.Stroke
import com.xnotes.core.model.TextItem
import com.xnotes.core.shapes.ShapeKind
import com.xnotes.core.stroke.Sample
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolDefaults
import com.xnotes.platform.MindMapCanvasBuilder.VisualStyle
import com.xnotes.platform.MindMapTreeParser.MindMapNode
import com.xnotes.platform.MindMapTreeParser.StickerTag
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave2BFinalReviewTest {

    private val measurer = FakeTextMeasurer()

    @Test
    fun diamondDecisionCardKeepsAllTextCornersStrictlyInsideSlantedEdges() {
        val tree = MindMapNode(
            id = "root",
            title = "Diagnostic Flowchart",
            children = listOf(
                MindMapNode(
                    id = "d1",
                    title = "Is blood pressure persistently above target threshold?",
                    bullets = listOf(
                        "Confirm cuff size and seated rest for 5 minutes",
                        "Repeat measurement in both arms before escalating",
                    ),
                    children = listOf(
                        MindMapNode("y", "Initiate therapy", listOf("Monitor electrolytes")),
                        MindMapNode("n", "Lifestyle follow-up", listOf("Recheck in 3 months")),
                    ),
                ),
            ),
        )

        val built = MindMapCanvasBuilder.buildVisualDiagram(tree, measurer, VisualStyle.FLOWCHART)
        val diamonds = built.shapes.filter { it.shape == ShapeKind.DIAMOND }
        assertTrue("Expected at least one DIAMOND decision shape", diamonds.isNotEmpty())

        val texts = built.page.items.filterIsInstance<TextItem>()
        for (diamond in diamonds) {
            val db = diamond.bounds()
            val cx = db.centerX
            val cy = db.centerY
            val halfW = db.w / 2.0
            val halfH = db.h / 2.0
            val cardText = texts.firstOrNull { db.contains(it.bounds().center) }
            assertNotNull("Expected a TextItem centered inside DIAMOND $db", cardText)
            val tb = cardText!!.bounds()
            val corners = listOf(
                Pt(tb.left, tb.top),
                Pt(tb.right, tb.top),
                Pt(tb.right, tb.bottom),
                Pt(tb.left, tb.bottom),
            )
            for (c in corners) {
                val diamondNorm = abs(c.x - cx) / halfW + abs(c.y - cy) / halfH
                assertTrue(
                    "Text corner $c protrudes outside diamond $db (norm=$diamondNorm)",
                    diamondNorm <= 1.0,
                )
            }
        }
    }

    @Test
    fun comparisonBoardSupportsFourColumnsUniformRowHeightsAndCriterionBullets() {
        val tree = MindMapNode(
            id = "root",
            title = "مقارنة خوارزميات الجدولة",
            children = listOf(
                MindMapNode(
                    id = "c1",
                    title = "FCFS",
                    children = listOf(
                        MindMapNode("k1", "Complexity", listOf("O(1) queue")),
                        MindMapNode("k2", "Starvation", listOf("No starvation")),
                    ),
                ),
                MindMapNode(
                    id = "c2",
                    title = "SJF",
                    children = listOf(
                        MindMapNode("k1", "Complexity", listOf("O(n log n) heap")),
                        MindMapNode("k2", "Starvation", listOf("Long jobs may starve")),
                    ),
                ),
                MindMapNode(
                    id = "c3",
                    title = "Round Robin",
                    children = listOf(
                        MindMapNode("k1", "Complexity", listOf("O(1) time quantum")),
                        MindMapNode("k2", "Starvation", listOf("Fair CPU sharing")),
                    ),
                ),
                MindMapNode(
                    id = "c4",
                    title = "Priority",
                    children = listOf(
                        MindMapNode("k1", "Complexity", listOf("Priority queue")),
                        MindMapNode("k2", "Starvation", listOf("Solved via aging")),
                    ),
                ),
            ),
        )

        val built = MindMapCanvasBuilder.buildVisualDiagram(tree, measurer, VisualStyle.COMPARISON_BOARD)
        assertEquals(4, built.waypoints.size)

        for (i in built.nodeBounds.indices) {
            for (j in i + 1 until built.nodeBounds.size) {
                assertFalse(
                    "Comparison cards must never overlap: ${built.nodeBounds[i]} vs ${built.nodeBounds[j]}",
                    MindMapCanvasBuilder.rectsOverlap(built.nodeBounds[i], built.nodeBounds[j]),
                )
            }
        }

        // Group row cards by top Y coordinate and verify every row shares one uniform height
        val rowsByTop = built.shapes
            .filter { it.shape == ShapeKind.ROUNDED_RECT }
            .groupBy { kotlin.math.round(it.bounds().top * 10.0) / 10.0 }
            .filter { it.value.size >= 4 }
        assertTrue("Expected header + criterion rows with >= 4 aligned cards", rowsByTop.size >= 3)
        for ((top, rowCards) in rowsByTop) {
            val expectedH = rowCards.first().bounds().h
            for (card in rowCards) {
                assertEquals("Row at y=$top must have uniform card height", expectedH, card.bounds().h, 1e-6)
            }
        }

        val allTexts = built.page.items.filterIsInstance<TextItem>().joinToString("\n") { it.flow.plainText() }
        assertTrue(allTexts.contains("O(1) queue"))
        assertTrue(allTexts.contains("Long jobs may starve"))
        assertTrue(allTexts.contains("Fair CPU sharing"))
        assertTrue(allTexts.contains("Solved via aging"))
    }

    @Test
    fun stickersAttachAcrossMindMapFlowchartTimelineAndComparisonBoard() {
        val stickerDir = Files.createTempDirectory("wave2b_stickers").toFile()
        try {
            val tree = MindMapNode(
                id = "root",
                title = "Core Topic",
                stickers = listOf(StickerTag.STAR),
                children = listOf(
                    MindMapNode(
                        id = "a",
                        title = "Option A",
                        bullets = listOf("Point A1"),
                        stickers = listOf(StickerTag.IDEA),
                    ),
                    MindMapNode(
                        id = "b",
                        title = "Option B",
                        bullets = listOf("Point B1"),
                        stickers = listOf(StickerTag.CHECK),
                    ),
                ),
            )

            val mindMapPage = MindMapCanvasBuilder.buildStudyPage(
                root = tree,
                measurer = measurer,
                visualStyle = VisualStyle.MIND_MAP,
                imageDir = stickerDir,
            )
            assertTrue(
                "Expected sticker ImageItems in MIND_MAP",
                mindMapPage.items.filterIsInstance<ImageItem>().isNotEmpty(),
            )

            for (style in listOf(VisualStyle.FLOWCHART, VisualStyle.TIMELINE, VisualStyle.COMPARISON_BOARD)) {
                val built = MindMapCanvasBuilder.buildVisualDiagram(
                    root = tree,
                    measurer = measurer,
                    requested = style,
                    imageDir = stickerDir,
                )
                assertTrue(
                    "Expected sticker ImageItems in $style",
                    built.page.items.filterIsInstance<ImageItem>().isNotEmpty(),
                )
            }
        } finally {
            stickerDir.deleteRecursively()
        }
    }

    @Test
    fun resolveVisualStyleRecognizesArabicAndEnglishRootAndChildrenKeywords() {
        val flowAr = MindMapNode("r", "ملخص الدرس", children = listOf(MindMapNode("c1", "خطوات التنفيذ"), MindMapNode("c2", "النتيجة")))
        val flowEn = MindMapNode("r", "Sorting Algorithm Overview", children = listOf(MindMapNode("c1", "Partition")))
        val timeAr = MindMapNode("r", "جدول زمني للثورة الصناعية", children = listOf(MindMapNode("c1", "1760")))
        val timeChildAr = MindMapNode("r", "تطور الحاسوب", children = listOf(MindMapNode("c1", "تسلسل زمني للأجيال")))
        val cmpAr = MindMapNode("r", "الفرق بين Mitosis و Meiosis", children = listOf(MindMapNode("c1", "Mitosis"), MindMapNode("c2", "Meiosis")))
        val cmpEn = MindMapNode("r", "TCP vs UDP", children = listOf(MindMapNode("c1", "TCP"), MindMapNode("c2", "UDP")))

        assertEquals(VisualStyle.FLOWCHART, MindMapCanvasBuilder.resolveVisualStyle(flowAr, VisualStyle.AUTO))
        assertEquals(VisualStyle.FLOWCHART, MindMapCanvasBuilder.resolveVisualStyle(flowEn, VisualStyle.AUTO))
        assertEquals(VisualStyle.TIMELINE, MindMapCanvasBuilder.resolveVisualStyle(timeAr, VisualStyle.AUTO))
        assertEquals(VisualStyle.TIMELINE, MindMapCanvasBuilder.resolveVisualStyle(timeChildAr, VisualStyle.AUTO))
        assertEquals(VisualStyle.COMPARISON_BOARD, MindMapCanvasBuilder.resolveVisualStyle(cmpAr, VisualStyle.AUTO))
        assertEquals(VisualStyle.COMPARISON_BOARD, MindMapCanvasBuilder.resolveVisualStyle(cmpEn, VisualStyle.AUTO))
    }

    @Test
    fun stickyNoteDragGripAndCollapsedPinMoveAndExpandUndoably() {
        val sticky = StickyNoteItem(
            rect = Rect(100.0, 200.0, 260.0, 200.0),
            text = "Important formula",
            collapsed = false,
            strokes = listOf(
                Stroke(
                    Tool.PEN,
                    ToolDefaults.configFor(Tool.PEN),
                    mutableListOf(Sample(130.0, 260.0, 0.7), Sample(180.0, 290.0, 0.8)),
                ),
            ),
        )

        val grip = sticky.dragGripRect()
        val editBtn = sticky.editButtonRect()
        val collapseBtn = sticky.collapseButtonRect()
        assertTrue(grip.w > 40.0)
        assertTrue("Drag grip must stop clear of edit button", grip.right <= editBtn.left - 5.9)
        assertTrue(sticky.hitDragGrip(grip.center))
        assertFalse(sticky.hitDragGrip(editBtn.center))
        assertFalse(sticky.hitDragGrip(collapseBtn.center))
        assertFalse(sticky.hitDragGrip(sticky.bodyRect().center))

        val doc = InfiniteDocument()
        doc.add(sticky)
        val history = History()

        // Dragging open sticky via grip moves both card and attached strokes undoably without bumping texture revision
        val revBeforeMove = sticky.revision
        val moveOpen = OnCanvas(doc, MoveItems(listOf(sticky), 45.0, -30.0), listOf(sticky))
        moveOpen.redo()
        history.push(moveOpen)
        assertEquals(145.0, sticky.rect.left, 1e-6)
        assertEquals(170.0, sticky.rect.top, 1e-6)
        assertEquals(175.0, sticky.strokes.single().xAt(0), 1e-6)
        assertEquals(230.0, sticky.strokes.single().yAt(0), 1e-6)
        assertEquals(revBeforeMove, sticky.revision)

        history.undo()
        assertEquals(100.0, sticky.rect.left, 1e-6)
        assertEquals(130.0, sticky.strokes.single().xAt(0), 1e-6)
        history.redo()
        assertEquals(145.0, sticky.rect.left, 1e-6)

        // Collapse to pin: hitDragGrip becomes false, hitPin becomes true; dragging pin keeps collapsed=true
        val collapseCmd = OnCanvas(doc, SetStickyCollapsed(sticky, false, true), listOf(sticky))
        collapseCmd.redo()
        history.push(collapseCmd)
        assertTrue(sticky.collapsed)
        assertFalse(sticky.hitDragGrip(grip.center))
        assertTrue(sticky.hitPin(sticky.pinRect().center))

        val movePin = OnCanvas(doc, MoveItems(listOf(sticky), 80.0, 60.0), listOf(sticky))
        movePin.redo()
        history.push(movePin)
        assertTrue("Dragging collapsed pin must NOT expand it", sticky.collapsed)
        assertEquals(225.0, sticky.rect.left, 1e-6)
        assertEquals(230.0, sticky.rect.top, 1e-6)

        // Quick tap on pin expands undoably
        val expandCmd = OnCanvas(doc, SetStickyCollapsed(sticky, true, false), listOf(sticky))
        expandCmd.redo()
        history.push(expandCmd)
        assertFalse(sticky.collapsed)
        history.undo()
        assertTrue(sticky.collapsed)
    }

    @Test
    fun inlineSvgRendererParsesAllSupportedShapesCapsResolutionAndIgnoresMalformedInput() {
        val validSvg = """
            <svg viewBox="0 0 2400 1600" xmlns="http://www.w3.org/2000/svg">
              <rect x="40" y="40" width="2320" height="1520" rx="24" fill="#F8FAFC" stroke="#334155" stroke-width="6"/>
              <circle cx="320" cy="320" r="120" fill="#3B82F6" opacity="0.85"/>
              <ellipse cx="900" cy="320" rx="180" ry="100" fill="#10B981" stroke="#047857" stroke-width="4"/>
              <line x1="440" y1="320" x2="720" y2="320" stroke="#1E293B" stroke-width="8"/>
              <polyline points="200,700 450,620 700,740" fill="none" stroke="#6366F1" stroke-width="6"/>
              <polygon points="1400,220 1560,420 1240,420" fill="#F59E0B" stroke="#B45309" stroke-width="4"/>
              <path d="M 200 1050 L 500 1050 H 760 V 1250 C 760 1380 540 1380 540 1250 Q 380 1120 200 1250 Z m 50 50 l 80 0 h 40 v 40 c 10 20 30 20 40 0 q 20 -20 40 0 z" fill="#EC4899" opacity="0.7"/>
              <text x="1200" y="1460" font-size="48" text-anchor="middle" fill="#0F172A">Cell Cycle Diagram</text>
            </svg>
        """.trimIndent()

        val parsed = InlineSvgRenderer.parseSvg(validSvg)
        assertNotNull("Valid SVG must parse cleanly", parsed)
        assertEquals(8, parsed!!.operationCount)
        val (rw, rh) = parsed.computeRasterSize()
        assertTrue("Raster width must be <= 1024, got $rw", rw <= InlineSvgRenderer.MAX_OUTPUT_DIM_PX)
        assertTrue("Raster height must be <= 1024, got $rh", rh <= InlineSvgRenderer.MAX_OUTPUT_DIM_PX)
        assertEquals(1024, rw)

        val tempDir = Files.createTempDirectory("wave2b_svg").toFile()
        try {
            val imageItem = InlineSvgRenderer.renderToImageItem(validSvg, targetDir = tempDir, maxDisplayWidth = 420.0)
            assertNotNull(imageItem)
            assertTrue(imageItem!!.image.file.isFile && imageItem.image.file.length() > 0L)
            assertTrue(imageItem.rect.w <= 420.0 + 1e-6)

            // Malformed / corrupted / empty inputs must return null safely without throwing
            val malformedInputs = listOf(
                "",
                "   ",
                "<div>not an svg</div>",
                "<svg viewBox=\"0 0 100 100\"><rect x=\"10\" y=\"10\" width=\"50\"", // unclosed XML
                "<svg viewBox=\"0 0 -50 0\"></svg>", // empty / invalid viewBox with zero ops
                "```svg\n<<<broken xml>>>\n```",
            )
            for (bad in malformedInputs) {
                assertNull("Expected null for malformed SVG: $bad", InlineSvgRenderer.parseSvg(bad))
                assertNull("Expected null PNG for malformed SVG: $bad", InlineSvgRenderer.renderToPngBytes(bad))
                assertNull("Expected null ImageItem for malformed SVG: $bad", InlineSvgRenderer.renderToImageItem(bad, tempDir))
            }
        } finally {
            tempDir.deleteRecursively()
        }

        val mixedMd = """
            # Photosynthesis
            Intro paragraph.
            [figure:page=3,top=0.15,bottom=0.65]
            ```svg
            <svg viewBox="0 0 100 60"><rect x="5" y="5" width="90" height="50" fill="#22c55e"/></svg>
            ```
            Final notes.
        """.trimIndent()
        val segments = InlineSvgRenderer.splitMarkdownVisualSegments(mixedMd)
        assertEquals(4, segments.size)
        assertTrue(segments[0] is InlineSvgRenderer.MarkdownVisualSegment.Markdown)
        assertTrue(segments[1] is InlineSvgRenderer.MarkdownVisualSegment.PdfFigure)
        assertTrue(segments[2] is InlineSvgRenderer.MarkdownVisualSegment.Svg)
        assertTrue(segments[3] is InlineSvgRenderer.MarkdownVisualSegment.Markdown)
    }

    @Test
    fun pdfFigureCropperParsesTagsRejectsInvalidSpansAndCapsDimensions() {
        val tag = PdfFigureCropper.parseTag("[figure:page=4,top=0.1,bottom=0.6]")
        assertNotNull(tag)
        assertEquals(4, tag!!.page1Based)
        assertEquals(0.1, tag.top, 1e-6)
        assertEquals(0.6, tag.bottom, 1e-6)
        assertEquals(0.0, tag.left, 1e-6)
        assertEquals(1.0, tag.right, 1e-6)

        val extracted = PdfFigureCropper.extractFigureTags("See diagram below [figure:page=2,left=0.15,top=0.2,right=0.85,bottom=0.75] for details.")
        assertEquals(1, extracted.tags.size)
        assertEquals("See diagram below for details.", extracted.cleanedText)
        assertEquals(0.15, extracted.tags[0].left, 1e-6)
        assertEquals(0.85, extracted.tags[0].right, 1e-6)

        // Invalid tags
        assertNull(PdfFigureCropper.parseTag("[figure:page=0,top=0.1,bottom=0.6]"))
        assertNull(PdfFigureCropper.parseTag("[figure:page=2,top=0.7,bottom=0.3]"))
        assertNull(PdfFigureCropper.parseTag("[figure:page=2,top=0.5,bottom=0.51]"))
        assertNull(PdfFigureCropper.parseTag("[figure:top=0.1,bottom=0.6]"))

        val dims = PdfFigureCropper.computeCropRasterDimensions(2400, 3200, tag)
        assertNotNull(dims)
        assertTrue(dims!!.first <= PdfFigureCropper.MAX_FIGURE_DIM_PX)
        assertTrue(dims.second <= PdfFigureCropper.MAX_FIGURE_DIM_PX)
    }

    @Test
    fun infiniteCanvasPdfExportDetectsEmptyStateAndCoversAllItemsWithMargins() {
        val emptyDoc = InfiniteDocument(dpi = PageSize.DEFAULT_DPI)
        assertFalse(CanvasPdfExporter.hasExportableContent(emptyDoc))
        assertTrue(CanvasPdfExporter.exportableItems(emptyDoc).isEmpty())

        // Non-finite degenerate item must not count as exportable
        emptyDoc.add(ShapeItem(ShapeKind.RECTANGLE, Pt(Double.NaN, 0.0), Pt(10.0, 10.0), Rgba(0, 0, 0), 2.0))
        assertFalse(CanvasPdfExporter.hasExportableContent(emptyDoc))

        val doc = InfiniteDocument(dpi = PageSize.DEFAULT_DPI)
        val stroke = Stroke(Tool.PEN, ToolDefaults.configFor(Tool.PEN), mutableListOf(Sample(-300.0, -150.0, 0.8), Sample(-120.0, -40.0, 0.8)))
        val shape = ShapeItem(ShapeKind.ROUNDED_RECT, Pt(100.0, 80.0), Pt(420.0, 260.0), Rgba(30, 64, 175), 4.0)
        val sticky = StickyNoteItem(rect = Rect(520.0, 120.0, 260.0, 220.0), text = "Canvas sticky note")
        doc.add(stroke)
        doc.add(shape)
        doc.add(sticky)

        assertTrue(CanvasPdfExporter.hasExportableContent(doc))
        val exportItems = CanvasPdfExporter.exportableItems(doc)
        assertEquals(3, exportItems.size)

        val bounds = doc.contentBounds()
        assertNotNull(bounds)
        val layout = CanvasPdfLayout.of(bounds, doc.dpi)
        for (item in exportItems) {
            val pb = item.paintBounds()
            assertTrue(pb.left >= layout.cover.left)
            assertTrue(pb.top >= layout.cover.top)
            assertTrue(pb.right <= layout.cover.right)
            assertTrue(pb.bottom <= layout.cover.bottom)
        }
    }

    @Test
    fun infiniteCanvasScreenshotOverlayBuildsOutlineAndEightResizeHandles() {
        val rect = Rect(120.0, 160.0, 340.0, 220.0)
        val accent = Rgba(37, 99, 235, 255)
        val sweeping = OverlayTessellator.screenshot(rect, showHandles = false, zoom = 1.0, accent = accent, tolerance = StrokeTessellator.DEFAULT_TOLERANCE)
        val frozen = OverlayTessellator.screenshot(rect, showHandles = true, zoom = 1.0, accent = accent, tolerance = StrokeTessellator.DEFAULT_TOLERANCE)

        assertEquals(1, sweeping.size)
        assertEquals(2, frozen.size)

        val cover = OverlayTessellator.screenshotBounds(rect, zoom = 1.0)
        for (h in ResizeMath.boxHandles(rect)) {
            assertTrue("Screenshot overlay bounds must enclose handle ${h.id}", cover.contains(h.content))
        }
    }
}
