package com.xnotes.platform

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.ImageData
import com.xnotes.core.model.ImageItem
import com.xnotes.core.util.DocumentKind
import com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Memory-safe PDF Figure Region Cropper for 2 GB RAM devices (`SM-T505N`).
 *
 * Parses `[figure:page=N,top=0.1,bottom=0.6]` tags (with optional `left`, `right`, and `src`
 * parameters) and renders ONLY the requested crop slice directly via [PdfRenderer] + [Matrix]
 * into a single bounded [Bitmap] (`<= 1024px`), immediately recycling it after PNG compression
 * and returning an [ImageItem] ready to embed in summaries, mind maps, or visual diagrams.
 */
object PdfFigureCropper {

    const val MAX_FIGURE_DIM_PX = 1024
    private const val MIN_FIGURE_DIM_PX = 24
    private const val MIN_NORMALIZED_SPAN = 0.04

    private val FIGURE_TAG_RE = Regex("\\[figure:([^\\]]+)]", RegexOption.IGNORE_CASE)

    data class FigureTag(
        val page1Based: Int,
        val top: Double,
        val bottom: Double,
        val left: Double = 0.0,
        val right: Double = 1.0,
        val sourceIndex: Int = 0,
    ) {
        fun toTagString(): String = buildString {
            append("[figure:page=").append(page1Based)
            if (sourceIndex > 0) append(",src=").append(sourceIndex + 1)
            if (left > 0.001) append(",left=").append(formatCoord(left))
            append(",top=").append(formatCoord(top))
            if (right < 0.999) append(",right=").append(formatCoord(right))
            append(",bottom=").append(formatCoord(bottom))
            append(']')
        }
    }

    data class FigureExtraction(
        val cleanedText: String,
        val tags: List<FigureTag>,
    )

    private fun formatCoord(v: Double): String =
        String.format(Locale.US, "%.2f", v.coerceIn(0.0, 1.0))

    /** Parses a single `[figure:...]` tag or inner body (`page=2,top=0.1,bottom=0.6`), or `null` if invalid. */
    fun parseTag(raw: String): FigureTag? {
        val trimmed = raw.trim()
        val body = if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            FIGURE_TAG_RE.matchEntire(trimmed)?.groupValues?.get(1) ?: return null
        } else {
            trimmed
        }
        val params = HashMap<String, String>(6)
        for (entry in body.split(',')) {
            val eq = entry.indexOf('=')
            if (eq <= 0) continue
            val k = entry.substring(0, eq).trim().lowercase()
            val v = entry.substring(eq + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) params[k] = v
        }
        val page = params["page"]?.toIntOrNull() ?: return null
        if (page < 1) return null
        val topRaw = params["top"]?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        val bottomRaw = params["bottom"]?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        val leftRaw = params["left"]?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
        val rightRaw = params["right"]?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 1.0
        val src1Based = params["src"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1

        val top = topRaw.coerceIn(0.0, 1.0)
        val bottom = bottomRaw.coerceIn(0.0, 1.0)
        val left = leftRaw.coerceIn(0.0, 1.0)
        val right = rightRaw.coerceIn(0.0, 1.0)

        if (bottom - top < MIN_NORMALIZED_SPAN || right - left < MIN_NORMALIZED_SPAN) return null
        return FigureTag(
            page1Based = page,
            top = top,
            bottom = bottom,
            left = left,
            right = right,
            sourceIndex = src1Based - 1,
        )
    }

    /** Extracts all valid `[figure:...]` tags from [text] and strips `[figure:...]` tokens from visible prose. */
    fun extractFigureTags(text: String): FigureExtraction {
        if (!text.contains("[figure:", ignoreCase = true)) {
            return FigureExtraction(text, emptyList())
        }
        val tags = ArrayList<FigureTag>()
        for (m in FIGURE_TAG_RE.findAll(text)) {
            parseTag(m.value)?.let(tags::add)
        }
        val cleaned = FIGURE_TAG_RE.replace(text, "")
            .replace(Regex("[ \\t]{2,}"), " ")
            .trim()
        return FigureExtraction(cleaned, tags)
    }

    /** Filters [sources] to only PDF-capable `.pdf` entries (`XnotesPdf` and standard PDFs). */
    fun pdfSourcesOf(sources: List<SourceSpec>): List<SourceSpec> =
        sources.filter { DocumentKind.ofName(it.name) == DocumentKind.PDF }

    /**
     * Computes target raster pixel dimensions `(widthPx, heightPx)` for a normalized crop of a
     * `(pageWidthPts × pageHeightPts)` PDF page, bounded strictly to `<= maxDimPx`.
     */
    internal fun computeCropRasterDimensions(
        pageWidthPts: Int,
        pageHeightPts: Int,
        tag: FigureTag,
        maxDimPx: Int = MAX_FIGURE_DIM_PX,
    ): Pair<Int, Int>? {
        if (pageWidthPts <= 0 || pageHeightPts <= 0) return null
        val cap = maxDimPx.coerceIn(MIN_FIGURE_DIM_PX, MAX_FIGURE_DIM_PX)
        val wPts = (tag.right - tag.left) * pageWidthPts.toDouble()
        val hPts = (tag.bottom - tag.top) * pageHeightPts.toDouble()
        if (wPts < 4.0 || hPts < 4.0) return null
        val scale = min(2.2, cap.toDouble() / max(wPts, hPts)).coerceAtLeast(0.2)
        val outW = (wPts * scale).roundToInt().coerceIn(MIN_FIGURE_DIM_PX, cap)
        val outH = (hPts * scale).roundToInt().coerceIn(MIN_FIGURE_DIM_PX, cap)
        return outW to outH
    }

