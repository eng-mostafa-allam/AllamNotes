package com.xnotes.platform

import android.content.Context
import com.xnotes.core.text.MarkdownMathNormalizer
import com.xnotes.core.util.DocumentKind
import com.xnotes.platform.DocumentMarkdownExtractor.ExtractionMode
import com.xnotes.platform.DocumentMarkdownExtractor.ExtractionReport
import com.xnotes.platform.DocumentMarkdownExtractor.OutlineItem
import com.xnotes.platform.DocumentMarkdownExtractor.PageRange
import com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec
import com.xnotes.platform.MindMapTreeParser.MindMapNode
import com.xnotes.platform.MindMapTreeParser.OutlineEntry
import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiExecutionMode
import com.xnotes.settings.AiRoleHint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

/**
 * AI Study Summary & Mind Map Generator (Idea 6).
 *
 * - Reuses [AiMarkdownCache] automatically (or runs [DocumentMarkdownExtractor] if any source
 *   is not yet cached, or directly consumes a freshly exported [ExtractionReport]).
 * - Supports a **Quick Outline-Only** mode that builds a structured Mind Map / Outline Summary
 *   **100% offline** directly from PDF Outline or Markdown headings without calling any API.
 * - Uses Arabic-aware token estimation ([DocumentMarkdownUtils.estimateTokens]) against the
 *   active model's [AiApiConfig.effectiveMaxContextChars]: executes Single-Pass when content fits
 *   comfortably, or automatic **Map-Reduce** chunking for huge multi-lecture bundles.
 * - Requests **Indented Markdown Tree** (`# / ## / ### / ####` + `- bullets`) for Mind Maps
 *   and parses via [MindMapTreeParser.parse] (with JSON fallback & truncation recovery).
 */
object AiStudyGenerator {

    enum class StudyOutputKind(val id: String) {
        SUMMARY("summary"),
        MIND_MAP("mind_map"),
        BOTH("both");

        companion object {
            fun fromId(id: String?): StudyOutputKind =
                entries.firstOrNull { it.id == id } ?: SUMMARY
        }
    }

    enum class DetailLevel {
        BRIEF,
        BALANCED,
        EXAM_COMPREHENSIVE,
    }

    enum class OutputLanguage {
        SAME_AS_SOURCE,
        ARABIC_WITH_TERMS,
        ENGLISH,
    }

    data class StudyRequest(
        val sources: List<SourceSpec>,
        val preExtractedReport: ExtractionReport? = null,
        val extractionMode: ExtractionMode = ExtractionMode.SMART_HYBRID,
        val outputKind: StudyOutputKind = StudyOutputKind.SUMMARY,
        val detailLevel: DetailLevel = DetailLevel.BALANCED,
        val language: OutputLanguage = OutputLanguage.SAME_AS_SOURCE,
        val outlineOnlyOffline: Boolean = false,
        val pageRange: PageRange? = null,
        val customInstructions: String = "",
        val visualStyle: MindMapCanvasBuilder.VisualStyle = MindMapCanvasBuilder.VisualStyle.AUTO,
    )

    data class StudyResult(
        val title: String,
        val summaryMarkdown: String?,
        val mindMapRoot: MindMapNode?,
        val mindMapMarkdown: String?,
        val sourceReport: ExtractionReport,
        val providerSummary: String,
        val usedMapReduce: Boolean,
        val usedOfflineOutline: Boolean,
        val wasTruncated: Boolean = false,
        val outlineNotice: String? = null,
        val summaryGapCheckMode: GapCheckMode? = null,
        val mindMapGapCheckMode: GapCheckMode? = null,
        val outputTruncatedByLength: Boolean = false,
        val visualStyle: MindMapCanvasBuilder.VisualStyle = MindMapCanvasBuilder.VisualStyle.AUTO,
    )

    internal data class BoundedReadResult(
        val text: String,
        val wasTruncated: Boolean,
    )

    internal enum class OfflineOutlineSource {
        PDF_OUTLINE,
        MARKDOWN_HEADINGS,
        HEURISTIC_HEADINGS,
        FALLBACK_FILENAME_ONLY,
    }

    internal data class OfflineOutlineResult(
        val entries: List<OutlineEntry>,
        val source: OfflineOutlineSource,
        val notice: String? = null,
    )

    enum class GapCheckMode {
        FULL_SOURCE,
        OUTLINE_ONLY,
        DRAFT_ONLY,
    }

    /** Hard ceiling for reading extracted Markdown into memory on 2 GB RAM devices (~4 MB text). */
    private const val MAX_INPUT_READ_CHARS = 2_000_000

    /** Maximum hierarchical Map-Reduce condensation passes before final Reduce clamp. */
    private const val MAX_REDUCE_LEVELS = 3

    fun generate(
        context: Context,
        request: StudyRequest,
        aiConfigs: List<AiApiConfig>,
        executionMode: AiExecutionMode,
        cancelled: () -> Boolean,
        onProgress: (phase: String, detail: String, processed: Int, total: Int, cachedPages: Int, visionPages: Int) -> Unit,
    ): StudyResult {
        if (cancelled()) throw AiClient.CancelledException()

        // 1. Obtain clean Markdown (reuse pre-extracted report only when its file exists AND matches requested pageRange)
        val canReusePreExtracted = request.preExtractedReport != null &&
            request.preExtractedReport.outputFile.exists() &&
            (request.pageRange == null || request.pageRange == request.preExtractedReport.pageRange)
        val report = if (canReusePreExtracted) {
            request.preExtractedReport!!
        } else {
            val extractMode = if (request.outlineOnlyOffline) ExtractionMode.FAST_LOCAL else request.extractionMode
            DocumentMarkdownExtractor.extractToMarkdownFile(
                context = context,
                sources = request.sources,
                mode = extractMode,
                aiConfigs = aiConfigs,
                cancelled = cancelled,
                onProgress = onProgress,
                pageRange = request.pageRange,
            )
        }
        if (cancelled()) throw AiClient.CancelledException()

        val studyTitle = buildStudyTitle(request, report)
        val outlineSkeleton = buildOutlineSkeletonText(report.outlines)
        val customFocus = request.customInstructions.trim()

        // 2. Quick Outline-Only Mode (100% offline — works with zero API keys!)
        if (request.outlineOnlyOffline) {
            onProgress("Building Outline", studyTitle, 1, 2, report.cachedPageHits, report.visionPagesUsed)
            val offlineRead = readBoundedUtf8(report.outputFile, MAX_INPUT_READ_CHARS)
            val resolvedOutline = resolveOfflineOutline(
                outlines = report.outlines,
                markdownText = offlineRead.text,
                sourceTitles = report.sourceSpecs.map { DocumentKind.stripSuffix(it.name) },
            )
            val tree = MindMapTreeParser.fromOutlines(studyTitle, resolvedOutline.entries)
            val editableMd = MindMapTreeParser.toEditableMarkdown(tree)
            val summaryMd = if (request.outputKind == StudyOutputKind.SUMMARY || request.outputKind == StudyOutputKind.BOTH) {
                buildOfflineOutlineSummary(studyTitle, tree, resolvedOutline.notice)
            } else {
                null
            }
            val finalTree = if (request.outputKind == StudyOutputKind.MIND_MAP || request.outputKind == StudyOutputKind.BOTH) {
                tree
            } else {
                null
            }
            onProgress("Done", studyTitle, 2, 2, report.cachedPageHits, report.visionPagesUsed)
            return StudyResult(
                title = studyTitle,
                summaryMarkdown = summaryMd,
                mindMapRoot = finalTree,
                mindMapMarkdown = finalTree?.let { editableMd },
                sourceReport = report,
                providerSummary = "Offline Outline",
                usedMapReduce = false,
                usedOfflineOutline = true,
                wasTruncated = offlineRead.wasTruncated,
                outlineNotice = resolvedOutline.notice,
                visualStyle = request.visualStyle,
            )
        }

        // 3. Validate AI APIs & prioritize HEAVY/ANY models first (with FAST models kept as fallback — Item 30)
        val usable = AiApiConfig.prioritizedFor(aiConfigs.filter { it.isUsable }, AiRoleHint.HEAVY)
        if (usable.isEmpty()) {
            throw AiUserException(
                AiErrorKind.NO_API,
                "No configured AI APIs. Add an API key in Settings → AI, or use Quick Outline-Only (Offline).",
            )
        }

        // 4. Read extracted Markdown cleanly (detecting 2M-char truncation — Item 19) and evaluate Arabic-aware context budget
        val readResult = readBoundedUtf8(report.outputFile, MAX_INPUT_READ_CHARS)
        val fullMarkdown = readResult.text
        if (fullMarkdown.isBlank()) {
            throw AiUserException(
                AiErrorKind.NO_READABLE_TEXT,
                "No readable text was extracted from the selected file(s). Try Smart Hybrid or Full with Handwriting mode.",
            )
        }

        val summaryMaxTokens = when (request.detailLevel) {
            DetailLevel.BRIEF -> 2200
            DetailLevel.BALANCED -> 4000
            DetailLevel.EXAM_COMPREHENSIVE -> 11_000
        }
        val mindMapMaxTokens = when (request.detailLevel) {
            DetailLevel.BRIEF -> 2000
            DetailLevel.BALANCED -> 3600
            DetailLevel.EXAM_COMPREHENSIVE -> 7_500
        }
        val primaryOutputTokens = when (request.outputKind) {
            StudyOutputKind.SUMMARY -> summaryMaxTokens
            StudyOutputKind.MIND_MAP -> mindMapMaxTokens
            StudyOutputKind.BOTH -> max(summaryMaxTokens, mindMapMaxTokens)
        }

        val primaryBudgetChars = computeEffectiveInputBudgetChars(usable.first(), fullMarkdown, primaryOutputTokens)
        var usedMapReduce = false
        val providerLabels: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet<String>())
        val cache = runCatching { AiMarkdownCache.get(context) }.getOrNull()

