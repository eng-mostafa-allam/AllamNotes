package com.xnotes.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import kotlin.math.roundToInt
import com.xnotes.R
import com.xnotes.platform.AiStudyJobManager
import com.xnotes.platform.DocumentMarkdownExtractor
import com.xnotes.platform.DocumentMarkdownExtractor.ExtractionMode
import com.xnotes.platform.DocumentMarkdownExtractor.ExtractionReport
import com.xnotes.platform.DocumentMarkdownExtractor.PageRange
import com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec
import com.xnotes.platform.DocumentMarkdownUtils
import com.xnotes.platform.MindMapCanvasBuilder.VisualStyle
import com.xnotes.settings.AiApiConfig
import com.xnotes.ui.icons.XnotesIcons
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.Locale

private const val MAX_CLIPBOARD_BYTES = 150L * 1024L
private const val PREVIEW_MAX_BYTES = 4 * 1024

internal fun formatByteSize(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
}

/** Launch payload for [MarkdownExportDialog], carrying optional open-editor page context (Item 4). */
internal data class MarkdownExportLaunch(
    val sources: List<SourceSpec>,
    val currentPage1Based: Int? = null,
    val totalPages: Int? = null,
)

/** Normalizes Arabic-Indic (`٠-٩`) and Eastern-Arabic (`۰-۹`) digits to ASCII `0-9`. */
internal fun normalizeAsciiDigits(raw: String): String {
    if (raw.isEmpty()) return ""
    val sb = StringBuilder(raw.length)
    for (ch in raw) {
        when (ch) {
            in '0'..'9' -> sb.append(ch)
            in '\u0660'..'\u0669' -> sb.append(('0'.code + (ch.code - 0x0660)).toChar())
            in '\u06F0'..'\u06F9' -> sb.append(('0'.code + (ch.code - 0x06F0)).toChar())
            else -> sb.append(ch)
        }
    }
    return sb.toString()
}

/**
 * Validates custom page-range inputs against [totalPages] (supporting ASCII and Arabic-Indic digits).
 * Returns `(pageRangeOrNull, isValid)` — when `useCustom == false` returns `(null, true)`.
 */
internal fun parseValidatedPageRange(
    useCustom: Boolean,
    fromText: String,
    toText: String,
    totalPages: Int,
): Pair<PageRange?, Boolean> {
    if (!useCustom || totalPages <= 1) return null to true
    val s = normalizeAsciiDigits(fromText.trim()).toIntOrNull() ?: return null to false
    val e = normalizeAsciiDigits(toText.trim()).toIntOrNull() ?: return null to false
    if (s < 1 || e < s || e > totalPages) return null to false
    if (s == 1 && e == totalPages) return null to true
    return PageRange(s, e) to true
}

