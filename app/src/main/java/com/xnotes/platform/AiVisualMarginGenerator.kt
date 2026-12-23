package com.xnotes.platform

import android.content.Context
import com.xnotes.core.model.PageEdge
import com.xnotes.core.model.StickyKind
import com.xnotes.core.model.StickyStyle
import com.xnotes.core.text.MarkdownMathNormalizer
import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiExecutionMode
import org.json.JSONObject
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.InputStreamReader

data class ParsedMarginNote(
    val title: String,
    val summaryMarkdown: String,
    val svgCode: String?,
    val stickerId: String?,
    val stickyStyle: StickyStyle,
)

/**
 * Page-by-page Batch AI Visual Margin generator (Backlog #14).
 *
 * - Extracts source pages via [DocumentMarkdownExtractor] (reusing [AiMarkdownCache]).
 * - Processes strictly one page at a time to protect 2 GB RAM devices (`SM-T505N`).
 * - Skips blank/cover pages (`wordCount < 15`) without wasting API calls.
 * - Requests strict Visual-First JSON (`title`, `summaryMarkdown`, `svg`, `sticker`, `style`)
 *   with automatic Multi-API Fallback via [AiClient.completeText].
 * - Checkpoints every page immediately into [AiMarginStore] for full Resume and crash safety.
 */
object AiVisualMarginGenerator {

    internal const val MIN_CONTENT_WORDS = 15
    private const val MAX_PAGE_PROMPT_CHARS = 10_000
    private val PAGE_HEADER_RE = Regex("^##\\s+Page\\s+(\\d+)(?:\\b.*)?$", RegexOption.IGNORE_CASE)

    data class MarginRequest(
        val jobId: String,
        val source: DocumentMarkdownExtractor.SourceSpec,
        val side: PageEdge = PageEdge.RIGHT,
        val marginFraction: Double = 0.45,
        val extractionMode: DocumentMarkdownExtractor.ExtractionMode = DocumentMarkdownExtractor.ExtractionMode.SMART_HYBRID,
        val pageRange: DocumentMarkdownExtractor.PageRange? = null,
        val language: String = "en",
        val stickyKind: StickyKind = StickyKind.FIXED,
        val totalPagesHint: Int = 0,
    )

    data class MarginGenerationResult(
        val job: AiMarginJob,
        val pageCount: Int,
        val diagramCount: Int,
    )

    /**
     * Pure JVM-testable page splitter keyed by 0-based page index (`## Page N` -> `N - 1`,
     * case-insensitive). Skips completely blank pages.
     */
    fun splitMarkdownByPage(markdown: String): Map<Int, String> {
        if (markdown.isBlank()) return emptyMap()
        val pages = LinkedHashMap<Int, StringBuilder>()
        var currentPageIndex: Int? = null
        for (line in markdown.lineSequence()) {
            val match = PAGE_HEADER_RE.matchEntire(line.trim())
            if (match != null) {
                val pageNum1Based = match.groupValues[1].toIntOrNull()
                currentPageIndex = if (pageNum1Based != null && pageNum1Based >= 1) pageNum1Based - 1 else null
                continue
            }
            val idx = currentPageIndex ?: continue
            val buf = pages.getOrPut(idx) { StringBuilder() }
            if (buf.isNotEmpty()) buf.append('\n')
            buf.append(line)
        }
        val result = LinkedHashMap<Int, String>()
        for ((idx, sb) in pages.entries.sortedBy { it.key }) {
            val text = sb.toString().trim()
            if (text.isNotBlank()) {
                result[idx] = text
            }
        }
        return result
    }

    internal fun wordCount(text: String): Int =
        text.trim().split(Regex("\\s+")).count { it.isNotBlank() }

    internal fun filterContentfulPages(pages: Map<Int, String>, minWords: Int = MIN_CONTENT_WORDS): Map<Int, String> =
        pages.filterValues { wordCount(it) >= minWords }

