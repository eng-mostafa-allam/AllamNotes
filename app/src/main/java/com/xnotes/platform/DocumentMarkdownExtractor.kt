package com.xnotes.platform

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import com.xnotes.core.model.ConnectorItem
import com.xnotes.core.model.Document
import com.xnotes.core.model.ImageItem
import com.xnotes.core.model.MarkupType
import com.xnotes.core.model.Page
import com.xnotes.core.model.PdfKey
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.ShapeItem
import com.xnotes.core.model.Stroke
import com.xnotes.core.model.TextItem
import com.xnotes.core.model.autoTextColorForPaper
import com.xnotes.core.model.reflowTextForPaper
import com.xnotes.core.text.MarkdownMathNormalizer
import com.xnotes.core.util.DocumentKind
import com.xnotes.format.CanvasCodec
import com.xnotes.format.DocumentCodec
import com.xnotes.format.FileWindow
import com.xnotes.format.JsonPull
import com.xnotes.format.XnotesPdf
import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiProviderPreset
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.Reader
import java.nio.channels.Channels
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Hybrid Universal Markdown (`.md`) Extraction Engine (Idea 5).
 *
 * Supports `.pdf` (plain and `XnotesPdf`), `.xnote`, `.docx`, and `.xcanvas` with:
 * - Rich local extraction (PDFium text + outline, `Document.flow` incl. tables & LaTeX, `TextItem`,
 *   `ShapeItem.label`, `ConnectorItem.label`, `Document.bookmarks`, `Page.markups` highlighted with `==...==`).
 * - 3 user modes: [ExtractionMode.FAST_LOCAL], [ExtractionMode.SMART_HYBRID], [ExtractionMode.FULL_WITH_HANDWRITING].
 * - Per-page persistent caching & Resume via [AiMarkdownCache] (`filesDir/ai_cache/md_cache.db`).
 * - Strict 2 GB RAM safety: renders one page at a time (max 1280px, `RGB_565` for note/canvas pages,
 *   immediate `bitmap.recycle()` + `pdfDoc.trim()`), batches 3–4 JPEGs per Vision request, and
 *   streams the merged `.md` file via [BufferedWriter] into `filesDir/ai_cache/exports/`.
 */
object DocumentMarkdownExtractor {

    private const val VISION_BATCH_SIZE = 3
    private const val MAX_VISION_DIM_PX = 1280
    private const val VISION_JPEG_QUALITY = 78
    private const val MAX_OUTLINE_ENTRIES = 400

    /**
     * Resolves the Vision batch size for the configured providers (Item 33):
     * When the first eligible Vision provider is Groq (8K TPM free-tier ceiling), batches strictly
     * 1 page per request to prevent `HTTP 429` rate-limit errors.
     */
    internal fun visionBatchSizeFor(aiConfigs: List<AiApiConfig>): Int {
        val firstVision = aiConfigs.firstOrNull { it.isUsable && it.supportsVision } ?: return VISION_BATCH_SIZE
        val isGroq = firstVision.preset == AiProviderPreset.GROQ ||
            firstVision.baseUrl.lowercase().contains("api.groq.com")
        return if (isGroq) 1 else VISION_BATCH_SIZE
    }

    enum class ExtractionMode(val id: String) {
        FAST_LOCAL("fast_local"),
        SMART_HYBRID("smart_hybrid"),
        FULL_WITH_HANDWRITING("full_handwriting"),
    }

    data class SourceSpec(
        val uri: String,
        val name: String,
        val size: Long = 0L,
        val modified: Long = 0L,
        val parentDocId: String? = null,
    )

    /**
     * Inclusive 1-based page range `[startPage1Based, endPage1Based]` for single-file extraction (Item 4).
     */
    data class PageRange(
        val startPage1Based: Int,
        val endPage1Based: Int,
    ) {
        fun toZeroBasedRange(pageCount: Int): IntRange {
            if (pageCount <= 0) return IntRange.EMPTY
            val s = startPage1Based.coerceIn(1, pageCount)
            val e = endPage1Based.coerceIn(s, pageCount)
            return (s - 1)..(e - 1)
        }

        fun label(): String =
            if (startPage1Based == endPage1Based) "p. $startPage1Based" else "pp. $startPage1Based–$endPage1Based"
    }

    data class SkippedFile(
        val name: String,
        val reason: String,
    )

    data class OutlineItem(
        val title: String,
        val page: Int,
        val level: Int,
    )

    data class ExtractionReport(
        val outputFile: File,
        val title: String,
        val mode: ExtractionMode,
        val filesProcessed: Int,
        val totalPages: Int,
        val cachedPageHits: Int,
        val visionPagesUsed: Int,
        val skippedFiles: List<SkippedFile>,
        val outlines: List<OutlineItem>,
        val sourceSpecs: List<SourceSpec>,
        val outputBytes: Long,
        val visionWarning: String? = null,
        val pageRange: PageRange? = null,
    )

    data class CacheProbeSummary(
        val cachedPages: Int,
        val knownTotalPages: Int,
    )

    /**
     * Quickly probes the total page count of a single document without loading heavy bitmaps
     * or copying large PDFs (used by the Page Range UI selector in Explorer dialogs).
     */
    fun probeDocumentPageCount(context: Context, src: SourceSpec): Int {
        val kind = DocumentKind.ofName(src.name) ?: return 0
        return when (kind) {
            DocumentKind.PDF -> runCatching {
                context.contentResolver.openFileDescriptor(Uri.parse(src.uri), "r")?.use { pfd ->
                    PdfRenderer(pfd).use { it.pageCount }
                } ?: 0
            }.getOrDefault(0)

            DocumentKind.NOTE -> runCatching {
                context.contentResolver.openInputStream(Uri.parse(src.uri))?.use { raw ->
                    ZipInputStream(BufferedInputStream(raw)).use { zis ->
                        var ze = zis.nextEntry
                        while (ze != null) {
                            if (!ze.isDirectory && ze.name == "manifest.json") {
                                // O(1)-RAM streaming scan via JsonPull (never materialize multi-MB stroke manifests into DOM!)
                                return@use countManifestPagesStreaming(InputStreamReader(zis, Charsets.UTF_8))
                            }
                            zis.closeEntry()
                            ze = zis.nextEntry
                        }
                        0
                    }
                } ?: 0
            }.getOrDefault(0)

            DocumentKind.DOCX, DocumentKind.CANVAS, DocumentKind.MARKDOWN -> 1
        }
    }

    /**
     * Counts entries in a `.xnote` `manifest.json` `"pages"` array in O(1) heap using [JsonPull.skipValue],
     * avoiding loading huge handwritten stroke arrays into a String or `org.json` DOM on 2 GB RAM devices.
     */
    internal fun countManifestPagesStreaming(reader: Reader): Int {
        val jp = JsonPull(reader)
        if (jp.peek() != JsonPull.Token.BEGIN_OBJECT) return 0
        jp.beginObject()
        while (jp.hasNext()) {
            val name = jp.nextName()
            if (name == "pages" && jp.peek() == JsonPull.Token.BEGIN_ARRAY) {
                jp.beginArray()
                var count = 0
                while (jp.hasNext()) {
                    jp.skipValue()
                    count++
                }
                jp.endArray()
                return count
            } else {
                jp.skipValue()
            }
        }
        return 0
    }

    /** Fast lookup for the pre-export dialog to show how many pages are already cached. */
    fun probeCachedPages(
        context: Context,
        sources: List<SourceSpec>,
        mode: ExtractionMode,
        hasVisionApi: Boolean = false,
        pageRange: PageRange? = null,
    ): CacheProbeSummary {
        val cache = AiMarkdownCache.get(context)
        val excludeFallback = mode != ExtractionMode.FAST_LOCAL && hasVisionApi
        val range0Based = if (sources.size == 1 && pageRange != null && pageRange.startPage1Based >= 1 && pageRange.endPage1Based >= pageRange.startPage1Based) {
            (pageRange.startPage1Based - 1)..(pageRange.endPage1Based - 1)
        } else {
            null
        }
        var cached = 0
        var total = 0
        for (src in sources) {
            val meta = resolveSizeAndMtime(context, src)
            val docKey = cacheDocKey(src.uri)
            val (c, t) = cache.countValidCachedPages(
                docKey = docKey,
                mode = mode.id,
                fileSize = meta.first,
                fileMtime = meta.second,
                excludeLocalFallback = excludeFallback,
                pageRange0Based = range0Based,
            )
            cached += c
            total += t
        }
        return CacheProbeSummary(cached, total)
    }

