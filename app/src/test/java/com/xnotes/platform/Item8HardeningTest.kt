package com.xnotes.platform

import com.xnotes.core.FakeTextMeasurer
import com.xnotes.core.geometry.Affine
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.history.AddStickyStroke
import com.xnotes.core.history.History
import com.xnotes.core.history.ReplaceStickyStrokes
import com.xnotes.core.history.SetStickyCollapsed
import com.xnotes.core.infinite.CanvasSelection
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.model.ConnectorEnd
import com.xnotes.core.model.ConnectorItem
import com.xnotes.core.model.EraseRule
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.Routing
import com.xnotes.core.model.StickyNoteItem
import com.xnotes.core.model.Stroke
import com.xnotes.core.model.TextItem
import com.xnotes.core.model.deepCopyAll
import com.xnotes.core.model.withInternalConnectors
import com.xnotes.core.stroke.Sample
import com.xnotes.core.text.FlowLayout
import com.xnotes.core.text.FlowMargins
import com.xnotes.core.text.ListKind
import com.xnotes.core.text.PageBox
import com.xnotes.core.text.ParaAlign
import com.xnotes.core.text.Paragraph
import com.xnotes.core.text.Run
import com.xnotes.core.text.TextFlow
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolConfig
import com.xnotes.platform.MindMapTreeParser.MindMapNode
import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiProviderPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Targeted regression tests for Item #8 (Pre-Release Hardening):
 * StickyNote concurrency/memory/undo/geometry, AI output caps/context/continuation,
 * MindMap root bullets/bold safety/RTL bullets, and EraseRule + Cut/Copy/Duplicate connectors.
 */
class Item8HardeningTest {

    private val measurer = FakeTextMeasurer()

    private fun sampleStroke(x0: Double, y0: Double, x1: Double, y1: Double): Stroke = Stroke(
        tool = Tool.PEN,
        config = ToolConfig(baseWidth = 3.0),
        samples = listOf(
            Sample(x0, y0, 0.5, 0.0),
            Sample((x0 + x1) / 2.0, (y0 + y1) / 2.0, 0.5, 0.01),
            Sample(x1, y1, 0.5, 0.02),
        ),
    )

    // --- 1. StickyNoteItem ---

    @Test
    fun stickyNoteStrokesAreImmutableSnapshotsAndTranslateDoesNotBumpRevision() {
        val s1 = sampleStroke(130.0, 200.0, 200.0, 200.0)
        val s2 = sampleStroke(130.0, 230.0, 210.0, 230.0)
        val sticky = StickyNoteItem(
            rect = Rect(100.0, 120.0, 260.0, 220.0),
            text = "Note",
            strokes = listOf(s1),
        )
        val beforeList = sticky.strokes
        val rev0 = sticky.revision

        // Translate must NOT bump revision (avoids GPU texture re-rasterization per drag pixel)
        sticky.translate(25.0, -10.0)
        assertEquals(rev0, sticky.revision)
        assertEquals(125.0, sticky.rect.left, 1e-6)
        assertEquals(155.0, sticky.strokes[0].xAt(0), 1e-6)

        // AddStickyStroke swaps to a fresh list instance without mutating prior snapshot
        val history = History()
        val addCmd = AddStickyStroke(sticky, s2)
        addCmd.redo()
        history.push(addCmd)
        assertEquals(1, beforeList.size)
        assertEquals(2, sticky.strokes.size)
        assertNotSame(beforeList, sticky.strokes)
        assertTrue(sticky.revision > rev0)

        // renderSnapshot() isolates strokes from later edits/translates
        val snap = sticky.renderSnapshot()
        assertEquals(2, snap.strokes.size)
        val snapX0 = snap.strokes[0].xAt(0)
        sticky.translate(50.0, 50.0)
        assertEquals("Snapshot strokes must stay isolated after subsequent translate", snapX0, snap.strokes[0].xAt(0), 1e-6)

        // ReplaceStickyStrokes & undo/redo swap lists cleanly
        val replaceCmd = ReplaceStickyStrokes(sticky, sticky.strokes, emptyList())
        replaceCmd.redo()
        history.push(replaceCmd)
        assertTrue(sticky.strokes.isEmpty())
        history.undo()
        assertEquals(2, sticky.strokes.size)
        history.undo()
        assertEquals(1, sticky.strokes.size)
    }

