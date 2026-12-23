package com.xnotes.platform

import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.infinite.CanvasBackground
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.infinite.Waypoint
import com.xnotes.core.model.BoxStyle
import com.xnotes.core.model.CanvasItem
import com.xnotes.core.model.ConnectorEnd
import com.xnotes.core.model.ConnectorItem
import com.xnotes.core.model.Glue
import com.xnotes.core.model.ImageData
import com.xnotes.core.model.ImageItem
import com.xnotes.core.model.Page
import com.xnotes.core.model.PagePattern
import com.xnotes.core.model.PageSize
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.Routing
import com.xnotes.core.model.ShapeItem
import com.xnotes.core.model.ShapeLabel
import com.xnotes.core.model.StickyKind
import com.xnotes.core.model.StickyNoteItem
import com.xnotes.core.model.StickyStyle
import com.xnotes.core.model.TextItem
import com.xnotes.core.model.TextStyle
import com.xnotes.core.pal.FontFace
import com.xnotes.core.pal.TextMeasurer
import com.xnotes.core.shapes.Axis
import com.xnotes.core.shapes.Elbow
import com.xnotes.core.shapes.Head
import com.xnotes.core.shapes.ShapeKind
import com.xnotes.core.text.ListKind
import com.xnotes.core.text.MarkdownMathNormalizer
import com.xnotes.core.text.MarkdownParser
import com.xnotes.core.text.ParaAlign
import com.xnotes.platform.MindMapTreeParser.MindMapNode
import com.xnotes.platform.MindMapTreeParser.StickerTag
import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM-testable Auto-Layout & Native Page / Infinite Canvas Builder for AI Mind Maps
 * and Summary Cards (Idea 6 + Items 1, 24 Phase 2, and 32).
 *
 * Architectural guarantees:
 * 1. Supports BOTH native paged [Page] output (`.pdf` `XnotesPdf` / `.xnote` / insert into note)
 *    AND native [InfiniteDocument] (`.xcanvas`) output with full [TextItem] cards, glued
 *    [ConnectorItem]s, and per-branch [Waypoint]s (`lastView = null` for automatic fit on open).
 * 2. Every card uses `flow.defaultColor = null` so text automatically adapts to both Light and
 *    Dark themes.
 * 3. Default layout (`AUTO` -> `TOP_DOWN`) produces a clean hierarchical top-down tree:
 *    - Wide hero root card (`Depth 0`) centered at the top.
 *    - Automatically numbered (`1.`, `2.`, `3.`, ...) main branches (`Depth 1`) in an aligned
 *      horizontal row with independent non-overlapping column lanes (`subtreeW`) and comfortable
 *      spacing (`TD_BRANCH_GAP`), ordered RTL for Arabic and LTR for English.
 *    - Slimmer detail cards (`Depth 2+`) stacked cleanly under their parent branch with indented
 *      vertical trunk wires (`Routing.ROUNDED`, explicit clean [Elbow] geometry — zero spaghetti).
 *    - `LTR`, `RTL`, and `BILATERAL` horizontal modes remain available for user selection.
 * 4. Guarantees mathematically zero pairwise `bounds()` overlap and places ALL [ConnectorItem]s
 *    BEFORE all [TextItem]s in Z-order (wires strictly behind cards).
 */
object MindMapCanvasBuilder {

    enum class LayoutDirection {
        AUTO,
        TOP_DOWN,
        LTR,
        RTL,
        BILATERAL,
    }

    enum class VisualStyle {
        AUTO,
        MIND_MAP,
        FLOWCHART,
        TIMELINE,
        COMPARISON_BOARD,
    }

    /** Confirmed `ShapeKind.polygonConnections` indices on a box (`TextItem`). */
    const val PORT_TOP = 4
    const val PORT_RIGHT = 5
    const val PORT_BOTTOM = 6
    const val PORT_LEFT = 7

    // Horizontal (LTR / RTL / BILATERAL) card widths & gaps — generous for readability and handwriting notes
    private const val ROOT_WIDTH = 460.0
    private const val BRANCH_WIDTH = 420.0
    private const val SUB_BRANCH_WIDTH = 388.0
    private const val LEAF_WIDTH = 360.0
    private const val H_GAP = 136.0
    private const val V_GAP = 36.0
    private const val TOP_BRANCH_V_GAP = 54.0

    // Hierarchical TOP_DOWN card widths, visual hierarchy & spacious column gaps for handwriting
    private const val TD_ROOT_WIDTH = 560.0
    private const val TD_BRANCH_WIDTH = 420.0
    private const val TD_SUB_WIDTH = 388.0
    private const val TD_LEAF_WIDTH = 360.0
    private const val TD_ROOT_V_GAP = 116.0
    private const val TD_BRANCH_GAP = 128.0
    private const val TD_CHILD_V_GAP = 36.0
    private const val TD_SUB_GROUP_GAP = 48.0
    private const val TD_INDENT = 44.0
    private const val TD_SPINE_OFFSET = 18.0

    private const val POSTER_MARGIN = 112.0
    private const val MIN_POSTER_W = 1400.0
    private const val MIN_POSTER_H = 920.0

    private const val SUMMARY_PAGE_MARGIN = 64.0
    private const val SUMMARY_CARD_GAP = 22.0

    private val ROOT_COLOR = Rgba(59, 108, 212, 255)
    private val LEADING_NUMBER_RE = Regex("^\\s*[\\d\u0660-\u0669]+[.)\\-:]\\s+")

    /** Calm, uplifting, high-contrast harmonious branch colors for both Light and Dark paper. */
    private val BRANCH_PALETTE = listOf(
        Rgba(37, 132, 214, 255),  // Ocean Sky Blue
        Rgba(16, 158, 138, 255),  // Fresh Mint Teal
        Rgba(62, 162, 92, 255),   // Sage Emerald
        Rgba(224, 138, 34, 255),  // Warm Honey Amber
        Rgba(214, 86, 102, 255),  // Soft Coral Rose
        Rgba(134, 92, 206, 255),  // Lavender Violet
        Rgba(58, 128, 168, 255),  // Nordic Steel Blue
        Rgba(196, 94, 152, 255),  // Blossom Berry
    )

    data class BuiltMindMapPage(
        val page: Page,
        val resolvedDirection: LayoutDirection,
        val cards: List<TextItem>,
        val connectors: List<ConnectorItem>,
        val stickers: List<ImageItem> = emptyList(),
    )

    data class BuiltMindMapCanvas(
        val document: InfiniteDocument,
        val resolvedDirection: LayoutDirection,
        val cards: List<TextItem>,
        val connectors: List<ConnectorItem>,
        val stickers: List<ImageItem> = emptyList(),
    )

    internal data class BuiltVisualDiagram(
        val page: Page,
        val nodeBounds: List<Rect>,
        val shapes: List<ShapeItem>,
        val connectors: List<ConnectorItem>,
        val texts: List<TextItem>,
        val waypoints: List<Waypoint>,
        val stickers: List<ImageItem> = emptyList(),
    )

    private data class DiagramCardBlueprint(
        val markdown: String,
        val width: Double,
        val minHeight: Double,
        val kind: ShapeKind,
        val color: Rgba,
        val text: TextItem,
        val height: Double,
        val visuals: List<ImageItem> = emptyList(),
    )

    private data class DiagramCard(
        val rect: Rect,
        val shape: ShapeItem,
        val text: TextItem,
        val visuals: List<ImageItem> = emptyList(),
    )

    private enum class EdgeKind {
        HORIZ_RIGHT,
        HORIZ_LEFT,
        TD_ROOT_TO_BRANCH,
        TD_BRANCH_CHILD_LTR,
        TD_BRANCH_CHILD_RTL,
    }

    private data class EdgeSpec(
        val parent: LayoutNode,
        val child: LayoutNode,
        val kind: EdgeKind,
    )

    private class LayoutNode(
        val data: MindMapNode,
        val depth: Int,
        val branchNumber: Int?,
        val branchColor: Rgba,
        val item: TextItem,
        val visuals: List<ImageItem>,
        val boxW: Double,
        val boxH: Double,
        val children: List<LayoutNode>,
    ) {
        var subtreeH: Double = boxH
        var subtreeW: Double = boxW
        var boxLeft: Double = 0.0
        var boxTop: Double = 0.0
    }

    private data class ComputedLayout(
        val resolvedDirection: LayoutDirection,
        val rootLayout: LayoutNode,
        val cards: List<TextItem>,
        val connectors: List<ConnectorItem>,
        val stickers: List<ImageItem>,
        val pageW: Double,
        val pageH: Double,
    )

    /** Resolves [requested] direction: `AUTO` defaults to the organized hierarchical [LayoutDirection.TOP_DOWN] tree (Item 32). */
    fun resolveDirection(root: MindMapNode, requested: LayoutDirection = LayoutDirection.AUTO): LayoutDirection =
        if (requested == LayoutDirection.AUTO) LayoutDirection.TOP_DOWN else requested

    /**
     * Builds an auto-sized Mind Map poster [Page] containing all glued connectors (first)
     * followed by all richly formatted [TextItem] cards (second).
     */
    fun buildMindMapPage(
        root: MindMapNode,
        measurer: TextMeasurer,
        direction: LayoutDirection = LayoutDirection.AUTO,
        imageDir: java.io.File? = null,
        figureResolver: ((PdfFigureCropper.FigureTag, Double) -> ImageItem?)? = null,
    ): BuiltMindMapPage {
        val computed = computeMindMapLayout(root, measurer, direction, imageDir, figureResolver)
        val page = Page(width = computed.pageW, height = computed.pageH)
        for (c in computed.connectors) page.items.add(c)
        for (card in computed.cards) page.items.add(card)
        for (sticker in computed.stickers) page.items.add(sticker)
        return BuiltMindMapPage(
            page = page,
            resolvedDirection = computed.resolvedDirection,
            cards = computed.cards,
            connectors = computed.connectors,
            stickers = computed.stickers,
        )
    }

