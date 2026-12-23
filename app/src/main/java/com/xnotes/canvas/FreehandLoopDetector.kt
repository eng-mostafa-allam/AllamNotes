package com.xnotes.canvas

import com.xnotes.core.geometry.Geometry
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.CanvasItem
import com.xnotes.core.model.Stroke
import kotlin.math.abs

/**
 * Floating quick-action prompt offered briefly (~2.5s) after drawing a freehand closed loop
 * around existing strokes/items, allowing one-tap conversion into a Lasso selection.
 */
data class LoopLassoPrompt(
    val id: Long,
    val boundsViewport: Rect,
)

/**
 * Pure geometry detector for freehand closed circles/loops around existing canvas items.
 *
 * Designed to avoid false positives on ordinary handwriting (such as `o`, `0`, `e`, `ه`, `م`),
 * straight lines, open brackets, or dense scribbles while remaining forgiving (~20–25% closure
 * tolerance) when the user's start and end points don't meet pixel-perfectly.
 */
object FreehandLoopDetector {

    /** Maximum start-to-end gap as a fraction of the loop's diameter (`max(w, h)`). */
    const val CLOSURE_RATIO = 0.25

    /** Minimum visual diameter in dp so small handwritten letters never trigger. */
    const val MIN_DIAMETER_DP = 28.0

    /** Minimum visual minor extent in dp so thin ticks/dashes never trigger. */
    const val MIN_MINOR_DP = 14.0

    /** Minimum sample count for a genuine drawn loop. */
    const val MIN_SAMPLES = 8

    /** Minimum enclosed shoelace area fraction of bounding box area (`π/4 ≈ 0.785` for a circle). */
    const val MIN_AREA_RATIO = 0.14

    /** Path length bounds relative to `max(w, h)` (circle ≈ `π ≈ 3.14`; rejects lines and scribbles). */
    const val MIN_PERIMETER_RATIO = 1.65
    const val MAX_PERIMETER_RATIO = 6.5

    /** Maximum polygon vertices kept for fast Point-in-Polygon membership checks. */
    private const val MAX_POLYGON_VERTICES = 96

    /**
     * Returns a closed polygon representing [points] if it forms a freehand closed loop large
     * enough to circle content on screen, or `null` otherwise.
     *
     * [dpPerUnit] converts coordinates in [points]'s space to screen dp (`zoom / devicePxPerDp`).
     */
    fun detectClosedLoop(points: List<Pt>, dpPerUnit: Double): List<Pt>? {
        if (points.size < MIN_SAMPLES || dpPerUnit <= 0.0) return null

        val bounds = Rect.bounding(points)
        if (bounds.w <= 0.0 || bounds.h <= 0.0) return null

        val diameter = maxOf(bounds.w, bounds.h)
        val minor = minOf(bounds.w, bounds.h)
        if (diameter * dpPerUnit < MIN_DIAMETER_DP || minor * dpPerUnit < MIN_MINOR_DP) return null

        // Smart closure tolerance (~20–25% of diameter between start and end).
        val endGap = points.first().distanceTo(points.last())
        if (endGap > CLOSURE_RATIO * diameter) return null

        var pathLength = 0.0
        for (i in 1 until points.size) {
            pathLength += points[i - 1].distanceTo(points[i])
        }
        if (pathLength < MIN_PERIMETER_RATIO * diameter || pathLength > MAX_PERIMETER_RATIO * diameter) {
            return null
        }

        // Enclosed shoelace area rejects collapsed back-and-forth lines and figure-8 scribbles.
        val polygon = downsample(points, MAX_POLYGON_VERTICES)
        val area = abs(signedArea(polygon))
        if (area < MIN_AREA_RATIO * bounds.w * bounds.h) return null

        return polygon
    }

    /**
     * True when at least one unlocked item in [candidates] (other than [exclude]) lies inside
     * [polygon], verified via fast Bounding Box rejection + Point-in-Polygon testing.
     */
    fun enclosesAnyItem(
        polygon: List<Pt>,
        candidates: Iterable<CanvasItem>,
        exclude: CanvasItem,
    ): Boolean {
        if (polygon.size < 3) return false
        val polyBounds = Rect.bounding(polygon)
        for (item in candidates) {
            if (item === exclude || item.locked) continue
            val b = item.bounds()
            if (!b.intersects(polyBounds)) continue
            if (itemHasPointInside(polygon, item, b)) return true
        }
        return false
    }

    private fun itemHasPointInside(polygon: List<Pt>, item: CanvasItem, bounds: Rect): Boolean {
        if (item is Stroke) {
            val n = item.sampleCount
            if (n == 0) return false
            // Test up to 16 evenly distributed samples (always including first, middle, and last).
            val step = (n / 16).coerceAtLeast(1)
            var i = 0
            while (i < n) {
                if (Geometry.pointInPolygon(polygon, Pt(item.xAt(i), item.yAt(i)))) return true
                i += step
            }
            if (Geometry.pointInPolygon(polygon, Pt(item.xAt(n - 1), item.yAt(n - 1)))) return true
            return false
        }
        // Shapes, text boxes, images, connectors, tape: test center and inset quarter points.
        if (Geometry.pointInPolygon(polygon, bounds.center)) return true
        val dx = bounds.w * 0.25
        val dy = bounds.h * 0.25
        val cx = bounds.centerX
        val cy = bounds.centerY
        return Geometry.pointInPolygon(polygon, Pt(cx - dx, cy - dy)) ||
            Geometry.pointInPolygon(polygon, Pt(cx + dx, cy - dy)) ||
            Geometry.pointInPolygon(polygon, Pt(cx + dx, cy + dy)) ||
            Geometry.pointInPolygon(polygon, Pt(cx - dx, cy + dy))
    }

    private fun signedArea(pts: List<Pt>): Double {
        val n = pts.size
        if (n < 3) return 0.0
        var sum = 0.0
        for (i in 0 until n) {
            val a = pts[i]
            val b = pts[(i + 1) % n]
            sum += a.x * b.y - b.x * a.y
        }
        return 0.5 * sum
    }

    private fun downsample(pts: List<Pt>, maxCount: Int): List<Pt> {
        if (pts.size <= maxCount) return pts
        val out = ArrayList<Pt>(maxCount)
        val last = pts.size - 1
        for (i in 0 until maxCount) {
            val idx = ((i.toLong() * last) / (maxCount - 1)).toInt()
            out.add(pts[idx])
        }
        return out
    }
}
