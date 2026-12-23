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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.xnotes.R
import com.xnotes.platform.DriveAuthManager
import com.xnotes.platform.DriveFolderSyncEngine
import com.xnotes.platform.DriveSyncStore
import com.xnotes.ui.icons.XnotesIcons
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Progress dialog while a folder is syncing with Google Drive, featuring a progress bar,
 * live counters (uploaded / downloaded / moved), and a Cancel button.
 */
@Composable
internal fun DriveSyncProgressDialog(
    folderName: String,
    progress: DriveFolderSyncEngine.SyncProgress,
    cancelling: Boolean,
    onCancel: () -> Unit,
) {
    val palette = LocalPalette.current
    SheetDialog(
        title = "${stringResource(R.string.drive_sync_title)} · $folderName",
        onDismiss = { if (!cancelling) onCancel() },
        width = 360.dp,
        gap = 10.dp,
        properties = DialogProperties(dismissOnBackPress = !cancelling, dismissOnClickOutside = false),
        foot = {
            SheetButton(
                label = stringResource(if (cancelling) R.string.drive_sync_cancelling else R.string.drive_sync_cancel),
                modifier = Modifier.fillMaxWidth(),
                kind = ButtonKind.DISCARD,
                enabled = !cancelling,
                onClick = onCancel,
            )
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
                Icon(XnotesIcons.syncArrows, null, tint = palette.accent.toComposeColor(), modifier = Modifier.size(16.dp))
                Text(
                    text = progress.phase,
                    color = palette.text.toComposeColor(),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = progress.detail,
                color = palette.textDim.toComposeColor(),
                fontSize = 12.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (progress.total > 0) {
                LinearProgressIndicator(
                    progress = { (progress.processed.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = palette.accent.toComposeColor(),
                    trackColor = palette.border.toComposeColor(),
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = palette.accent.toComposeColor(),
                    trackColor = palette.border.toComposeColor(),
                )
            }
            Text(
                text = "↑ ${progress.uploaded}   ·   ↓ ${progress.downloaded}   ·   ⇄ ${progress.moved}" +
                    (if (progress.renamed > 0) "   ·   ✎ ${progress.renamed}" else "") +
                    (if (progress.deleted > 0) "   ·   🗑 ${progress.deleted}" else "") +
                    (if (progress.conflicts > 0) "   ·   ⚠ ${progress.conflicts}" else ""),
                color = palette.textDim.toComposeColor(),
                fontSize = 12.sp,
            )
        }
    }
}

/**
 * Shown when a user triggers `Sync with Drive` before connecting Google Drive.
 * Allows signing in immediately or jumping straight to Settings → Google Drive Sync.
 */
@Composable
internal fun DriveNotConnectedDialog(
    onOpenSettings: () -> Unit,
    onConnectedAndSync: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()
    val initial = remember { DriveAuthManager.load(context) }

    var clientId by remember { mutableStateOf(initial.clientId) }
    var clientSecret by remember { mutableStateOf(initial.clientSecret) }
    var tokenInput by remember { mutableStateOf("") }
    var rootFolder by remember { mutableStateOf(initial.rootFolderName) }
    var showAdvanced by remember { mutableStateOf(!DriveAuthManager.hasBuiltInClient) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var authCancel by remember { mutableStateOf<AtomicBoolean?>(null) }

    SheetDialog(
        title = stringResource(R.string.drive_sync_not_connected_title),
        text = if (initial.isConnected) {
            stringResource(R.string.drive_sync_reauth_required_body)
        } else if (DriveAuthManager.hasBuiltInClient) {
            "Tap \"Sign in with Google\" to connect your Google Drive account in one step."
        } else {
            stringResource(R.string.drive_sync_not_connected_body)
        },
        onDismiss = {
            authCancel?.set(true)
            onDismiss()
        },
        width = 380.dp,
        gap = 8.dp,
        foot = {
            DialogButtons {
                DialogButton(stringResource(R.string.ai_open_settings), ButtonKind.PLAIN, enabled = !busy) {
                    onOpenSettings()
                }
                DialogButton(
                    label = stringResource(if (tokenInput.isNotBlank()) R.string.pref_drive_save_token else R.string.pref_drive_sign_in),
                    kind = ButtonKind.CONFIRM,
                    enabled = !busy && (clientId.isNotBlank() || tokenInput.isNotBlank()),
                ) {
                    error = null
                    busy = true
                    if (tokenInput.isNotBlank()) {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                DriveAuthManager.saveManualCredentials(context, clientId, clientSecret, tokenInput, rootFolder)
                            }
                            busy = false
                            res.onSuccess { onConnectedAndSync() }
                                .onFailure { error = it.message ?: "Connection failed" }
                        }
                    } else {
                        val flag = AtomicBoolean(false)
                        authCancel = flag
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                DriveAuthManager.signInWithBrowser(context, clientId, clientSecret, rootFolder, flag)
                            }
                            busy = false
                            authCancel = null
                            res.onSuccess { onConnectedAndSync() }
                                .onFailure { error = it.message ?: "Sign-in failed" }
                        }
                    }
                }
            }
            SheetButton(stringResource(R.string.cancel), Modifier.fillMaxWidth()) {
                authCancel?.set(true)
                onDismiss()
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
            OutlinedTextField(
                value = rootFolder,
                onValueChange = { rootFolder = it },
                singleLine = true,
                enabled = !busy,
                label = { Text(stringResource(R.string.pref_drive_root_folder), fontSize = 12.sp) },
                modifier = Modifier.fillMaxWidth(),
            )
            if (DriveAuthManager.hasBuiltInClient) {
                TextButton(onClick = { showAdvanced = !showAdvanced }) {
                    Text(
                        if (showAdvanced) "Hide Advanced OAuth Options" else "Advanced: Custom OAuth / Token",
                        fontSize = 12.sp,
                    )
                }
            }
            if (showAdvanced) {
                OutlinedTextField(
                    value = clientId,
                    onValueChange = { clientId = it; error = null },
                    singleLine = true,
                    enabled = !busy,
                    label = { Text(stringResource(R.string.pref_drive_client_id), fontSize = 12.sp) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = clientSecret,
                    onValueChange = { clientSecret = it; error = null },
                    singleLine = true,
                    enabled = !busy,
                    label = { Text(stringResource(R.string.pref_drive_client_secret), fontSize = 12.sp) },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it; error = null },
                    singleLine = true,
                    enabled = !busy,
                    label = { Text(stringResource(R.string.pref_drive_access_token), fontSize = 12.sp) },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (busy) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = palette.accent.toComposeColor())
                    Text("Waiting for Google Drive authentication…", color = palette.textDim.toComposeColor(), fontSize = 12.sp)
                }
            }
            error?.let { msg ->
                Text(msg, color = palette.danger.toComposeColor(), fontSize = 12.sp)
            }
        }
    }
}