    /**
     * Builds an Infinite Canvas ([InfiniteDocument]) Mind Map with full [TextItem] cards,
     * glued connectors behind cards, `lastView = null` (so opening auto-fits the whole map),
     * and named [Waypoint]s (`Overview` + one waypoint centered on each `Depth 1` branch subtree)
     * (Items 1 & 24 Phase 2).
     */
    fun buildMindMapCanvas(
        root: MindMapNode,
        measurer: TextMeasurer,
        direction: LayoutDirection = LayoutDirection.AUTO,
        title: String = root.title,
        imageDir: java.io.File? = null,
        figureResolver: ((PdfFigureCropper.FigureTag, Double) -> ImageItem?)? = null,
    ): BuiltMindMapCanvas {
        val computed = computeMindMapLayout(root, measurer, direction, imageDir, figureResolver)
        val doc = InfiniteDocument(
            dpi = PageSize.DEFAULT_DPI,
            displayName = title.ifBlank { root.title },
            background = CanvasBackground(pattern = PagePattern.DOTS),
            lastView = null,
        )
        // Z-Order: ALL ConnectorItems BEFORE all TextItems
        doc.addAll(computed.connectors + computed.cards + computed.stickers)

        // Waypoints: Overview + one per Depth 1 branch centered on its subtree
        val usedNames = HashSet<String>()
        doc.contentBounds()?.let { allBounds ->
            val overviewZoom = (1100.0 / maxOf(allBounds.w, allBounds.h, 1.0)).coerceIn(0.15, 1.0)
            val wpName = uniqueWaypointName("Overview", usedNames)
            doc.waypoints.add(Waypoint(wpName, allBounds.centerX, allBounds.centerY, overviewZoom))
        }
        computed.rootLayout.children.forEachIndexed { idx, branch ->
            val bBounds = subtreeBoundsOf(branch)
            val branchZoom = (760.0 / maxOf(bBounds.w, bBounds.h, 1.0)).coerceIn(0.45, 1.15)
            val rawLabel = numberedBranchTitle(branch.data.title, idx + 1)
            val wpName = uniqueWaypointName(rawLabel, usedNames)
            doc.waypoints.add(Waypoint(wpName, bBounds.centerX, bBounds.centerY, branchZoom))
        }

        return BuiltMindMapCanvas(
            document = doc,
            resolvedDirection = computed.resolvedDirection,
            cards = computed.cards,
            connectors = computed.connectors,
            stickers = computed.stickers,
        )
    }

    fun buildStudyPage(
        root: MindMapNode,
        measurer: TextMeasurer,
        direction: LayoutDirection = LayoutDirection.AUTO,
        visualStyle: VisualStyle = VisualStyle.AUTO,
        imageDir: java.io.File? = null,
        figureResolver: ((PdfFigureCropper.FigureTag, Double) -> ImageItem?)? = null,
    ): Page = when (resolveVisualStyle(root, visualStyle)) {
        VisualStyle.MIND_MAP -> buildMindMapPage(root, measurer, direction, imageDir, figureResolver).page
        VisualStyle.FLOWCHART, VisualStyle.TIMELINE, VisualStyle.COMPARISON_BOARD ->
            buildVisualDiagram(root, measurer, visualStyle, imageDir, figureResolver).page
        VisualStyle.AUTO -> error("AUTO must resolve before building a study page")
    }

    fun buildStudyCanvas(
        root: MindMapNode,
        measurer: TextMeasurer,
        direction: LayoutDirection = LayoutDirection.AUTO,
        title: String = root.title,
        visualStyle: VisualStyle = VisualStyle.AUTO,
        imageDir: java.io.File? = null,
        figureResolver: ((PdfFigureCropper.FigureTag, Double) -> ImageItem?)? = null,
    ): InfiniteDocument = when (resolveVisualStyle(root, visualStyle)) {
        VisualStyle.MIND_MAP -> buildMindMapCanvas(root, measurer, direction, title, imageDir, figureResolver).document
        VisualStyle.FLOWCHART, VisualStyle.TIMELINE, VisualStyle.COMPARISON_BOARD -> {
            val built = buildVisualDiagram(root, measurer, visualStyle, imageDir, figureResolver)
            InfiniteDocument(
                dpi = PageSize.DEFAULT_DPI,
                displayName = title.ifBlank { root.title },
                background = CanvasBackground(pattern = PagePattern.DOTS),
                lastView = null,
            ).apply {
                addAll(built.page.items)
                waypoints.addAll(built.waypoints)
            }
        }
        VisualStyle.AUTO -> error("AUTO must resolve before building a study canvas")
    }

    private val VS_KEYWORD_RE = Regex("(^|[\\s(])vs\\.?([\\s)]|$)")

    private fun detectVisualStyleFromText(raw: String): VisualStyle? {
        val text = raw.lowercase()
        return when {
            text.contains("compare") ||
                text.contains("versus") ||
                text.contains("vs ") ||
                VS_KEYWORD_RE.containsMatchIn(text) ||
                text.contains("مقارنة") ||
                text.contains("الفرق بين") -> VisualStyle.COMPARISON_BOARD

            text.contains("timeline") ||
                text.contains("chronolog") ||
                text.contains("جدول زمني") ||
                text.contains("تسلسل زمني") ||
                text.contains("تاريخ") -> VisualStyle.TIMELINE

            text.contains("flowchart") ||
                text.contains("steps") ||
                text.contains("algorithm") ||
                text.contains("process") ||
                text.contains("خطوات") ||
                text.contains("مراحل") ||
                text.contains("خوارزمية") ||
                text.contains("مسار") -> VisualStyle.FLOWCHART

            else -> null
        }
    }

    internal fun resolveVisualStyle(root: MindMapNode, requested: VisualStyle): VisualStyle =
        if (requested == VisualStyle.AUTO) {
            detectVisualStyleFromText(root.title)
                ?: detectVisualStyleFromText(root.children.joinToString(" ") { it.title })
                ?: VisualStyle.MIND_MAP
        } else {
            requested
        }

    internal fun buildVisualDiagram(
        root: MindMapNode,
        measurer: TextMeasurer,
        requested: VisualStyle,
        imageDir: java.io.File? = null,
        figureResolver: ((PdfFigureCropper.FigureTag, Double) -> ImageItem?)? = null,
    ): BuiltVisualDiagram {
        val style = resolveVisualStyle(root, requested)
        if (style == VisualStyle.MIND_MAP) {
            val built = buildMindMapPage(root, measurer, imageDir = imageDir, figureResolver = figureResolver)
            return BuiltVisualDiagram(
                page = built.page,
                nodeBounds = built.cards.map { it.bounds() },
                shapes = emptyList(),
                connectors = built.connectors,
                texts = built.cards,
                waypoints = emptyList(),
                stickers = built.stickers,
            )
        }
        return when (style) {
            VisualStyle.FLOWCHART -> buildFlowchart(root, measurer, imageDir, figureResolver)
            VisualStyle.TIMELINE -> buildTimeline(root, measurer, imageDir, figureResolver)
            VisualStyle.COMPARISON_BOARD -> buildComparisonBoard(root, measurer, imageDir, figureResolver)
            else -> error("Unsupported native diagram style: $style")
        }
    }

    private fun resolveNodeVisualItems(
        node: MindMapNode,
        maxDisplayWidth: Double,
        imageDir: java.io.File?,
        figureResolver: ((PdfFigureCropper.FigureTag, Double) -> ImageItem?)?,
    ): List<ImageItem> {
        if (node.svgBlocks.isEmpty() && (node.figures.isEmpty() || figureResolver == null)) return emptyList()
        val out = ArrayList<ImageItem>(node.svgBlocks.size + node.figures.size)
        for (svg in node.svgBlocks) {
            InlineSvgRenderer.renderToImageItem(svg, targetDir = imageDir, maxDisplayWidth = maxDisplayWidth)?.let(out::add)
        }
        if (figureResolver != null) {
            for (fig in node.figures) {
                figureResolver(fig, maxDisplayWidth)?.let(out::add)
            }
        }
        return out
    }

    private fun buildDiagramStickerItem(
        node: MindMapNode,
        cardRect: Rect,
        kind: ShapeKind = ShapeKind.ROUNDED_RECT,
    ): ImageItem? {
        val tag = node.stickers.firstOrNull() ?: return null
        val stickerKind = BuiltInStickers.Kind.entries.firstOrNull { it.id == tag.id } ?: return null
        val size = 32.0
        val file = BuiltInStickers.getOrCreatePngFile(stickerKind)
        val x = if (kind == ShapeKind.DIAMOND) cardRect.right - size - 14.0 else cardRect.right - size - 8.0
        val y = if (kind == ShapeKind.DIAMOND) cardRect.top + 10.0 else cardRect.top + 6.0
        return ImageItem(
            image = ImageData(file, stickerKind.exportW, stickerKind.exportH),
            rect = Rect(x, y, size, size),
        )
    }

    private class FlowNode(
        val source: MindMapNode,
        val blueprint: DiagramCardBlueprint,
        val children: List<FlowNode>,
    ) {
        val width: Double get() = blueprint.width
        val height: Double get() = blueprint.height
        var subtreeWidth: Double = width
        var left: Double = 0.0
        var top: Double = 0.0
        lateinit var card: DiagramCard
    }