    @Test
    fun stickyNoteCollapseCommandIsUndoable() {
        val sticky = StickyNoteItem(rect = Rect(10.0, 20.0, 260.0, 220.0), collapsed = false)
        val history = History()
        val rev0 = sticky.revision

        val cmd = SetStickyCollapsed(sticky, oldCollapsed = false, newCollapsed = true)
        cmd.redo()
        history.push(cmd)
        assertTrue(sticky.collapsed)
        assertTrue(sticky.revision > rev0)

        history.undo()
        assertFalse(sticky.collapsed)

        history.redo()
        assertTrue(sticky.collapsed)
    }

    @Test
    fun stickyNoteApplyTransformResizesCardWithoutStretchingStrokesAndSkipsCollapsedResize() {
        val stroke = sampleStroke(140.0, 200.0, 220.0, 200.0)
        val initialLen = stroke.xAt(2) - stroke.xAt(0)
        val sticky = StickyNoteItem(
            rect = Rect(100.0, 100.0, 260.0, 220.0),
            strokes = listOf(stroke),
        )

        // Non-uniform 2x horizontal scale around top-left (100, 100)
        val stretchX = Affine.scaleAbout(Pt(100.0, 100.0), 2.0, 1.0)
        sticky.applyTransform(stretchX)
        assertEquals(520.0, sticky.rect.w, 1e-6)
        assertEquals(220.0, sticky.rect.h, 1e-6)
        assertEquals("Attached stroke length must NOT be stretched when resizing sticky card", initialLen, stroke.xAt(2) - stroke.xAt(0), 1e-6)
        assertEquals("Attached stroke stays anchored to top-left", 140.0, stroke.xAt(0), 1e-6)

        // Clamping when dragging left edge past MIN_WIDTH must anchor the right edge
        val beforeClamp = sticky.rect
        val squashFromLeft = Affine.scaleAbout(Pt(beforeClamp.right, beforeClamp.bottom), 0.1, 0.1)
        sticky.applyTransform(squashFromLeft)
        assertEquals(StickyNoteItem.MIN_WIDTH, sticky.rect.w, 1e-6)
        assertEquals(StickyNoteItem.MIN_HEIGHT, sticky.rect.h, 1e-6)
        assertEquals("Stationary right edge stays anchored on clamp", beforeClamp.right, sticky.rect.right, 1e-6)
        assertEquals("Stationary bottom edge stays anchored on clamp", beforeClamp.bottom, sticky.rect.bottom, 1e-6)

        // Collapsed sticky note inside a multi-select transform must NOT resize its expanded rect
        sticky.collapsed = true
        val expandedW = sticky.rect.w
        val expandedH = sticky.rect.h
        sticky.applyTransform(Affine.scaleAbout(Pt(0.0, 0.0), 2.0, 2.0))
        assertEquals("Collapsed sticky width must not change during multi-select transform", expandedW, sticky.rect.w, 1e-6)
        assertEquals("Collapsed sticky height must not change during multi-select transform", expandedH, sticky.rect.h, 1e-6)

        // CanvasSelection hides resize handles for single AND multiple collapsed stickies
        val doc = InfiniteDocument()
        val sticky2 = StickyNoteItem(rect = Rect(400.0, 100.0, 260.0, 220.0), collapsed = true)
        doc.add(sticky)
        doc.add(sticky2)
        val sel = CanvasSelection(doc)
        sel.select(listOf(sticky))
        assertTrue(sel.handles().isEmpty())
        sel.select(listOf(sticky, sticky2))
        assertTrue(sel.handles().isEmpty())
    }

