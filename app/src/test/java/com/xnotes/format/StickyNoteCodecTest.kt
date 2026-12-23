package com.xnotes.format

import com.xnotes.core.FakeImageCodec
import com.xnotes.core.FakeTextMeasurer
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.history.EditStickyNote
import com.xnotes.core.history.SetStickyCollapsed
import com.xnotes.core.infinite.EraseSession
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.model.Document
import com.xnotes.core.model.EraseRule
import com.xnotes.core.model.Page
import com.xnotes.core.model.RectHandle
import com.xnotes.core.model.StickyKind
import com.xnotes.core.model.StickyNoteItem
import com.xnotes.core.model.StickyStyle
import com.xnotes.core.model.Stroke
import com.xnotes.core.model.deepCopy
import com.xnotes.core.stroke.Sample
import com.xnotes.core.text.MarkdownMathNormalizer
import com.xnotes.core.text.MarkdownParser
import com.xnotes.core.text.ParaAlign
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipInputStream

class StickyNoteCodecTest {

    private val measurer = FakeTextMeasurer()
    private val docCodec = DocumentCodec(FakeImageCodec(), measurer)
    private val canvasCodec = CanvasCodec(FakeImageCodec(), measurer)

    private fun sampleStroke(x0: Double, y0: Double, x1: Double, y1: Double): Stroke =
        Stroke(Tool.PEN, ToolConfig(baseWidth = 3.0)).apply {
            val steps = 10
            for (i in 0..steps) {
                val t = i.toDouble() / steps
                addSample(Sample(x0 + (x1 - x0) * t, y0 + (y1 - y0) * t, 0.5, i * 0.01))
            }
            finished = true
        }

    @Test
    fun documentCodecRoundTripsExpandedAndCollapsedStickyNotesWithStrokes() {
        val expanded = StickyNoteItem(
            rect = Rect(120.0, 180.0, 280.0, 220.0),
            color = StickyNoteItem.COLOR_MINT,
            text = "ملخص قانون أوم\nV = I * R",
            collapsed = false,
            strokes = listOf(sampleStroke(150.0, 240.0, 240.0, 260.0)),
        ).apply { group = 7 }

        val collapsed = StickyNoteItem(
            rect = Rect(450.0, 90.0, 260.0, 200.0),
            color = StickyNoteItem.COLOR_PINK,
            text = "Remember for exam!",
            collapsed = true,
            strokes = listOf(sampleStroke(470.0, 140.0, 520.0, 150.0)),
        ).apply { locked = true }

        val page = Page(840.0, 1188.0, mutableListOf(expanded, collapsed))
        val doc = Document(mutableListOf(page))

        val bytes = ByteArrayOutputStream().also { docCodec.write(doc, it) }.toByteArray()
        val imgDir = Files.createTempDirectory("xnotes-sticky-doc").toFile()
        try {
            val loaded = docCodec.read(ByteArrayInputStream(bytes), imgDir)
            assertEquals(1, loaded.pages.size)
            val items = loaded.pages[0].items.filterIsInstance<StickyNoteItem>()
            assertEquals(2, items.size)

            val loadedExp = items[0]
            assertEquals(Rect(120.0, 180.0, 280.0, 220.0), loadedExp.rect)
            assertEquals(StickyNoteItem.COLOR_MINT, loadedExp.color)
            assertEquals("ملخص قانون أوم\nV = I * R", loadedExp.text)
            assertFalse(loadedExp.collapsed)
            assertEquals(7, loadedExp.group)
            assertEquals(1, loadedExp.strokes.size)
            assertEquals(150.0, loadedExp.strokes[0].xAt(0), 0.1)

            val loadedCol = items[1]
            assertEquals(Rect(450.0, 90.0, 260.0, 200.0), loadedCol.rect)
            assertEquals(StickyNoteItem.COLOR_PINK, loadedCol.color)
            assertEquals("Remember for exam!", loadedCol.text)
            assertTrue(loadedCol.collapsed)
            assertTrue(loadedCol.locked)
            assertEquals(1, loadedCol.strokes.size)
            assertEquals(loadedCol.pinRect(), loadedCol.bounds())
        } finally {
            imgDir.deleteRecursively()
        }
    }