    /**
     * Pure JVM-testable strict JSON parser for one page's visual margin output.
     *
     * Cleans markdown code fences and surrounding prose, validates `<svg ...>...</svg>` via
     * [InlineSvgRenderer.parseSvg] (discarding malformed SVG while preserving `summaryMarkdown`),
     * normalizes LaTeX math via [MarkdownMathNormalizer.normalizeAiMarkdownMath], and resolves
     * built-in sticker & sticky card style safely.
     */
    fun parseMarginJson(raw: String): ParsedMarginNote? {
        val stripped = stripThinkAndFences(raw)
        if (stripped.isBlank()) return null

        val candidate = extractJsonObjectSlice(stripped)
        val obj = runCatching { JSONObject(candidate) }.getOrNull()
            ?: runCatching { JSONObject(sanitizeJsonEscapes(candidate)) }.getOrNull()

        if (obj != null) {
            val rawTitle = restoreControlEscapes(obj.optString("title")).trim()
            val rawSummary = restoreControlEscapes(
                obj.optString("summaryMarkdown")
                    .ifBlank { obj.optString("summary") }
                    .ifBlank { obj.optString("markdown") },
            ).trim()
            if (rawTitle.isNotBlank() || rawSummary.isNotBlank()) {
                val normalizedSummary = MarkdownMathNormalizer.normalizeAiMarkdownMath(rawSummary)
                    .ifBlank { MarkdownMathNormalizer.normalizeAiMarkdownMath(rawTitle) }
                val normalizedTitle = MarkdownMathNormalizer.normalizeAiMarkdownMath(rawTitle)
                    .ifBlank { "Key Concepts" }
                val rawSvg = obj.optString("svg")
                    .ifBlank { obj.optString("svgCode") }
                    .trim()
                val validSvg = extractValidSvg(rawSvg) ?: extractValidSvg(stripped)
                val rawSticker = obj.optString("sticker")
                    .ifBlank { obj.optString("stickerId") }
                    .trim()
                    .lowercase()
                val rawStyle = obj.optString("style")
                    .ifBlank { obj.optString("stickyStyle") }
                    .trim()
                return ParsedMarginNote(
                    title = normalizedTitle,
                    summaryMarkdown = normalizedSummary,
                    svgCode = validSvg,
                    stickerId = normalizeStickerId(rawSticker),
                    stickyStyle = parseStickyStyle(rawStyle),
                )
            }
        }
        return extractFallbackMarginNote(stripped)
    }

