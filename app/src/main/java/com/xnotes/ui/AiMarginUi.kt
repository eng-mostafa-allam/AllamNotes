package com.xnotes.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xnotes.R
import com.xnotes.core.model.PageEdge
import com.xnotes.core.model.StickyKind
import com.xnotes.platform.AiMarginJob
import com.xnotes.platform.AiMarginJobStatus
import com.xnotes.platform.AiMarginStore
import com.xnotes.platform.AiVisualMarginGenerator
import com.xnotes.platform.DocumentMarkdownExtractor
import com.xnotes.settings.AiApiConfig
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Setup dialog for Batch AI Visual Margin (#14).
 *
 * - Surfaces a **Resume** banner when the open document has a `PAUSED`, `FAILED`, or crash-interrupted
 *   `RUNNING` job.
 * - Surfaces an **Apply Ready Margin Now** banner when a background job finished while the document
 *   was closed (`COMPLETED && !applied`).
 * - Configures side (`RIGHT`/`LEFT`), width (`40%`/`45%`/`50%`), page range, extraction mode +
 *   cached page probe, language (`English` default / `Arabic` / `Auto`), and sticky card kind.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AiMarginSetupDialog(
    source: DocumentMarkdownExtractor.SourceSpec,
    aiConfigs: List<AiApiConfig>,
    currentPage1Based: Int? = null,
    totalPages: Int? = null,
    applyingReady: Boolean = false,
    onDismiss: () -> Unit,
    onResume: (AiMarginJob) -> Unit,
    onApplyReady: (AiMarginJob) -> Unit,
    onStart: (
        side: PageEdge,
        marginFraction: Double,
        extractionMode: DocumentMarkdownExtractor.ExtractionMode,
        pageRange: DocumentMarkdownExtractor.PageRange?,
        language: String,
        stickyKind: StickyKind,
    ) -> Unit,
) {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val store = remember(context) { AiMarginStore.get(context) }

    var latestJob by remember(source.uri) { mutableStateOf<AiMarginJob?>(null) }
    LaunchedEffect(source.uri) {
        latestJob = withContext(Dispatchers.IO) { store.findLatestForDoc(source.uri) }
    }

    val latestStatus = latestJob?.let { AiMarginStore.effectiveStatus(it) }
    val resumableJob = latestJob?.takeIf {
        latestStatus == AiMarginJobStatus.PAUSED || latestStatus == AiMarginJobStatus.FAILED
    }
    val readyToApplyJob = latestJob?.takeIf {
        latestStatus == AiMarginJobStatus.COMPLETED && !it.applied
    }

    var side by remember { mutableStateOf(PageEdge.RIGHT) }
    var marginFraction by remember { mutableDoubleStateOf(0.45) }
    var extraction by remember { mutableStateOf(DocumentMarkdownExtractor.ExtractionMode.SMART_HYBRID) }
    var language by remember { mutableStateOf("en") }
    var stickyKind by remember { mutableStateOf(StickyKind.FIXED) }

    var resolvedTotalPages by remember(source.uri, totalPages) { mutableIntStateOf(totalPages ?: 0) }
    var useCustomRange by remember(source.uri) { mutableStateOf(false) }
    var fromPageText by remember(source.uri) { mutableStateOf("1") }
    var toPageText by remember(source.uri, totalPages) {
        mutableStateOf((totalPages?.takeIf { it > 0 } ?: 1).toString())
    }
    var cacheProbe by remember { mutableStateOf<DocumentMarkdownExtractor.CacheProbeSummary?>(null) }
    val hasVision = remember(aiConfigs) { aiConfigs.any { it.isUsable && it.supportsVision } }

    LaunchedEffect(source.uri, totalPages) {
        if (resolvedTotalPages <= 0) {
            val count = withContext(Dispatchers.IO) {
                runCatching { DocumentMarkdownExtractor.probeDocumentPageCount(context, source) }.getOrDefault(0)
            }
            if (count > 0) {
                resolvedTotalPages = count
                if (!useCustomRange) toPageText = count.toString()
            }
        }
    }

    val (pageRange, rangeValid) = remember(useCustomRange, fromPageText, toPageText, resolvedTotalPages) {
        parseValidatedPageRange(useCustomRange, fromPageText, toPageText, resolvedTotalPages)
    }

    LaunchedEffect(source.uri, extraction, hasVision, pageRange) {
        cacheProbe = withContext(Dispatchers.IO) {
            runCatching {
                DocumentMarkdownExtractor.probeCachedPages(
                    context = context,
                    sources = listOf(source),
                    mode = extraction,
                    hasVisionApi = hasVision,
                    pageRange = pageRange,
                )
            }.getOrNull()
        }
    }

    SheetDialog(
        title = stringResource(R.string.margin_setup_title),
        onDismiss = onDismiss,
        width = 450.dp,
        foot = {
            DialogButtons {
                DialogButton(stringResource(R.string.cancel), onClick = onDismiss)
                DialogButton(
                    label = stringResource(R.string.margin_start),
                    kind = ButtonKind.CONFIRM,
                    enabled = rangeValid && !applyingReady,
                    onClick = { onStart(side, marginFraction, extraction, pageRange, language, stickyKind) },
                )
            }
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 540.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = source.name,
                color = palette.textDim.toComposeColor(),
                fontSize = 12.sp,
            )

            readyToApplyJob?.let { ready ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF2E7D32).copy(alpha = 0.14f))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.margin_ready_card_title, ready.completedPages),
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF1B5E20),
                        fontSize = 13.sp,
                    )
                    Text(
                        text = stringResource(
                            R.string.margin_ready_card_detail,
                            stringResource(if (ready.side == PageEdge.LEFT) R.string.margin_side_left else R.string.margin_side_right),
                            (ready.marginFraction * 100).roundToInt(),
                        ),
                        fontSize = 12.sp,
                    )
                    TextButton(enabled = !applyingReady, onClick = { onApplyReady(ready) }) {
                        if (applyingReady) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        } else {
                            Text(stringResource(R.string.margin_apply_now), fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            resumableJob?.let { paused ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.accent.toComposeColor().copy(alpha = 0.12f))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.margin_resume_card, paused.completedPages, paused.totalPages.coerceAtLeast(1)),
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                    )
                    paused.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                        Text(err, fontSize = 11.5.sp, color = palette.textDim.toComposeColor())
                    }
                    TextButton(enabled = !applyingReady, onClick = { onResume(paused) }) {
                        Text(stringResource(R.string.mcq_resume), fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            Text(stringResource(R.string.margin_side_label), fontWeight = FontWeight.Bold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = side == PageEdge.RIGHT,
                    onClick = { side = PageEdge.RIGHT },
                    label = { Text(stringResource(R.string.margin_side_right)) },
                )
                FilterChip(
                    selected = side == PageEdge.LEFT,
                    onClick = { side = PageEdge.LEFT },
                    label = { Text(stringResource(R.string.margin_side_left)) },
                )
            }

            Text(stringResource(R.string.margin_width_label), fontWeight = FontWeight.Bold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0.40 to "40%", 0.45 to "45%", 0.50 to "50%").forEach { (frac, label) ->
                    FilterChip(
                        selected = kotlin.math.abs(marginFraction - frac) < 0.005,
                        onClick = { marginFraction = frac },
                        label = { Text(label) },
                    )
                }
            }

            if (resolvedTotalPages > 1) {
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
            Text(
                text = stringResource(
                    R.string.mcq_cached_pages,
                    cacheProbe?.cachedPages ?: 0,
                    cacheProbe?.knownTotalPages ?: resolvedTotalPages,
                ),
                fontSize = 12.sp,
                color = palette.textDim.toComposeColor(),
            )

            Text(stringResource(R.string.margin_language_label), fontWeight = FontWeight.Bold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "en" to R.string.mcq_english,
                    "ar" to R.string.mcq_arabic,
                    "auto" to R.string.mcq_auto,
                ).forEach { (id, label) ->
                    FilterChip(
                        selected = language == id,
                        onClick = { language = id },
                        label = { Text(stringResource(label)) },
                    )
                }
            }

            Text(stringResource(R.string.margin_card_kind_label), fontWeight = FontWeight.Bold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = stickyKind == StickyKind.FIXED,
                    onClick = { stickyKind = StickyKind.FIXED },
                    label = { Text(stringResource(R.string.margin_card_fixed)) },
                )
                FilterChip(
                    selected = stickyKind == StickyKind.FOLDABLE,
                    onClick = { stickyKind = StickyKind.FOLDABLE },
                    label = { Text(stringResource(R.string.margin_card_foldable)) },
                )
            }
        }
    }
}