/**
 * Interactive preview & confirmation dialog shown after scanning and before executing any
 * uploads, downloads, moves, renames, or Trash deletions.
 *
 * Item 14 Safety:
 * - Always sorts deletions (`🗑`) and conflicts (`⚠`) at the very top of the list.
 * - Provides quick filter chips (All / Delete / Conflict / Upload / Download / Move).
 * - Never hides any deletion or conflict behind the 60-item cap, and provides a "Show all" button.
 *
 * Item 25 Interactive Selection:
 * - Every operation starts checked by default and can be toggled by tapping anywhere on its row.
 * - Automatically enforces CreateFolder* and Trash*Folder dependency rules with a subtle inline note.
 * - Quick actions (Select all / Deselect all / Exclude deletes) act on the ENTIRE plan, not just the first 60 rows.
 * - Dynamically updates summary counters, warnings, and `Sync (N)` button, passing the filtered [DriveFolderSyncEngine.SyncPlan].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DriveSyncPreviewDialog(
    plan: DriveFolderSyncEngine.SyncPlan,
    onConfirm: (DriveFolderSyncEngine.SyncPlan) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val sortedItems = remember(plan) { DriveFolderSyncEngine.sortPreviewItems(plan.previewItems) }
    val allOpIndices = remember(plan) { DriveFolderSyncEngine.allVisibleOpIndices(plan) }

    var selectedOpIndices by remember(plan) { mutableStateOf(allOpIndices) }
    var dependencyNote by remember(plan) { mutableStateOf<String?>(null) }
    var activeFilter by remember(plan) { mutableStateOf(DriveFolderSyncEngine.PreviewFilter.ALL) }
    var showAll by remember(plan, activeFilter) { mutableStateOf(false) }

    val filteredPlan = remember(plan, selectedOpIndices) {
        DriveFolderSyncEngine.filterSyncPlan(plan, selectedOpIndices)
    }
    val selectedCount = filteredPlan.previewItems.size

    val deleteCount = remember(sortedItems) { sortedItems.count { it.kind.isDeletion() } }
    val conflictCount = remember(sortedItems) { sortedItems.count { it.kind == DriveFolderSyncEngine.PreviewActionKind.CONFLICT } }
    val uploadCount = remember(sortedItems) { sortedItems.count { it.kind.matchesFilter(DriveFolderSyncEngine.PreviewFilter.UPLOAD) } }
    val downloadCount = remember(sortedItems) { sortedItems.count { it.kind.matchesFilter(DriveFolderSyncEngine.PreviewFilter.DOWNLOAD) } }
    val moveCount = remember(sortedItems) { sortedItems.count { it.kind.matchesFilter(DriveFolderSyncEngine.PreviewFilter.MOVE_RENAME) } }

    val filtered = remember(sortedItems, activeFilter) {
        sortedItems.filter { it.kind.matchesFilter(activeFilter) }
    }
    // Never clip away ANY deletion or conflict even before tapping "Show all".
    val criticalCount = remember(filtered) {
        filtered.count { it.kind.isDeletion() || it.kind == DriveFolderSyncEngine.PreviewActionKind.CONFLICT }
    }
    val initialCap = maxOf(60, criticalCount)
    val shown = remember(filtered, showAll, initialCap) {
        if (showAll) filtered else filtered.take(initialCap)
    }
    val hiddenCount = (filtered.size - shown.size).coerceAtLeast(0)

    fun toggleRow(opIndex: Int) {
        if (opIndex !in plan.ops.indices) return
        val currentlyChecked = opIndex in selectedOpIndices
        val res = DriveFolderSyncEngine.toggleSyncSelection(
            plan = plan,
            currentSelected = selectedOpIndices,
            opIndex = opIndex,
            checked = !currentlyChecked,
        )
        selectedOpIndices = res.selectedOpIndices
        dependencyNote = when {
            res.autoRemovedCount > 0 ->
                context.getString(R.string.drive_sync_dep_auto_unchecked, res.autoRemovedCount)
            res.autoAddedCount > 0 ->
                context.getString(R.string.drive_sync_dep_auto_checked, res.autoAddedCount)
            else -> null
        }
    }

    SheetDialog(
        title = "${stringResource(R.string.drive_sync_preview_title)} · ${plan.rootLocalName}",
        onDismiss = onDismiss,
        width = 450.dp,
        gap = 10.dp,
        foot = {
            ConfirmButtons(
                confirm = stringResource(R.string.drive_sync_start_count_btn, selectedCount),
                onCancel = onDismiss,
                enabled = selectedCount > 0,
                onConfirm = { onConfirm(filteredPlan) },
            )
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Dynamic summary counters reflecting currently selected items
            val summaryParts = remember(filteredPlan) {
                buildList {
                    if (filteredPlan.deleteLocalCount > 0) add("🗑 Device ${filteredPlan.deleteLocalCount}")
                    if (filteredPlan.deleteRemoteCount > 0) add("🗑 Drive ${filteredPlan.deleteRemoteCount}")
                    if (filteredPlan.conflictCount > 0) add("⚠ ${filteredPlan.conflictCount}")
                    if (filteredPlan.uploadCount > 0) add("↑ ${filteredPlan.uploadCount}")
                    if (filteredPlan.downloadCount > 0) add("↓ ${filteredPlan.downloadCount}")
                    if (filteredPlan.moveRenameCount > 0) add("⇄ ${filteredPlan.moveRenameCount}")
                }.joinToString("   ·   ")
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.drive_sync_selected_summary, selectedCount, sortedItems.size),
                    color = palette.accent.toComposeColor(),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (summaryParts.isNotEmpty()) {
                    Text(
                        text = summaryParts,
                        color = palette.text.toComposeColor(),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Quick bulk selection bar operating on ALL items in the plan (Item 25)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DrivePreviewActionPill(
                    label = stringResource(R.string.drive_sync_select_all),
                    enabled = selectedCount < sortedItems.size,
                    danger = false,
                    onClick = {
                        selectedOpIndices = allOpIndices
                        dependencyNote = null
                    },
                )
                DrivePreviewActionPill(
                    label = stringResource(R.string.drive_sync_deselect_all),
                    enabled = selectedCount > 0,
                    danger = false,
                    onClick = {
                        selectedOpIndices = emptySet()
                        dependencyNote = null
                    },
                )
                if (deleteCount > 0) {
                    val hasSelectedDeletes = filteredPlan.deleteLocalCount > 0 || filteredPlan.deleteRemoteCount > 0
                    DrivePreviewActionPill(
                        label = stringResource(R.string.drive_sync_exclude_deletes),
                        enabled = hasSelectedDeletes,
                        danger = true,
                        onClick = {
                            selectedOpIndices = DriveFolderSyncEngine.excludeDeletionOpIndices(plan, selectedOpIndices)
                            dependencyNote = null
                        },
                    )
                }
            }

            dependencyNote?.let { note ->
                Text(
                    text = note,
                    color = palette.accent.toComposeColor(),
                    fontSize = 11.5.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.accent.toComposeColor().copy(alpha = 0.10f))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }

            // Quick filter chips (Item 14)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DrivePreviewFilterChip(
                    label = stringResource(R.string.drive_sync_filter_all, sortedItems.size),
                    selected = activeFilter == DriveFolderSyncEngine.PreviewFilter.ALL,
                    danger = false,
                    onClick = { activeFilter = DriveFolderSyncEngine.PreviewFilter.ALL },
                )
                if (deleteCount > 0) {
                    DrivePreviewFilterChip(
                        label = stringResource(R.string.drive_sync_filter_delete, deleteCount),
                        selected = activeFilter == DriveFolderSyncEngine.PreviewFilter.DELETE,
                        danger = true,
                        onClick = { activeFilter = DriveFolderSyncEngine.PreviewFilter.DELETE },
                    )
                }
                if (conflictCount > 0) {
                    DrivePreviewFilterChip(
                        label = stringResource(R.string.drive_sync_filter_conflict, conflictCount),
                        selected = activeFilter == DriveFolderSyncEngine.PreviewFilter.CONFLICT,
                        danger = true,
                        onClick = { activeFilter = DriveFolderSyncEngine.PreviewFilter.CONFLICT },
                    )
                }
                if (uploadCount > 0) {
                    DrivePreviewFilterChip(
                        label = stringResource(R.string.drive_sync_filter_upload, uploadCount),
                        selected = activeFilter == DriveFolderSyncEngine.PreviewFilter.UPLOAD,
                        danger = false,
                        onClick = { activeFilter = DriveFolderSyncEngine.PreviewFilter.UPLOAD },
                    )
                }
                if (downloadCount > 0) {
                    DrivePreviewFilterChip(
                        label = stringResource(R.string.drive_sync_filter_download, downloadCount),
                        selected = activeFilter == DriveFolderSyncEngine.PreviewFilter.DOWNLOAD,
                        danger = false,
                        onClick = { activeFilter = DriveFolderSyncEngine.PreviewFilter.DOWNLOAD },
                    )
                }
                if (moveCount > 0) {
                    DrivePreviewFilterChip(
                        label = stringResource(R.string.drive_sync_filter_move, moveCount),
                        selected = activeFilter == DriveFolderSyncEngine.PreviewFilter.MOVE_RENAME,
                        danger = false,
                        onClick = { activeFilter = DriveFolderSyncEngine.PreviewFilter.MOVE_RENAME },
                    )
                }
            }

            if (plan.isInitialSync) {
                Text(
                    text = stringResource(R.string.drive_sync_preview_initial_note),
                    color = palette.accent.toComposeColor(),
                    fontSize = 12.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.accent.toComposeColor().copy(alpha = 0.10f))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }

            if (filteredPlan.deleteLocalCount > 0) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.danger.toComposeColor().copy(alpha = 0.10f))
                        .border(1.dp, palette.danger.toComposeColor().copy(alpha = 0.35f), MaterialTheme.shapes.small)
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.drive_sync_preview_local_delete_warn, filteredPlan.deleteLocalCount),
                        color = palette.danger.toComposeColor(),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    if (filteredPlan.annotatedLocalDeleteCount > 0) {
                        Text(
                            text = stringResource(R.string.drive_sync_preview_annotated_warn, filteredPlan.annotatedLocalDeleteCount),
                            color = palette.danger.toComposeColor(),
                            fontSize = 11.5.sp,
                        )
                    }
                }
            }

            if (filteredPlan.conflictCount > 0) {
                Text(
                    text = stringResource(R.string.drive_sync_preview_conflict_note),
                    color = palette.textDim.toComposeColor(),
                    fontSize = 11.5.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.surface.toComposeColor())
                        .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (shown.isEmpty()) {
                    Text(
                        text = stringResource(R.string.drive_sync_preview_empty_filter),
                        color = palette.textDim.toComposeColor(),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
                shown.forEach { item ->
                    val isChecked = item.opIndex in selectedOpIndices
                    val badge = when (item.kind) {
                        DriveFolderSyncEngine.PreviewActionKind.UPLOAD_NEW,
                        DriveFolderSyncEngine.PreviewActionKind.UPLOAD_UPDATE,
                        DriveFolderSyncEngine.PreviewActionKind.CREATE_FOLDER_REMOTE,
                        -> "↑"
                        DriveFolderSyncEngine.PreviewActionKind.DOWNLOAD_NEW,
                        DriveFolderSyncEngine.PreviewActionKind.DOWNLOAD_UPDATE,
                        DriveFolderSyncEngine.PreviewActionKind.CREATE_FOLDER_LOCAL,
                        -> "↓"
                        DriveFolderSyncEngine.PreviewActionKind.MOVE_OR_RENAME_REMOTE,
                        DriveFolderSyncEngine.PreviewActionKind.MOVE_OR_RENAME_LOCAL,
                        -> "⇄"
                        DriveFolderSyncEngine.PreviewActionKind.TRASH_REMOTE_FILE,
                        DriveFolderSyncEngine.PreviewActionKind.TRASH_LOCAL_FILE,
                        DriveFolderSyncEngine.PreviewActionKind.TRASH_REMOTE_FOLDER,
                        DriveFolderSyncEngine.PreviewActionKind.TRASH_LOCAL_FOLDER,
                        -> "🗑"
                        DriveFolderSyncEngine.PreviewActionKind.CONFLICT -> "⚠"
                    }
                    val isDestructiveOrConflict = item.kind.isDeletion() || item.kind == DriveFolderSyncEngine.PreviewActionKind.CONFLICT
                    val badgeColor = if (isDestructiveOrConflict) palette.danger.toComposeColor() else palette.accent.toComposeColor()
                    val rowBg = when {
                        !isChecked -> palette.surface.toComposeColor().copy(alpha = 0.65f)
                        isDestructiveOrConflict -> palette.danger.toComposeColor().copy(alpha = 0.06f)
                        else -> palette.surface.toComposeColor()
                    }
                    val rowBorder = when {
                        !isChecked -> palette.border.toComposeColor().copy(alpha = 0.65f)
                        isDestructiveOrConflict -> palette.danger.toComposeColor().copy(alpha = 0.35f)
                        else -> palette.border.toComposeColor()
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(rowBg)
                            .border(1.dp, rowBorder, MaterialTheme.shapes.small)
                            .clickable(role = Role.Checkbox) { toggleRow(item.opIndex) }
                            .padding(horizontal = 8.dp, vertical = 6.dp)
                            .alpha(if (isChecked) 1f else 0.52f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = isChecked,
                            onCheckedChange = null,
                            colors = CheckboxDefaults.colors(
                                checkedColor = badgeColor,
                                uncheckedColor = palette.textDim.toComposeColor(),
                                checkmarkColor = palette.onAccent.toComposeColor(),
                            ),
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = badge,
                            color = badgeColor,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = item.title,
                                color = palette.text.toComposeColor(),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (item.detail.isNotBlank()) {
                                Text(
                                    text = item.detail,
                                    color = if (item.hasLocalAnnotations) palette.danger.toComposeColor() else palette.textDim.toComposeColor(),
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                if (hiddenCount > 0) {
                    TextButton(
                        onClick = { showAll = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.drive_sync_show_all, hiddenCount),
                            color = palette.accent.toComposeColor(),
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DrivePreviewActionPill(
    label: String,
    enabled: Boolean,
    danger: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val tone = if (danger) palette.danger.toComposeColor() else palette.accent.toComposeColor()
    val border = if (enabled) tone.copy(alpha = 0.5f) else palette.border.toComposeColor()
    val fg = if (enabled) tone else palette.textDim.toComposeColor()
    Box(
        modifier = Modifier
            .clip(MaterialTheme.shapes.small)
            .background(if (enabled) tone.copy(alpha = 0.08f) else palette.surface.toComposeColor())
            .border(1.dp, border, MaterialTheme.shapes.small)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 4.dp)
            .alpha(if (enabled) 1f else 0.55f),
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun DrivePreviewFilterChip(
    label: String,
    selected: Boolean,
    danger: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val tone = if (danger) palette.danger.toComposeColor() else palette.accent.toComposeColor()
    val bg = if (selected) tone.copy(alpha = 0.16f) else palette.surface.toComposeColor()
    val border = if (selected) tone else if (danger) tone.copy(alpha = 0.45f) else palette.border.toComposeColor()
    val fg = if (selected || danger) tone else palette.text.toComposeColor()
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .border(if (selected) 1.5.dp else 1.dp, border, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

/**
 * Settings section inside `PreferencesPane` for managing Google Drive OAuth credentials,
 * Drive root folder name, connection status, and local sync mappings.
 */