/**
 * Reusable Page Range selector (Item 4) shared by [MarkdownExportDialog] and [StudyOptionsDialog]
 * for single multi-page files: `All pages` vs `Custom range (From X to Y)` + `Current page` quick chip.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PageRangeSelector(
    totalPages: Int,
    currentPage1Based: Int?,
    useCustomRange: Boolean,
    fromText: String,
    toText: String,
    isRangeValid: Boolean,
    onUseCustomChange: (Boolean) -> Unit,
    onFromChange: (String) -> Unit,
    onToChange: (String) -> Unit,
    onPickCurrentPage: () -> Unit,
) {
    if (totalPages <= 1) return
    val palette = LocalPalette.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.page_range_label),
            color = palette.text.toComposeColor(),
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            StudyChoiceChip(
                label = stringResource(R.string.page_range_all, totalPages),
                selected = !useCustomRange,
                onClick = { onUseCustomChange(false) },
            )
            StudyChoiceChip(
                label = stringResource(R.string.page_range_custom),
                selected = useCustomRange,
                onClick = { onUseCustomChange(true) },
            )
            if (currentPage1Based != null && currentPage1Based in 1..totalPages) {
                val isCurrentPicked = useCustomRange &&
                    normalizeAsciiDigits(fromText.trim()).toIntOrNull() == currentPage1Based &&
                    normalizeAsciiDigits(toText.trim()).toIntOrNull() == currentPage1Based
                StudyChoiceChip(
                    label = stringResource(R.string.page_range_current, currentPage1Based),
                    selected = isCurrentPicked,
                    onClick = onPickCurrentPage,
                )
            }
        }
        if (useCustomRange) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = fromText,
                    onValueChange = { raw -> onFromChange(normalizeAsciiDigits(raw).filter { it in '0'..'9' }.take(5)) },
                    singleLine = true,
                    label = { Text(stringResource(R.string.page_range_from), fontSize = 11.5.sp) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = !isRangeValid,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = toText,
                    onValueChange = { raw -> onToChange(normalizeAsciiDigits(raw).filter { it in '0'..'9' }.take(5)) },
                    singleLine = true,
                    label = { Text(stringResource(R.string.page_range_to), fontSize = 11.5.sp) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = !isRangeValid,
                    modifier = Modifier.weight(1f),
                )
            }
            if (!isRangeValid) {
                Text(
                    text = stringResource(R.string.page_range_invalid, totalPages),
                    color = palette.danger.toComposeColor(),
                    fontSize = 11.5.sp,
                )
            }
        }
    }
}

/**
 * Dialog shown before starting Markdown (`.md`) extraction or multi-file merge.
 *
 * - Naturally sorts multi-file selections (supporting Arabic & Latin numerals) and lets the user
 *   reorder files via ↑ / ↓ buttons before merging.
 * - Offers a Page Range selector (`All pages` / `From X to Y` / `Current page`) for single multi-page files.
 * - Lets the user choose between [ExtractionMode.FAST_LOCAL], [ExtractionMode.SMART_HYBRID],
 *   and [ExtractionMode.FULL_WITH_HANDWRITING].
 * - Probes [com.xnotes.platform.AiMarkdownCache] in the background to show how many pages are
 *   already cached for instant resume.
 */