    // --- 2. AI Pipeline ---

    @Test
    fun effectiveMaxOutputTokensCapsConstrainedModelsAndReservesInputBudget() {
        val deepseekChat = AiApiConfig(
            name = "DeepSeek",
            preset = AiProviderPreset.DEEPSEEK,
            baseUrl = AiProviderPreset.DEEPSEEK.defaultBaseUrl,
            model = "deepseek-chat",
            apiKey = "sk-test",
        )
        val groqQwen = AiApiConfig(
            name = "Groq",
            preset = AiProviderPreset.GROQ,
            baseUrl = AiProviderPreset.GROQ.defaultBaseUrl,
            model = "qwen/qwen3.8-27b",
            apiKey = "gsk-test",
        )
        val gemma = AiApiConfig(
            name = "Gemma 4",
            preset = AiProviderPreset.GEMINI,
            baseUrl = AiProviderPreset.GEMINI.defaultBaseUrl,
            model = "gemma-4-31b-it",
            apiKey = "AIza-test",
            maxContextChars = 128_000,
        )
        val gemini = AiApiConfig(
            name = "Gemini",
            preset = AiProviderPreset.GEMINI,
            baseUrl = AiProviderPreset.GEMINI.defaultBaseUrl,
            model = "gemini-3.8-flash",
            apiKey = "AIza-test",
        )

        assertEquals(8_192, deepseekChat.effectiveMaxOutputTokens())
        assertEquals(8_192, groqQwen.effectiveMaxOutputTokens())
        assertEquals(8_192, gemma.effectiveMaxOutputTokens())
        assertTrue(gemini.effectiveMaxOutputTokens() >= 16_384)

        // EXAM_COMPREHENSIVE (11_000) is clamped to 8_192 for deepseek-chat so HTTP 400 cannot occur
        assertEquals(8_192, AiClient.resolveMaxTokens(deepseekChat, 11_000))
        assertEquals(11_000, AiClient.resolveMaxTokens(gemini, 11_000))

        // computeEffectiveInputBudgetChars deducts outputMaxTokens * 3 on tighter models
        val englishText = "Study material summary text. ".repeat(200)
        val budgetNoReserve = AiStudyGenerator.computeEffectiveInputBudgetChars(groqQwen, englishText, outputMaxTokens = 0)
        val budgetWithExamReserve = AiStudyGenerator.computeEffectiveInputBudgetChars(groqQwen, englishText, outputMaxTokens = 11_000)
        assertTrue(
            "Input budget with EXAM output reserve ($budgetWithExamReserve) must be strictly less than without ($budgetNoReserve)",
            budgetWithExamReserve < budgetNoReserve,
        )
    }

    @Test
    fun aiConfigContextCeilingAndOSeriesMatchingAreSafe() {
        // Inferred context is bounded by the preset ceiling (e.g., gemini model on Groq stays <= 80_000)
        val geminiOnGroq = AiApiConfig(
            name = "Test",
            preset = AiProviderPreset.GROQ,
            baseUrl = AiProviderPreset.GROQ.defaultBaseUrl,
            model = "gemini-3.8-flash",
            apiKey = "k",
        )
        assertEquals(AiProviderPreset.GROQ.defaultMaxContextChars, geminiOnGroq.effectiveMaxContextChars())

        // False substring matches like "video3" or "pro4" must NOT trigger 240K OpenAI o3/o4 context
        val video3 = AiApiConfig(
            name = "Custom",
            preset = AiProviderPreset.CUSTOM,
            baseUrl = "https://example.com/v1",
            model = "video3-pro4-small",
            apiKey = "k",
        )
        assertEquals(AiProviderPreset.CUSTOM.defaultMaxContextChars, video3.effectiveMaxContextChars())

        // Genuine OpenAI o3 / o4 model IDs DO match 240K on Custom/OpenRouter
        val o3Mini = AiApiConfig(
            name = "OpenAI",
            preset = AiProviderPreset.CUSTOM,
            baseUrl = "https://api.openai.com/v1",
            model = "openai/o3-mini",
            apiKey = "k",
        )
        assertEquals(240_000, o3Mini.effectiveMaxContextChars())
    }

