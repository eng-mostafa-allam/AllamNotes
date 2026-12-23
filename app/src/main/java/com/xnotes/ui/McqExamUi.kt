package com.xnotes.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.xnotes.R
import com.xnotes.core.text.MarkdownMathNormalizer
import com.xnotes.platform.DocumentMarkdownExtractor
import com.xnotes.platform.McqAttempt
import com.xnotes.platform.McqJob
import com.xnotes.platform.McqMode
import com.xnotes.platform.McqQuestion
import com.xnotes.platform.McqStore
import com.xnotes.settings.AiApiConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun McqSetupDialog(
    sources: List<DocumentMarkdownExtractor.SourceSpec>,
    aiConfigs: List<AiApiConfig>,
    currentPage1Based: Int? = null,
    totalPages: Int? = null,
    onDismiss: () -> Unit,
    onResume: (McqJob) -> Unit,
    onStart: (McqMode, DocumentMarkdownExtractor.ExtractionMode, String, DocumentMarkdownExtractor.PageRange?) -> Unit,
) {
    val context = LocalContext.current
    val store = remember(context) { McqStore.get(context) }
    val sourceUris = remember(sources) { sources.map { it.uri }.toSet() }
    var jobs by remember(sourceUris) { mutableStateOf<List<McqJob>>(emptyList()) }
    LaunchedEffect(sourceUris) {
        jobs = withContext(Dispatchers.IO) {
            store.listJobs().filter { job ->
                val eff = McqStore.effectiveStatus(job)
                eff == com.xnotes.platform.McqJobStatus.PAUSED || eff == com.xnotes.platform.McqJobStatus.FAILED
            }.filter { job ->
                AiMcqSourcesMatch.matches(job.sourcesJson, sourceUris)
            }
        }
    }

    var mode by remember { mutableStateOf(McqMode.FULL_OUTLINE) }
    var extraction by remember { mutableStateOf(DocumentMarkdownExtractor.ExtractionMode.SMART_HYBRID) }
    var language by remember { mutableStateOf("en") }
    var resolvedTotalPages by remember(sources, totalPages) { mutableIntStateOf(totalPages ?: 0) }
    var useCustomRange by remember(sources) { mutableStateOf(false) }
    var fromPageText by remember(sources) { mutableStateOf("1") }
    var toPageText by remember(sources, totalPages) { mutableStateOf((totalPages?.takeIf { it > 0 } ?: 1).toString()) }
    var cacheProbe by remember { mutableStateOf<DocumentMarkdownExtractor.CacheProbeSummary?>(null) }
    val hasVision = aiConfigs.any { it.isUsable && it.supportsVision }

    LaunchedEffect(sources, totalPages) {
        if (sources.size == 1 && resolvedTotalPages <= 0) {
            val count = withContext(Dispatchers.IO) {
                DocumentMarkdownExtractor.probeDocumentPageCount(context, sources.first())
            }
            if (count > 0) {
                resolvedTotalPages = count
                toPageText = count.toString()
            }
        }
    }
    val (pageRange, rangeValid) = remember(sources.size, useCustomRange, fromPageText, toPageText, resolvedTotalPages) {
        if (sources.size == 1) parseValidatedPageRange(useCustomRange, fromPageText, toPageText, resolvedTotalPages) else null to true
    }
    LaunchedEffect(sources, extraction, hasVision, pageRange) {
        cacheProbe = withContext(Dispatchers.IO) {
            DocumentMarkdownExtractor.probeCachedPages(
                context = context,
                sources = sources,
                mode = extraction,
                hasVisionApi = hasVision,
                pageRange = pageRange,
            )
        }
    }

    SheetDialog(
        title = stringResource(R.string.mcq_setup_title),
        onDismiss = onDismiss,
        width = 440.dp,
        foot = {
            DialogButtons {
                DialogButton(stringResource(R.string.cancel), onClick = onDismiss)
                DialogButton(stringResource(R.string.mcq_start), kind = ButtonKind.CONFIRM, enabled = rangeValid, onClick = {
                    onStart(mode, extraction, language, pageRange)
                })
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 540.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            jobs.firstOrNull()?.let { job ->
                TextButton(onClick = { onResume(job) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.mcq_resume_card, job.completedChunks, job.totalChunks))
                }
            }
            Text(stringResource(R.string.mcq_mode), fontWeight = FontWeight.Bold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = mode == McqMode.FULL_OUTLINE, onClick = { mode = McqMode.FULL_OUTLINE })
                Text(stringResource(R.string.mcq_full_outline))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = mode == McqMode.QUICK_QUIZ, onClick = { mode = McqMode.QUICK_QUIZ })
                Text(stringResource(R.string.mcq_quick_quiz))
            }
            Text(stringResource(R.string.mcq_extraction_mode), fontWeight = FontWeight.Bold)
            listOf(
                DocumentMarkdownExtractor.ExtractionMode.FAST_LOCAL to R.string.md_mode_fast_title,
                DocumentMarkdownExtractor.ExtractionMode.SMART_HYBRID to R.string.md_mode_hybrid_title,
                DocumentMarkdownExtractor.ExtractionMode.FULL_WITH_HANDWRITING to R.string.md_mode_full_title,
            ).forEach { (item, label) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = extraction == item, onClick = { extraction = item })
                    Text(stringResource(label))
                }
            }
            Text(stringResource(R.string.mcq_cached_pages, cacheProbe?.cachedPages ?: 0, cacheProbe?.knownTotalPages ?: 0))
            if (sources.size == 1 && resolvedTotalPages > 1) {
                PageRangeSelector(
                    totalPages = resolvedTotalPages,
                    currentPage1Based = currentPage1Based,
                    useCustomRange = useCustomRange,
                    fromText = fromPageText,
                    toText = toPageText,
                    isRangeValid = rangeValid,
                    onUseCustomChange = { useCustomRange = it },
                    onFromChange = { fromPageText = it },
                    onToChange = { toPageText = it },
                    onPickCurrentPage = {
                        currentPage1Based?.let {
                            useCustomRange = true
                            fromPageText = it.toString()
                            toPageText = it.toString()
                        }
                    },
                )
            }
            Text(stringResource(R.string.mcq_language), fontWeight = FontWeight.Bold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("en" to R.string.mcq_english, "ar" to R.string.mcq_arabic, "auto" to R.string.mcq_auto).forEach { (id, label) ->
                    FilterChip(selected = language == id, onClick = { language = id }, label = { Text(stringResource(label)) })
                }
            }
        }
    }
}

