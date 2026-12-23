package com.xnotes.canvas

import com.xnotes.core.geometry.Pt
import com.xnotes.core.model.Stroke
import com.xnotes.core.stroke.Sample
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class FreehandLoopDetectorTest {

    private fun arcPoints(
        cx: Double,
        cy: Double,
        rx: Double,
        ry: Double,
        sweepRad: Double,
        steps: Int = 36,
    ): List<Pt> = (0..steps).map { i ->
        val a = sweepRad * i / steps
        Pt(cx + rx * cos(a), cy + ry * sin(a))
    }

    private fun strokeFrom(points: List<Pt>, locked: Boolean = false): Stroke {
        val s = Stroke(Tool.PEN, ToolConfig())
        points.forEachIndexed { idx, p -> s.addSample(Sample(p.x, p.y, 1.0, idx * 10.0)) }
        s.locked = locked
        s.finished = true
        return s
    }

    @Test
    fun detectsClosedCircleEnclosingStroke() {
        val loop = arcPoints(200.0, 200.0, 60.0, 60.0, 2.0 * PI)
        val poly = FreehandLoopDetector.detectClosedLoop(loop, dpPerUnit = 1.0)
        assertNotNull(poly)

        val loopStroke = strokeFrom(loop)
        val insideStroke = strokeFrom(listOf(Pt(180.0, 200.0), Pt(200.0, 205.0), Pt(220.0, 198.0)))
        assertTrue(FreehandLoopDetector.enclosesAnyItem(poly!!, listOf(insideStroke, loopStroke), exclude = loopStroke))
    }

    @Test
    fun detectsSlightlyOpenCircleWithinSmartTolerance() {
        // ~93% of a full circle leaves a gap of ~21% of diameter (within 25% tolerance).
        val loop = arcPoints(200.0, 200.0, 60.0, 60.0, 2.0 * PI * 0.93)
        val poly = FreehandLoopDetector.detectClosedLoop(loop, dpPerUnit = 1.0)
        assertNotNull(poly)
    }

    @Test
    fun rejectsWideOpenArc() {
        // 70% of a circle -> gap ~81% of diameter -> must NOT trigger.
        val openArc = arcPoints(200.0, 200.0, 60.0, 60.0, 2.0 * PI * 0.70)
        assertNull(FreehandLoopDetector.detectClosedLoop(openArc, dpPerUnit = 1.0))
    }

    @Test
    fun rejectsSmallLetterSizedCircle() {
        // Tiny 'o' (diameter = 16dp < 28dp) must NOT trigger.
        val smallO = arcPoints(100.0, 100.0, 8.0, 8.0, 2.0 * PI)
        assertNull(FreehandLoopDetector.detectClosedLoop(smallO, dpPerUnit = 1.0))
    }

    @Test
    fun rejectsStraightLine() {
        val line = (0..20).map { i -> Pt(100.0 + i * 10.0, 100.0) }
        assertNull(FreehandLoopDetector.detectClosedLoop(line, dpPerUnit = 1.0))
    }

    @Test
    fun rejectsLoopOnBlankSpaceOrOutsideItems() {
        val loop = arcPoints(200.0, 200.0, 60.0, 60.0, 2.0 * PI)
        val poly = FreehandLoopDetector.detectClosedLoop(loop, dpPerUnit = 1.0)!!
        val loopStroke = strokeFrom(loop)
        val outsideStroke = strokeFrom(listOf(Pt(350.0, 200.0), Pt(380.0, 210.0)))
        val lockedInside = strokeFrom(listOf(Pt(195.0, 200.0), Pt(205.0, 200.0)), locked = true)

        assertFalse(FreehandLoopDetector.enclosesAnyItem(poly, listOf(loopStroke), exclude = loopStroke))
        assertFalse(FreehandLoopDetector.enclosesAnyItem(poly, listOf(outsideStroke, loopStroke), exclude = loopStroke))
        assertFalse(FreehandLoopDetector.enclosesAnyItem(poly, listOf(lockedInside, loopStroke), exclude = loopStroke))
    }

    @Test
    fun detectsHorizontalOvalAroundEquation() {
        val oval = arcPoints(250.0, 150.0, 110.0, 35.0, 2.0 * PI * 0.95)
        val poly = FreehandLoopDetector.detectClosedLoop(oval, dpPerUnit = 1.0)
        assertNotNull(poly)

        val loopStroke = strokeFrom(oval)
        val eqStroke = strokeFrom(listOf(Pt(190.0, 150.0), Pt(250.0, 152.0), Pt(310.0, 148.0)))
        assertTrue(FreehandLoopDetector.enclosesAnyItem(poly!!, listOf(eqStroke, loopStroke), exclude = loopStroke))
    }
}