    @Test
    fun lengthContinuationMergeAndNullFinishReasonAreClean() {
        // Mid-word & mid-LaTeX continuations do NOT inject blind newlines
        assertEquals(
            "Photosynthesis converts light.",
            AiClient.mergeLengthContinuation("Photosynth", "esis converts light."),
        )
        assertEquals(
            "Energy: \$E = mc^2\$ holds.",
            AiClient.mergeLengthContinuation("Energy: \$E = mc", "^2\$ holds."),
        )
        // Markdown block boundaries (headings / bullets) still get a clean newline
        assertEquals(
            "## Part 1\n- First\n- Second",
            AiClient.mergeLengthContinuation("## Part 1\n- First", "- Second"),
        )
        assertEquals(
            "Summary line\n## Next Heading",
            AiClient.mergeLengthContinuation("Summary line", "## Next Heading"),
        )

        // JSON "finish_reason": null must parse as Kotlin null, never literal "null"
        val jsonNullFinish = """{"choices":[{"finish_reason":null,"message":{"content":"OK"}}]}"""
        val parsed = AiClient.extractChoiceResult(jsonNullFinish)
        assertEquals("OK", parsed.content)
        assertNull("JSON null finish_reason must decode as null, not \"null\"", parsed.finishReason)
    }

    // --- 3. Mind Map, Arabic RTL Bullets & EraseRule ---

    @Test
    fun flowLayoutPlacesRightAlignedListBulletOnRightEdge() {
        val flow = TextFlow().apply {
            margins = FlowMargins(0.0, 0.0, 0.0, 0.0)
            paragraphs.clear()
            paragraphs.add(
                Paragraph(
                    runs = mutableListOf(Run("نقطة عربية مهمة")),
                    list = ListKind.BULLET,
                    align = ParaAlign.RIGHT,
                ),
            )
            paragraphs.add(
                Paragraph(
                    runs = mutableListOf(Run("English bullet")),
                    list = ListKind.BULLET,
                    align = ParaAlign.LEFT,
                ),
            )
        }
        val frame = FlowLayout(measurer).layout(flow, listOf(PageBox(400.0, 400.0)), 150)
        val lines = frame.pages[0].lines
        assertEquals(2, lines.size)

        val arLine = lines[0]
        val arMarker = arLine.marker!!
        assertTrue("Arabic RIGHT-aligned bullet must set rtl = true", arMarker.rtl)
        assertTrue(
            "Arabic RIGHT-aligned bullet gutter (${arMarker.rect.left}) must sit to the RIGHT of text (${arLine.xs.last()})",
            arMarker.rect.left >= arLine.xs.last() - 0.01,
        )

        val enLine = lines[1]
        val enMarker = enLine.marker!!
        assertFalse("English LEFT-aligned bullet must set rtl = false", enMarker.rtl)
        assertTrue(
            "English LEFT-aligned bullet gutter (${enMarker.rect.right}) must sit to the LEFT of text (${enLine.xs.first()})",
            enMarker.rect.right <= enLine.xs.first() + 0.01,
        )
    }