    private fun buildFlowchart(
        root: MindMapNode,
        measurer: TextMeasurer,
        imageDir: java.io.File? = null,
        figureResolver: ((PdfFigureCropper.FigureTag, Double) -> ImageItem?)? = null,
    ): BuiltVisualDiagram {
        val rtl = DocumentMarkdownUtils.isPredominantlyArabic(collectAllText(root))
        fun createNode(node: MindMapNode, depth: Int): FlowNode {
            val kind = if (node.children.size > 1) ShapeKind.DIAMOND else ShapeKind.ROUNDED_RECT
            val width = if (kind == ShapeKind.DIAMOND) 360.0 else 320.0
            val markdown = flowNodeMarkdown(node, depth)
            val visuals = if (kind == ShapeKind.DIAMOND) emptyList() else resolveNodeVisualItems(node, width - 36.0, imageDir, figureResolver)
            val blueprint = diagramCardBlueprint(
                markdown = markdown,
                width = width,
                minHeight = if (kind == ShapeKind.DIAMOND) 190.0 else 142.0,
                kind = kind,
                color = BRANCH_PALETTE[depth % BRANCH_PALETTE.size],
                measurer = measurer,
                rtl = rtl,
                hasSticker = node.stickers.isNotEmpty(),
                visuals = visuals,
            )
            return FlowNode(node, blueprint, node.children.map { createNode(it, depth + 1) })
        }

        val tree = createNode(root, 0)
        fun measureSubtree(node: FlowNode): Double {
            if (node.children.isEmpty()) return node.subtreeWidth
            val childWidth = node.children.sumOf(::measureSubtree) + FLOW_GAP * (node.children.size - 1)
            node.subtreeWidth = max(node.width, childWidth)
            return node.subtreeWidth
        }
        measureSubtree(tree)
        val maxDepth = root.maxDepth()
        val rowHeights = DoubleArray(maxDepth + 1)
        fun collectRows(node: FlowNode, depth: Int) {
            rowHeights[depth] = max(rowHeights[depth], node.height)
            node.children.forEach { collectRows(it, depth + 1) }
        }
        collectRows(tree, 0)
        val rowTops = DoubleArray(rowHeights.size)
        rowTops[0] = DIAGRAM_MARGIN
        for (i in 1 until rowTops.size) rowTops[i] = rowTops[i - 1] + rowHeights[i - 1] + FLOW_VERTICAL_GAP

        val allNodes = ArrayList<FlowNode>()
        fun place(node: FlowNode, subtreeLeft: Double, depth: Int) {
            node.left = subtreeLeft + (node.subtreeWidth - node.width) / 2.0
            node.top = rowTops[depth]
            node.card = placeDiagramCard(node.blueprint, node.left, node.top)
            allNodes.add(node)
            val childrenBlock = node.children.sumOf { it.subtreeWidth } +
                FLOW_GAP * (node.children.size - 1).coerceAtLeast(0)
            var childLeft = subtreeLeft + (node.subtreeWidth - childrenBlock) / 2.0
            for (child in node.children) {
                place(child, childLeft, depth + 1)
                childLeft += child.subtreeWidth + FLOW_GAP
            }
        }
        val width = tree.subtreeWidth + DIAGRAM_MARGIN * 2.0
        place(tree, DIAGRAM_MARGIN, 0)

        val connectors = ArrayList<ConnectorItem>()
        for (parent in allNodes) {
            parent.children.forEachIndexed { index, child ->
                val label = when {
                    parent.children.size < 2 || index > 1 -> null
                    rtl && index == 0 -> "نعم"
                    rtl -> "لا"
                    index == 0 -> "Yes"
                    else -> "No"
                }
                connectors += diagramArrow(parent.card.shape, child.card.shape, child.blueprint.color, measurer, label)
            }
        }
        val shapes = allNodes.map { it.card.shape }
        val texts = allNodes.map { it.card.text }
        val stickers = allNodes.flatMap { it.card.visuals } +
            allNodes.mapNotNull { buildDiagramStickerItem(it.source, it.card.rect, it.blueprint.kind) }
        val nodeBounds = allNodes.map { it.card.rect }
        val height = rowTops.last() + rowHeights.last() + DIAGRAM_MARGIN
        val page = Page(width, height)
        page.items.addAll(connectors)
        page.items.addAll(shapes)
        page.items.addAll(texts)
        page.items.addAll(stickers)
        val sections = tree.children.map { child ->
            Waypoint(child.source.title, child.card.rect.centerX, child.card.rect.centerY, 0.8)
        }.ifEmpty {
            listOf(Waypoint(root.title, tree.card.rect.centerX, tree.card.rect.centerY, 0.8))
        }
        return BuiltVisualDiagram(page, nodeBounds, shapes, connectors, texts, sanitizeWaypoints(sections), stickers)
    }

    private fun buildTimeline(
        root: MindMapNode,
        measurer: TextMeasurer,
        imageDir: java.io.File? = null,
        figureResolver: ((PdfFigureCropper.FigureTag, Double) -> ImageItem?)? = null,
    ): BuiltVisualDiagram {
        val rtl = DocumentMarkdownUtils.isPredominantlyArabic(collectAllText(root))
        val events = ArrayList<MindMapNode>()
        fun collect(node: MindMapNode) {
            events.add(node)
            node.children.forEach(::collect)
        }
        root.children.forEach(::collect)
        if (events.isEmpty()) events.add(root)

        val width = 340.0
        val blueprints = events.mapIndexed { index, node ->
            val hasSticker = node.stickers.isNotEmpty() || (index == 0 && node !== root && root.stickers.isNotEmpty())
            val visuals = resolveNodeVisualItems(node, width - 36.0, imageDir, figureResolver) +
                if (index == 0 && node !== root) resolveNodeVisualItems(root, width - 36.0, imageDir, figureResolver) else emptyList()
            val markdown = buildString {
                append("### ").append(index + 1).append(". ").append(node.title)
                for (bullet in node.bullets) append("\n- ").append(bullet)
            }
            diagramCardBlueprint(
                markdown,
                width,
                132.0,
                ShapeKind.ROUNDED_RECT,
                BRANCH_PALETTE[index % BRANCH_PALETTE.size],
                measurer,
                rtl,
                hasSticker = hasSticker,
                visuals = visuals,
            )
        }
        val step = 430.0
        val leftMargin = DIAGRAM_MARGIN + width / 2.0
        val aboveHeight = blueprints.indices.filter { it % 2 == 0 }.maxOfOrNull { blueprints[it].height } ?: 0.0
        val belowHeight = blueprints.indices.filter { it % 2 == 1 }.maxOfOrNull { blueprints[it].height } ?: 0.0
        val axisY = DIAGRAM_MARGIN + aboveHeight + 78.0
        val pageWidth = DIAGRAM_MARGIN * 2.0 + width + step * (events.size - 1)
        val pageHeight = axisY + belowHeight + DIAGRAM_MARGIN + 80.0
        val markerCenters = events.indices.map { Pt(leftMargin + it * step, axisY) }
        val connectors = ArrayList<ConnectorItem>()
        val axisStart = markerCenters.first().x - if (events.size == 1) 90.0 else 20.0
        val axisEnd = markerCenters.last().x + if (events.size == 1) 90.0 else 20.0
        connectors += ConnectorItem(
            Routing.STRAIGHT,
            ConnectorEnd(Pt(axisStart, axisY)),
            ConnectorEnd(Pt(axisEnd, axisY)),
            strokeRgba = ROOT_COLOR,
            strokeWidth = 5.0,
            headEnd = Head.FILLED,
        ).apply { locked = true }

        val cards = blueprints.mapIndexed { index, blueprint ->
            val center = markerCenters[index]
            val top = if (index % 2 == 0) center.y - blueprint.height - 56.0 else center.y + 56.0
            placeDiagramCard(blueprint, center.x - width / 2.0, top)
        }
        val markers = markerCenters.mapIndexed { index, center ->
            val color = BRANCH_PALETTE[index % BRANCH_PALETTE.size]
            ShapeItem(
                ShapeKind.CIRCLE,
                Pt(center.x - 26.0, center.y - 26.0),
                Pt(center.x + 26.0, center.y + 26.0),
                strokeRgba = color,
                strokeWidth = 3.0,
                fillRgba = color.withAlpha(70),
            )
        }
        cards.forEachIndexed { index, card ->
            connectors += diagramArrow(markers[index], card.shape, BRANCH_PALETTE[index % BRANCH_PALETTE.size], measurer)
        }
        val numberTexts = markerCenters.mapIndexed { index, center ->
            val markerTextWidth = 28.0
            val text = buildMarkdownCard(
                markdown = "### ${index + 1}",
                wrapWidth = markerTextWidth,
                pointSize = 12.0,
                fill = Rgba(0, 0, 0, 0),
                border = Rgba(0, 0, 0, 0),
                borderWidth = 0.0,
                corner = 0.0,
                measurer = measurer,
                centerHeadings = true,
                defaultBodyAlign = ParaAlign.CENTER,
            ).apply {
                box = BoxStyle.NONE
                pos = Pt(center.x - markerTextWidth / 2.0, center.y - 7.0 + TextItem.PAD_Y)
            }
            text
        }
        val stickers = cards.flatMap { it.visuals } + cards.mapIndexedNotNull { index, card ->
            val eventNode = events[index]
            val source = if (eventNode.stickers.isNotEmpty()) {
                eventNode
            } else if (index == 0 && eventNode !== root && root.stickers.isNotEmpty()) {
                root
            } else {
                eventNode
            }
            buildDiagramStickerItem(source, card.rect)
        }
        val shapes = cards.map { it.shape } + markers
        val texts = cards.map { it.text } + numberTexts
        val nodeBounds = cards.map { it.rect } + markers.map { it.bounds() }
        val page = Page(pageWidth, pageHeight)
        page.items.addAll(connectors)
        page.items.addAll(shapes)
        page.items.addAll(texts)
        page.items.addAll(stickers)
        val sections = cards.mapIndexed { index, _ ->
            Waypoint(events[index].title, markerCenters[index].x, markerCenters[index].y, 0.9)
        }
        return BuiltVisualDiagram(page, nodeBounds, shapes, connectors, texts, sanitizeWaypoints(sections), stickers)
    }

    private val COMPARISON_COLUMN_COLORS = listOf(
        BRANCH_PALETTE[0], // Ocean Sky Blue
        BRANCH_PALETTE[4], // Soft Coral Rose
        BRANCH_PALETTE[1], // Fresh Mint Teal
        BRANCH_PALETTE[3], // Warm Honey Amber
    )