    /**
     * Extracts and merges [sources] (in caller order) into a single clean `.md` file streamed to
     * `context.filesDir/ai_cache/exports/`, reusing & populating [AiMarkdownCache] page-by-page.
     */
    fun extractToMarkdownFile(
        context: Context,
        sources: List<SourceSpec>,
        mode: ExtractionMode,
        aiConfigs: List<AiApiConfig>,
        cancelled: () -> Boolean,
        onProgress: (phase: String, detail: String, processed: Int, total: Int, cachedHits: Int, visionPages: Int) -> Unit,
        pageRange: PageRange? = null,
    ): ExtractionReport {
        val cache = AiMarkdownCache.get(context)
        val exportsDir = cache.exportsDir()
        val effectivePageRange = if (sources.size == 1) pageRange else null
        val stem = if (sources.size == 1) {
            DocumentKind.stripSuffix(sources[0].name)
        } else {
            "Merged_${sources.size}_files"
        }
        val safeStem = stem.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().ifBlank { "AllamNotes_Export" }
        val outputFile = File(exportsDir, "${safeStem}_${System.currentTimeMillis()}.md")

        val skippedFiles = ArrayList<SkippedFile>()
        val allOutlines = ArrayList<OutlineItem>()
        var filesProcessed = 0
        var totalPages = 0
        var cachedHits = 0
        var visionPages = 0
        var visionWarning: String? = null
        var appliedRange: PageRange? = null

        val hasVisionApi = aiConfigs.any { it.isUsable && it.supportsVision }
        if (mode != ExtractionMode.FAST_LOCAL && !hasVisionApi) {
            visionWarning = "No Vision-capable AI API configured — ran local text extraction only."
        }

        // Keep exports folder tidy (keep last 8 exports max)
        pruneOldExports(exportsDir, maxKeep = 8)

        BufferedWriter(OutputStreamWriter(FileOutputStream(outputFile), Charsets.UTF_8), 32 * 1024).use { writer ->
            if (sources.size > 1) {
                writer.write("# Merged Study Notes (${sources.size} files)\n\n")
                writer.write("**Table of Files:**\n")
                sources.forEachIndexed { idx, s ->
                    writer.write("${idx + 1}. ${s.name}\n")
                }
                writer.write("\n---\n\n")
            }

            for ((fileIdx, src) in sources.withIndex()) {
                if (cancelled()) throw AiClient.CancelledException()
                val fileLabel = "[${fileIdx + 1}/${sources.size}] ${src.name}"
                onProgress("Extracting", fileLabel, fileIdx, sources.size, cachedHits, visionPages)

                val kind = DocumentKind.ofName(src.name)
                if (kind == null) {
                    skippedFiles.add(SkippedFile(src.name, "Unsupported file type"))
                    continue
                }

                val (fileSize, fileMtime) = resolveSizeAndMtime(context, src)
                val docKey = cacheDocKey(src.uri)

                val docResult = runCatching {
                    when (kind) {
                        DocumentKind.PDF -> extractPdfOrXnotesPdf(
                            context = context,
                            src = src,
                            docKey = docKey,
                            fileSize = fileSize,
                            fileMtime = fileMtime,
                            mode = mode,
                            aiConfigs = aiConfigs,
                            hasVisionApi = hasVisionApi,
                            cache = cache,
                            cancelled = cancelled,
                            pageRange = effectivePageRange,
                            onPageProgress = { doneInRange, rangeTotal, pageNum1Based, cAdd, vAdd ->
                                onProgress(
                                    "Extracting ${src.name}",
                                    "Page $pageNum1Based ($doneInRange / $rangeTotal)",
                                    doneInRange,
                                    rangeTotal,
                                    cachedHits + cAdd,
                                    visionPages + vAdd,
                                )
                            },
                        )

                        DocumentKind.NOTE -> extractXnoteFile(
                            context = context,
                            src = src,
                            docKey = docKey,
                            fileSize = fileSize,
                            fileMtime = fileMtime,
                            mode = mode,
                            aiConfigs = aiConfigs,
                            hasVisionApi = hasVisionApi,
                            cache = cache,
                            cancelled = cancelled,
                            pageRange = effectivePageRange,
                            onPageProgress = { doneInRange, rangeTotal, pageNum1Based, cAdd, vAdd ->
                                onProgress(
                                    "Extracting ${src.name}",
                                    "Page $pageNum1Based ($doneInRange / $rangeTotal)",
                                    doneInRange,
                                    rangeTotal,
                                    cachedHits + cAdd,
                                    visionPages + vAdd,
                                )
                            },
                        )

                        DocumentKind.DOCX -> extractDocxFile(
                            context = context,
                            src = src,
                            docKey = docKey,
                            fileSize = fileSize,
                            fileMtime = fileMtime,
                            mode = mode,
                            cache = cache,
                        )

                        DocumentKind.CANVAS -> extractCanvasFile(
                            context = context,
                            src = src,
                            docKey = docKey,
                            fileSize = fileSize,
                            fileMtime = fileMtime,
                            mode = mode,
                            aiConfigs = aiConfigs,
                            hasVisionApi = hasVisionApi,
                            cache = cache,
                            cancelled = cancelled,
                        )

                        DocumentKind.MARKDOWN -> extractMarkdownFile(
                            context = context,
                            src = src,
                        )
                    }
                }.getOrElse { err ->
                    if (err is AiClient.CancelledException) throw err
                    skippedFiles.add(SkippedFile(src.name, err.message ?: "Failed to read file"))
                    null
                }

                if (docResult == null) continue
                if (docResult.skipReason != null) {
                    skippedFiles.add(SkippedFile(src.name, docResult.skipReason))
                    continue
                }

                filesProcessed++
                totalPages += docResult.totalPages
                cachedHits += docResult.cachedHits
                visionPages += docResult.visionPages
                if (docResult.appliedPageRange != null) appliedRange = docResult.appliedPageRange
                if (docResult.visionWarning != null && visionWarning == null) {
                    visionWarning = docResult.visionWarning
                }
                allOutlines.addAll(docResult.outlines)

                // Stream document header + pages straight to disk via BufferedWriter!
                val docTitle = DocumentKind.stripSuffix(src.name)
                val rangeNote = docResult.appliedPageRange?.let { " (${it.label()})" }.orEmpty()
                writer.write("# $docTitle$rangeNote\n\n")
                if (docResult.outlines.isNotEmpty()) {
                    writer.write("## Table of Contents\n\n")
                    for (entry in docResult.outlines.take(80)) {
                        val indent = "  ".repeat(entry.level.coerceIn(0, 4))
                        val pageSuffix = if (entry.page >= 0) " (p. ${entry.page + 1})" else ""
                        writer.write("$indent- ${entry.title}$pageSuffix\n")
                    }
                    writer.write("\n")
                }

                if (docResult.docFlowMarkdown.isNotBlank()) {
                    writer.write(docResult.docFlowMarkdown)
                    writer.write("\n\n")
                }

                for ((pageIdx, pageMd) in docResult.pageMarkdowns) {
                    if (pageMd.isBlank()) continue
                    if (docResult.fullDocPageCount > 1) {
                        writer.write("## Page ${pageIdx + 1}\n\n")
                    }
                    writer.write(pageMd)
                    writer.write("\n\n")
                }
                if (fileIdx < sources.lastIndex) {
                    writer.write("---\n\n")
                }
                writer.flush()
            }
        }

        return ExtractionReport(
            outputFile = outputFile,
            title = safeStem,
            mode = mode,
            filesProcessed = filesProcessed,
            totalPages = totalPages,
            cachedPageHits = cachedHits,
            visionPagesUsed = visionPages,
            skippedFiles = skippedFiles,
            outlines = allOutlines,
            sourceSpecs = sources,
            outputBytes = outputFile.length(),
            visionWarning = visionWarning,
            pageRange = appliedRange,
        )
    }

