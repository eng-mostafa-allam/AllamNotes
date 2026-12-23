package com.xnotes.platform

import android.content.Context
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.ImageData
import com.xnotes.core.model.Page
import com.xnotes.core.model.PageEdge
import com.xnotes.core.model.PageMargins
import com.xnotes.core.model.StickyKind
import com.xnotes.core.model.StickyNoteItem
import com.xnotes.core.model.StickyStyle
import com.xnotes.core.model.sourceWidth
import com.xnotes.core.pal.TextMeasurer
import com.xnotes.ui.Editor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM-testable geometric plan for placing one page's visual margin items without overlapping
 * the page content box or overlapping the diagram against the sticky card.
 */
data class MarginLayoutPlan(
    val marginWidth: Double,
    val diagramRect: Rect?,
    val stickyRect: Rect,
    val stickerRect: Rect?,
)

/** Pre-rasterized assets and measurements for a single page ready for Main-thread insertion. */
data class PreparedMarginPage(
    val pageIndex: Int,
    val fullMarkdown: String,
    val stickyKind: StickyKind,
    val stickyStyle: StickyStyle,
    val stickyRequiredHeight: Double,
    val diagramImage: ImageData?,
    val diagramAspect: Double,
    val stickerImage: ImageData?,
)

data class MarginApplySummary(
    val appliedPages: Int,
    val skippedPages: Int,
)

/**
 * Computes zero-overlap margin placement and applies saved [AiMarginPageResult]s to an open paged
 * document (`.pdf` or `.xnote`) while strictly respecting 2 GB RAM limits (one page at a time,
 * PNG-to-disk + immediate `Bitmap.recycle()`).
 */
object AiMarginApplier {

    private const val DIAGRAM_STICKY_GAP = 12.0
    private const val STICKER_SIZE = 38.0
    private const val MAX_DIAGRAM_HEIGHT_FRACTION = 0.42

    /**
     * Pure JVM-testable margin layout calculator.
     *
     * Guarantees:
     * - For [PageEdge.RIGHT]: every placed rect stays at `left >= pageWidth` (never overlaps page).
     * - For [PageEdge.LEFT]: every placed rect stays at `right <= 0.0` (never overlaps page).
     * - When [hasDiagram] is true: `stickyRect.top >= diagramRect.bottom + 12.0` (zero overlap).
     * - Optional sticker sits neatly at the sticky card's top corner without covering body text or
     *   overlapping `diagramRect`.
     */
    fun computeMarginLayout(
        pageWidth: Double,
        pageHeight: Double,
        sourceWidth: Double,
        side: PageEdge,
        marginFraction: Double,
        hasDiagram: Boolean,
        diagramAspect: Double = 360.0 / 220.0,
        stickyRequiredHeight: Double = 220.0,
        hasSticker: Boolean = false,
    ): MarginLayoutPlan {
        val safeFraction = marginFraction.coerceIn(0.20, PageMargins.MAX)
        val rawMarginWidth = sourceWidth * safeFraction
        val pad = (rawMarginWidth * 0.06).coerceIn(10.0, 24.0)
        val marginWidth = max(rawMarginWidth, 120.0 + 2.0 * pad)
        val innerWidth = (marginWidth - 2.0 * pad).coerceAtLeast(120.0)

        val marginLeftX = when (side) {
            PageEdge.LEFT -> min(-marginWidth + pad, -innerWidth - pad)
            else -> pageWidth + pad
        }

        val diagramRect: Rect?
        val stickyTopY: Double
        if (hasDiagram) {
            val safeAspect = diagramAspect.coerceIn(0.4, 4.0)
            val maxDiagramH = (pageHeight * MAX_DIAGRAM_HEIGHT_FRACTION).coerceAtLeast(72.0)
            val naturalH = innerWidth / safeAspect
            val diagW: Double
            val diagH: Double
            if (naturalH <= maxDiagramH) {
                diagW = innerWidth
                diagH = naturalH
            } else {
                diagH = maxDiagramH
                diagW = (maxDiagramH * safeAspect).coerceAtMost(innerWidth)
            }
            val diagX = marginLeftX + (innerWidth - diagW) / 2.0
            diagramRect = Rect(diagX, pad, diagW, diagH)
            stickyTopY = diagramRect.bottom + DIAGRAM_STICKY_GAP
        } else {
            diagramRect = null
            stickyTopY = pad
        }

        val availableStickyH = (pageHeight - stickyTopY - pad).coerceAtLeast(StickyNoteItem.MIN_HEIGHT)
        val clampedStickyH = stickyRequiredHeight.coerceIn(StickyNoteItem.MIN_HEIGHT, availableStickyH)
        val stickyRect = Rect(marginLeftX, stickyTopY, innerWidth, clampedStickyH)

        val stickerRect = if (hasSticker) {
            val size = STICKER_SIZE.coerceAtMost(innerWidth * 0.28)
            val sx = (stickyRect.right - size - 6.0).coerceAtLeast(marginLeftX)
            val minSafeY = if (diagramRect != null) diagramRect.bottom + 2.0 else 4.0
            val sy = max(stickyRect.top - size * 0.20, minSafeY)
            Rect(sx, sy, size, size)
        } else {
            null
        }

        return MarginLayoutPlan(
            marginWidth = marginWidth,
            diagramRect = diagramRect,
            stickyRect = stickyRect,
            stickerRect = stickerRect,
        )
    }