    /**
     * Crops [tag] from the matching PDF in [sources] via [PdfRenderer] using a direct [Matrix]
     * slice (never allocating a full-page intermediate bitmap!), writes a compact PNG into
     * [targetDir], recycles the [Bitmap] immediately, and returns an [ImageItem].
     */
    fun cropToImageItem(
        context: Context,
        sources: List<SourceSpec>,
        tag: FigureTag,
        targetDir: File? = null,
        maxDisplayWidth: Double = 460.0,
        maxDimPx: Int = MAX_FIGURE_DIM_PX,
    ): ImageItem? {
        val pdfSources = pdfSourcesOf(sources)
        if (pdfSources.isEmpty()) return null
        val src = pdfSources.getOrNull(tag.sourceIndex) ?: pdfSources.first()
        val dir = targetDir?.takeIf { it.isDirectory || it.mkdirs() }
            ?: File(context.cacheDir, "allamnotes-pdf-figures").also { it.mkdirs() }

        val keyHash = sha256Hex("${src.uri}|${src.size}|${src.modified}|${tag.toTagString()}|$maxDimPx").take(20)
        val cachedFile = File(dir, "fig_${keyHash}.png")

        return runCatching {
            context.contentResolver.openFileDescriptor(Uri.parse(src.uri), "r")?.use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val pageIdx = tag.page1Based - 1
                    if (pageIdx !in 0 until renderer.pageCount) return@runCatching null
                    renderer.openPage(pageIdx).use { page ->
                        val (outW, outH) = computeCropRasterDimensions(page.width, page.height, tag, maxDimPx)
                            ?: return@runCatching null
                        if (!cachedFile.isFile || cachedFile.length() == 0L) {
                            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                            try {
                                bmp.eraseColor(Color.WHITE)
                                val x0 = (tag.left * page.width).toFloat()
                                val y0 = (tag.top * page.height).toFloat()
                                val wPts = ((tag.right - tag.left) * page.width).toFloat().coerceAtLeast(1f)
                                val hPts = ((tag.bottom - tag.top) * page.height).toFloat().coerceAtLeast(1f)
                                val matrix = Matrix().apply {
                                    postTranslate(-x0, -y0)
                                    postScale(outW / wPts, outH / hPts)
                                }
                                page.render(bmp, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                val tmp = File.createTempFile("fig_", ".tmp", dir)
                                try {
                                    FileOutputStream(tmp).use { fos ->
                                        check(bmp.compress(Bitmap.CompressFormat.PNG, 100, fos))
                                    }
                                    if (!tmp.renameTo(cachedFile) && (!cachedFile.isFile || cachedFile.length() == 0L)) {
                                        tmp.copyTo(cachedFile, overwrite = true)
                                    }
                                } finally {
                                    if (tmp.exists()) tmp.delete()
                                }
                            } finally {
                                if (!bmp.isRecycled) bmp.recycle()
                            }
                        }
                        val safeMaxW = maxDisplayWidth.coerceAtLeast(80.0)
                        val dispScale = min(1.0, safeMaxW / outW.toDouble())
                        val dispW = (outW * dispScale).coerceAtLeast(48.0)
                        val dispH = (outH * dispScale).coerceAtLeast(32.0)
                        ImageItem(
                            image = ImageData(cachedFile, outW, outH),
                            rect = Rect(0.0, 0.0, dispW, dispH),
                        )
                    }
                }
            }
        }.getOrNull()
    }

    /**
     * Renders a lightweight downsampled `RGB_565` preview [Bitmap] (`<= maxDimPx`) of a PDF page
     * (or cropped region when [cropTag] is non-null) for interactive UI previews.
     * Caller MUST recycle the returned [Bitmap] in `DisposableEffect.onDispose`.
     */
    fun renderPreviewBitmapRgb565(
        context: Context,
        sources: List<SourceSpec>,
        page1Based: Int,
        sourceIndex: Int = 0,
        cropTag: FigureTag? = null,
        maxDimPx: Int = 520,
    ): Bitmap? = runCatching {
        val pdfSources = pdfSourcesOf(sources)
        if (pdfSources.isEmpty()) return@runCatching null
        val src = pdfSources.getOrNull(sourceIndex) ?: pdfSources.first()
        context.contentResolver.openFileDescriptor(Uri.parse(src.uri), "r")?.use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                val pageIdx = (cropTag?.page1Based ?: page1Based) - 1
                if (pageIdx !in 0 until renderer.pageCount) return@runCatching null
                renderer.openPage(pageIdx).use { page ->
                    val tag = cropTag ?: FigureTag(page1Based = pageIdx + 1, top = 0.0, bottom = 1.0)
                    val (outW, outH) = computeCropRasterDimensions(page.width, page.height, tag, maxDimPx)
                        ?: return@runCatching null
                    // PdfRenderer requires ARGB_8888 target; immediately copy to half-memory RGB_565 and recycle ARGB_8888!
                    val argb = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                    try {
                        argb.eraseColor(Color.WHITE)
                        val x0 = (tag.left * page.width).toFloat()
                        val y0 = (tag.top * page.height).toFloat()
                        val wPts = ((tag.right - tag.left) * page.width).toFloat().coerceAtLeast(1f)
                        val hPts = ((tag.bottom - tag.top) * page.height).toFloat().coerceAtLeast(1f)
                        val matrix = Matrix().apply {
                            postTranslate(-x0, -y0)
                            postScale(outW / wPts, outH / hPts)
                        }
                        page.render(argb, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        argb.copy(Bitmap.Config.RGB_565, false)
                    } finally {
                        if (!argb.isRecycled) argb.recycle()
                    }
                }
            }
        }
    }.getOrNull()

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
