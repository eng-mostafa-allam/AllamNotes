package com.xnotes.platform

import android.content.Context
import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiExecutionMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.max

data class McqSemanticChunk(
    val text: String,
    val sourceFile: String,
    val pageNumber: Int,
    val topic: String,
)

object SemanticChunker {
    private const val MIN_WORDS = 1500
    private const val MAX_WORDS = 2500
    private const val MIN_CHARS = 9000
    private const val MAX_CHARS = 15000

    fun chunk(markdown: String, fallbackSource: String = "Source"): List<McqSemanticChunk> {
        if (markdown.isBlank()) return emptyList()
        var source = fallbackSource
        var page = 1
        val sections = ArrayList<McqSemanticChunk>()
        val current = StringBuilder()
        var topic = "General"
        val flush = {
            val text = current.toString().trim()
            if (text.isNotBlank()) sections.add(McqSemanticChunk(text, source, page, topic))
            current.setLength(0)
        }
        for (line in markdown.lineSequence()) {
            val sourceMatch = Regex("^#\\s+(.+)$").matchEntire(line.trim())
            if (sourceMatch != null) {
                if (current.isNotEmpty()) flush()
                source = sourceMatch.groupValues[1].substringBefore(" (pp. ").substringBefore(" (p. ").trim()
            }
            val pageMatch = Regex("^##\\s+Page\\s+(\\d+)$", RegexOption.IGNORE_CASE).matchEntire(line.trim())
            if (pageMatch != null) {
                if (current.isNotEmpty()) flush()
                page = pageMatch.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: page
            }
            val heading = Regex("^#{2,3}\\s+(.+)$").matchEntire(line.trim())
            if (heading != null && !line.trim().startsWith("## Page ", ignoreCase = true)) {
                if (wordCount(current.toString()) >= 40) flush()
                topic = heading.groupValues[1].trim()
            }
            current.append(line).append('\n')
        }
        if (current.isNotEmpty()) flush()

        if (sections.isEmpty()) return emptyList()
        val merged = ArrayList<McqSemanticChunk>()
        for (section in sections) {
            val wc = wordCount(section.text)
            if (wc < 40 && merged.isNotEmpty()) {
                val last = merged.removeAt(merged.lastIndex)
                merged.add(last.copy(text = last.text.trimEnd() + "\n" + section.text.trim(), topic = if (last.topic == "General") section.topic else last.topic))
            } else merged.add(section)
        }
        val balanced = ArrayList<McqSemanticChunk>()
        for (section in merged) {
            if (wordCount(section.text) <= MAX_WORDS && section.text.length <= MAX_CHARS) {
                balanced.add(section)
                continue
            }
            splitBySentence(section).forEach { balanced.add(it) }
        }
        // Merge undersized adjacent sections without crossing source/page boundaries when avoidable.
        val finalChunks = ArrayList<McqSemanticChunk>()
        for (chunk in balanced) {
            if (finalChunks.isEmpty()) { finalChunks.add(chunk); continue }
            val last = finalChunks.removeAt(finalChunks.lastIndex)
            val combinedWords = wordCount(last.text) + wordCount(chunk.text)
            if (combinedWords < MIN_WORDS && last.sourceFile == chunk.sourceFile &&
                last.text.length + chunk.text.length <= MAX_CHARS
            ) {
                finalChunks.add(last.copy(text = last.text.trimEnd() + "\n" + chunk.text, pageNumber = minOf(last.pageNumber, chunk.pageNumber)))
            } else finalChunks.add(last).also { finalChunks.add(chunk) }
        }
        return finalChunks
    }

