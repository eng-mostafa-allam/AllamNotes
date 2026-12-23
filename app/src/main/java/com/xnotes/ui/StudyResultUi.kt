package com.xnotes.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.xnotes.R
import com.xnotes.platform.AiStudyGenerator.DetailLevel
import com.xnotes.platform.AiStudyGenerator.GapCheckMode
import com.xnotes.platform.AiStudyGenerator.OutputLanguage
import com.xnotes.platform.AiStudyGenerator.StudyOutputKind
import com.xnotes.platform.AiStudyGenerator.StudyRequest
import com.xnotes.platform.AiStudyGenerator.StudyResult
import com.xnotes.platform.AiStudyJobManager
import com.xnotes.platform.DocumentMarkdownExtractor
import com.xnotes.platform.DocumentMarkdownExtractor.ExtractionMode
import com.xnotes.platform.DocumentMarkdownExtractor.ExtractionReport
import com.xnotes.platform.DocumentMarkdownExtractor.PageRange
import com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec
import com.xnotes.platform.DocumentMarkdownUtils
import com.xnotes.platform.MindMapCanvasBuilder.LayoutDirection
import com.xnotes.platform.MindMapCanvasBuilder.VisualStyle
import com.xnotes.platform.MindMapTreeParser
import com.xnotes.platform.MindMapTreeParser.MindMapNode
import com.xnotes.platform.PdfFigureCropper
import com.xnotes.settings.AiApiConfig
import com.xnotes.ui.icons.XnotesIcons
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

private const val MAX_STUDY_CLIPBOARD_BYTES = 150 * 1024

private val TREE_BRANCH_COLORS = listOf(
    Color(0xFF2576D2),
    Color(0xFF0F9488),
    Color(0xFF2E9856),
    Color(0xFFD18018),
    Color(0xFFC64848),
    Color(0xFF7C4DBA),
    Color(0xFF4A6C9C),
    Color(0xFFB24E86),
)

/** Request payload to launch [StudyOptionsDialog]. */
internal data class StudyDialogLaunch(
    val sources: List<SourceSpec>,
    val preExtractedReport: ExtractionReport? = null,
    val currentPage1Based: Int? = null,
    val totalPages: Int? = null,
    val initialVisualStyle: VisualStyle = VisualStyle.AUTO,
)

/** Saved-file receipt shown in [StudyResultDialog] so BOTH-mode tabs stay open after saving (Item 2). */
internal data class SavedStudyReceipt(
    val uri: String,
    val fileName: String,
)

/** Output file format chosen in [StudyResultDialog] (Items 1 & 24 — `.xcanvas` infinite, `.xnote` local, `.pdf` synced). */
internal enum class StudySaveFormat(val id: String, val suffix: String) {
    CANVAS("xcanvas", ".xcanvas"),
    NOTE("xnote", ".xnote"),
    PDF("pdf", ".pdf"),
    ;

    companion object {
        fun fromId(id: String?, allowCanvas: Boolean = false): StudySaveFormat = when {
            allowCanvas && id == CANVAS.id -> CANVAS
            id == NOTE.id -> NOTE
            else -> PDF
        }
    }
}

private const val PROMPT_FORMULAS =
    "Focus strictly on all laws, equations, mathematical formulas (in LaTeX), variables, units, and conditions for applying each formula."
private const val PROMPT_MCQ =
    "Generate 10 exam-style multiple-choice questions (MCQs) with 4 choices (A–D) each, followed by a clear answer key with concise explanations."
private const val PROMPT_COMPARE =
    "Focus on clear definitions, key terminology, and structured Markdown comparison tables contrasting closely related concepts."