/**
 * Confirmation dialog opened when a [AiVisualMarginGenerator.MarginGenerationResult] completes or
 * when the user taps [AiStudyResultReadyPill] for `STUDY_VISUAL_MARGIN`.
 */
@Composable
internal fun AiMarginReadyDialog(
    result: AiVisualMarginGenerator.MarginGenerationResult,
    isTargetDocOpen: Boolean,
    applying: Boolean,
    onApplyNow: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalPalette.current
    val sideLabel = stringResource(
        if (result.job.side == PageEdge.LEFT) R.string.margin_side_left else R.string.margin_side_right,
    )
    SheetDialog(
        title = stringResource(R.string.margin_ready_dialog_title),
        onDismiss = onDismiss,
        width = 400.dp,
        foot = {
            DialogButtons {
                DialogButton(stringResource(R.string.close), enabled = !applying, onClick = onDismiss)
                if (isTargetDocOpen) {
                    DialogButton(
                        label = if (applying) stringResource(R.string.margin_applying) else stringResource(R.string.margin_apply_to_file_now),
                        kind = ButtonKind.CONFIRM,
                        enabled = !applying,
                        onClick = onApplyNow,
                    )
                }
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(result.job.docName, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text(
                text = stringResource(
                    R.string.margin_ready_summary,
                    result.pageCount,
                    result.diagramCount,
                    sideLabel,
                    (result.job.marginFraction * 100).roundToInt(),
                ),
                fontSize = 13.sp,
            )
            if (!isTargetDocOpen) {
                Text(
                    text = stringResource(R.string.margin_open_file_to_apply_hint, result.job.docName),
                    fontSize = 12.5.sp,
                    color = palette.textDim.toComposeColor(),
                )
            }
            if (applying) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.margin_applying), fontSize = 12.5.sp)
                }
            }
        }
    }
}