    @Test
    fun canvasCodecRoundTripsExpandedAndCollapsedStickyNotesWithStrokes() {
        val expanded = StickyNoteItem(
            rect = Rect(-300.0, 100.0, 300.0, 240.0),
            color = StickyNoteItem.COLOR_BLUE,
            text = "Canvas note",
            collapsed = false,
            strokes = listOf(sampleStroke(-250.0, 180.0, -100.0, 200.0)),
        )
        val collapsed = StickyNoteItem(
            rect = Rect(500.0, -200.0, 260.0, 210.0),
            color = StickyNoteItem.COLOR_LAVENDER,
            text = "Pinned hidden note",
            collapsed = true,
            strokes = listOf(sampleStroke(540.0, -120.0, 620.0, -100.0)),
        )

        val doc = InfiniteDocument()
        doc.addAll(listOf(expanded, collapsed))

        val bytes = ByteArrayOutputStream().also { canvasCodec.write(doc, it) }.toByteArray()
        val imgDir = Files.createTempDirectory("xnotes-sticky-canvas").toFile()
        try {
            val loaded = canvasCodec.read(ByteArrayInputStream(bytes), imgDir)
            val items = loaded.items.filterIsInstance<StickyNoteItem>()
            assertEquals(2, items.size)

            assertEquals(Rect(-300.0, 100.0, 300.0, 240.0), items[0].rect)
            assertEquals(StickyNoteItem.COLOR_BLUE, items[0].color)
            assertEquals("Canvas note", items[0].text)
            assertFalse(items[0].collapsed)
            assertEquals(1, items[0].strokes.size)

            assertEquals(Rect(500.0, -200.0, 260.0, 210.0), items[1].rect)
            assertEquals(StickyNoteItem.COLOR_LAVENDER, items[1].color)
            assertEquals("Pinned hidden note", items[1].text)
            assertTrue(items[1].collapsed)
            assertEquals(1, items[1].strokes.size)
        } finally {
            imgDir.deleteRecursively()
        }
    }

    @Test
    fun stickyNoteMovesAttachedStrokesAndProtectsCardFromEraser() {
        val stroke = sampleStroke(150.0, 250.0, 250.0, 250.0)
        val sticky = StickyNoteItem(
            rect = Rect(100.0, 150.0, 260.0, 220.0),
            color = StickyNoteItem.COLOR_YELLOW,
            text = "Hello",
            collapsed = false,
            strokes = listOf(stroke),
        )

        // Translate moves both card and attached stroke
        val snap = sticky.snapshotGeometry()
        sticky.translate(40.0, -25.0)
        assertEquals(140.0, sticky.rect.left, 1e-6)
        assertEquals(125.0, sticky.rect.top, 1e-6)
        assertEquals(190.0, sticky.strokes[0].xAt(0), 1e-6)
        assertEquals(225.0, sticky.strokes[0].yAt(0), 1e-6)

        // Restore snapshot reverts both card and attached stroke
        sticky.restoreGeometry(snap)
        assertEquals(100.0, sticky.rect.left, 1e-6)
        assertEquals(150.0, sticky.strokes[0].xAt(0), 1e-6)

        // Resize via RectHandle updates dimensions and keeps strokes anchored to top-left
        sticky.setGeometry(RectHandle(Rect(110.0, 160.0, 320.0, 280.0)))
        assertEquals(320.0, sticky.rect.w, 1e-6)
        assertEquals(280.0, sticky.rect.h, 1e-6)
        assertEquals(160.0, sticky.strokes[0].xAt(0), 1e-6)

        // Collapse shrinks bounds to compact pin/dot & hitPin succeeds
        assertTrue(sticky.hitCollapseButton(sticky.collapseButtonRect().center))
        sticky.collapsed = true
        assertEquals(sticky.pinRect(), sticky.bounds())
        assertTrue(sticky.hitPin(sticky.pinRect().center))
        assertFalse(sticky.resizable)

        // Deep copy is independent
        val clone = sticky.deepCopy(measurer) as StickyNoteItem
        assertNotSame(sticky, clone)
        assertNotSame(sticky.strokes[0], clone.strokes[0])
        assertEquals(sticky.text, clone.text)

        // Eraser spares the sticky card itself, while erasing ink inside an expanded sticky undoably
        sticky.collapsed = false
        assertFalse(EraseRule.erasable(sticky))
        val doc = InfiniteDocument()
        doc.add(sticky)
        val session = EraseSession(doc)
        val midX = (sticky.strokes[0].xAt(0) + sticky.strokes[0].xAt(1)) / 2.0
        val midY = (sticky.strokes[0].yAt(0) + sticky.strokes[0].yAt(1)) / 2.0
        session.erase(midX, midY, 15.0, area = false)
        assertEquals("Sticky note itself must stay in document", 1, doc.items.count { it is StickyNoteItem })
        assertTrue("Attached stroke inside expanded sticky note should be erased", sticky.strokes.isEmpty())
        val cmd = session.buildCommand()!!
        cmd.undo()
        assertEquals("Undo restores attached stroke inside sticky note", 1, sticky.strokes.size)
    }