    private fun stripThinkAndFences(raw: String): String {
        var s = raw.trim()
        s = s.replace(Regex("(?is)<think>.*?</think>"), "").trim()
        s = s.replace(Regex("(?is)^<think>.*$"), "").trim()
        s = s.replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("\\s*```\\s*$"), "")
        return s.trim()
    }

    private fun extractJsonObjectSlice(s: String): String {
        val start = s.indexOf('{')
        val end = s.lastIndexOf('}')
        return if (start >= 0 && end >= start) s.substring(start, end + 1).trim() else s.trim()
    }

    internal fun sanitizeJsonEscapes(json: String): String {
        val out = StringBuilder(json.length + 32)
        var inString = false
        var i = 0
        while (i < json.length) {
            val c = json[i]
            if (!inString) {
                if (c == '"') inString = true
                out.append(c)
                i++
                continue
            }
            if (c == '"') {
                inString = false
                out.append(c)
                i++
                continue
            }
            if (c == '\n') {
                out.append("\\n")
                i++
                continue
            }
            if (c == '\r') {
                i++
                continue
            }
            if (c == '\\' && i + 1 < json.length) {
                val next = json[i + 1]
                val next2 = json.getOrNull(i + 2)
                val isLatexCommand = (next == 'f' || next == 't' || next == 'b' || next == 'r' || next == 'n') &&
                    next2 != null && next2.isLetter() &&
                    isLikelyLatexEscape(json, i + 1)
                val isValidEscape = when (next) {
                    '"', '\\', '/' -> true
                    'b', 'f', 'n', 'r', 't' -> !isLatexCommand
                    'u' -> i + 5 < json.length && json.substring(i + 2, i + 6).all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
                    else -> false
                }
                if (isValidEscape) {
                    out.append('\\').append(next)
                    i += 2
                } else {
                    out.append("\\\\").append(next)
                    i += 2
                }
                continue
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    private fun isLikelyLatexEscape(s: String, letterIdx: Int): Boolean {
        val end = (letterIdx + 12).coerceAtMost(s.length)
        val word = s.substring(letterIdx, end).takeWhile { it.isLetter() }
        return word in LATEX_ESCAPE_COMMANDS
    }

    private fun restoreControlEscapes(s: String): String =
        s.replace("\u000C", "\\f").replace("\u0008", "\\b")

    private fun extractFallbackMarginNote(stripped: String): ParsedMarginNote? {
        val validSvg = extractValidSvg(stripped)
        val titleMatch = Regex("\"title\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(stripped)
        val summaryMatch = Regex("\"(?:summaryMarkdown|summary|markdown)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(stripped)
        val stickerMatch = Regex("\"(?:sticker|stickerId)\"\\s*:\\s*\"([^\"]+)\"").find(stripped)
        val styleMatch = Regex("\"(?:style|stickyStyle)\"\\s*:\\s*\"([^\"]+)\"").find(stripped)

        if (titleMatch != null || summaryMatch != null) {
            val title = unescapeLoose(titleMatch?.groupValues?.get(1).orEmpty()).trim().ifBlank { "Key Concepts" }
            val summary = unescapeLoose(summaryMatch?.groupValues?.get(1).orEmpty()).trim().ifBlank { title }
            return ParsedMarginNote(
                title = MarkdownMathNormalizer.normalizeAiMarkdownMath(title),
                summaryMarkdown = MarkdownMathNormalizer.normalizeAiMarkdownMath(summary),
                svgCode = validSvg,
                stickerId = normalizeStickerId(stickerMatch?.groupValues?.get(1).orEmpty()),
                stickyStyle = parseStickyStyle(styleMatch?.groupValues?.get(1).orEmpty()),
            )
        }

        // Plain Markdown fallback (only when response is not an empty/broken JSON stub).
        val withoutSvg = stripped.replace(Regex("(?is)<svg\\b[^>]*>.*?</svg>"), "").trim()
        val looksLikeBrokenJson = withoutSvg.startsWith("{") && withoutSvg.contains("\"summaryMarkdown\"")
        if (withoutSvg.isBlank() || looksLikeBrokenJson) return null
        val lines = withoutSvg.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
        if (lines.isEmpty()) return null
        val firstLine = lines.first().trimStart('#', '*', '-', ' ').trim()
        val title = firstLine.take(64).ifBlank { "Key Concepts" }
        val body = MarkdownMathNormalizer.normalizeAiMarkdownMath(withoutSvg.take(1600))
        return ParsedMarginNote(
            title = MarkdownMathNormalizer.normalizeAiMarkdownMath(title),
            summaryMarkdown = body,
            svgCode = validSvg,
            stickerId = null,
            stickyStyle = StickyStyle.INDEX_CARD,
        )
    }

    private fun unescapeLoose(raw: String): String =
        raw.replace("\\n", "\n")
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .let(::restoreControlEscapes)

    private val LATEX_ESCAPE_COMMANDS = setOf(
        "frac", "forall", "flat",
        "text", "textbf", "textit", "textrm", "theta", "times", "to", "tau", "tan", "tanh", "triangle", "tilde", "top",
        "beta", "bar", "binom", "begin", "bf", "mathbf", "big", "bigcap", "bigcup", "bullet", "bot",
        "nabla", "neq", "ne", "nu", "neg", "not", "ni", "notin", "natural",
        "rightarrow", "Rightarrow", "rho", "right", "rceil", "rfloor", "rangle", "rm", "mathrm",
    )

    private fun extractValidSvg(rawSvg: String): String? {
        if (rawSvg.isBlank()) return null
        var s = rawSvg.trim()
        s = s.replace(Regex("^```(?:svg|xml)?\\s*", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("\\s*```\\s*$"), "").trim()
        val start = s.indexOf("<svg", ignoreCase = true)
        val end = s.lastIndexOf("</svg>", ignoreCase = true)
        if (start < 0 || end < 0 || end < start) return null
        val candidate = s.substring(start, end + 6).trim()
        return if (InlineSvgRenderer.parseSvg(candidate) != null) candidate else null
    }

    internal fun normalizeStickerId(raw: String): String? = when (raw.trim().lowercase()) {
        "", "none", "null" -> null
        "exam" -> BuiltInStickers.Kind.EXAM.id
        "formula" -> BuiltInStickers.Kind.FORMULA.id
        "warning" -> BuiltInStickers.Kind.WARNING.id
        "tip", "idea" -> BuiltInStickers.Kind.IDEA.id
        "key", "star" -> BuiltInStickers.Kind.STAR.id
        "check" -> BuiltInStickers.Kind.CHECK.id
        "question" -> BuiltInStickers.Kind.QUESTION.id
        else -> BuiltInStickers.Kind.entries.firstOrNull { it.id.equals(raw, ignoreCase = true) }?.id
    }

    private fun parseStickyStyle(raw: String): StickyStyle {
        if (raw.isBlank()) return StickyStyle.INDEX_CARD
        val upper = raw.trim().uppercase()
        return StickyStyle.entries.firstOrNull {
            it.name == upper || it.id.equals(raw.trim(), ignoreCase = true)
        } ?: StickyStyle.INDEX_CARD
    }

    fun generate(
        context: Context,
        request: MarginRequest,
        aiConfigs: List<AiApiConfig>,
        executionMode: AiExecutionMode,
        cancelled: () -> Boolean,
        onProgress: (phase: String, detail: String, processed: Int, total: Int, cachedPages: Int, visionPages: Int) -> Unit,
    ): MarginGenerationResult {
        val appContext = context.applicationContext
        val store = AiMarginStore.get(appContext)
        val existing = store.getJob(request.jobId)

        val report = DocumentMarkdownExtractor.extractToMarkdownFile(
            context = appContext,
            sources = listOf(request.source),
            mode = request.extractionMode,
            aiConfigs = aiConfigs,
            cancelled = cancelled,
            onProgress = onProgress,
            pageRange = request.pageRange,
        )
        if (cancelled()) throw AiClient.CancelledException()

        val extractedMarkdown = readBoundedText(report.outputFile, maxChars = 3_500_000)
        val allPages = splitMarkdownByPage(extractedMarkdown)
        if (allPages.isEmpty()) {
            throw AiUserException(AiErrorKind.NO_READABLE_TEXT, "No readable pages extracted for visual margin")
        }

        val rangedPages = if (request.pageRange != null) {
            val lo = (request.pageRange.startPage1Based - 1).coerceAtLeast(0)
            val hi = (request.pageRange.endPage1Based - 1).coerceAtLeast(lo)
            allPages.filterKeys { it in lo..hi }
        } else {
            allPages
        }
        val contentPages = filterContentfulPages(rangedPages, MIN_CONTENT_WORDS)
        val targetPages = if (contentPages.isNotEmpty()) contentPages else rangedPages
        if (targetPages.isEmpty()) {
            throw AiUserException(AiErrorKind.NO_READABLE_TEXT, "No readable content pages in selected range")
        }

        val orderedPages = targetPages.entries.sortedBy { it.key }
        val startPage1 = request.pageRange?.startPage1Based ?: (orderedPages.first().key + 1)
        val endPage1 = request.pageRange?.endPage1Based ?: (orderedPages.last().key + 1)

        val alreadyCompletedIndices = store.getPageResults(request.jobId).map { it.pageIndex }.toHashSet()
        var completedCount = orderedPages.count { it.key in alreadyCompletedIndices }

        val now = System.currentTimeMillis()
        val baseJob = AiMarginJob(
            jobId = request.jobId,
            docUri = request.source.uri,
            docName = request.source.name,
            side = if (request.side == PageEdge.LEFT) PageEdge.LEFT else PageEdge.RIGHT,
            marginFraction = request.marginFraction.coerceIn(0.30, 0.70),
            extractionMode = request.extractionMode,
            language = request.language.ifBlank { "en" },
            stickyKind = request.stickyKind,
            startPage = startPage1,
            endPage = endPage1,
            completedPages = completedCount,
            totalPages = orderedPages.size,
            status = AiMarginJobStatus.RUNNING,
            applied = false,
            lastError = null,
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
        )
        store.saveJob(baseJob)

        try {
            for ((pageIndex, pageText) in orderedPages) {
                if (pageIndex in alreadyCompletedIndices) continue
                if (cancelled()) {
                    store.saveJob(
                        baseJob.copy(
                            status = AiMarginJobStatus.PAUSED,
                            completedPages = completedCount,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    )
                    throw AiClient.CancelledException()
                }
                val page1Based = pageIndex + 1
                onProgress(
                    "Visual Margin",
                    "Page $page1Based • ${request.source.name}",
                    completedCount,
                    orderedPages.size,
                    report.cachedPageHits,
                    report.visionPagesUsed,
                )

                fun callModel(prompt: String, candidateConfigs: List<AiApiConfig> = aiConfigs) = AiClient.completeText(
                    configs = candidateConfigs,
                    mode = executionMode,
                    systemPrompt = "You are a visual study-notes architect creating concise margin diagrams and cards. Return strict JSON only. Use single quotes inside SVG attributes and double-escape LaTeX backslashes.",
                    userPrompt = prompt,
                    temperature = 0.25,
                    maxTokens = 4096,
                    cancelled = cancelled,
                    onStatus = { label, _ ->
                        onProgress(
                            "Visual Margin",
                            "Page $page1Based • $label",
                            completedCount,
                            orderedPages.size,
                            report.cachedPageHits,
                            report.visionPagesUsed,
                        )
                    },
                )

                val prompt = buildPrompt(page1Based, request.source.name, pageText, request.language)
                var response = callModel(prompt)
                if (response.isFailure) {
                    throw response.exceptionOrNull() ?: IllegalStateException("Visual margin generation failed")
                }
                val firstResult = response.getOrThrow()
                var parsed = parseMarginJson(firstResult.content)
                if (parsed == null) {
                    val strictPrompt = prompt + "\n\nSTRICT REMINDER: Return ONLY one valid JSON object with keys title, summaryMarkdown, svg, sticker, style. Escape all backslashes (\\\\) and use single quotes inside svg."
                    // Try remaining configured providers first if available, else retry the same provider.
                    val usable = aiConfigs.filter { it.isUsable }
                    val alternateConfigs = usable.filterNot {
                        it.model.trim().equals(firstResult.model.trim(), ignoreCase = true) &&
                            firstResult.providerLabel.contains(it.name, ignoreCase = true)
                    }
                    val retryConfigs = if (alternateConfigs.isNotEmpty()) alternateConfigs else aiConfigs
                    response = callModel(strictPrompt, retryConfigs)
                    if (response.isSuccess) {
                        parsed = parseMarginJson(response.getOrThrow().content)
                    }
                }
                if (parsed == null) {
                    if (orderedPages.size == 1) {
                        throw AiUserException(AiErrorKind.BAD_RESPONSE, "Page $page1Based returned invalid margin JSON")
                    }
                    AiErrorClassifier.logWarning("Visual margin skipped page $page1Based due to invalid AI JSON")
                    continue
                }

                val savedAt = System.currentTimeMillis()
                completedCount++
                val pageResult = AiMarginPageResult(
                    jobId = request.jobId,
                    pageIndex = pageIndex,
                    title = parsed.title,
                    summaryMarkdown = parsed.summaryMarkdown,
                    svgCode = parsed.svgCode,
                    stickerId = parsed.stickerId,
                    stickyStyle = parsed.stickyStyle,
                    updatedAt = savedAt,
                )
                val updatedJob = baseJob.copy(
                    completedPages = completedCount,
                    totalPages = orderedPages.size,
                    status = if (completedCount >= orderedPages.size) AiMarginJobStatus.COMPLETED else AiMarginJobStatus.RUNNING,
                    lastError = null,
                    updatedAt = savedAt,
                )
                store.savePageResultAndProgress(updatedJob, pageResult)
                alreadyCompletedIndices.add(pageIndex)
            }

            val allSavedResults = store.getPageResults(request.jobId)
            if (allSavedResults.isEmpty()) {
                throw AiUserException(AiErrorKind.BAD_RESPONSE, "Visual margin generation produced no pages")
            }
            val finalJob = baseJob.copy(
                status = AiMarginJobStatus.COMPLETED,
                completedPages = orderedPages.size,
                totalPages = orderedPages.size,
                applied = false,
                lastError = null,
                updatedAt = System.currentTimeMillis(),
            )
            store.saveJob(finalJob)
            val diagramCount = allSavedResults.count { !it.svgCode.isNullOrBlank() }
            return MarginGenerationResult(
                job = finalJob,
                pageCount = allSavedResults.size,
                diagramCount = diagramCount,
            )
        } catch (t: Throwable) {
            val cancelledNow = cancelled() || t is AiClient.CancelledException
            val status = if (cancelledNow) AiMarginJobStatus.PAUSED else AiMarginJobStatus.FAILED
            val errMsg = if (cancelledNow) {
                "Paused: generation cancelled"
            } else {
                AiErrorClassifier.defaultMessageFor(AiErrorClassifier.classify(t))
            }
            val current = store.getJob(request.jobId) ?: baseJob
            store.saveJob(
                current.copy(
                    status = status,
                    completedPages = completedCount,
                    totalPages = orderedPages.size,
                    lastError = errMsg,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
            if (cancelledNow) throw AiClient.CancelledException()
            throw t
        }
    }

    private fun readBoundedText(file: java.io.File, maxChars: Int): String {
        if (!file.exists()) return ""
        val sb = StringBuilder()
        BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { reader ->
            val buf = CharArray(8192)
            while (sb.length < maxChars) {
                val read = reader.read(buf)
                if (read <= 0) break
                val take = minOf(read, maxChars - sb.length)
                sb.append(buf, 0, take)
            }
        }
        return sb.toString()
    }

    internal fun buildPrompt(page1Based: Int, docName: String, pageText: String, language: String): String {
        val langRule = when (language.lowercase()) {
            "en" -> "Write title, summaryMarkdown, and SVG labels strictly in clear, concise academic English."
            "ar" -> "Write title and summaryMarkdown in clear, concise academic Arabic (keep key scientific terms and formulas in English/LaTeX). Keep SVG labels short and clear."
            else -> "Match the primary language of the page text."
        }
        return """
Create a high-yield VISUAL MARGIN study aid for Page $page1Based of "$docName".
$langRule
Visual-First Rules:
- Return ONLY one valid JSON object with this exact schema:
{
  "title": "Short core concept title (3-7 words)",
  "summaryMarkdown": "3-5 crisp high-yield bullets + formulas (${'$'}...${'$'} / ${'$'}${'$'}...${'$'}${'$'}) + mnemonic or exam trap (max ~110 words, no walls of text)",
  "svg": "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 360 220'>...</svg>",
  "sticker": "exam|formula|warning|tip|key|star|none",
  "style": "CLASSIC|INDEX_CARD|LINED|GRID|TAPE|MINIMAL"
}
- The "svg" MUST be a clean, readable diagram (flowchart, cause-effect boxes, relationship schema, visual formula card, or comparison diagram) using ONLY <rect>, <circle>, <ellipse>, <line>, <polyline>, <polygon>, <path>, <text> with high-contrast colors, clean spacing, and zero overlapping text inside viewBox="0 0 360 220".
- Choose the most fitting "sticker" and "style" for this page's topic.

Page $page1Based content:
${pageText.take(MAX_PAGE_PROMPT_CHARS)}
""".trimIndent()
    }
}