    /** True if [page] already contains any item positioned inside the target [side] margin area. */
    fun pageHasMarginContent(page: Page, side: PageEdge): Boolean =
        page.items.any { item ->
            val b = item.bounds()
            when (side) {
                PageEdge.LEFT -> b.left < -8.0
                PageEdge.RIGHT -> b.right > page.width + 8.0
                else -> false
            }
        }

    internal fun formatStickyMarkdown(result: AiMarginPageResult): String {
        val title = result.title.trim()
        val body = result.summaryMarkdown.trim()
        if (title.isBlank()) return body
        if (body.isBlank()) return "**$title**"
        val firstLine = body.lineSequence().firstOrNull()?.trim()?.trimStart('#', '*', ' ') ?: ""
        return if (firstLine.equals(title, ignoreCase = true)) body else "**$title**\n\n$body"
    }

    private fun resolveStickerFileInDir(stickerId: String, imageDir: File): ImageData? {
        val normalized = AiVisualMarginGenerator.normalizeStickerId(stickerId) ?: return null
        val kind = BuiltInStickers.Kind.entries.firstOrNull { it.id == normalized } ?: return null
        val dir = imageDir.takeIf { it.isDirectory || it.mkdirs() } ?: return null
        val target = File(dir, "margin_sticker_${kind.id}.png")
        if (!target.isFile || target.length() == 0L) {
            val bytes = runCatching { BuiltInStickers.renderPngBytes(kind) }.getOrNull() ?: return null
            val tmp = runCatching { File.createTempFile("mstk_", ".tmp", dir) }.getOrNull() ?: return null
            try {
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(target) && (!target.isFile || target.length() == 0L)) {
                    tmp.copyTo(target, overwrite = true)
                }
            } catch (_: Throwable) {
                return null
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
        return ImageData(target, kind.exportW, kind.exportH)
    }

    /**
     * Loads saved page results for [job] on `Dispatchers.IO`, rasterizes SVGs and stickers one page
     * at a time into `editor.studyImageDir` with immediate bitmap recycling, measures sticky heights,
     * applies all items on `Dispatchers.Main`, and marks the job applied in [AiMarginStore].
     */
    suspend fun applyJobToOpenEditor(
        context: Context,
        editor: Editor,
        job: AiMarginJob,
        skipPagesWithExistingMarginContent: Boolean = true,
    ): MarginApplySummary {
        val appContext = context.applicationContext
        val store = AiMarginStore.get(appContext)
        val pagesSnapshot = withContext(Dispatchers.Main) {
            if (!editor.noteOpen || editor.canvasOpen || editor.readOnly) {
                emptyList()
            } else {
                editor.pagesSnapshot().map { it.sourceWidth }
            }
        }
        if (pagesSnapshot.isEmpty()) return MarginApplySummary(0, 0)

        val imageDir = editor.studyImageDir
        val measurer: TextMeasurer = editor.studyTextMeasurer

        val prepared = withContext(Dispatchers.IO) {
            val results = store.getPageResults(job.jobId)
            val list = ArrayList<PreparedMarginPage>(results.size)
            for (res in results) {
                val srcW = pagesSnapshot.getOrNull(res.pageIndex) ?: continue
                val rawMarginW = srcW * job.marginFraction.coerceIn(0.20, PageMargins.MAX)
                val pad = (rawMarginW * 0.06).coerceIn(10.0, 24.0)
                val innerW = (max(rawMarginW, 120.0 + 2.0 * pad) - 2.0 * pad).coerceAtLeast(120.0)

                val renderedDiagram = res.svgCode?.takeIf { it.isNotBlank() }?.let { svg ->
                    InlineSvgRenderer.renderToImageItem(
                        rawSvg = svg,
                        targetDir = imageDir,
                        maxDisplayWidth = innerW,
                        maxDimPx = InlineSvgRenderer.MAX_OUTPUT_DIM_PX,
                    )
                }
                val diagramImage = renderedDiagram?.image
                val diagramAspect = if (diagramImage != null && diagramImage.height > 0) {
                    diagramImage.width.toDouble() / diagramImage.height.toDouble()
                } else {
                    360.0 / 220.0
                }
                val stickerImage = res.stickerId?.takeIf { it.isNotBlank() }?.let { id ->
                    resolveStickerFileInDir(id, imageDir)
                }
                val fullMarkdown = formatStickyMarkdown(res)
                val requiredH = StickyNoteItem.measureRequiredCardHeight(
                    markdown = fullMarkdown,
                    cardWidth = innerW,
                    style = res.stickyStyle,
                    measurer = measurer,
                )
                list.add(
                    PreparedMarginPage(
                        pageIndex = res.pageIndex,
                        fullMarkdown = fullMarkdown,
                        stickyKind = job.stickyKind,
                        stickyStyle = res.stickyStyle,
                        stickyRequiredHeight = requiredH,
                        diagramImage = diagramImage,
                        diagramAspect = diagramAspect,
                        stickerImage = stickerImage,
                    ),
                )
            }
            list
        }

        val summary = withContext(Dispatchers.Main) {
            editor.applyVisualMarginPlan(
                side = job.side,
                marginFraction = job.marginFraction,
                pagePlacements = prepared,
                skipPagesWithExistingMarginContent = skipPagesWithExistingMarginContent,
            )
        }

        if (summary.appliedPages > 0 || (prepared.isNotEmpty() && summary.skippedPages == prepared.size)) {
            withContext(Dispatchers.IO) {
                store.markApplied(job.jobId)
            }
        }
        return summary
    }
}