    private fun buildComparisonBoard(
        root: MindMapNode,
        measurer: TextMeasurer,
        imageDir: java.io.File? = null,
        figureResolver: ((PdfFigureCropper.FigureTag, Double) -> ImageItem?)? = null,
    ): BuiltVisualDiagram {
        val rtl = DocumentMarkdownUtils.isPredominantlyArabic(collectAllText(root))
        val columns = when {
            root.children.size >= 2 -> root.children.take(4)
            root.children.size == 1 -> listOf(root, root.children.first())
            else -> listOf(root, MindMapNode("${root.id}_alternative", if (rtl) "بديل" else "Alternative"))
        }
        val count = max(3, columns.maxOf { max(it.bullets.size, it.children.size) }).coerceAtMost(8)
        val criteria = (0 until count).map { index ->
            columns.firstNotNullOfOrNull { col -> col.children.getOrNull(index)?.title?.takeIf { it.isNotBlank() } }
                ?: if (rtl) "المعيار ${index + 1}" else "Aspect ${index + 1}"
        }
        val criterionWidth = 230.0
        val cellWidth = 390.0
        val colGap = 86.0
        val left = DIAGRAM_MARGIN
        val firstX = left + criterionWidth + 56.0
        val colXs = columns.indices.map { idx -> firstX + idx * (cellWidth + colGap) }
        val colColors = columns.indices.map { idx -> COMPARISON_COLUMN_COLORS[idx % COMPARISON_COLUMN_COLORS.size] }
        val headerY = DIAGRAM_MARGIN

        val rawHeaderBlueprints = columns.mapIndexed { colIdx, col ->
            val hasHeaderSticker = col.stickers.isNotEmpty() ||
                (colIdx == 0 && columns.none { it === root } && root.stickers.isNotEmpty())
            val headerVisuals = resolveNodeVisualItems(col, cellWidth - 36.0, imageDir, figureResolver) +
                if (colIdx == 0 && columns.none { it === root }) resolveNodeVisualItems(root, cellWidth - 36.0, imageDir, figureResolver) else emptyList()
            diagramCardBlueprint(
                markdown = "## ${col.title}",
                width = cellWidth,
                minHeight = 120.0,
                kind = ShapeKind.ROUNDED_RECT,
                color = colColors[colIdx],
                measurer = measurer,
                rtl = rtl,
                hasSticker = hasHeaderSticker,
                visuals = headerVisuals,
            )
        }
        val finalHeaderHeight = rawHeaderBlueprints.maxOf { it.height }
        val headers = rawHeaderBlueprints.mapIndexed { colIdx, bp ->
            placeDiagramCard(bp.copy(height = finalHeaderHeight), colXs[colIdx], headerY)
        }

        val stickers = ArrayList<ImageItem>()
        headers.forEach { stickers.addAll(it.visuals) }
        columns.forEachIndexed { colIdx, col ->
            val stickerSource = if (col.stickers.isNotEmpty()) {
                col
            } else if (colIdx == 0 && columns.none { it === root } && root.stickers.isNotEmpty()) {
                root
            } else {
                col
            }
            buildDiagramStickerItem(stickerSource, headers[colIdx].rect)?.let(stickers::add)
        }

        var rowTop = headerY + finalHeaderHeight + 38.0
        val criterionCards = ArrayList<DiagramCard>(count)
        val columnCells = List(columns.size) { ArrayList<DiagramCard>(count) }
        val connectors = ArrayList<ConnectorItem>()

        for (rowIndex in 0 until count) {
            val criterionTitle = criteria[rowIndex]
            val matchedChildren = columns.map { col -> matchComparisonChild(col, criterionTitle, rowIndex) }
            val rawCellBlueprints = columns.mapIndexed { colIdx, col ->
                val cellText = comparisonValue(col, criterionTitle, rowIndex, rtl)
                val matchedChild = matchedChildren[colIdx]
                val cellHasSticker = matchedChild?.stickers?.isNotEmpty() == true
                val cellVisuals = matchedChild?.let { resolveNodeVisualItems(it, cellWidth - 36.0, imageDir, figureResolver) }.orEmpty()
                diagramCardBlueprint(
                    markdown = cellText,
                    width = cellWidth,
                    minHeight = 126.0,
                    kind = ShapeKind.ROUNDED_RECT,
                    color = colColors[colIdx],
                    measurer = measurer,
                    rtl = rtl,
                    hasSticker = cellHasSticker,
                    visuals = cellVisuals,
                )
            }
            val rawCriterion = diagramCardBlueprint(
                markdown = "### $criterionTitle",
                width = criterionWidth,
                minHeight = 126.0,
                kind = ShapeKind.ROUNDED_RECT,
                color = Rgba(99, 110, 125, 255),
                measurer = measurer,
                rtl = rtl,
            )
            val finalRowHeight = maxOf(rawCriterion.height, rawCellBlueprints.maxOf { it.height })
            val labelCard = placeDiagramCard(rawCriterion.copy(height = finalRowHeight), left, rowTop)
            criterionCards.add(labelCard)

            val placedRowCells = rawCellBlueprints.mapIndexed { colIdx, bp ->
                val cellCard = placeDiagramCard(bp.copy(height = finalRowHeight), colXs[colIdx], rowTop)
                columnCells[colIdx].add(cellCard)
                stickers.addAll(cellCard.visuals)
                matchedChildren[colIdx]?.let { child ->
                    buildDiagramStickerItem(child, cellCard.rect)?.let(stickers::add)
                }
                cellCard
            }

            connectors += diagramArrow(labelCard.shape, placedRowCells[0].shape, colColors[0], measurer)
            for (colIdx in 1 until placedRowCells.size) {
                connectors += diagramArrow(
                    placedRowCells[colIdx - 1].shape,
                    placedRowCells[colIdx].shape,
                    colColors[colIdx],
                    measurer,
                )
            }
            rowTop += finalRowHeight + 24.0
        }

        val allCells = columnCells.flatten()
        val shapes = headers.map { it.shape } + criterionCards.map { it.shape } + allCells.map { it.shape }
        val texts = headers.map { it.text } + criterionCards.map { it.text } + allCells.map { it.text }
        val nodeBounds = shapes.map { it.bounds() }
        val pageWidth = colXs.last() + cellWidth + DIAGRAM_MARGIN
        val page = Page(pageWidth, rowTop + DIAGRAM_MARGIN)
        page.items.addAll(connectors)
        page.items.addAll(shapes)
        page.items.addAll(texts)
        page.items.addAll(stickers)
        val waypoints = headers.mapIndexed { index, card ->
            Waypoint(columns[index].title, card.rect.centerX, card.rect.centerY, 0.8)
        }
        return BuiltVisualDiagram(page, nodeBounds, shapes, connectors, texts, sanitizeWaypoints(waypoints), stickers)
    }

    private fun matchComparisonChild(node: MindMapNode, criterionTitle: String, index: Int): MindMapNode? =
        node.children.firstOrNull { it.title.trim().equals(criterionTitle.trim(), ignoreCase = true) }
            ?: node.children.getOrNull(index)

    private fun comparisonValue(node: MindMapNode, criterionTitle: String, index: Int, rtl: Boolean): String {
        val matchedChild = matchComparisonChild(node, criterionTitle, index)
        if (matchedChild != null) {
            val childBullets = matchedChild.bullets.map { it.trim() }.filter { it.isNotEmpty() }
            if (childBullets.isNotEmpty()) {
                return childBullets.joinToString("\n") { "- $it" }
            }
            if (matchedChild.children.isNotEmpty()) {
                return matchedChild.children.joinToString("\n") { sub ->
                    val subBullets = sub.bullets.map { it.trim() }.filter { it.isNotEmpty() }
                    if (subBullets.isNotEmpty()) "- **${sub.title.trim()}**: ${subBullets.joinToString("; ")}"
                    else "- ${sub.title.trim()}"
                }
            }
            if (!matchedChild.title.trim().equals(criterionTitle.trim(), ignoreCase = true)) {
                return "- ${matchedChild.title.trim()}"
            }
        }
        val fallbackBullet = node.bullets.getOrNull(index)?.trim()?.takeIf { it.isNotEmpty() }
        if (fallbackBullet != null) return "- $fallbackBullet"
        return "- ${if (rtl) "لا توجد معلومة" else "No information provided"}"
    }

    private fun flowNodeMarkdown(node: MindMapNode, depth: Int): String = buildString {
        append(if (depth == 0) "## " else "### ").append(node.title)
        node.bullets.forEach { append("\n- ").append(it) }
    }

    private fun diagramCardBlueprint(
        markdown: String,
        width: Double,
        minHeight: Double,
        kind: ShapeKind,
        color: Rgba,
        measurer: TextMeasurer,
        rtl: Boolean,
        hasSticker: Boolean = false,
        visuals: List<ImageItem> = emptyList(),
    ): DiagramCardBlueprint {
        val stickerReserve = if (hasSticker && kind != ShapeKind.DIAMOND) 36.0 else 0.0
        val wrapWidth = if (kind == ShapeKind.DIAMOND) {
            (width * 0.54 - 2.0 * TextItem.PAD_X).coerceAtLeast(TextItem.MIN_TEXT_WIDTH)
        } else {
            (width - 32.0 - 2.0 * TextItem.PAD_X - stickerReserve).coerceAtLeast(TextItem.MIN_TEXT_WIDTH)
        }
        val text = buildMarkdownCard(
            markdown = markdown,
            wrapWidth = wrapWidth,
            pointSize = 13.0,
            fill = Rgba(0, 0, 0, 0),
            border = Rgba(0, 0, 0, 0),
            borderWidth = 0.0,
            corner = 0.0,
            measurer = measurer,
            centerHeadings = true,
            defaultBodyAlign = if (kind == ShapeKind.DIAMOND) ParaAlign.CENTER else if (rtl) ParaAlign.RIGHT else ParaAlign.LEFT,
        )
        text.box = BoxStyle.NONE
        val tb = text.bounds()
        val visualsExtraH = if (kind == ShapeKind.DIAMOND || visuals.isEmpty()) 0.0 else visuals.sumOf { it.rect.h + 10.0 }
        val height = if (kind == ShapeKind.DIAMOND) {
            val widthRatio = (tb.w / width).coerceIn(0.10, 0.76)
            val inscribedHeight = tb.h / (1.0 - widthRatio - 0.04).coerceAtLeast(0.18)
            maxOf(minHeight, tb.h * 1.85 + 48.0, inscribedHeight)
        } else {
            max(minHeight, tb.h + 36.0 + visualsExtraH)
        }
        return DiagramCardBlueprint(markdown, width, minHeight, kind, color, text, height, visuals)
    }

    private fun placeDiagramCard(blueprint: DiagramCardBlueprint, left: Double, top: Double): DiagramCard {
        val rect = Rect(left, top, blueprint.width, blueprint.height)
        val shape = ShapeItem(
            blueprint.kind,
            rect.topLeft,
            Pt(rect.right, rect.bottom),
            strokeRgba = blueprint.color,
            strokeWidth = 2.6,
            fillRgba = blueprint.color.withAlpha(42),
        )
        if (blueprint.kind == ShapeKind.DIAMOND) {
            val tb = blueprint.text.bounds()
            blueprint.text.pos = Pt(
                rect.centerX - tb.w / 2.0 + TextItem.PAD_X,
                rect.centerY - tb.h / 2.0 + TextItem.PAD_Y,
            )
        } else {
            blueprint.text.pos = Pt(
                rect.left + 16.0 + TextItem.PAD_X,
                rect.top + 16.0 + TextItem.PAD_Y,
            )
            var visTop = blueprint.text.bounds().bottom + 8.0
            for (vis in blueprint.visuals) {
                vis.rect = Rect(
                    rect.centerX - vis.rect.w / 2.0,
                    visTop,
                    vis.rect.w,
                    vis.rect.h,
                )
                visTop += vis.rect.h + 10.0
            }
        }
        return DiagramCard(rect, shape, blueprint.text, blueprint.visuals)
    }

    private fun diagramArrow(
        from: ShapeItem,
        to: ShapeItem,
        color: Rgba,
        measurer: TextMeasurer,
        label: String? = null,
    ): ConnectorItem {
        val startPort = portToward(from, to.bounds().center)
        val endPort = portToward(to, from.bounds().center)
        val start = Glue.point(from, startPort)?.at ?: from.bounds().center
        val end = Glue.point(to, endPort)?.at ?: to.bounds().center
        val startEnd = if (startPort >= 0) ConnectorEnd(start, from, startPort) else ConnectorEnd(start)
        val targetEnd = if (endPort >= 0) ConnectorEnd(end, to, endPort) else ConnectorEnd(end)
        return ConnectorItem(
            routing = Routing.STRAIGHT,
            start = startEnd,
            end = targetEnd,
            strokeRgba = color,
            strokeWidth = 3.0,
            headEnd = Head.FILLED,
        ).apply {
            locked = true
            if (label != null) {
                this.label = ShapeLabel(
                    label,
                    TextStyle(Rgba(52, 62, 76, 255), 11.0, FontFace.SANS),
                    measurer,
                )
            }
        }
    }