    private data class SingleDocResult(
        val totalPages: Int,
        val fullDocPageCount: Int,
        val cachedHits: Int,
        val visionPages: Int,
        val outlines: List<OutlineItem>,
        val docFlowMarkdown: String,
        val pageMarkdowns: List<Pair<Int, String>>,
        val skipReason: String? = null,
        val visionWarning: String? = null,
        val appliedPageRange: PageRange? = null,
    )

    // --- 1. PDF & XnotesPdf Extraction ---

    private fun extractPdfOrXnotesPdf(
        context: Context,
        src: SourceSpec,
        docKey: String,
        fileSize: Long,
        fileMtime: Long,
        mode: ExtractionMode,
        aiConfigs: List<AiApiConfig>,
        hasVisionApi: Boolean,
        cache: AiMarkdownCache,
        cancelled: () -> Boolean,
        pageRange: PageRange?,
        onPageProgress: (doneInRange: Int, rangeTotal: Int, pageNum1Based: Int, cAdd: Int, vAdd: Int) -> Unit,
    ): SingleDocResult {
        val workDir = File(context.cacheDir, "md_extract_${System.nanoTime()}").apply { mkdirs() }
        val localPdfCopy = File(workDir, "input.pdf")
        var noteDoc: Document? = null
        var pdfDoc: PdfiumDocument? = null
        try {
            val uri = Uri.parse(src.uri)
            copyUriToFile(context, uri, localPdfCopy, cancelled)

            // Check if this PDF is an XnotesPdf carrying an embedded editable .xnote!
            noteDoc = tryReadEmbeddedNoteFromXnotesPdf(localPdfCopy, workDir)

            // Choose which PDF file to open with PDFium:
            // If noteDoc carries assets/source.pdf, open that clean source PDF (so PDFium reads crisp original text/images),
            // otherwise open localPdfCopy directly!
            val pdfForPdfium = noteDoc?.pdfFile?.takeIf { it.exists() && it.length() > 0L } ?: localPdfCopy
            pdfDoc = PdfiumDocument.open(pdfForPdfium)

            // Explicitly verify PdfiumDocument.error (PASSWORD / FORMAT / SECURITY)
            val openErr = pdfDoc.error
            if (openErr != null && noteDoc == null) {
                val reason = when (openErr) {
                    PdfOpenError.PASSWORD -> "Password-protected PDF (skipped)"
                    PdfOpenError.FORMAT -> "Corrupted or invalid PDF format (skipped)"
                    PdfOpenError.SECURITY -> "Encrypted/restricted PDF (skipped)"
                    else -> "Could not open PDF ($openErr)"
                }
                return SingleDocResult(0, 0, 0, 0, emptyList(), "", emptyList(), skipReason = reason)
            }

            val outlines = if (openErr == null) {
                pdfDoc.outline(MAX_OUTLINE_ENTRIES, PdfPriority.SEARCH)
                    .orEmpty()
                    .map { OutlineItem(it.title, it.destPage, it.level) }
            } else {
                emptyList()
            }

            if (noteDoc != null) {
                return extractPagedDocument(
                    doc = noteDoc,
                    pdfDoc = if (openErr == null) pdfDoc else null,
                    docKey = docKey,
                    fileSize = fileSize,
                    fileMtime = fileMtime,
                    outlines = outlines,
                    mode = mode,
                    aiConfigs = aiConfigs,
                    hasVisionApi = hasVisionApi,
                    cache = cache,
                    cancelled = cancelled,
                    pageRange = pageRange,
                    onPageProgress = onPageProgress,
                )
            }

            // Plain PDF extraction
            val pageCount = pdfDoc.pageCount
            if (pageCount <= 0) {
                return SingleDocResult(0, 0, 0, 0, outlines, "", emptyList(), skipReason = "Empty PDF (0 pages)")
            }
            val selectedRange = pageRange?.toZeroBasedRange(pageCount) ?: (0 until pageCount)
            val isPartialRange = pageRange != null && (selectedRange.first > 0 || selectedRange.last < pageCount - 1)
            val appliedRange = if (isPartialRange) PageRange(selectedRange.first + 1, selectedRange.last + 1) else null
            val filteredOutlines = filterOutlinesForRange(outlines, selectedRange, isPartialRange)
            val rangeTotal = (selectedRange.last - selectedRange.first + 1).coerceAtLeast(1)

            val pageSizes = pdfDoc.pageSizes(0, pageCount, PdfPriority.SEARCH) ?: FloatArray(0)
            val outlineJson = outlinesToJson(outlines)
            val canUseCache = fileSize > 0L && fileMtime > 0L
            val excludeFallback = mode != ExtractionMode.FAST_LOCAL && hasVisionApi
            val existingPages = if (canUseCache) {
                cache.prepareOrResumeDoc(docKey, mode.id, fileSize, fileMtime, outlineJson, pageCount, excludeLocalFallback = excludeFallback)
            } else {
                emptyMap()
            }

            var localCachedHits = 0
            var localVisionPages = 0
            var localVisionWarn: String? = null
            val visionBatchSize = visionBatchSizeFor(aiConfigs)
            val pageResults = LinkedHashMap<Int, String>(rangeTotal)
            val pendingVisionBatch = ArrayList<VisionPendingPage>(visionBatchSize)

            fun flushVisionBatch() {
                if (pendingVisionBatch.isEmpty()) return
                val outcome = processVisionBatch(
                    batch = pendingVisionBatch.toList(),
                    cancelled = cancelled,
                    runBatch = { subBatch -> runVisionBatch(aiConfigs, subBatch, cancelled) },
                    onPageReady = { res ->
                        pageResults[res.pageIndex] = res.markdownText
                        if (canUseCache) {
                            cache.savePage(docKey, mode.id, res.pageIndex, res.pageHash, res.markdownText, res.sourceKind)
                        }
                    },
                )
                localVisionPages += outcome.visionPagesUsed
                if (outcome.warning != null && localVisionWarn == null) {
                    localVisionWarn = outcome.warning
                }
                pendingVisionBatch.clear()
            }

            var doneInRange = 0
            for (p in selectedRange) {
                if (cancelled()) throw AiClient.CancelledException()
                doneInRange++
                val cached = existingPages[p]
                if (cached != null) {
                    pageResults[p] = cached.markdownText
                    localCachedHits++
                    onPageProgress(doneInRange, rangeTotal, p + 1, localCachedHits, localVisionPages)
                    continue
                }

                val key = PdfKey.of(p, 0)
                val rawText = pdfDoc.searchText(key, PdfPriority.SEARCH)?.text.orEmpty()
                val normText = DocumentMarkdownUtils.normalizeExtractedText(rawText)
                val pw = pageSizes.getOrElse(p * 2) { 595f }
                val ph = pageSizes.getOrElse(p * 2 + 1) { 842f }

                val pageWantsVision = mode != ExtractionMode.FAST_LOCAL && run {
                    val imgRects = pdfDoc.imageRects(key, PdfPriority.SEARCH)
                    DocumentMarkdownUtils.pageNeedsVisionHybrid(rawText, imgRects, pw, ph)
                }

                if (pageWantsVision && hasVisionApi) {
                    val b64 = renderPdfPageToBase64Jpeg(pdfDoc, key, pw, ph, overlayPage = null)
                    pdfDoc.trim()
                    if (b64 != null) {
                        pendingVisionBatch.add(
                            VisionPendingPage(
                                pageIndex = p,
                                base64Jpeg = b64,
                                localFallback = normText,
                                localSupplement = "",
                                pageHash = quickHash("pdf:$p:${normText.length}"),
                            ),
                        )
                        if (pendingVisionBatch.size >= visionBatchSize) {
                            flushVisionBatch()
                        }
                    } else {
                        pageResults[p] = normText
                        if (canUseCache) cache.savePage(docKey, mode.id, p, quickHash(normText), normText, AiMarkdownCache.SOURCE_LOCAL_FALLBACK)
                    }
                } else {
                    // Item 11: If the page needed Vision under this mode but no Vision API was configured yet,
                    // tag it as SOURCE_LOCAL_FALLBACK so resuming after adding a Vision API retries it!
                    val sourceKind = resolveLocalOnlySourceKind(pageWantsVision)
                    pageResults[p] = normText
                    if (canUseCache) cache.savePage(docKey, mode.id, p, quickHash(normText), normText, sourceKind)
                    if (doneInRange % 10 == 0) pdfDoc.trim()
                }
                onPageProgress(doneInRange, rangeTotal, p + 1, localCachedHits, localVisionPages)
            }
            flushVisionBatch()
            if (canUseCache) cache.finishDoc(docKey, mode.id, outlineJson, pageCount)

            val ordered = selectedRange.map { it to pageResults[it].orEmpty() }
            return SingleDocResult(
                totalPages = rangeTotal,
                fullDocPageCount = pageCount,
                cachedHits = localCachedHits,
                visionPages = localVisionPages,
                outlines = filteredOutlines,
                docFlowMarkdown = "",
                pageMarkdowns = ordered,
                visionWarning = localVisionWarn,
                appliedPageRange = appliedRange,
            )
        } finally {
            runCatching { pdfDoc?.close() }
            runCatching { noteDoc?.pdfFile?.delete() }
            runCatching { workDir.deleteRecursively() }
        }
    }

