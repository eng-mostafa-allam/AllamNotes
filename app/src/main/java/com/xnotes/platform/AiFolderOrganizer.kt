package com.xnotes.platform

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.xnotes.core.model.PdfKey
import com.xnotes.core.util.DocumentKind
import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiExecutionMode
import com.xnotes.settings.AiRoleHint
import com.xnotes.ui.BrowseEntry
import com.xnotes.ui.Editor
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Lightweight, memory-safe AI Folder Auto-Organize engine (BYOK, manual trigger only).
 *
 * - Extracts filenames + first 1–2 pages of text (using PDFium for `.pdf` and `.xnote` embedded PDFs,
 *   plus `.xnote` manifest metadata and `.docx` XML snippets) strictly one file at a time with
 *   immediate temp-file cleanup so RAM stays low on 2 GB devices.
 * - Uses the unified [AiClient] OpenAI-compatible client, supporting both "Primary + Auto-Fallback"
 *   and "2-Model Review".
 * - Never touches disk until the user explicitly confirms the Preview dialog.
 */
object AiFolderOrganizer {

    private const val MAX_SNIPPET_CHARS = 450
    private const val MAX_PDF_EXTRACT_BYTES = 80L * 1024L * 1024L // skip giant >80 MB PDFs for fast extraction
    private const val MAX_MANIFEST_BYTES = 512 * 1024 // read at most 512 KB of manifest.json for title/text

    /** Lightweight metadata extracted from one file in the folder. */
    data class FileMetadata(
        val entry: BrowseEntry,
        val snippet: String,
    )

    /** One proposed destination subfolder and the existing files to move into it. */
    data class PlannedGroup(
        val folderName: String,
        val files: List<BrowseEntry>,
        val folderAlreadyExists: Boolean = false,
    )

    /** Full proposed organization plan shown in the Preview & Confirmation dialog. */
    data class OrganizePlan(
        val groups: List<PlannedGroup>,
        val providerSummary: String,
    ) {
        val totalFiles: Int get() = groups.sumOf { it.files.size }
    }

    /** Result of applying a confirmed [OrganizePlan] to disk. */
    data class ApplyResult(
        val movedFiles: Int,
        val totalFiles: Int,
        val foldersUsed: Int,
    )

    /** Live progress callbacks for the locking progress dialog. */
    interface ProgressListener {
        fun onExtracting(done: Int, total: Int)
        fun onCallingApi(label: String, isReview: Boolean)
    }

    // --- 1. Lightweight Metadata Extraction ---

    fun extractMetadata(
        context: Context,
        files: List<BrowseEntry>,
        cancelled: () -> Boolean,
        listener: ProgressListener?,
    ): List<FileMetadata> {
        val tempDir = File(context.cacheDir, "ai-extract").apply { mkdirs() }
        val tempPdf = File(tempDir, "probe.pdf")
        val out = ArrayList<FileMetadata>(files.size)
        try {
            files.forEachIndexed { index, entry ->
                if (cancelled()) return out
                listener?.onExtracting(index + 1, files.size)
                val snippet = runCatching {
                    extractFileSnippet(context, entry, tempPdf)
                }.getOrDefault("")
                out.add(FileMetadata(entry = entry, snippet = snippet))
            }
        } finally {
            runCatching { tempPdf.delete() }
        }
        return out
    }

    private fun extractFileSnippet(context: Context, entry: BrowseEntry, tempPdf: File): String {
        val kind = DocumentKind.ofName(entry.name)
        return when (kind) {
            DocumentKind.PDF -> extractFromPdfUri(context, Uri.parse(entry.documentUri), entry.size, tempPdf)
            DocumentKind.NOTE -> extractFromXnoteUri(context, Uri.parse(entry.documentUri), tempPdf)
            DocumentKind.DOCX -> extractFromDocxUri(context, Uri.parse(entry.documentUri))
            DocumentKind.MARKDOWN -> extractFromMarkdownUri(context, Uri.parse(entry.documentUri))
            else -> ""
        }
    }

    private fun extractFromMarkdownUri(context: Context, uri: Uri): String {
        val text = runCatching {
            context.contentResolver.openInputStream(uri)?.use { raw ->
                val bytes = readStreamBounded(raw, 4 * 1024) ?: return@use ""
                String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
            }.orEmpty()
        }.getOrDefault("")
        return normalizeSnippet(text)
    }