@Composable
internal fun DrivePreferencesSection(
    editor: Editor,
    onNotice: (String) -> Unit,
) {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()

    var tick by remember { mutableIntStateOf(0) }
    val creds = remember(tick) { DriveAuthManager.load(context) }
    val linkCounts = remember(tick) { DriveSyncStore.get(context).countLinks() }

    var clientId by remember(tick) { mutableStateOf(creds.clientId) }
    var clientSecret by remember(tick) { mutableStateOf(creds.clientSecret) }
    var tokenInput by remember { mutableStateOf("") }
    var showToken by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(!DriveAuthManager.hasBuiltInClient) }
    var rootFolder by remember(tick) { mutableStateOf(creds.rootFolderName) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // Safe sequential .xnote -> .pdf (XnotesPdf) Batch Convert state
    var scanningXnotes by remember { mutableStateOf(false) }
    var batchConfirmCount by remember { mutableStateOf<Int?>(null) }
    var batchProgress by remember { mutableStateOf<Editor.BatchConvertProgress?>(null) }
    var batchCancelling by remember { mutableStateOf(false) }
    var batchCancel by remember { mutableStateOf<AtomicBoolean?>(null) }
    var batchSummary by remember { mutableStateOf<Editor.BatchConvertResult?>(null) }

    Text(
        text = stringResource(R.string.pref_drive_section),
        color = palette.text.toComposeColor(),
        fontWeight = FontWeight.Bold,
        fontSize = 15.sp,
    )
    Text(
        text = stringResource(R.string.pref_drive_help),
        color = palette.textDim.toComposeColor(),
        fontSize = 12.sp,
    )

    // Connection status card
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(palette.surface.toComposeColor())
            .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            XnotesIcons.syncArrows,
            null,
            tint = (if (creds.isConnected) palette.accent else palette.textDim).toComposeColor(),
            modifier = Modifier.size(18.dp),
        )
        Column(Modifier.weight(1f)) {
            val statusLabel = if (creds.isConnected) {
                val suffix = if (creds.userEmail.isNotBlank()) " · ${creds.userEmail}" else ""
                stringResource(R.string.pref_drive_status_connected, suffix)
            } else {
                stringResource(R.string.pref_drive_status_disconnected)
            }
            Text(statusLabel, color = palette.text.toComposeColor(), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "Root: ${creds.rootFolderName} · ${linkCounts.first} linked folders, ${linkCounts.second} linked files",
                color = palette.textDim.toComposeColor(),
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (creds.isConnected) {
            TextButton(
                onClick = {
                    DriveAuthManager.disconnect(context)
                    tick++
                },
            ) {
                Text(stringResource(R.string.pref_drive_disconnect), color = palette.danger.toComposeColor(), fontSize = 12.sp)
            }
        }
    }

    OutlinedTextField(
        value = rootFolder,
        onValueChange = { rootFolder = it },
        singleLine = true,
        enabled = !busy,
        label = { Text(stringResource(R.string.pref_drive_root_folder), fontSize = 12.sp) },
        modifier = Modifier.fillMaxWidth(),
    )

    if (DriveAuthManager.hasBuiltInClient) {
        TextButton(onClick = { showAdvanced = !showAdvanced }) {
            Text(
                if (showAdvanced) "Hide Advanced OAuth Options" else "Advanced: Custom OAuth / Token",
                fontSize = 12.sp,
            )
        }
    }

    if (showAdvanced) {
        OutlinedTextField(
            value = clientId,
            onValueChange = { clientId = it; error = null },
            singleLine = true,
            enabled = !busy,
            label = { Text(stringResource(R.string.pref_drive_client_id), fontSize = 12.sp) },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = clientSecret,
            onValueChange = { clientSecret = it; error = null },
            singleLine = true,
            enabled = !busy,
            label = { Text(stringResource(R.string.pref_drive_client_secret), fontSize = 12.sp) },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = tokenInput,
            onValueChange = { tokenInput = it; error = null },
            singleLine = true,
            enabled = !busy,
            label = { Text(stringResource(R.string.pref_drive_access_token), fontSize = 12.sp) },
            visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showToken = !showToken }) {
                    Icon(XnotesIcons.eye, null, modifier = Modifier.size(18.dp))
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }

    error?.let { msg ->
        Text(msg, color = palette.danger.toComposeColor(), fontSize = 12.sp)
    }

    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            enabled = !busy && clientId.isNotBlank(),
            onClick = {
                error = null
                busy = true
                val cancel = AtomicBoolean(false)
                scope.launch {
                    val res = withContext(Dispatchers.IO) {
                        DriveAuthManager.signInWithBrowser(context, clientId, clientSecret, rootFolder, cancel)
                    }
                    busy = false
                    res.onSuccess {
                        tokenInput = ""
                        tick++
                        onNotice("Google Drive connected${if (it.userEmail.isNotBlank()) " (${it.userEmail})" else ""}.")
                    }.onFailure {
                        error = it.message ?: "Sign-in failed"
                    }
                }
            },
        ) {
            Icon(XnotesIcons.syncArrows, null, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.pref_drive_sign_in), fontSize = 13.sp)
        }
        TextButton(
            enabled = !busy && (tokenInput.isNotBlank() || rootFolder != creds.rootFolderName || clientId != creds.clientId || clientSecret != creds.clientSecret),
            onClick = {
                error = null
                if (tokenInput.isNotBlank()) {
                    busy = true
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            DriveAuthManager.saveManualCredentials(context, clientId, clientSecret, tokenInput, rootFolder)
                        }
                        busy = false
                        res.onSuccess {
                            tokenInput = ""
                            tick++
                            onNotice("Google Drive credentials saved.")
                        }.onFailure {
                            error = it.message ?: "Invalid token"
                        }
                    }
                } else {
                    val prev = DriveAuthManager.load(context)
                    val cleanRoot = rootFolder.trim().ifBlank { "AllamNotes" }
                    DriveAuthManager.save(
                        context,
                        prev.copy(
                            clientId = clientId.trim(),
                            clientSecret = clientSecret.trim(),
                            rootFolderName = cleanRoot,
                            rootDriveFolderId = if (prev.rootFolderName == cleanRoot) prev.rootDriveFolderId else "",
                        ),
                    )
                    tick++
                    onNotice("Google Drive settings saved.")
                }
            },
        ) {
            Text(stringResource(R.string.pref_drive_save_token), fontSize = 13.sp)
        }
        if (linkCounts.first > 0 || linkCounts.second > 0) {
            TextButton(
                enabled = !busy,
                onClick = {
                    DriveSyncStore.get(context).clearAll()
                    tick++
                    onNotice(context.getString(R.string.pref_drive_links_cleared))
                },
            ) {
                Text(stringResource(R.string.pref_drive_clear_links), color = palette.danger.toComposeColor(), fontSize = 12.sp)
            }
        }
    }

    // Legacy .xnote -> .pdf (XnotesPdf) safe sequential batch converter
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(palette.surface.toComposeColor())
            .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.pref_drive_batch_convert_title),
            color = palette.text.toComposeColor(),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = stringResource(R.string.pref_drive_batch_convert_help),
            color = palette.textDim.toComposeColor(),
            fontSize = 11.5.sp,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(
                enabled = !busy && !scanningXnotes && batchProgress == null && editor.browseRoot != null,
                onClick = {
                    val root = editor.browseRoot ?: return@TextButton
                    scanningXnotes = true
                    scope.launch {
                        val found = withContext(Dispatchers.IO) { editor.scanWorkspaceXnotes(root) }
                        scanningXnotes = false
                        if (found.isEmpty()) {
                            onNotice(context.getString(R.string.pref_drive_batch_convert_none))
                        } else {
                            batchConfirmCount = found.size
                        }
                    }
                },
            ) {
                Text(
                    text = stringResource(
                        if (scanningXnotes) R.string.pref_drive_batch_convert_scanning
                        else R.string.pref_drive_batch_convert_btn,
                    ),
                    fontSize = 13.sp,
                )
            }
            if (scanningXnotes) {
                CircularProgressIndicator(
                    modifier = Modifier.size(15.dp),
                    strokeWidth = 2.dp,
                    color = palette.accent.toComposeColor(),
                )
            }
        }
    }

    batchConfirmCount?.let { count ->
        SheetDialog(
            title = stringResource(R.string.pref_drive_batch_convert_confirm_title),
            text = stringResource(R.string.pref_drive_batch_convert_confirm_body, count),
            onDismiss = { batchConfirmCount = null },
            width = 390.dp,
            gap = 10.dp,
            foot = {
                ConfirmButtons(
                    confirm = stringResource(R.string.pref_drive_batch_convert_start),
                    onCancel = { batchConfirmCount = null },
                    onConfirm = {
                        batchConfirmCount = null
                        val flag = AtomicBoolean(false)
                        batchCancel = flag
                        batchCancelling = false
                        batchProgress = Editor.BatchConvertProgress(0, count, "", 0, 0)
                        scope.launch {
                            val result = try {
                                editor.batchConvertXnotesToPdf(
                                    cancelled = { flag.get() },
                                    onProgress = { prog ->
                                        scope.launch {
                                            if (batchCancel === flag) batchProgress = prog
                                        }
                                    },
                                )
                            } finally {
                                batchProgress = null
                                batchCancel = null
                                batchCancelling = false
                            }
                            batchSummary = result
                        }
                    },
                )
            },
        ) {}
    }

    batchProgress?.let { prog ->
        SheetDialog(
            title = stringResource(R.string.pref_drive_batch_convert_progress_title),
            onDismiss = {
                if (!batchCancelling) {
                    batchCancelling = true
                    batchCancel?.set(true)
                }
            },
            width = 360.dp,
            gap = 10.dp,
            properties = DialogProperties(dismissOnBackPress = !batchCancelling, dismissOnClickOutside = false),
            foot = {
                SheetButton(
                    label = stringResource(if (batchCancelling) R.string.drive_sync_cancelling else R.string.cancel),
                    modifier = Modifier.fillMaxWidth(),
                    kind = ButtonKind.DISCARD,
                    enabled = !batchCancelling,
                    onClick = {
                        batchCancelling = true
                        batchCancel?.set(true)
                    },
                )
            },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (prog.total > 0) "${prog.currentIndex} / ${prog.total}" else "…",
                    color = palette.text.toComposeColor(),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (prog.currentName.isNotBlank()) {
                    Text(
                        text = prog.currentName,
                        color = palette.textDim.toComposeColor(),
                        fontSize = 12.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (prog.total > 0) {
                    LinearProgressIndicator(
                        progress = { (prog.currentIndex.toFloat() / prog.total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = palette.accent.toComposeColor(),
                        trackColor = palette.border.toComposeColor(),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = palette.accent.toComposeColor(),
                        trackColor = palette.border.toComposeColor(),
                    )
                }
                Text(
                    text = stringResource(R.string.pref_drive_batch_convert_counters, prog.succeeded, prog.failed),
                    color = palette.textDim.toComposeColor(),
                    fontSize = 12.sp,
                )
            }
        }
    }

    batchSummary?.let { summary ->
        SheetDialog(
            title = stringResource(
                if (summary.cancelled) R.string.pref_drive_batch_convert_cancelled_title
                else R.string.pref_drive_batch_convert_done_title,
            ),
            text = stringResource(
                R.string.pref_drive_batch_convert_done_body,
                summary.succeeded,
                summary.failed,
                summary.total,
            ),
            onDismiss = { batchSummary = null },
            width = 380.dp,
            gap = 8.dp,
            foot = {
                SheetButton(
                    label = stringResource(R.string.done),
                    modifier = Modifier.fillMaxWidth(),
                    kind = ButtonKind.CONFIRM,
                    onClick = { batchSummary = null },
                )
            },
        ) {
            if (summary.failedNames.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 180.dp)
                        .clip(MaterialTheme.shapes.small)
                        .background(palette.danger.toComposeColor().copy(alpha = 0.08f))
                        .border(1.dp, palette.danger.toComposeColor().copy(alpha = 0.3f), MaterialTheme.shapes.small)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.pref_drive_batch_convert_failed_list),
                        color = palette.danger.toComposeColor(),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    summary.failedNames.take(50).forEach { fname ->
                        Text(
                            text = "• $fname",
                            color = palette.text.toComposeColor(),
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (summary.failedNames.size > 50) {
                        Text(
                            text = "+ ${summary.failedNames.size - 50} more…",
                            color = palette.textDim.toComposeColor(),
                            fontSize = 11.sp,
                        )
                    }
                }
            }
        }
    }
}