    private fun splitBySentence(section: McqSemanticChunk): List<McqSemanticChunk> {
        val rawSentences = Regex("(?<=[.!?؟。])\\s+|\\n+").split(section.text).filter { it.isNotBlank() }
        val sentences = rawSentences.flatMap { part ->
            if (wordCount(part) <= MAX_WORDS && part.length <= MAX_CHARS) listOf(part)
            else {
                val words = part.split(Regex("\\s+")).filter { it.isNotBlank() }
                val pieces = ArrayList<String>()
                val sb = StringBuilder()
                var wc = 0
                for (w in words) {
                    if (sb.isNotEmpty() && (wc + 1 >= MAX_WORDS || sb.length + 1 + w.length >= MAX_CHARS)) {
                        pieces.add(sb.toString())
                        sb.setLength(0)
                        wc = 0
                    }
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(w)
                    wc++
                }
                if (sb.isNotEmpty()) pieces.add(sb.toString())
                pieces
            }
        }
        val result = ArrayList<McqSemanticChunk>()
        val buf = StringBuilder()
        var page = section.pageNumber
        for (sentence in sentences) {
            val next = if (buf.isEmpty()) sentence else buf.toString() + " " + sentence
            if ((wordCount(next) >= MAX_WORDS || next.length >= MAX_CHARS) && buf.isNotEmpty()) {
                result.add(McqSemanticChunk(buf.toString().trim(), section.sourceFile, page, section.topic))
                buf.setLength(0)
                page = section.pageNumber
            }
            buf.append(if (buf.isEmpty()) "" else " ").append(sentence)
        }
        if (buf.isNotEmpty()) result.add(McqSemanticChunk(buf.toString().trim(), section.sourceFile, page, section.topic))
        return result
    }

    fun wordCount(text: String): Int =
        text.trim().split(Regex("\\s+")).count { it.isNotBlank() }
}

data class ParsedMcq(
    val question: String,
    val options: List<String>,
    val correctIndex: Int,
    val explanation: String,
    val topic: String,
    val difficulty: McqDifficulty,
)

object AiMcqGenerator {
    fun normalizedHash(text: String): String =
        text.lowercase()
            .replace(Regex("[\\p{M}\\p{P}\\p{S}]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun tokenJaccard(a: String, b: String): Double {
        val aa = normalizedHash(a).split(' ').filter { it.isNotBlank() }.toSet()
        val bb = normalizedHash(b).split(' ').filter { it.isNotBlank() }.toSet()
        if (aa.isEmpty() && bb.isEmpty()) return 1.0
        if (aa.isEmpty() || bb.isEmpty()) return 0.0
        val intersection = aa.intersect(bb).size.toDouble()
        val union = aa.union(bb).size.toDouble()
        return if (union == 0.0) 0.0 else intersection / union
    }

    fun isDuplicate(candidate: String, existing: Collection<String>, threshold: Double = 0.82): Boolean =
        existing.any { tokenJaccard(candidate, it) >= threshold }

    fun parseMcqJson(raw: String): List<ParsedMcq> {
        val cleaned = stripToJson(raw)
        fun parseRoot(json: String): JSONArray? = runCatching {
            if (json.trimStart().startsWith("[")) JSONArray(json)
            else JSONObject(json).optJSONArray("questions") ?: JSONObject(json).optJSONArray("items")
        }.getOrNull()
        val sanitized = AiVisualMarginGenerator.sanitizeJsonEscapes(cleaned)
        val root = parseRoot(cleaned)
            ?: parseRoot(sanitized)
            ?: recoverTruncatedJsonArray(sanitized)
            ?: return emptyList()
        val parsed = ArrayList<ParsedMcq>()
        for (i in 0 until root.length()) {
            val obj = root.optJSONObject(i) ?: continue
            val question = obj.optString("question").ifBlank { obj.optString("text") }
                .replace("\u000C", "\\f").replace("\u0008", "\\b").trim()
            val options = obj.optJSONArray("options") ?: continue
            val values = (0 until options.length()).map {
                options.optString(it).replace("\u000C", "\\f").replace("\u0008", "\\b").trim()
            }.take(4)
            val correct = resolveCorrectIndex(obj)
            val explanation = obj.optString("explanation")
                .replace("\u000C", "\\f").replace("\u0008", "\\b").trim()
                .ifBlank { "Review the source page to verify the correct answer." }
            val topic = obj.optString("topic").trim().ifBlank { "General" }
            val difficulty = runCatching { McqDifficulty.valueOf(obj.optString("difficulty", "MEDIUM").uppercase()) }.getOrElse { McqDifficulty.MEDIUM }
            if (question.isBlank() || values.size != 4 || values.any { it.isBlank() } || values.toSet().size != 4 || correct !in 0..3) continue
            parsed.add(ParsedMcq(question, values, correct, explanation, topic, difficulty))
        }
        return parsed
    }

    private fun resolveCorrectIndex(obj: JSONObject): Int {
        val direct = obj.optInt("correctIndex", obj.optInt("correct_index", -1))
        if (direct in 0..3) return direct
        val raw = obj.optString("correctIndex")
            .ifBlank { obj.optString("correct_index") }
            .ifBlank { obj.optString("answer") }
            .trim()
        raw.toIntOrNull()?.takeIf { it in 0..3 }?.let { return it }
        return when (raw.uppercase().firstOrNull()) {
            'A' -> 0
            'B' -> 1
            'C' -> 2
            'D' -> 3
            else -> -1
        }
    }

    /** Recovers complete question objects from a response whose tail was truncated by maxTokens. */
    private fun recoverTruncatedJsonArray(sanitized: String): JSONArray? {
        val arrayStart = sanitized.indexOf('[')
        if (arrayStart < 0) return null
        val slice = sanitized.substring(arrayStart)
        var lastGoodEnd = slice.lastIndexOf('}')
        while (lastGoodEnd > 0) {
            val candidate = slice.substring(0, lastGoodEnd + 1).trimEnd(',', ' ', '\n', '\r', '\t') + "]"
            val arr = runCatching { JSONArray(candidate) }.getOrNull()
            if (arr != null && arr.length() > 0) return arr
            lastGoodEnd = slice.lastIndexOf('}', lastGoodEnd - 1)
        }
        return null
    }

    private fun stripToJson(raw: String): String {
        var s = raw.trim()
        s = s.replace(Regex("(?is)<think>.*?</think>"), "").trim()
        s = s.replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("\\s*```\\s*$"), "")
        val array = s.indexOf('[')
        val objectIndex = s.indexOf('{')
        val start = if (array >= 0 && (objectIndex < 0 || array < objectIndex)) array else objectIndex
        if (start >= 0) s = s.substring(start)
        val lastArray = s.lastIndexOf(']')
        val lastObject = s.lastIndexOf('}')
        val end = max(lastArray, lastObject)
        return if (end >= 0) s.substring(0, end + 1).trim() else s
    }