    // --- 2. .xnote Extraction ---

    private fun extractXnoteFile(
        context: Context,
        src: SourceSpec,
        docKey: String,
        fileSize: Long,
        fileMtime: Long,
        mode: ExtractionMode,
        aiConfigs: List<AiApiConfig>,
        hasVisionApi: Boolean,
        cache: AiMarkdownCache,
        cancelled: () -> Boolean,
        pageRange: PageRange?,
        onPageProgress: (doneInRange: Int, rangeTotal: Int, pageNum1Based: Int, cAdd: Int, vAdd: Int) -> Unit,
    ): SingleDocResult {
        val workDir = File(context.cacheDir, "md_xnote_${System.nanoTime()}").apply { mkdirs() }
        val pdfDir = File(workDir, "pdf").apply { mkdirs() }
        val imgDir = File(workDir, "img").apply { mkdirs() }
        var pdfDoc: PdfiumDocument? = null
        try {
            val codec = DocumentCodec(AndroidImageCodec(), AndroidTextMeasurer())
            val doc = context.contentResolver.openInputStream(Uri.parse(src.uri))?.use { raw ->
                codec.read(BufferedInputStream(raw), pdfDir, imgDir)
            } ?: return SingleDocResult(0, 0, 0, 0, emptyList(), "", emptyList(), skipReason = "Could not read .xnote file")

            val sourcePdfFile = doc.pdfFile?.takeIf { it.exists() && it.length() > 0L }
            val outlines = if (sourcePdfFile != null) {
                pdfDoc = PdfiumDocument.open(sourcePdfFile)
                if (pdfDoc.error == null) {
                    pdfDoc.outline(MAX_OUTLINE_ENTRIES, PdfPriority.SEARCH)
                        .orEmpty()
                        .map { OutlineItem(it.title, it.destPage, it.level) }
                } else {
                    emptyList()
                }
            } else {
                emptyList()
            }

            return extractPagedDocument(
                doc = doc,
                pdfDoc = pdfDoc?.takeIf { it.error == null },
                docKey = docKey,
                fileSize = fileSize,
                fileMtime = fileMtime,
                outlines = outlines,
                mode = mode,
                aiConfigs = aiConfigs,
                hasVisionApi = hasVisionApi,
                cache = cache,
                cancelled = cancelled,
                pageRange = pageRange,
                onPageProgress = onPageProgress,
            )
        } finally {
            runCatching { pdfDoc?.close() }
            runCatching { workDir.deleteRecursively() }
        }
    }