    private fun extractFromPdfUri(context: Context, uri: Uri, knownSize: Long, tempPdf: File): String {
        if (knownSize > MAX_PDF_EXTRACT_BYTES) return ""
        val copied = copyUriBounded(context, uri, tempPdf, MAX_PDF_EXTRACT_BYTES)
        if (!copied) return ""
        return try {
            readFirstTwoPagesPdf(tempPdf)
        } finally {
            runCatching { tempPdf.delete() }
        }
    }

    private fun extractFromXnoteUri(context: Context, uri: Uri, tempPdf: File): String {
        var pdfText = ""
        var titleOrText = ""
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { raw ->
                ZipInputStream(BufferedInputStream(raw)).use { zis ->
                    var ze = zis.nextEntry
                    while (ze != null) {
                        val name = ze.name
                        if (!ze.isDirectory) {
                            when {
                                name == "assets/source.pdf" && pdfText.isEmpty() -> {
                                    if (copyStreamBounded(zis, tempPdf, MAX_PDF_EXTRACT_BYTES)) {
                                        pdfText = try {
                                            readFirstTwoPagesPdf(tempPdf)
                                        } finally {
                                            runCatching { tempPdf.delete() }
                                        }
                                    }
                                }
                                name == "manifest.json" && titleOrText.isEmpty() -> {
                                    val bytes = readStreamBounded(zis, MAX_MANIFEST_BYTES)
                                    if (bytes != null) {
                                        titleOrText = extractManifestSnippet(String(bytes, Charsets.UTF_8))
                                    }
                                }
                            }
                        }
                        zis.closeEntry()
                        if (pdfText.length >= MAX_SNIPPET_CHARS) break
                        ze = zis.nextEntry
                    }
                }
            }
        }
        val combined = listOf(titleOrText, pdfText).filter { it.isNotBlank() }.joinToString(" | ")
        return normalizeSnippet(combined)
    }

    private fun extractFromDocxUri(context: Context, uri: Uri): String {
        var xmlText = ""
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { raw ->
                ZipInputStream(BufferedInputStream(raw)).use { zis ->
                    var ze = zis.nextEntry
                    while (ze != null) {
                        if (!ze.isDirectory && ze.name == "word/document.xml") {
                            val bytes = readStreamBounded(zis, 128 * 1024)
                            if (bytes != null) {
                                val rawXml = String(bytes, Charsets.UTF_8)
                                xmlText = rawXml
                                    .replace(Regex("<[^>]+>"), " ")
                                    .replace("&amp;", "&")
                                    .replace("&lt;", "<")
                                    .replace("&gt;", ">")
                                    .replace("&quot;", "\"")
                            }
                            break
                        }
                        zis.closeEntry()
                        ze = zis.nextEntry
                    }
                }
            }
        }
        return normalizeSnippet(xmlText)
    }

    private fun readFirstTwoPagesPdf(pdfFile: File): String {
        val doc = PdfiumDocument.open(pdfFile)
        return try {
            val count = doc.pageCount.coerceAtMost(2)
            if (count <= 0) return ""
            val sb = StringBuilder(MAX_SNIPPET_CHARS + 64)
            for (p in 0 until count) {
                val text = doc.searchText(PdfKey.of(p, 0), PdfPriority.SEARCH)?.text.orEmpty()
                if (text.isNotBlank()) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(text)
                }
                if (sb.length >= MAX_SNIPPET_CHARS * 2) break
            }
            normalizeSnippet(sb.toString())
        } finally {
            doc.close()
        }
    }

    private fun extractManifestSnippet(jsonText: String): String {
        val parts = ArrayList<String>(4)
        // Quick lightweight regex/field peek so even a large manifest doesn't allocate a full DOM if truncated.
        val titleMatch = Regex("\"title\"\\s*:\\s*\"([^\"]{1,160})\"").find(jsonText)
        titleMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        val textRegex = Regex("\"text\"\\s*:\\s*\"([^\"]{2,200})\"")
        for (m in textRegex.findAll(jsonText).take(6)) {
            val t = m.groupValues.getOrNull(1)?.replace("\\n", " ")?.trim().orEmpty()
            if (t.isNotBlank()) parts.add(t)
        }
        return normalizeSnippet(parts.joinToString(" "))
    }

    private fun normalizeSnippet(raw: String): String {
        if (raw.isBlank()) return ""
        val clean = raw
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
        return if (clean.length <= MAX_SNIPPET_CHARS) clean else clean.take(MAX_SNIPPET_CHARS).trimEnd() + "…"
    }

    private fun copyUriBounded(context: Context, uri: Uri, dest: File, maxBytes: Long): Boolean = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            copyStreamBounded(input, dest, maxBytes)
        } ?: false
    }.getOrDefault(false)

    private fun copyStreamBounded(input: java.io.InputStream, dest: File, maxBytes: Long): Boolean = runCatching {
        FileOutputStream(dest).use { out ->
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) return@runCatching false
                out.write(buf, 0, n)
            }
        }
        true
    }.getOrDefault(false)

    private fun readStreamBounded(input: java.io.InputStream, maxBytes: Int): ByteArray? = runCatching {
        val bos = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (total < maxBytes) {
            val want = minOf(buf.size, maxBytes - total)
            val n = input.read(buf, 0, want)
            if (n <= 0) break
            bos.write(buf, 0, n)
            total += n
        }
        bos.toByteArray()
    }.getOrNull()

    // --- 2. AI Batched Planning (Multi-API BYOK) ---

    fun planWithAi(
        context: Context,
        folderName: String,
        files: List<BrowseEntry>,
        existingFolders: List<BrowseEntry>,
        configs: List<AiApiConfig>,
        mode: AiExecutionMode,
        cancelled: () -> Boolean,
        listener: ProgressListener?,
    ): Result<OrganizePlan> {
        val usable = AiApiConfig.prioritizedFor(configs.filter { it.isUsable }, AiRoleHint.FAST)
        if (usable.isEmpty()) {
            return Result.failure(AiUserException(AiErrorKind.NO_API, "No configured AI APIs."))
        }

        val metadata = extractMetadata(context, files, cancelled, listener)
        if (cancelled()) return Result.failure(AiClient.CancelledException())

        val existingNames = existingFolders.map { it.name }.toSet()
        val existingLower = existingFolders.map { it.name.lowercase(Locale.ROOT) }.toSet()
        val prompt = buildGroupingPrompt(folderName, metadata, existingNames)

        if (mode == AiExecutionMode.TWO_MODEL_REVIEW && usable.size >= 2) {
            // Stage 1: Primary proposes (falling back across remaining providers if primary fails).
            val primary = usable[0]
            val reviewer = usable[1]
            listener?.onCallingApi("${primary.name} (${primary.model})", isReview = false)
            val firstRaw = AiClient.callSingleWithRetry(
                config = primary,
                systemPrompt = SYSTEM_PROMPT,
                userPrompt = prompt,
                temperature = 0.1,
                cancelled = cancelled,
            )
            if (cancelled()) return Result.failure(AiClient.CancelledException())

            var firstGroups: List<PlannedGroup>? = null
            val stage1Failures = ArrayList<Pair<String, Throwable>>()
            if (firstRaw.isFailure) {
                val firstErr = firstRaw.exceptionOrNull()
                if (firstErr is AiClient.CancelledException || cancelled()) {
                    return Result.failure(AiClient.CancelledException())
                }
                stage1Failures.add(AiClient.providerTag(primary) to (firstErr ?: IllegalStateException("request failed")))
            } else {
                firstGroups = parseAndValidatePlan(firstRaw.getOrThrow(), files, existingLower)
                if (firstGroups == null) {
                    stage1Failures.add(AiClient.providerTag(primary) to IllegalStateException("Could not parse JSON response"))
                }
            }

            if (firstGroups == null) {
                for (alt in usable.drop(1)) {
                    if (cancelled()) return Result.failure(AiClient.CancelledException())
                    listener?.onCallingApi("${alt.name} (${alt.model})", isReview = false)
                    val altRaw = AiClient.callSingleWithRetry(
                        config = alt,
                        systemPrompt = SYSTEM_PROMPT,
                        userPrompt = prompt,
                        temperature = 0.1,
                        cancelled = cancelled,
                    )
                    if (altRaw.isFailure) {
                        val altErr = altRaw.exceptionOrNull()
                        if (altErr is AiClient.CancelledException || cancelled()) {
                            return Result.failure(AiClient.CancelledException())
                        }
                        stage1Failures.add(AiClient.providerTag(alt) to (altErr ?: IllegalStateException("request failed")))
                        continue
                    }
                    val fallbackGroups = parseAndValidatePlan(altRaw.getOrThrow(), files, existingLower)
                    if (fallbackGroups != null) {
                        return Result.success(OrganizePlan(fallbackGroups, "${alt.name} (${alt.model})"))
                    }
                    stage1Failures.add(AiClient.providerTag(alt) to IllegalStateException("Could not parse JSON response"))
                }
                return Result.failure(AiErrorClassifier.choosePrimaryFailure(stage1Failures))
            }

            // Stage 2: Second configured model reviews & refines the proposed plan.
            if (cancelled()) return Result.failure(AiClient.CancelledException())
            listener?.onCallingApi("${reviewer.name} (${reviewer.model})", isReview = true)
            val reviewPrompt = buildReviewPrompt(folderName, metadata, existingNames, planToCompactJson(firstGroups))
            val reviewRaw = AiClient.callSingleWithRetry(
                config = reviewer,
                systemPrompt = REVIEW_SYSTEM_PROMPT,
                userPrompt = reviewPrompt,
                temperature = 0.1,
                cancelled = cancelled,
            )
            if (cancelled() || reviewRaw.exceptionOrNull() is AiClient.CancelledException) {
                return Result.failure(AiClient.CancelledException())
            }
            val refinedGroups = reviewRaw.getOrNull()?.let { parseAndValidatePlan(it, files, existingLower) }

            return if (refinedGroups != null && refinedGroups.isNotEmpty()) {
                Result.success(
                    OrganizePlan(
                        groups = refinedGroups,
                        providerSummary = "${primary.name} → reviewed by ${reviewer.name}",
                    ),
                )
            } else {
                // Gracefully keep primary's valid proposal if reviewer failed/rate-limited.
                Result.success(
                    OrganizePlan(
                        groups = firstGroups,
                        providerSummary = "${primary.name} (review skipped)",
                    ),
                )
            }
        }

        // Default mode: Primary + Auto-Fallback in configured priority order (FAST role first).
        val failures = ArrayList<Pair<String, Throwable>>()
        for (cfg in usable) {
            if (cancelled()) return Result.failure(AiClient.CancelledException())
            listener?.onCallingApi("${cfg.name} (${cfg.model})", isReview = false)
            val raw = AiClient.callSingleWithRetry(
                config = cfg,
                systemPrompt = SYSTEM_PROMPT,
                userPrompt = prompt,
                temperature = 0.1,
                cancelled = cancelled,
            )
            if (raw.isFailure) {
                val err = raw.exceptionOrNull()
                if (err is AiClient.CancelledException || cancelled()) {
                    return Result.failure(AiClient.CancelledException())
                }
                failures.add(AiClient.providerTag(cfg) to (err ?: IllegalStateException("request failed")))
                continue
            }
            val parsed = parseAndValidatePlan(raw.getOrThrow(), files, existingLower)
            if (parsed == null) {
                failures.add(AiClient.providerTag(cfg) to IllegalStateException("invalid JSON response"))
                continue
            }
            return Result.success(
                OrganizePlan(
                    groups = parsed,
                    providerSummary = "${cfg.name} (${cfg.model})",
                ),
            )
        }
        return Result.failure(AiErrorClassifier.choosePrimaryFailure(failures))
    }

    // --- 3. Offline Filename-Based Fallback ---

    fun planOfflineByFilename(
        files: List<BrowseEntry>,
        existingFolders: List<BrowseEntry>,
    ): OrganizePlan {
        val existingLower = existingFolders.map { it.name.lowercase(Locale.ROOT) }.toSet()
        val numberedPattern = Regex(
            "(?i)\\b(lecture|lec|l|chapter|ch|chap|sheet|sh|tutorial|tut|lab|week|wk|unit|module|mod|part|pt|assignment|ass|hw|homework|quiz|exam|midterm|section|sec)[\\s._-]*0*(\\d{1,3})\\b",
        )
        val buckets = LinkedHashMap<String, MutableList<BrowseEntry>>()

        for (file in files) {
            val stem = DocumentKind.stripSuffix(file.name)
            val m = numberedPattern.find(stem)
            val folder = if (m != null) {
                val rawKind = m.groupValues[1].lowercase(Locale.ROOT)
                val num = m.groupValues[2].toIntOrNull() ?: 0
                when (rawKind) {
                    // Match Lecture N + Sheet N + Tutorial N + Assignment N together into "Lecture N"
                    "lecture", "lec", "l", "sheet", "sh", "tutorial", "tut", "assignment", "ass", "hw", "homework" -> "Lecture $num"
                    "chapter", "ch", "chap" -> "Chapter $num"
                    "week", "wk" -> "Week $num"
                    "lab" -> "Lab $num"
                    "unit" -> "Unit $num"
                    "module", "mod" -> "Module $num"
                    "section", "sec" -> "Section $num"
                    "quiz" -> "Quizzes"
                    "exam", "midterm" -> "Exams"
                    else -> "Part $num"
                }
            } else {
                when {
                    stem.contains("exam", ignoreCase = true) || stem.contains("midterm", ignoreCase = true) || stem.contains("final", ignoreCase = true) -> "Exams"
                    stem.contains("quiz", ignoreCase = true) -> "Quizzes"
                    stem.contains("summary", ignoreCase = true) || stem.contains("review", ignoreCase = true) || stem.contains("notes", ignoreCase = true) -> "Summaries & Notes"
                    stem.contains("book", ignoreCase = true) || stem.contains("reference", ignoreCase = true) || stem.contains("textbook", ignoreCase = true) -> "References"
                    else -> "General"
                }
            }
            buckets.getOrPut(folder) { ArrayList() }.add(file)
        }

        val groups = buckets.entries
            .sortedWith(compareBy({ naturalSortPrefix(it.key) }, { naturalSortNumber(it.key) }, { it.key.lowercase(Locale.ROOT) }))
            .map { (name, list) ->
                PlannedGroup(
                    folderName = name,
                    files = list,
                    folderAlreadyExists = name.lowercase(Locale.ROOT) in existingLower,
                )
            }
        return OrganizePlan(groups = groups, providerSummary = "Offline filename grouping")
    }

    private fun naturalSortPrefix(name: String): String = name.replace(Regex("\\d+"), "").trim().lowercase(Locale.ROOT)
    private fun naturalSortNumber(name: String): Int = Regex("(\\d+)").find(name)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: Int.MAX_VALUE

    // --- 4. Applying Confirmed Plan to Disk ---

    fun applyPlan(
        editor: Editor,
        treeUri: String,
        parentDocId: String,
        plan: OrganizePlan,
    ): ApplyResult {
        val currentChildren = editor.browseChildren(treeUri, parentDocId)
        val folderDocIds = HashMap<String, String>()
        for (child in currentChildren) {
            if (child.isDir) {
                val docId = runCatching { editor.browseDocId(child.documentUri) }.getOrNull()
                if (docId != null) folderDocIds[child.name.lowercase(Locale.ROOT)] = docId
            }
        }

        var movedTotal = 0
        var foldersUsed = 0
        for (group in plan.groups) {
            if (group.files.isEmpty()) continue
            val cleanName = sanitizeFolderName(group.folderName)
            if (cleanName.isEmpty()) continue
            val key = cleanName.lowercase(Locale.ROOT)
            var targetDocId = folderDocIds[key]
            if (targetDocId == null) {
                val created = createFolderReturningDocId(editor, treeUri, parentDocId, cleanName)
                if (created != null) {
                    targetDocId = created
                    folderDocIds[key] = created
                }
            }
            if (targetDocId != null) {
                val moved = editor.moveEntriesInto(treeUri, group.files, targetDocId)
                if (moved > 0) {
                    movedTotal += moved
                    foldersUsed++
                }
            }
        }
        return ApplyResult(movedFiles = movedTotal, totalFiles = plan.totalFiles, foldersUsed = foldersUsed)
    }

    private fun createFolderReturningDocId(
        editor: Editor,
        treeUri: String,
        parentDocId: String,
        name: String,
    ): String? {
        if (!editor.createFolder(treeUri, parentDocId, name)) return null
        val refreshed = editor.browseChildren(treeUri, parentDocId)
        val match = refreshed.firstOrNull { it.isDir && it.name.equals(name, ignoreCase = true) }
            ?: return null
        return runCatching { editor.browseDocId(match.documentUri) }.getOrNull()
    }

    // --- 5. Prompts & JSON Validation ---

    private const val SYSTEM_PROMPT = """You organize study files inside a folder into clean, logical subfolders.
Return ONLY valid JSON with no markdown or extra commentary, matching this exact schema:
{"groups":[{"folder":"Subfolder Name","files":["exact_filename_1.pdf","exact_filename_2.xnote"]}]}

Rules:
1. Group related files by BOTH numbering AND topic/content (e.g., match Lecture 1 + Sheet 1 + Tutorial 1 into "Lecture 1", Lecture 2 alone into "Lecture 2", Sheet 5 alone into "Lecture 5", Chapter 3 notes + exercises into "Chapter 3", or group unnumbered topic files under clean topic names).
2. Use the EXACT filenames provided in the input list (do not rename or omit extensions).
3. Every file may appear in at most one group.
4. Keep subfolder names short, clean, and filesystem-safe (no slashes or special characters like / \ : * ? " < > |).
5. Reuse an existing subfolder name if files clearly belong there."""

    private const val REVIEW_SYSTEM_PROMPT = """You are reviewing a proposed file organization plan for a study folder.
Verify that numbering and topics match accurately (e.g. Lecture N paired with Sheet N / Tutorial N, no mismatched numbers, clean consistent folder naming, exact filenames preserved, no duplicates).
Return ONLY the final refined JSON with no extra text:
{"groups":[{"folder":"Subfolder Name","files":["exact_filename.pdf"]}]}"""

    private fun buildGroupingPrompt(
        folderName: String,
        files: List<FileMetadata>,
        existingFolders: Set<String>,
    ): String {
        val sb = StringBuilder()
        sb.append("Current folder: ").append(folderName).append('\n')
        if (existingFolders.isNotEmpty()) {
            sb.append("Existing subfolders: ").append(existingFolders.sorted().joinToString(", ")).append('\n')
        }
        sb.append("Files to organize (").append(files.size).append("):\n")
        val arr = JSONArray()
        for (f in files) {
            val obj = JSONObject().put("name", f.entry.name)
            if (f.snippet.isNotBlank()) obj.put("preview", f.snippet)
            arr.put(obj)
        }
        sb.append(arr.toString())
        return sb.toString()
    }

    private fun buildReviewPrompt(
        folderName: String,
        files: List<FileMetadata>,
        existingFolders: Set<String>,
        proposedJson: String,
    ): String {
        val sb = StringBuilder()
        sb.append(buildGroupingPrompt(folderName, files, existingFolders))
        sb.append("\n\nProposed plan to review and refine:\n")
        sb.append(proposedJson)
        return sb.toString()
    }

    private fun planToCompactJson(groups: List<PlannedGroup>): String {
        val arr = JSONArray()
        for (g in groups) {
            val fArr = JSONArray()
            g.files.forEach { fArr.put(it.name) }
            arr.put(JSONObject().put("folder", g.folderName).put("files", fArr))
        }
        return JSONObject().put("groups", arr).toString()
    }

    private fun parseAndValidatePlan(
        rawResponse: String,
        availableFiles: List<BrowseEntry>,
        existingFoldersLower: Set<String>,
    ): List<PlannedGroup>? {
        val jsonStr = extractJsonBlock(rawResponse) ?: return null
        val root = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return null
        val arr = root.optJSONArray("groups") ?: root.optJSONArray("folders") ?: return null

        val byExact = availableFiles.associateBy { it.name }
        val byLower = availableFiles.associateBy { it.name.lowercase(Locale.ROOT) }
        val byStem = availableFiles.associateBy { DocumentKind.stripSuffix(it.name).lowercase(Locale.ROOT) }

        val assigned = HashSet<String>()
        val merged = LinkedHashMap<String, MutableList<BrowseEntry>>()

        for (i in 0 until arr.length()) {
            val g = arr.optJSONObject(i) ?: continue
            val rawFolder = g.optString("folder").ifBlank { g.optString("name") }
            val folderName = sanitizeFolderName(rawFolder)
            if (folderName.isEmpty()) continue
            val filesArr = g.optJSONArray("files") ?: continue
            for (j in 0 until filesArr.length()) {
                val fn = filesArr.optString(j).trim()
                if (fn.isEmpty()) continue
                val entry = byExact[fn]
                    ?: byLower[fn.lowercase(Locale.ROOT)]
                    ?: byStem[DocumentKind.stripSuffix(fn).lowercase(Locale.ROOT)]
                    ?: continue
                if (!assigned.add(entry.documentUri)) continue
                merged.getOrPut(folderName) { ArrayList() }.add(entry)
            }
        }

        val result = merged.entries
            .filter { it.value.isNotEmpty() }
            .map { (folder, list) ->
                PlannedGroup(
                    folderName = folder,
                    files = list,
                    folderAlreadyExists = folder.lowercase(Locale.ROOT) in existingFoldersLower,
                )
            }
        return result.ifEmpty { null }
    }

    private fun extractJsonBlock(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) return trimmed
        // Strip ```json ... ``` fences if present
        val fenced = Regex("```(?:json)?\\s*(\\{[\\s\\S]*?\\})\\s*```", RegexOption.IGNORE_CASE).find(trimmed)
        if (fenced != null) return fenced.groupValues[1]
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start >= 0 && end > start) return trimmed.substring(start, end + 1)
        return null
    }

    private fun sanitizeFolderName(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
            .trim('.')
            .take(80)
}