    data class McqRequest(
        val jobId: String,
        val title: String,
        val subjectKey: String,
        val mode: McqMode,
        val sources: List<DocumentMarkdownExtractor.SourceSpec>,
        val extractionMode: DocumentMarkdownExtractor.ExtractionMode,
        val pageRange: DocumentMarkdownExtractor.PageRange? = null,
        val language: String = "en",
    )

    fun serializeSources(sources: List<DocumentMarkdownExtractor.SourceSpec>): String =
        JSONArray().apply {
            sources.forEach { source ->
                put(JSONObject().apply {
                    put("uri", source.uri)
                    put("name", source.name)
                    put("size", source.size)
                    put("modified", source.modified)
                    put("parentDocId", source.parentDocId ?: JSONObject.NULL)
                })
            }
        }.toString()

    fun deserializeSources(json: String): List<DocumentMarkdownExtractor.SourceSpec> {
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                when (val item = array.opt(index)) {
                    is JSONObject -> {
                        val uri = item.optString("uri")
                        if (uri.isNotBlank()) add(
                            DocumentMarkdownExtractor.SourceSpec(
                                uri = uri,
                                name = item.optString("name").ifBlank { uri.substringAfterLast('/') },
                                size = item.optLong("size"),
                                modified = item.optLong("modified"),
                                parentDocId = item.optString("parentDocId").takeIf { it.isNotBlank() && it != "null" },
                            ),
                        )
                    }
                    is String -> if (item.isNotBlank()) add(
                        DocumentMarkdownExtractor.SourceSpec(uri = item, name = item.substringAfterLast('/')),
                    )
                }
            }
        }
    }

    fun generate(
        context: Context,
        request: McqRequest,
        aiConfigs: List<AiApiConfig>,
        executionMode: AiExecutionMode,
        cancelled: () -> Boolean,
        onProgress: (phase: String, detail: String, processed: Int, total: Int, cachedPages: Int, visionPages: Int) -> Unit,
    ): McqJob {
        val store = McqStore.get(context.applicationContext)
        val existing = store.getJob(request.jobId)
        val report = DocumentMarkdownExtractor.extractToMarkdownFile(
            context = context.applicationContext,
            sources = request.sources,
            mode = request.extractionMode,
            aiConfigs = aiConfigs,
            cancelled = cancelled,
            onProgress = onProgress,
            pageRange = request.pageRange,
        )
        if (cancelled()) throw AiClient.CancelledException()
        val markdown = report.outputFile.takeIf { it.exists() }?.readText(Charsets.UTF_8)?.take(2_000_000) ?: ""
        val chunks = SemanticChunker.chunk(markdown, request.sources.firstOrNull()?.name ?: "Source")
        if (chunks.isEmpty()) throw AiUserException(AiErrorKind.NO_READABLE_TEXT, "No readable text extracted for MCQ")
        val targetChunks = if (request.mode == McqMode.QUICK_QUIZ && chunks.size > 2) {
            val middleStart = (chunks.size / 3).coerceAtLeast(1)
            val middleEnd = (chunks.size * 2 / 3).coerceAtLeast(middleStart + 1).coerceAtMost(chunks.lastIndex)
            val importantIndex = (middleStart..middleEnd).maxByOrNull { SemanticChunker.wordCount(chunks[it].text) }
                ?: chunks.size / 2
            listOf(chunks.first(), chunks[importantIndex])
        } else if (request.mode == McqMode.QUICK_QUIZ) {
            chunks.take(2)
        } else {
            chunks
        }
        val now = System.currentTimeMillis()
        val baseJob = McqJob(
            jobId = request.jobId,
            title = request.title,
            subjectKey = request.subjectKey,
            mode = request.mode,
            status = McqJobStatus.RUNNING,
            sourcesJson = serializeSources(request.sources),
            chunksJson = org.json.JSONArray(chunks.map { it.text.take(500) }).toString(),
            completedChunks = existing?.completedChunks ?: 0,
            totalChunks = targetChunks.size,
            language = request.language,
            lastError = null,
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
        )
        store.saveJob(baseJob)

        val recentTopics = LinkedHashSet<String>()
        var completed = baseJob.completedChunks.coerceIn(0, targetChunks.size)
        try {
            for ((targetIndex, chunk) in targetChunks.withIndex()) {
                val chunkIndex = chunks.indexOf(chunk).coerceAtLeast(0)
                if (targetIndex < completed) continue
                if (cancelled()) {
                    store.saveJob(baseJob.copy(status = McqJobStatus.PAUSED, completedChunks = completed, updatedAt = System.currentTimeMillis()))
                    throw AiClient.CancelledException()
                }
                onProgress("Generating MCQ", "${chunk.topic} • ${chunk.sourceFile}", targetIndex, targetChunks.size, report.cachedPageHits, report.visionPagesUsed)
                fun requestChunk(prompt: String, candidateConfigs: List<AiApiConfig> = aiConfigs) = AiClient.completeText(
                    configs = candidateConfigs,
                    mode = executionMode,
                    systemPrompt = "You are an exam question generator. Return only valid JSON. Double-escape any LaTeX backslashes.",
                    userPrompt = prompt,
                    temperature = 0.30,
                    maxTokens = if (request.mode == McqMode.QUICK_QUIZ) 4500 else 7500,
                    readTimeoutMs = AiClient.DEEP_EXAM_READ_TIMEOUT_MS,
                    cancelled = cancelled,
                    onStatus = { label, _ -> onProgress("Generating MCQ", label, targetIndex, targetChunks.size, report.cachedPageHits, report.visionPagesUsed) },
                )
                val chunkPrompt = buildPrompt(chunk, request.mode, request.language, recentTopics.toList())
                var result = requestChunk(chunkPrompt)
                if (result.isFailure) throw result.exceptionOrNull() ?: IllegalStateException("MCQ generation failed")
                val firstResult = result.getOrThrow()
                var parsed = parseMcqJson(firstResult.content)
                if (parsed.isEmpty()) {
                    val strictPrompt = chunkPrompt +
                        "\n\nSTRICT REMINDER: Return a non-empty JSON object with a questions array and valid four-option questions. Escape all backslashes (\\\\). No prose or markdown."
                    val usable = aiConfigs.filter { it.isUsable }
                    val alternateConfigs = usable.filterNot {
                        it.model.trim().equals(firstResult.model.trim(), ignoreCase = true) &&
                            firstResult.providerLabel.contains(it.name, ignoreCase = true)
                    }
                    val retryConfigs = if (alternateConfigs.isNotEmpty()) alternateConfigs else aiConfigs
                    result = requestChunk(strictPrompt, retryConfigs)
                    if (result.isSuccess) {
                        parsed = parseMcqJson(result.getOrThrow().content)
                    }
                }
                val existingTexts = store.getQuestions(request.jobId).map { it.question }.toMutableList()
                val deduped = parsed.filter { p ->
                    val duplicate = isDuplicate(p.question, existingTexts)
                    if (!duplicate) existingTexts.add(p.question)
                    !duplicate
                }
                val questions = deduped.map { p ->
                    McqQuestion(
                        id = UUID.nameUUIDFromBytes((request.jobId + "|" + chunkIndex + "|" + p.question).toByteArray()).toString(),
                        jobId = request.jobId,
                        subjectKey = request.subjectKey,
                        chunkIndex = chunkIndex,
                        question = p.question,
                        options = p.options,
                        correctIndex = p.correctIndex,
                        explanation = p.explanation,
                        topic = p.topic,
                        sourceFile = chunk.sourceFile,
                        pageNumber = chunk.pageNumber,
                        difficulty = p.difficulty,
                        normalizedHash = normalizedHash(p.question),
                        createdAt = System.currentTimeMillis(),
                    )
                }.take(if (request.mode == McqMode.QUICK_QUIZ) 10 else Int.MAX_VALUE)
                questions.forEach { recentTopics.add(it.topic); if (recentTopics.size > 15) recentTopics.remove(recentTopics.first()) }
                completed = targetIndex + 1
                val updated = baseJob.copy(status = if (completed >= targetChunks.size) McqJobStatus.COMPLETED else McqJobStatus.RUNNING,
                    completedChunks = completed, totalChunks = targetChunks.size, updatedAt = System.currentTimeMillis())
                store.saveChunkQuestionsAndProgress(updated, targetIndex, questions)
            }
            if (store.getQuestions(request.jobId).isEmpty()) {
                throw AiUserException(AiErrorKind.BAD_RESPONSE, "MCQ generation returned no valid questions")
            }
            val finalJob = baseJob.copy(
                status = McqJobStatus.COMPLETED,
                completedChunks = targetChunks.size,
                totalChunks = targetChunks.size,
                lastError = null,
                updatedAt = System.currentTimeMillis(),
            )
            store.saveJob(finalJob)
            return finalJob
        } catch (t: Throwable) {
            val cancelledNow = cancelled() || t is AiClient.CancelledException
            val status = if (cancelledNow) McqJobStatus.PAUSED else McqJobStatus.FAILED
            val message = if (cancelledNow) "Paused: generation cancelled" else AiErrorClassifier.defaultMessageFor(AiErrorClassifier.classify(t))
            val paused = (store.getJob(request.jobId) ?: baseJob).copy(status = status, completedChunks = completed, lastError = message, updatedAt = System.currentTimeMillis())
            store.saveJob(paused)
            if (cancelledNow) throw AiClient.CancelledException()
            throw t
        }
    }

    private fun buildPrompt(chunk: McqSemanticChunk, mode: McqMode, language: String, recentTopics: List<String>): String {
        val count = if (mode == McqMode.QUICK_QUIZ) "5 to 10" else "6 to 12"
        val languageInstruction = when (language) {
            "en" -> "Write ALL questions, options, explanations, and topics strictly in clear academic English (even if the source contains Arabic notes)."
            "ar" -> "Write ALL questions, options, explanations, and topics in clear academic Arabic (keeping essential technical terms in English when helpful)."
            else -> "Match the primary language of the source text."
        }
        return """
Generate $count high-value multiple-choice questions for a lecture exam.
Language rule: $languageInstruction
Avoid these recently covered topics: ${recentTopics.joinToString().ifBlank { "(none)" }}.
Return strict JSON only as {"questions":[{"question":"...","options":["A","B","C","D"],"correctIndex":0,"explanation":"...","topic":"...","difficulty":"EASY|MEDIUM|HARD"}]}.
Include recall, understanding, and application/tricky questions. Four distinct options exactly.

Source: ${chunk.sourceFile}
Page: ${chunk.pageNumber}
Topic: ${chunk.topic}

Text:
${chunk.text.take(15000)}
""".trimIndent()
    }
}