    /**
     * Shared extractor for both `.xnote` and `XnotesPdf` documents:
     * Combines `Document.flow`, `TextItem`, `ShapeItem.label`, `ConnectorItem.label`,
     * `Document.bookmarks`, `Page.markups` (`==...==`), underlying PDF text, and optional Vision AI!
     */
    private fun extractPagedDocument(
        doc: Document,
        pdfDoc: PdfiumDocument?,
        docKey: String,
        fileSize: Long,
        fileMtime: Long,
        outlines: List<OutlineItem>,
        mode: ExtractionMode,
        aiConfigs: List<AiApiConfig>,
        hasVisionApi: Boolean,
        cache: AiMarkdownCache,
        cancelled: () -> Boolean,
        pageRange: PageRange?,
        onPageProgress: (doneInRange: Int, rangeTotal: Int, pageNum1Based: Int, cAdd: Int, vAdd: Int) -> Unit,
    ): SingleDocResult {
        val pageCount = doc.pages.size.coerceAtLeast(1)
        val selectedRange = pageRange?.toZeroBasedRange(pageCount) ?: (0 until pageCount)
        val isPartialRange = pageRange != null && (selectedRange.first > 0 || selectedRange.last < pageCount - 1)
        val appliedRange = if (isPartialRange) PageRange(selectedRange.first + 1, selectedRange.last + 1) else null
        val rangeTotal = (selectedRange.last - selectedRange.first + 1).coerceAtLeast(1)

        val bookmarksByPage = doc.bookmarks.groupBy { it.page }
        val docFlowMd = if (!isPartialRange || selectedRange.first == 0) {
            DocumentMarkdownUtils.flowToMarkdown(doc.flow)
        } else {
            ""
        }
        val pdfPageSizes = pdfDoc?.let { it.pageSizes(0, it.pageCount, PdfPriority.SEARCH) } ?: FloatArray(0)

        // Merge PDF outline with user bookmarks if PDF outline is empty
        val effectiveOutlines = if (outlines.isNotEmpty()) {
            outlines
        } else {
            doc.bookmarks.map { OutlineItem(it.label, it.page, 0) }
        }
        val filteredOutlines = filterOutlinesForRange(effectiveOutlines, selectedRange, isPartialRange)
        val outlineJson = outlinesToJson(effectiveOutlines)
        val canUseCache = fileSize > 0L && fileMtime > 0L
        val excludeFallback = mode != ExtractionMode.FAST_LOCAL && hasVisionApi
        val existingPages = if (canUseCache) {
            cache.prepareOrResumeDoc(docKey, mode.id, fileSize, fileMtime, outlineJson, pageCount, excludeLocalFallback = excludeFallback)
        } else {
            emptyMap()
        }

        var localCachedHits = 0
        var localVisionPages = 0
        var localVisionWarn: String? = null
        val visionBatchSize = visionBatchSizeFor(aiConfigs)
        val pageResults = LinkedHashMap<Int, String>(rangeTotal)
        val pendingVisionBatch = ArrayList<VisionPendingPage>(visionBatchSize)

        fun flushVisionBatch() {
            if (pendingVisionBatch.isEmpty()) return
            val outcome = processVisionBatch(
                batch = pendingVisionBatch.toList(),
                cancelled = cancelled,
                runBatch = { subBatch -> runVisionBatch(aiConfigs, subBatch, cancelled) },
                onPageReady = { res ->
                    pageResults[res.pageIndex] = res.markdownText
                    if (canUseCache) {
                        cache.savePage(docKey, mode.id, res.pageIndex, res.pageHash, res.markdownText, res.sourceKind)
                    }
                },
            )
            localVisionPages += outcome.visionPagesUsed
            if (outcome.warning != null && localVisionWarn == null) {
                localVisionWarn = outcome.warning
            }
            pendingVisionBatch.clear()
        }

        var doneInRange = 0
        for (pIdx in selectedRange) {
            val page = doc.pages.getOrNull(pIdx) ?: continue
            if (cancelled()) throw AiClient.CancelledException()
            doneInRange++
            val cached = existingPages[pIdx]
            if (cached != null) {
                pageResults[pIdx] = cached.markdownText
                localCachedHits++
                onPageProgress(doneInRange, rangeTotal, pIdx + 1, localCachedHits, localVisionPages)
                continue
            }

            // 1. Extract local rich note overlays (bookmarks, TextItems, Shape/Connector labels, Page.markups!)
            val overlayNotes = extractPageOverlayMarkdown(page, bookmarksByPage[pIdx].orEmpty())

            // 2. Extract underlying PDF page text if this page has a PDF background
            val pdfKey = page.pdfKey
            val rawPdfText = if (pdfDoc != null && pdfKey != null) {
                pdfDoc.searchText(pdfKey, PdfPriority.SEARCH)?.text.orEmpty()
            } else {
                ""
            }
            val normPdfText = DocumentMarkdownUtils.normalizeExtractedText(rawPdfText)

            val localCombined = buildString {
                if (normPdfText.isNotBlank()) append(normPdfText).append("\n\n")
                if (overlayNotes.isNotBlank()) append(overlayNotes)
            }.trim()

            // 3. Determine whether Vision AI should process this page
            val hasHandwritingOrImages = page.items.any { it is Stroke || it is ImageItem }
            val pageWantsVision = when {
                mode == ExtractionMode.FAST_LOCAL -> false
                mode == ExtractionMode.FULL_WITH_HANDWRITING && hasHandwritingOrImages -> true
                pdfDoc != null && pdfKey != null -> {
                    val srcIdx = PdfKey.index(pdfKey)
                    val pw = pdfPageSizes.getOrElse(srcIdx * 2) { 595f }
                    val ph = pdfPageSizes.getOrElse(srcIdx * 2 + 1) { 842f }
                    val imgRects = pdfDoc.imageRects(pdfKey, PdfPriority.SEARCH)
                    DocumentMarkdownUtils.pageNeedsVisionHybrid(rawPdfText, imgRects, pw, ph)
                }
                else -> {
                    // Blank note page with no PDF background: send to Vision in SMART_HYBRID if it has handwriting & almost no typed text
                    hasHandwritingOrImages && localCombined.count { it.isLetterOrDigit() } < 35
                }
            }

            if (pageWantsVision && hasVisionApi) {
                val b64 = if (pdfDoc != null && pdfKey != null) {
                    val srcIdx = PdfKey.index(pdfKey)
                    val pw = pdfPageSizes.getOrElse(srcIdx * 2) { 595f }
                    val ph = pdfPageSizes.getOrElse(srcIdx * 2 + 1) { 842f }
                    val overlayForVision = if (mode == ExtractionMode.FULL_WITH_HANDWRITING || hasHandwritingOrImages) page else null
                    renderPdfPageToBase64Jpeg(pdfDoc, pdfKey, pw, ph, overlayPage = overlayForVision).also {
                        pdfDoc.trim()
                    }
                } else {
                    renderBlankNotePageToBase64JpegRgb565(page)
                }

                if (b64 != null) {
                    pendingVisionBatch.add(
                        VisionPendingPage(
                            pageIndex = pIdx,
                            base64Jpeg = b64,
                            localFallback = localCombined,
                            localSupplement = overlayNotes,
                            pageHash = quickHash("note:$pIdx:${page.items.size}:${localCombined.length}"),
                        ),
                    )
                    if (pendingVisionBatch.size >= visionBatchSize) {
                        flushVisionBatch()
                    }
                } else {
                    pageResults[pIdx] = localCombined
                    if (canUseCache) cache.savePage(docKey, mode.id, pIdx, quickHash(localCombined), localCombined, AiMarkdownCache.SOURCE_LOCAL_FALLBACK)
                }
            } else {
                // Item 11: Tag Vision-needing pages extracted without a Vision API as SOURCE_LOCAL_FALLBACK
                // so adding a Vision API later automatically re-extracts them on resume.
                val sourceKind = resolveLocalOnlySourceKind(pageWantsVision)
                pageResults[pIdx] = localCombined
                if (canUseCache) cache.savePage(docKey, mode.id, pIdx, quickHash(localCombined), localCombined, sourceKind)
                if (pdfDoc != null && doneInRange % 10 == 0) pdfDoc.trim()
            }

            onPageProgress(doneInRange, rangeTotal, pIdx + 1, localCachedHits, localVisionPages)
        }
        flushVisionBatch()
        if (canUseCache) cache.finishDoc(docKey, mode.id, outlineJson, pageCount)

        val ordered = selectedRange.map { it to pageResults[it].orEmpty() }
        return SingleDocResult(
            totalPages = rangeTotal,
            fullDocPageCount = pageCount,
            cachedHits = localCachedHits,
            visionPages = localVisionPages,
            outlines = filteredOutlines,
            docFlowMarkdown = docFlowMd,
            pageMarkdowns = ordered,
            visionWarning = localVisionWarn,
            appliedPageRange = appliedRange,
        )
    }

    private fun extractPageOverlayMarkdown(
        page: Page,
        bookmarks: List<com.xnotes.core.model.Bookmark>,
    ): String {
        val sb = StringBuilder()
        if (bookmarks.isNotEmpty()) {
            for (bm in bookmarks) {
                if (bm.label.isNotBlank()) {
                    sb.append("### Bookmark: ").append(bm.label.trim()).append("\n\n")
                }
            }
        }

        // Sort visual items top-to-bottom, left-to-right for natural reading order
        val sortedItems = page.items.sortedWith(compareBy({ it.bounds().top }, { it.bounds().left }))
        for (item in sortedItems) {
            when (item) {
                is TextItem -> {
                    val md = DocumentMarkdownUtils.flowToMarkdown(item.flow)
                    if (md.isNotBlank()) sb.append(md).append("\n\n")
                }
                is ShapeItem -> {
                    val label = item.label?.text?.trim().orEmpty()
                    if (label.isNotEmpty()) sb.append("- **Shape:** ").append(label).append('\n')
                }
                is ConnectorItem -> {
                    val label = item.label?.text?.trim().orEmpty()
                    if (label.isNotEmpty()) sb.append("- **Link:** ").append(label).append('\n')
                }
                else -> Unit
            }
        }

        // Page.markups: highlighted PDF text tagged with ==...== and optional notes
        val markups = page.markups.filter { it.text.isNotBlank() || !it.note.isNullOrBlank() }
        if (markups.isNotEmpty()) {
            sb.append("\n> [!IMPORTANT]\n> **Highlighted Points:**\n")
            for (m in markups) {
                val txt = DocumentMarkdownUtils.normalizeExtractedText(m.text)
                val note = m.note?.trim().orEmpty()
                val formatted = when (m.type) {
                    MarkupType.HIGHLIGHT -> if (txt.isNotEmpty()) "==$txt==" else ""
                    MarkupType.STRIKEOUT -> if (txt.isNotEmpty()) "~~$txt~~" else ""
                    else -> if (txt.isNotEmpty()) "**$txt**" else ""
                }
                if (formatted.isNotEmpty() || note.isNotEmpty()) {
                    sb.append("> - ").append(formatted)
                    if (note.isNotEmpty()) {
                        if (formatted.isNotEmpty()) sb.append(" — *Note:* ")
                        sb.append(note)
                    }
                    sb.append('\n')
                }
            }
            sb.append('\n')
        }
        return sb.toString().trim()
    }

    // --- 3. .docx Extraction ---

