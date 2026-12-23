package com.xnotes.platform

import com.xnotes.core.FakeTextMeasurer
import com.xnotes.core.geometry.Pt
import com.xnotes.core.model.ConnectorItem
import com.xnotes.core.model.StickyKind
import com.xnotes.core.model.StickyNoteItem
import com.xnotes.core.model.withInternalConnectors
import com.xnotes.core.shapes.Head
import com.xnotes.core.shapes.ShapeKind
import com.xnotes.platform.MindMapCanvasBuilder.VisualStyle
import com.xnotes.platform.MindMapTreeParser.MindMapNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeVisualDiagramTest {
    private val measurer = FakeTextMeasurer()

    private fun sampleTree() = MindMapNode(
        id = "root",
        title = "Study process",
        children = listOf(
            MindMapNode(
                id = "decision",
                title = "Is evidence sufficient?",
                bullets = listOf("Check the source", "Confirm the result"),
                children = listOf(
                    MindMapNode("yes", "Continue", listOf("Record the conclusion")),
                    MindMapNode("no", "Review again", listOf("Find missing evidence")),
                ),
            ),
            MindMapNode(
                id = "compare",
                title = "Compare methods",
                bullets = listOf("Method A is faster", "Method B is more accurate"),
                children = listOf(
                    MindMapNode("speed", "Speed"),
                    MindMapNode("accuracy", "Accuracy"),
                ),
            ),
        ),
    )

    private fun assertNoNodeOverlap(bounds: List<com.xnotes.core.geometry.Rect>) {
        for (i in bounds.indices) {
            for (j in i + 1 until bounds.size) {
                assertFalse(
                    "Visual nodes must not overlap: ${bounds[i]} and ${bounds[j]}",
                    MindMapCanvasBuilder.rectsOverlap(bounds[i], bounds[j]),
                )
            }
        }
    }

    @Test
    fun quickAskAnswerBuildsAFormattedResizableStickyNote() {
        val answer = buildString {
            append("## Key idea\n")
            append("Formula: \\(\\frac{1}{s^3}\\) and **bold** summary.\n")
            repeat(8) { append("- **Important point $it** with a short explanation.\n") }
        }

        val sticky = MindMapCanvasBuilder.buildQuickAskStickyNote(
            markdown = answer,
            center = Pt(500.0, 400.0),
            width = 320.0,
            measurer = measurer,
        )

        assertEquals(StickyKind.FOLDABLE, sticky.stickyKind)
        assertEquals(320.0, sticky.rect.w, 0.0)
        assertTrue(sticky.rect.h > StickyNoteItem.DEFAULT_HEIGHT)
        assertTrue(sticky.rect.h <= MindMapCanvasBuilder.MAX_QUICK_ASK_STICKY_HEIGHT)
        assertTrue("Markdown heading must be preserved for FlowLayout rendering", sticky.text.contains("## Key idea"))
        assertTrue("Markdown bold must be preserved for FlowLayout rendering", sticky.text.contains("**Important point 0**"))
        assertTrue("LaTeX math must be normalized and never broken", sticky.text.contains("\$\\frac{1}{s^3}\$"))
        assertTrue(sticky.resizable)
        assertFalse(sticky.collapsed)
    }

    @Test
    fun quickAskLongAnswerSplitsAcrossMultipleMeasuredNotesWithoutBreakingDisplayMath() {
        val answer = buildString {
            append("## تحويل لابلاس\n\n")
            repeat(18) { idx ->
                append("الفقرة رقم $idx تشرح الخطوة مع المعادلة \$\\frac{1}{s^${idx + 1}}\$ بالتفصيل الكامل.\n\n")
            }
            append("$$\n\\mathcal{L}\\{t^n\\} = \\frac{n!}{s^{n+1}}\n$$\n\n")
            repeat(12) { idx ->
                append("- النقطة التطبيقية رقم $idx مع توضيح عملي مختصر.\n")
            }
        }

        val notes = MindMapCanvasBuilder.buildQuickAskStickyNotes(
            markdown = answer,
            center = Pt(600.0, 400.0),
            width = 300.0,
            maxHeight = 420.0,
            measurer = measurer,
        )

        assertTrue("Long answer exceeding maxHeight should split into 2+ notes", notes.size >= 2)
        assertTrue("Split should stay within maxNotes cap", notes.size <= 3)
        for (note in notes) {
            assertTrue("Each split note must respect maxHeight cap", note.rect.h <= 420.0 + 1e-6)
        }
        // Notes must not overlap horizontally
        for (i in 0 until notes.lastIndex) {
            assertTrue(notes[i].rect.right < notes[i + 1].rect.left)
        }
        // Display math block must stay intact inside one of the split notes (never torn in half)
        val mathNote = notes.firstOrNull { it.text.contains("\\mathcal{L}\\{t^n\\}") }
        assertTrue("Display math formula must be preserved intact", mathNote != null)
        val fenceCount = Regex("(?m)^\\$\\$$").findAll(mathNote!!.text).count()
        assertEquals("Display math $$ delimiters must remain balanced in the same note", 2, fenceCount)
    }

    @Test
    fun flowchartUsesNonOverlappingNativeDecisionShapesAndProtectedYesNoArrows() {
        val built = MindMapCanvasBuilder.buildVisualDiagram(sampleTree(), measurer, VisualStyle.FLOWCHART)

        assertNoNodeOverlap(built.nodeBounds)
        assertTrue(built.shapes.any { it.shape == ShapeKind.DIAMOND })
        assertTrue(built.shapes.any { it.shape == ShapeKind.ROUNDED_RECT })
        assertTrue(built.connectors.isNotEmpty())
        assertTrue(built.connectors.all { it.locked && it.headEnd == Head.FILLED })
        assertTrue(built.connectors.any { it.label?.text == "Yes" })
        assertTrue(built.connectors.any { it.label?.text == "No" })

        val edge = built.connectors.first()
        val selected = listOf(edge.start.target!!, edge.end.target!!)
        val connected = selected.withInternalConnectors(built.page.items)
        assertTrue(connected.any { it is ConnectorItem })
    }

    @Test
    fun timelineHasAlternatingMilestoneCardsAndWaypointsWithoutOverlap() {
        val built = MindMapCanvasBuilder.buildVisualDiagram(sampleTree(), measurer, VisualStyle.TIMELINE)

        assertNoNodeOverlap(built.nodeBounds)
        assertEquals(6, built.shapes.count { it.shape == ShapeKind.CIRCLE })
        assertTrue(built.connectors.all { it.locked && it.headEnd == Head.FILLED })
        assertEquals(6, built.waypoints.size)

        val canvas = MindMapCanvasBuilder.buildStudyCanvas(
            sampleTree(),
            measurer,
            title = "Timeline",
            visualStyle = VisualStyle.TIMELINE,
        )
        assertEquals(6, canvas.waypoints.size)
    }

    @Test
    fun comparisonBoardAlignsNativeColumnsAndRowsWithoutOverlap() {
        val built = MindMapCanvasBuilder.buildVisualDiagram(sampleTree(), measurer, VisualStyle.COMPARISON_BOARD)

        assertNoNodeOverlap(built.nodeBounds)
        assertTrue(built.shapes.count { it.shape == ShapeKind.ROUNDED_RECT } >= 8)
        assertEquals(2, built.waypoints.size)
        assertTrue(built.connectors.all { it.locked && it.headEnd == Head.FILLED })
    }
}
