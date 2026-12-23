package com.xnotes.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xnotes.R
import com.xnotes.core.util.DocumentKind
import com.xnotes.platform.AiClient
import com.xnotes.platform.AiErrorClassifier
import com.xnotes.platform.AiErrorKind
import com.xnotes.platform.AiFolderOrganizer
import com.xnotes.platform.AiMarkdownCache
import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiExecutionMode
import com.xnotes.settings.AiModelSuggestion
import com.xnotes.settings.AiProviderPreset
import com.xnotes.settings.AiRoleHint
import com.xnotes.settings.Preferences
import com.xnotes.ui.icons.XnotesIcons
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID

/**
 * Preview & Confirmation dialog shown before AI Folder Auto-Organize creates any folders or
 * moves any files on disk.
 */
@Composable
internal fun AiOrganizePreviewDialog(
    plan: AiFolderOrganizer.OrganizePlan,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalPalette.current
    SheetDialog(
        title = stringResource(R.string.ai_preview_title),
        onDismiss = onDismiss,
        width = 420.dp,
        text = stringResource(R.string.ai_preview_summary, plan.providerSummary),
        gap = 10.dp,
        foot = {
            if (plan.groups.isEmpty()) {
                SheetButton(stringResource(R.string.done), Modifier.fillMaxWidth()) { onDismiss() }
            } else {
                ConfirmButtons(
                    confirm = stringResource(R.string.ai_preview_confirm),
                    onCancel = onDismiss,
                    onConfirm = onConfirm,
                )
            }
        },
    ) {
        if (plan.groups.isEmpty()) {
            Text(
                text = stringResource(R.string.ai_preview_empty),
                color = palette.textDim.toComposeColor(),
                fontSize = 13.sp,
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                plan.groups.forEach { group ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(palette.surface.toComposeColor())
                            .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = XnotesIcons.folder,
                                contentDescription = null,
                                tint = palette.accent.toComposeColor(),
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = group.folderName,
                                color = palette.text.toComposeColor(),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = if (group.folderAlreadyExists) "${group.files.size} • existing" else "${group.files.size} • new",
                                color = palette.textDim.toComposeColor(),
                                fontSize = 11.sp,
                            )
                        }
                        group.files.forEach { entry ->
                            Row(
                                modifier = Modifier.padding(start = 20.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                val icon = when (DocumentKind.ofName(entry.name)) {
                                    DocumentKind.PDF -> XnotesIcons.pdf
                                    DocumentKind.DOCX -> XnotesIcons.word
                                    DocumentKind.MARKDOWN -> XnotesIcons.markdown
                                    DocumentKind.CANVAS -> XnotesIcons.canvas
                                    else -> XnotesIcons.file
                                }
                                Icon(icon, null, tint = palette.textDim.toComposeColor(), modifier = Modifier.size(13.dp))
                                Text(
                                    text = entry.name,
                                    color = palette.text.toComposeColor().copy(alpha = 0.88f),
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Shown when the user taps "Auto-Organize" with no API keys configured: guides them to Settings
 * or lets them run the lightweight offline filename-based grouper immediately.
 */
@Composable
internal fun AiNoApiDialog(
    onOpenSettings: () -> Unit,
    onOfflineFallback: () -> Unit,
    onDismiss: () -> Unit,
) {
    SheetDialog(
        title = stringResource(R.string.ai_no_api_title),
        onDismiss = onDismiss,
        width = 360.dp,
        text = stringResource(R.string.ai_no_api_body),
        gap = 8.dp,
        foot = {
            SheetButton(stringResource(R.string.cancel), Modifier.fillMaxWidth()) { onDismiss() }
        },
    ) {
        DialogChoice(
            title = stringResource(R.string.ai_open_settings),
            detail = "Configure Gemini, Groq, OpenRouter, DeepSeek, or Custom API keys.",
        ) {
            onOpenSettings()
        }
        DialogChoice(
            title = stringResource(R.string.ai_offline_fallback),
            detail = "Group lectures, sheets, chapters, and labs by filename without internet.",
        ) {
            onOfflineFallback()
        }
    }
}

/**
 * Settings section inside PreferencesPane for managing local BYOK AI API configurations
 * and execution mode (Primary + Auto-Fallback vs 2-Model Review).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AiPreferencesSection(
    prefs: Preferences,
    onUpdate: (Preferences) -> Unit,
    onNotice: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()
    var editingConfig by remember { mutableStateOf<AiApiConfig?>(null) }
    var duplicatingConfig by remember { mutableStateOf<Pair<Int, AiApiConfig>?>(null) }
    var addingNew by remember { mutableStateOf(false) }
    var recommendedPreview by remember { mutableStateOf<List<AiApiConfig>?>(null) }
    val testStates = remember { mutableStateMapOf<String, ProviderTestState>() }
    val singleTestJobs = remember { mutableMapOf<String, Job>() }
    var testAllJob by remember { mutableStateOf<Job?>(null) }
    var testAllTotal by remember { mutableIntStateOf(0) }
    var testAllDone by remember { mutableIntStateOf(0) }
    var testAllSummary by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    val testAllRunning = testAllJob?.isActive == true

    fun cancelSingleTest(configId: String) {
        singleTestJobs.remove(configId)?.cancel()
        if (testStates[configId] is ProviderTestState.Testing) {
            testStates.remove(configId)
        }
    }

    fun cancelTestAll(clearSummary: Boolean = true) {
        val job = testAllJob
        testAllJob = null
        job?.cancel()
        if (clearSummary) {
            testAllSummary = null
            testAllDone = 0
            testAllTotal = 0
        }
        val testingIds = testStates.entries.filter { it.value is ProviderTestState.Testing }.map { it.key }
        testingIds.forEach { testStates.remove(it) }
    }

    fun cancelAllTests(clearAllStates: Boolean = false) {
        cancelTestAll(clearSummary = true)
        singleTestJobs.values.toList().forEach { it.cancel() }
        singleTestJobs.clear()
        AiClient.abortActiveRequest()
        if (clearAllStates) {
            testStates.clear()
        } else {
            val testingIds = testStates.entries.filter { it.value is ProviderTestState.Testing }.map { it.key }
            testingIds.forEach { testStates.remove(it) }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            cancelAllTests()
        }
    }
    var cacheTick by remember { mutableIntStateOf(0) }
    val cacheStats = remember(cacheTick) {
        runCatching { AiMarkdownCache.get(context).stats() }
            .getOrDefault(AiMarkdownCache.CacheStats(0, 0, 0L))
    }

    Text(
        text = stringResource(R.string.pref_ai_section),
        color = palette.text.toComposeColor(),
        fontWeight = FontWeight.Bold,
        fontSize = 15.sp,
    )
    Text(
        text = stringResource(R.string.pref_ai_help),
        color = palette.textDim.toComposeColor(),
        fontSize = 12.sp,
    )

    // Execution Mode selector
    Text(
        text = stringResource(R.string.pref_ai_mode),
        color = palette.accent.toComposeColor(),
        fontSize = 13.sp,
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AiModeChip(
            label = stringResource(R.string.pref_ai_mode_fallback),
            selected = prefs.aiExecutionMode == AiExecutionMode.FALLBACK,
        ) {
            onUpdate(prefs.copy(aiExecutionMode = AiExecutionMode.FALLBACK))
        }
        AiModeChip(
            label = stringResource(R.string.pref_ai_mode_review),
            selected = prefs.aiExecutionMode == AiExecutionMode.TWO_MODEL_REVIEW,
        ) {
            onUpdate(prefs.copy(aiExecutionMode = AiExecutionMode.TWO_MODEL_REVIEW))
        }
    }
    Text(
        text = stringResource(
            if (prefs.aiExecutionMode == AiExecutionMode.FALLBACK) R.string.pref_ai_mode_fallback_desc
            else R.string.pref_ai_mode_review_desc,
        ),
        color = palette.textDim.toComposeColor(),
        fontSize = 12.sp,
    )

    // Configured APIs list
    if (prefs.aiApiConfigs.isEmpty()) {
        Text(
            text = stringResource(R.string.pref_ai_empty_list),
            color = palette.textDim.toComposeColor(),
            fontSize = 13.sp,
        )
    } else {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            prefs.aiApiConfigs.forEachIndexed { idx, cfg ->
                val testState = testStates[cfg.id]
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.surface.toComposeColor())
                        .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(palette.selectionBackground.toComposeColor()),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "${idx + 1}",
                                color = palette.selectionForeground.toComposeColor(),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "${cfg.name} · ${cfg.preset.displayName}",
                                color = palette.text.toComposeColor(),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val roleTag = when (cfg.roleHint) {
                                AiRoleHint.FAST -> " · ${stringResource(R.string.pref_ai_role_badge_fast)}"
                                AiRoleHint.HEAVY -> " · ${stringResource(R.string.pref_ai_role_badge_heavy)}"
                                AiRoleHint.ANY -> ""
                            }
                            Text(
                                text = "${cfg.model} · ${cfg.maskedKey()}${if (cfg.supportsVision) " · Vision" else ""}$roleTag",
                                color = palette.textDim.toComposeColor(),
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (idx > 0) {
                            IconButton(
                                onClick = {
                                    val next = prefs.aiApiConfigs.toMutableList()
                                    val item = next.removeAt(idx)
                                    next.add(idx - 1, item)
                                    onUpdate(prefs.copy(aiApiConfigs = next))
                                },
                                modifier = Modifier.size(30.dp),
                            ) {
                                Icon(XnotesIcons.chevronUp, stringResource(R.string.pref_ai_move_up), tint = palette.textDim.toComposeColor(), modifier = Modifier.size(16.dp))
                            }
                        }
                        if (idx < prefs.aiApiConfigs.lastIndex) {
                            IconButton(
                                onClick = {
                                    val next = prefs.aiApiConfigs.toMutableList()
                                    val item = next.removeAt(idx)
                                    next.add(idx + 1, item)
                                    onUpdate(prefs.copy(aiApiConfigs = next))
                                },
                                modifier = Modifier.size(30.dp),
                            ) {
                                Icon(XnotesIcons.chevronDown, stringResource(R.string.pref_ai_move_down), tint = palette.textDim.toComposeColor(), modifier = Modifier.size(16.dp))
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Box(Modifier.weight(1f)) {
                            when (testState) {
                                is ProviderTestState.Testing -> Text(
                                    text = stringResource(R.string.pref_ai_testing),
                                    color = palette.textDim.toComposeColor(),
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                )
                                is ProviderTestState.Ok -> Text(
                                    text = stringResource(R.string.pref_ai_test_ok, testState.latencyMs),
                                    color = palette.accent.toComposeColor(),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                is ProviderTestState.Error -> Text(
                                    text = stringResource(R.string.pref_ai_test_fail, testState.detail),
                                    color = palette.danger.toComposeColor(),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                null -> Unit
                            }
                        }

                        val testing = testState is ProviderTestState.Testing
                        TextButton(
                            enabled = !testing && !testAllRunning && cfg.isUsable,
                            onClick = {
                                cancelSingleTest(cfg.id)
                                testStates[cfg.id] = ProviderTestState.Testing
                                lateinit var currentJob: Job
                                currentJob = scope.launch {
                                    try {
                                        val resultState = testSingleConfig(cfg) { !isActive }
                                        if (isActive && singleTestJobs[cfg.id] === currentJob) {
                                            testStates[cfg.id] = resultState
                                        }
                                    } catch (_: CancellationException) {
                                        if (singleTestJobs[cfg.id] === currentJob && testStates[cfg.id] is ProviderTestState.Testing) {
                                            testStates.remove(cfg.id)
                                        }
                                    } finally {
                                        if (singleTestJobs[cfg.id] === currentJob) {
                                            singleTestJobs.remove(cfg.id)
                                        }
                                    }
                                }
                                singleTestJobs[cfg.id] = currentJob
                            },
                            modifier = Modifier.height(30.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.pref_ai_test_btn),
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }

                        IconButton(
                            onClick = {
                                duplicatingConfig = idx to cfg.copy(id = UUID.randomUUID().toString())
                            },
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(XnotesIcons.duplicate, stringResource(R.string.pref_ai_duplicate_api), tint = palette.text.toComposeColor(), modifier = Modifier.size(16.dp))
                        }
                        IconButton(
                            onClick = { editingConfig = cfg },
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(XnotesIcons.edit, stringResource(R.string.pref_ai_edit_api), tint = palette.text.toComposeColor(), modifier = Modifier.size(16.dp))
                        }
                        IconButton(
                            onClick = {
                                cancelAllTests()
                                testStates.remove(cfg.id)
                                onUpdate(prefs.copy(aiApiConfigs = prefs.aiApiConfigs.filterNot { it.id == cfg.id }))
                            },
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(XnotesIcons.trash, stringResource(R.string.delete), tint = palette.danger.toComposeColor(), modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
    }

    val usableForTest = remember(prefs.aiApiConfigs) { prefs.aiApiConfigs.filter { it.isUsable } }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TextButton(onClick = { addingNew = true }) {
            Icon(XnotesIcons.plus, null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.pref_ai_add_api), fontSize = 13.sp)
        }
        if (usableForTest.isNotEmpty()) {
            if (testAllRunning) {
                TextButton(
                    onClick = {
                        cancelTestAll(clearSummary = true)
                        AiClient.abortActiveRequest()
                    },
                ) {
                    Icon(XnotesIcons.close, null, tint = palette.danger.toComposeColor(), modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.pref_ai_test_all_cancel),
                        color = palette.danger.toComposeColor(),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            } else {
                TextButton(
                    onClick = {
                        val targets = prefs.aiApiConfigs.filter { it.isUsable }
                        if (targets.isEmpty()) return@TextButton
                        cancelAllTests()
                        testAllTotal = targets.size
                        testAllDone = 0
                        testAllSummary = null
                        targets.forEach { testStates[it.id] = ProviderTestState.Testing }
                        lateinit var currentJob: Job
                        currentJob = scope.launch {
                            val sem = Semaphore(2)
                            var okCount = 0
                            var failCount = 0
                            try {
                                coroutineScope {
                                    targets.map { cfg ->
                                        async {
                                            sem.withPermit {
                                                val resState = testSingleConfig(cfg) { !isActive }
                                                if (isActive && testAllJob === currentJob) {
                                                    testStates[cfg.id] = resState
                                                    if (resState is ProviderTestState.Ok) okCount++ else failCount++
                                                    testAllDone++
                                                    testAllSummary = okCount to failCount
                                                }
                                            }
                                        }
                                    }.awaitAll()
                                }
                            } catch (_: CancellationException) {
                                if (testAllJob === currentJob) {
                                    testAllSummary = null
                                    targets.forEach { cfg ->
                                        if (testStates[cfg.id] is ProviderTestState.Testing) {
                                            testStates.remove(cfg.id)
                                        }
                                    }
                                }
                            } finally {
                                if (testAllJob === currentJob) {
                                    testAllJob = null
                                }
                            }
                        }
                        testAllJob = currentJob
                    },
                ) {
                    Icon(XnotesIcons.check, null, tint = palette.accent.toComposeColor(), modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.pref_ai_test_all_btn),
                        color = palette.accent.toComposeColor(),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        val canApplyRecommended = AiApiConfig.hasRecommendedSeedKeys(prefs.aiApiConfigs)
        TextButton(
            onClick = {
                if (!canApplyRecommended) {
                    onNotice(context.getString(R.string.pref_ai_recommended_need_keys))
                } else {
                    recommendedPreview = AiApiConfig.buildRecommendedList(prefs.aiApiConfigs)
                }
            },
        ) {
            Icon(XnotesIcons.sparkles, null, tint = palette.accent.toComposeColor(), modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.pref_ai_apply_recommended),
                color = if (canApplyRecommended) palette.accent.toComposeColor() else palette.textDim.toComposeColor(),
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }

    if (testAllRunning || testAllSummary != null) {
        val summaryText = buildString {
            if (testAllRunning) {
                append(stringResource(R.string.pref_ai_test_all_progress, testAllDone, testAllTotal))
                testAllSummary?.let { (ok, fail) ->
                    append(" · ")
                    append(stringResource(R.string.pref_ai_test_all_summary, ok, fail))
                }
            } else {
                testAllSummary?.let { (ok, fail) ->
                    append(stringResource(R.string.pref_ai_test_all_summary, ok, fail))
                }
            }
        }
        if (summaryText.isNotEmpty()) {
            val hasFail = (testAllSummary?.second ?: 0) > 0
            Text(
                text = summaryText,
                color = if (!testAllRunning && hasFail) palette.danger.toComposeColor() else palette.accent.toComposeColor(),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(MaterialTheme.shapes.small)
                    .background(palette.surface.toComposeColor())
                    .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }

    // Isolated AI Markdown cache info & Clear AI Cache button
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(palette.surface.toComposeColor())
            .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.pref_ai_cache_title),
                color = palette.text.toComposeColor(),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            val mb = String.format(Locale.US, "%.1f MB", cacheStats.totalBytes / (1024.0 * 1024.0))
            Text(
                text = stringResource(R.string.pref_ai_cache_stats, cacheStats.docCount, cacheStats.pageCount, mb),
                color = palette.textDim.toComposeColor(),
                fontSize = 11.5.sp,
            )
        }
        TextButton(
            enabled = cacheStats.docCount > 0 || cacheStats.pageCount > 0 || cacheStats.totalBytes > 0L,
            onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        runCatching { AiMarkdownCache.get(context).clearAll() }
                    }
                    cacheTick++
                    onNotice(context.getString(R.string.pref_ai_cache_cleared))
                }
            },
        ) {
            Text(
                text = stringResource(R.string.pref_ai_clear_cache),
                color = palette.danger.toComposeColor(),
                fontSize = 12.sp,
            )
        }
    }

    if (addingNew) {
        AiApiEditDialog(
            initial = null,
            dialogTitle = stringResource(R.string.pref_ai_add_api),
            onSave = { created ->
                addingNew = false
                onUpdate(prefs.copy(aiApiConfigs = prefs.aiApiConfigs + created))
            },
            onDismiss = { addingNew = false },
        )
    }

    duplicatingConfig?.let { (sourceIdx, cloned) ->
        AiApiEditDialog(
            initial = cloned,
            dialogTitle = stringResource(R.string.pref_ai_duplicate_api),
            onSave = { created ->
                duplicatingConfig = null
                val next = prefs.aiApiConfigs.toMutableList()
                val insertAt = (sourceIdx + 1).coerceIn(0, next.size)
                next.add(insertAt, created)
                onUpdate(prefs.copy(aiApiConfigs = next))
            },
            onDismiss = { duplicatingConfig = null },
        )
    }

    editingConfig?.let { current ->
        AiApiEditDialog(
            initial = current,
            dialogTitle = stringResource(R.string.pref_ai_edit_api),
            onSave = { updated ->
                editingConfig = null
                cancelAllTests()
                testStates.remove(updated.id)
                onUpdate(
                    prefs.copy(
                        aiApiConfigs = prefs.aiApiConfigs.map { if (it.id == updated.id) updated else it },
                    ),
                )
            },
            onDismiss = { editingConfig = null },
        )
    }

    recommendedPreview?.let { preview ->
        SheetDialog(
            title = stringResource(R.string.pref_ai_recommended_confirm_title),
            onDismiss = { recommendedPreview = null },
            width = 410.dp,
            text = stringResource(R.string.pref_ai_recommended_confirm_body),
            gap = 8.dp,
            foot = {
                ConfirmButtons(
                    confirm = stringResource(R.string.pref_ai_recommended_confirm_btn),
                    onCancel = { recommendedPreview = null },
                    enabled = preview.isNotEmpty(),
                ) {
                    recommendedPreview = null
                    cancelAllTests(clearAllStates = true)
                    onUpdate(prefs.copy(aiApiConfigs = preview))
                    onNotice(context.getString(R.string.pref_ai_recommended_applied, preview.size))
                }
            },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                preview.forEachIndexed { i, item ->
                    val roleBadge = when (item.roleHint) {
                        AiRoleHint.FAST -> " · ${stringResource(R.string.pref_ai_role_badge_fast)}"
                        AiRoleHint.HEAVY -> " · ${stringResource(R.string.pref_ai_role_badge_heavy)}"
                        AiRoleHint.ANY -> ""
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.extraSmall)
                            .background(palette.surface.toComposeColor())
                            .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.extraSmall)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${i + 1}.",
                            color = palette.accent.toComposeColor(),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "${item.name} · ${item.preset.displayName}",
                                color = palette.text.toComposeColor(),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${item.model}${if (item.supportsVision) " · Vision" else " · Text"}$roleBadge",
                                color = palette.textDim.toComposeColor(),
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Reasoning-safe token budget for provider ping tests (128–256 avoids false BAD_RESPONSE on thinking models). */
internal const val PROVIDER_TEST_MAX_TOKENS = 192
private const val PROVIDER_TEST_READ_TIMEOUT_MS = 30_000

private suspend fun testSingleConfig(
    cfg: AiApiConfig,
    isCancelled: () -> Boolean,
): ProviderTestState {
    val t0 = System.currentTimeMillis()
    val res = withContext(Dispatchers.IO) {
        AiClient.callSingleWithRetry(
            config = cfg,
            systemPrompt = "",
            userPrompt = "Reply OK",
            images = emptyList(),
            temperature = 0.0,
            maxTokens = PROVIDER_TEST_MAX_TOKENS,
            readTimeoutMs = PROVIDER_TEST_READ_TIMEOUT_MS,
            maxRetries = 0,
            cancelled = isCancelled,
        )
    }
    val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
    return if (res.isSuccess) {
        ProviderTestState.Ok(latency)
    } else {
        ProviderTestState.Error(formatProviderTestError(res.exceptionOrNull()))
    }
}

private sealed class ProviderTestState {
    object Testing : ProviderTestState()
    data class Ok(val latencyMs: Long) : ProviderTestState()
    data class Error(val detail: String) : ProviderTestState()
}

private fun formatProviderTestError(t: Throwable?): String {
    val http = generateSequence(t) { it.cause }.filterIsInstance<AiClient.HttpApiException>().firstOrNull()
    if (http != null) {
        val hint = when (http.code) {
            401, 403 -> "Auth"
            404 -> "Model not found"
            429 -> "Rate limit"
            400 -> "Bad request"
            413 -> "Too large"
            in 500..599 -> "Server busy"
            else -> ""
        }
        return if (hint.isNotEmpty()) "${http.code} ($hint)" else "HTTP ${http.code}"
    }
    return when (AiErrorClassifier.classify(t)) {
        AiErrorKind.NETWORK -> "Network / timeout"
        AiErrorKind.AUTH -> "401/403 (Auth)"
        AiErrorKind.MODEL_NOT_FOUND -> "404 (Model not found)"
        AiErrorKind.RATE_LIMIT -> "429 (Rate limit)"
        AiErrorKind.SERVER_BUSY -> "5xx (Server busy)"
        AiErrorKind.BAD_RESPONSE -> "Bad response"
        AiErrorKind.CANCELLED -> "Cancelled"
        else -> t?.message?.take(48) ?: "Failed"
    }
}

@Composable
private fun AiModeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val palette = LocalPalette.current
    Box(
        Modifier
            .clip(MaterialTheme.shapes.small)
            .background(if (selected) palette.selectionBackground.toComposeColor() else palette.surface.toComposeColor())
            .border(1.dp, if (selected) palette.accent.toComposeColor() else palette.border.toComposeColor(), MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            label,
            color = if (selected) palette.selectionForeground.toComposeColor() else palette.text.toComposeColor(),
            fontSize = 12.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AiApiEditDialog(
    initial: AiApiConfig?,
    dialogTitle: String = stringResource(if (initial == null) R.string.pref_ai_add_api else R.string.pref_ai_edit_api),
    onSave: (AiApiConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalPalette.current
    var preset by remember(initial) { mutableStateOf(initial?.preset ?: AiProviderPreset.GEMINI) }
    var name by remember(initial) { mutableStateOf(initial?.name ?: AiProviderPreset.GEMINI.displayName) }
    var baseUrl by remember(initial) { mutableStateOf(initial?.baseUrl ?: AiProviderPreset.GEMINI.defaultBaseUrl) }
    var model by remember(initial) { mutableStateOf(initial?.model ?: AiProviderPreset.GEMINI.defaultModel) }
    var apiKey by remember(initial) { mutableStateOf(initial?.apiKey ?: "") }
    var supportsVision by remember(initial) { mutableStateOf(initial?.supportsVision ?: AiProviderPreset.GEMINI.defaultSupportsVision) }
    var maxContextChars by remember(initial) { mutableIntStateOf(initial?.maxContextChars ?: AiProviderPreset.GEMINI.defaultMaxContextChars) }
    var roleHint by remember(initial) { mutableStateOf(initial?.roleHint ?: AiRoleHint.ANY) }
    var showKey by remember(initial) { mutableStateOf(false) }

    val canSave = baseUrl.isNotBlank() && model.isNotBlank() && apiKey.isNotBlank()
    val suggestions = remember(preset) { preset.suggestedModels() }
    val allDefaultLabels = remember {
        AiProviderPreset.entries.flatMap { p ->
            listOf(p.displayName) + p.suggestedModels().map { it.suggestedLabel }
        }.toSet()
    }

    SheetDialog(
        title = dialogTitle,
        onDismiss = onDismiss,
        width = 420.dp,
        gap = 8.dp,
        foot = {
            ConfirmButtons(
                confirm = stringResource(R.string.save),
                onCancel = onDismiss,
                enabled = canSave,
            ) {
                onSave(
                    AiApiConfig(
                        id = initial?.id ?: UUID.randomUUID().toString(),
                        name = name.trim().ifEmpty { preset.displayName },
                        preset = preset,
                        baseUrl = baseUrl.trim(),
                        model = model.trim(),
                        apiKey = apiKey.trim(),
                        supportsVision = supportsVision,
                        maxContextChars = maxContextChars.coerceAtLeast(16_000),
                        roleHint = roleHint,
                    ),
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 460.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.pref_ai_preset),
                color = palette.accent.toComposeColor(),
                fontSize = 12.sp,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AiProviderPreset.entries.forEach { p ->
                    AiModeChip(label = p.displayName, selected = preset == p) {
                        val wasAutoName = name.isBlank() || name in allDefaultLabels
                        preset = p
                        supportsVision = p.defaultSupportsVision
                        maxContextChars = p.defaultMaxContextChars
                        if (wasAutoName) name = p.displayName
                        if (p != AiProviderPreset.CUSTOM) {
                            baseUrl = p.defaultBaseUrl
                            model = p.defaultModel
                        }
                    }
                }
            }
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text(stringResource(R.string.pref_ai_name), fontSize = 12.sp) },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it },
                singleLine = true,
                label = { Text(stringResource(R.string.pref_ai_base_url), fontSize = 12.sp) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = model,
                onValueChange = { nextModel ->
                    model = nextModel
                    val matched = suggestions.firstOrNull { it.model.equals(nextModel.trim(), ignoreCase = true) }
                    maxContextChars = matched?.maxContextChars ?: preset.defaultMaxContextChars
                },
                singleLine = true,
                label = { Text(stringResource(R.string.pref_ai_model), fontSize = 12.sp) },
                modifier = Modifier.fillMaxWidth(),
            )
            if (suggestions.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.pref_ai_suggested_models),
                    color = palette.accent.toComposeColor(),
                    fontSize = 11.5.sp,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    suggestions.forEach { suggestion: AiModelSuggestion ->
                        val chipText = buildString {
                            append(suggestion.model)
                            if (suggestion.supportsVision) append(" · Vision")
                            if (suggestion.roleHint == AiRoleHint.FAST) append(" · Fast")
                            else if (suggestion.roleHint == AiRoleHint.HEAVY) append(" · Heavy")
                        }
                        AiModeChip(
                            label = chipText,
                            selected = model.trim().equals(suggestion.model, ignoreCase = true),
                        ) {
                            val wasAutoName = name.isBlank() || name in allDefaultLabels
                            model = suggestion.model
                            supportsVision = suggestion.supportsVision
                            roleHint = suggestion.roleHint
                            maxContextChars = suggestion.maxContextChars
                            if (wasAutoName) name = suggestion.suggestedLabel
                        }
                    }
                }
            }
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                singleLine = true,
                label = { Text(stringResource(R.string.pref_ai_api_key), fontSize = 12.sp) },
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showKey = !showKey }) {
                        Icon(XnotesIcons.eye, null, modifier = Modifier.size(18.dp))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.small)
                    .background(palette.surface.toComposeColor())
                    .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                    .clickable { supportsVision = !supportsVision }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.pref_ai_supports_vision),
                        color = palette.text.toComposeColor(),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = stringResource(R.string.pref_ai_supports_vision_desc),
                        color = palette.textDim.toComposeColor(),
                        fontSize = 11.sp,
                    )
                }
                Switch(
                    checked = supportsVision,
                    onCheckedChange = { supportsVision = it },
                )
            }
            Text(
                text = stringResource(R.string.pref_ai_role_label),
                color = palette.accent.toComposeColor(),
                fontSize = 12.sp,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AiModeChip(
                    label = stringResource(R.string.pref_ai_role_any),
                    selected = roleHint == AiRoleHint.ANY,
                ) { roleHint = AiRoleHint.ANY }
                AiModeChip(
                    label = stringResource(R.string.pref_ai_role_fast),
                    selected = roleHint == AiRoleHint.FAST,
                ) { roleHint = AiRoleHint.FAST }
                AiModeChip(
                    label = stringResource(R.string.pref_ai_role_heavy),
                    selected = roleHint == AiRoleHint.HEAVY,
                ) { roleHint = AiRoleHint.HEAVY }
            }
        }
    }
}