    @Test
    fun documentAndCanvasCodecsRoundTripAllNineStylesAndBothKinds() {
        val allStyles = StickyStyle.entries
        assertEquals(9, allStyles.size)

        val notes = allStyles.mapIndexed { idx, style ->
            val kind = if (idx % 2 == 0) StickyKind.FOLDABLE else StickyKind.FIXED
            val palette = StickyNoteItem.paletteFor(style)
            assertEquals("Each style must have 6 curated pastel shades", 6, palette.size)
            StickyNoteItem(
                rect = Rect(40.0 + idx * 30.0, 60.0 + idx * 20.0, 260.0, 220.0),
                color = palette[idx % palette.size],
                text = "## Note $idx\n- Formula: \$\\frac{1}{s^${idx + 1}}\$",
                collapsed = kind == StickyKind.FOLDABLE && idx == 0,
                stickyKind = kind,
                stickyStyle = style,
            )
        }

        // DocumentCodec round-trip
        val page = Page(1200.0, 1600.0, notes.toMutableList())
        val docBytes = ByteArrayOutputStream().also { docCodec.write(Document(mutableListOf(page)), it) }.toByteArray()
        val imgDir = Files.createTempDirectory("xnotes-sticky-styles-doc").toFile()
        try {
            val loaded = docCodec.read(ByteArrayInputStream(docBytes), imgDir)
            val loadedItems = loaded.pages[0].items.filterIsInstance<StickyNoteItem>()
            assertEquals(allStyles.size, loadedItems.size)
            for (i in allStyles.indices) {
                assertEquals(notes[i].stickyKind, loadedItems[i].stickyKind)
                assertEquals(notes[i].stickyStyle, loadedItems[i].stickyStyle)
                assertEquals(notes[i].color, loadedItems[i].color)
                assertEquals(notes[i].text, loadedItems[i].text)
                assertEquals(notes[i].collapsed, loadedItems[i].collapsed)
            }
        } finally {
            imgDir.deleteRecursively()
        }

        // CanvasCodec round-trip
        val canvasDoc = InfiniteDocument().also { it.addAll(notes) }
        val canvasBytes = ByteArrayOutputStream().also { canvasCodec.write(canvasDoc, it) }.toByteArray()
        val canvasDir = Files.createTempDirectory("xnotes-sticky-styles-canvas").toFile()
        try {
            val loadedCanvas = canvasCodec.read(ByteArrayInputStream(canvasBytes), canvasDir)
            val loadedItems = loadedCanvas.items.filterIsInstance<StickyNoteItem>()
            assertEquals(allStyles.size, loadedItems.size)
            for (i in allStyles.indices) {
                assertEquals(notes[i].stickyKind, loadedItems[i].stickyKind)
                assertEquals(notes[i].stickyStyle, loadedItems[i].stickyStyle)
                assertEquals(notes[i].color, loadedItems[i].color)
                assertEquals(notes[i].text, loadedItems[i].text)
                assertEquals(notes[i].collapsed, loadedItems[i].collapsed)
            }
        } finally {
            canvasDir.deleteRecursively()
        }
    }