@Composable
internal fun MarkdownExportDialog(
    launch: MarkdownExportLaunch,
    startInBackground: Boolean = false,
    onStartInBackgroundChange: (Boolean) -> Unit = {},
    aiConfigs: List<AiApiConfig>,
    onOpenAiSettings: () -> Unit,
    onStart: (orderedSources: List<SourceSpec>, mode: ExtractionMode, pageRange: PageRange?) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val hasVisionApi = remember(aiConfigs) { aiConfigs.any { it.isUsable && it.supportsVision } }

    val ordered = remember(launch.sources) {
        mutableStateListOf<SourceSpec>().apply {
            addAll(launch.sources.sortedWith { a, b -> DocumentMarkdownUtils.naturalCompare(a.name, b.name) })
        }
    }
    var mode by remember(hasVisionApi) {
        mutableStateOf(if (hasVisionApi) ExtractionMode.SMART_HYBRID else ExtractionMode.FAST_LOCAL)
    }

    // Page range state for single multi-page files (Item 4)
    var resolvedTotalPages by remember(launch) { mutableIntStateOf(launch.totalPages ?: 0) }
    var useCustomRange by remember(launch) { mutableStateOf(false) }
    var fromPageText by remember(launch) { mutableStateOf("1") }
    var toPageText by remember(launch) {
        mutableStateOf((launch.totalPages?.takeIf { it > 0 } ?: 1).toString())
    }

    LaunchedEffect(ordered.toList(), launch.totalPages) {
        if (ordered.size == 1 && (launch.totalPages == null || launch.totalPages <= 0)) {
            val probed = withContext(Dispatchers.IO) {
                runCatching { DocumentMarkdownExtractor.probeDocumentPageCount(context, ordered[0]) }.getOrDefault(0)
            }
            if (probed > 0) {
                resolvedTotalPages = probed
                if (!useCustomRange) toPageText = probed.toString()
            }
        }
    }

    val (validatedRange, isRangeValid) = remember(ordered.size, useCustomRange, fromPageText, toPageText, resolvedTotalPages) {
        if (ordered.size == 1) {
            parseValidatedPageRange(useCustomRange, fromPageText, toPageText, resolvedTotalPages)
        } else {
            null to true
        }
    }

    var cacheProbe by remember { mutableStateOf<DocumentMarkdownExtractor.CacheProbeSummary?>(null) }

    LaunchedEffect(ordered.toList(), mode, hasVisionApi, validatedRange) {
        cacheProbe = withContext(Dispatchers.IO) {
            runCatching {
                DocumentMarkdownExtractor.probeCachedPages(
                    context = context,
                    sources = ordered.toList(),
                    mode = mode,
                    hasVisionApi = hasVisionApi,
                    pageRange = validatedRange,
                )
            }.getOrNull()
        }
    }

    val title = if (ordered.size <= 1) {
        stringResource(R.string.md_export_title)
    } else {
        stringResource(R.string.md_merge_title, ordered.size)
    }

    SheetDialog(
        title = title,
        onDismiss = onDismiss,
        width = 440.dp,
        gap = 10.dp,
        foot = {
            DialogButtons {
                DialogButton(stringResource(R.string.cancel), onClick = onDismiss)
                DialogButton(
                    label = stringResource(R.string.md_start_export),
                    kind = ButtonKind.CONFIRM,
                    enabled = isRangeValid,
                    onClick = { onStart(ordered.toList(), mode, validatedRange) },
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // File list (with ↑/↓ reorder when multiple files are selected)
            if (ordered.size == 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.surface.toComposeColor())
                        .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(XnotesIcons.file, null, tint = palette.accent.toComposeColor(), modifier = Modifier.size(16.dp))
                    Text(
                        text = ordered[0].name,
                        color = palette.text.toComposeColor(),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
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
                Text(
                    text = stringResource(R.string.md_export_order_hint),
                    color = palette.textDim.toComposeColor(),
                    fontSize = 12.sp,
                )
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
                                .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "${idx + 1}.",
                                color = palette.accent.toComposeColor(),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.width(24.dp),
                            )
                            Text(
                                text = spec.name,
                                color = palette.text.toComposeColor(),
                                fontSize = 12.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = {
                                    if (idx > 0) {
                                        val tmp = ordered[idx]
                                        ordered[idx] = ordered[idx - 1]
                                        ordered[idx - 1] = tmp
                                    }
                                },
                                enabled = idx > 0,
                                modifier = Modifier.size(30.dp),
                            ) {
                                Icon(
                                    XnotesIcons.arrowUp,
                                    stringResource(R.string.pref_ai_move_up),
                                    tint = (if (idx > 0) palette.text else palette.border).toComposeColor(),
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                            IconButton(
                                onClick = {
                                    if (idx < ordered.lastIndex) {
                                        val tmp = ordered[idx]
                                        ordered[idx] = ordered[idx + 1]
                                        ordered[idx + 1] = tmp
                                    }
                                },
                                enabled = idx < ordered.lastIndex,
                                modifier = Modifier.size(30.dp),
                            ) {
                                Icon(
                                    XnotesIcons.arrowDown,
                                    stringResource(R.string.pref_ai_move_down),
                                    tint = (if (idx < ordered.lastIndex) palette.text else palette.border).toComposeColor(),
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Extraction Mode selector
            Text(
                text = stringResource(R.string.md_mode_title),
                color = palette.text.toComposeColor(),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            ExtractionModeOption(
                selected = mode == ExtractionMode.FAST_LOCAL,
                title = stringResource(R.string.md_mode_fast_title),
                description = stringResource(R.string.md_mode_fast_desc),
                onClick = { mode = ExtractionMode.FAST_LOCAL },
            )
            ExtractionModeOption(
                selected = mode == ExtractionMode.SMART_HYBRID,
                title = stringResource(R.string.md_mode_hybrid_title),
                description = stringResource(R.string.md_mode_hybrid_desc),
                onClick = { mode = ExtractionMode.SMART_HYBRID },
            )
            ExtractionModeOption(
                selected = mode == ExtractionMode.FULL_WITH_HANDWRITING,
                title = stringResource(R.string.md_mode_full_title),
                description = stringResource(R.string.md_mode_full_desc),
                onClick = { mode = ExtractionMode.FULL_WITH_HANDWRITING },
            )

            // Cache probe badge
            val probe = cacheProbe
            if (probe != null && probe.cachedPages > 0) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.accent.toComposeColor().copy(alpha = 0.10f))
                        .border(1.dp, palette.accent.toComposeColor().copy(alpha = 0.35f), MaterialTheme.shapes.small)
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(XnotesIcons.check, null, tint = palette.accent.toComposeColor(), modifier = Modifier.size(15.dp))
                    Text(
                        text = if (probe.knownTotalPages > 0) {
                            stringResource(R.string.md_cache_probe_hit, probe.cachedPages, probe.knownTotalPages)
                        } else {
                            stringResource(R.string.md_cache_probe_partial, probe.cachedPages)
                        },
                        color = palette.text.toComposeColor(),
                        fontSize = 12.sp,
                    )
                }
            }

            // Missing Vision API notice when a Vision mode is picked
            if (mode != ExtractionMode.FAST_LOCAL && !hasVisionApi) {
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
                        text = stringResource(R.string.md_no_vision_warn),
                        color = palette.textDim.toComposeColor(),
                        fontSize = 12.sp,
                    )
                    TextButton(onClick = { onDismiss(); onOpenAiSettings() }) {
                        Text(stringResource(R.string.ai_open_settings), color = palette.accent.toComposeColor(), fontSize = 12.5.sp)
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

@Composable
internal fun ExtractionModeOption(
    selected: Boolean,
    title: String,
    description: String,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val borderColor = if (selected) palette.accent.toComposeColor() else palette.border.toComposeColor()
    val bgColor = if (selected) palette.accent.toComposeColor().copy(alpha = 0.08f) else palette.surface.toComposeColor()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(bgColor)
            .border(if (selected) 1.5.dp else 1.dp, borderColor, MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(selected = selected, onClick = onClick, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                color = palette.text.toComposeColor(),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = description,
                color = palette.textDim.toComposeColor(),
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
            )
        }
    }
}

/**
 * Live progress dialog observing [AiStudyJobManager.AiJobState.Running].
 * Supports hiding to run in background (surviving rotation/navigation) and instant cancellation
 * while preserving already-cached pages.
 */
@Composable
internal fun AiStudyJobProgressDialog(
    state: AiStudyJobManager.AiJobState.Running,
    onHide: () -> Unit,
    onCancel: () -> Unit,
) {
    val palette = LocalPalette.current
    SheetDialog(
        title = state.title,
        onDismiss = onHide,
        width = 380.dp,
        gap = 10.dp,
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = false),
        foot = {
            DialogButtons {
                DialogButton(stringResource(R.string.md_job_hide), onClick = onHide)
                DialogButton(
                    label = stringResource(if (state.cancelling) R.string.md_job_cancelling else R.string.md_job_cancel),
                    kind = ButtonKind.DISCARD,
                    enabled = !state.cancelling,
                    onClick = onCancel,
                )
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(XnotesIcons.sparkles, null, tint = palette.accent.toComposeColor(), modifier = Modifier.size(16.dp))
                Text(
                    text = state.phase,
                    color = palette.text.toComposeColor(),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (state.detail.isNotBlank()) {
                Text(
                    text = state.detail,
                    color = palette.textDim.toComposeColor(),
                    fontSize = 12.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (state.total > 0) {
                LinearProgressIndicator(
                    progress = { (state.processed.toFloat() / state.total.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = palette.accent.toComposeColor(),
                    trackColor = palette.border.toComposeColor(),
                )
                Text(
                    text = "${state.processed} / ${state.total}",
                    color = palette.textDim.toComposeColor(),
                    fontSize = 11.5.sp,
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = palette.accent.toComposeColor(),
                    trackColor = palette.border.toComposeColor(),
                )
            }
            if (state.cachedPages > 0 || state.visionPages > 0) {
                Text(
                    text = stringResource(R.string.md_job_counters, state.cachedPages, state.visionPages),
                    color = palette.textDim.toComposeColor(),
                    fontSize = 11.5.sp,
                )
            }
        }
    }
}

/**
 * Full-screen transparent overlay hosting a freely draggable, edge-snapping AI status pill (Item 26).
 *
 * - Clamps coordinates strictly inside screen bounds + safe margins on drag AND automatically on
 *   screen rotation via normalized saved fractions (`fracX`, `fracY`).
 * - Snaps gently to the nearest horizontal edge when released so it never blocks toolbar buttons.
 * - Cleanly distinguishes drag gestures from taps via [onGuardTap].
 */
@Composable
internal fun DraggableAiPillHost(
    savedFracX: Float,
    savedFracY: Float,
    onPositionChange: (fracX: Float, fracY: Float) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (isTapAllowed: () -> Boolean) -> Unit,
) {
    val density = LocalDensity.current

    var pillSize by remember { mutableStateOf(IntSize.Zero) }
    var isDragging by remember { mutableStateOf(false) }
    var dragX by remember { mutableFloatStateOf(0f) }
    var dragY by remember { mutableFloatStateOf(0f) }
    var lastDragEndMs by remember { mutableLongStateOf(0L) }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val edgePadPx = with(density) { 12.dp.toPx() }
        val topSafePx = with(density) { 56.dp.toPx() }
        val bottomSafePx = with(density) { 20.dp.toPx() }
        val maxW = constraints.maxWidth.toFloat()
        val maxH = constraints.maxHeight.toFloat()

        val minX = edgePadPx
        val maxX = (maxW - pillSize.width - edgePadPx).coerceAtLeast(minX)
        val minY = topSafePx.coerceAtMost((maxH - pillSize.height - edgePadPx).coerceAtLeast(edgePadPx))
        val maxY = (maxH - pillSize.height - bottomSafePx).coerceAtLeast(minY)

        val targetX = if (isDragging) {
            dragX.coerceIn(minX, maxX)
        } else {
            (minX + savedFracX.coerceIn(0f, 1f) * (maxX - minX)).coerceIn(minX, maxX)
        }
        val targetY = if (isDragging) {
            dragY.coerceIn(minY, maxY)
        } else {
            (minY + savedFracY.coerceIn(0f, 1f) * (maxY - minY)).coerceIn(minY, maxY)
        }

        val animX by animateFloatAsState(
            targetValue = targetX,
            animationSpec = spring(stiffness = if (isDragging) Spring.StiffnessHigh else Spring.StiffnessMediumLow),
            label = "aiPillX",
        )
        val animY by animateFloatAsState(
            targetValue = targetY,
            animationSpec = spring(stiffness = if (isDragging) Spring.StiffnessHigh else Spring.StiffnessMediumLow),
            label = "aiPillY",
        )

        val displayX = if (isDragging) targetX else animX
        val displayY = if (isDragging) targetY else animY

        val curMinX by rememberUpdatedState(minX)
        val curMaxX by rememberUpdatedState(maxX)
        val curMinY by rememberUpdatedState(minY)
        val curMaxY by rememberUpdatedState(maxY)
        val curMaxW by rememberUpdatedState(maxW)
        val curPillSize by rememberUpdatedState(pillSize)
        val curDisplayX by rememberUpdatedState(displayX)
        val curDisplayY by rememberUpdatedState(displayY)
        val curOnPositionChange by rememberUpdatedState(onPositionChange)

        Box(
            modifier = Modifier
                .offset { IntOffset(displayX.roundToInt(), displayY.roundToInt()) }
                .onSizeChanged { pillSize = it }
                .pointerInput(Unit) {
                    try {
                        detectDragGestures(
                            onDragStart = {
                                dragX = curDisplayX.coerceIn(curMinX, curMaxX)
                                dragY = curDisplayY.coerceIn(curMinY, curMaxY)
                                isDragging = true
                            },
                            onDragEnd = {
                                val centerX = dragX + curPillSize.width * 0.5f
                                val snappedFracX = if (centerX < curMaxW * 0.5f) 0f else 1f
                                val spanY = (curMaxY - curMinY).coerceAtLeast(1f)
                                curOnPositionChange(snappedFracX, ((dragY - curMinY) / spanY).coerceIn(0f, 1f))
                                isDragging = false
                                lastDragEndMs = android.os.SystemClock.uptimeMillis()
                            },
                            onDragCancel = {
                                val spanY = (curMaxY - curMinY).coerceAtLeast(1f)
                                val spanX = (curMaxX - curMinX).coerceAtLeast(1f)
                                curOnPositionChange(
                                    ((dragX - curMinX) / spanX).coerceIn(0f, 1f),
                                    ((dragY - curMinY) / spanY).coerceIn(0f, 1f),
                                )
                                isDragging = false
                                lastDragEndMs = android.os.SystemClock.uptimeMillis()
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                dragX = (dragX + dragAmount.x).coerceIn(curMinX, curMaxX)
                                dragY = (dragY + dragAmount.y).coerceIn(curMinY, curMaxY)
                            },
                        )
                    } finally {
                        isDragging = false
                    }
                },
        ) {
            content {
                !isDragging && (android.os.SystemClock.uptimeMillis() - lastDragEndMs > 180L)
            }
        }
    }
}

/** Floating status pill shown while an AI study job runs in the background (Item 26: draggable + quick cancel). */
@Composable
internal fun AiStudyBackgroundPill(
    state: AiStudyJobManager.AiJobState.Running,
    onClick: () -> Unit,
    onRequestCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalPalette.current
    Row(
        modifier = modifier
            .shadow(4.dp, CircleShape)
            .clip(CircleShape)
            .background(palette.menuBg.toComposeColor().copy(alpha = 0.94f))
            .border(1.dp, palette.accent.toComposeColor(), CircleShape)
            .padding(start = 11.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .clickable(onClick = onClick)
                .padding(horizontal = 2.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = palette.accent.toComposeColor(),
            )
            Text(
                text = when {
                    state.cancelling -> stringResource(R.string.md_job_cancelling)
                    state.total > 0 -> "${state.phase} (${state.processed}/${state.total})"
                    else -> stringResource(R.string.md_job_running_pill)
                },
                color = palette.text.toComposeColor(),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(palette.danger.toComposeColor().copy(alpha = 0.14f))
                .clickable(enabled = !state.cancelling, onClick = onRequestCancel),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = XnotesIcons.close,
                contentDescription = stringResource(R.string.ai_pill_cancel_cd),
                tint = if (state.cancelling) palette.border.toComposeColor() else palette.danger.toComposeColor(),
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

/** Confirmation dialog opened when tapping the quick `✕` cancel button on [AiStudyBackgroundPill]. */
@Composable
internal fun AiPillCancelConfirmDialog(
    onConfirmCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    SheetDialog(
        title = stringResource(R.string.ai_pill_cancel_confirm_title),
        onDismiss = onDismiss,
        width = 340.dp,
        text = stringResource(R.string.ai_pill_cancel_confirm_body),
        foot = {
            DialogButtons {
                DialogButton(stringResource(R.string.cancel), onClick = onDismiss)
                DialogButton(
                    label = stringResource(R.string.md_job_cancel),
                    kind = ButtonKind.DISCARD,
                    onClick = onConfirmCancel,
                )
            }
        },
    )
}

/** Floating pill shown when a completed AI Study or Markdown export was minimized or finished in background. */
@Composable
internal fun AiStudyResultReadyPill(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalPalette.current
    Row(
        modifier = modifier
            .shadow(4.dp, CircleShape)
            .clip(CircleShape)
            .background(palette.menuBg.toComposeColor().copy(alpha = 0.94f))
            .border(1.5.dp, palette.accent.toComposeColor(), CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(
            imageVector = XnotesIcons.sparkles,
            contentDescription = null,
            tint = palette.accent.toComposeColor(),
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = title.ifBlank { stringResource(R.string.study_result_ready_pill) },
            color = palette.text.toComposeColor(),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Result dialog shown after Markdown extraction completes.
 *
 * Provides Share `.md`, Save Copy (outside workspace), Copy (with 150 KB `TransactionTooLargeException`
 * safety guard), and a direct CTA to generate an AI study result with a selected native visual style.
 */
@Composable
internal fun MarkdownResultDialog(
    report: ExtractionReport,
    onShare: (File, String) -> Unit,
    onSaveCopy: (File, String) -> Unit,
    onNotify: (String) -> Unit,
    onGenerateStudy: ((VisualStyle) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val palette = LocalPalette.current
    var preview by remember(report.outputFile) { mutableStateOf<String?>(null) }
    var visualStyle by remember(report.outputFile) { mutableStateOf(VisualStyle.AUTO) }

    LaunchedEffect(report.outputFile) {
        preview = withContext(Dispatchers.IO) { readPreviewHead(report.outputFile, PREVIEW_MAX_BYTES) }
    }

    val sizeLabel = remember(report.outputBytes) { formatByteSize(report.outputBytes) }

    SheetDialog(
        title = stringResource(R.string.md_result_title),
        onDismiss = onDismiss,
        width = 460.dp,
        gap = 10.dp,
        foot = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (onGenerateStudy != null) {
                    Text(
                        text = stringResource(R.string.study_visual_style),
                        color = palette.textDim.toComposeColor(),
                        fontSize = 11.5.sp,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        StudyChoiceChip(stringResource(R.string.study_visual_auto), visualStyle == VisualStyle.AUTO) { visualStyle = VisualStyle.AUTO }
                        StudyChoiceChip(stringResource(R.string.study_visual_mind_map), visualStyle == VisualStyle.MIND_MAP) { visualStyle = VisualStyle.MIND_MAP }
                        StudyChoiceChip(stringResource(R.string.study_visual_flowchart), visualStyle == VisualStyle.FLOWCHART) { visualStyle = VisualStyle.FLOWCHART }
                        StudyChoiceChip(stringResource(R.string.study_visual_timeline), visualStyle == VisualStyle.TIMELINE) { visualStyle = VisualStyle.TIMELINE }
                        StudyChoiceChip(stringResource(R.string.study_visual_comparison), visualStyle == VisualStyle.COMPARISON_BOARD) { visualStyle = VisualStyle.COMPARISON_BOARD }
                    }
                    SheetButton(
                        label = stringResource(R.string.md_result_generate_study),
                        modifier = Modifier.fillMaxWidth(),
                        kind = ButtonKind.CONFIRM,
                        onClick = { onGenerateStudy(visualStyle) },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SheetButton(
                        label = stringResource(R.string.md_result_share),
                        modifier = Modifier.weight(1f),
                        kind = ButtonKind.CHOICE,
                        onClick = { onShare(report.outputFile, report.title) },
                    )
                    SheetButton(
                        label = stringResource(R.string.md_result_save_copy),
                        modifier = Modifier.weight(1f),
                        kind = ButtonKind.CHOICE,
                        onClick = { onSaveCopy(report.outputFile, report.title) },
                    )
                    SheetButton(
                        label = stringResource(R.string.md_result_copy),
                        modifier = Modifier.weight(0.8f),
                        kind = ButtonKind.CHOICE,
                        onClick = {
                            if (report.outputBytes > MAX_CLIPBOARD_BYTES) {
                                onNotify(context.getString(R.string.md_result_copy_too_large, sizeLabel))
                            } else {
                                val copied = runCatching {
                                    val text = report.outputFile.readText(Charsets.UTF_8)
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText(report.title, text))
                                    true
                                }.getOrDefault(false)
                                if (copied) onNotify(context.getString(R.string.md_result_copied))
                            }
                        },
                    )
                }
                SheetButton(
                    label = stringResource(R.string.done),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onDismiss,
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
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
                    text = report.title,
                    color = palette.text.toComposeColor(),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.md_result_stats, report.filesProcessed, report.totalPages, sizeLabel),
                    color = palette.textDim.toComposeColor(),
                    fontSize = 12.sp,
                )
                if (report.cachedPageHits > 0 || report.visionPagesUsed > 0) {
                    Text(
                        text = stringResource(R.string.md_result_cache_stats, report.cachedPageHits, report.visionPagesUsed),
                        color = palette.accent.toComposeColor(),
                        fontSize = 11.5.sp,
                    )
                }
            }

            report.visionWarning?.let { warn ->
                Text(
                    text = warn,
                    color = palette.textDim.toComposeColor(),
                    fontSize = 12.sp,
                )
            }

            if (report.skippedFiles.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.surface.toComposeColor())
                        .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = stringResource(R.string.md_result_skipped_title),
                        color = palette.text.toComposeColor(),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    report.skippedFiles.forEach { sf ->
                        Text(
                            text = "• ${sf.name}: ${sf.reason}",
                            color = palette.textDim.toComposeColor(),
                            fontSize = 11.5.sp,
                        )
                    }
                }
            }

            Text(
                text = stringResource(R.string.md_result_preview_title),
                color = palette.text.toComposeColor(),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.small)
                    .background(palette.surface.toComposeColor())
                    .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                    .padding(10.dp),
            ) {
                Text(
                    text = preview ?: "…",
                    color = palette.text.toComposeColor(),
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = 16.sp,
                )
            }
        }
    }
}

private fun readPreviewHead(file: File, maxBytes: Int): String = runCatching {
    if (!file.exists()) return@runCatching ""
    val buf = ByteArray(maxBytes)
    val n = FileInputStream(file).use { it.read(buf) }
    if (n <= 0) return@runCatching ""
    val text = String(buf, 0, n, Charsets.UTF_8)
    if (file.length() > n) "$text\n\n… (${formatByteSize(file.length())} total)" else text
}.getOrDefault("")
