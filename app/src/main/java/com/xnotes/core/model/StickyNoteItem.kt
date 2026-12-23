package com.xnotes.core.model

import com.xnotes.core.geometry.Affine
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.pal.BoxTextHost
import com.xnotes.core.pal.FontFace
import com.xnotes.core.pal.FontSpec
import com.xnotes.core.pal.Pen
import com.xnotes.core.pal.Renderer
import com.xnotes.core.pal.TextFlags
import com.xnotes.core.pal.TextMeasurer
import com.xnotes.core.text.FlowFrame
import com.xnotes.core.text.FlowLayout
import com.xnotes.core.text.FlowPainter
import com.xnotes.core.text.MarkdownMathNormalizer
import com.xnotes.core.text.MarkdownParser
import com.xnotes.core.text.PageBox
import com.xnotes.core.text.ParaAlign
import com.xnotes.core.text.Paragraph
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Whether a sticky note can fold down into a compact pin/dot or stays permanently expanded on the page. */
enum class StickyKind(val id: String) {
    FOLDABLE("foldable"),
    FIXED("fixed");

    companion object {
        fun fromId(id: String?): StickyKind =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: FOLDABLE
    }
}

/** Visual paper/card style of a [StickyNoteItem], each paired with its own 6-colour pastel palette. */
enum class StickyStyle(val id: String) {
    CLASSIC("classic"),
    TAPE("tape"),
    LINED("lined"),
    GRID("grid"),
    DOTTED("dotted"),
    INDEX_CARD("index_card"),
    TORN("torn"),
    SPIRAL("spiral"),
    MINIMAL("minimal");

    companion object {
        fun fromId(id: String?): StickyStyle =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: CLASSIC
    }
}

/**
 * A rich-text (Markdown + LaTeX math), resizable, stylized Sticky Note placed on a page or
 * infinite canvas.
 *
 * - Supports two [StickyKind] modes:
 *   - [StickyKind.FOLDABLE] (default): expands to a stylized card or folds to a compact colored
 *     pin/dot anchored at `(rect.left, rect.top)`.
 *   - [StickyKind.FIXED]: always expanded — never collapses, displays no pin or collapse button,
 *     and keeps only the drag grip + edit button.
 * - Supports 9 pure-vector [StickyStyle] themes (rendered purely via [Renderer] paths/circles with
 *   zero bitmaps), each with its own curated 6-shade pastel palette.
 * - Renders raw Markdown + LaTeX (`$...$`, `$$...$$`, headings, bold/italic, lists) through
 *   [FlowLayout] + [FlowPainter] with per-paragraph RTL/LTR direction detection (ignoring inline
 *   math tokens so formulas inside Arabic prose never flip paragraph direction) and caches the
 *   measured [FlowFrame] against `(text, width, revision)` so frames and drags stay smooth.
 */