    private fun portToward(shape: ShapeItem, target: Pt): Int {
        val delta = target - shape.bounds().center
        val points = Glue.points(shape)
        return points.indices.maxByOrNull { index ->
            points[index].normals.maxOfOrNull { normal -> normal.x * delta.x + normal.y * delta.y } ?: Double.NEGATIVE_INFINITY
        } ?: -1
    }

    private fun sanitizeWaypoints(raw: List<Waypoint>): List<Waypoint> {
        val names = HashSet<String>()
        return raw.mapIndexed { index, waypoint ->
            val name = uniqueWaypointName(waypoint.name.ifBlank { "Section ${index + 1}" }, names)
            waypoint.copy(name = name)
        }
    }

    private const val DIAGRAM_MARGIN = 96.0
    private const val FLOW_GAP = 112.0
    private const val FLOW_VERTICAL_GAP = 88.0

    private fun uniqueWaypointName(raw: String, used: MutableSet<String>): String {
        val base = Waypoint.sanitizeName(raw).ifEmpty { "Branch" }
        if (used.add(base.lowercase())) return base
        var n = 2
        while (true) {
            val suffix = " ($n)"
            val candidate = Waypoint.sanitizeName(base.take((Waypoint.MAX_NAME_LENGTH - suffix.length).coerceAtLeast(1)) + suffix)
            if (used.add(candidate.lowercase())) return candidate
            n++
        }
    }

    private fun subtreeBoundsOf(node: LayoutNode): Rect {
        var acc = node.item.bounds()
        fun walk(n: LayoutNode) {
            acc = acc.union(n.item.bounds())
            for (c in n.children) walk(c)
        }
        walk(node)
        return acc
    }

    private data class ExpandedNode(
        val data: MindMapNode,
        val isDetailLeaf: Boolean = false,
        val children: List<ExpandedNode> = emptyList(),
    )

    private fun expandCrowdedNodes(node: MindMapNode, depth: Int): ExpandedNode {
        val cleanBullets = node.bullets.map { it.trim() }.filter { it.isNotEmpty() }
        // Never expand the root card's own overview bullets (depth == 0) into fake numbered Depth-1 branches.
        val isCrowded = depth in 1..2 && (
            cleanBullets.size >= 3 ||
                (cleanBullets.size >= 2 && (cleanBullets.sumOf { it.length } >= 130 || cleanBullets.any { it.length >= 85 }))
            )
        val expandedExisting = node.children.map { expandCrowdedNodes(it, depth + 1) }
        if (!isCrowded) {
            return ExpandedNode(
                data = node.copy(bullets = cleanBullets),
                isDetailLeaf = false,
                children = expandedExisting,
            )
        }
        val bulletChildren = cleanBullets.mapIndexed { idx, bullet ->
            ExpandedNode(
                data = MindMapNode(
                    id = "${node.id}_b${idx + 1}",
                    title = bullet,
                    bullets = emptyList(),
                    children = emptyList(),
                ),
                isDetailLeaf = true,
                children = emptyList(),
            )
        }
        return ExpandedNode(
            data = node.copy(bullets = emptyList()),
            isDetailLeaf = false,
            children = bulletChildren + expandedExisting,
        )
    }

    private fun computeMindMapLayout(
        root: MindMapNode,
        measurer: TextMeasurer,
        direction: LayoutDirection,
        imageDir: java.io.File? = null,
        figureResolver: ((PdfFigureCropper.FigureTag, Double) -> ImageItem?)? = null,
    ): ComputedLayout {
        val resolved = resolveDirection(root, direction)
        val topDown = resolved == LayoutDirection.TOP_DOWN
        val isRtl = DocumentMarkdownUtils.isPredominantlyArabic(collectAllText(root))
        val expandedRoot = expandCrowdedNodes(root, depth = 0)

        // 1. Create and measure every TextItem card with real TextMeasurer before placing coordinates
        val rootLayout = buildLayoutTree(
            node = expandedRoot,
            depth = 0,
            branchNumber = null,
            branchColor = ROOT_COLOR,
            topDown = topDown,
            isRtl = isRtl,
            measurer = measurer,
            imageDir = imageDir,
            figureResolver = figureResolver,
        )

        // 2. Place coordinates according to resolved direction
        val edges = ArrayList<EdgeSpec>()
        when (resolved) {
            LayoutDirection.TOP_DOWN, LayoutDirection.AUTO -> {
                computeTopDownWidths(rootLayout)
                placeTopDownTree(rootLayout, isRtl = isRtl, edges = edges)
            }
            LayoutDirection.LTR -> {
                computeSubtreeHeights(rootLayout)
                placeHalfTree(rootLayout, anchorX = 0.0, topY = 0.0, goesRight = true, edges = edges)
            }
            LayoutDirection.RTL -> {
                computeSubtreeHeights(rootLayout)
                placeHalfTree(rootLayout, anchorX = 0.0, topY = 0.0, goesRight = false, edges = edges)
            }
            LayoutDirection.BILATERAL -> {
                computeSubtreeHeights(rootLayout)
                placeBilateralTree(rootLayout, edges = edges)
            }
        }

        // 3. Normalize all card bounds into positive coordinates with comfortable margins
        val allNodes = ArrayList<LayoutNode>()
        collectLayoutNodes(rootLayout, allNodes)

        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (n in allNodes) {
            if (n.boxLeft < minX) minX = n.boxLeft
            if (n.boxTop < minY) minY = n.boxTop
            if (n.boxLeft + n.boxW > maxX) maxX = n.boxLeft + n.boxW
            if (n.boxTop + n.boxH > maxY) maxY = n.boxTop + n.boxH
        }
        val contentW = (maxX - minX).coerceAtLeast(100.0)
        val contentH = (maxY - minY).coerceAtLeast(100.0)
        val pageW = max(MIN_POSTER_W, contentW + 2.0 * POSTER_MARGIN)
        val pageH = max(MIN_POSTER_H, contentH + 2.0 * POSTER_MARGIN)
        val shiftX = (pageW - contentW) / 2.0 - minX
        val shiftY = (pageH - contentH) / 2.0 - minY

        val cards = ArrayList<TextItem>(allNodes.size)
        for (n in allNodes) {
            n.boxLeft += shiftX
            n.boxTop += shiftY
            // TextItem.pos is text top-left; bounds() expands outward by PAD_X / PAD_Y
            n.item.pos = Pt(n.boxLeft + TextItem.PAD_X, n.boxTop + TextItem.PAD_Y)
            cards.add(n.item)
        }

        val stickers = ArrayList<ImageItem>()
        for (n in allNodes) {
            var visTop = n.item.bounds().bottom + 8.0
            for (vis in n.visuals) {
                vis.rect = Rect(
                    n.boxLeft + (n.boxW - vis.rect.w) / 2.0,
                    visTop,
                    vis.rect.w,
                    vis.rect.h,
                )
                stickers.add(vis)
                visTop += vis.rect.h + 8.0
            }
            val tag = n.data.stickers.firstOrNull() ?: continue
            val kind = BuiltInStickers.Kind.entries.firstOrNull { it.id == tag.id } ?: continue
            val bounds = n.item.bounds()
            val size = 32.0
            val file = BuiltInStickers.getOrCreatePngFile(kind)
            stickers.add(
                ImageItem(
                    image = ImageData(file, kind.exportW, kind.exportH),
                    rect = Rect(bounds.right - size - 8.0, bounds.top + 6.0, size, size),
                ),
            )
        }

        // 4. Build glued connectors (clean geometric trunk routes for TOP_DOWN; curved for horizontal modes)
        val connectors = ArrayList<ConnectorItem>(edges.size)
        for (edge in edges) {
            val parent = edge.parent
            val child = edge.child
            val connector = when (edge.kind) {
                EdgeKind.TD_ROOT_TO_BRANCH -> {
                    val startAt = Glue.point(parent.item, PORT_BOTTOM)?.at ?: parent.item.bounds().center
                    val endAt = Glue.point(child.item, PORT_TOP)?.at ?: child.item.bounds().center
                    val busY = parent.boxTop + parent.boxH + TD_ROOT_V_GAP * 0.5
                    ConnectorItem(
                        routing = Routing.ROUNDED,
                        start = ConnectorEnd(startAt, parent.item, PORT_BOTTOM),
                        end = ConnectorEnd(endAt, child.item, PORT_TOP),
                        strokeRgba = child.branchColor.withAlpha(215),
                        strokeWidth = 3.2,
                    ).apply {
                        elbow = Elbow(Axis.V, doubleArrayOf(busY))
                        locked = true
                    }
                }
                EdgeKind.TD_BRANCH_CHILD_LTR -> {
                    val startAt = Glue.point(parent.item, PORT_LEFT)?.at ?: parent.item.bounds().center
                    val endAt = Glue.point(child.item, PORT_LEFT)?.at ?: child.item.bounds().center
                    val spineX = parent.boxLeft - TD_SPINE_OFFSET
                    ConnectorItem(
                        routing = Routing.ROUNDED,
                        start = ConnectorEnd(startAt, parent.item, PORT_LEFT),
                        end = ConnectorEnd(endAt, child.item, PORT_LEFT),
                        strokeRgba = child.branchColor.withAlpha(190),
                        strokeWidth = 2.2,
                    ).apply {
                        elbow = Elbow(Axis.H, doubleArrayOf(spineX))
                        locked = true
                    }
                }
                EdgeKind.TD_BRANCH_CHILD_RTL -> {
                    val startAt = Glue.point(parent.item, PORT_RIGHT)?.at ?: parent.item.bounds().center
                    val endAt = Glue.point(child.item, PORT_RIGHT)?.at ?: child.item.bounds().center
                    val spineX = parent.boxLeft + parent.boxW + TD_SPINE_OFFSET
                    ConnectorItem(
                        routing = Routing.ROUNDED,
                        start = ConnectorEnd(startAt, parent.item, PORT_RIGHT),
                        end = ConnectorEnd(endAt, child.item, PORT_RIGHT),
                        strokeRgba = child.branchColor.withAlpha(190),
                        strokeWidth = 2.2,
                    ).apply {
                        elbow = Elbow(Axis.H, doubleArrayOf(spineX))
                        locked = true
                    }
                }
                EdgeKind.HORIZ_RIGHT, EdgeKind.HORIZ_LEFT -> {
                    val goesRight = edge.kind == EdgeKind.HORIZ_RIGHT
                    val parentPort = if (goesRight) PORT_RIGHT else PORT_LEFT
                    val childPort = if (goesRight) PORT_LEFT else PORT_RIGHT
                    val startAt = Glue.point(parent.item, parentPort)?.at ?: parent.item.bounds().center
                    val endAt = Glue.point(child.item, childPort)?.at ?: child.item.bounds().center
                    ConnectorItem(
                        routing = Routing.CURVED,
                        start = ConnectorEnd(startAt, parent.item, parentPort),
                        end = ConnectorEnd(endAt, child.item, childPort),
                        strokeRgba = child.branchColor.withAlpha(210),
                        strokeWidth = if (parent.depth == 0) 3.4 else 2.6,
                    ).also {
                        it.locked = true
                        Glue.reroute(it, cards, margin = 12.0)
                    }
                }
            }
            connectors.add(connector)
        }

        return ComputedLayout(
            resolvedDirection = resolved,
            rootLayout = rootLayout,
            cards = cards,
            connectors = connectors,
            stickers = stickers,
            pageW = pageW,
            pageH = pageH,
        )
    }