private object AiMcqSourcesMatch {
    fun matches(json: String, selected: Set<String>): Boolean =
        com.xnotes.platform.AiMcqGenerator.deserializeSources(json).map { it.uri }.toSet() == selected
}

private data class McqHubData(
    val jobs: List<McqJob> = emptyList(),
    val questionCounts: Map<String, Int> = emptyMap(),
    val mistakes: List<com.xnotes.platform.McqMistakeRow> = emptyList(),
    val bookmarked: List<com.xnotes.platform.McqMistakeRow> = emptyList(),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun McqHubDialog(
    onDismiss: () -> Unit,
    onResume: (McqJob) -> Unit,
    onStart: (title: String, questions: List<McqQuestion>, mistakesOnly: Boolean) -> Unit,
    onSharePdf: (title: String, subject: String?, questions: List<McqQuestion>) -> Unit = { _, _, _ -> },
    onSavePdf: (title: String, subject: String?, questions: List<McqQuestion>) -> Unit = { _, _, _ -> },
) {
    val context = LocalContext.current
    val store = remember(context) { McqStore.get(context) }
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var data by remember { mutableStateOf(McqHubData()) }
    var selectedSubject by remember { mutableStateOf<String?>(null) }
    var deleteConfirm by remember { mutableStateOf<McqJob?>(null) }
    LaunchedEffect(refreshKey) {
        data = withContext(Dispatchers.IO) {
            McqHubData(
                jobs = store.listJobs(),
                questionCounts = store.getQuestionCountByJob(),
                mistakes = store.getMistakes(),
                bookmarked = store.getBookmarked(),
            )
        }
    }
    val subjects = remember(data) { (data.mistakes.map { it.question.subjectKey } + data.bookmarked.map { it.question.subjectKey }).distinct().sorted() }
    val mistakes = remember(data, selectedSubject) {
        data.mistakes.filter { selectedSubject == null || it.question.subjectKey == selectedSubject }
    }
    val bookmarks = remember(data, selectedSubject) {
        data.bookmarked.filter { selectedSubject == null || it.question.subjectKey == selectedSubject }
    }

    SheetDialog(
        title = stringResource(R.string.mcq_hub_title),
        onDismiss = onDismiss,
        width = 480.dp,
        foot = { DialogButtons { DialogButton(stringResource(R.string.close), onClick = onDismiss) } },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = tab == 0, onClick = { tab = 0 }, label = { Text(stringResource(R.string.mcq_saved_exams)) })
            FilterChip(selected = tab == 1, onClick = { tab = 1 }, label = { Text(stringResource(R.string.mcq_mistakes_bank)) })
        }
        Column(
            Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (tab == 0) {
                if (data.jobs.isEmpty()) Text(stringResource(R.string.mcq_empty_exams))
                data.jobs.forEach { job ->
                    val effectiveStatus = McqStore.effectiveStatus(job)
                    val qCount = data.questionCounts[job.jobId] ?: 0
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.LightGray.copy(alpha = 0.18f))
                            .padding(10.dp),
                    ) {
                        Text(job.title, fontWeight = FontWeight.Bold)
                        Text(stringResource(R.string.mcq_job_summary, job.subjectKey, qCount, effectiveStatus.name))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(
                                enabled = qCount > 0,
                                onClick = {
                                    scope.launch {
                                        val questions = withContext(Dispatchers.IO) { store.getQuestions(job.jobId) }
                                        onStart(job.title, questions, false)
                                    }
                                },
                            ) { Text(stringResource(R.string.mcq_start)) }
                            if (effectiveStatus == com.xnotes.platform.McqJobStatus.PAUSED || effectiveStatus == com.xnotes.platform.McqJobStatus.FAILED) {
                                TextButton(onClick = { onResume(job) }) { Text(stringResource(R.string.mcq_resume)) }
                            }
                            TextButton(
                                enabled = qCount > 0,
                                onClick = {
                                    scope.launch {
                                        val questions = withContext(Dispatchers.IO) { store.getQuestions(job.jobId) }
                                        if (questions.isNotEmpty()) onSharePdf(job.title, job.subjectKey, questions)
                                    }
                                },
                            ) { Text(stringResource(R.string.mcq_share_pdf)) }
                            TextButton(
                                enabled = qCount > 0,
                                onClick = {
                                    scope.launch {
                                        val questions = withContext(Dispatchers.IO) { store.getQuestions(job.jobId) }
                                        if (questions.isNotEmpty()) onSavePdf(job.title, job.subjectKey, questions)
                                    }
                                },
                            ) { Text(stringResource(R.string.mcq_save_pdf)) }
                            TextButton(onClick = { deleteConfirm = job }) { Text(stringResource(R.string.mcq_delete)) }
                        }
                    }
                }
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = selectedSubject == null, onClick = { selectedSubject = null }, label = { Text(stringResource(R.string.mcq_all_subjects)) })
                    subjects.forEach { subject ->
                        FilterChip(selected = selectedSubject == subject, onClick = { selectedSubject = subject }, label = { Text(subject) })
                    }
                }
                Text(stringResource(R.string.mcq_active_mistakes, mistakes.size), fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.mcq_bookmarked_count, bookmarks.size))
                if (mistakes.isEmpty() && bookmarks.isEmpty()) Text(stringResource(R.string.mcq_empty_mistakes))
                val mistakesBankTitle = stringResource(R.string.mcq_mistakes_bank)
                val bookmarkedTitle = stringResource(R.string.mcq_bookmarked_title)
                val mistakesPdfTitle = if (selectedSubject != null) "$mistakesBankTitle - $selectedSubject" else mistakesBankTitle
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = mistakes.isNotEmpty(), onClick = {
                        onStart(mistakesBankTitle, mistakes.map { it.question }, true)
                    }) { Text(stringResource(R.string.mcq_test_my_mistakes)) }
                    TextButton(enabled = bookmarks.isNotEmpty(), onClick = {
                        onStart(bookmarkedTitle, bookmarks.map { it.question }, false)
                    }) { Text(bookmarkedTitle) }
                }
                if (mistakes.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = {
                            onSharePdf(mistakesPdfTitle, selectedSubject, mistakes.map { it.question })
                        }) { Text(stringResource(R.string.mcq_share_pdf)) }
                        TextButton(onClick = {
                            onSavePdf(mistakesPdfTitle, selectedSubject, mistakes.map { it.question })
                        }) { Text(stringResource(R.string.mcq_save_pdf)) }
                    }
                }
            }
        }
    }
    deleteConfirm?.let { job ->
        SheetDialog(
            title = stringResource(R.string.mcq_delete_confirm_title),
            text = stringResource(R.string.mcq_delete_confirm_body, job.title),
            onDismiss = { deleteConfirm = null },
            foot = {
                DialogButtons {
                    DialogButton(stringResource(R.string.cancel), onClick = { deleteConfirm = null })
                    DialogButton(stringResource(R.string.mcq_delete), kind = ButtonKind.DESTROY, onClick = {
                        deleteConfirm = null
                        scope.launch(Dispatchers.IO) {
                            store.deleteJob(job.jobId)
                            withContext(Dispatchers.Main) { refreshKey++ }
                        }
                    })
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun McqExamRunnerDialog(
    title: String,
    questions: List<McqQuestion>,
    mistakesOnly: Boolean = false,
    onDismiss: () -> Unit,
    onReviewErrors: (List<McqQuestion>) -> Unit,
    onSharePdf: (title: String, subject: String?, questions: List<McqQuestion>) -> Unit = { _, _, _ -> },
    onSavePdf: (title: String, subject: String?, questions: List<McqQuestion>) -> Unit = { _, _, _ -> },
) {
    if (questions.isEmpty()) return
    val context = LocalContext.current
    val store = remember(context) { McqStore.get(context) }
    val scope = rememberCoroutineScope()
    var practice by remember(questions, mistakesOnly) { mutableStateOf(true) }
    var index by remember(questions, mistakesOnly) { mutableIntStateOf(0) }
    val answers = remember(questions, mistakesOnly) { mutableStateMapOf<Int, Int>() }
    var attempts by remember(questions, mistakesOnly) { mutableStateOf<Map<String, McqAttempt>>(emptyMap()) }
    var submitted by remember(questions, mistakesOnly) { mutableStateOf(false) }
    var submitting by remember(questions, mistakesOnly) { mutableStateOf(false) }
    var timerPerQuestion by remember(questions, mistakesOnly) { mutableStateOf("60") }
    var secondsLeft by remember(questions, mistakesOnly) { mutableIntStateOf(questions.size * 60) }
    var bookmarkLoading by remember(questions, mistakesOnly) { mutableStateOf(true) }
    LaunchedEffect(questions, mistakesOnly) {
        attempts = withContext(Dispatchers.IO) { store.getAttempts(questions.map { it.id }) }
        bookmarkLoading = false
    }

    suspend fun submitAnswers() {
        if (submitted || submitting) return
        submitting = true
        val savedAnswers = answers.toMap()
        withContext(Dispatchers.IO) {
            savedAnswers.forEach { (questionIndex, answer) ->
                store.recordAnswer(questions[questionIndex].id, answer, mistakesOnly)
            }
            store.getAttempts(questions.map { it.id })
        }.also { latest ->
            attempts = latest
            submitted = true
            submitting = false
        }
    }

    LaunchedEffect(practice, submitted, secondsLeft, questions) {
        if (!practice && !submitted) {
            if (secondsLeft <= 0) submitAnswers()
            else {
                delay(1_000)
                secondsLeft--
            }
        }
    }

    val safeIndex = index.coerceIn(0, questions.lastIndex)
    val question = questions[safeIndex]
    val selection = answers[safeIndex]
    val isBookmarked = attempts[question.id]?.isBookmarked == true
    val correctCount = answers.count { (questionIndex, selected) -> questions[questionIndex].correctIndex == selected }
    val wrongIndices = answers.keys.filter { questions[it].correctIndex != answers[it] }

    fun chooseAnswer(optionIndex: Int) {
        if (practice) {
            if (selection == null) {
                answers[safeIndex] = optionIndex
                scope.launch(Dispatchers.IO) {
                    store.recordAnswer(question.id, optionIndex, mistakesOnly)
                    val latest = store.getAttempts(questions.map { it.id })
                    withContext(Dispatchers.Main) { attempts = latest }
                }
            }
        } else if (!submitted) {
            answers[safeIndex] = optionIndex
        }
    }

    SheetDialog(
        title = if (submitted) stringResource(R.string.mcq_result_title) else title,
        onDismiss = onDismiss,
        width = 500.dp,
        foot = {
            DialogButtons {
                if (!submitted && !practice) {
                    DialogButton(stringResource(R.string.mcq_submit), kind = ButtonKind.CONFIRM, enabled = !submitting, onClick = {
                        scope.launch { submitAnswers() }
                    })
                }
                DialogButton(stringResource(R.string.close), onClick = onDismiss)
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (submitted) {
                val percent = if (questions.isEmpty()) 0 else (correctCount * 100 / questions.size)
                Text(stringResource(R.string.mcq_score, percent, correctCount, answers.size), fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.mcq_topic_analysis))
                questions.indices.groupBy { questions[it].topic }.forEach { (topic, indices) ->
                    val answered = indices.filter { answers.containsKey(it) }
                    val correct = answered.count { questions[it].correctIndex == answers[it] }
                    Text(stringResource(R.string.mcq_analysis_row, topic, correct, answered.size))
                }
                Text(stringResource(R.string.mcq_difficulty_analysis))
                questions.indices.groupBy { questions[it].difficulty }.forEach { (difficulty, indices) ->
                    val answered = indices.filter { answers.containsKey(it) }
                    val correct = answered.count { questions[it].correctIndex == answers[it] }
                    Text(stringResource(R.string.mcq_analysis_row, difficulty.name, correct, answered.size))
                }
                val examSubject = questions.firstOrNull()?.subjectKey
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(enabled = wrongIndices.isNotEmpty(), onClick = { onReviewErrors(wrongIndices.map { questions[it] }) }) {
                        Text(stringResource(R.string.mcq_review_exam_errors))
                    }
                    TextButton(onClick = { onSharePdf(title, examSubject, questions) }) {
                        Text(stringResource(R.string.mcq_share_pdf))
                    }
                    TextButton(onClick = { onSavePdf(title, examSubject, questions) }) {
                        Text(stringResource(R.string.mcq_save_pdf))
                    }
                }
            } else {
                val examSubject = questions.firstOrNull()?.subjectKey
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(selected = practice, onClick = {
                        practice = true
                        submitted = false
                    }, label = { Text(stringResource(R.string.mcq_practice_mode)) })
                    FilterChip(selected = !practice, onClick = {
                        practice = false
                        val perQuestion = timerPerQuestion.toIntOrNull()?.coerceIn(1, 3600) ?: 60
                        secondsLeft = perQuestion * questions.size
                    }, label = { Text(stringResource(R.string.mcq_exam_mode)) })
                    if (!practice) {
                        OutlinedTextField(
                            value = timerPerQuestion,
                            onValueChange = { timerPerQuestion = it.filter(Char::isDigit).take(4) },
                            label = { Text(stringResource(R.string.mcq_seconds_per_question)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (!practice) {
                    val mins = secondsLeft / 60
                    val secs = secondsLeft % 60
                    Text(stringResource(R.string.mcq_timer, mins, secs))
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.mcq_question_progress, safeIndex + 1, questions.size), fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        TextButton(onClick = { onSharePdf(title, examSubject, questions) }) {
                            Text(stringResource(R.string.mcq_share_pdf))
                        }
                        TextButton(onClick = { onSavePdf(title, examSubject, questions) }) {
                            Text(stringResource(R.string.mcq_save_pdf))
                        }
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    questions.indices.forEach { questionIndex ->
                        val bookmarked = attempts[questions[questionIndex].id]?.isBookmarked == true
                        val answered = answers[questionIndex]
                        val status = when {
                            practice && answered != null && questions[questionIndex].correctIndex != answered -> "×"
                            practice && answered != null -> "✓"
                            !practice && answered != null -> "•"
                            bookmarked -> "★"
                            else -> (questionIndex + 1).toString()
                        }
                        val chipBg = when {
                            questionIndex == safeIndex -> Color.Gray.copy(alpha = 0.35f)
                            practice && answered != null && questions[questionIndex].correctIndex == answered ->
                                Color(0xFF2E7D32).copy(alpha = 0.18f)
                            practice && answered != null -> Color(0xFFC62828).copy(alpha = 0.18f)
                            else -> Color.Transparent
                        }
                        Text(
                            status,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(chipBg)
                                .clickable { index = questionIndex }
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    McqText(question.question, modifier = Modifier.weight(1f), style = TextStyle(fontWeight = FontWeight.SemiBold))
                    TextButton(enabled = !bookmarkLoading, onClick = {
                        val newValue = !isBookmarked
                        scope.launch(Dispatchers.IO) {
                            store.setBookmarked(question.id, newValue)
                            val latest = store.getAttempts(questions.map { it.id })
                            withContext(Dispatchers.Main) { attempts = latest }
                        }
                    }) { Text(if (isBookmarked) stringResource(R.string.mcq_unbookmark) else stringResource(R.string.mcq_bookmark)) }
                }
                question.options.forEachIndexed { optionIndex, option ->
                    val optionBg = when {
                        practice && selection != null && optionIndex == question.correctIndex ->
                            Color(0xFF2E7D32).copy(alpha = 0.18f)
                        practice && selection != null && optionIndex == selection && selection != question.correctIndex ->
                            Color(0xFFC62828).copy(alpha = 0.18f)
                        else -> Color.Transparent
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(optionBg)
                            .clickable { chooseAnswer(optionIndex) }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selection == optionIndex, onClick = { chooseAnswer(optionIndex) })
                        McqText(option, Modifier.weight(1f))
                    }
                }
                if (practice && selection != null) {
                    val isRight = selection == question.correctIndex
                    Text(
                        if (isRight) stringResource(R.string.mcq_correct) else stringResource(R.string.mcq_wrong),
                        fontWeight = FontWeight.Bold,
                        color = if (isRight) Color(0xFF2E7D32) else Color(0xFFC62828),
                    )
                    McqText(question.explanation)
                    Text(stringResource(R.string.mcq_source_badge, question.sourceFile, question.pageNumber, question.difficulty.name))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = safeIndex > 0, onClick = { index = (safeIndex - 1).coerceAtLeast(0) }) { Text(stringResource(R.string.mcq_previous)) }
                    TextButton(enabled = safeIndex < questions.lastIndex, onClick = { index = (safeIndex + 1).coerceAtMost(questions.lastIndex) }) { Text(stringResource(R.string.next)) }
                }
            }
        }
    }
}

@Composable
private fun McqText(text: String, modifier: Modifier = Modifier, style: TextStyle = TextStyle.Default) {
    val normalized = remember(text) { MarkdownMathNormalizer.normalizeAiMarkdownMath(text) }
    val direction = remember(normalized) {
        val firstStrong = normalized.firstOrNull { ch ->
            val dir = Character.getDirectionality(ch)
            dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT ||
                dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC ||
                dir == Character.DIRECTIONALITY_LEFT_TO_RIGHT
        }
        val dir = firstStrong?.let { Character.getDirectionality(it) }
        if (dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT || dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) {
            LayoutDirection.Rtl
        } else LayoutDirection.Ltr
    }
    CompositionLocalProvider(LocalLayoutDirection provides direction) {
        Text(normalized, modifier = modifier, style = style.copy(textDirection = TextDirection.Content))
    }
}