    private fun extractDocxFile(
        context: Context,
        src: SourceSpec,
        docKey: String,
        fileSize: Long,
        fileMtime: Long,
        mode: ExtractionMode,
        cache: AiMarkdownCache,
    ): SingleDocResult {
        val canUseCache = fileSize > 0L && fileMtime > 0L
        val existing = if (canUseCache) cache.prepareOrResumeDoc(docKey, mode.id, fileSize, fileMtime, "", 1) else emptyMap()
        existing[0]?.let { cached ->
            return SingleDocResult(1, 1, 1, 0, emptyList(), "", listOf(0 to cached.markdownText))
        }
        var md = ""
        context.contentResolver.openInputStream(Uri.parse(src.uri))?.use { raw ->
            ZipInputStream(BufferedInputStream(raw)).use { zis ->
                var ze = zis.nextEntry
                while (ze != null) {
                    if (!ze.isDirectory && ze.name == "word/document.xml") {
                        md = DocumentMarkdownUtils.parseDocxDocumentXmlToMarkdown(zis)
                        break
                    }
                    zis.closeEntry()
                    ze = zis.nextEntry
                }
            }
        }
        if (canUseCache) {
            cache.savePage(docKey, mode.id, 0, quickHash(md), md, "local_docx")
            cache.finishDoc(docKey, mode.id, "", 1)
        }
        return SingleDocResult(1, 1, 0, 0, emptyList(), "", listOf(0 to md))
    }

    // --- 3b. .md Direct Extraction (Item 27 — instant text read, zero OCR, zero Vision API) ---

    private const val MAX_MARKDOWN_EXTRACT_BYTES = 2 * 1024 * 1024