    /**
     * Builds one or more paginated [Page]s containing clean, theme-aware [TextItem] summary cards
     * and rendered `ImageItem` diagrams (from ```svg blocks and `[figure:...]` PDF crops) for
     * inserting into an open paged note or saving as a visual summary document.
     */
    fun buildSummaryPages(
        markdown: String,
        pageWidth: Double,
        pageHeight: Double,
        measurer: TextMeasurer,
        imageDir: java.io.File? = null,
        figureResolver: ((PdfFigureCropper.FigureTag, Double) -> ImageItem?)? = null,
    ): List<Page> {
        val safeW = pageWidth.coerceAtLeast(600.0)
        val safeH = pageHeight.coerceAtLeast(800.0)
        val usableW = (safeW - 2.0 * SUMMARY_PAGE_MARGIN).coerceAtLeast(300.0)
        val textWrapW = (usableW - 2.0 * TextItem.PAD_X).coerceAtLeast(240.0)

        val segments = InlineSvgRenderer.splitMarkdownVisualSegments(markdown)
        if (segments.isEmpty()) return listOf(Page(safeW, safeH))

        val pages = ArrayList<Page>()
        var currentPage = Page(safeW, safeH)
        var cursorY = SUMMARY_PAGE_MARGIN
        var cardIndex = 0
        val summaryIsRtl = DocumentMarkdownUtils.isPredominantlyArabic(markdown)

        fun placeItemOnPages(itemH: Double, placeAt: (Page, Double) -> Unit) {
            if (cursorY > SUMMARY_PAGE_MARGIN && cursorY + itemH > safeH - SUMMARY_PAGE_MARGIN) {
                pages.add(currentPage)
                currentPage = Page(safeW, safeH)
                cursorY = SUMMARY_PAGE_MARGIN
            }
            if (cursorY + itemH + SUMMARY_PAGE_MARGIN > currentPage.height) {
                currentPage.height = cursorY + itemH + SUMMARY_PAGE_MARGIN
            }
            placeAt(currentPage, cursorY)
            cursorY += itemH + SUMMARY_CARD_GAP
        }

        for (seg in segments) {
            when (seg) {
                is InlineSvgRenderer.MarkdownVisualSegment.Markdown -> {
                    val chunks = splitMarkdownIntoSummaryCards(seg.text, maxCharsPerCard = 1600)
                    for (chunk in chunks) {
                        val accent = if (cardIndex == 0) ROOT_COLOR else BRANCH_PALETTE[(cardIndex - 1) % BRANCH_PALETTE.size]
                        cardIndex++
                        val card = buildMarkdownCard(
                            markdown = chunk,
                            wrapWidth = textWrapW,
                            pointSize = 13.0,
                            fill = accent.withAlpha(24),
                            border = accent.withAlpha(165),
                            borderWidth = 1.8,
                            corner = 12.0,
                            measurer = measurer,
                            centerHeadings = false,
                            defaultBodyAlign = if (summaryIsRtl) ParaAlign.RIGHT else ParaAlign.LEFT,
                        )
                        val cardH = card.bounds().h
                        placeItemOnPages(cardH) { page, topY ->
                            card.pos = Pt(SUMMARY_PAGE_MARGIN + TextItem.PAD_X, topY + TextItem.PAD_Y)
                            page.items.add(card)
                        }
                    }
                }

                is InlineSvgRenderer.MarkdownVisualSegment.Svg -> {
                    val img = InlineSvgRenderer.renderToImageItem(
                        rawSvg = seg.svgXml,
                        targetDir = imageDir,
                        maxDisplayWidth = usableW,
                        maxDimPx = InlineSvgRenderer.MAX_OUTPUT_DIM_PX,
                    ) ?: continue // Safely ignore malformed SVG without crashing
                    placeItemOnPages(img.rect.h) { page, topY ->
                        val centeredX = SUMMARY_PAGE_MARGIN + (usableW - img.rect.w) / 2.0
                        img.rect = Rect(centeredX, topY, img.rect.w, img.rect.h)
                        page.items.add(img)
                    }
                }

                is InlineSvgRenderer.MarkdownVisualSegment.PdfFigure -> {
                    val img = figureResolver?.invoke(seg.tag, usableW) ?: continue
                    placeItemOnPages(img.rect.h) { page, topY ->
                        val centeredX = SUMMARY_PAGE_MARGIN + (usableW - img.rect.w) / 2.0
                        img.rect = Rect(centeredX, topY, img.rect.w, img.rect.h)
                        page.items.add(img)
                    }
                }
            }
        }
        pages.add(currentPage)
        return pages
    }

    /**
     * Builds a single movable, theme-aware [TextItem] card for Quick Ask AI answers (Item 29)
     * inserted beside a screenshot/lasso selection on a paged document.
     */
    fun buildQuickNoteCard(
        markdown: String,
        wrapWidth: Double,
        measurer: TextMeasurer,
    ): TextItem = buildMarkdownCard(
        markdown = markdown,
        wrapWidth = wrapWidth,
        pointSize = 12.5,
        fill = ROOT_COLOR.withAlpha(28),
        border = ROOT_COLOR.withAlpha(185),
        borderWidth = 1.6,
        corner = 10.0,
        measurer = measurer,
        centerHeadings = false,
        defaultBodyAlign = if (DocumentMarkdownUtils.isPredominantlyArabic(markdown)) ParaAlign.RIGHT else ParaAlign.LEFT,
    )

    /** Default height cap for a single Quick Ask AI sticky note before splitting into paired notes. */
    const val MAX_QUICK_ASK_STICKY_HEIGHT = 600.0

    private val OUTER_TEXT_FENCE_OPEN = Regex("^```(?:markdown|md|text|txt)?\\s*$", RegexOption.IGNORE_CASE)

    /**
     * Creates a Markdown+LaTeX-preserving, content-sized [StickyNoteItem] for a Quick Ask AI answer,
     * measured through the real [StickyNoteItem.measureRequiredCardHeight] ([FlowLayout] + math) pipeline.
     */
    fun buildQuickAskStickyNote(
        markdown: String,
        center: Pt,
        width: Double = StickyNoteItem.DEFAULT_WIDTH,
        measurer: TextMeasurer? = StickyNoteItem.defaultTextMeasurer,
        kind: StickyKind = StickyKind.FOLDABLE,
        style: StickyStyle = StickyStyle.CLASSIC,
        color: Rgba = StickyNoteItem.COLOR_LAVENDER,
        maxHeight: Double = MAX_QUICK_ASK_STICKY_HEIGHT,
    ): StickyNoteItem {
        val text = cleanQuickAskStickyText(markdown)
        val safeWidth = width.coerceAtLeast(StickyNoteItem.MIN_WIDTH)
        val safeMaxH = maxHeight.coerceAtLeast(StickyNoteItem.DEFAULT_HEIGHT)
        val measuredH = StickyNoteItem.measureRequiredCardHeight(
            markdown = text,
            cardWidth = safeWidth,
            style = style,
            measurer = measurer,
        )
        val height = max(StickyNoteItem.DEFAULT_HEIGHT, min(measuredH, safeMaxH))
        return StickyNoteItem(
            rect = Rect(center.x - safeWidth / 2.0, center.y - height / 2.0, safeWidth, height),
            color = color,
            text = text,
            stickyKind = kind,
            stickyStyle = style,
        ).also { it.bindMeasurer(measurer) }
    }

