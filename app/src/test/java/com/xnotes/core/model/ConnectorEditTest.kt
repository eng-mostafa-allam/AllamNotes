package com.xnotes.core.model

import com.xnotes.core.geometry.Pt
import com.xnotes.core.shapes.Axis
import com.xnotes.core.shapes.Elbow
import com.xnotes.core.shapes.ShapeKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorEditTest {

    private val ink = Rgba(1, 2, 3, 255)

    private fun rect(l: Double, t: Double, r: Double, b: Double) = ShapeItem(ShapeKind.RECTANGLE, Pt(l, t), Pt(r, b), ink)

    private fun elbow() = ConnectorItem(Routing.ELBOW, ConnectorEnd(Pt(0.0, 0.0)), ConnectorEnd(Pt(200.0, 100.0)), ink)
        .apply { elbow = Elbow(Axis.H, doubleArrayOf(100.0)) }

    @Test fun theEndsAreGrabbedFirstThenTheMiddleSegment() {
        val c = elbow()
        assertEquals(ConnectorEdit.Grab.START, ConnectorEdit.grab(c, Pt(3.0, 2.0), 10.0)!!.grab)
        assertEquals(ConnectorEdit.Grab.END, ConnectorEdit.grab(c, Pt(198.0, 101.0), 10.0)!!.grab)
        val seg = ConnectorEdit.grab(c, Pt(101.0, 50.0), 10.0)!!
        assertEquals(ConnectorEdit.Grab.SEGMENT, seg.grab)
        assertEquals(1, seg.index)
        assertNull(ConnectorEdit.grab(c, Pt(50.0, 50.0), 10.0))
    }

    @Test fun aMiddleSegmentSlidesAcrossAndNothingElseMoves() {
        val c = elbow()
        val edit = ConnectorEdit.grab(c, Pt(100.0, 50.0), 10.0)!!
        edit.drag(Pt(140.0, 20.0), emptyList(), 10.0, 16.0)
        assertArrayEquals(doubleArrayOf(140.0), c.elbow.coords, 0.0)
        assertEquals(Pt(0.0, 0.0), c.start.at)
        assertEquals(Pt(200.0, 100.0), c.end.at)
        edit.restore()
        assertArrayEquals(doubleArrayOf(100.0), c.elbow.coords, 0.0)
    }

    @Test fun aStraightConnectorGainsAWaypointMidStretchAndItMoves() {
        val c = ConnectorItem(Routing.STRAIGHT, ConnectorEnd(Pt(0.0, 0.0)), ConnectorEnd(Pt(200.0, 0.0)), ink)
        val add = ConnectorEdit.grab(c, Pt(100.0, 3.0), 10.0)!!
        assertEquals(ConnectorEdit.Grab.MIDPOINT, add.grab)
        add.drag(Pt(100.0, 60.0), emptyList(), 10.0, 16.0)
        add.drag(Pt(110.0, 70.0), emptyList(), 10.0, 16.0)
        assertEquals(listOf(Pt(110.0, 70.0)), c.waypoints)
        val move = ConnectorEdit.grab(c, Pt(108.0, 72.0), 10.0)!!
        assertEquals(ConnectorEdit.Grab.WAYPOINT, move.grab)
        move.drag(Pt(90.0, 40.0), emptyList(), 10.0, 16.0)
        assertEquals(listOf(Pt(90.0, 40.0)), c.waypoints)
    }

    @Test fun aDraggedEndGluesAgainWhereItLandsAndTheRouteIsPlannedAfresh() {
        val a = rect(-100.0, -30.0, 0.0, 30.0)
        val b = rect(300.0, 70.0, 400.0, 130.0)
        val c = elbow()
        c.start = ConnectorEnd(Pt(0.0, 0.0), a, 5)
        val edit = ConnectorEdit.grab(c, Pt(200.0, 100.0), 10.0)!!
        edit.drag(Pt(298.0, 99.0), listOf(a, b), 10.0, 16.0)
        assertSame(b, c.end.target)
        assertEquals(Pt(300.0, 100.0), c.end.at)
        assertSame(edit.hot!!.target, b)
        assertSame(a, c.start.target)
        edit.restore()
        assertNull(c.end.target)
    }

    @Test fun aStraightConnectorKeepsItsWaypointsWhenAnEndMoves() {
        val c = ConnectorItem(Routing.STRAIGHT, ConnectorEnd(Pt(0.0, 0.0)), ConnectorEnd(Pt(200.0, 0.0)), ink)
        c.waypoints = listOf(Pt(100.0, 50.0))
        ConnectorEdit.grab(c, Pt(200.0, 0.0), 10.0)!!.drag(Pt(250.0, 20.0), emptyList(), 10.0, 16.0)
        assertEquals(listOf(Pt(100.0, 50.0)), c.waypoints)
        assertEquals(Pt(250.0, 20.0), c.end.at)
    }

    @Test fun draggingGluedConnectorBodyBendsRouteAndKeepsBothEndsGlued() {
        val a = rect(0.0, 0.0, 100.0, 60.0)
        val b = rect(300.0, 140.0, 400.0, 200.0)

        // 1. Orthogonal ROUNDED connector with 1 middle coord -> grabs SEGMENT and keeps both ends glued
        val rounded = ConnectorItem(
            Routing.ROUNDED,
            ConnectorEnd(Pt(100.0, 30.0), a, 5),
            ConnectorEnd(Pt(300.0, 170.0), b, 7),
            ink,
        ).apply { elbow = Elbow(Axis.H, doubleArrayOf(200.0)) }

        val segEdit = ConnectorEdit.grabOrBend(rounded, Pt(130.0, 30.0), reach = 8.0)!!
        assertEquals(ConnectorEdit.Grab.SEGMENT, segEdit.grab)
        segEdit.drag(Pt(240.0, 90.0), listOf(a, b), 8.0, 16.0)
        assertTrue("start must remain glued", rounded.start.glued)
        assertTrue("end must remain glued", rounded.end.glued)
        assertSame(a, rounded.start.target)
        assertSame(b, rounded.end.target)
        assertArrayEquals(doubleArrayOf(240.0), rounded.elbow.coords, 1e-6)

        // 2. Single-bend L-elbow (0 middle coords) -> introduces a jog while keeping both ends glued
        val lElbow = ConnectorItem(
            Routing.ELBOW,
            ConnectorEnd(Pt(100.0, 30.0), a, 5),
            ConnectorEnd(Pt(350.0, 140.0), b, 4),
            ink,
        ).apply { elbow = Elbow(Axis.H, doubleArrayOf()) }
        val lEdit = ConnectorEdit.grabBody(lElbow, Pt(220.0, 30.0))
        assertEquals(ConnectorEdit.Grab.SEGMENT, lEdit.grab)
        lEdit.drag(Pt(210.0, 95.0), listOf(a, b), 8.0, 16.0)
        assertTrue(lElbow.start.glued && lElbow.end.glued)
        assertEquals(2, lElbow.elbow.coords.size)

        // 3. CURVED glued connector (orthogonal-guided) -> bends elbow while keeping both ends glued
        val curved = ConnectorItem(
            Routing.CURVED,
            ConnectorEnd(Pt(100.0, 30.0), a, 5),
            ConnectorEnd(Pt(300.0, 170.0), b, 7),
            ink,
        ).apply { elbow = Elbow(Axis.H, doubleArrayOf(200.0)) }
        val curveEdit = ConnectorEdit.grabOrBend(curved, Pt(170.0, 80.0), reach = 8.0)!!
        assertEquals(ConnectorEdit.Grab.SEGMENT, curveEdit.grab)
        curveEdit.drag(Pt(250.0, 110.0), listOf(a, b), 8.0, 16.0)
        assertTrue(curved.start.glued && curved.end.glued)
        assertSame(a, curved.start.target)
        assertSame(b, curved.end.target)
        assertArrayEquals(doubleArrayOf(250.0), curved.elbow.coords, 1e-6)

        // 4. STRAIGHT glued connector -> dragging wire body inserts a waypoint while keeping both ends glued
        val straight = ConnectorItem(
            Routing.STRAIGHT,
            ConnectorEnd(Pt(100.0, 30.0), a, 5),
            ConnectorEnd(Pt(300.0, 170.0), b, 7),
            ink,
        )
        val straightEdit = ConnectorEdit.grabOrBend(straight, Pt(170.0, 80.0), reach = 8.0)!!
        assertEquals(ConnectorEdit.Grab.MIDPOINT, straightEdit.grab)
        straightEdit.drag(Pt(190.0, 140.0), listOf(a, b), 8.0, 16.0)
        assertTrue(straight.start.glued && straight.end.glued)
        assertSame(a, straight.start.target)
        assertSame(b, straight.end.target)
        assertEquals(listOf(Pt(190.0, 140.0)), straight.waypoints)

        // 5. Only dragging Grab.START or Grab.END detaches/re-glues an endpoint
        val endEdit = ConnectorEdit.grabOrBend(rounded, Pt(300.0, 170.0), reach = 8.0)!!
        assertEquals(ConnectorEdit.Grab.END, endEdit.grab)
        endEdit.drag(Pt(250.0, 260.0), listOf(a, b), 8.0, 16.0)
        assertNull("dragging endpoint dot detaches that end when dropped in empty space", rounded.end.target)
        assertSame("other end stays glued", a, rounded.start.target)
    }
}