/**
 * Configuration dialog before generating an AI Summary and/or Mind Map (Idea 6).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StudyOptionsDialog(
    launch: StudyDialogLaunch,
    initialOutputKind: StudyOutputKind,
    startInBackground: Boolean,
    onStartInBackgroundChange: (Boolean) -> Unit,
    aiConfigs: List<AiApiConfig>,
    onOpenAiSettings: () -> Unit,
    onStart: (StudyRequest) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val usableApis = remember(aiConfigs) { aiConfigs.filter { it.isUsable } }
    val hasVisionApi = remember(usableApis) { usableApis.any { it.supportsVision } }

    val ordered = remember(launch.sources) {
        mutableStateListOf<SourceSpec>().apply {
            addAll(launch.sources.sortedWith { a, b -> DocumentMarkdownUtils.naturalCompare(a.name, b.name) })
        }
    }

    var outputKind by remember(initialOutputKind) { mutableStateOf(initialOutputKind) }
    var visualStyle by remember(launch) { mutableStateOf(launch.initialVisualStyle) }
    var detailLevel by remember { mutableStateOf(DetailLevel.BALANCED) }
    var language by remember { mutableStateOf(OutputLanguage.SAME_AS_SOURCE) }
    var outlineOnlyOffline by remember(usableApis) { mutableStateOf(usableApis.isEmpty()) }
    var customInstructions by remember { mutableStateOf("") }
    var extractionMode by remember(hasVisionApi) {
        mutableStateOf(if (hasVisionApi) ExtractionMode.SMART_HYBRID else ExtractionMode.FAST_LOCAL)
    }

    // Page range state for single multi-page files (Item 4)
    var resolvedTotalPages by remember(launch) { mutableIntStateOf(launch.totalPages ?: 0) }
    var useCustomRange by remember(launch) { mutableStateOf(false) }
    var fromPageText by remember(launch) { mutableStateOf("1") }
    var toPageText by remember(launch) {
        mutableStateOf((launch.totalPages?.takeIf { it > 0 } ?: 1).toString())
    }

    LaunchedEffect(ordered.toList(), launch.totalPages, launch.preExtractedReport) {
        if (launch.preExtractedReport == null && ordered.size == 1 && (launch.totalPages == null || launch.totalPages <= 0)) {
            val probed = withContext(Dispatchers.IO) {
                runCatching { DocumentMarkdownExtractor.probeDocumentPageCount(context, ordered[0]) }.getOrDefault(0)
            }
            if (probed > 0) {
                resolvedTotalPages = probed
                if (!useCustomRange) toPageText = probed.toString()
            }
        }
    }

    val (validatedRange, isRangeValid) = remember(
        launch.preExtractedReport,
        ordered.size,
        useCustomRange,
        fromPageText,
        toPageText,
        resolvedTotalPages,
    ) {
        if (launch.preExtractedReport == null && ordered.size == 1) {
            parseValidatedPageRange(useCustomRange, fromPageText, toPageText, resolvedTotalPages)
        } else {
            null to true
        }
    }

    var cacheProbe by remember { mutableStateOf<DocumentMarkdownExtractor.CacheProbeSummary?>(null) }

    LaunchedEffect(ordered.toList(), extractionMode, hasVisionApi, validatedRange, launch.preExtractedReport) {
        if (launch.preExtractedReport == null) {
            cacheProbe = withContext(Dispatchers.IO) {
                runCatching {
                    DocumentMarkdownExtractor.probeCachedPages(
                        context = context,
                        sources = ordered.toList(),
                        mode = extractionMode,
                        hasVisionApi = hasVisionApi,
                        pageRange = validatedRange,
                    )
                }.getOrNull()
            }
        }
    }

    val title = if (ordered.size <= 1) {
        stringResource(R.string.study_options_title)
    } else {
        stringResource(R.string.study_options_multi_title, ordered.size)
    }
    val canStart = (outlineOnlyOffline || usableApis.isNotEmpty()) && isRangeValid

    SheetDialog(
        title = title,
        onDismiss = onDismiss,
        width = 460.dp,
        gap = 10.dp,
        foot = {
            DialogButtons {
                DialogButton(stringResource(R.string.cancel), onClick = onDismiss)
                DialogButton(
                    label = stringResource(R.string.study_start_btn),
                    kind = ButtonKind.CONFIRM,
                    enabled = canStart,
                    onClick = {
                        onStart(
                            StudyRequest(
                                sources = ordered.toList(),
                                preExtractedReport = launch.preExtractedReport,
                                extractionMode = extractionMode,
                                outputKind = outputKind,
                                detailLevel = detailLevel,
                                language = language,
                                outlineOnlyOffline = outlineOnlyOffline,
                                pageRange = validatedRange,
                                customInstructions = if (outlineOnlyOffline) "" else customInstructions.trim(),
                                visualStyle = visualStyle,
                            ),
                        )
                    },
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 450.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Reusing freshly extracted report banner OR source file list
            if (launch.preExtractedReport != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.accent.toComposeColor().copy(alpha = 0.10f))
                        .border(1.dp, palette.accent.toComposeColor().copy(alpha = 0.35f), MaterialTheme.shapes.small)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(XnotesIcons.check, null, tint = palette.accent.toComposeColor(), modifier = Modifier.size(16.dp))
                    Text(
                        text = stringResource(R.string.study_reusing_md, launch.preExtractedReport.totalPages),
                        color = palette.text.toComposeColor(),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            } else if (ordered.size == 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.surface.toComposeColor())
                        .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(XnotesIcons.file, null, tint = palette.accent.toComposeColor(), modifier = Modifier.size(15.dp))
                    Text(
                        text = ordered[0].name,
                        color = palette.text.toComposeColor(),
                        fontSize = 12.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (resolvedTotalPages > 1) {
                    PageRangeSelector(
                        totalPages = resolvedTotalPages,
                        currentPage1Based = launch.currentPage1Based,
                        useCustomRange = useCustomRange,
                        fromText = fromPageText,
                        toText = toPageText,
                        isRangeValid = isRangeValid,
                        onUseCustomChange = { custom ->
                            useCustomRange = custom
                            if (custom && toPageText.isBlank()) toPageText = resolvedTotalPages.toString()
                        },
                        onFromChange = { fromPageText = it },
                        onToChange = { toPageText = it },
                        onPickCurrentPage = {
                            val cur = launch.currentPage1Based ?: return@PageRangeSelector
                            useCustomRange = true
                            fromPageText = cur.toString()
                            toPageText = cur.toString()
                        },
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.surface.toComposeColor())
                        .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small),
                ) {
                    ordered.forEachIndexed { idx, spec ->
                        if (idx > 0) HorizontalDivider(color = palette.border.toComposeColor())
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 10.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("${idx + 1}.", color = palette.accent.toComposeColor(), fontSize = 12.sp, modifier = Modifier.width(22.dp))
                            Text(
                                text = spec.name,
                                color = palette.text.toComposeColor(),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = {
                                    if (idx > 0) {
                                        val tmp = ordered[idx]; ordered[idx] = ordered[idx - 1]; ordered[idx - 1] = tmp
                                    }
                                },
                                enabled = idx > 0,
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(XnotesIcons.arrowUp, null, tint = (if (idx > 0) palette.text else palette.border).toComposeColor(), modifier = Modifier.size(14.dp))
                            }
                            IconButton(
                                onClick = {
                                    if (idx < ordered.lastIndex) {
                                        val tmp = ordered[idx]; ordered[idx] = ordered[idx + 1]; ordered[idx + 1] = tmp
                                    }
                                },
                                enabled = idx < ordered.lastIndex,
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(XnotesIcons.arrowDown, null, tint = (if (idx < ordered.lastIndex) palette.text else palette.border).toComposeColor(), modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }
            }

            // Output Kind chips (remembered via Preferences — Item 8)
            SectionLabel(stringResource(R.string.study_output_label))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                StudyChoiceChip(stringResource(R.string.study_output_summary), outputKind == StudyOutputKind.SUMMARY) { outputKind = StudyOutputKind.SUMMARY }
                StudyChoiceChip(stringResource(R.string.study_output_mindmap), outputKind == StudyOutputKind.MIND_MAP) { outputKind = StudyOutputKind.MIND_MAP }
                StudyChoiceChip(stringResource(R.string.study_output_both), outputKind == StudyOutputKind.BOTH) { outputKind = StudyOutputKind.BOTH }
            }
            if (outputKind != StudyOutputKind.SUMMARY) {
                SectionLabel(stringResource(R.string.study_visual_style))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StudyChoiceChip(stringResource(R.string.study_visual_auto), visualStyle == VisualStyle.AUTO) { visualStyle = VisualStyle.AUTO }
                    StudyChoiceChip(stringResource(R.string.study_visual_mind_map), visualStyle == VisualStyle.MIND_MAP) { visualStyle = VisualStyle.MIND_MAP }
                    StudyChoiceChip(stringResource(R.string.study_visual_flowchart), visualStyle == VisualStyle.FLOWCHART) { visualStyle = VisualStyle.FLOWCHART }
                    StudyChoiceChip(stringResource(R.string.study_visual_timeline), visualStyle == VisualStyle.TIMELINE) { visualStyle = VisualStyle.TIMELINE }
                    StudyChoiceChip(stringResource(R.string.study_visual_comparison), visualStyle == VisualStyle.COMPARISON_BOARD) { visualStyle = VisualStyle.COMPARISON_BOARD }
                }
            }

            // Quick Outline-Only Offline Switch
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.small)
                    .background(palette.surface.toComposeColor())
                    .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                    .clickable { outlineOnlyOffline = !outlineOnlyOffline }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.study_outline_offline_title),
                        color = palette.text.toComposeColor(),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.study_outline_offline_desc),
                        color = palette.textDim.toComposeColor(),
                        fontSize = 11.5.sp,
                    )
                }
                Switch(checked = outlineOnlyOffline, onCheckedChange = { outlineOnlyOffline = it })
            }

            if (!outlineOnlyOffline) {
                // Detail Level
                SectionLabel(stringResource(R.string.study_detail_label))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StudyChoiceChip(stringResource(R.string.study_detail_brief), detailLevel == DetailLevel.BRIEF) { detailLevel = DetailLevel.BRIEF }
                    StudyChoiceChip(stringResource(R.string.study_detail_balanced), detailLevel == DetailLevel.BALANCED) { detailLevel = DetailLevel.BALANCED }
                    StudyChoiceChip(stringResource(R.string.study_detail_exam), detailLevel == DetailLevel.EXAM_COMPREHENSIVE) { detailLevel = DetailLevel.EXAM_COMPREHENSIVE }
                }

                // Output Language
                SectionLabel(stringResource(R.string.study_lang_label))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StudyChoiceChip(stringResource(R.string.study_lang_same), language == OutputLanguage.SAME_AS_SOURCE) { language = OutputLanguage.SAME_AS_SOURCE }
                    StudyChoiceChip(stringResource(R.string.study_lang_ar_terms), language == OutputLanguage.ARABIC_WITH_TERMS) { language = OutputLanguage.ARABIC_WITH_TERMS }
                    StudyChoiceChip(stringResource(R.string.study_lang_en), language == OutputLanguage.ENGLISH) { language = OutputLanguage.ENGLISH }
                }

                // Custom Focus / Instructions + Quick Chips (Item 7)
                SectionLabel(stringResource(R.string.study_custom_prompt_label))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StudyChoiceChip(
                        label = stringResource(R.string.study_chip_formulas),
                        selected = customInstructions.trim() == PROMPT_FORMULAS,
                        onClick = {
                            customInstructions = if (customInstructions.trim() == PROMPT_FORMULAS) "" else PROMPT_FORMULAS
                        },
                    )
                    StudyChoiceChip(
                        label = stringResource(R.string.study_chip_mcq),
                        selected = customInstructions.trim() == PROMPT_MCQ,
                        onClick = {
                            customInstructions = if (customInstructions.trim() == PROMPT_MCQ) "" else PROMPT_MCQ
                        },
                    )
                    StudyChoiceChip(
                        label = stringResource(R.string.study_chip_compare),
                        selected = customInstructions.trim() == PROMPT_COMPARE,
                        onClick = {
                            customInstructions = if (customInstructions.trim() == PROMPT_COMPARE) "" else PROMPT_COMPARE
                        },
                    )
                }
                OutlinedTextField(
                    value = customInstructions,
                    onValueChange = { customInstructions = it.take(500) },
                    maxLines = 3,
                    placeholder = {
                        Text(
                            text = stringResource(R.string.study_custom_prompt_hint),
                            fontSize = 11.5.sp,
                            color = palette.textDim.toComposeColor(),
                        )
                    },
                    trailingIcon = if (customInstructions.isNotEmpty()) {
                        {
                            IconButton(onClick = { customInstructions = "" }, modifier = Modifier.size(28.dp)) {
                                Icon(XnotesIcons.close, null, tint = palette.textDim.toComposeColor(), modifier = Modifier.size(14.dp))
                            }
                        }
                    } else null,
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 12.sp,
                        color = palette.text.toComposeColor(),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                // Extraction Mode (only if not reusing a freshly extracted report)
                if (launch.preExtractedReport == null) {
                    SectionLabel(stringResource(R.string.md_mode_title))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        StudyChoiceChip(stringResource(R.string.md_mode_fast_title), extractionMode == ExtractionMode.FAST_LOCAL) { extractionMode = ExtractionMode.FAST_LOCAL }
                        StudyChoiceChip(stringResource(R.string.md_mode_hybrid_title), extractionMode == ExtractionMode.SMART_HYBRID) { extractionMode = ExtractionMode.SMART_HYBRID }
                        StudyChoiceChip(stringResource(R.string.md_mode_full_title), extractionMode == ExtractionMode.FULL_WITH_HANDWRITING) { extractionMode = ExtractionMode.FULL_WITH_HANDWRITING }
                    }
                    val probe = cacheProbe
                    if (probe != null && probe.cachedPages > 0) {
                        Text(
                            text = if (probe.knownTotalPages > 0) {
                                stringResource(R.string.md_cache_probe_hit, probe.cachedPages, probe.knownTotalPages)
                            } else {
                                stringResource(R.string.md_cache_probe_partial, probe.cachedPages)
                            },
                            color = palette.accent.toComposeColor(),
                            fontSize = 11.5.sp,
                        )
                    }
                }

                if (usableApis.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(palette.surface.toComposeColor())
                            .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.study_no_api_warn),
                            color = palette.textDim.toComposeColor(),
                            fontSize = 12.sp,
                        )
                        TextButton(onClick = { onDismiss(); onOpenAiSettings() }) {
                            Text(stringResource(R.string.ai_open_settings), color = palette.accent.toComposeColor(), fontSize = 12.5.sp)
                        }
                    }
                }
            }

            // Item 26: Always start AI jobs minimized in the draggable background pill
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.small)
                    .background(palette.surface.toComposeColor())
                    .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                    .clickable { onStartInBackgroundChange(!startInBackground) }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.ai_start_in_bg_title),
                        color = palette.text.toComposeColor(),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.ai_start_in_bg_desc),
                        color = palette.textDim.toComposeColor(),
                        fontSize = 11.sp,
                        lineHeight = 14.5.sp,
                    )
                }
                Switch(checked = startInBackground, onCheckedChange = onStartInBackgroundChange)
            }
        }
    }
}

/**
 * Interactive Result Dialog for generated AI Summaries & Mind Maps (Idea 6 + Wave 1 UX Hardening).
 *
 * - Item 2 & 3: Prevents accidental outside-tap dismiss (`dismissOnClickOutside = false`), allows
 *   minimizing to a floating Pill (`onMinimize`), and stays open after saving one tab in `BOTH` mode
 *   with a `✓ Saved` badge + `Open` button so the second tab's result is never lost.
 * - Item 5: Formatted Markdown preview (headings, bold, bullets, callouts, display math, tables)
 *   + live Quick Edit mode for Summary before saving/inserting.
 * - Item 6: Editable file name input + resolved source parent folder indicator before saving.
 * - Item 9 & 19: Displays clear notices for Offline Outline fallback and 2M-char input truncation.
 */