    @Test
    fun mindMapDoesNotExpandRootBulletsAndAvoidsBlindBoldWrapping() {
        val rootWithManyBullets = MindMapNode(
            id = "root",
            title = "Course Overview",
            bullets = listOf("Overview 1", "Overview 2", "Overview 3", "Overview 4"),
            children = listOf(
                MindMapNode("b1", "Chapter 1"),
                MindMapNode("b2", "Chapter 2"),
            ),
        )
        val built = MindMapCanvasBuilder.buildMindMapCanvas(rootWithManyBullets, measurer)
        // 1 root + 2 real branches = 3 cards (root bullets stay on root card, NOT turned into branches 1..4)
        assertEquals(3, built.cards.size)
        assertEquals(2, built.connectors.size)

        // canWrapBold & formatNodeMarkdown avoid corrupting existing bold, URLs, and LaTeX
        assertFalse(MindMapCanvasBuilder.canWrapBold("**Already bold**"))
        assertFalse(MindMapCanvasBuilder.canWrapBold("https://example.com/docs"))
        assertFalse(MindMapCanvasBuilder.canWrapBold("http://example.com"))
        assertFalse(MindMapCanvasBuilder.canWrapBold("\$E = mc^2\$"))
        assertTrue(MindMapCanvasBuilder.canWrapBold("Plain Topic"))

        val urlLeaf = MindMapNode("l1", "https://example.com/reference")
        assertEquals(
            "https://example.com/reference",
            MindMapCanvasBuilder.formatNodeMarkdown(urlLeaf, depth = 2, branchNumber = null, isDetailLeaf = true),
        )
        val mathSub = MindMapNode("s1", "Law: \$F = ma\$")
        assertEquals(
            "Law: \$F = ma\$",
            MindMapCanvasBuilder.formatNodeMarkdown(mathSub, depth = 2, branchNumber = null, isDetailLeaf = false),
        )
        val boldSub = MindMapNode("s2", "**Bold Subtopic**")
        assertEquals(
            "**Bold Subtopic**",
            MindMapCanvasBuilder.formatNodeMarkdown(boldSub, depth = 2, branchNumber = null, isDetailLeaf = false),
        )
    }

    @Test
    fun eraseRuleAllowsNormalUserConnectorsAndCopyPreservesLockedMindMapConnectors() {
        val tree = MindMapNode(
            id = "n0",
            title = "Biology",
            children = listOf(
                MindMapNode("n1", "Cells"),
                MindMapNode("n2", "Genetics"),
            ),
        )
        val built = MindMapCanvasBuilder.buildMindMapCanvas(tree, measurer)
        val doc = built.document

        // Locked mind-map connectors are protected from eraser
        assertTrue(built.connectors.all { it.locked && !EraseRule.erasable(it) })

        // Normal unlocked user connector between two TextItems IS erasable
        val a = built.cards[0]
        val b = built.cards[1]
        val userConn = ConnectorItem(
            routing = Routing.STRAIGHT,
            start = ConnectorEnd(a.bounds().center, a, 0),
            end = ConnectorEnd(b.bounds().center, b, 0),
            strokeRgba = Rgba(0, 0, 0, 255),
        )
        assertFalse(userConn.locked)
        assertTrue("Normal unlocked user connector between TextItems must be erasable", EraseRule.erasable(userConn))

        // Selecting mind-map cards (without explicitly selecting locked connectors) carries internal connectors on Copy/Cut/Duplicate
        val expanded = built.cards.withInternalConnectors(doc.items)
        assertEquals("All 3 cards + 2 internal locked connectors must be included", 5, expanded.size)
        val firstCardIdx = expanded.indexOfFirst { it is TextItem }
        val lastConnIdx = expanded.indexOfLast { it is ConnectorItem }
        assertTrue("Internal connectors preserve Z-order behind cards", lastConnIdx < firstCardIdx)

        val clones = expanded.deepCopyAll(measurer)
        val clonedCards = clones.filterIsInstance<TextItem>()
        val clonedConns = clones.filterIsInstance<ConnectorItem>()
        assertEquals(3, clonedCards.size)
        assertEquals(2, clonedConns.size)
        for (c in clonedConns) {
            assertTrue("Cloned mind-map connector keeps locked protection", c.locked)
            assertTrue("Cloned connector start re-glued to cloned card", clonedCards.any { it === c.start.target })
            assertTrue("Cloned connector end re-glued to cloned card", clonedCards.any { it === c.end.target })
        }
    }
}