class StickyNoteItem(
    rect: Rect,
    color: Rgba = DEFAULT_COLOR,
    text: String = "",
    collapsed: Boolean = false,
    strokes: List<Stroke> = emptyList(),
    stickyKind: StickyKind = StickyKind.FOLDABLE,
    stickyStyle: StickyStyle = StickyStyle.CLASSIC,
    measurer: TextMeasurer? = null,
) : CanvasItem, Resizable {

    override val kind: String = KIND
    override val resizable: Boolean get() = !collapsed
    override val mirrorable: Boolean = false
    override var locked: Boolean = false
    override var group: Int? = null
    override var sync: SyncMark? = null

    /** Expanded card geometry in page/canvas coordinates. */
    @Volatile
    var rect: Rect = clampRect(rect)

    /** Pastel background colour of the sticky note. */
    @Volatile
    var color: Rgba = color

    /** Raw Markdown + LaTeX source text stored inside the sticky note. */
    @Volatile
    var text: String = text

    /** Foldable (can minimize to pin) vs Fixed (always expanded, cannot collapse). */
    @Volatile
    var stickyKind: StickyKind = stickyKind
        set(value) {
            field = value
            if (value == StickyKind.FIXED) {
                collapsedBacking = false
            }
        }

    /** Visual card/paper decoration style. */
    @Volatile
    var stickyStyle: StickyStyle = stickyStyle

    @Volatile
    private var collapsedBacking: Boolean = if (stickyKind == StickyKind.FIXED) false else collapsed

    /**
     * When true (and [stickyKind] is [StickyKind.FOLDABLE]), renders as a compact colored pin/dot
     * at `(rect.left, rect.top)`. Always `false` for [StickyKind.FIXED].
     */
    var collapsed: Boolean
        get() = if (stickyKind == StickyKind.FIXED) false else collapsedBacking
        set(value) {
            collapsedBacking = if (stickyKind == StickyKind.FIXED) false else value
        }

    /**
     * Freehand strokes drawn inside the expanded sticky note body. Stored as an immutable
     * snapshot list swapped atomically on edit so background autosave and GL rasterization
     * never race with UI mutations.
     */
    @Volatile
    var strokes: List<Stroke> = strokes.toList()

    /** Optional per-item text measurer; falls back to [defaultTextMeasurer] when null. */
    @Volatile
    private var localMeasurer: TextMeasurer? = measurer

    /** Binds a [TextMeasurer] (typically `AndroidTextMeasurer` implementing [BoxTextHost]). */
    fun bindMeasurer(measurer: TextMeasurer?) {
        if (measurer != null) localMeasurer = measurer
    }

    private fun activeMeasurer(): TextMeasurer? = localMeasurer ?: defaultTextMeasurer

    /** Cached laid-out rich Markdown+Math flow for the current `(text, bodyTextWidth, revision)`. */
    private class CachedFlowLayout(
        val text: String,
        val widthHalfPx: Int,
        val revision: Int,
        val measurer: TextMeasurer,
        val frame: FlowFrame,
        val contentHeight: Double,
    )

    @Volatile
    private var cachedFlow: CachedFlowLayout? = null

    /** Consistent point-in-time snapshot of all visual fields for off-thread rasterization. */
    data class RenderSnapshot(
        val rect: Rect,
        val color: Rgba,
        val text: String,
        val collapsed: Boolean,
        val strokes: List<Stroke>,
        val stickyKind: StickyKind = StickyKind.FOLDABLE,
        val stickyStyle: StickyStyle = StickyStyle.CLASSIC,
        val flowFrame: FlowFrame? = null,
        val flowContentHeight: Double = 0.0,
    ) {
        val effectiveCollapsed: Boolean get() = stickyKind == StickyKind.FOLDABLE && collapsed
        val hasContent: Boolean get() = text.isNotBlank() || strokes.isNotEmpty()
        fun pinRect(): Rect = Rect(rect.left, rect.top, PIN_SIZE, PIN_SIZE)
        fun bounds(): Rect = if (effectiveCollapsed) pinRect() else rect
        fun paintBounds(): Rect = bounds().outset(SHADOW_BLEED)
    }

    /** Captures an atomic, self-contained visual snapshot safe to rasterize on any thread. */
    fun renderSnapshot(): RenderSnapshot {
        val snap = synchronized(this) {
            val effKind = stickyKind
            val effStyle = stickyStyle
            val effCollapsed = effKind == StickyKind.FOLDABLE && collapsedBacking
            val currentStrokes = strokes
            RenderSnapshot(
                rect = rect,
                color = color,
                text = text,
                collapsed = effCollapsed,
                strokes = if (currentStrokes.isEmpty()) emptyList() else currentStrokes.map { Stroke(it) },
                stickyKind = effKind,
                stickyStyle = effStyle,
            )
        }
        if (snap.effectiveCollapsed || snap.text.isEmpty()) return snap
        val textBox = textBoxFor(snap.rect, snap.stickyStyle)
        val laid = resolveFlowLayout(snap.text, textBox.w) ?: return snap
        return snap.copy(flowFrame = laid.first, flowContentHeight = laid.second)
    }

    private fun resolveFlowLayout(sourceText: String, wrapWidth: Double): Pair<FlowFrame, Double>? {
        if (sourceText.isEmpty()) return null
        val m = activeMeasurer() ?: return null
        val safeW = wrapWidth.coerceAtLeast(48.0)
        val widthHalfPx = (safeW * 2.0).roundToInt()
        val rev = revision
        val existing = cachedFlow
        if (existing != null &&
            existing.revision == rev &&
            existing.widthHalfPx == widthHalfPx &&
            existing.measurer === m &&
            existing.text == sourceText
        ) {
            return existing.frame to existing.contentHeight
        }
        val (frame, height) = layoutMarkdownFlow(sourceText, safeW, m)
        cachedFlow = CachedFlowLayout(sourceText, widthHalfPx, rev, m, frame, height)
        return frame to height
    }

    /** Monotonically bumped on visual state mutations so GL texture caches re-rasterize promptly. */
    @Volatile
    var revision: Int = 0
        private set

    fun bumpRevision() {
        cachedFlow = null
        revision++
    }

    /** True when the note contains any typed text or attached handwriting. */
    val hasContent: Boolean get() = text.isNotBlank() || strokes.isNotEmpty()

    /** The compact pin/dot rectangle when collapsed, anchored at the card's top-left. */
    fun pinRect(): Rect = Rect(rect.left, rect.top, PIN_SIZE, PIN_SIZE)

    /** The header strip at the top of the expanded card (offset below any top ornament). */
    fun headerRect(): Rect = headerRectFor(rect, stickyStyle)

    /** The writable body region below the header bar and clear of bottom ornaments. */
    fun bodyRect(): Rect = bodyRectFor(rect, stickyStyle)

    /** Top-right button inside the header that collapses a [StickyKind.FOLDABLE] card to a pin. */
    fun collapseButtonRect(): Rect {
        val hdr = headerRect()
        val btn = min(BUTTON_SIZE, hdr.h - 4.0).coerceAtLeast(20.0)
        val pad = (hdr.h - btn) / 2.0
        return Rect(hdr.right - pad - btn, hdr.top + pad, btn, btn)
    }

    /**
     * Edit-text/style/color button inside the header:
     * - For [StickyKind.FOLDABLE]: immediately left of the collapse button.
     * - For [StickyKind.FIXED]: takes the top-right corner cleanly (no collapse button).
     */
    fun editButtonRect(): Rect {
        val hdr = headerRect()
        val btn = min(BUTTON_SIZE, hdr.h - 4.0).coerceAtLeast(20.0)
        val pad = (hdr.h - btn) / 2.0
        return if (stickyKind == StickyKind.FIXED) {
            Rect(hdr.right - pad - btn, hdr.top + pad, btn, btn)
        } else {
            val col = collapseButtonRect()
            Rect(col.left - BUTTON_GAP - col.w, col.top, col.w, col.h)
        }
    }

    /** Left header drag-handle region (`hdr.left` to `editButtonRect().left - 6.0`, height `hdr.h`). */
    fun dragGripRect(): Rect {
        val hdr = headerRect()
        val maxRight = (editButtonRect().left - 6.0).coerceAtMost(hdr.right)
        val w = (maxRight - hdr.left).coerceAtLeast(24.0).coerceAtMost(hdr.w)
        return Rect(hdr.left, hdr.top, w, hdr.h)
    }

    /** True when [p] hits the collapsed pin/dot (never true for [StickyKind.FIXED]). */
    fun hitPin(p: Pt, reach: Double = 10.0): Boolean =
        stickyKind == StickyKind.FOLDABLE && collapsed && pinRect().outset(reach).contains(p)

    /** True when [p] hits the expanded card's collapse button (never true for [StickyKind.FIXED]). */
    fun hitCollapseButton(p: Pt, reach: Double = 8.0): Boolean =
        stickyKind == StickyKind.FOLDABLE && !collapsed && collapseButtonRect().outset(reach).contains(p)

    /** True when [p] hits the expanded card's edit-text/style/color button. */
    fun hitEditButton(p: Pt, reach: Double = 8.0): Boolean =
        !collapsed && editButtonRect().outset(reach).contains(p)

    /** True when [p] hits the expanded card's always-active left header drag grip. */
    fun hitDragGrip(p: Pt, reach: Double = 8.0): Boolean =
        !collapsed &&
            !hitCollapseButton(p, reach) &&
            !hitEditButton(p, reach) &&
            dragGripRect().outset(reach).contains(p)

    override fun bounds(): Rect = if (collapsed) pinRect() else rect

    override fun paintBounds(): Rect = bounds().outset(SHADOW_BLEED)

    override fun translate(dx: Double, dy: Double) {
        if (dx == 0.0 && dy == 0.0) return
        synchronized(this) {
            rect = Rect(rect.left + dx, rect.top + dy, rect.w, rect.h)
            for (s in strokes) s.translate(dx, dy)
        }
    }

    override fun contains(p: Pt): Boolean = bounds().contains(p)

    override fun centroid(): Pt = bounds().center

    override fun intersectsCircle(cx: Double, cy: Double, radius: Double): Boolean =
        bounds().outset(radius).contains(Pt(cx, cy))

    override fun snapshotGeometry(): GeometrySnapshot = synchronized(this) {
        StickySnapshot(rect, strokes.map { it.snapshotGeometry() })
    }

    override fun restoreGeometry(snap: GeometrySnapshot) {
        if (snap !is StickySnapshot) return
        synchronized(this) {
            val old = rect
            rect = snap.rect
            val cur = strokes
            val count = min(cur.size, snap.strokeSnaps.size)
            for (i in 0 until count) {
                cur[i].restoreGeometry(snap.strokeSnaps[i])
            }
            if (old.w != rect.w || old.h != rect.h) {
                cachedFlow = null
                revision++
            }
        }
    }

    override fun applyTransform(t: Affine) {
        synchronized(this) {
            val old = rect
            val tl = t.apply(old.topLeft)
            if (collapsed) {
                // Never resize a collapsed sticky note (e.g. inside a multi-select transform);
                // only follow the group's anchor translation so its expanded card stays intact.
                val dx = tl.x - old.left
                val dy = tl.y - old.top
                if (dx != 0.0 || dy != 0.0) {
                    rect = Rect(old.left + dx, old.top + dy, old.w, old.h)
                    for (s in strokes) s.translate(dx, dy)
                }
                return
            }
            val br = t.apply(Pt(old.right, old.bottom))
            var newLeft = min(tl.x, br.x)
            var newRight = max(tl.x, br.x)
            var newTop = min(tl.y, br.y)
            var newBottom = max(tl.y, br.y)
            if (newRight - newLeft < MIN_WIDTH) {
                if (abs(newRight - old.right) <= abs(newLeft - old.left)) {
                    newLeft = newRight - MIN_WIDTH
                } else {
                    newRight = newLeft + MIN_WIDTH
                }
            }
            if (newBottom - newTop < MIN_HEIGHT) {
                if (abs(newBottom - old.bottom) <= abs(newTop - old.top)) {
                    newTop = newBottom - MIN_HEIGHT
                } else {
                    newBottom = newTop + MIN_HEIGHT
                }
            }
            val next = Rect(newLeft, newTop, newRight - newLeft, newBottom - newTop)
            val dx = next.left - old.left
            val dy = next.top - old.top
            rect = next
            if (dx != 0.0 || dy != 0.0) {
                // Keep attached handwriting strokes anchored to the card without stretching/distorting them.
                for (s in strokes) s.translate(dx, dy)
            }
            if (old.w != next.w || old.h != next.h) {
                cachedFlow = null
                revision++
            }
        }
    }

    override fun geometry(): GeoHandle = RectHandle(rect)

    override fun setGeometry(handle: GeoHandle) {
        if (handle !is RectHandle) return
        synchronized(this) {
            val old = rect
            val next = clampRect(handle.rect)
            val dx = next.left - old.left
            val dy = next.top - old.top
            rect = next
            if (dx != 0.0 || dy != 0.0) {
                for (s in strokes) s.translate(dx, dy)
            }
            if (old.w != next.w || old.h != next.h) {
                cachedFlow = null
                revision++
            }
        }
    }

    fun copy(): StickyNoteItem = synchronized(this) {
        StickyNoteItem(
            rect = rect,
            color = color,
            text = text,
            collapsed = collapsed,
            strokes = strokes.map { Stroke(it) },
            stickyKind = stickyKind,
            stickyStyle = stickyStyle,
            measurer = localMeasurer,
        ).also {
            it.locked = locked
            it.group = group
            it.sync = sync
        }
    }

    override fun paint(r: Renderer) {
        paintWithElevation(r, elevated = false)
    }

    /** Paints the sticky note with optional lifted-paper drop shadow offset during live drags. */
    fun paintWithElevation(r: Renderer, elevated: Boolean) {
        val snap = synchronized(this) {
            val effKind = stickyKind
            RenderSnapshot(
                rect = rect,
                color = color,
                text = text,
                collapsed = effKind == StickyKind.FOLDABLE && collapsedBacking,
                strokes = strokes,
                stickyKind = effKind,
                stickyStyle = stickyStyle,
            )
        }
        val enriched = if (!snap.effectiveCollapsed && snap.text.isNotEmpty()) {
            val textBox = textBoxFor(snap.rect, snap.stickyStyle)
            val laid = resolveFlowLayout(snap.text, textBox.w)
            if (laid != null) snap.copy(flowFrame = laid.first, flowContentHeight = laid.second) else snap
        } else {
            snap
        }
        paintSnapshot(r, enriched, elevated = elevated)
    }

    /**
     * Paints the sticky note translated so its [paintBounds] top-left lands at `(0, 0)`,
     * used by the OpenGL [com.xnotes.gl.TextureCache] rasterizer.
     */
    fun paintAtLocalOrigin(r: Renderer) {
        paintSnapshotAtLocalOrigin(r, renderSnapshot())
    }

    /** Paints a pre-captured [RenderSnapshot] translated so `snap.paintBounds()` top-left lands at `(0, 0)`. */
    fun paintSnapshotAtLocalOrigin(r: Renderer, snap: RenderSnapshot) {
        val pb = snap.paintBounds()
        r.withSave {
            r.translate(-pb.left, -pb.top)
            paintSnapshot(r, snap, elevated = false)
        }
    }

    private fun paintSnapshot(r: Renderer, snap: RenderSnapshot, elevated: Boolean) {
        val c = snap.color.withAlpha(255)
        val border = accentColor(c)
        if (snap.effectiveCollapsed) {
            paintCollapsedPin(r, snap, c, border, elevated)
        } else {
            paintExpandedCard(r, snap, c, border, elevated)
        }
    }

    private fun paintCollapsedPin(r: Renderer, snap: RenderSnapshot, fill: Rgba, border: Rgba, elevated: Boolean) {
        val pr = snap.pinRect()
        val center = pr.center
        val radius = pr.w / 2.0 - 1.5
        val dy1 = if (elevated) 5.2 else 2.4
        val dy2 = if (elevated) 2.8 else 1.2
        val dx1 = if (elevated) 1.4 else 0.0
        // Layered soft shadow
        r.fillCircle(Pt(center.x + dx1, center.y + dy1), radius + if (elevated) 1.6 else 0.7, Rgba(0, 0, 0, if (elevated) 22 else 18))
        r.fillCircle(Pt(center.x + dx1 * 0.5, center.y + dy2), radius + 0.2, Rgba(0, 0, 0, if (elevated) 32 else 26))
        // Main colored pin circle + crisp accent ring + subtle top sheen
        r.fillCircle(center, radius, fill)
        r.fillCircle(Pt(center.x - radius * 0.24, center.y - radius * 0.28), radius * 0.42, Rgba(255, 255, 255, 64))
        r.strokeEllipse(center, radius, radius, Pen(border, width = 2.0, cosmetic = false))
        // Inner crisp mini-note glyph (three horizontal lines)
        val lineW = radius * 0.84
        val linePen = Pen(INK_COLOR.withAlpha(200), width = 1.6, cosmetic = false)
        r.strokePolyline(
            listOf(Pt(center.x - lineW / 2.0, center.y - 3.6), Pt(center.x + lineW / 2.0, center.y - 3.6)),
            linePen,
        )
        r.strokePolyline(
            listOf(Pt(center.x - lineW / 2.0, center.y + 0.4), Pt(center.x + lineW / 2.0, center.y + 0.4)),
            linePen,
        )
        r.strokePolyline(
            listOf(Pt(center.x - lineW / 2.0, center.y + 4.4), Pt(center.x + lineW * 0.16, center.y + 4.4)),
            linePen,
        )
        // Small content indicator dot when the note has text or ink
        if (snap.hasContent) {
            val badgeCenter = Pt(pr.right - 5.5, pr.bottom - 5.5)
            r.fillCircle(badgeCenter, 4.6, border)
            r.strokeEllipse(badgeCenter, 4.6, 4.6, Pen(Rgba(255, 255, 255, 238), width = 1.25, cosmetic = false))
        }
    }

    private fun paintExpandedCard(r: Renderer, snap: RenderSnapshot, fill: Rgba, border: Rgba, elevated: Boolean) {
        val card = snap.rect
        val style = snap.stickyStyle
        val isFoldable = snap.stickyKind == StickyKind.FOLDABLE
        val outline = cardOutlinePolygon(card, style)

        // Two-layer soft elevation shadow (shifted smoothly when lifted during drag, strictly within SHADOW_BLEED)
        val sDx1 = if (elevated) 2.2 else 0.8
        val sDy1 = if (elevated) 6.8 else 3.2
        val sDx2 = if (elevated) 1.2 else 0.4
        val sDy2 = if (elevated) 3.6 else 1.5
        val a1 = if (elevated) 22 else 15
        val a2 = if (elevated) 30 else 21
        r.fillPolygon(outline.map { Pt(it.x + sDx1, it.y + sDy1) }, Rgba(0, 0, 0, a1))
        r.fillPolygon(outline.map { Pt(it.x + sDx2, it.y + sDy2) }, Rgba(0, 0, 0, a2))

        // Main card fill
        r.fillPolygon(outline, fill)

        // Header & style background decorations clipped cleanly inside the card outline
        val hdr = headerRectFor(card, style)
        val body = bodyRectFor(card, style)
        r.withSave {
            r.clipPolygon(outline)
            paintStyleBackdrop(r, card, hdr, body, style, fill, border)
        }

        // Crisp card border
        val borderWidth = if (style == StickyStyle.MINIMAL) 1.25 else 1.55
        val borderColor = if (style == StickyStyle.MINIMAL) border.withAlpha(180) else border
        r.strokePolygon(outline, Pen(borderColor, width = borderWidth, cosmetic = false))

        // Over-edge style ornaments (page curl fold, washi tape strip, spiral wire rings)
        paintStyleForegroundOrnaments(r, card, style, fill, border)

        // Header interactive controls (edit button + optional collapse button + drag grip)
        paintHeaderControls(r, hdr, fill, border, isFoldable, style)

        // Body content: Markdown + LaTeX flow + attached handwriting strokes, clipped cleanly inside body
        r.withSave {
            val clipBox = body.outset(-1.5)
            r.clipPolygon(
                listOf(
                    clipBox.topLeft,
                    Pt(clipBox.right, clipBox.top),
                    Pt(clipBox.right, clipBox.bottom),
                    Pt(clipBox.left, clipBox.bottom),
                ),
            )
            if (snap.text.isNotEmpty()) {
                val textBox = textBoxFor(card, style)
                val frame = snap.flowFrame
                if (frame != null) {
                    r.withSave {
                        r.translate(textBox.left, textBox.top)
                        FlowPainter.paintPage(
                            r,
                            frame,
                            0,
                            Rect(0.0, 0.0, textBox.w, max(textBox.h, snap.flowContentHeight)),
                            marks = false,
                        )
                    }
                } else {
                    // Fallback only if no TextMeasurer was bound (e.g., headless unit test without measurer)
                    val rtl = isParagraphRtl(snap.text)
                    r.drawText(
                        text = snap.text,
                        rect = textBox,
                        font = FontSpec(TEXT_SIZE_PT, FontFace.SANS),
                        color = INK_COLOR,
                        flags = TextFlags(wordWrap = true, alignLeft = !rtl, alignTop = true),
                    )
                }
            }
            for (s in snap.strokes) {
                s.paint(r)
            }
        }
    }

    private fun paintHeaderControls(
        r: Renderer,
        hdr: Rect,
        fill: Rgba,
        border: Rgba,
        isFoldable: Boolean,
        style: StickyStyle,
    ) {
        val btn = min(BUTTON_SIZE, hdr.h - 4.0).coerceAtLeast(20.0)
        val pad = (hdr.h - btn) / 2.0
        val btnFill = Rgba(255, 255, 255, if (style == StickyStyle.MINIMAL) 215 else 192)
        val btnBorderPen = Pen(border.withAlpha(210), width = 1.25, cosmetic = false)

        val editBtn: Rect
        if (isFoldable) {
            val colBtn = Rect(hdr.right - pad - btn, hdr.top + pad, btn, btn)
            r.fillCircle(colBtn.center, colBtn.w / 2.0, btnFill)
            r.strokeEllipse(colBtn.center, colBtn.w / 2.0, colBtn.h / 2.0, btnBorderPen)
            paintCollapseGlyph(r, colBtn.center, colBtn.w)
            editBtn = Rect(colBtn.left - BUTTON_GAP - colBtn.w, colBtn.top, colBtn.w, colBtn.h)
        } else {
            editBtn = Rect(hdr.right - pad - btn, hdr.top + pad, btn, btn)
        }

        val leftAnchorX = hdr.left + 14.0
        if (editBtn.left > leftAnchorX + 12.0) {
            r.fillCircle(editBtn.center, editBtn.w / 2.0, btnFill)
            r.strokeEllipse(editBtn.center, editBtn.w / 2.0, editBtn.h / 2.0, btnBorderPen)
            paintPencilGlyph(r, editBtn.center, editBtn.w)
        }

        // Left drag grip: Foldable shows pin head + ⋮⋮ grip dots; Fixed shows clean ⋮⋮ grip dots alone
        var gripCol1 = hdr.left + 13.0
        if (isFoldable) {
            val pinDot = Pt(leftAnchorX, hdr.centerY)
            r.fillCircle(Pt(pinDot.x, pinDot.y + 0.8), 4.7, Rgba(0, 0, 0, 26))
            r.fillCircle(pinDot, 4.6, border)
            r.fillCircle(Pt(pinDot.x - 1.3, pinDot.y - 1.3), 1.35, Rgba(255, 255, 255, 185))
            gripCol1 = pinDot.x + 12.5
        }
        val gripCol2 = gripCol1 + 5.6
        if (editBtn.left > gripCol2 + 8.0 && hdr.h >= 20.0) {
            val dotColor = gripDotColor(fill)
            val rowStep = min(5.2, hdr.h * 0.17)
            for (gx in doubleArrayOf(gripCol1, gripCol2)) {
                for (ry in intArrayOf(-1, 0, 1)) {
                    r.fillCircle(Pt(gx, hdr.centerY + ry * rowStep), 1.45, dotColor)
                }
            }
        }
    }

    /** Draws a crisp tilted Pencil glyph inside the circular header edit button. */
    private fun paintPencilGlyph(r: Renderer, center: Pt, btnW: Double) {
        val cx = center.x
        val cy = center.y
        val u = btnW * 0.23
        val t = btnW * 0.082
        val dX = 0.70710678
        val dY = -0.70710678
        val nX = 0.70710678
        val nY = 0.70710678

        val tip = Pt(cx - u * 1.04, cy + u * 1.04)
        val baseCenter = Pt(tip.x + dX * (u * 0.76), tip.y + dY * (u * 0.76))
        val topCenter = Pt(cx + u * 0.94, cy - u * 0.94)
        val collarCenter = Pt(topCenter.x - dX * (u * 0.46), topCenter.y - dY * (u * 0.46))

        val baseA = Pt(baseCenter.x - nX * t, baseCenter.y - nY * t)
        val baseB = Pt(baseCenter.x + nX * t, baseCenter.y + nY * t)
        val topA = Pt(topCenter.x - nX * t, topCenter.y - nY * t)
        val topB = Pt(topCenter.x + nX * t, topCenter.y + nY * t)
        val collarA = Pt(collarCenter.x - nX * t, collarCenter.y - nY * t)
        val collarB = Pt(collarCenter.x + nX * t, collarCenter.y + nY * t)

        val pen = Pen(INK_COLOR.withAlpha(232), width = 1.4, cosmetic = false)
        r.strokePolygon(listOf(tip, baseA, topA, topB, baseB), pen)
        r.strokePolyline(listOf(baseA, baseB), Pen(INK_COLOR.withAlpha(175), width = 1.1, cosmetic = false))
        r.strokePolyline(listOf(collarA, collarB), Pen(INK_COLOR.withAlpha(195), width = 1.2, cosmetic = false))
    }

    /** Draws two inward-pointing diagonal arrows inside the circular header collapse-to-pin button. */
    private fun paintCollapseGlyph(r: Renderer, center: Pt, btnW: Double) {
        val cx = center.x
        val cy = center.y
        val s = btnW * 0.255
        val inner = s * 0.22
        val wing = s * 0.74
        val pen = Pen(INK_COLOR.withAlpha(232), width = 1.5, cosmetic = false)

        // Top-right arrow pointing down-left toward center
        r.strokePolyline(listOf(Pt(cx + s, cy - s), Pt(cx + inner, cy - inner)), pen)
        r.strokePolyline(
            listOf(Pt(cx + inner, cy - wing), Pt(cx + inner, cy - inner), Pt(cx + wing, cy - inner)),
            pen,
        )
        // Bottom-left arrow pointing up-right toward center
        r.strokePolyline(listOf(Pt(cx - s, cy + s), Pt(cx - inner, cy + inner)), pen)
        r.strokePolyline(
            listOf(Pt(cx - inner, cy + wing), Pt(cx - inner, cy + inner), Pt(cx - wing, cy + inner)),
            pen,
        )
    }

    companion object {
        const val KIND = "sticky"
        const val DEFAULT_WIDTH = 270.0
        const val DEFAULT_HEIGHT = 228.0
        const val MIN_WIDTH = 152.0
        const val MIN_HEIGHT = 118.0
        const val PIN_SIZE = 40.0
        const val HEADER_HEIGHT = 38.0
        const val BUTTON_SIZE = 28.0
        const val BUTTON_GAP = 7.0
        const val CORNER_RADIUS = 12.0
        const val MINIMAL_CORNER_RADIUS = 18.0
        /** Generous bleed covering lifted shadows, washi tape top strip, and spiral wire rings. */
        const val SHADOW_BLEED = 12.0
        const val TEXT_PAD_X = 14.0
        const val TEXT_PAD_Y = 10.0
        const val TEXT_SIZE_PT = 13.5

        private const val CURL_SIZE = 18.0
        private const val TORN_TEETH_HEIGHT = 6.5
        private const val SPIRAL_TOP_BAND = 12.0
        private const val TAPE_TOP_BAND = 6.0
        private const val INDEX_TOP_BAND = 7.0

        val INK_COLOR = Rgba(28, 28, 30, 255)

        val COLOR_YELLOW = Rgba(255, 243, 176, 255)
        val COLOR_MINT = Rgba(200, 244, 218, 255)
        val COLOR_PINK = Rgba(255, 212, 229, 255)
        val COLOR_BLUE = Rgba(202, 232, 255, 255)
        val COLOR_LAVENDER = Rgba(226, 210, 255, 255)
        val COLOR_PEACH = Rgba(255, 224, 194, 255)

        val DEFAULT_COLOR = COLOR_YELLOW

        /** Legacy default palette (kept for compatibility with existing callers/tests). */
        val PALETTE = listOf(COLOR_YELLOW, COLOR_MINT, COLOR_PINK, COLOR_BLUE, COLOR_LAVENDER)

        /** Shared platform [TextMeasurer] installed by the Android host so Markdown+Math renders everywhere. */
        @Volatile
        var defaultTextMeasurer: TextMeasurer? = null

        private val STYLE_PALETTES: Map<StickyStyle, List<Rgba>> = mapOf(
            StickyStyle.CLASSIC to listOf(
                COLOR_YELLOW, COLOR_MINT, COLOR_PINK, COLOR_BLUE, COLOR_LAVENDER, COLOR_PEACH,
            ),
            StickyStyle.TAPE to listOf(
                Rgba(253, 246, 227, 255), // Warm cream
                Rgba(223, 242, 226, 255), // Soft sage
                Rgba(252, 225, 232, 255), // Dusty rose
                Rgba(219, 236, 252, 255), // Mist blue
                Rgba(236, 226, 252, 255), // Pale lilac
                Rgba(249, 233, 212, 255), // Warm sand
            ),
            StickyStyle.LINED to listOf(
                Rgba(255, 248, 198, 255), // Legal pad yellow
                Rgba(252, 251, 247, 255), // Crisp ivory
                Rgba(226, 242, 255, 255), // Ice notebook
                Rgba(224, 247, 233, 255), // Mint pad
                Rgba(255, 232, 240, 255), // Blush pad
                Rgba(241, 233, 255, 255), // Lilac pad
            ),
            StickyStyle.GRID to listOf(
                Rgba(248, 250, 252, 255), // Architect white
                Rgba(224, 240, 255, 255), // Blueprint tint
                Rgba(223, 246, 236, 255), // Drafting mint
                Rgba(255, 248, 214, 255), // Graph butter
                Rgba(253, 234, 238, 255), // Studio rose
                Rgba(238, 232, 254, 255), // Graph violet
            ),
            StickyStyle.DOTTED to listOf(
                Rgba(253, 251, 244, 255), // Bullet journal ivory
                Rgba(246, 239, 226, 255), // Warm oat
                Rgba(225, 243, 232, 255), // Soft sage
                Rgba(224, 238, 252, 255), // Cloud blue
                Rgba(252, 232, 238, 255), // Blush pearl
                Rgba(235, 227, 252, 255), // Lavender dot
            ),
            StickyStyle.INDEX_CARD to listOf(
                Rgba(255, 255, 255, 255), // Classic index white
                Rgba(255, 250, 232, 255), // Cream index
                Rgba(232, 244, 255, 255), // Sky index
                Rgba(230, 248, 236, 255), // Mint index
                Rgba(255, 239, 226, 255), // Peach index
                Rgba(255, 234, 242, 255), // Rose index
            ),
            StickyStyle.TORN to listOf(
                Rgba(254, 247, 222, 255), // Parchment butter
                Rgba(253, 239, 216, 255), // Warm kraft cream
                Rgba(255, 225, 232, 255), // Soft coral pink
                Rgba(218, 244, 228, 255), // Eucalyptus mint
                Rgba(218, 236, 254, 255), // Powder blue
                Rgba(233, 223, 254, 255), // Lavender mist
            ),
            StickyStyle.SPIRAL to listOf(
                Rgba(253, 252, 248, 255), // Spiral white
                Rgba(255, 247, 206, 255), // Butter spiral
                Rgba(225, 240, 255, 255), // Sky spiral
                Rgba(222, 246, 232, 255), // Fresh mint
                Rgba(255, 234, 220, 255), // Peach spiral
                Rgba(237, 228, 255, 255), // Lilac spiral
            ),
            StickyStyle.MINIMAL to listOf(
                Rgba(250, 250, 252, 255), // Clean alabaster
                Rgba(235, 241, 248, 255), // Calm slate tint
                Rgba(229, 244, 236, 255), // Calm sage
                Rgba(230, 241, 255, 255), // Pale sky
                Rgba(252, 236, 241, 255), // Soft blush
                Rgba(245, 240, 232, 255), // Warm stone
            ),
        )

        /** Returns the 6-shade curated pastel palette for [style]. */
        fun paletteFor(style: StickyStyle): List<Rgba> =
            STYLE_PALETTES[style] ?: STYLE_PALETTES.getValue(StickyStyle.CLASSIC)

        /** Default colour for [style] (the first swatch of its curated palette). */
        fun defaultColorFor(style: StickyStyle): Rgba = paletteFor(style).first()

        /** Harmonious soft lavender/cool-pastel tint for Quick Ask AI notes matching [style]. */
        fun aiTintFor(style: StickyStyle): Rgba {
            val palette = paletteFor(style)
            return when (style) {
                StickyStyle.CLASSIC -> COLOR_LAVENDER
                StickyStyle.TAPE -> palette.getOrElse(4) { COLOR_LAVENDER }      // Pale lilac
                StickyStyle.LINED -> palette.getOrElse(5) { COLOR_LAVENDER }     // Lilac pad
                StickyStyle.GRID -> palette.getOrElse(5) { COLOR_LAVENDER }      // Graph violet
                StickyStyle.DOTTED -> palette.getOrElse(5) { COLOR_LAVENDER }    // Lavender dot
                StickyStyle.INDEX_CARD -> palette.getOrElse(2) { COLOR_LAVENDER }// Sky index
                StickyStyle.TORN -> palette.getOrElse(5) { COLOR_LAVENDER }      // Lavender mist
                StickyStyle.SPIRAL -> palette.getOrElse(5) { COLOR_LAVENDER }    // Lilac spiral
                StickyStyle.MINIMAL -> palette.getOrElse(3) { COLOR_LAVENDER }   // Pale sky
            }
        }

        fun clampRect(r: Rect): Rect = Rect(
            r.left,
            r.top,
            max(MIN_WIDTH, r.w),
            max(MIN_HEIGHT, r.h),
        )

        /** Extra top offset inside the card before the header begins, keeping top ornaments clear. */
        fun topOrnamentInset(style: StickyStyle): Double = when (style) {
            StickyStyle.SPIRAL -> SPIRAL_TOP_BAND
            StickyStyle.TAPE -> TAPE_TOP_BAND
            StickyStyle.INDEX_CARD -> INDEX_TOP_BAND
            else -> 0.0
        }

        /** Extra bottom padding inside the body so text never collides with curls or torn edges. */
        fun bottomOrnamentInset(style: StickyStyle): Double = when (style) {
            StickyStyle.CLASSIC -> CURL_SIZE * 0.72
            StickyStyle.TORN -> TORN_TEETH_HEIGHT + 4.0
            else -> 0.0
        }

        /** Extra left text inset for styles with a margin rule (e.g., [StickyStyle.LINED]). */
        fun leftTextInset(style: StickyStyle): Double = when (style) {
            StickyStyle.LINED -> 26.0
            else -> TEXT_PAD_X
        }

        fun headerRectFor(card: Rect, style: StickyStyle): Rect {
            val topOff = min(topOrnamentInset(style), card.h * 0.16)
            val h = min(HEADER_HEIGHT, (card.h - topOff) * 0.36).coerceAtLeast(24.0)
            return Rect(card.left, card.top + topOff, card.w, h)
        }

        fun bodyRectFor(card: Rect, style: StickyStyle): Rect {
            val hdr = headerRectFor(card, style)
            val bot = min(bottomOrnamentInset(style), card.h * 0.18)
            return Rect(card.left, hdr.bottom, card.w, max(12.0, card.bottom - bot - hdr.bottom))
        }

        fun textBoxFor(card: Rect, style: StickyStyle): Rect {
            val body = bodyRectFor(card, style)
            val padL = leftTextInset(style)
            val padR = TEXT_PAD_X
            val padT = TEXT_PAD_Y
            val padB = TEXT_PAD_Y
            return Rect(
                body.left + padL,
                body.top + padT,
                max(20.0, body.w - padL - padR),
                max(12.0, body.h - padT - padB),
            )
        }

        /**
         * Measures the exact card height required to display [markdown] inside a sticky note of
         * [cardWidth] and [style], using the real [FlowLayout] + [MathRendering] pipeline.
         */
        fun measureRequiredCardHeight(
            markdown: String,
            cardWidth: Double,
            style: StickyStyle = StickyStyle.CLASSIC,
            measurer: TextMeasurer? = defaultTextMeasurer,
        ): Double {
            val safeW = cardWidth.coerceAtLeast(MIN_WIDTH)
            val topChrome = topOrnamentInset(style) + HEADER_HEIGHT
            val botChrome = bottomOrnamentInset(style)
            val padL = leftTextInset(style)
            val wrapW = (safeW - padL - TEXT_PAD_X).coerceAtLeast(48.0)
            val contentH = if (markdown.isBlank()) {
                TEXT_SIZE_PT * 2.0
            } else if (measurer != null) {
                layoutMarkdownFlow(markdown, wrapW, measurer).second
            } else {
                // Fallback estimate only if no TextMeasurer is available
                val charsPerLine = (wrapW / (TEXT_SIZE_PT * 0.55)).toInt().coerceAtLeast(12)
                val lines = markdown.lines().sumOf { line ->
                    if (line.isBlank()) 1 else ((line.length + charsPerLine - 1) / charsPerLine).coerceAtLeast(1)
                }
                lines * TEXT_SIZE_PT * 1.48
            }
            return max(MIN_HEIGHT, topChrome + TEXT_PAD_Y * 2.0 + contentH + botChrome + 8.0)
        }

        /**
         * Parses [markdown] into a styled [TextFlow] with normalized LaTeX math and per-paragraph
         * RTL/LTR alignment (ignoring inline `$...$` formulas when deciding paragraph direction),
         * then lays it out at [wrapWidth] via [FlowLayout].
         */
        fun layoutMarkdownFlow(
            markdown: String,
            wrapWidth: Double,
            measurer: TextMeasurer,
        ): Pair<FlowFrame, Double> {
            val normalized = MarkdownMathNormalizer.normalizeAiMarkdownMath(markdown)
            val parsed = MarkdownParser.parse(normalized)
            val flow = TextItem.boxFlow(rgba = INK_COLOR, pointSize = TEXT_SIZE_PT, face = FontFace.SANS)
            val docRtl = isParagraphRtl(normalized)
            if (parsed.isNotEmpty()) {
                for (p in parsed) {
                    p.align = paragraphAlignFor(p, docRtl)
                }
                flow.paragraphs.addAll(parsed)
            } else {
                flow.paragraphs.add(Paragraph())
            }
            val host = measurer as? BoxTextHost
            val fl = FlowLayout(measurer, host?.math)
            val safeW = wrapWidth.coerceAtLeast(48.0)
            val frame = fl.layout(flow, listOf(PageBox(safeW, 100_000.0)), LAYOUT_DPI)
            val h = frame.lastLineEnd()?.second ?: fl.defaultSlotHeight(flow)
            return frame to h
        }

        private const val LAYOUT_DPI = 150

        private val MATH_SPAN_RE = Regex("\\$\\$[\\s\\S]*?\\$\\$|\\$(?!\\s)([^$\\n]+?)(?<!\\s)\\$")

        private fun isRtlStrongChar(ch: Char): Boolean {
            val code = ch.code
            return code in 0x0600..0x06FF ||
                code in 0x0750..0x077F ||
                code in 0x08A0..0x08FF ||
                code in 0xFB50..0xFDFF ||
                code in 0xFE70..0xFEFF ||
                code in 0x0590..0x05FF
        }

        private fun isLtrStrongChar(ch: Char): Boolean {
            val code = ch.code
            return (ch in 'A'..'Z') || (ch in 'a'..'z') || (code in 0x00C0..0x024F)
        }

        /**
         * Determines paragraph direction using the Unicode Bidi first-strong-character rule outside
         * LaTeX math spans (`$...$`, `$$...$$`):
         * - If the paragraph starts directly with a strong RTL char (Arabic/Hebrew) -> `true`.
         * - If it starts directly with a strong LTR char -> `false`.
         * - If it starts with a digit, bullet, symbol, punctuation, or stripped math formula ->
         *   uses the first strong char if RTL, otherwise falls back to `rtl > 0 && rtl * 3 >= ltr`
         *   so mixed Arabic technical lines (e.g. `"1. Convolution Theorem: حساب التحويل"`) stay RTL.
         */
        fun isParagraphRtl(text: String): Boolean {
            val prose = MATH_SPAN_RE.replace(text, " ").trimStart()
            if (prose.isEmpty()) return false

            var rtl = 0
            var ltr = 0
            var firstStrongRtl: Boolean? = null
            for (ch in prose) {
                when {
                    isRtlStrongChar(ch) -> {
                        rtl++
                        if (firstStrongRtl == null) firstStrongRtl = true
                    }
                    isLtrStrongChar(ch) -> {
                        ltr++
                        if (firstStrongRtl == null) firstStrongRtl = false
                    }
                }
            }
            if (rtl == 0) return false
            if (ltr == 0) return true

            // Strip leading markdown decoration (#, >, *, _, -, +) only to inspect whether prose
            // starts directly with a strong letter vs a digit/symbol/math placeholder.
            val lead = prose.trimStart { it == '#' || it == '>' || it == '*' || it == '_' || it == ' ' || it == '\t' }
            val firstChar = lead.firstOrNull()
            if (firstChar != null && isRtlStrongChar(firstChar)) return true
            if (firstChar != null && isLtrStrongChar(firstChar)) return false

            // Started with a digit, punctuation, bullet, or stripped math formula:
            if (firstStrongRtl == true) return true
            return rtl * 3 >= ltr
        }

        /** Resolves [ParaAlign] for one parsed paragraph: pure display-math centers, Arabic aligns right, English left. */
        internal fun paragraphAlignFor(p: Paragraph, docRtl: Boolean): ParaAlign {
            val hasFormula = p.runs.any { it.style.math }
            val nonFormulaText = p.runs
                .filter { !it.style.math }
                .joinToString("") { it.text }
                .trim()
            if (hasFormula && nonFormulaText.isEmpty()) {
                return ParaAlign.CENTER
            }
            val probe = nonFormulaText.ifEmpty { p.plainText() }
            val hasStrong = probe.any { isRtlStrongChar(it) || isLtrStrongChar(it) }
            if (!hasStrong) return if (docRtl) ParaAlign.RIGHT else ParaAlign.LEFT
            return if (isParagraphRtl(probe)) ParaAlign.RIGHT else ParaAlign.LEFT
        }

        /**
         * Renders a crisp miniature preview of [style] + [kind] + [color] into `(width × height)`
         * using the exact same vector drawing routines as real sticky notes (zero bitmaps!).
         */
        fun paintMiniPreview(
            r: Renderer,
            style: StickyStyle,
            kind: StickyKind,
            color: Rgba,
            width: Double,
            height: Double,
        ) {
            if (width <= 8.0 || height <= 8.0) return
            val padX = width * 0.10
            val padTop = height * (if (style == StickyStyle.TAPE || style == StickyStyle.SPIRAL) 0.16 else 0.11)
            val padBot = height * 0.12
            val card = Rect(padX, padTop, (width - 2.0 * padX).coerceAtLeast(16.0), (height - padTop - padBot).coerceAtLeast(16.0))
            val fill = color.withAlpha(255)
            val border = accentColor(fill)
            val outline = cardOutlinePolygon(card, style, mini = true)

            // Soft preview shadow
            r.fillPolygon(outline.map { Pt(it.x + 0.8, it.y + 2.2) }, Rgba(0, 0, 0, 22))
            r.fillPolygon(outline, fill)

            val miniHdrH = (card.h * 0.24).coerceIn(8.0, 14.0)
            val miniTop = when (style) {
                StickyStyle.SPIRAL -> card.h * 0.11
                StickyStyle.TAPE -> card.h * 0.06
                StickyStyle.INDEX_CARD -> card.h * 0.09
                else -> 0.0
            }
            val hdr = Rect(card.left, card.top + miniTop, card.w, miniHdrH)
            val body = Rect(card.left, hdr.bottom, card.w, max(4.0, card.bottom - hdr.bottom - (if (style == StickyStyle.TORN) 3.5 else 0.0)))

            r.withSave {
                r.clipPolygon(outline)
                paintStyleBackdrop(r, card, hdr, body, style, fill, border, mini = true)
            }
            r.strokePolygon(outline, Pen(if (style == StickyStyle.MINIMAL) border.withAlpha(180) else border, width = 1.2, cosmetic = false))
            paintStyleForegroundOrnaments(r, card, style, fill, border, mini = true)

            // Mini header affordance (pin dot for FOLDABLE, grip dots for both)
            val dotY = hdr.centerY
            if (kind == StickyKind.FOLDABLE) {
                r.fillCircle(Pt(hdr.left + 6.5, dotY), 2.3, border)
                // Tiny collapse indicator on right
                r.fillCircle(Pt(hdr.right - 6.5, dotY), 2.3, Rgba(255, 255, 255, 210))
                r.strokeEllipse(Pt(hdr.right - 6.5, dotY), 2.3, 2.3, Pen(border, width = 0.85, cosmetic = false))
            } else {
                val gc = gripDotColor(fill)
                for (dx in doubleArrayOf(5.5, 8.2)) {
                    for (dy in doubleArrayOf(-1.8, 0.0, 1.8)) {
                        r.fillCircle(Pt(hdr.left + dx, dotY + dy), 0.75, gc)
                    }
                }
            }

            // Placeholder text lines inside body
            val linePen = Pen(INK_COLOR.withAlpha(115), width = 1.25, cosmetic = false)
            val lx0 = body.left + if (style == StickyStyle.LINED) 11.0 else 7.5
            val lx1 = body.right - 7.5
            if (lx1 > lx0 + 6.0 && body.h > 10.0) {
                val y1 = body.top + body.h * 0.30
                val y2 = body.top + body.h * 0.56
                val y3 = body.top + body.h * 0.80
                r.strokePolyline(listOf(Pt(lx0, y1), Pt(lx1, y1)), linePen)
                r.strokePolyline(listOf(Pt(lx0, y2), Pt(lx0 + (lx1 - lx0) * 0.82, y2)), linePen)
                if (body.h > 22.0) {
                    r.strokePolyline(listOf(Pt(lx0, y3), Pt(lx0 + (lx1 - lx0) * 0.55, y3)), linePen)
                }
            }
        }

        private fun cardOutlinePolygon(card: Rect, style: StickyStyle, mini: Boolean = false): List<Pt> {
            val baseCorner = if (style == StickyStyle.MINIMAL) MINIMAL_CORNER_RADIUS else CORNER_RADIUS
            val corner = min(if (mini) baseCorner * 0.55 else baseCorner, min(card.w, card.h) / 4.0)
            return when (style) {
                StickyStyle.CLASSIC -> classicCurledRect(card, corner, if (mini) min(8.5, card.w * 0.2) else min(CURL_SIZE, min(card.w, card.h) * 0.22))
                StickyStyle.TORN -> tornBottomRect(card, corner, if (mini) 3.2 else TORN_TEETH_HEIGHT, if (mini) 6.5 else 13.0)
                else -> TextItem.roundedRect(card, corner)
            }
        }

        /** Rounded card with its bottom-right corner folded diagonally for [StickyStyle.CLASSIC]. */
        private fun classicCurledRect(card: Rect, corner: Double, curl: Double): List<Pt> {
            val r = min(corner, min(card.w, card.h) / 4.0)
            val c = curl.coerceIn(4.0, min(card.w, card.h) * 0.32)
            val pts = ArrayList<Pt>(36)
            // Top-left arc
            addCornerArc(pts, card.left + r, card.top + r, r, Math.PI, 1.5 * Math.PI)
            // Top-right arc
            addCornerArc(pts, card.right - r, card.top + r, r, 1.5 * Math.PI, 2.0 * Math.PI)
            // Bottom-right folded cut
            pts.add(Pt(card.right, card.bottom - c))
            pts.add(Pt(card.right - c, card.bottom))
            // Bottom-left arc
            addCornerArc(pts, card.left + r, card.bottom - r, r, 0.5 * Math.PI, Math.PI)
            return pts
        }

        /** Rounded top card with a gentle zigzag torn bottom edge for [StickyStyle.TORN]. */
        private fun tornBottomRect(card: Rect, corner: Double, toothH: Double, toothStep: Double): List<Pt> {
            val r = min(corner, min(card.w, card.h) / 4.0)
            val pts = ArrayList<Pt>(48)
            addCornerArc(pts, card.left + r, card.top + r, r, Math.PI, 1.5 * Math.PI)
            addCornerArc(pts, card.right - r, card.top + r, r, 1.5 * Math.PI, 2.0 * Math.PI)
            val baseBot = card.bottom - toothH
            val teeth = max(4, (card.w / toothStep).roundToInt())
            val dx = card.w / teeth
            pts.add(Pt(card.right, baseBot))
            for (i in 0 until teeth) {
                val xRight = card.right - i * dx
                val xMid = xRight - dx * 0.5
                val xLeft = card.right - (i + 1) * dx
                val peak = if (i % 2 == 0) toothH else toothH * 0.78
                pts.add(Pt(xMid, baseBot + peak))
                pts.add(Pt(xLeft, baseBot + if (i == teeth - 1) 0.0 else toothH * 0.12))
            }
            return pts
        }

        private fun addCornerArc(out: MutableList<Pt>, cx: Double, cy: Double, r: Double, startRad: Double, endRad: Double) {
            if (r <= 0.25) {
                out.add(Pt(cx, cy))
                return
            }
            val steps = 6
            for (i in 0..steps) {
                val a = startRad + (endRad - startRad) * (i.toDouble() / steps)
                out.add(Pt(cx + cos(a) * r, cy + sin(a) * r))
            }
        }

        /** Paints interior paper rules/grids/dots/headers clipped cleanly inside the card outline. */
        private fun paintStyleBackdrop(
            r: Renderer,
            card: Rect,
            hdr: Rect,
            body: Rect,
            style: StickyStyle,
            fill: Rgba,
            border: Rgba,
            mini: Boolean = false,
        ) {
            val hdrFill = when (style) {
                StickyStyle.MINIMAL -> darken(fill, 0.035)
                StickyStyle.INDEX_CARD -> fill
                else -> headerColor(fill)
            }
            // Top accent band for INDEX_CARD
            if (style == StickyStyle.INDEX_CARD) {
                val bandH = if (mini) max(3.5, card.h * 0.09) else INDEX_TOP_BAND
                r.fillRect(Rect(card.left, card.top, card.w, bandH), border)
            } else {
                r.fillRect(Rect(card.left, card.top, card.w, hdr.bottom - card.top), hdrFill)
            }

            // Header divider
            val divColor = when (style) {
                StickyStyle.INDEX_CARD -> Rgba(214, 76, 82, 185) // Classic crimson index-card rule
                StickyStyle.MINIMAL -> border.withAlpha(75)
                else -> border.withAlpha(125)
            }
            val divWidth = when (style) {
                StickyStyle.INDEX_CARD -> if (mini) 1.0 else 1.45
                StickyStyle.MINIMAL -> 0.85
                else -> 1.05
            }
            r.strokePolyline(listOf(Pt(hdr.left, hdr.bottom), Pt(hdr.right, hdr.bottom)), Pen(divColor, width = divWidth, cosmetic = false))

            // Subtle top highlight sheen on classic/tape/torn cards
            if (!mini && (style == StickyStyle.CLASSIC || style == StickyStyle.TAPE || style == StickyStyle.TORN)) {
                r.strokePolyline(
                    listOf(Pt(card.left + 8.0, card.top + 1.1), Pt(card.right - 8.0, card.top + 1.1)),
                    Pen(Rgba(255, 255, 255, 115), width = 1.0, cosmetic = false),
                )
            }

            // Paper ruling patterns inside the body
            val ruleColor = border.withAlpha(if (mini) 85 else 68)
            val rulePen = Pen(ruleColor, width = if (mini) 0.75 else 0.9, cosmetic = false)
            when (style) {
                StickyStyle.LINED -> {
                    val step = if (mini) 7.5 else 22.0
                    var y = body.top + step
                    while (y < card.bottom - 4.0) {
                        r.strokePolyline(listOf(Pt(card.left, y), Pt(card.right, y)), rulePen)
                        y += step
                    }
                    // Subtle vertical margin rule
                    val mx = card.left + if (mini) 8.5 else 21.0
                    r.strokePolyline(
                        listOf(Pt(mx, hdr.bottom), Pt(mx, card.bottom)),
                        Pen(Rgba(214, 96, 102, if (mini) 125 else 110), width = if (mini) 0.8 else 1.1, cosmetic = false),
                    )
                }
                StickyStyle.INDEX_CARD -> {
                    val step = if (mini) 8.0 else 22.0
                    var y = body.top + step
                    while (y < card.bottom - 4.0) {
                        r.strokePolyline(listOf(Pt(card.left, y), Pt(card.right, y)), Pen(border.withAlpha(56), width = 0.85, cosmetic = false))
                        y += step
                    }
                }
                StickyStyle.GRID -> {
                    val step = if (mini) 7.5 else 18.0
                    var y = body.top + step
                    while (y < card.bottom - 2.0) {
                        r.strokePolyline(listOf(Pt(card.left, y), Pt(card.right, y)), rulePen)
                        y += step
                    }
                    var x = card.left + step
                    while (x < card.right - 2.0) {
                        r.strokePolyline(listOf(Pt(x, hdr.bottom), Pt(x, card.bottom)), rulePen)
                        x += step
                    }
                }
                StickyStyle.DOTTED -> {
                    val step = if (mini) 7.5 else 18.0
                    val dotR = if (mini) 0.75 else 1.15
                    val dotColor = border.withAlpha(if (mini) 115 else 105)
                    var y = body.top + step * 0.75
                    while (y < card.bottom - 4.0) {
                        var x = card.left + step * 0.75
                        while (x < card.right - 4.0) {
                            r.fillCircle(Pt(x, y), dotR, dotColor)
                            x += step
                        }
                        y += step
                    }
                }
                else -> Unit
            }
        }

        /** Paints vector ornaments sitting on/slightly above the card edge (curl fold, washi tape, spiral rings). */
        private fun paintStyleForegroundOrnaments(
            r: Renderer,
            card: Rect,
            style: StickyStyle,
            fill: Rgba,
            border: Rgba,
            mini: Boolean = false,
        ) {
            when (style) {
                StickyStyle.CLASSIC -> {
                    val c = if (mini) min(8.5, card.w * 0.2) else min(CURL_SIZE, min(card.w, card.h) * 0.22)
                    val pTop = Pt(card.right, card.bottom - c)
                    val pLeft = Pt(card.right - c, card.bottom)
                    val pFold = Pt(card.right - c * 0.92, card.bottom - c * 0.92)
                    // Subtle shadow beneath the curled flap
                    r.fillPolygon(
                        listOf(Pt(pFold.x - 1.5, pFold.y + 1.2), pTop, pLeft),
                        Rgba(0, 0, 0, 26),
                    )
                    // Curled triangular flap
                    val flap = listOf(pTop, pFold, pLeft)
                    r.fillPolygon(flap, darken(fill, 0.14))
                    r.strokePolygon(flap, Pen(border.withAlpha(200), width = if (mini) 0.95 else 1.25, cosmetic = false))
                }
                StickyStyle.TAPE -> {
                    val tapeW = (card.w * 0.34).coerceIn(if (mini) 16.0 else 44.0, if (mini) 28.0 else 96.0)
                    val tapeH = if (mini) 6.5 else 15.0
                    val cx = card.centerX
                    val cy = card.top + 1.0
                    val tilt = -0.085 // gentle natural diagonal tilt
                    val co = cos(tilt)
                    val sn = sin(tilt)
                    fun rot(dx: Double, dy: Double) = Pt(cx + dx * co - dy * sn, cy + dx * sn + dy * co)
                    val hw = tapeW / 2.0
                    val hh = tapeH / 2.0
                    val tapePoly = listOf(rot(-hw, -hh), rot(hw, -hh), rot(hw, hh), rot(-hw, hh))
                    val tapeFill = lighten(border, 0.45).withAlpha(148)
                    val tapeEdge = border.withAlpha(135)
                    r.fillPolygon(tapePoly, tapeFill)
                    r.strokePolygon(tapePoly, Pen(tapeEdge, width = if (mini) 0.8 else 1.0, cosmetic = false))
                }
                StickyStyle.SPIRAL -> {
                    val holeR = if (mini) 1.5 else 3.2
                    val step = if (mini) 9.0 else 22.0
                    val count = max(3, ((card.w - (if (mini) 12.0 else 28.0)) / step).toInt())
                    val span = (count - 1) * step
                    val startX = card.centerX - span / 2.0
                    val holeY = card.top + if (mini) 4.2 else 8.8
                    val ringTopY = card.top - if (mini) 3.0 else 6.8
                    val wirePen = Pen(Rgba(72, 76, 86, 230), width = if (mini) 1.2 else 2.1, cosmetic = false)
                    val sheenPen = Pen(Rgba(235, 238, 245, 195), width = if (mini) 0.6 else 0.9, cosmetic = false)
                    for (i in 0 until count) {
                        val x = startX + i * step
                        // Punched hole
                        r.fillCircle(Pt(x, holeY), holeR, Rgba(55, 58, 66, 175))
                        r.fillCircle(Pt(x, holeY), holeR * 0.65, Rgba(255, 255, 255, 210))
                        // Curved metallic wire loop arching over top edge
                        val loop = listOf(
                            Pt(x - holeR * 0.55, holeY),
                            Pt(x - holeR * 0.85, (holeY + ringTopY) * 0.5),
                            Pt(x, ringTopY),
                            Pt(x + holeR * 0.85, (holeY + ringTopY) * 0.5),
                            Pt(x + holeR * 0.45, holeY - holeR * 0.25),
                        )
                        r.strokePolyline(loop, wirePen)
                        r.strokePolyline(listOf(Pt(x - holeR * 0.25, ringTopY + 0.6), Pt(x + holeR * 0.25, ringTopY + 0.6)), sheenPen)
                    }
                }
                else -> Unit
            }
        }

        /** Deeper pastel tint for clear top-header separation. */
        fun headerColor(base: Rgba): Rgba = darken(base, 0.085)

        /** Crisp border & pin accent shade derived from [base]. */
        fun accentColor(base: Rgba): Rgba = darken(base, 0.34)

        /** Subtle grip-dot tint harmonized with [base]. */
        private fun gripDotColor(base: Rgba): Rgba = darken(base, 0.45).withAlpha(185)

        private fun darken(c: Rgba, factor: Double): Rgba {
            val keep = (1.0 - factor).coerceIn(0.0, 1.0)
            return Rgba(
                (c.r * keep).roundToInt().coerceIn(0, 255),
                (c.g * keep).roundToInt().coerceIn(0, 255),
                (c.b * keep).roundToInt().coerceIn(0, 255),
                255,
            )
        }

        private fun lighten(c: Rgba, factor: Double): Rgba {
            val t = factor.coerceIn(0.0, 1.0)
            return Rgba(
                (c.r + (255 - c.r) * t).roundToInt().coerceIn(0, 255),
                (c.g + (255 - c.g) * t).roundToInt().coerceIn(0, 255),
                (c.b + (255 - c.b) * t).roundToInt().coerceIn(0, 255),
                255,
            )
        }
    }
}

private data class StickySnapshot(
    val rect: Rect,
    val strokeSnaps: List<GeometrySnapshot>,
) : GeometrySnapshot