    /**
     * Builds one or more accurately measured [StickyNoteItem]s for a Quick Ask AI answer.
     * Short and medium answers stay in a single note; answers whose real [FlowLayout] height
     * exceeds [maxHeight] are split cleanly at paragraph/list boundaries (never mid-`$$...$$`
     * display math or mid-fence) into up to [maxNotes] side-by-side notes.
     */
    fun buildQuickAskStickyNotes(
        markdown: String,
        center: Pt,
        width: Double = StickyNoteItem.DEFAULT_WIDTH,
        maxHeight: Double = MAX_QUICK_ASK_STICKY_HEIGHT,
        measurer: TextMeasurer? = StickyNoteItem.defaultTextMeasurer,
        kind: StickyKind = StickyKind.FOLDABLE,
        style: StickyStyle = StickyStyle.CLASSIC,
        color: Rgba = StickyNoteItem.COLOR_LAVENDER,
        maxNotes: Int = 3,
    ): List<StickyNoteItem> {
        val cleaned = cleanQuickAskStickyText(markdown)
        val safeWidth = width.coerceAtLeast(StickyNoteItem.MIN_WIDTH)
        val safeMaxH = maxHeight.coerceAtLeast(StickyNoteItem.DEFAULT_HEIGHT)
        val fullH = StickyNoteItem.measureRequiredCardHeight(cleaned, safeWidth, style, measurer)
        if (fullH <= safeMaxH || maxNotes <= 1 || cleaned.isEmpty()) {
            val h = max(StickyNoteItem.DEFAULT_HEIGHT, min(fullH, safeMaxH))
            return listOf(
                StickyNoteItem(
                    rect = Rect(center.x - safeWidth / 2.0, center.y - h / 2.0, safeWidth, h),
                    color = color,
                    text = cleaned,
                    stickyKind = kind,
                    stickyStyle = style,
                ).also { it.bindMeasurer(measurer) },
            )
        }

        val blocks = splitAtomicStickyBlocks(cleaned)
        if (blocks.size <= 1) {
            val h = max(StickyNoteItem.DEFAULT_HEIGHT, min(fullH, safeMaxH))
            return listOf(
                StickyNoteItem(
                    rect = Rect(center.x - safeWidth / 2.0, center.y - h / 2.0, safeWidth, h),
                    color = color,
                    text = cleaned,
                    stickyKind = kind,
                    stickyStyle = style,
                ).also { it.bindMeasurer(measurer) },
            )
        }

        val chunks = ArrayList<String>(maxNotes)
        val current = ArrayList<String>()
        for (idx in blocks.indices) {
            val block = blocks[idx]
            if (chunks.size >= maxNotes - 1) {
                current.add(block)
                continue
            }
            val candidate = if (current.isEmpty()) block else (current + block).joinToString("\n\n")
            val candidateH = StickyNoteItem.measureRequiredCardHeight(candidate, safeWidth, style, measurer)
            if (current.isNotEmpty() && candidateH > safeMaxH) {
                chunks.add(current.joinToString("\n\n"))
                current.clear()
                current.add(block)
            } else {
                current.add(block)
            }
        }
        if (current.isNotEmpty()) {
            chunks.add(current.joinToString("\n\n"))
        }

        val gap = 18.0
        val totalW = chunks.size * safeWidth + (chunks.size - 1) * gap
        val startX = center.x - totalW / 2.0
        val measuredHeights = chunks.map { chunk ->
            val h = StickyNoteItem.measureRequiredCardHeight(chunk, safeWidth, style, measurer)
            max(StickyNoteItem.DEFAULT_HEIGHT, min(h, safeMaxH))
        }
        val topY = center.y - (measuredHeights.maxOrNull() ?: StickyNoteItem.DEFAULT_HEIGHT) / 2.0

        return chunks.mapIndexed { i, chunk ->
            val x = startX + i * (safeWidth + gap)
            StickyNoteItem(
                rect = Rect(x, topY, safeWidth, measuredHeights[i]),
                color = color,
                text = chunk,
                stickyKind = kind,
                stickyStyle = style,
            ).also { it.bindMeasurer(measurer) }
        }
    }