    private fun extractEntry(zipBytes: ByteArray, entryName: String): String {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name == entryName) return zis.readBytes().toString(Charsets.UTF_8)
            }
        }
        error("Entry $entryName not found in zip")
    }

    private fun zipSingleEntry(entryName: String, content: String): ByteArray {
        val out = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry(entryName))
            zos.write(content.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return out.toByteArray()
    }

    @Test
    fun codecsOmitDefaultKindAndStyleAndLoadLegacyOrUnknownFieldsGracefully() {
        val defaultNote = StickyNoteItem(
            rect = Rect(20.0, 30.0, 260.0, 200.0),
            color = StickyNoteItem.COLOR_YELLOW,
            text = "Legacy default",
        )
        val docBytes = ByteArrayOutputStream()
            .also { docCodec.write(Document(mutableListOf(Page(840.0, 1188.0, mutableListOf(defaultNote)))), it) }
            .toByteArray()
        val docJson = extractEntry(docBytes, "manifest.json")
        assertFalse("Default FOLDABLE kind must be omitted for compact backward compatibility", docJson.contains("\"skind\""))
        assertFalse("Default CLASSIC style must be omitted for compact backward compatibility", docJson.contains("\"sstyle\""))

        val canvasBytes = ByteArrayOutputStream()
            .also { canvasCodec.write(InfiniteDocument().apply { add(defaultNote) }, it) }
            .toByteArray()
        val canvasJson = extractEntry(canvasBytes, "manifest.json")
        assertFalse("Default FOLDABLE kind must be omitted in CanvasCodec", canvasJson.contains("\"skind\""))
        assertFalse("Default CLASSIC style must be omitted in CanvasCodec", canvasJson.contains("\"sstyle\""))

        // Mutate a real serialized manifest to test:
        // (1) legacy JSON with no skind/sstyle,
        // (2) future JSON with unknown skind/sstyle,
        // (3) FIXED note with corrupted collapsed:true
        val threeNotesDoc = Document(
            mutableListOf(
                Page(
                    840.0,
                    1188.0,
                    mutableListOf(
                        StickyNoteItem(Rect(10.0, 20.0, 240.0, 180.0), StickyNoteItem.COLOR_YELLOW, "old format"),
                        StickyNoteItem(Rect(300.0, 20.0, 240.0, 180.0), StickyNoteItem.COLOR_YELLOW, "unknown future"),
                        StickyNoteItem(
                            Rect(600.0, 20.0, 240.0, 180.0),
                            StickyNoteItem.COLOR_YELLOW,
                            "fixed guard",
                            stickyKind = StickyKind.FIXED,
                            stickyStyle = StickyStyle.SPIRAL,
                        ),
                    ),
                ),
            ),
        )
        val rawManifest = extractEntry(
            ByteArrayOutputStream().also { docCodec.write(threeNotesDoc, it) }.toByteArray(),
            "manifest.json",
        )
        val mutatedManifest = rawManifest
            .replace("\"text\":\"unknown future\"", "\"text\":\"unknown future\",\"skind\":\"alien\",\"sstyle\":\"hologram\"")
            .replace("\"text\":\"fixed guard\"", "\"text\":\"fixed guard\",\"collapsed\":true")

        val imgDir = Files.createTempDirectory("xnotes-sticky-legacy").toFile()
        try {
            val loaded = docCodec.read(ByteArrayInputStream(zipSingleEntry("manifest.json", mutatedManifest)), imgDir)
            val items = loaded.pages[0].items.filterIsInstance<StickyNoteItem>()
            assertEquals(3, items.size)

            assertEquals(StickyKind.FOLDABLE, items[0].stickyKind)
            assertEquals(StickyStyle.CLASSIC, items[0].stickyStyle)
            assertEquals("old format", items[0].text)

            assertEquals(StickyKind.FOLDABLE, items[1].stickyKind)
            assertEquals(StickyStyle.CLASSIC, items[1].stickyStyle)
            assertEquals("unknown future", items[1].text)

            assertEquals(StickyKind.FIXED, items[2].stickyKind)
            assertEquals(StickyStyle.SPIRAL, items[2].stickyStyle)
            assertFalse("FIXED note must ignore persisted collapsed=true", items[2].collapsed)
        } finally {
            imgDir.deleteRecursively()
        }
    }

    @Test
    fun fixedStickyNoteNeverCollapsesAndEditCommandSupportsFullUndoRedo() {
        val fixed = StickyNoteItem(
            rect = Rect(100.0, 120.0, 280.0, 240.0),
            color = StickyNoteItem.defaultColorFor(StickyStyle.INDEX_CARD),
            text = "Pinned forever",
            collapsed = true, // must be ignored for FIXED
            stickyKind = StickyKind.FIXED,
            stickyStyle = StickyStyle.INDEX_CARD,
        )

        assertFalse(fixed.collapsed)
        fixed.collapsed = true
        assertFalse("Setter must never collapse a FIXED sticky note", fixed.collapsed)
        assertEquals(fixed.rect, fixed.bounds())
        assertTrue(fixed.resizable)
        assertFalse("FIXED note must not respond to pin hit", fixed.hitPin(fixed.pinRect().center))
        assertFalse("FIXED note must not respond to collapse button hit", fixed.hitCollapseButton(fixed.collapseButtonRect().center))
        assertTrue("FIXED note must expose edit button", fixed.hitEditButton(fixed.editButtonRect().center))
        assertTrue("FIXED note must expose drag grip", fixed.hitDragGrip(fixed.dragGripRect().center))

        // SetStickyCollapsed command is a strict no-op on FIXED
        val collapseCmd = SetStickyCollapsed(fixed, oldCollapsed = false, newCollapsed = true)
        collapseCmd.redo()
        assertFalse(fixed.collapsed)
        collapseCmd.undo()
        assertFalse(fixed.collapsed)

        // EditStickyNote Undo/Redo transitions kind, style, color, text, and auto-expands collapsed -> FIXED
        val foldable = StickyNoteItem(
            rect = Rect(50.0, 50.0, 260.0, 210.0),
            color = StickyNoteItem.COLOR_YELLOW,
            text = "Before",
            collapsed = true,
            stickyKind = StickyKind.FOLDABLE,
            stickyStyle = StickyStyle.CLASSIC,
        )
        val editCmd = EditStickyNote(
            sticky = foldable,
            oldText = foldable.text,
            newText = "After **bold** \$x^2\$",
            oldColor = foldable.color,
            newColor = StickyNoteItem.defaultColorFor(StickyStyle.TAPE),
            oldKind = foldable.stickyKind,
            newKind = StickyKind.FIXED,
            oldStyle = foldable.stickyStyle,
            newStyle = StickyStyle.TAPE,
            oldCollapsed = foldable.collapsed,
        )
        editCmd.redo()
        assertEquals("After **bold** \$x^2\$", foldable.text)
        assertEquals(StickyKind.FIXED, foldable.stickyKind)
        assertEquals(StickyStyle.TAPE, foldable.stickyStyle)
        assertFalse("Switching collapsed FOLDABLE to FIXED auto-expands it", foldable.collapsed)

        // Clone preserves kind and style
        val cloned = foldable.deepCopy(measurer) as StickyNoteItem
        assertEquals(StickyKind.FIXED, cloned.stickyKind)
        assertEquals(StickyStyle.TAPE, cloned.stickyStyle)
        assertEquals(foldable.color, cloned.color)

        editCmd.undo()
        assertEquals("Before", foldable.text)
        assertEquals(StickyKind.FOLDABLE, foldable.stickyKind)
        assertEquals(StickyStyle.CLASSIC, foldable.stickyStyle)
        assertEquals(StickyNoteItem.COLOR_YELLOW, foldable.color)
        assertTrue("Undo restores collapsed state when reverting back to FOLDABLE", foldable.collapsed)
    }

    @Test
    fun stickyNoteMarkdownMathLayoutDetectsParagraphRtlAndMeasuresRealHeight() {
        // Inline LaTeX must NOT flip Arabic text to LTR
        assertTrue(StickyNoteItem.isParagraphRtl("تحويل لابلاس للدالة \$\\frac{1}{s^3}\$ يساوي"))
        assertFalse(StickyNoteItem.isParagraphRtl("Laplace transform of \$\\frac{1}{s^3}\$ equals"))

        val mixed = """
            ## قانون لابلاس
            تحويل لابلاس للدالة ${'$'}\frac{1}{s^3}${'$'} مهم جداً.

            $$
            \mathcal{L}\{t^2\} = \frac{2}{s^3}
            $$

            - First **English** note with ${'$'}x^2${'$'}
        """.trimIndent()

        val normalized = MarkdownMathNormalizer.normalizeAiMarkdownMath(mixed)
        val parsed = MarkdownParser.parse(normalized)
        val docRtl = StickyNoteItem.isParagraphRtl(normalized)
        assertTrue("Parsed markdown should produce multiple paragraphs", parsed.size >= 3)
        assertEquals(ParaAlign.RIGHT, StickyNoteItem.paragraphAlignFor(parsed[0], docRtl))
        assertEquals(ParaAlign.RIGHT, StickyNoteItem.paragraphAlignFor(parsed[1], docRtl))
        val displayMathPara = parsed.firstOrNull { p ->
            p.runs.any { it.style.math } && p.runs.filter { !it.style.math }.all { it.text.isBlank() }
        }
        assertTrue("Display math paragraph should exist", displayMathPara != null)
        assertEquals(ParaAlign.CENTER, StickyNoteItem.paragraphAlignFor(displayMathPara!!, docRtl))

        val (frame, height) = StickyNoteItem.layoutMarkdownFlow(mixed, 260.0, measurer)
        assertTrue("FlowLayout should produce positive content height", height > 40.0)
        val laidLines = frame.pages.flatMap { it.lines }
        assertTrue("FlowFrame should lay out multiple lines", laidLines.size >= 3)
        assertTrue(
            "Laid-out segments should contain math runs",
            laidLines.any { line -> line.segs.any { seg -> seg.style.math } },
        )

        val shortH = StickyNoteItem.measureRequiredCardHeight("Short", 280.0, StickyStyle.CLASSIC, measurer)
        val minimalH = StickyNoteItem.measureRequiredCardHeight(mixed, 280.0, StickyStyle.MINIMAL, measurer)
        val longH = StickyNoteItem.measureRequiredCardHeight(mixed, 280.0, StickyStyle.CLASSIC, measurer)
        val spiralH = StickyNoteItem.measureRequiredCardHeight(mixed, 280.0, StickyStyle.SPIRAL, measurer)
        val tornH = StickyNoteItem.measureRequiredCardHeight(mixed, 280.0, StickyStyle.TORN, measurer)
        assertTrue("Longer markdown+math note must measure taller than short note", longH > shortH)
        assertTrue("SPIRAL top ornament inset should add height over MINIMAL", spiralH > minimalH)
        assertTrue("TORN bottom ornament inset should add height over MINIMAL", tornH > minimalH)

        // Ensure textBox sits strictly inside bodyRect and never collides with ornaments for all 9 styles
        for (style in StickyStyle.entries) {
            val card = Rect(0.0, 0.0, 260.0, 220.0)
            val hdr = StickyNoteItem.headerRectFor(card, style)
            val body = StickyNoteItem.bodyRectFor(card, style)
            val txt = StickyNoteItem.textBoxFor(card, style)
            assertTrue("Header must clear top ornament for $style", hdr.top >= card.top + StickyNoteItem.topOrnamentInset(style) - 1e-6)
            assertTrue("Body must start at/below header for $style", body.top >= hdr.bottom - 1e-6)
            assertTrue("Text box must stay inside body for $style", txt.left >= body.left && txt.right <= body.right && txt.top >= body.top && txt.bottom <= body.bottom)
            assertTrue("AI tint must be in style's palette (or COLOR_LAVENDER for CLASSIC)", StickyNoteItem.paletteFor(style).contains(StickyNoteItem.aiTintFor(style)))
        }
    }

    @Test
    fun unicodeBidiFirstStrongKeepsArabicWithLongEnglishTermsAndMathRightAligned() {
        val arabicWithLongEnglish = "حساب Convolution Theorem باستخدام Laplace Transform للدالة \$\\frac{1}{s^3}\$"
        assertTrue("First strong Arabic char must yield RTL even with longer English terms", StickyNoteItem.isParagraphRtl(arabicWithLongEnglish))

        val numberedArabic = "1. حساب Convolution Theorem باستخدام Laplace Transform"
        assertTrue("Numbered Arabic sentence must yield RTL", StickyNoteItem.isParagraphRtl(numberedArabic))

        val parsed = MarkdownParser.parse(MarkdownMathNormalizer.normalizeAiMarkdownMath(arabicWithLongEnglish))
        assertEquals(1, parsed.size)
        assertEquals(
            "Mixed Arabic + English terms + inline math must align ParaAlign.RIGHT",
            ParaAlign.RIGHT,
            StickyNoteItem.paragraphAlignFor(parsed[0], docRtl = false),
        )
    }

    @Test
    fun editStickyNoteAutoExpandsHeightAndRestoresOriginalRectAndStrokesOnUndo() {
        val stroke = sampleStroke(130.0, 200.0, 220.0, 210.0)
        val initialRect = Rect(100.0, 120.0, 260.0, 160.0)
        val sticky = StickyNoteItem(
            rect = initialRect,
            color = StickyNoteItem.COLOR_YELLOW,
            text = "Short note",
            stickyKind = StickyKind.FOLDABLE,
            stickyStyle = StickyStyle.CLASSIC,
            strokes = listOf(stroke),
        )
        val longEditedText = buildString {
            append("## ملخص Convolution Theorem\n\n")
            repeat(12) { idx ->
                append("- النقطة رقم $idx مع المعادلة \$\\frac{1}{s^${idx + 1}}\$ وشرح طويل للتأكد من التوسع.\n")
            }
        }
        val expandedRect = EditStickyNote.autoExpandedRect(
            sticky = sticky,
            newText = longEditedText,
            newStyle = StickyStyle.SPIRAL,
            maxAllowedHeight = 760.0,
            pageBounds = null,
            measurer = measurer,
        )
        assertTrue("Auto-expanded height must grow beyond original 160.0", expandedRect.h > initialRect.h)
        assertTrue("Auto-expanded height must respect maxAllowedHeight 760.0", expandedRect.h <= 760.0)

        val expectedBodyShiftY = StickyNoteItem.bodyRectFor(expandedRect, StickyStyle.SPIRAL).top -
            StickyNoteItem.bodyRectFor(initialRect, StickyStyle.CLASSIC).top
        assertTrue("Switching CLASSIC -> SPIRAL shifts body down", expectedBodyShiftY > 0.0)

        val cmd = EditStickyNote(
            sticky = sticky,
            oldText = sticky.text,
            newText = longEditedText,
            oldColor = sticky.color,
            newColor = StickyNoteItem.defaultColorFor(StickyStyle.SPIRAL),
            oldKind = sticky.stickyKind,
            newKind = StickyKind.FOLDABLE,
            oldStyle = sticky.stickyStyle,
            newStyle = StickyStyle.SPIRAL,
            oldCollapsed = sticky.collapsed,
            oldRect = initialRect,
            newRect = expandedRect,
        )
        cmd.redo()
        assertEquals(expandedRect, sticky.rect)
        assertEquals(StickyStyle.SPIRAL, sticky.stickyStyle)
        assertEquals(200.0 + expectedBodyShiftY, sticky.strokes[0].yAt(0), 1e-6)

        cmd.undo()
        assertEquals("Undo must restore exact original rect", initialRect, sticky.rect)
        assertEquals("Undo must restore exact original style", StickyStyle.CLASSIC, sticky.stickyStyle)
        assertEquals("Undo must restore exact original text", "Short note", sticky.text)
        assertEquals("Undo must restore exact original stroke Y", 200.0, sticky.strokes[0].yAt(0), 1e-6)
    }
}