    /**
     * Pure JVM-testable bounded UTF-8 reader for `.md` files: strips UTF-8 BOM, enforces
     * [maxBytes] (2 MB default for 2 GB RAM safety), and normalizes LaTeX math delimiters.
     * Returns null when the stream exceeds [maxBytes].
     */
    internal fun readMarkdownStreamDirect(
        input: java.io.InputStream,
        maxBytes: Int = MAX_MARKDOWN_EXTRACT_BYTES,
    ): String? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > maxBytes) return null
        }
        val raw = String(out.toByteArray(), Charsets.UTF_8).removePrefix("\uFEFF")
        return MarkdownMathNormalizer.normalizeAiMarkdownMath(raw).trim()
    }

    private fun extractMarkdownFile(
        context: Context,
        src: SourceSpec,
    ): SingleDocResult {
        val md = context.contentResolver.openInputStream(Uri.parse(src.uri))?.use { raw ->
            readMarkdownStreamDirect(raw)
        } ?: return SingleDocResult(
            totalPages = 0,
            fullDocPageCount = 0,
            cachedHits = 0,
            visionPages = 0,
            outlines = emptyList(),
            docFlowMarkdown = "",
            pageMarkdowns = emptyList(),
            skipReason = "Markdown file could not be read or exceeds 2 MB safety limit.",
        )
        return SingleDocResult(
            totalPages = 1,
            fullDocPageCount = 1,
            cachedHits = 0,
            visionPages = 0,
            outlines = emptyList(),
            docFlowMarkdown = "",
            pageMarkdowns = listOf(0 to md),
        )
    }

    // --- 4. .xcanvas Extraction ---

    private fun extractCanvasFile(
        context: Context,
        src: SourceSpec,
        docKey: String,
        fileSize: Long,
        fileMtime: Long,
        mode: ExtractionMode,
        aiConfigs: List<AiApiConfig>,
        hasVisionApi: Boolean,
        cache: AiMarkdownCache,
        cancelled: () -> Boolean,
    ): SingleDocResult {
        val canUseCache = fileSize > 0L && fileMtime > 0L
        val excludeFallback = mode != ExtractionMode.FAST_LOCAL && hasVisionApi
        val existing = if (canUseCache) {
            cache.prepareOrResumeDoc(docKey, mode.id, fileSize, fileMtime, "", 1, excludeLocalFallback = excludeFallback)
        } else {
            emptyMap()
        }
        existing[0]?.let { cached ->
            return SingleDocResult(1, 1, 1, 0, emptyList(), "", listOf(0 to cached.markdownText))
        }
        val imgDir = File(context.cacheDir, "md_canvas_${System.nanoTime()}").apply { mkdirs() }
        try {
            val measurer = AndroidTextMeasurer()
            val codec = CanvasCodec(AndroidImageCodec(), measurer)
            val doc = context.contentResolver.openInputStream(Uri.parse(src.uri))?.use { raw ->
                codec.read(BufferedInputStream(raw), imgDir)
            } ?: return SingleDocResult(0, 0, 0, 0, emptyList(), "", emptyList(), skipReason = "Could not read .xcanvas file")
            val paper = doc.background.paperColor ?: Rgba(255, 255, 255, 255)
            measurer.autoTextColor = { autoTextColorForPaper(paper) }
            reflowTextForPaper(doc.items, paper)

            val sb = StringBuilder()
            if (doc.waypoints.isNotEmpty()) {
                sb.append("### Canvas Views\n")
                for (wp in doc.waypoints) {
                    if (wp.name.isNotBlank()) sb.append("- ").append(wp.name.trim()).append('\n')
                }
                sb.append('\n')
            }
            val sorted = doc.items.sortedWith(compareBy({ it.bounds().top }, { it.bounds().left }))
            for (item in sorted) {
                when (item) {
                    is TextItem -> {
                        val md = DocumentMarkdownUtils.flowToMarkdown(item.flow).trim()
                        if (md.isNotEmpty()) sb.append(md).append("\n\n")
                    }
                    is ShapeItem -> {
                        val lbl = item.label?.text?.trim().orEmpty()
                        if (lbl.isNotEmpty()) sb.append("- **Node:** ").append(lbl).append('\n')
                    }
                    is ConnectorItem -> {
                        val lbl = item.label?.text?.trim().orEmpty()
                        if (lbl.isNotEmpty()) sb.append("  - *Connection:* ").append(lbl).append('\n')
                    }
                    else -> Unit
                }
            }
            var finalMd = sb.toString().trim()
            var visionUsed = 0
            var visionWarn: String? = null

            // Optional Vision AI for handwritten canvases in FULL_WITH_HANDWRITING (or SMART_HYBRID when no labels exist)
            val hasStrokesOrImages = doc.items.any { it is Stroke || it is ImageItem }
            val pageWantsVision = hasStrokesOrImages && (
                mode == ExtractionMode.FULL_WITH_HANDWRITING ||
                    (mode == ExtractionMode.SMART_HYBRID && finalMd.length < 35)
                )
            if (cancelled()) throw AiClient.CancelledException()
            if (pageWantsVision && hasVisionApi) {
                val b64 = renderCanvasToBase64JpegRgb565(doc)
                if (b64 != null) {
                    val pending = listOf(VisionPendingPage(0, b64, finalMd, finalMd, quickHash(finalMd)))
                    val outcome = processVisionBatch(
                        batch = pending,
                        cancelled = cancelled,
                        runBatch = { subBatch -> runVisionBatch(aiConfigs, subBatch, cancelled) },
                    )
                    outcome.results.firstOrNull()?.let { r ->
                        if (r.usedVision) {
                            finalMd = r.markdownText
                            visionUsed = 1
                        }
                    }
                    visionWarn = outcome.warning
                }
            }

            val sourceKind = when {
                visionUsed > 0 -> AiMarkdownCache.SOURCE_VISION
                else -> resolveLocalOnlySourceKind(pageWantsVision, normalLocalKind = "local_canvas")
            }
            if (canUseCache) {
                cache.savePage(docKey, mode.id, 0, quickHash(finalMd), finalMd, sourceKind)
                cache.finishDoc(docKey, mode.id, "", 1)
            }
            return SingleDocResult(1, 1, 0, visionUsed, emptyList(), "", listOf(0 to finalMd), visionWarning = visionWarn)
        } finally {
            runCatching { imgDir.deleteRecursively() }
        }
    }

    // --- 5. Memory-Safe Page Renderers & Vision Batching ---

    internal data class VisionPendingPage(
        val pageIndex: Int,
        val base64Jpeg: String,
        val localFallback: String,
        val localSupplement: String,
        val pageHash: String,
    )

    internal data class VisionPageOutcome(
        val pageIndex: Int,
        val pageHash: String,
        val markdownText: String,
        val sourceKind: String,
        val usedVision: Boolean,
    )

    internal data class VisionBatchOutcome(
        val results: List<VisionPageOutcome>,
        val visionPagesUsed: Int,
        val warning: String?,
    )

    /**
     * Pure JVM-testable Vision batch processor (Item 11):
     * - Never saves a page whose marker was missing from the batch response as `"vision"`.
     * - Retries missing pages individually (1 page / request) when batch size > 1.
     * - Stores genuinely failed / empty pages with `sourceKind = "local_fallback"` so the next
     *   resume with an available Vision API retries them automatically.
     */
    internal fun processVisionBatch(
        batch: List<VisionPendingPage>,
        cancelled: () -> Boolean,
        runBatch: (List<VisionPendingPage>) -> Result<Map<Int, String>>,
        onPageReady: (VisionPageOutcome) -> Unit = {},
    ): VisionBatchOutcome {
        if (batch.isEmpty()) return VisionBatchOutcome(emptyList(), 0, null)
        if (cancelled()) throw AiClient.CancelledException()

        val outcomes = ArrayList<VisionPageOutcome>(batch.size)
        var visionCount = 0
        var warning: String? = null

        fun emit(outcome: VisionPageOutcome) {
            outcomes.add(outcome)
            onPageReady(outcome)
        }

        val batchRes = runBatch(batch)
        batchRes.onSuccess { map ->
            val missing = ArrayList<VisionPendingPage>()
            for (item in batch) {
                val visionText = map[item.pageIndex + 1]?.trim().orEmpty()
                if (visionText.isNotEmpty()) {
                    val merged = mergeLocalAndVision(item.localSupplement, visionText)
                    emit(
                        VisionPageOutcome(
                            pageIndex = item.pageIndex,
                            pageHash = item.pageHash,
                            markdownText = merged,
                            sourceKind = AiMarkdownCache.SOURCE_VISION,
                            usedVision = true,
                        ),
                    )
                    visionCount++
                } else {
                    missing.add(item)
                }
            }

            for (item in missing) {
                if (cancelled()) throw AiClient.CancelledException()
                if (batch.size > 1) {
                    val retryRes = runBatch(listOf(item))
                    var recovered = false
                    retryRes.onSuccess { singleMap ->
                        val singleText = singleMap[item.pageIndex + 1]?.trim().orEmpty()
                        if (singleText.isNotEmpty()) {
                            val merged = mergeLocalAndVision(item.localSupplement, singleText)
                            emit(
                                VisionPageOutcome(
                                    pageIndex = item.pageIndex,
                                    pageHash = item.pageHash,
                                    markdownText = merged,
                                    sourceKind = AiMarkdownCache.SOURCE_VISION,
                                    usedVision = true,
                                ),
                            )
                            visionCount++
                            recovered = true
                        }
                    }.onFailure { retryErr ->
                        if (retryErr is AiClient.CancelledException) throw retryErr
                        if (warning == null) {
                            warning = retryErr.message ?: "Vision AI error — fell back to local text."
                        }
                    }
                    if (!recovered) {
                        if (warning == null) {
                            warning = "Vision AI omitted page ${item.pageIndex + 1} — kept local fallback (will retry on resume)."
                        }
                        emit(
                            VisionPageOutcome(
                                pageIndex = item.pageIndex,
                                pageHash = item.pageHash,
                                markdownText = item.localFallback,
                                sourceKind = AiMarkdownCache.SOURCE_LOCAL_FALLBACK,
                                usedVision = false,
                            ),
                        )
                    }
                } else {
                    if (warning == null) {
                        warning = "Vision AI returned empty text for page ${item.pageIndex + 1} — kept local fallback."
                    }
                    emit(
                        VisionPageOutcome(
                            pageIndex = item.pageIndex,
                            pageHash = item.pageHash,
                            markdownText = item.localFallback,
                            sourceKind = AiMarkdownCache.SOURCE_LOCAL_FALLBACK,
                            usedVision = false,
                        ),
                    )
                }
            }
        }.onFailure { err ->
            if (err is AiClient.CancelledException) throw err
            warning = err.message ?: "Vision AI error — fell back to local text."
            for (item in batch) {
                emit(
                    VisionPageOutcome(
                        pageIndex = item.pageIndex,
                        pageHash = item.pageHash,
                        markdownText = item.localFallback,
                        sourceKind = AiMarkdownCache.SOURCE_LOCAL_FALLBACK,
                        usedVision = false,
                    ),
                )
            }
        }

        return VisionBatchOutcome(outcomes, visionCount, warning)
    }

    internal fun resolveLocalOnlySourceKind(
        pageWantsVision: Boolean,
        normalLocalKind: String = AiMarkdownCache.SOURCE_LOCAL,
    ): String = if (pageWantsVision) AiMarkdownCache.SOURCE_LOCAL_FALLBACK else normalLocalKind

    internal fun filterOutlinesForRange(
        outlines: List<OutlineItem>,
        selectedRange: IntRange,
        isPartialRange: Boolean,
    ): List<OutlineItem> {
        if (!isPartialRange || outlines.isEmpty()) return outlines
        val hasPageRefs = outlines.any { it.page >= 0 }
        if (!hasPageRefs) return outlines
        return outlines.filter { it.page in selectedRange }
    }

    private fun runVisionBatch(
        aiConfigs: List<AiApiConfig>,
        batch: List<VisionPendingPage>,
        cancelled: () -> Boolean,
    ): Result<Map<Int, String>> {
        val pageNums = batch.map { it.pageIndex + 1 }
        val userPrompt = buildString {
            append("Transcribe and structure the following ").append(batch.size)
            append(" study page image(s) into clean, accurate Markdown.\n")
            append("Rules:\n")
            append("- Preserve exact Arabic and English text, headings (#/##/###), bullet lists, and Markdown tables.\n")
            append("- Convert mathematical formulas to LaTeX (\$...\$ for inline, \$\$...\$\$ for display).\n")
            append("- Briefly describe important diagrams/charts inside a blockquote (> Diagram: ...).\n")
            append("- Include any handwritten annotations or notes visible on the page.\n")
            append("- Output EACH page strictly wrapped between <<<PAGE N>>> and <<<END_PAGE N>>> markers for pages: ")
            append(pageNums.joinToString(", ")).append(".\n")
        }
        val images = batch.map { AiClient.ImageAttachment(it.base64Jpeg) }
        return AiClient.completeVision(
            configs = aiConfigs,
            systemPrompt = "You are a precise academic OCR & study document transcriber supporting Arabic, English, LaTeX math, tables, and handwriting.",
            userPrompt = userPrompt,
            images = images,
            temperature = 0.1,
            cancelled = cancelled,
        ).map { res ->
            DocumentMarkdownUtils.parseVisionBatchResponse(res.content, pageNums)
        }
    }

    private fun mergeLocalAndVision(localSupplement: String, visionText: String): String {
        val v = visionText.trim()
        val s = localSupplement.trim()
        return when {
            v.isEmpty() -> s
            s.isEmpty() -> v
            else -> "$v\n\n### Notes & Highlights\n\n$s"
        }
    }

    /**
     * Renders one PDF page (optionally compositing user handwriting overlays) at max `1280px`,
     * compresses to JPEG 78%, and recycles the bitmap immediately for 2 GB RAM safety.
     */
    private fun renderPdfPageToBase64Jpeg(
        pdfDoc: PdfiumDocument,
        pdfKey: Int,
        pageWidthPts: Float,
        pageHeightPts: Float,
        overlayPage: Page?,
    ): String? {
        val wPts = pageWidthPts.coerceAtLeast(100f)
        val hPts = pageHeightPts.coerceAtLeast(100f)
        val scale = (MAX_VISION_DIM_PX.toFloat() / maxOf(wPts, hPts)).coerceAtMost(2.2f)
        val bmpW = (wPts * scale).toInt().coerceIn(256, MAX_VISION_DIM_PX)
        val bmpH = (hPts * scale).toInt().coerceIn(256, MAX_VISION_DIM_PX)

        // PdfiumNative.nativeRender requires ARGB_8888; kept strictly to 1 bitmap and recycled immediately.
        val pdfBmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        return try {
            pdfBmp.eraseColor(Color.WHITE)
            val ok = pdfDoc.render(pdfKey, pdfBmp, bmpW, bmpH, 0, 0, PdfPriority.THUMBNAIL)
            if (!ok) return null
            if (overlayPage != null && overlayPage.items.isNotEmpty() && overlayPage.width > 0.0 && overlayPage.height > 0.0) {
                val canvas = Canvas(pdfBmp)
                val sx = bmpW.toFloat() / overlayPage.width.toFloat()
                val sy = bmpH.toFloat() / overlayPage.height.toFloat()
                canvas.save()
                canvas.scale(sx, sy)
                val renderer = AndroidRenderer(canvas)
                for (item in overlayPage.items) {
                    runCatching { item.paint(renderer) }
                }
                canvas.restore()
            }
            bitmapToBase64Jpeg(pdfBmp)
        } catch (_: Throwable) {
            null
        } finally {
            pdfBmp.recycle()
        }
    }

    /** Renders a non-PDF `.xnote` page directly on an `RGB_565` bitmap (50% RAM) and recycles immediately. */
    private fun renderBlankNotePageToBase64JpegRgb565(page: Page): String? {
        val pw = page.width.coerceAtLeast(100.0)
        val ph = page.height.coerceAtLeast(100.0)
        val scale = (MAX_VISION_DIM_PX / maxOf(pw, ph)).coerceAtMost(1.5)
        val bmpW = (pw * scale).toInt().coerceIn(256, MAX_VISION_DIM_PX)
        val bmpH = (ph * scale).toInt().coerceIn(256, MAX_VISION_DIM_PX)
        val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.RGB_565)
        return try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            canvas.save()
            canvas.scale(scale.toFloat(), scale.toFloat())
            val renderer = AndroidRenderer(canvas)
            for (item in page.items) {
                runCatching { item.paint(renderer) }
            }
            canvas.restore()
            bitmapToBase64Jpeg(bmp)
        } catch (_: Throwable) {
            null
        } finally {
            bmp.recycle()
        }
    }

    /** Renders an `.xcanvas` board directly onto an `RGB_565` bitmap (max 1280px) and recycles immediately. */
    private fun renderCanvasToBase64JpegRgb565(doc: com.xnotes.core.infinite.InfiniteDocument): String? {
        val bounds = doc.contentBounds() ?: return null
        val bw = bounds.w.coerceAtLeast(100.0)
        val bh = bounds.h.coerceAtLeast(100.0)
        val pad = 40.0
        val totalW = bw + pad * 2
        val totalH = bh + pad * 2
        val scale = (MAX_VISION_DIM_PX / maxOf(totalW, totalH)).coerceAtMost(1.5)
        val bmpW = (totalW * scale).toInt().coerceIn(256, MAX_VISION_DIM_PX)
        val bmpH = (totalH * scale).toInt().coerceIn(256, MAX_VISION_DIM_PX)
        val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.RGB_565)
        return try {
            val canvas = Canvas(bmp)
            val paper = doc.background.paperColor ?: Rgba(255, 255, 255, 255)
            canvas.drawColor(Color.rgb(paper.r, paper.g, paper.b))
            canvas.save()
            canvas.scale(scale.toFloat(), scale.toFloat())
            canvas.translate((-bounds.left + pad).toFloat(), (-bounds.top + pad).toFloat())
            val renderer = AndroidRenderer(canvas)
            for (item in doc.items) {
                runCatching { item.paint(renderer) }
            }
            canvas.restore()
            bitmapToBase64Jpeg(bmp)
        } catch (_: Throwable) {
            null
        } finally {
            bmp.recycle()
        }
    }

    private fun bitmapToBase64Jpeg(bmp: Bitmap): String {
        val bos = ByteArrayOutputStream(48 * 1024)
        bmp.compress(Bitmap.CompressFormat.JPEG, VISION_JPEG_QUALITY, bos)
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    // --- 6. Helpers ---

    private fun tryReadEmbeddedNoteFromXnotesPdf(pdfFile: File, workDir: File): Document? = runCatching {
        FileInputStream(pdfFile).use { fis ->
            val ch = fis.channel
            val insp = XnotesPdf.inspect(ch)
            val (ours, targetCh) = when (insp) {
                is XnotesPdf.Inspection.Ours -> insp to ch
                is XnotesPdf.Inspection.Appended -> insp.own to FileWindow(ch, 0L, insp.ownLength)
                is XnotesPdf.Inspection.Torn -> insp.own to FileWindow(ch, 0L, insp.ownLength)
                else -> return@use null
            }
            val embeddedWin = XnotesPdf.embedded(targetCh, ours) ?: return@use null
            val pdfSubDir = File(workDir, "emb_pdf").apply { mkdirs() }
            val imgSubDir = File(workDir, "emb_img").apply { mkdirs() }
            val codec = DocumentCodec(AndroidImageCodec(), AndroidTextMeasurer())
            codec.read(BufferedInputStream(Channels.newInputStream(embeddedWin)), pdfSubDir, imgSubDir)
        }
    }.getOrNull()

    private fun copyUriToFile(context: Context, uri: Uri, dest: File, cancelled: () -> Boolean) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw java.io.IOException("Cannot open file for reading.")
        input.use { src ->
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    if (cancelled()) throw AiClient.CancelledException()
                    val n = src.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                out.flush()
            }
        }
    }

    /**
     * Queries live `(COLUMN_SIZE, COLUMN_LAST_MODIFIED)` from `ContentResolver` so freshly flushed
     * open-document edits always invalidate stale cache entries (falling back to `src` values only
     * if the provider omits them or the query fails).
     */
    internal fun resolveSizeAndMtime(context: Context, src: SourceSpec): Pair<Long, Long> {
        return runCatching {
            context.contentResolver.query(
                Uri.parse(src.uri),
                arrayOf(
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                ),
                null, null, null,
            )?.use { c ->
                if (!c.moveToFirst()) return@use src.size to src.modified
                val liveSize = if (!c.isNull(0)) c.getLong(0) else 0L
                val liveMtime = if (!c.isNull(1)) c.getLong(1) else 0L
                val s = if (liveSize > 0L) liveSize else src.size
                val m = if (liveMtime > 0L) liveMtime else src.modified
                s to m
            } ?: (src.size to src.modified)
        }.getOrDefault(src.size to src.modified)
    }

    internal fun cacheDocKey(uriStr: String): String = runCatching {
        val u = Uri.parse(uriStr)
        "${u.authority}|${DocumentsContract.getDocumentId(u)}"
    }.getOrDefault(uriStr)

    internal fun outlinesToJson(outlines: List<OutlineItem>): String {
        if (outlines.isEmpty()) return ""
        val arr = JSONArray()
        for (o in outlines) {
            arr.put(JSONObject().put("t", o.title).put("p", o.page).put("l", o.level))
        }
        return arr.toString()
    }

    internal fun parseOutlinesJson(raw: String): List<OutlineItem> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<OutlineItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val t = o.optString("t", "").trim()
                if (t.isNotEmpty()) {
                    out.add(OutlineItem(t, o.optInt("p", -1), o.optInt("l", 0)))
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun quickHash(text: String): String = runCatching {
        val md = MessageDigest.getInstance("MD5")
        md.digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }.getOrDefault(text.length.toString())

    private fun pruneOldExports(dir: File, maxKeep: Int) {
        val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: return
        if (files.size <= maxKeep) return
        files.drop(maxKeep).forEach { runCatching { it.delete() } }
    }
}