    /**
     * Cleans Quick Ask AI text for storage inside a [StickyNoteItem] WITHOUT breaking Markdown
     * headings, bold/italic, bullet/numbered lists, or LaTeX math (`$...$`, `$$...$$`, `\frac`, `\\`).
     */
    internal fun cleanQuickAskStickyText(markdown: String): String {
        val raw = markdown.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trim()
        if (raw.isEmpty()) return ""
        val lines = raw.split('\n')
        val unwrapped = if (lines.size >= 3 &&
            OUTER_TEXT_FENCE_OPEN.matches(lines.first().trim()) &&
            lines.last().trim() == "```" &&
            lines.subList(1, lines.lastIndex).none { it.trim().startsWith("```") }
        ) {
            lines.subList(1, lines.lastIndex).joinToString("\n").trim()
        } else {
            raw
        }
        return MarkdownMathNormalizer.normalizeAiMarkdownMath(unwrapped)
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    /**
     * Splits normalized Markdown into atomic blocks while keeping `$$...$$` display-math blocks
     * and fenced code blocks strictly intact so splitting across notes never corrupts a formula.
     */
    private fun splitAtomicStickyBlocks(markdown: String): List<String> {
        val lines = markdown.split('\n')
        val blocks = ArrayList<String>()
        val buf = ArrayList<String>()
        var inDisplayMath = false
        var inCodeFence = false

        fun flush() {
            val joined = buf.joinToString("\n").trim()
            if (joined.isNotEmpty()) blocks.add(joined)
            buf.clear()
        }

        for (line in lines) {
            val trimmed = line.trim()
            if (!inDisplayMath && trimmed.startsWith("```")) {
                inCodeFence = !inCodeFence
                buf.add(line)
                if (!inCodeFence) flush()
                continue
            }
            if (!inCodeFence && trimmed == "$$") {
                inDisplayMath = !inDisplayMath
                buf.add(line)
                if (!inDisplayMath) flush()
                continue
            }
            if (inDisplayMath || inCodeFence) {
                buf.add(line)
                continue
            }
            if (trimmed.isEmpty()) {
                flush()
            } else {
                // Start a fresh block before a Markdown heading so headings stay with their body
                if (trimmed.startsWith("#") && buf.isNotEmpty()) {
                    flush()
                }
                buf.add(line)
            }
        }
        flush()
        return blocks
    }

    // --- Internal Tree Construction & Layout Math ---

    private fun buildLayoutTree(
        node: ExpandedNode,
        depth: Int,
        branchNumber: Int?,
        branchColor: Rgba,
        topDown: Boolean,
        isRtl: Boolean,
        measurer: TextMeasurer,
        imageDir: java.io.File? = null,
        figureResolver: ((PdfFigureCropper.FigureTag, Double) -> ImageItem?)? = null,
    ): LayoutNode {
        val cardWidth = if (topDown) {
            when (depth) {
                0 -> TD_ROOT_WIDTH
                1 -> TD_BRANCH_WIDTH
                2 -> TD_SUB_WIDTH
                else -> TD_LEAF_WIDTH
            }
        } else {
            when (depth) {
                0 -> ROOT_WIDTH
                1 -> BRANCH_WIDTH
                2 -> SUB_BRANCH_WIDTH
                else -> LEAF_WIDTH
            }
        }
        val pointSize = if (topDown) {
            when (depth) {
                0 -> 18.0
                1 -> 15.0
                2 -> 13.5
                else -> 12.5
            }
        } else {
            when (depth) {
                0 -> 16.5
                1 -> 14.5
                2 -> 13.5
                else -> 12.5
            }
        }
        val cardMd = formatNodeMarkdown(
            node = node.data,
            depth = depth,
            branchNumber = if (topDown) branchNumber else null,
            isDetailLeaf = node.isDetailLeaf,
        )
        val fillAlpha = if (topDown) {
            when (depth) {
                0 -> 52
                1 -> 38
                2 -> 24
                else -> 16
            }
        } else {
            when (depth) {
                0 -> 48
                1 -> 36
                2 -> 24
                else -> 16
            }
        }
        val borderAlpha = if (topDown) {
            when (depth) {
                0 -> 235
                1 -> 215
                2 -> 170
                else -> 140
            }
        } else {
            when (depth) {
                0 -> 230
                1 -> 205
                else -> 165
            }
        }
        val borderW = if (topDown) {
            when (depth) {
                0 -> 3.0
                1 -> 2.4
                2 -> 1.7
                else -> 1.4
            }
        } else {
            when (depth) {
                0 -> 2.8
                1 -> 2.2
                else -> 1.6
            }
        }
        val corner = if (topDown) {
            when (depth) {
                0 -> 20.0
                1 -> 16.0
                2 -> 13.0
                else -> 11.0
            }
        } else {
            when (depth) {
                0 -> 18.0
                1 -> 15.0
                else -> 12.0
            }
        }

        val item = buildMarkdownCard(
            markdown = cardMd,
            wrapWidth = cardWidth - 2.0 * TextItem.PAD_X - if (node.data.stickers.isNotEmpty()) 42.0 else 0.0,
            pointSize = pointSize,
            fill = branchColor.withAlpha(fillAlpha),
            border = branchColor.withAlpha(borderAlpha),
            borderWidth = borderW,
            corner = corner,
            measurer = measurer,
            centerHeadings = depth == 0 || depth == 1,
            defaultBodyAlign = if (isRtl) ParaAlign.RIGHT else ParaAlign.LEFT,
        )
        val b = item.bounds()
        val visuals = resolveNodeVisualItems(node.data, (cardWidth - 20.0).coerceAtLeast(120.0), imageDir, figureResolver)
        val visualsExtraH = if (visuals.isEmpty()) 0.0 else visuals.sumOf { it.rect.h + 8.0 } + 4.0
        val childLayouts = node.children.mapIndexed { idx, child ->
            val childColor = if (depth == 0) BRANCH_PALETTE[idx % BRANCH_PALETTE.size] else branchColor
            val childBranchNum = if (depth == 0) idx + 1 else null
            buildLayoutTree(child, depth + 1, childBranchNum, childColor, topDown, isRtl, measurer, imageDir, figureResolver)
        }
        return LayoutNode(
            data = node.data,
            depth = depth,
            branchNumber = branchNumber,
            branchColor = branchColor,
            item = item,
            visuals = visuals,
            boxW = b.w,
            boxH = b.h + visualsExtraH,
            children = childLayouts,
        )
    }

    private fun buildMarkdownCard(
        markdown: String,
        wrapWidth: Double,
        pointSize: Double,
        fill: Rgba,
        border: Rgba,
        borderWidth: Double,
        corner: Double,
        measurer: TextMeasurer,
        centerHeadings: Boolean = false,
        defaultBodyAlign: ParaAlign = ParaAlign.LEFT,
    ): TextItem {
        // defaultColor = null so text automatically adapts to Light & Dark paper themes!
        val flow = TextItem.boxFlow(rgba = null, pointSize = pointSize, face = FontFace.SANS)
        val parsed = MarkdownParser.parse(MarkdownMathNormalizer.normalizeAiMarkdownMath(markdown))
        if (parsed.isNotEmpty()) {
            for (p in parsed) {
                val pText = p.plainText()
                p.align = when {
                    centerHeadings && p.headingLevel > 0 -> ParaAlign.CENTER
                    centerHeadings && p.list == ListKind.NONE && parsed.size == 1 -> ParaAlign.CENTER
                    DocumentMarkdownUtils.isPredominantlyArabic(pText) -> ParaAlign.RIGHT
                    else -> defaultBodyAlign
                }
            }
            flow.paragraphs.addAll(parsed)
        }
        val item = TextItem(
            pos = Pt(0.0, 0.0),
            width = wrapWidth.coerceAtLeast(TextItem.MIN_TEXT_WIDTH),
            autoWidth = false,
            flow = flow,
            measurer = measurer,
        )
        item.box = BoxStyle(
            fill = fill,
            border = border,
            borderWidth = borderWidth,
            corner = corner,
        )
        return item
    }

    internal fun numberedBranchTitle(rawTitle: String, branchNumber: Int): String {
        val clean = rawTitle.trim()
        if (clean.isEmpty()) return "$branchNumber."
        return if (LEADING_NUMBER_RE.containsMatchIn(clean)) clean else "$branchNumber. $clean"
    }

    /** Returns true only when wrapping [text] in `**...**` will not break existing Markdown bold, URLs, or LaTeX. */
    internal fun canWrapBold(text: String): Boolean {
        if (text.isBlank()) return false
        if ("**" in text) return false
        if (text.contains("http://", ignoreCase = true) || text.contains("https://", ignoreCase = true)) return false
        if ('$' in text) return false
        return true
    }

    internal fun formatNodeMarkdown(
        node: MindMapNode,
        depth: Int,
        branchNumber: Int?,
        isDetailLeaf: Boolean = false,
    ): String {
        val sb = StringBuilder()
        val cleanTitle = if (depth == 1 && branchNumber != null) {
            numberedBranchTitle(node.title, branchNumber)
        } else {
            node.title.trim()
        }
        when {
            isDetailLeaf -> {
                // Split "Term: explanation" into bold lead-in + readable body text, avoiding URLs/bold/LaTeX.
                val hasUrl = cleanTitle.contains("http://", ignoreCase = true) ||
                    cleanTitle.contains("https://", ignoreCase = true)
                val colonIdx = if (hasUrl) -1 else cleanTitle.indexOf(':')
                if (colonIdx in 2..40 && colonIdx < cleanTitle.lastIndex) {
                    val lead = cleanTitle.substring(0, colonIdx + 1).trim()
                    val rest = cleanTitle.substring(colonIdx + 1).trim()
                    if (canWrapBold(lead)) {
                        sb.append("**").append(lead).append("** ").append(rest)
                    } else {
                        sb.append(cleanTitle)
                    }
                } else {
                    sb.append(cleanTitle)
                }
            }
            depth == 0 -> sb.append("## ").append(cleanTitle)
            depth == 1 -> sb.append("### ").append(cleanTitle)
            else -> if (canWrapBold(cleanTitle)) {
                sb.append("**").append(cleanTitle).append("**")
            } else {
                sb.append(cleanTitle)
            }
        }
        if (node.bullets.isNotEmpty()) {
            sb.append('\n')
            for (b in node.bullets) {
                val trimmed = b.trim()
                if (trimmed.isNotEmpty()) {
                    sb.append("- ").append(trimmed).append('\n')
                }
            }
        }
        return sb.toString().trimEnd()
    }

    // --- Hierarchical TOP_DOWN Layout (Item 32) ---

    private fun depthIndentPx(depth: Int): Double = ((depth - 1).coerceIn(0, 3)) * TD_INDENT

    private fun computeTopDownWidths(root: LayoutNode) {
        for (branch in root.children) {
            var laneW = branch.boxW
            fun walk(n: LayoutNode) {
                val needed = depthIndentPx(n.depth) + n.boxW
                if (needed > laneW) laneW = needed
                for (c in n.children) walk(c)
            }
            walk(branch)
            branch.subtreeW = laneW
        }
        val rowW = if (root.children.isEmpty()) {
            0.0
        } else {
            root.children.sumOf { it.subtreeW } + TD_BRANCH_GAP * (root.children.size - 1)
        }
        root.subtreeW = max(root.boxW, rowW)
    }

    /**
     * Places the root card centered at the top, all numbered Depth-1 main branches in an aligned
     * horizontal row below it (RTL order for Arabic, LTR for English), and each branch's Depth 2+
     * descendants stacked vertically in its own dedicated horizontal lane (`subtreeW`) so overlap
     * between cards or neighboring branches is mathematically impossible.
     */
    private fun placeTopDownTree(
        root: LayoutNode,
        isRtl: Boolean,
        edges: MutableList<EdgeSpec>,
    ) {
        val branches = root.children
        val branchesRowW = if (branches.isEmpty()) {
            0.0
        } else {
            branches.sumOf { it.subtreeW } + TD_BRANCH_GAP * (branches.size - 1)
        }
        val totalW = max(root.boxW, branchesRowW)
        root.boxLeft = (totalW - root.boxW) / 2.0
        root.boxTop = 0.0

        if (branches.isEmpty()) return

        val branchRowY = root.boxH + TD_ROOT_V_GAP
        val orderedColumns = if (isRtl) branches.reversed() else branches
        var colLeft = (totalW - branchesRowW) / 2.0
        val childEdgeKind = if (isRtl) EdgeKind.TD_BRANCH_CHILD_RTL else EdgeKind.TD_BRANCH_CHILD_LTR

        for (branch in orderedColumns) {
            val colRight = colLeft + branch.subtreeW
            branch.boxLeft = if (isRtl) colRight - branch.boxW else colLeft
            branch.boxTop = branchRowY
            edges.add(EdgeSpec(root, branch, EdgeKind.TD_ROOT_TO_BRANCH))

            var cursorY = branchRowY + branch.boxH
            fun placeDescendants(parent: LayoutNode) {
                parent.children.forEachIndexed { idx, child ->
                    cursorY += if (child.depth == 2 && idx > 0) TD_SUB_GROUP_GAP else TD_CHILD_V_GAP
                    val indent = depthIndentPx(child.depth)
                    child.boxLeft = if (isRtl) colRight - indent - child.boxW else colLeft + indent
                    child.boxTop = cursorY
                    cursorY += child.boxH
                    edges.add(EdgeSpec(parent, child, childEdgeKind))
                    placeDescendants(child)
                }
            }
            placeDescendants(branch)

            colLeft += branch.subtreeW + TD_BRANCH_GAP
        }
    }

    // --- Horizontal & Bilateral Layouts (Optional User Modes) ---

    private fun computeSubtreeHeights(node: LayoutNode): Double {
        if (node.children.isEmpty()) {
            node.subtreeH = node.boxH
            return node.subtreeH
        }
        val gap = if (node.depth == 0) TOP_BRANCH_V_GAP else V_GAP
        var childrenSum = 0.0
        for ((idx, c) in node.children.withIndex()) {
            if (idx > 0) childrenSum += gap
            childrenSum += computeSubtreeHeights(c)
        }
        node.subtreeH = max(node.boxH, childrenSum)
        return node.subtreeH
    }

    private fun placeHalfTree(
        node: LayoutNode,
        anchorX: Double,
        topY: Double,
        goesRight: Boolean,
        edges: MutableList<EdgeSpec>,
    ) {
        node.boxLeft = if (goesRight) anchorX else anchorX - node.boxW
        node.boxTop = topY + (node.subtreeH - node.boxH) / 2.0

        if (node.children.isEmpty()) return

        val gap = if (node.depth == 0) TOP_BRANCH_V_GAP else V_GAP
        val childrenBlockH = node.children.sumOf { it.subtreeH } + gap * (node.children.size - 1)
        var cursorY = topY + (node.subtreeH - childrenBlockH) / 2.0
        val childAnchorX = if (goesRight) node.boxLeft + node.boxW + H_GAP else node.boxLeft - H_GAP
        val edgeKind = if (goesRight) EdgeKind.HORIZ_RIGHT else EdgeKind.HORIZ_LEFT

        for (child in node.children) {
            edges.add(EdgeSpec(node, child, edgeKind))
            placeHalfTree(child, childAnchorX, cursorY, goesRight, edges)
            cursorY += child.subtreeH + gap
        }
    }

    private fun placeBilateralTree(
        root: LayoutNode,
        edges: MutableList<EdgeSpec>,
    ) {
        val rightList = ArrayList<LayoutNode>()
        val leftList = ArrayList<LayoutNode>()
        var rightSum = 0.0
        var leftSum = 0.0

        for (child in root.children) {
            if (rightSum <= leftSum) {
                rightList.add(child)
                rightSum += child.subtreeH + if (rightList.size > 1) TOP_BRANCH_V_GAP else 0.0
            } else {
                leftList.add(child)
                leftSum += child.subtreeH + if (leftList.size > 1) TOP_BRANCH_V_GAP else 0.0
            }
        }

        val totalH = max(root.boxH, max(rightSum, leftSum))
        root.boxLeft = 0.0
        root.boxTop = (totalH - root.boxH) / 2.0

        var rightY = (totalH - rightSum) / 2.0
        val rightAnchorX = root.boxLeft + root.boxW + H_GAP
        for (child in rightList) {
            edges.add(EdgeSpec(root, child, EdgeKind.HORIZ_RIGHT))
            placeHalfTree(child, rightAnchorX, rightY, goesRight = true, edges = edges)
            rightY += child.subtreeH + TOP_BRANCH_V_GAP
        }

        var leftY = (totalH - leftSum) / 2.0
        val leftAnchorX = root.boxLeft - H_GAP
        for (child in leftList) {
            edges.add(EdgeSpec(root, child, EdgeKind.HORIZ_LEFT))
            placeHalfTree(child, leftAnchorX, leftY, goesRight = false, edges = edges)
            leftY += child.subtreeH + TOP_BRANCH_V_GAP
        }
    }

    private fun collectLayoutNodes(node: LayoutNode, out: MutableList<LayoutNode>) {
        out.add(node)
        for (c in node.children) collectLayoutNodes(c, out)
    }

    private fun collectAllText(node: MindMapNode): String {
        val sb = StringBuilder()
        fun walk(n: MindMapNode) {
            sb.append(n.title).append(' ')
            for (b in n.bullets) sb.append(b).append(' ')
            for (c in n.children) walk(c)
        }
        walk(node)
        return sb.toString()
    }

    /** Splits Markdown summary cleanly at heading boundaries (or paragraphs) so each card fits comfortably on a page. */
    internal fun splitMarkdownIntoSummaryCards(markdown: String, maxCharsPerCard: Int = 1600): List<String> {
        val cleaned = markdown.trim()
        if (cleaned.isEmpty()) return emptyList()
        val lines = cleaned.lines()
        val sections = ArrayList<String>()
        val cur = StringBuilder()

        fun flush() {
            val s = cur.toString().trim()
            if (s.isNotEmpty()) sections.add(s)
            cur.setLength(0)
        }

        for (line in lines) {
            val isMajorHeading = line.trimStart().startsWith("## ") || line.trimStart().startsWith("# ")
            if (isMajorHeading && cur.isNotBlank()) {
                flush()
            }
            if (cur.length + line.length + 1 > maxCharsPerCard && line.isBlank() && cur.isNotBlank()) {
                flush()
            }
            cur.append(line).append('\n')
        }
        flush()
        return sections
    }

    /** Utility used by unit tests to verify whether two axis-aligned rectangles strictly overlap. */
    internal fun rectsOverlap(a: Rect, b: Rect, tolerance: Double = 0.01): Boolean =
        a.left < b.right - tolerance &&
            a.right > b.left + tolerance &&
            a.top < b.bottom - tolerance &&
            a.bottom > b.top + tolerance
}