        val synthesizedSource: String = if (fullMarkdown.length <= primaryBudgetChars) {
            fullMarkdown
        } else {
            usedMapReduce = true
            val docFingerprint = computeMapDocumentFingerprint(fullMarkdown, request.pageRange)
            runHierarchicalMapPhase(
                fullMarkdown = fullMarkdown,
                docFingerprint = docFingerprint,
                primaryBudgetChars = primaryBudgetChars,
                chunkBudgetChars = (primaryBudgetChars * 0.72).toInt().coerceIn(14_000, 90_000),
                detailLevel = request.detailLevel,
                language = request.language,
                customInstructions = customFocus,
                aiConfigs = usable,
                cache = cache,
                cachedHits = report.cachedPageHits,
                visionPages = report.visionPagesUsed,
                cancelled = cancelled,
                onProgress = onProgress,
                providerLabels = providerLabels,
            )
        }
        if (cancelled()) throw AiClient.CancelledException()

        val totalSteps = when (request.outputKind) {
            StudyOutputKind.BOTH -> 2
            else -> 1
        }
        val completedSteps = AtomicInteger(0)

        val textReadTimeoutMs = if (request.detailLevel == DetailLevel.EXAM_COMPREHENSIVE) {
            AiClient.DEEP_EXAM_READ_TIMEOUT_MS
        } else {
            AiClient.DEFAULT_TEXT_READ_TIMEOUT_MS
        }
        val summaryGapModeRef = AtomicReference<GapCheckMode?>(null)
        val mindMapGapModeRef = AtomicReference<GapCheckMode?>(null)
        val outputLengthTruncatedRef = AtomicBoolean(false)

        fun runSummary(configsForRun: List<AiApiConfig>, cancelCheck: () -> Boolean): String {
            onProgress(
                "Generating Summary",
                studyTitle,
                completedSteps.get(),
                totalSteps,
                report.cachedPageHits,
                report.visionPagesUsed,
            )
            val reviewerModes = ConcurrentHashMap<String, GapCheckMode>()
            val res = AiClient.completeText(
                configs = configsForRun,
                mode = executionMode,
                systemPrompt = buildSummarySystemPrompt(request.detailLevel, request.language),
                userPrompt = buildSummaryUserPrompt(studyTitle, synthesizedSource, outlineSkeleton, request.detailLevel, customFocus),
                reviewSystemPrompt = SUMMARY_GAP_CHECKER_SYSTEM_PROMPT,
                reviewPromptForReviewer = { draft, reviewer ->
                    val mode = selectGapCheckMode(draft, synthesizedSource, outlineSkeleton, reviewer, summaryMaxTokens)
                    reviewerModes[reviewer.id] = mode
                    buildGapCheckerReviewPrompt(
                        kind = StudyOutputKind.SUMMARY,
                        draft = draft,
                        synthesizedSource = synthesizedSource,
                        outlineSkeleton = outlineSkeleton,
                        customFocus = customFocus,
                        reviewer = reviewer,
                        outputMaxTokens = summaryMaxTokens,
                    )
                },
                temperature = 0.25,
                maxTokens = summaryMaxTokens,
                readTimeoutMs = textReadTimeoutMs,
                autoContinueOnLength = true,
                cancelled = cancelCheck,
                onStatus = { label, isReview ->
                    onProgress(
                        if (isReview) "Reviewing Summary" else "Generating Summary",
                        label,
                        completedSteps.get(),
                        totalSteps,
                        report.cachedPageHits,
                        report.visionPagesUsed,
                    )
                },
            ).getOrThrow()
            providerLabels.add(res.providerLabel)
            if (res.wasReviewed) {
                summaryGapModeRef.set(reviewerModes[res.config.id])
            }
            if (res.wasLengthTruncated) {
                outputLengthTruncatedRef.set(true)
            }
            completedSteps.incrementAndGet()
            return MarkdownMathNormalizer.normalizeAiMarkdownMath(stripOuterMarkdownFence(res.content)).trim()
        }

        fun runMindMap(configsForRun: List<AiApiConfig>, cancelCheck: () -> Boolean): Pair<MindMapNode, String> {
            onProgress(
                "Generating Mind Map",
                studyTitle,
                completedSteps.get(),
                totalSteps,
                report.cachedPageHits,
                report.visionPagesUsed,
            )
            val reviewerModes = ConcurrentHashMap<String, GapCheckMode>()
            val res = AiClient.completeText(
                configs = configsForRun,
                mode = executionMode,
                systemPrompt = buildMindMapSystemPrompt(request.detailLevel, request.language, request.visualStyle),
                userPrompt = buildMindMapUserPrompt(
                    studyTitle,
                    synthesizedSource,
                    outlineSkeleton,
                    request.detailLevel,
                    customFocus,
                    request.visualStyle,
                ),
                reviewSystemPrompt = MIND_MAP_GAP_CHECKER_SYSTEM_PROMPT,
                reviewPromptForReviewer = { draft, reviewer ->
                    val mode = selectGapCheckMode(draft, synthesizedSource, outlineSkeleton, reviewer, mindMapMaxTokens)
                    reviewerModes[reviewer.id] = mode
                    buildGapCheckerReviewPrompt(
                        kind = StudyOutputKind.MIND_MAP,
                        draft = draft,
                        synthesizedSource = synthesizedSource,
                        outlineSkeleton = outlineSkeleton,
                        customFocus = customFocus,
                        reviewer = reviewer,
                        outputMaxTokens = mindMapMaxTokens,
                    )
                },
                temperature = 0.22,
                maxTokens = mindMapMaxTokens,
                readTimeoutMs = textReadTimeoutMs,
                autoContinueOnLength = true,
                cancelled = cancelCheck,
                onStatus = { label, isReview ->
                    onProgress(
                        if (isReview) "Reviewing Mind Map" else "Generating Mind Map",
                        label,
                        completedSteps.get(),
                        totalSteps,
                        report.cachedPageHits,
                        report.visionPagesUsed,
                    )
                },
            ).getOrThrow()
            providerLabels.add(res.providerLabel)
            if (res.wasReviewed) {
                mindMapGapModeRef.set(reviewerModes[res.config.id])
            }
            if (res.wasLengthTruncated) {
                outputLengthTruncatedRef.set(true)
            }
            val parsed = MindMapTreeParser.parse(
                MarkdownMathNormalizer.normalizeAiMarkdownMath(res.content),
                fallbackTitle = studyTitle,
            )
            completedSteps.incrementAndGet()
            return parsed to MindMapTreeParser.toEditableMarkdown(parsed)
        }

        // 5 & 6. Generate Summary and/or Mind Map.
        // Item 30: In StudyOutputKind.BOTH with >= 2 usable providers, run in parallel across
        // distinct primary providers (each with full fallback) and instant sibling abort on cancel/error.
        // With only 1 provider, stay sequential to avoid HTTP 429 rate-limit bursts.
        var summaryMd: String? = null
        var mindMapRoot: MindMapNode? = null
        var mindMapMd: String? = null

