package com.xnotes.core.model

import com.xnotes.core.geometry.Pt
import com.xnotes.core.shapes.Elbow

/**
 * One drag of a lone connector's own handles: an end, which lets go and glues again wherever it is
 * dropped, routed as it is when drawn; a middle segment of a square route, slid across; or a
 * straight connector's waypoint, moved, or added halfway along a stretch. Every frame starts from
 * the connector as the drag found it, so nothing compounds.
 */
class ConnectorEdit private constructor(val connector: ConnectorItem, val grab: Grab, val index: Int) {

    enum class Grab { START, END, SEGMENT, WAYPOINT, MIDPOINT }

    /** The connector as the drag found it. */
    val before: GeometrySnapshot = connector.snapshotGeometry()

    private val draft = when (grab) {
        Grab.START -> ConnectorDraft(connector, movesStart = true)
        Grab.END -> ConnectorDraft(connector)
        else -> null
    }

    /** The point a dragged end would glue to now, for the chrome to light. */
    val hot: Glue.Hit? get() = draft?.hot

    /** Drag the handle to [to]; an end glues near a point of [items] within [reach] and routes [margin] clear. */
    fun drag(to: Pt, items: List<CanvasItem>, reach: Double, margin: Double) {
        connector.restoreGeometry(before)
        when (grab) {
            Grab.START, Grab.END -> draft?.drag(to, items, reach, margin)
            Grab.SEGMENT -> {
                if (index in 1..connector.elbow.coords.size) {
                    connector.slideSegment(index, to)
                } else if (connector.routing.orthogonal) {
                    // Single-bend L-elbow (0 middle coords): introduce a middle jog through [to]
                    // preserving both exit and entry axes while keeping both ends glued.
                    val first = connector.elbow.first
                    connector.elbow = Elbow(first, doubleArrayOf(first.along(to), first.other.along(to)))
                }
            }
            Grab.WAYPOINT -> connector.moveWaypoint(index, to)
            Grab.MIDPOINT -> connector.insertWaypoint(index, to)
        }
    }

    /** Put the connector back as the drag found it. */
    fun restore() = connector.restoreGeometry(before)

    companion object {
        /**
         * The handle of [c] within [reach] of [p], or null: its ends first (the nearer), then the
         * middle segments, the waypoints, and the stretch middles that add one.
         */
        fun grab(c: ConnectorItem, p: Pt, reach: Double): ConnectorEdit? {
            val toStart = c.start.at.distanceTo(p)
            val toEnd = c.end.at.distanceTo(p)
            if (minOf(toStart, toEnd) <= reach) return ConnectorEdit(c, if (toStart <= toEnd) Grab.START else Grab.END, 0)
            nearestIndex(c.segmentHandles(), p, reach)?.let { return ConnectorEdit(c, Grab.SEGMENT, it + 1) }
            nearestIndex(c.waypoints, p, reach)?.let { return ConnectorEdit(c, Grab.WAYPOINT, it) }
            nearestIndex(c.midpointDots(), p, reach)?.let { return ConnectorEdit(c, Grab.MIDPOINT, it) }
            return null
        }

        /**
         * Converts a drag anywhere on a glued connector's body into a route-bending edit
         * (`SEGMENT`, `WAYPOINT`, or `MIDPOINT`) so both ends stay 100% glued to their boxes
         * (Item 31). Ends only detach when explicitly grabbed via [Grab.START] / [Grab.END].
         */
        fun grabBody(c: ConnectorItem, p: Pt): ConnectorEdit {
            if (c.routing.orthogonal) {
                val coordCount = c.elbow.coords.size
                if (coordCount > 0) {
                    val pts = c.elbow.points(c.start.at, c.end.at)
                    var bestSeg = 1
                    var bestDist = Double.POSITIVE_INFINITY
                    for (seg in 1..coordCount) {
                        val d = distToSegment(p, pts[seg], pts[seg + 1])
                        if (d < bestDist) {
                            bestDist = d
                            bestSeg = seg
                        }
                    }
                    return ConnectorEdit(c, Grab.SEGMENT, bestSeg)
                }
                return ConnectorEdit(c, Grab.SEGMENT, 0)
            }
            val pts = listOf(c.start.at) + c.waypoints + c.end.at
            var bestStretch = 0
            var bestStretchDist = Double.POSITIVE_INFINITY
            for (i in 0 until pts.size - 1) {
                val d = distToSegment(p, pts[i], pts[i + 1])
                if (d < bestStretchDist) {
                    bestStretchDist = d
                    bestStretch = i
                }
            }
            val nearestWp = c.waypoints.withIndex().minByOrNull { it.value.distanceTo(p) }
            if (nearestWp != null) {
                val wpDist = nearestWp.value.distanceTo(p)
                if (wpDist <= bestStretchDist + 12.0 && wpDist <= 32.0) {
                    return ConnectorEdit(c, Grab.WAYPOINT, nearestWp.index)
                }
            }
            return ConnectorEdit(c, Grab.MIDPOINT, bestStretch)
        }

        /**
         * Like [grab], but if [c] has at least one glued end and [p] misses the handles, falls back
         * to [grabBody] so dragging the wire body bends its route instead of detaching it.
         */
        fun grabOrBend(c: ConnectorItem, p: Pt, reach: Double): ConnectorEdit? {
            grab(c, p, reach)?.let { return it }
            if (c.start.glued || c.end.glued) return grabBody(c, p)
            return null
        }

        private fun nearestIndex(points: List<Pt>, p: Pt, reach: Double): Int? =
            points.withIndex().minByOrNull { it.value.distanceTo(p) }?.takeIf { it.value.distanceTo(p) <= reach }?.index

        private fun distToSegment(p: Pt, a: Pt, b: Pt): Double {
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len2 = dx * dx + dy * dy
            if (len2 <= 1e-12) return p.distanceTo(a)
            val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / len2).coerceIn(0.0, 1.0)
            return p.distanceTo(Pt(a.x + t * dx, a.y + t * dy))
        }
    }
}
