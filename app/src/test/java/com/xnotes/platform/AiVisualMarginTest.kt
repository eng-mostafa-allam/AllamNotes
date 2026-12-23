package com.xnotes.platform

import com.xnotes.core.model.PageEdge
import com.xnotes.core.model.StickyStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiVisualMarginTest {

    @Test fun splitMarkdownByPageIsCaseInsensitiveAndSkipsEmptyPages() {
        val md = """
            # Lecture Notes
            ## page 1
            First page has important definitions and equations about thermodynamics and entropy.
            ## PAGE 2
               
            ## Page 3
            Third page explains Carnot cycle efficiency and heat engine diagrams in detail.
        """.trimIndent()

        val pages = AiVisualMarginGenerator.splitMarkdownByPage(md)
        assertEquals(setOf(0, 2), pages.keys)
        assertTrue(pages[0]!!.contains("thermodynamics"))
        assertTrue(pages[2]!!.contains("Carnot cycle"))

        val withCover = mapOf(
            0 to "Title Cover",
            1 to "This lecture page contains more than fifteen clear academic words explaining membrane transport mechanisms in biological cells.",
        )
        val filtered = AiVisualMarginGenerator.filterContentfulPages(withCover)
        assertEquals(setOf(1), filtered.keys)
    }

    @Test fun parseMarginJsonHandlesValidSvgAndDiscardsBrokenSvgWhileKeepingSummary() {
        val validRaw = """
            Sure, here is the JSON:
            ```json
            {
              "title": "Ohm's Law",
              "summaryMarkdown": "- Relation: \\(V = I R\\)\n- Trap: Resistance changes with temperature",
              "svg": "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 360 220'><rect x='20' y='20' width='120' height='60' fill='#EEF4FF' stroke='#2B5FD9'/><text x='80' y='55' text-anchor='middle'>V = IR</text></svg>",
              "sticker": "formula",
              "style": "LINED"
            }
            ```
        """.trimIndent()

        val parsed = AiVisualMarginGenerator.parseMarginJson(validRaw)
        assertNotNull(parsed)
        assertEquals("Ohm's Law", parsed!!.title)
        assertTrue(parsed.summaryMarkdown.contains("\$V = I R\$"))
        assertNotNull(parsed.svgCode)
        assertTrue(parsed.svgCode!!.startsWith("<svg"))
        assertEquals("formula", parsed.stickerId)
        assertEquals(StickyStyle.LINED, parsed.stickyStyle)

        val brokenSvgRaw = """
            {
              "title": "Cell Cycle",
              "summaryMarkdown": "- Interphase: G1, S, G2\n- Mitosis: PMAT",
              "svg": "<svg xmlns='http://www.w3.org/2000/svg'><rect unclosed",
              "sticker": "tip",
              "style": "INDEX_CARD"
            }
        """.trimIndent()

        val parsedBroken = AiVisualMarginGenerator.parseMarginJson(brokenSvgRaw)
        assertNotNull(parsedBroken)
        assertNull(parsedBroken!!.svgCode)
        assertTrue(parsedBroken.summaryMarkdown.contains("Interphase"))
        assertEquals("idea", parsedBroken.stickerId)
        assertEquals(StickyStyle.INDEX_CARD, parsedBroken.stickyStyle)
    }

    @Test fun computeMarginLayoutPreventsPageOverlapAndDiagramStickyOverlap() {
        val pageW = 840.0
        val pageH = 1190.0

        val rightPlan = AiMarginApplier.computeMarginLayout(
            pageWidth = pageW,
            pageHeight = pageH,
            sourceWidth = pageW,
            side = PageEdge.RIGHT,
            marginFraction = 0.45,
            hasDiagram = true,
            diagramAspect = 360.0 / 220.0,
            stickyRequiredHeight = 310.0,
            hasSticker = true,
        )
        assertNotNull(rightPlan.diagramRect)
        assertNotNull(rightPlan.stickerRect)
        // Strictly outside right edge of page content
        assertTrue(rightPlan.diagramRect!!.left >= pageW)
        assertTrue(rightPlan.stickyRect.left >= pageW)
        assertTrue(rightPlan.stickerRect!!.left >= pageW)
        // Zero overlap between diagram and sticky note
        assertTrue(rightPlan.stickyRect.top >= rightPlan.diagramRect!!.bottom)
        assertTrue(rightPlan.diagramRect!!.h <= pageH * 0.42 + 0.01)
        assertTrue(rightPlan.stickyRect.bottom <= pageH)
        assertTrue(rightPlan.stickerRect!!.top >= rightPlan.diagramRect!!.bottom)

        val leftPlan = AiMarginApplier.computeMarginLayout(
            pageWidth = pageW,
            pageHeight = pageH,
            sourceWidth = pageW,
            side = PageEdge.LEFT,
            marginFraction = 0.45,
            hasDiagram = true,
            diagramAspect = 360.0 / 220.0,
            stickyRequiredHeight = 280.0,
            hasSticker = true,
        )
        assertNotNull(leftPlan.diagramRect)
        assertNotNull(leftPlan.stickerRect)
        // Strictly outside left edge of page content (right <= 0)
        assertTrue(leftPlan.diagramRect!!.right <= 0.0)
        assertTrue(leftPlan.stickyRect.right <= 0.0)
        assertTrue(leftPlan.stickerRect!!.right <= 0.0)
        // Zero overlap between diagram and sticky note
        assertTrue(leftPlan.stickyRect.top >= leftPlan.diagramRect!!.bottom)
    }

    @Test fun parseMarginJsonHandlesThinkingTagsUnescapedLatexAndUnescapedSvgQuotes() {
        val latexRaw = """
            <think>Let me design a clean diagram and equations for Laplace.</think>
            {
              "title": "Laplace Transform",
              "summaryMarkdown": "- Formula: ${'$'}\frac{1}{s - \alpha} + \theta \rightarrow \beta${'$'}\n- Key: Region of convergence",
              "svg": "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 360 220\"><rect x=\"20\" y=\"20\" width=\"120\" height=\"60\" fill=\"#EEF4FF\" stroke=\"#2B5FD9\"/></svg>",
              "sticker": "exam",
              "style": "CLASSIC"
            }
        """.trimIndent()
        val parsedLatex = AiVisualMarginGenerator.parseMarginJson(latexRaw)
        assertNotNull(parsedLatex)
        assertEquals("Laplace Transform", parsedLatex!!.title)
        assertTrue(parsedLatex.summaryMarkdown.contains("\\frac{1}{s - \\alpha}"))
        assertTrue(parsedLatex.summaryMarkdown.contains("\\theta"))
        assertTrue(parsedLatex.summaryMarkdown.contains("\\beta"))
        assertNotNull(parsedLatex.svgCode)
        assertEquals("exam", parsedLatex.stickerId)

        // Unescaped quotes inside SVG attributes that break strict JSONObject
        val brokenQuotesRaw = """
            {
              "title": "Feedback Loop",
              "summaryMarkdown": "- Negative feedback stabilizes gain",
              "svg": "<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 360 220"><rect x="10" y="10" width="100" height="50" fill="#FFF" stroke="#000"/></svg>",
              "sticker": "key",
              "style": "GRID"
            }
        """.trimIndent()
        val parsedBrokenQuotes = AiVisualMarginGenerator.parseMarginJson(brokenQuotesRaw)
        assertNotNull(parsedBrokenQuotes)
        assertEquals("Feedback Loop", parsedBrokenQuotes!!.title)
        assertTrue(parsedBrokenQuotes.summaryMarkdown.contains("Negative feedback"))
        assertNotNull(parsedBrokenQuotes.svgCode)
        assertEquals("star", parsedBrokenQuotes.stickerId)
        assertEquals(StickyStyle.GRID, parsedBrokenQuotes.stickyStyle)
    }
}