/** Sanitizes a user-typed study filename stem for SAF creation (Items 6 & 24). */
internal fun sanitizeStudySaveStem(typed: String, fallback: String): String {
    val stripped = typed.trim().replace(Regex("(?i)\\.(pdf|xnote|xcanvas)$"), "").trim()
    val cleaned = stripped.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.')
    if (cleaned.isNotBlank()) return cleaned
    return fallback.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.').ifBlank { "Study Notes" }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StudyResultDialog(
    jobId: Long = -1L,
    result: StudyResult,
    canInsertIntoOpenNote: Boolean,
    savingFile: Boolean,
    initialSaveFormat: StudySaveFormat = StudySaveFormat.PDF,
    onSaveFormatChange: (StudySaveFormat) -> Unit = {},
    initialMindMapSaveFormat: StudySaveFormat = StudySaveFormat.CANVAS,
    onMindMapSaveFormatChange: (StudySaveFormat) -> Unit = {},
    saveFolderName: String? = null,
    savedSummary: SavedStudyReceipt? = null,
    savedMindMap: SavedStudyReceipt? = null,
    insertedSummary: Boolean = false,
    insertedMindMap: Boolean = false,
    onOpenSavedFile: (uri: String, isSummaryTab: Boolean) -> Unit,
    onSaveSummary: (fileName: String, markdown: String, format: StudySaveFormat) -> Unit,
    onInsertSummary: (title: String, markdown: String) -> Unit,
    onShareSummaryMarkdown: (title: String, markdown: String) -> Unit,
    onSaveMindMap: (fileName: String, root: MindMapNode, direction: LayoutDirection, visualStyle: VisualStyle, format: StudySaveFormat) -> Unit,
    onInsertMindMap: (title: String, root: MindMapNode, direction: LayoutDirection, visualStyle: VisualStyle) -> Unit,
    onMinimize: () -> Unit,
    onNotify: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val palette = LocalPalette.current

    val hasSummary = !result.summaryMarkdown.isNullOrBlank()
    val hasMindMap = result.mindMapRoot != null
    val savedDraft = remember(jobId, result) {
        if (jobId > 0L) AiStudyJobManager.getStudyDraft(jobId) else null
    }
    var activeTab by remember(jobId, result) {
        val initialTab = savedDraft?.activeTab?.takeIf { (it == 0 && hasSummary) || (it == 1 && hasMindMap) }
            ?: if (hasSummary) 0 else 1
        mutableStateOf(initialTab)
    }

    // Editable Summary state (Item 5 — preserved across Minimize & Rotation via AiStudyJobManager draft!)
    var currentSummaryMd by remember(jobId, result) {
        mutableStateOf(savedDraft?.summaryMarkdown ?: result.summaryMarkdown.orEmpty())
    }
    var editingSummaryText by remember(jobId, result) { mutableStateOf(false) }

    // Editable file names per tab (Item 6 — preserved across Minimize & Rotation)
    val defaultSummaryName = remember(result) {
        "${result.title} - ${context.getString(R.string.study_summary_suffix)}"
    }
    val defaultMindMapName = remember(result) {
        "${result.title} - ${context.getString(R.string.study_mindmap_suffix)}"
    }
    var summaryFileName by remember(jobId, result) {
        mutableStateOf(savedDraft?.summaryFileName ?: defaultSummaryName)
    }
    var mindMapFileName by remember(jobId, result) {
        mutableStateOf(savedDraft?.mindMapFileName ?: defaultMindMapName)
    }
    var saveFormat by remember(initialSaveFormat) {
        mutableStateOf(if (initialSaveFormat == StudySaveFormat.CANVAS) StudySaveFormat.PDF else initialSaveFormat)
    }
    val selectSaveFormat: (StudySaveFormat) -> Unit = { fmt ->
        val safeFmt = if (fmt == StudySaveFormat.CANVAS) StudySaveFormat.PDF else fmt
        saveFormat = safeFmt
        onSaveFormatChange(safeFmt)
    }
    var mindMapSaveFormat by remember(initialMindMapSaveFormat) { mutableStateOf(initialMindMapSaveFormat) }
    val selectMindMapSaveFormat: (StudySaveFormat) -> Unit = { fmt ->
        mindMapSaveFormat = fmt
        onMindMapSaveFormatChange(fmt)
    }

    // Editable Mind Map state (live re-parsing when user tweaks the Indented Markdown Tree)
    val initialMindMapMd = remember(jobId, result) {
        savedDraft?.mindMapMarkdown
            ?: result.mindMapMarkdown
            ?: result.mindMapRoot?.let { MindMapTreeParser.toEditableMarkdown(it) }.orEmpty()
    }
    var currentTree by remember(jobId, result) {
        val restored = if (savedDraft?.mindMapMarkdown != null && hasMindMap) {
            MindMapTreeParser.parse(savedDraft.mindMapMarkdown, result.title)
        } else {
            result.mindMapRoot
        }
        mutableStateOf(restored)
    }
    var editingTreeText by remember(jobId, result) { mutableStateOf(false) }
    var draftTreeMarkdown by remember(jobId, result) { mutableStateOf(initialMindMapMd) }
    var layoutDir by remember(jobId, result) { mutableStateOf(savedDraft?.layoutDirection ?: LayoutDirection.AUTO) }
    var visualStyle by remember(jobId, result) { mutableStateOf(savedDraft?.visualStyle ?: result.visualStyle) }
    val expandedNodes = remember(jobId, result) { mutableStateMapOf<String, Boolean>() }
    val pdfSources = remember(result) { PdfFigureCropper.pdfSourcesOf(result.sourceReport.sourceSpecs) }
    var showPdfFigurePicker by remember(jobId, result) { mutableStateOf(false) }

    // Sync user edits to application-scoped draft store so Minimize & Rotation never lose Quick Edit changes.
    LaunchedEffect(jobId, activeTab, currentSummaryMd, draftTreeMarkdown, summaryFileName, mindMapFileName, layoutDir, visualStyle) {
        if (jobId > 0L) {
            AiStudyJobManager.updateStudyDraft(
                jobId,
                AiStudyJobManager.StudyResultDraft(
                    activeTab = activeTab,
                    summaryMarkdown = currentSummaryMd,
                    mindMapMarkdown = draftTreeMarkdown,
                    summaryFileName = summaryFileName,
                    mindMapFileName = mindMapFileName,
                    layoutDirection = layoutDir,
                    visualStyle = visualStyle,
                ),
            )
        }
    }

    // Initialize default expanded state: root + level-1 branches open
    LaunchedEffect(currentTree) {
        val root = currentTree ?: return@LaunchedEffect
        if (expandedNodes.isEmpty()) {
            expandedNodes[root.id] = true
            root.children.forEach { expandedNodes[it.id] = true }
        }
    }

    fun setAllExpanded(node: MindMapNode, expanded: Boolean) {
        expandedNodes[node.id] = expanded
        node.children.forEach { setAllExpanded(it, expanded) }
    }

    fun cleanSaveStem(typed: String, fallback: String): String =
        sanitizeStudySaveStem(typed, fallback)

    val subtitle = buildString {
        append(result.providerSummary)
        if (result.usedMapReduce) append(" · Map-Reduce")
        if (result.usedOfflineOutline) append(" · Offline")
        currentTree?.let { append(" · ").append(context.getString(R.string.study_nodes_count, it.totalNodes())) }
    }

    SheetDialog(
        title = result.title.ifBlank { stringResource(R.string.study_result_title) },
        // Item 3: Pressing Back minimizes to floating Pill instead of destroying unsaved results!
        onDismiss = onMinimize,
        width = 540.dp,
        text = subtitle,
        gap = 8.dp,
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = false),
        foot = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (activeTab == 0 && hasSummary) {
                    val summaryMd = currentSummaryMd
                    // Editable file name + save format (.xnote local vs .pdf Drive Sync) + target folder (Items 6 & 24)
                    StudySaveNameRow(
                        fileName = summaryFileName,
                        onFileNameChange = { summaryFileName = it },
                        saveFormat = saveFormat,
                        onSaveFormatChange = selectSaveFormat,
                        saveFolderName = saveFolderName,
                        enabled = !savingFile,
                    )
                    // Saved / Inserted status bar with direct Open action (Item 2)
                    savedSummary?.let { receipt ->
                        StudySavedBanner(
                            label = stringResource(R.string.study_saved_badge, receipt.fileName),
                            onOpen = { onOpenSavedFile(receipt.uri, true) },
                        )
                    }
                    if (insertedSummary && savedSummary == null) {
                        StudySavedBanner(
                            label = stringResource(R.string.study_inserted_badge),
                            onOpen = null,
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val saveBtnRes = when {
                            savingFile && saveFormat == StudySaveFormat.NOTE -> R.string.study_saving_xnote
                            savingFile -> R.string.study_saving_pdf
                            saveFormat == StudySaveFormat.NOTE -> R.string.study_save_xnote
                            else -> R.string.study_save_pdf
                        }
                        SheetButton(
                            label = stringResource(saveBtnRes),
                            modifier = Modifier.weight(1f),
                            kind = ButtonKind.CONFIRM,
                            enabled = !savingFile && summaryMd.isNotBlank(),
                            onClick = {
                                onSaveSummary(cleanSaveStem(summaryFileName, defaultSummaryName), summaryMd, saveFormat)
                            },
                        )
                        if (canInsertIntoOpenNote) {
                            SheetButton(
                                label = stringResource(R.string.study_insert_note),
                                modifier = Modifier.weight(1f),
                                kind = ButtonKind.CHOICE,
                                enabled = !savingFile && summaryMd.isNotBlank(),
                                onClick = { onInsertSummary(result.title, summaryMd) },
                            )
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SheetButton(
                            label = stringResource(R.string.md_result_share),
                            modifier = Modifier.weight(1f),
                            onClick = { onShareSummaryMarkdown(cleanSaveStem(summaryFileName, result.title), summaryMd) },
                        )
                        SheetButton(
                            label = stringResource(R.string.md_result_copy),
                            modifier = Modifier.weight(0.85f),
                            onClick = {
                                val bytes = summaryMd.toByteArray(Charsets.UTF_8).size
                                if (bytes > MAX_STUDY_CLIPBOARD_BYTES) {
                                    onNotify(context.getString(R.string.md_result_copy_too_large, formatByteSize(bytes.toLong())))
                                } else {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText(result.title, summaryMd))
                                    onNotify(context.getString(R.string.md_result_copied))
                                }
                            },
                        )
                        SheetButton(
                            label = stringResource(R.string.study_minimize),
                            modifier = Modifier.weight(0.95f),
                            onClick = onMinimize,
                        )
                        SheetButton(
                            label = stringResource(R.string.done),
                            modifier = Modifier.weight(0.75f),
                            onClick = onDismiss,
                        )
                    }
                } else if (hasMindMap && currentTree != null) {
                    val tree = currentTree!!
                    StudySaveNameRow(
                        fileName = mindMapFileName,
                        onFileNameChange = { mindMapFileName = it },
                        saveFormat = mindMapSaveFormat,
                        onSaveFormatChange = selectMindMapSaveFormat,
                        saveFolderName = saveFolderName,
                        enabled = !savingFile,
                        allowCanvas = true,
                    )
                    savedMindMap?.let { receipt ->
                        StudySavedBanner(
                            label = stringResource(R.string.study_saved_badge, receipt.fileName),
                            onOpen = { onOpenSavedFile(receipt.uri, false) },
                        )
                    }
                    if (insertedMindMap && savedMindMap == null) {
                        StudySavedBanner(
                            label = stringResource(R.string.study_inserted_badge),
                            onOpen = null,
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val saveBtnRes = when {
                            savingFile && mindMapSaveFormat == StudySaveFormat.CANVAS -> R.string.study_saving_xcanvas
                            savingFile && mindMapSaveFormat == StudySaveFormat.NOTE -> R.string.study_saving_xnote
                            savingFile -> R.string.study_saving_pdf
                            mindMapSaveFormat == StudySaveFormat.CANVAS -> R.string.study_save_xcanvas
                            mindMapSaveFormat == StudySaveFormat.NOTE -> R.string.study_save_xnote
                            else -> R.string.study_save_pdf
                        }
                        SheetButton(
                            label = stringResource(saveBtnRes),
                            modifier = Modifier.weight(1f),
                            kind = ButtonKind.CONFIRM,
                            enabled = !savingFile,
                            onClick = {
                                val finalTree = if (editingTreeText) {
                                    MindMapTreeParser.parse(draftTreeMarkdown, result.title).also { currentTree = it; editingTreeText = false }
                                } else tree
                                onSaveMindMap(cleanSaveStem(mindMapFileName, defaultMindMapName), finalTree, layoutDir, visualStyle, mindMapSaveFormat)
                            },
                        )
                        if (canInsertIntoOpenNote) {
                            SheetButton(
                                label = stringResource(R.string.study_insert_note),
                                modifier = Modifier.weight(1f),
                                kind = ButtonKind.CHOICE,
                                enabled = !savingFile,
                                onClick = {
                                    val finalTree = if (editingTreeText) {
                                        MindMapTreeParser.parse(draftTreeMarkdown, result.title).also { currentTree = it; editingTreeText = false }
                                    } else tree
                                    onInsertMindMap(result.title, finalTree, layoutDir, visualStyle)
                                },
                            )
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SheetButton(
                            label = stringResource(R.string.study_minimize),
                            modifier = Modifier.weight(1f),
                            onClick = onMinimize,
                        )
                        SheetButton(
                            label = stringResource(R.string.done),
                            modifier = Modifier.weight(1f),
                            onClick = onDismiss,
                        )
                    }
                } else {
                    SheetButton(stringResource(R.string.done), Modifier.fillMaxWidth(), onClick = onDismiss)
                }
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Item 19: Warning banner when input exceeded 2,000,000-char safety limit
            if (result.wasTruncated) {
                Text(
                    text = stringResource(R.string.study_truncated_warn),
                    color = palette.danger.toComposeColor(),
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.danger.toComposeColor().copy(alpha = 0.10f))
                        .border(1.dp, palette.danger.toComposeColor().copy(alpha = 0.35f), MaterialTheme.shapes.small)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }

            // Item 9: Offline outline heuristic / missing outline notice
            result.outlineNotice?.takeIf { it.isNotBlank() }?.let { notice ->
                Text(
                    text = notice,
                    color = palette.accent.toComposeColor(),
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.accent.toComposeColor().copy(alpha = 0.10f))
                        .border(1.dp, palette.accent.toComposeColor().copy(alpha = 0.35f), MaterialTheme.shapes.small)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }

            // Output token-limit notice if still truncated after bounded auto-continuation
            if (result.outputTruncatedByLength) {
                Text(
                    text = stringResource(R.string.study_output_length_warn),
                    color = palette.danger.toComposeColor(),
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.danger.toComposeColor().copy(alpha = 0.08f))
                        .border(1.dp, palette.danger.toComposeColor().copy(alpha = 0.30f), MaterialTheme.shapes.small)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }

            // Gap-Checker review transparency badge (Full Source / Outline Only / Draft Only)
            val activeGapMode = if (activeTab == 0 && hasSummary) {
                result.summaryGapCheckMode
            } else {
                result.mindMapGapCheckMode
            }
            activeGapMode?.let { mode ->
                val badgeRes = when (mode) {
                    GapCheckMode.FULL_SOURCE -> R.string.study_gap_badge_full_source
                    GapCheckMode.OUTLINE_ONLY -> R.string.study_gap_badge_outline_only
                    GapCheckMode.DRAFT_ONLY -> R.string.study_gap_badge_draft_only
                }
                val badgeTint = when (mode) {
                    GapCheckMode.FULL_SOURCE -> palette.accent.toComposeColor()
                    GapCheckMode.OUTLINE_ONLY -> palette.text.toComposeColor()
                    GapCheckMode.DRAFT_ONLY -> palette.textDim.toComposeColor()
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(badgeTint.copy(alpha = 0.09f))
                        .border(1.dp, badgeTint.copy(alpha = 0.28f), MaterialTheme.shapes.small)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(XnotesIcons.check, null, tint = badgeTint, modifier = Modifier.size(14.dp))
                    Text(
                        text = stringResource(badgeRes),
                        color = badgeTint,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            // Tabs when both Summary and Mind Map are available (with ✓ check badge when saved!)
            if (hasSummary && hasMindMap) {
                val sumLabel = buildString {
                    append(stringResource(R.string.study_tab_summary))
                    if (savedSummary != null || insertedSummary) append(" ✓")
                }
                val mapLabel = buildString {
                    append(stringResource(R.string.study_tab_mindmap))
                    if (savedMindMap != null || insertedMindMap) append(" ✓")
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.surface.toComposeColor())
                        .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    StudyTabPill(
                        label = sumLabel,
                        selected = activeTab == 0,
                        modifier = Modifier.weight(1f),
                        onClick = { activeTab = 0 },
                    )
                    StudyTabPill(
                        label = mapLabel,
                        selected = activeTab == 1,
                        modifier = Modifier.weight(1f),
                        onClick = { activeTab = 1 },
                    )
                }
            }

            if (activeTab == 0 && hasSummary) {
                // Item 5: Formatted Preview <-> Quick Edit toggle row (+ quick Attach PDF Figure tool)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StudyChoiceChip(
                        label = stringResource(R.string.study_preview_mode),
                        selected = !editingSummaryText,
                        onClick = { editingSummaryText = false },
                    )
                    StudyChoiceChip(
                        label = stringResource(R.string.study_edit_mode),
                        selected = editingSummaryText,
                        onClick = { editingSummaryText = true },
                    )
                    if (pdfSources.isNotEmpty()) {
                        Spacer(Modifier.weight(1f))
                        StudyChoiceChip(
                            label = stringResource(R.string.study_attach_pdf_figure),
                            selected = false,
                            onClick = { showPdfFigurePicker = true },
                        )
                    }
                }

                if (editingSummaryText) {
                    OutlinedTextField(
                        value = currentSummaryMd,
                        onValueChange = { currentSummaryMd = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 320.dp),
                        textStyle = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = palette.text.toComposeColor(),
                        ),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 340.dp)
                            .clip(MaterialTheme.shapes.small)
                            .background(palette.surface.toComposeColor())
                            .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small),
                    ) {
                        MarkdownMathDocumentView(
                            markdown = currentSummaryMd,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp, max = 340.dp),
                            pdfSources = pdfSources,
                        )
                    }
                }
            } else if (hasMindMap && currentTree != null) {
                val tree = currentTree!!
                // Controls row: Tree View <-> Quick Edit + Expand/Collapse All
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StudyChoiceChip(
                        label = stringResource(R.string.study_tree_view),
                        selected = !editingTreeText,
                        onClick = {
                            if (editingTreeText) {
                                val reparsed = MindMapTreeParser.parse(draftTreeMarkdown, result.title)
                                currentTree = reparsed
                                expandedNodes.clear()
                                expandedNodes[reparsed.id] = true
                                reparsed.children.forEach { expandedNodes[it.id] = true }
                                editingTreeText = false
                            }
                        },
                    )
                    StudyChoiceChip(
                        label = stringResource(R.string.study_edit_tree),
                        selected = editingTreeText,
                        onClick = {
                            if (!editingTreeText) {
                                draftTreeMarkdown = MindMapTreeParser.toEditableMarkdown(tree)
                                editingTreeText = true
                            }
                        },
                    )
                    Spacer(Modifier.weight(1f))
                    if (pdfSources.isNotEmpty()) {
                        StudyChoiceChip(
                            label = stringResource(R.string.study_attach_pdf_figure),
                            selected = false,
                            onClick = { showPdfFigurePicker = true },
                        )
                    }
                    if (!editingTreeText) {
                        TextButton(onClick = { setAllExpanded(tree, true) }) {
                            Text(stringResource(R.string.study_expand_all), color = palette.accent.toComposeColor(), fontSize = 11.5.sp)
                        }
                        TextButton(onClick = { setAllExpanded(tree, false); expandedNodes[tree.id] = true }) {
                            Text(stringResource(R.string.study_collapse_all), color = palette.textDim.toComposeColor(), fontSize = 11.5.sp)
                        }
                    } else {
                        TextButton(onClick = {
                            val reparsed = MindMapTreeParser.parse(draftTreeMarkdown, result.title)
                            currentTree = reparsed
                            expandedNodes.clear()
                            expandedNodes[reparsed.id] = true
                            reparsed.children.forEach { expandedNodes[it.id] = true }
                            editingTreeText = false
                        }) {
                            Text(stringResource(R.string.study_apply_edit), color = palette.accent.toComposeColor(), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = stringResource(R.string.study_visual_style),
                        color = palette.textDim.toComposeColor(),
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(top = 5.dp, end = 2.dp),
                    )
                    StudyChoiceChip(stringResource(R.string.study_visual_auto), visualStyle == VisualStyle.AUTO) { visualStyle = VisualStyle.AUTO }
                    StudyChoiceChip(stringResource(R.string.study_visual_mind_map), visualStyle == VisualStyle.MIND_MAP) { visualStyle = VisualStyle.MIND_MAP }
                    StudyChoiceChip(stringResource(R.string.study_visual_flowchart), visualStyle == VisualStyle.FLOWCHART) { visualStyle = VisualStyle.FLOWCHART }
                    StudyChoiceChip(stringResource(R.string.study_visual_timeline), visualStyle == VisualStyle.TIMELINE) { visualStyle = VisualStyle.TIMELINE }
                    StudyChoiceChip(stringResource(R.string.study_visual_comparison), visualStyle == VisualStyle.COMPARISON_BOARD) { visualStyle = VisualStyle.COMPARISON_BOARD }
                }

                // Layout direction applies only to native Mind Map generation.
                if (visualStyle == VisualStyle.AUTO || visualStyle == VisualStyle.MIND_MAP) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = stringResource(R.string.study_layout_dir),
                        color = palette.textDim.toComposeColor(),
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(top = 5.dp, end = 2.dp),
                    )
                    StudyChoiceChip(
                        label = stringResource(R.string.study_dir_top_down),
                        selected = layoutDir == LayoutDirection.AUTO || layoutDir == LayoutDirection.TOP_DOWN,
                    ) { layoutDir = LayoutDirection.TOP_DOWN }
                    StudyChoiceChip(stringResource(R.string.study_dir_rtl), layoutDir == LayoutDirection.RTL) { layoutDir = LayoutDirection.RTL }
                    StudyChoiceChip(stringResource(R.string.study_dir_ltr), layoutDir == LayoutDirection.LTR) { layoutDir = LayoutDirection.LTR }
                    StudyChoiceChip(stringResource(R.string.study_dir_bilateral), layoutDir == LayoutDirection.BILATERAL) { layoutDir = LayoutDirection.BILATERAL }
                }
                }

                if (editingTreeText) {
                    OutlinedTextField(
                        value = draftTreeMarkdown,
                        onValueChange = { draftTreeMarkdown = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 200.dp, max = 330.dp),
                        textStyle = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = palette.text.toComposeColor(),
                        ),
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 340.dp)
                            .clip(MaterialTheme.shapes.small)
                            .background(palette.surface.toComposeColor())
                            .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                            .verticalScroll(rememberScrollState())
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        MindMapTreeNodeView(
                            node = tree,
                            depth = 0,
                            branchColor = palette.accent.toComposeColor(),
                            expandedNodes = expandedNodes,
                        )
                    }
                }
            }
        }
    }

    if (showPdfFigurePicker && pdfSources.isNotEmpty()) {
        PdfFigurePickerDialog(
            pdfSources = pdfSources,
            initialPage1Based = result.sourceReport.pageRange?.startPage1Based ?: 1,
            mindMapRoot = if (activeTab == 1) currentTree else null,
            onInsertFigure = { tag, targetNodeId ->
                showPdfFigurePicker = false
                if (activeTab == 0 && hasSummary) {
                    val base = currentSummaryMd.trimEnd()
                    currentSummaryMd = if (base.isEmpty()) tag.toTagString() else "$base\n\n${tag.toTagString()}\n"
                } else {
                    val baseTree = if (editingTreeText) {
                        MindMapTreeParser.parse(draftTreeMarkdown, result.title)
                    } else {
                        currentTree
                    }
                    if (baseTree != null) {
                        val updated = MindMapTreeParser.attachFigureToNode(baseTree, targetNodeId, tag)
                        currentTree = updated
                        draftTreeMarkdown = MindMapTreeParser.toEditableMarkdown(updated)
                    }
                }
                onNotify(context.getString(R.string.study_pdf_figure_added, tag.page1Based))
            },
            onDismiss = { showPdfFigurePicker = false },
        )
    }
}