        val secondaryParallel = if (request.outputKind == StudyOutputKind.BOTH && usable.size >= 2) {
            pickSecondaryParallelProvider(usable, synthesizedSource, mindMapMaxTokens)
        } else {
            null
        }
        if (secondaryParallel != null) {
            val summaryConfigs = usable
            val mindMapConfigs = listOf(secondaryParallel) + usable.filter { it.id != secondaryParallel.id }
            val pairResult = runParallelPair(
                cancelled = cancelled,
                first = { cancelCheck -> runSummary(summaryConfigs, cancelCheck) },
                second = { cancelCheck -> runMindMap(mindMapConfigs, cancelCheck) },
            )
            summaryMd = pairResult.first
            mindMapRoot = pairResult.second.first
            mindMapMd = pairResult.second.second
        } else {
            if (request.outputKind == StudyOutputKind.SUMMARY || request.outputKind == StudyOutputKind.BOTH) {
                summaryMd = runSummary(usable, cancelled)
            }
            if (cancelled()) throw AiClient.CancelledException()
            if (request.outputKind == StudyOutputKind.MIND_MAP || request.outputKind == StudyOutputKind.BOTH) {
                val (root, md) = runMindMap(usable, cancelled)
                mindMapRoot = root
                mindMapMd = md
            }
        }

