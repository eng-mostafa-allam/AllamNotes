package com.xnotes.core.history

import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.CanvasItem
import com.xnotes.core.model.Page
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.StickyKind
import com.xnotes.core.model.StickyNoteItem
import com.xnotes.core.model.StickyStyle
import com.xnotes.core.model.Stroke
import com.xnotes.core.pal.TextMeasurer
import kotlin.math.max
import kotlin.math.min

/** Adds a freehand [stroke] attached inside [sticky], so it hides/moves with the note and undoes cleanly. */
class AddStickyStroke(
    val sticky: StickyNoteItem,
    val stroke: Stroke,
) : Command {
    override fun redo() {
        val current = sticky.strokes
        if (current.none { it === stroke }) {
            sticky.strokes = current + stroke
            sticky.bumpRevision()
        }
    }

    override fun undo() {
        val current = sticky.strokes
        val next = current.filter { it !== stroke }
        if (next.size != current.size) {
            sticky.strokes = next
            sticky.bumpRevision()
        }
    }

    override fun touched(locate: (CanvasItem) -> Page?): List<Pair<Page, CanvasItem>> =
        locate(sticky)?.let { listOf(it to sticky) } ?: emptyList()
}

/** Replaces the full stroke list of [sticky] (used when erasing ink inside an expanded sticky note or clearing ink). */
class ReplaceStickyStrokes(
    val sticky: StickyNoteItem,
    private val before: List<Stroke>,
    private val after: List<Stroke>,
) : Command {
    private val beforeSnapshot: List<Stroke> = before.toList()
    private val afterSnapshot: List<Stroke> = after.toList()

    override fun redo() {
        sticky.strokes = afterSnapshot
        sticky.bumpRevision()
    }

    override fun undo() {
        sticky.strokes = beforeSnapshot
        sticky.bumpRevision()
    }

    override fun touched(locate: (CanvasItem) -> Page?): List<Pair<Page, CanvasItem>> =
        locate(sticky)?.let { listOf(it to sticky) } ?: emptyList()
}

/** Edits the text, colour, [StickyKind], [StickyStyle], and optional auto-expanded [Rect] of a [StickyNoteItem] undoably. */
class EditStickyNote(
    val sticky: StickyNoteItem,
    private val oldText: String,
    private val newText: String,
    private val oldColor: Rgba,
    private val newColor: Rgba,
    private val oldKind: StickyKind = sticky.stickyKind,
    private val newKind: StickyKind = oldKind,
    private val oldStyle: StickyStyle = sticky.stickyStyle,
    private val newStyle: StickyStyle = oldStyle,
    private val oldCollapsed: Boolean = sticky.collapsed,
    private val oldRect: Rect = sticky.rect,
    private val newRect: Rect = oldRect,
) : Command {
    private var appliedStrokeShiftX: Double = 0.0
    private var appliedStrokeShiftY: Double = 0.0

    override fun redo() {
        val oldBodyTop = StickyNoteItem.bodyRectFor(oldRect, oldStyle).top
        val newBodyTop = StickyNoteItem.bodyRectFor(newRect, newStyle).top
        val dx = newRect.left - oldRect.left
        val dy = newBodyTop - oldBodyTop
        sticky.text = newText
        sticky.color = newColor
        sticky.stickyKind = newKind
        sticky.stickyStyle = newStyle
        sticky.rect = newRect
        if (newKind == StickyKind.FIXED) {
            sticky.collapsed = false
        }
        if (dx != 0.0 || dy != 0.0) {
            for (s in sticky.strokes) s.translate(dx, dy)
        }
        appliedStrokeShiftX = dx
        appliedStrokeShiftY = dy
        sticky.bumpRevision()
    }

    override fun undo() {
        sticky.text = oldText
        sticky.color = oldColor
        sticky.stickyKind = oldKind
        sticky.stickyStyle = oldStyle
        sticky.rect = oldRect
        sticky.collapsed = if (oldKind == StickyKind.FIXED) false else oldCollapsed
        if (appliedStrokeShiftX != 0.0 || appliedStrokeShiftY != 0.0) {
            for (s in sticky.strokes) s.translate(-appliedStrokeShiftX, -appliedStrokeShiftY)
            appliedStrokeShiftX = 0.0
            appliedStrokeShiftY = 0.0
        }
        sticky.bumpRevision()
    }

    override fun touched(locate: (CanvasItem) -> Page?): List<Pair<Page, CanvasItem>> =
        locate(sticky)?.let { listOf(it to sticky) } ?: emptyList()

    companion object {
        /**
         * Computes the auto-expanded [Rect] when editing [sticky]'s text or style so newly added
         * Markdown/LaTeX text or taller ornaments are not clipped, capped by [maxAllowedHeight]
         * and optionally kept inside [pageBounds] for paged notes. Never shrinks an existing card.
         */
        fun autoExpandedRect(
            sticky: StickyNoteItem,
            newText: String,
            newStyle: StickyStyle,
            maxAllowedHeight: Double,
            pageBounds: Rect? = null,
            measurer: TextMeasurer? = StickyNoteItem.defaultTextMeasurer,
        ): Rect {
            val cur = sticky.rect
            if (newText == sticky.text && newStyle == sticky.stickyStyle) return cur
            val needed = StickyNoteItem.measureRequiredCardHeight(
                markdown = newText,
                cardWidth = cur.w,
                style = newStyle,
                measurer = measurer,
            )
            if (needed <= cur.h) return cur
            val safeCap = max(cur.h, maxAllowedHeight)
            val targetH = min(needed, safeCap)
            if (pageBounds == null) {
                return Rect(cur.left, cur.top, cur.w, targetH)
            }
            val margin = 12.0
            val maxPageH = max(cur.h, pageBounds.h - 2.0 * margin)
            val clampedH = min(targetH, maxPageH)
            val maxTop = (pageBounds.bottom - margin - clampedH).coerceAtLeast(pageBounds.top + margin)
            val nextTop = cur.top.coerceIn(pageBounds.top + margin, maxTop)
            return Rect(cur.left, nextTop, cur.w, clampedH)
        }
    }
}

/** Collapses or expands a [StickyKind.FOLDABLE] [StickyNoteItem] undoably (no-op for [StickyKind.FIXED]). */
class SetStickyCollapsed(
    val sticky: StickyNoteItem,
    private val oldCollapsed: Boolean,
    private val newCollapsed: Boolean,
) : Command {
    override fun redo() {
        if (sticky.stickyKind == StickyKind.FIXED) {
            sticky.collapsed = false
            return
        }
        sticky.collapsed = newCollapsed
        sticky.bumpRevision()
    }

    override fun undo() {
        if (sticky.stickyKind == StickyKind.FIXED) {
            sticky.collapsed = false
            return
        }
        sticky.collapsed = oldCollapsed
        sticky.bumpRevision()
    }

    override fun touched(locate: (CanvasItem) -> Page?): List<Pair<Page, CanvasItem>> =
        locate(sticky)?.let { listOf(it to sticky) } ?: emptyList()
}