@Composable
private fun MindMapTreeNodeView(
    node: MindMapNode,
    depth: Int,
    branchColor: Color,
    expandedNodes: MutableMap<String, Boolean>,
) {
    val palette = LocalPalette.current
    val expandable = node.children.isNotEmpty() || node.bullets.isNotEmpty()
    val expanded = expandedNodes[node.id] ?: (depth <= 1)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = (depth * 14).dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.extraSmall)
                .background(branchColor.copy(alpha = if (depth == 0) 0.14f else 0.08f))
                .border(1.dp, branchColor.copy(alpha = 0.45f), MaterialTheme.shapes.extraSmall)
                .clickable(enabled = expandable) { expandedNodes[node.id] = !expanded }
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(if (depth == 0) 9.dp else 7.dp)
                    .clip(CircleShape)
                    .background(branchColor),
            )
            Text(
                text = node.title,
                color = palette.text.toComposeColor(),
                fontSize = when (depth) {
                    0 -> 13.5.sp
                    1 -> 12.5.sp
                    else -> 12.sp
                },
                fontWeight = if (depth <= 1) FontWeight.SemiBold else FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            if (node.figures.isNotEmpty()) {
                Text(
                    text = "🖼 ${node.figures.size}",
                    color = branchColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (node.children.isNotEmpty()) {
                Text(
                    text = "${node.children.size}",
                    color = branchColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (expandable) {
                Icon(
                    imageVector = if (expanded) XnotesIcons.chevronUp else XnotesIcons.chevronDown,
                    contentDescription = null,
                    tint = palette.textDim.toComposeColor(),
                    modifier = Modifier.size(14.dp),
                )
            }
        }

        if (expanded) {
            if (node.bullets.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, top = 2.dp, bottom = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    node.bullets.forEach { bullet ->
                        Text(
                            text = "• $bullet",
                            color = palette.textDim.toComposeColor(),
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                        )
                    }
                }
            }
            node.children.forEachIndexed { idx, child ->
                val childColor = if (depth == 0) TREE_BRANCH_COLORS[idx % TREE_BRANCH_COLORS.size] else branchColor
                MindMapTreeNodeView(
                    node = child,
                    depth = depth + 1,
                    branchColor = childColor,
                    expandedNodes = expandedNodes,
                )
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        color = LocalPalette.current.text.toComposeColor(),
        fontSize = 12.5.sp,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
internal fun StudyChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val bg = if (selected) palette.accent.toComposeColor().copy(alpha = 0.16f) else palette.surface.toComposeColor()
    val border = if (selected) palette.accent.toComposeColor() else palette.border.toComposeColor()
    val fg = if (selected) palette.accent.toComposeColor() else palette.text.toComposeColor()
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .border(if (selected) 1.5.dp else 1.dp, border, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StudySaveNameRow(
    fileName: String,
    onFileNameChange: (String) -> Unit,
    saveFormat: StudySaveFormat,
    onSaveFormatChange: (StudySaveFormat) -> Unit,
    saveFolderName: String?,
    enabled: Boolean,
    allowCanvas: Boolean = false,
) {
    val palette = LocalPalette.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // Items 1 & 24: Format selector (.xcanvas infinite for Mind Map + .xnote local vs .pdf synced)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (allowCanvas) {
                StudyChoiceChip(
                    label = stringResource(R.string.study_save_format_xcanvas),
                    selected = saveFormat == StudySaveFormat.CANVAS,
                    onClick = { if (enabled) onSaveFormatChange(StudySaveFormat.CANVAS) },
                )
            }
            StudyChoiceChip(
                label = stringResource(R.string.study_save_format_xnote),
                selected = saveFormat == StudySaveFormat.NOTE,
                onClick = { if (enabled) onSaveFormatChange(StudySaveFormat.NOTE) },
            )
            StudyChoiceChip(
                label = stringResource(R.string.study_save_format_pdf),
                selected = saveFormat == StudySaveFormat.PDF,
                onClick = { if (enabled) onSaveFormatChange(StudySaveFormat.PDF) },
            )
        }
        val hintRes = when (saveFormat) {
            StudySaveFormat.CANVAS -> R.string.study_save_format_xcanvas_hint
            StudySaveFormat.NOTE -> R.string.study_save_format_xnote_hint
            StudySaveFormat.PDF -> R.string.study_save_format_pdf_hint
        }
        Text(
            text = stringResource(hintRes),
            color = if (saveFormat != StudySaveFormat.PDF) palette.accent.toComposeColor() else palette.textDim.toComposeColor(),
            fontSize = 11.sp,
            lineHeight = 14.5.sp,
        )
        OutlinedTextField(
            value = fileName,
            onValueChange = { onFileNameChange(it.replace('\n', ' ').take(120)) },
            singleLine = true,
            enabled = enabled,
            label = { Text(stringResource(R.string.study_save_name_label), fontSize = 11.sp) },
            suffix = { Text(saveFormat.suffix, fontSize = 11.5.sp, color = palette.textDim.toComposeColor()) },
            textStyle = MaterialTheme.typography.bodySmall.copy(
                fontSize = 12.5.sp,
                color = palette.text.toComposeColor(),
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        if (!saveFolderName.isNullOrBlank()) {
            Text(
                text = stringResource(R.string.study_save_folder_hint, saveFolderName),
                color = palette.textDim.toComposeColor(),
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun StudySavedBanner(
    label: String,
    onOpen: (() -> Unit)?,
) {
    val palette = LocalPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(palette.accent.toComposeColor().copy(alpha = 0.12f))
            .border(1.dp, palette.accent.toComposeColor().copy(alpha = 0.40f), MaterialTheme.shapes.small)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            color = palette.accent.toComposeColor(),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onOpen != null) {
            TextButton(onClick = onOpen) {
                Text(
                    text = stringResource(R.string.open),
                    color = palette.accent.toComposeColor(),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun StudyTabPill(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    Box(
        modifier = modifier
            .clip(MaterialTheme.shapes.extraSmall)
            .background(if (selected) palette.accent.toComposeColor() else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) palette.onAccent.toComposeColor() else palette.text.toComposeColor(),
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PdfFigurePickerDialog(
    pdfSources: List<SourceSpec>,
    initialPage1Based: Int,
    mindMapRoot: MindMapNode?,
    onInsertFigure: (PdfFigureCropper.FigureTag, String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val palette = LocalPalette.current

    var selectedSourceIdx by remember(pdfSources) { mutableIntStateOf(0) }
    var totalPages by remember(pdfSources, selectedSourceIdx) { mutableIntStateOf(1) }
    var currentPage by remember(pdfSources, selectedSourceIdx) {
        mutableIntStateOf(initialPage1Based.coerceAtLeast(1))
    }
    var topFraction by remember { mutableFloatStateOf(0.15f) }
    var bottomFraction by remember { mutableFloatStateOf(0.65f) }

    val branchOptions = remember(mindMapRoot) {
        if (mindMapRoot == null) emptyList()
        else listOf(mindMapRoot) + mindMapRoot.children
    }
    var targetNodeId by remember(mindMapRoot) {
        mutableStateOf(mindMapRoot?.children?.firstOrNull()?.id ?: mindMapRoot?.id)
    }

    LaunchedEffect(pdfSources, selectedSourceIdx) {
        val src = pdfSources.getOrNull(selectedSourceIdx) ?: return@LaunchedEffect
        val count = withContext(Dispatchers.IO) {
            DocumentMarkdownExtractor.probeDocumentPageCount(context, src).coerceAtLeast(1)
        }
        totalPages = count
        currentPage = currentPage.coerceIn(1, count)
    }

    var pagePreview by remember(pdfSources, selectedSourceIdx, currentPage) { mutableStateOf<Bitmap?>(null) }
    val disposed = remember(pdfSources, selectedSourceIdx, currentPage) { AtomicBoolean(false) }

    LaunchedEffect(pdfSources, selectedSourceIdx, currentPage) {
        val bmp = withContext(Dispatchers.IO) {
            PdfFigureCropper.renderPreviewBitmapRgb565(
                context = context,
                sources = pdfSources,
                page1Based = currentPage,
                sourceIndex = selectedSourceIdx,
                cropTag = null,
                maxDimPx = 500,
            )
        }
        if (disposed.get()) {
            bmp?.let { if (!it.isRecycled) it.recycle() }
        } else {
            val prev = pagePreview
            pagePreview = bmp
            if (prev != null && prev !== bmp && !prev.isRecycled) prev.recycle()
        }
    }

    DisposableEffect(pdfSources, selectedSourceIdx, currentPage) {
        onDispose {
            disposed.set(true)
            val bmp = pagePreview
            pagePreview = null
            if (bmp != null && !bmp.isRecycled) bmp.recycle()
        }
    }

    val previewImage = remember(pagePreview) {
        pagePreview?.takeIf { !it.isRecycled }?.asImageBitmap()
    }

    SheetDialog(
        title = stringResource(R.string.study_pdf_figure_title),
        onDismiss = onDismiss,
        width = 450.dp,
        gap = 8.dp,
        foot = {
            DialogButtons {
                DialogButton(stringResource(R.string.cancel), onClick = onDismiss)
                DialogButton(
                    label = stringResource(R.string.study_pdf_figure_insert),
                    kind = ButtonKind.CONFIRM,
                    onClick = {
                        val safeTop = topFraction.toDouble().coerceIn(0.0, 0.92)
                        val safeBottom = bottomFraction.toDouble().coerceIn(safeTop + 0.06, 1.0)
                        onInsertFigure(
                            PdfFigureCropper.FigureTag(
                                page1Based = currentPage,
                                top = safeTop,
                                bottom = safeBottom,
                                sourceIndex = selectedSourceIdx,
                            ),
                            targetNodeId,
                        )
                    },
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 430.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (pdfSources.size > 1) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    pdfSources.forEachIndexed { idx, src ->
                        StudyChoiceChip(
                            label = src.name.take(28),
                            selected = selectedSourceIdx == idx,
                            onClick = { selectedSourceIdx = idx },
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                IconButton(
                    onClick = { if (currentPage > 1) currentPage-- },
                    enabled = currentPage > 1,
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(XnotesIcons.prev, null, tint = palette.text.toComposeColor(), modifier = Modifier.size(18.dp))
                }
                Text(
                    text = stringResource(R.string.study_pdf_figure_page, currentPage, totalPages),
                    color = palette.text.toComposeColor(),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                IconButton(
                    onClick = { if (currentPage < totalPages) currentPage++ },
                    enabled = currentPage < totalPages,
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(XnotesIcons.next, null, tint = palette.text.toComposeColor(), modifier = Modifier.size(18.dp))
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(210.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(palette.surface.toComposeColor())
                    .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small),
                contentAlignment = Alignment.Center,
            ) {
                if (previewImage != null) {
                    val accent = palette.accent.toComposeColor()
                    Box(modifier = Modifier.fillMaxHeight().padding(4.dp), contentAlignment = Alignment.Center) {
                        Image(
                            bitmap = previewImage,
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxHeight(),
                        )
                        Canvas(modifier = Modifier.matchParentSize()) {
                            val yTop = (size.height * topFraction).coerceIn(0f, size.height)
                            val yBot = (size.height * bottomFraction).coerceIn(yTop + 4f, size.height)
                            drawRect(
                                color = Color.Black.copy(alpha = 0.34f),
                                topLeft = Offset(0f, 0f),
                                size = Size(size.width, yTop),
                            )
                            drawRect(
                                color = Color.Black.copy(alpha = 0.34f),
                                topLeft = Offset(0f, yBot),
                                size = Size(size.width, (size.height - yBot).coerceAtLeast(0f)),
                            )
                            drawRect(
                                color = accent,
                                topLeft = Offset(1f, yTop),
                                size = Size((size.width - 2f).coerceAtLeast(1f), (yBot - yTop).coerceAtLeast(2f)),
                                style = Stroke(width = 2.dp.toPx()),
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.study_pdf_figure_top, (topFraction * 100f).roundToInt()),
                    color = palette.textDim.toComposeColor(),
                    fontSize = 11.5.sp,
                )
                Slider(
                    value = topFraction,
                    onValueChange = { v ->
                        topFraction = v.coerceIn(0f, 0.90f)
                        if (bottomFraction < topFraction + 0.08f) {
                            bottomFraction = (topFraction + 0.08f).coerceAtMost(1f)
                        }
                    },
                    valueRange = 0f..0.90f,
                )
                Text(
                    text = stringResource(R.string.study_pdf_figure_bottom, (bottomFraction * 100f).roundToInt()),
                    color = palette.textDim.toComposeColor(),
                    fontSize = 11.5.sp,
                )
                Slider(
                    value = bottomFraction,
                    onValueChange = { v ->
                        bottomFraction = v.coerceIn(0.10f, 1f)
                        if (topFraction > bottomFraction - 0.08f) {
                            topFraction = (bottomFraction - 0.08f).coerceAtLeast(0f)
                        }
                    },
                    valueRange = 0.10f..1f,
                )
            }

            if (branchOptions.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.study_pdf_figure_target_node),
                    color = palette.textDim.toComposeColor(),
                    fontSize = 11.5.sp,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    branchOptions.forEach { branch ->
                        StudyChoiceChip(
                            label = branch.title.take(26),
                            selected = targetNodeId == branch.id,
                            onClick = { targetNodeId = branch.id },
                        )
                    }
                }
            }
        }
    }
}