        if (cancelled()) throw AiClient.CancelledException()
        onProgress("Done", studyTitle, totalSteps, totalSteps, report.cachedPageHits, report.visionPagesUsed)
        val providerSummary = synchronized(providerLabels) {
            providerLabels.joinToString(" + ").ifBlank { usable.first().name }
        }
        return StudyResult(
            title = studyTitle,
            summaryMarkdown = summaryMd,
            mindMapRoot = mindMapRoot,
            mindMapMarkdown = mindMapMd,
            sourceReport = report,
            providerSummary = providerSummary,
            usedMapReduce = usedMapReduce,
            usedOfflineOutline = false,
            wasTruncated = readResult.wasTruncated,
            summaryGapCheckMode = summaryGapModeRef.get(),
            mindMapGapCheckMode = mindMapGapModeRef.get(),
            outputTruncatedByLength = outputLengthTruncatedRef.get(),
            visualStyle = request.visualStyle,
        )
    }

    // --- Arabic-Aware Budget & Hierarchical Map-Reduce (Item 12) ---

    /**
     * Computes how many source Markdown characters can safely fit in a single prompt for [config],
     * reserving `outputMaxTokens * 3` for output tokens and adjusting downward for Arabic text
     * (which uses ~2.0 chars/token vs ~3.5 chars/token for English).
     */
    internal fun computeEffectiveInputBudgetChars(
        config: AiApiConfig,
        text: String,
        outputMaxTokens: Int = 0,
    ): Int {
        val rawMaxChars = config.effectiveMaxContextChars().coerceAtLeast(24_000)
        val cappedOutputTokens = if (outputMaxTokens > 0) {
            min(outputMaxTokens, config.effectiveMaxOutputTokens())
        } else {
            0
        }
        val outputReserveChars = cappedOutputTokens * 3
        // Reserve ~30% of context window for system prompt / outline overhead AND explicitly reserve
        // `outputMaxTokens * 3` so high output token caps (e.g. EXAM_COMPREHENSIVE) cannot overflow.
        val baseBudget = min(
            (rawMaxChars * 0.70).toInt(),
            (rawMaxChars - outputReserveChars - 3_000).coerceAtLeast(12_000),
        )
        // Sample head + middle + tail so an English TOC/intro before an Arabic body still gets Arabic-aware budgeting.
        val sample = if (text.length <= 12_000) {
            text
        } else {
            val third = 4_000
            val midStart = ((text.length - third) / 2).coerceAtLeast(0)
            val tailStart = (text.length - third).coerceAtLeast(0)
            buildString(12_000) {
                append(text, 0, third)
                append(text, midStart, min(text.length, midStart + third))
                append(text, tailStart, text.length)
            }
        }
        val estimatedTokens = DocumentMarkdownUtils.estimateTokens(sample)
        val englishBaselineTokens = max(1, (sample.length / 3.5).toInt())
        val densityRatio = (englishBaselineTokens.toDouble() / max(1, estimatedTokens).toDouble()).coerceIn(0.55, 1.0)
        val minBudget = if (outputMaxTokens > 0) 12_000 else 16_000
        return (baseBudget * densityRatio).toInt().coerceIn(minBudget, 320_000)
    }

    /**
     * Splits a large Markdown document cleanly at file/page/heading boundaries into chunks strictly
     * `<= chunkBudgetChars`.
     *
     * Safety invariant (Item 12): NEVER coalesces chunks beyond [chunkBudgetChars], and safely
     * splits any single oversized line that itself exceeds [chunkBudgetChars].
     */
    internal fun splitMarkdownChunks(markdown: String, chunkBudgetChars: Int): List<String> {
        val safeBudget = chunkBudgetChars.coerceAtLeast(256)
        if (markdown.length <= safeBudget) return listOf(markdown)
        val lines = markdown.lines()
        val rawChunks = ArrayList<String>()
        val cur = StringBuilder()

        fun flush() {
            val s = cur.toString().trim()
            if (s.isNotEmpty()) rawChunks.add(s)
            cur.setLength(0)
        }

        for (line in lines) {
            if (line.length > safeBudget) {
                if (cur.isNotEmpty()) flush()
                var offset = 0
                while (offset < line.length) {
                    val hardEnd = min(line.length, offset + safeBudget)
                    var splitAt = hardEnd
                    if (hardEnd < line.length) {
                        val spaceIdx = line.lastIndexOf(' ', hardEnd - 1)
                        if (spaceIdx > offset + (safeBudget / 2)) {
                            splitAt = spaceIdx + 1
                        }
                    }
                    val piece = line.substring(offset, splitAt).trim()
                    if (piece.isNotEmpty()) rawChunks.add(piece)
                    offset = splitAt
                }
                continue
            }

            val isBoundary = line.startsWith("# ") ||
                line.startsWith("## ") ||
                line.startsWith("<!-- ") ||
                line.trim() == "---"
            val needed = if (cur.isEmpty()) line.length else cur.length + 1 + line.length
            if (needed > safeBudget && cur.isNotEmpty()) {
                flush()
            } else if (isBoundary && cur.length > (safeBudget * 0.65).toInt()) {
                flush()
            }
            if (cur.isNotEmpty()) cur.append('\n')
            cur.append(line)
        }
        flush()

        if (rawChunks.size <= 1) return rawChunks

        // Safe greedy packing: only merge adjacent small chunks when the combined size stays STRICTLY <= safeBudget.
        val separator = "\n\n---\n\n"
        val packed = ArrayList<String>(rawChunks.size)
        var acc = rawChunks[0]
        for (i in 1 until rawChunks.size) {
            val next = rawChunks[i]
            if (acc.length + separator.length + next.length <= safeBudget) {
                acc = acc + separator + next
            } else {
                packed.add(acc)
                acc = next
            }
        }
        packed.add(acc)
        return packed
    }

    // --- Gap-Checker Review Helpers (Item 30) ---

    private const val SUMMARY_GAP_CHECKER_SYSTEM_PROMPT =
        "You are a strict academic study Gap-Checker and editor. Cross-check the student's draft summary against the provided source material (when included), fill any missing key formulas, laws, definitions, tables, or critical exam points strictly FROM THE SOURCE ONLY (never invent facts outside the syllabus), fix LaTeX delimiters strictly to `\$...\$` / `\$\$...\$\$`, remove fluff, and return ONLY the final refined Markdown summary."

    private const val MIND_MAP_GAP_CHECKER_SYSTEM_PROMPT =
        "You are a visual knowledge-mapping Gap-Checker. Cross-check the draft Indented Markdown Tree (# Root, ## Branch, ### Sub-branch, #### Leaf, - bullet) against the provided source material (when included), add any missing critical branches, laws, or formulas strictly FROM THE SOURCE ONLY (never invent outside facts), keep every bullet ultra-short and scannable (<= ~75 chars, max 4 heading levels, clean LaTeX/Arabic), and return ONLY the Markdown tree."

    /**
     * Decides whether the reviewer model's context budget safely fits `draft + synthesizedSource`,
     * falls back to `draft + outlineSkeleton`, or safely sends `draft` alone (Item 30).
     */
    internal fun selectGapCheckMode(
        draft: String,
        synthesizedSource: String,
        outlineSkeleton: String,
        reviewer: AiApiConfig,
        outputMaxTokens: Int,
    ): GapCheckMode {
        val sampleForDensity = if (synthesizedSource.isNotBlank()) synthesizedSource else draft
        val effectiveOutputTokens = min(outputMaxTokens, reviewer.effectiveMaxOutputTokens())
        val densityBudget = computeEffectiveInputBudgetChars(reviewer, sampleForDensity, effectiveOutputTokens)
        val outputReserveChars = (effectiveOutputTokens * 3).coerceAtLeast(3_000)
        val hardContextCeiling = (reviewer.effectiveMaxContextChars() - outputReserveChars - 2_500).coerceAtLeast(12_000)
        val safeReviewBudget = min(densityBudget, hardContextCeiling)
        val instructionOverhead = 1_200

        if (synthesizedSource.isNotBlank() && draft.length + synthesizedSource.length + instructionOverhead <= safeReviewBudget) {
            return GapCheckMode.FULL_SOURCE
        }
        if (outlineSkeleton.isNotBlank() && draft.length + outlineSkeleton.length + instructionOverhead <= safeReviewBudget) {
            return GapCheckMode.OUTLINE_ONLY
        }
        return GapCheckMode.DRAFT_ONLY
    }

    /**
     * Builds the Gap-Checker prompt for [reviewer] without ever overflowing `reviewer.effectiveMaxContextChars()`.
     */
    internal fun buildGapCheckerReviewPrompt(
        kind: StudyOutputKind,
        draft: String,
        synthesizedSource: String,
        outlineSkeleton: String,
        customFocus: String,
        reviewer: AiApiConfig,
        outputMaxTokens: Int,
    ): String {
        val mode = selectGapCheckMode(draft, synthesizedSource, outlineSkeleton, reviewer, outputMaxTokens)
        return buildString {
            when (kind) {
                StudyOutputKind.MIND_MAP -> {
                    when (mode) {
                        GapCheckMode.FULL_SOURCE -> {
                            append("Perform a point-by-point Checklist Audit of the draft Indented Markdown Tree against the Source Study Material below:\n")
                            append("1. Headings & Sections: verify every major topic and subtopic from the source is represented as a branch.\n")
                            append("2. Laws, Rules & Formulas: restore any missing equations, variables, or conditions strictly FROM THE SOURCE ONLY in clean LaTeX (`\$...\$`).\n")
                            append("3. Definitions & Key Terms: ensure core definitions and bilingual terms are not dropped.\n")
                            append("4. Comparisons & Tables: capture key contrasts/classifications from the source as concise sub-bullets.\n")
                            append("5. Examples & Exam Points: include critical exam takeaways or worked-example formulas strictly from the source.\n")
                            append("Do NOT invent anything outside the source. Keep every bullet short and scannable (strictly # / ## / ### / #### + `- ` bullets, max depth 4)")
                        }
                        GapCheckMode.OUTLINE_ONLY -> {
                            append("Perform a Checklist Audit of the draft Indented Markdown Tree against the Document Outline below:\n")
                            append("1. Headings & Sections: ensure every major outline section is covered without inventing outside facts.\n")
                            append("2. Hierarchy & Clarity: tighten verbose bullets into short scannable phrases/formulas (strictly # / ## / ### / #### + `- ` bullets, max depth 4)")
                        }
                        GapCheckMode.DRAFT_ONLY -> {
                            append("Perform a Draft-Only Quality Audit of this Indented Markdown Tree:\n")
                            append("1. Tighten verbose bullets into short scannable phrases/formulas.\n")
                            append("2. Fix LaTeX delimiters (`\$...\$`) and balance hierarchy without inventing outside facts (strictly # / ## / ### / #### + `- ` bullets, max depth 4)")
                        }
                    }
                }
                else -> {
                    when (mode) {
                        GapCheckMode.FULL_SOURCE -> {
                            append("Perform a point-by-point Checklist Audit of the draft study summary against the Source Study Material below:\n")
                            append("1. Headings & Sections: check that every major section/topic in the source is covered.\n")
                            append("2. Laws, Rules & Formulas: verify every equation, symbol, unit, and condition from the source is accurate and formatted in LaTeX (`\$...\$` / `\$\$...\$\$`).\n")
                            append("3. Definitions & Key Terms: fill any missing core definitions or technical terms strictly FROM THE SOURCE ONLY.\n")
                            append("4. Tables & Comparisons: preserve or add structured Markdown comparison tables where the source contrasts concepts.\n")
                            append("5. Worked Examples & Exam Points: verify key examples, exceptions, and high-yield exam notes from the source are not omitted.\n")
                            append("Do NOT invent any facts outside the source; remove fluff and tighten unclear wording")
                        }
                        GapCheckMode.OUTLINE_ONLY -> {
                            append("Perform a Checklist Audit of the draft study summary against the Document Outline below:\n")
                            append("1. Headings & Sections: ensure every major outline topic is represented without inventing outside facts.\n")
                            append("2. Formatting & Precision: preserve every comparison table, definition, and LaTeX equation cleanly")
                        }
                        GapCheckMode.DRAFT_ONLY -> {
                            append("Perform a Draft-Only Quality Audit of this study summary:\n")
                            append("1. Preserve every important concept, definition, comparison table, and LaTeX equation (`\$...\$` / `\$\$...\$\$`).\n")
                            append("2. Tighten unclear wording and remove fluff without inventing outside facts")
                        }
                    }
                }
            }
            if (customFocus.isNotBlank()) {
                append(" while strictly honoring: ").append(customFocus)
            }
            append(".\n\n")
            if (mode == GapCheckMode.FULL_SOURCE) {
                append("=== SOURCE STUDY MATERIAL ===\n")
                append(synthesizedSource)
                append("\n\n")
            } else if (mode == GapCheckMode.OUTLINE_ONLY) {
                append("=== DOCUMENT OUTLINE ===\n")
                append(outlineSkeleton)
                append("\n\n")
            }
            append("=== DRAFT TO AUDIT & REFINE ===\n")
            append(draft)
        }
    }

    // --- Context-Budget-Aware Parallel Helpers & Map-Reduce (Items 12 & 30) ---

    /**
     * Picks the first secondary provider in `usable.drop(1)` whose effective context budget can
     * safely hold [synthesizedSource] + prompt/output overhead for parallel `StudyOutputKind.BOTH`
     * execution. Returns `null` when no secondary provider fits, so BOTH mode falls back to
     * sequential execution on [usable] instead of overflowing a small-context model.
     */
    internal fun pickSecondaryParallelProvider(
        usable: List<AiApiConfig>,
        synthesizedSource: String,
        targetMaxTokens: Int,
    ): AiApiConfig? {
        if (usable.size < 2) return null
        return usable.drop(1).firstOrNull { candidate ->
            val cappedOutput = min(targetMaxTokens, candidate.effectiveMaxOutputTokens())
            val requiredChars = synthesizedSource.length + 2_000 + (cappedOutput * 3).coerceAtLeast(1_500)
            candidate.effectiveMaxContextChars() >= requiredChars &&
                synthesizedSource.length <= computeEffectiveInputBudgetChars(candidate, synthesizedSource, cappedOutput)
        }
    }

    /**
     * Runs two independent AI tasks in parallel while preserving the FIRST non-cancellation error
     * even when aborting the sibling triggers a cancellation race.
     */
    internal fun <A, B> runParallelPair(
        cancelled: () -> Boolean,
        first: (cancelCheck: () -> Boolean) -> A,
        second: (cancelCheck: () -> Boolean) -> B,
    ): Pair<A, B> {
        val siblingAbort = AtomicBoolean(false)
        val firstError = AtomicReference<Throwable?>(null)
        val combinedCancel: () -> Boolean = { cancelled() || siblingAbort.get() }
        return try {
            runBlocking {
                coroutineScope {
                    val firstDef = async(Dispatchers.IO) {
                        try {
                            first(combinedCancel)
                        } catch (t: Throwable) {
                            if (t !is AiClient.CancelledException && t !is CancellationException) {
                                firstError.compareAndSet(null, t)
                            }
                            siblingAbort.set(true)
                            AiClient.abortActiveRequest()
                            throw t
                        }
                    }
                    val secondDef = async(Dispatchers.IO) {
                        try {
                            second(combinedCancel)
                        } catch (t: Throwable) {
                            if (t !is AiClient.CancelledException && t !is CancellationException) {
                                firstError.compareAndSet(null, t)
                            }
                            siblingAbort.set(true)
                            AiClient.abortActiveRequest()
                            throw t
                        }
                    }
                    firstDef.await() to secondDef.await()
                }
            }
        } catch (t: Throwable) {
            if (!cancelled()) {
                firstError.get()?.let { throw it }
            }
            throw t
        }
    }

    /**
     * Filters [configs] strictly to providers whose context window can safely hold [chunkText] +
     * prompt/output overhead (never blind Round-Robin across small-context providers like Groq 80K
     * when a chunk requires larger context — Item 30).
     */
    internal fun filterEligibleConfigsForChunk(
        configs: List<AiApiConfig>,
        chunkText: String,
        targetMaxTokens: Int,
    ): List<AiApiConfig> {
        if (configs.isEmpty()) return emptyList()
        val eligible = configs.filter { cfg ->
            val cappedOutput = min(targetMaxTokens, cfg.effectiveMaxOutputTokens())
            val requiredChars = chunkText.length + 1_500 + (cappedOutput * 3).coerceAtLeast(1_500)
            cfg.effectiveMaxContextChars() >= requiredChars &&
                chunkText.length <= computeEffectiveInputBudgetChars(cfg, chunkText, cappedOutput)
        }
        if (eligible.isNotEmpty()) return eligible
        // Safety fallback: pick the widest-context provider(s) so we never fail with an empty list.
        val maxCap = configs.maxOf { it.effectiveMaxContextChars() }
        return configs.filter { it.effectiveMaxContextChars() == maxCap }
    }

    /**
     * Pure JVM-testable Map-Reduce level executor with:
     * - Per-chunk checkpoint resume (skips already-saved chunks; persists each new chunk immediately).
     * - Context-budget provider eligibility filtering (no blind Round-Robin).
     * - Bounded parallelism capped at `min(eligibleUnion.size, 3)` AND at most 1 concurrent request
     *   per individual provider (via per-provider [Semaphore]).
     * - Automatic fallback across remaining eligible providers if one fails on a chunk.
     * - Exact original chunk order preservation on output.
     */
    internal fun executeLevelChunksParallel(
        chunks: List<String>,
        aiConfigs: List<AiApiConfig>,
        targetMaxTokens: Int,
        existingCheckpoints: Map<Int, String> = emptyMap(),
        cancelled: () -> Boolean = { false },
        onChunkRestored: (chunkIndex: Int, totalChunks: Int) -> Unit = { _, _ -> },
        onChunkSaved: (chunkIndex: Int, condensed: String) -> Unit = { _, _ -> },
        callChunkWithProvider: (
            chunkIndex: Int,
            totalChunks: Int,
            chunkText: String,
            provider: AiApiConfig,
            cancelCheck: () -> Boolean,
        ) -> Result<String>,
    ): List<String> {
        if (chunks.isEmpty()) return emptyList()
        val results = arrayOfNulls<String>(chunks.size)
        val pendingIndices = ArrayList<Int>(chunks.size)
        for (i in chunks.indices) {
            val cached = existingCheckpoints[i]?.takeIf { it.isNotBlank() }
            if (cached != null) {
                results[i] = cached
                onChunkRestored(i, chunks.size)
            } else {
                pendingIndices.add(i)
            }
        }
        if (pendingIndices.isEmpty()) {
            return results.mapNotNull { it }
        }

        val perChunkEligible: Map<Int, List<AiApiConfig>> = pendingIndices.associateWith { idx ->
            filterEligibleConfigsForChunk(aiConfigs, chunks[idx], targetMaxTokens)
        }
        val eligibleUnionIds = perChunkEligible.values.flatten().map { it.id }.distinct()
        val maxConcurrency = if (pendingIndices.size <= 1) 1 else eligibleUnionIds.size.coerceIn(1, 3)

        val providerLocks = ConcurrentHashMap<String, Semaphore>()
        fun lockFor(cfg: AiApiConfig): Semaphore = providerLocks.computeIfAbsent(cfg.id) { Semaphore(1) }

        val levelAbort = AtomicBoolean(false)
        val firstError = AtomicReference<Throwable?>(null)
        val combinedCancel: () -> Boolean = { cancelled() || levelAbort.get() }

        suspend fun processOneChunk(orderPos: Int, chunkIndex: Int) {
            if (combinedCancel()) throw AiClient.CancelledException()
            val eligible = perChunkEligible[chunkIndex].orEmpty().ifEmpty { aiConfigs }
            // Rotate starting slot ONLY among providers that are context-eligible for THIS chunk.
            val startIdx = orderPos % eligible.size
            val orderedProviders = (0 until eligible.size).map { offset ->
                eligible[(startIdx + offset) % eligible.size]
            }
            val failures = ArrayList<Pair<String, Throwable>>(orderedProviders.size)
            for (provider in orderedProviders) {
                if (combinedCancel()) throw AiClient.CancelledException()
                val attemptRes = lockFor(provider).withPermit {
                    if (combinedCancel()) {
                        Result.failure(AiClient.CancelledException())
                    } else {
                        callChunkWithProvider(chunkIndex, chunks.size, chunks[chunkIndex], provider, combinedCancel)
                    }
                }
                if (combinedCancel()) throw AiClient.CancelledException()
                if (attemptRes.isSuccess) {
                    val text = attemptRes.getOrThrow().trim()
                    results[chunkIndex] = text
                    if (text.isNotEmpty()) {
                        onChunkSaved(chunkIndex, text)
                    }
                    return
                }
                val err = attemptRes.exceptionOrNull()
                if (err is AiClient.CancelledException) throw err
                failures.add(provider.name to (err ?: IllegalStateException("Map chunk failed")))
            }
            throw AiErrorClassifier.choosePrimaryFailure(failures)
        }

        if (maxConcurrency <= 1) {
            runBlocking {
                pendingIndices.forEachIndexed { pos, chunkIdx ->
                    processOneChunk(pos, chunkIdx)
                }
            }
        } else {
            val globalSem = Semaphore(maxConcurrency)
            try {
                runBlocking {
                    coroutineScope {
                        val jobs = pendingIndices.mapIndexed { pos, chunkIdx ->
                            async(Dispatchers.IO) {
                                globalSem.withPermit {
                                    try {
                                        processOneChunk(pos, chunkIdx)
                                    } catch (t: Throwable) {
                                        if (t !is AiClient.CancelledException && t !is CancellationException) {
                                            firstError.compareAndSet(null, t)
                                        }
                                        levelAbort.set(true)
                                        AiClient.abortActiveRequest()
                                        throw t
                                    }
                                }
                            }
                        }
                        jobs.forEach { it.await() }
                    }
                }
            } catch (t: Throwable) {
                if (!cancelled()) {
                    firstError.get()?.let { throw it }
                }
                throw t
            }
        }

        val ordered = ArrayList<String>(chunks.size)
        for (i in chunks.indices) {
            ordered.add(results[i].orEmpty())
        }
        return ordered
    }

    internal fun computeMapDocumentFingerprint(fullMarkdown: String, pageRange: PageRange?): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(fullMarkdown.length.toString().toByteArray(Charsets.UTF_8))
        md.update('|'.code.toByte())
        if (pageRange != null) {
            md.update("${pageRange.startPage1Based}-${pageRange.endPage1Based}".toByteArray(Charsets.UTF_8))
        }
        md.update('|'.code.toByte())
        md.update(fullMarkdown.toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }.take(24)
    }

    internal fun hashCustomFocus(customInstructions: String): String {
        val trimmed = customInstructions.trim()
        if (trimmed.isEmpty()) return "none"
        val digest = MessageDigest.getInstance("SHA-256").digest(trimmed.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /**
     * Pure JVM-testable Hierarchical Map-Reduce condenser (Items 12 & 30):
     * - Guarantees every Map chunk sent to [condenseChunk] is `<= chunkBudgetChars`.
     * - If the combined output of Level 1 still exceeds [primaryBudgetChars], automatically runs
     *   hierarchical Reduce passes (up to [maxLevels]) until it fits under [primaryBudgetChars].
     * - As a final safety net if a verbose model fails to shrink below [primaryBudgetChars],
     *   clamps cleanly at a newline boundary so the final Reduce call NEVER overflows context.
     */
    internal fun condenseToBudget(
        sourceMarkdown: String,
        primaryBudgetChars: Int,
        chunkBudgetChars: Int,
        baseMaxTokens: Int,
        maxLevels: Int = MAX_REDUCE_LEVELS,
        cancelled: () -> Boolean = { false },
        condenseLevel: ((level: Int, chunks: List<String>, targetMaxTokens: Int) -> List<String>)? = null,
        condenseChunk: (level: Int, chunkIndex: Int, totalChunks: Int, chunkText: String, targetMaxTokens: Int) -> String = { _, _, _, _, _ -> "" },
    ): String {
        val safePrimary = primaryBudgetChars.coerceAtLeast(512)
        val safeChunk = min(chunkBudgetChars, (safePrimary * 0.85).toInt().coerceAtLeast(256)).coerceAtLeast(256)
        var current = sourceMarkdown
        var level = 1

        while (current.length > safePrimary && level <= maxLevels) {
            if (cancelled()) throw AiClient.CancelledException()
            val chunks = splitMarkdownChunks(current, safeChunk)
            // Compute per-chunk output token target so combined level output shrinks comfortably under safePrimary
            val safeBaseMax = baseMaxTokens.coerceAtLeast(128)
            val minTarget = min(380, safeBaseMax)
            val budgetDrivenTokens = ((safePrimary * 0.70) / max(1, chunks.size) / 2.5).toInt()
            val targetMaxTokens = budgetDrivenTokens.coerceIn(minTarget, safeBaseMax)

            val levelOutputs = if (condenseLevel != null) {
                condenseLevel(level, chunks, targetMaxTokens)
            } else {
                chunks.mapIndexed { idx, chunk ->
                    if (cancelled()) throw AiClient.CancelledException()
                    condenseChunk(level, idx, chunks.size, chunk, targetMaxTokens).trim()
                }
            }

            val mappedNotes = ArrayList<String>(chunks.size)
            for ((idx, rawOut) in levelOutputs.withIndex()) {
                val condensed = rawOut.trim()
                if (condensed.isNotEmpty()) {
                    mappedNotes.add("### Part ${idx + 1}\n$condensed")
                }
            }
            val next = mappedNotes.joinToString("\n\n---\n\n")
            if (next.isBlank()) break
            // Guard against a misbehaving model that expands text instead of condensing it
            val madeProgress = next.length < (current.length * 0.92).toInt()
            current = next
            if (!madeProgress && current.length > safePrimary) break
            level++
        }

        if (current.length <= safePrimary) return current
        return clampMarkdownToBudget(current, safePrimary)
    }

    private fun clampMarkdownToBudget(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val suffix = "\n\n[…condensed to fit model context budget…]"
        val cutLimit = (maxChars - suffix.length).coerceAtLeast(128)
        val nl = text.lastIndexOf('\n', cutLimit)
        val cutAt = if (nl > cutLimit / 2) nl else cutLimit
        return text.substring(0, cutAt).trimEnd() + suffix
    }

    private fun runHierarchicalMapPhase(
        fullMarkdown: String,
        docFingerprint: String,
        primaryBudgetChars: Int,
        chunkBudgetChars: Int,
        detailLevel: DetailLevel,
        language: OutputLanguage,
        customInstructions: String,
        aiConfigs: List<AiApiConfig>,
        cache: AiMarkdownCache?,
        cachedHits: Int,
        visionPages: Int,
        cancelled: () -> Boolean,
        onProgress: (phase: String, detail: String, processed: Int, total: Int, cachedPages: Int, visionPages: Int) -> Unit,
        providerLabels: MutableSet<String>,
    ): String {
        val baseMapMaxTokens = when (detailLevel) {
            DetailLevel.BRIEF -> 1200
            DetailLevel.BALANCED -> 1800
            DetailLevel.EXAM_COMPREHENSIVE -> 2600
        }
        val focusHash = hashCustomFocus(customInstructions)

        return condenseToBudget(
            sourceMarkdown = fullMarkdown,
            primaryBudgetChars = primaryBudgetChars,
            chunkBudgetChars = chunkBudgetChars,
            baseMaxTokens = baseMapMaxTokens,
            cancelled = cancelled,
            condenseLevel = { level, chunks, targetMaxTokens ->
                val mapSystem = buildString {
                    if (level == 1) {
                        append("You are an academic note distiller performing the Map step of a multi-part study synthesis.\n")
                    } else {
                        append("You are performing hierarchical condensation (Level $level) of partial study summaries so everything fits cleanly in the final synthesis.\n")
                    }
                    append("Extract ALL core concepts, definitions, formulas/LaTeX equations, theorems, comparisons, examples, and highlighted points (`==...==`).\n")
                    append("Output dense, well-structured Markdown headings and short bullets with zero filler.\n")
                    if (customInstructions.isNotBlank()) {
                        append("Student priority focus: ").append(customInstructions).append('\n')
                    }
                    append(languageInstruction(language))
                }
                val cpKey = AiMarkdownCache.buildMapCheckpointKey(
                    docFingerprint = docFingerprint,
                    level = level,
                    totalChunks = chunks.size,
                    detailLevel = detailLevel.name,
                    language = language.name,
                    customFocusHash = focusHash,
                )
                val existingCheckpoints = runCatching {
                    cache?.getMapCheckpoints(cpKey, chunks.size)
                }.getOrNull().orEmpty()
                val doneCount = AtomicInteger(0)

                executeLevelChunksParallel(
                    chunks = chunks,
                    aiConfigs = aiConfigs,
                    targetMaxTokens = targetMaxTokens,
                    existingCheckpoints = existingCheckpoints,
                    cancelled = cancelled,
                    onChunkRestored = { idx, totalChunks ->
                        val done = doneCount.incrementAndGet()
                        val phaseLabel = if (level == 1) {
                            "Resumed Part ${idx + 1}/$totalChunks"
                        } else {
                            "Resumed Level $level (${idx + 1}/$totalChunks)"
                        }
                        onProgress(phaseLabel, "Resumed from checkpoint", done, totalChunks, cachedHits, visionPages)
                    },
                    onChunkSaved = { idx, condensed ->
                        runCatching {
                            cache?.saveMapCheckpoint(cpKey, idx, chunks.size, condensed)
                        }
                    },
                    callChunkWithProvider = { idx, totalChunks, chunk, provider, cancelCheck ->
                        val phaseLabel = if (level == 1) {
                            "Condensing Part ${idx + 1}/$totalChunks"
                        } else {
                            "Merging Level $level (${idx + 1}/$totalChunks)"
                        }
                        onProgress(
                            phaseLabel,
                            "${provider.name} (${DocumentMarkdownUtils.estimateTokens(chunk)} est. tokens)",
                            doneCount.get(),
                            totalChunks,
                            cachedHits,
                            visionPages,
                        )
                        val callRes = AiClient.callSingleWithRetry(
                            config = provider,
                            systemPrompt = mapSystem,
                            userPrompt = "Part ${idx + 1} of $totalChunks:\n\n$chunk",
                            temperature = 0.2,
                            maxTokens = targetMaxTokens,
                            cancelled = cancelCheck,
                        )
                        callRes.map { rawText ->
                            providerLabels.add("${provider.name} (${provider.model})")
                            val done = doneCount.incrementAndGet()
                            onProgress(
                                phaseLabel,
                                "${provider.name} (${DocumentMarkdownUtils.estimateTokens(chunk)} est. tokens)",
                                done,
                                totalChunks,
                                cachedHits,
                                visionPages,
                            )
                            MarkdownMathNormalizer.normalizeAiMarkdownMath(stripOuterMarkdownFence(rawText)).trim()
                        }
                    },
                )
            },
        )
    }

    // --- Prompts ---

    private fun languageInstruction(language: OutputLanguage): String = when (language) {
        OutputLanguage.SAME_AS_SOURCE ->
            "Write in the exact same primary language as the source material (keep technical/scientific terms accurate)."
        OutputLanguage.ARABIC_WITH_TERMS ->
            "Write clear modern Arabic explanations while keeping key technical, engineering, and scientific terms in English beside the Arabic (e.g., التدفق المغناطيسي (Magnetic Flux))."
        OutputLanguage.ENGLISH ->
            "Write strictly in clear, concise academic English."
    }

    private fun detailSummaryInstruction(level: DetailLevel): String = when (level) {
        DetailLevel.BRIEF ->
            "Keep it concise and high-level: focus strictly on main ideas, critical definitions, and key formulas for quick pre-exam review."
        DetailLevel.BALANCED ->
            "Provide a well-balanced, thorough study summary with clear hierarchy, core concepts, key formulas, worked relationships, and comparison tables where helpful."
        DetailLevel.EXAM_COMPREHENSIVE ->
            "Produce a comprehensive exam-ready study guide covering every major concept, definition, derivation/formula, edge case, comparison table, highlighted point (`==...==`), and potential exam trap."
    }

    private fun detailMindMapInstruction(level: DetailLevel): String = when (level) {
        DetailLevel.BRIEF ->
            "Build a compact visual map: 4–6 main branches (##), 2–3 sub-branches (###), and 1–2 ultra-short bullets (<= 65 chars each) per node."
        DetailLevel.BALANCED ->
            "Build a compact, scannable study map: 4–8 main branches (##), logical sub-branches (###) and leaves (####), with 1–3 dense telegraphic bullets (<= 75 chars each — keywords, values, LaTeX formulas; NO multi-sentence prose)."
        DetailLevel.EXAM_COMPREHENSIVE ->
            "Build a thorough yet visually compact exam map: cover every major topic as main branches (##), sub-branches (###), and leaves (####), packing key rules, formulas, comparisons, and highlighted notes into tight scannable bullets (<= 85 chars each, max 3–4 bullets per card)."
    }

    private fun buildSummarySystemPrompt(detail: DetailLevel, language: OutputLanguage): String = """
        You are an expert university study assistant creating rich Markdown study summaries.
        Rules:
        - Output clean GitHub-Flavored Markdown ONLY (no meta commentary like "Here is your summary").
        - Use `#` for the main title, `##` for major sections, `###` for subsections, bullet lists, **bold** for key terms, Markdown tables for comparisons, and GitHub callouts (`> [!IMPORTANT]`, `> [!TIP]`) for critical exam rules or pitfalls.
        - Preserve all mathematical formulas using valid standard LaTeX delimited strictly with `${'$'}...${'$'}` for inline math and `${'$'}${'$'}...${'$'}${'$'}` (on its own lines) for display equations. NEVER use `\(...\)`, `\[...\]`, or ` ```latex ` / ` ```math ` code fences for formulas, and keep Arabic prose outside math delimiters (never wrap Arabic words in `\text{...}`).
        - When a clean schematic, block diagram, cycle, or geometric sketch genuinely clarifies a concept, you may include a compact self-contained ` ```svg ... ``` ` block (`<svg viewBox="0 0 420 220">` using `<rect>`, `<circle>`, `<ellipse>`, `<line>`, `<polyline>`, `<polygon>`, `<path>`, `<text>` with clear hex colors and short labels; no `<script>` or external URLs).
        - If the source material contains `## Page N` markers from a PDF and an original figure/chart on page `N` is directly relevant, you may embed `[figure:page=N,top=0.15,bottom=0.65]` (normalized vertical range `0.0`–`1.0` on that page) on its own line.
        - Give special prominence to text marked with `==...==` (student highlights).
        - ${detailSummaryInstruction(detail)}
        - ${languageInstruction(language)}
    """.trimIndent()

    internal fun buildSummaryUserPrompt(
        title: String,
        sourceMarkdown: String,
        outlineSkeleton: String,
        detail: DetailLevel,
        customInstructions: String = "",
    ): String = buildString {
        append("Topic: ").append(title).append('\n')
        append("Target depth: ").append(detail.name).append("\n\n")
        if (customInstructions.isNotBlank()) {
            append("Additional Student Instructions (follow strictly while staying faithful to the source):\n")
            append(customInstructions.trim()).append("\n\n")
        }
        if (outlineSkeleton.isNotBlank()) {
            append("Document Outline (structural reference):\n").append(outlineSkeleton).append("\n\n")
        }
        append("Source Study Material:\n").append(sourceMarkdown)
    }

    private fun buildMindMapSystemPrompt(
        detail: DetailLevel,
        language: OutputLanguage,
        visualStyle: MindMapCanvasBuilder.VisualStyle = MindMapCanvasBuilder.VisualStyle.AUTO,
    ): String = """
        You are an expert knowledge-mapping assistant generating compact, visually balanced Mind Maps.
        STRICT OUTPUT FORMAT — Indented Markdown Tree ONLY (DO NOT output JSON, DO NOT wrap in code fences):
        - Use `# Main Topic` once at the top for the central root node.
        - Use `## Branch` for main branches (level 1).
        - Use `### Sub-branch` for sub-topics (level 2).
        - Use `#### Detail Topic` for leaf sub-topics (level 3, MAXIMUM heading depth is 4 `#`).
        - Keep node titles short (2–7 words) and attach dense, telegraphic `- bullet` facts, key terms, values, or standard LaTeX formulas using strictly `${'$'}...${'$'}` (never `\(...\)`, `\[...\]`, or ` ```latex ` fences; keep Arabic words outside `${'$'}...${'$'}`) — keep each bullet concise (<= ~75–85 chars, avoid long prose paragraphs so cards stay compact).
        - Optionally add at most one relevant tag to an important node or bullet: `[sticker:exam]`, `[sticker:warning]`, `[sticker:idea]`, `[sticker:formula]`, `[sticker:star]`, or `[sticker:check]`. Use sparingly; these tags are removed from visible text.
        - When the source contains `## Page N` markers from a PDF and a specific diagram/figure on page `N` belongs to a branch, you may attach `[figure:page=N,top=0.15,bottom=0.65]` to that heading or bullet.
        - ${visualStyleInstruction(visualStyle)}
        - Every node should be informative (never empty headings with zero context when facts exist).
        - Never invent information absent from the source.
        - ${detailMindMapInstruction(detail)}
        - ${languageInstruction(language)}
    """.trimIndent()

    internal fun buildMindMapUserPrompt(
        title: String,
        sourceMarkdown: String,
        outlineSkeleton: String,
        detail: DetailLevel,
        customInstructions: String = "",
        visualStyle: MindMapCanvasBuilder.VisualStyle = MindMapCanvasBuilder.VisualStyle.AUTO,
    ): String = buildString {
        append("Central Topic: ").append(title).append('\n')
        append("Detail Level: ").append(detail.name).append("\n\n")
        append("Visual style: ").append(visualStyle.name).append(". ")
            .append(visualStyleInstruction(visualStyle)).append("\n\n")
        if (customInstructions.isNotBlank()) {
            append("Additional Student Instructions (follow strictly while keeping the Indented Markdown Tree format):\n")
            append(customInstructions.trim()).append("\n\n")
        }
        if (outlineSkeleton.isNotBlank()) {
            append("Use this Document Outline as the backbone skeleton and enrich each branch with concrete details from the text:\n")
            append(outlineSkeleton).append("\n\n")
        }
        append("Source Study Material:\n").append(sourceMarkdown)
    }

    private fun visualStyleInstruction(style: MindMapCanvasBuilder.VisualStyle): String = when (style) {
        MindMapCanvasBuilder.VisualStyle.AUTO, MindMapCanvasBuilder.VisualStyle.MIND_MAP ->
            "Build a compact hierarchy that works well as a native mind map."
        MindMapCanvasBuilder.VisualStyle.FLOWCHART ->
            "Organize the hierarchy as a process with concise action steps and explicit Yes/No decision paths."
        MindMapCanvasBuilder.VisualStyle.TIMELINE ->
            "Order nodes chronologically or sequentially; use dates or clear numbered milestones only when supported by the source."
        MindMapCanvasBuilder.VisualStyle.COMPARISON_BOARD ->
            "Group comparable concepts into parallel branches with aligned, concise criteria and matching facts."
    }

    // --- Offline Outline Helpers (Item 9) ---

    private val PAGE_MARKER_REGEX = Regex("^##\\s+Page\\s+(\\d+)\\s*$", RegexOption.IGNORE_CASE)
    private val MD_HEADING_REGEX = Regex("^\\s*(#{1,4})\\s+(.+?)\\s*#*$")
    private val EN_CHAPTER_REGEX = Regex(
        "^(?:Chapter|Ch\\.?|Unit|Part|Section|Sec\\.?|Lecture|Lec\\.?|Module|Lesson|Topic|Lab|Sheet|Appendix)\\s+[0-9IVXLC]+(?:\\s*[:.\\-–—]\\s*.*|\\s+.*)?$",
        RegexOption.IGNORE_CASE,
    )
    private val AR_CHAPTER_REGEX = Regex(
        "^(?:الفصل|الوحدة|الباب|الدرس|المحاضرة|المبحث|المطلب|القسم|الجزء|ملحق)\\s+(?:الأول|الاول|الأولى|الاولى|الثاني|الثانية|الثالث|الثالثة|الرابع|الرابعة|الخامس|الخامسة|السادس|السادسة|السابع|السابعة|الثامن|الثامنة|التاسع|التاسعة|العاشر|العاشرة|[0-9\u0660-\u0669]+)(?:\\s*[:.\\-–—]\\s*.*|\\s+.*)?$",
    )
    private val MULTI_NUM_HEADING_REGEX = Regex("^([0-9\u0660-\u0669]+(?:\\.[0-9\u0660-\u0669]+){1,3})\\s+(.{2,90})$")
    private val SINGLE_NUM_HEADING_REGEX = Regex("^([0-9\u0660-\u0669]{1,2})[.):\\-–—]\\s+(.{3,85})$")
    private val AR_ORDINAL_HEADING_REGEX = Regex(
        "^(?:أولاً|أولا|ثانياً|ثانيا|ثالثاً|ثالثا|رابعاً|رابعا|خامساً|خامسا|سادساً|سادسا|سابعاً|سابعا|ثامناً|ثامنا|تاسعاً|تاسعا|عاشراً|عاشرا)\\s*[:\\-–—]?\\s*(.{3,85})$",
    )

    /**
     * Pure JVM-testable 4-tier offline outline resolver (Item 9):
     * 1. Embedded PDF Outline / bookmarks (with 1-based page numbers).
     * 2. Real Markdown headings (`#`–`####`), ignoring synthetic extractor wrappers (`## Page N`, TOC, filename).
     * 3. Heuristic heading extraction for numbered/chapter lines (`Chapter 1`, `الفصل الأول`, `1.1 ...`, `1. ...`).
     * 4. Filename fallback with a clear user-facing notice explaining no outline was found.
     */
    internal fun resolveOfflineOutline(
        outlines: List<OutlineItem>,
        markdownText: String,
        sourceTitles: List<String>,
    ): OfflineOutlineResult {
        if (outlines.isNotEmpty()) {
            val entries = outlines.map {
                OutlineEntry(it.title, it.level, if (it.page >= 0) it.page + 1 else 0)
            }
            return OfflineOutlineResult(entries, OfflineOutlineSource.PDF_OUTLINE, notice = null)
        }

        val normalizedSourceTitles = sourceTitles.map { it.trim().lowercase() }.toSet()
        val mdHeadings = ArrayList<OutlineEntry>()
        val heuristicHeadings = ArrayList<OutlineEntry>()
        val seenHeuristic = HashSet<String>()
        var currentPage = 0
        var inCodeFence = false

        for (rawLine in markdownText.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("```")) {
                inCodeFence = !inCodeFence
                continue
            }
            if (inCodeFence || trimmed.isEmpty() || trimmed == "---") continue

            val pageMatch = PAGE_MARKER_REGEX.matchEntire(trimmed)
            if (pageMatch != null) {
                currentPage = pageMatch.groupValues[1].toIntOrNull() ?: currentPage
                continue
            }

            val hm = MD_HEADING_REGEX.matchEntire(rawLine)
            if (hm != null && mdHeadings.size < 200) {
                val lvl = hm.groupValues[1].length - 1
                val txt = hm.groupValues[2].trim()
                val lower = txt.lowercase()
                val isBoilerplate = txt.isEmpty() ||
                    lower.startsWith("table of files") ||
                    lower == "table of contents" ||
                    lower == "notes & highlights" ||
                    lower.startsWith("merged study notes") ||
                    (lvl == 0 && (lower in normalizedSourceTitles || normalizedSourceTitles.any { lower.startsWith("$it (p") }))
                if (!isBoilerplate) {
                    mdHeadings.add(OutlineEntry(txt, lvl, currentPage))
                }
                continue
            }

            if (heuristicHeadings.size < 120) {
                detectHeuristicHeading(trimmed, currentPage)?.let { candidate ->
                    val dedupeKey = candidate.title.lowercase()
                    if (seenHeuristic.add(dedupeKey)) {
                        heuristicHeadings.add(candidate)
                    }
                }
            }
        }

        if (mdHeadings.isNotEmpty()) {
            return OfflineOutlineResult(mdHeadings, OfflineOutlineSource.MARKDOWN_HEADINGS, notice = null)
        }

        if (heuristicHeadings.isNotEmpty()) {
            return OfflineOutlineResult(
                entries = heuristicHeadings,
                source = OfflineOutlineSource.HEURISTIC_HEADINGS,
                notice = "No embedded PDF outline found — automatically detected ${heuristicHeadings.size} heading(s) from the text.",
            )
        }

        val fallback = sourceTitles.map { OutlineEntry(it.ifBlank { "Document" }, 0, 0) }
        return OfflineOutlineResult(
            entries = fallback,
            source = OfflineOutlineSource.FALLBACK_FILENAME_ONLY,
            notice = "No embedded PDF outline or clear headings were found in this file. Disable \"Quick Outline-Only (Offline)\" to generate a full AI Mind Map from the text.",
        )
    }

    private fun detectHeuristicHeading(line: String, page: Int): OutlineEntry? {
        if (line.length !in 4..100) return null
        if (line.startsWith("-") || line.startsWith("*") || line.startsWith(">") || line.startsWith("|") || line.startsWith("```")) {
            return null
        }
        // Reject equation-heavy or sentence-ending prose lines
        if (line.contains("$$") || line.count { it == '=' } >= 2) return null

        if (EN_CHAPTER_REGEX.matches(line) || AR_CHAPTER_REGEX.matches(line)) {
            if (line.split(Regex("\\s+")).size <= 14) {
                return OutlineEntry(line, level = 0, page = page)
            }
        }

        MULTI_NUM_HEADING_REGEX.matchEntire(line)?.let { m ->
            val numPart = m.groupValues[1]
            val titlePart = m.groupValues[2].trim()
            if (isPlausibleHeadingPhrase(titlePart)) {
                val dots = numPart.count { it == '.' }
                return OutlineEntry("$numPart $titlePart", level = dots.coerceIn(1, 2), page = page)
            }
        }

        AR_ORDINAL_HEADING_REGEX.matchEntire(line)?.let { m ->
            val titlePart = m.groupValues[1].trim()
            if (isPlausibleHeadingPhrase(titlePart)) {
                return OutlineEntry(line, level = 0, page = page)
            }
        }

        SINGLE_NUM_HEADING_REGEX.matchEntire(line)?.let { m ->
            val titlePart = m.groupValues[2].trim()
            if (isPlausibleHeadingPhrase(titlePart) && titlePart.length <= 70) {
                return OutlineEntry(line, level = 0, page = page)
            }
        }
        return null
    }

    private fun isPlausibleHeadingPhrase(text: String): Boolean {
        if (text.length !in 3..85) return false
        val last = text.last()
        if (last == '.' || last == ',' || last == ';' || last == '،' || last == '؛' || last == '?') return false
        val letters = text.count { it.isLetter() }
        if (letters < 3) return false
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return words.size in 1..12
    }

    private fun buildOfflineOutlineSummary(title: String, root: MindMapNode, notice: String? = null): String {
        val sb = StringBuilder()
        sb.append("# ").append(title).append("\n\n")
        if (!notice.isNullOrBlank()) {
            sb.append("> [!NOTE]\n> ").append(notice).append("\n\n")
        } else {
            sb.append("> [!NOTE]\n> Generated offline from document headings & PDF outline.\n\n")
        }
        fun walk(node: MindMapNode, depth: Int) {
            if (depth > 0) {
                val hashes = "#".repeat((depth + 1).coerceIn(2, 4))
                sb.append(hashes).append(' ').append(node.title).append('\n')
            }
            for (b in node.bullets) {
                sb.append("- ").append(b).append('\n')
            }
            if (node.bullets.isNotEmpty()) sb.append('\n')
            for (c in node.children) walk(c, depth + 1)
        }
        walk(root, 0)
        return sb.toString().trimEnd()
    }

    private fun buildOutlineSkeletonText(outlines: List<OutlineItem>): String {
        if (outlines.isEmpty()) return ""
        val sb = StringBuilder()
        val capped = outlines.take(min(120, outlines.size))
        for (o in capped) {
            sb.append("  ".repeat(o.level.coerceIn(0, 4)))
            sb.append("- ").append(o.title)
            if (o.page >= 0) sb.append(" (p. ").append(o.page + 1).append(')')
            sb.append('\n')
        }
        return sb.toString().trimEnd()
    }

    private fun buildStudyTitle(request: StudyRequest, report: ExtractionReport): String {
        val raw = when {
            request.sources.size == 1 -> DocumentKind.stripSuffix(request.sources[0].name)
            report.title.isNotBlank() -> report.title
            else -> "Study Notes (${max(1, request.sources.size)} files)"
        }
        val base = raw.trim().ifBlank { "Study Notes" }
        val range = report.pageRange ?: request.pageRange
        return if (request.sources.size == 1 && range != null) {
            "$base (${range.label()})"
        } else {
            base
        }
    }

    internal fun readBoundedUtf8(file: File, maxChars: Int): BoundedReadResult {
        if (!file.exists() || maxChars <= 0) return BoundedReadResult("", false)
        val sb = StringBuilder()
        var truncated = false
        BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8), 32 * 1024).use { reader ->
            val buf = CharArray(8192)
            while (sb.length < maxChars) {
                val want = min(buf.size, maxChars - sb.length)
                val n = reader.read(buf, 0, want)
                if (n < 0) break
                sb.append(buf, 0, n)
            }
            if (sb.length >= maxChars && reader.read() >= 0) {
                truncated = true
            }
        }
        return BoundedReadResult(sb.toString(), truncated)
    }

    private fun stripOuterMarkdownFence(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val nl = trimmed.indexOf('\n')
        if (nl < 0) return trimmed
        val inner = trimmed.substring(nl + 1)
        val end = inner.lastIndexOf("```")
        return if (end >= 0) inner.substring(0, end) else inner
    }
}
