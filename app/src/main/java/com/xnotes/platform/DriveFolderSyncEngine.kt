package com.xnotes.platform

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.autoTextColorForPaper
import com.xnotes.core.model.reflowTextForPaper
import com.xnotes.core.util.DocKeys
import com.xnotes.core.util.DocumentKind
import com.xnotes.format.CanvasCodec
import com.xnotes.format.FileWindow
import com.xnotes.format.XnotesPdf
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.zip.ZipInputStream

/**
 * 3-Way Mirror Synchronization Engine between the AllamNotes Workspace Root and Google Drive (`AllamNotes`).
 *
 * Architecture: **Scan -> Plan (Preview) -> Execute**
 * - **1-to-1 Root Mirror:** Workspace root maps directly to the configured Google Drive root folder.
 * - **Supported File Sync:**
 *   - `.pdf` files (plain and `XnotesPdf`):
 *     - PDF-backed `XnotesPdf` (with `assets/source.pdf`): hashes & uploads clean `assets/source.pdf` only.
 *     - Note-backed `XnotesPdf` (without `assets/source.pdf`, e.g. blank notes / summaries): hashes & uploads
 *       the exact base PDF range `[0, baseEnd)` ignoring incremental edit tails.
 *     - Remote updates never overwrite local `XnotesPdf` files (Drive version saved as `(conflict).pdf`).
 *   - `.md` and `.markdown` files sync their original bytes in both directions.
 *   - `.xcanvas` files: one-way export sync (**Tablet -> Drive as `.pdf`**) tagged with
 *     `appProperties={"allamnotes_origin":"xcanvas"}`. Local `.xcanvas` files are never overwritten,
 *     renamed, moved, or deleted by Drive changes.
 *   - `.xnote` and `.docx` files stay strictly local-only (never synced; legacy `.xnote` files can be
 *     batch-converted to `.pdf` in Settings).
 * - **3-Way Diff (`Base` vs `Local` vs `Remote`):**
 *   - Uses [DriveSyncStore] as the last-synced `Base` snapshot to distinguish additions from deletions,
 *     moves, renames, and true conflicts unambiguously.
 *   - All deletions go to Trash (Google Drive `trashed = true`, AllamNotes local Trash).
 *   - First sync (or after workspace/account change) automatically runs a safe Initial Merge with zero deletes.
 *   - Updates `Base` atomically after each succeeded operation so mid-sync cancellation or network loss is safe.
 */
object DriveFolderSyncEngine {

    private const val SOURCE_PDF_ENTRY = "assets/source.pdf"
    private const val IO_BUF = 32 * 1024
    private const val MIME_MARKDOWN = "text/markdown"
    internal const val NEW_DRIVE_PREFIX = "NEW_DRIVE:"
    internal const val NEW_LOCAL_PREFIX = "NEW_LOCAL:"
    internal const val APP_PROP_ORIGIN = "allamnotes_origin"
    internal const val ORIGIN_XCANVAS = "xcanvas"
    internal val XCANVAS_APP_PROPS = mapOf(APP_PROP_ORIGIN to ORIGIN_XCANVAS)

    // --- Progress, Preview Plan, and Summary Models ---

    data class SyncProgress(
        val phase: String,
        val detail: String,
        val processed: Int,
        val total: Int,
        val uploaded: Int,
        val downloaded: Int,
        val moved: Int,
        val conflicts: Int,
        val renamed: Int = 0,
        val deleted: Int = 0,
    )

    data class SyncSummary(
        val uploaded: Int,
        val downloaded: Int,
        val moved: Int,
        val skipped: Int,
        val conflicts: Int,
        val renamed: Int = 0,
        val deletedRemote: Int = 0,
        val deletedLocal: Int = 0,
        val deferred: Int = 0,
    ) {
        val totalDeleted: Int get() = deletedRemote + deletedLocal
        val totalChanges: Int get() = uploaded + downloaded + moved + renamed + conflicts + totalDeleted
    }

    enum class PreviewFilter {
        ALL,
        DELETE,
        CONFLICT,
        UPLOAD,
        DOWNLOAD,
        MOVE_RENAME,
    }

    enum class PreviewActionKind {
        UPLOAD_NEW,
        UPLOAD_UPDATE,
        DOWNLOAD_NEW,
        DOWNLOAD_UPDATE,
        CREATE_FOLDER_REMOTE,
        CREATE_FOLDER_LOCAL,
        MOVE_OR_RENAME_REMOTE,
        MOVE_OR_RENAME_LOCAL,
        TRASH_REMOTE_FILE,
        TRASH_LOCAL_FILE,
        TRASH_REMOTE_FOLDER,
        TRASH_LOCAL_FOLDER,
        CONFLICT;

        fun isDeletion(): Boolean = when (this) {
            TRASH_REMOTE_FILE,
            TRASH_LOCAL_FILE,
            TRASH_REMOTE_FOLDER,
            TRASH_LOCAL_FOLDER,
            -> true
            else -> false
        }

        fun matchesFilter(filter: PreviewFilter): Boolean = when (filter) {
            PreviewFilter.ALL -> true
            PreviewFilter.DELETE -> isDeletion()
            PreviewFilter.CONFLICT -> this == CONFLICT
            PreviewFilter.UPLOAD -> this == UPLOAD_NEW || this == UPLOAD_UPDATE || this == CREATE_FOLDER_REMOTE
            PreviewFilter.DOWNLOAD -> this == DOWNLOAD_NEW || this == DOWNLOAD_UPDATE || this == CREATE_FOLDER_LOCAL
            PreviewFilter.MOVE_RENAME -> this == MOVE_OR_RENAME_REMOTE || this == MOVE_OR_RENAME_LOCAL
        }
    }

    /**
     * Sorts preview items so destructive operations (`Trash*`) and conflicts (`Conflict`) ALWAYS
     * appear at the very top of `DriveSyncPreviewDialog` (Item 14), with annotated local deletes first.
     */
    internal fun sortPreviewItems(items: List<PreviewItem>): List<PreviewItem> =
        items.sortedWith(
            compareBy<PreviewItem>(
                { previewPriority(it) },
                { if (it.hasLocalAnnotations) 0 else 1 },
            ),
        )

    private fun previewPriority(item: PreviewItem): Int = when (item.kind) {
        PreviewActionKind.TRASH_LOCAL_FILE -> 0
        PreviewActionKind.TRASH_LOCAL_FOLDER -> 1
        PreviewActionKind.TRASH_REMOTE_FILE -> 2
        PreviewActionKind.TRASH_REMOTE_FOLDER -> 3
        PreviewActionKind.CONFLICT -> 4
        PreviewActionKind.UPLOAD_NEW,
        PreviewActionKind.UPLOAD_UPDATE,
        PreviewActionKind.CREATE_FOLDER_REMOTE,
        -> 5
        PreviewActionKind.DOWNLOAD_NEW,
        PreviewActionKind.DOWNLOAD_UPDATE,
        PreviewActionKind.CREATE_FOLDER_LOCAL,
        -> 6
        PreviewActionKind.MOVE_OR_RENAME_REMOTE,
        PreviewActionKind.MOVE_OR_RENAME_LOCAL,
        -> 7
    }

    internal enum class ToctouDecision {
        PROCEED,
        ALREADY_GONE,
        DEFER_CHANGED,
    }

    /**
     * Quick TOCTOU guard (Item 13) comparing a fresh [GoogleDriveApi.getFile] result against the
     * snapshot captured during Preview before executing destructive/overwriting remote ops.
     */
    internal fun verifyRemoteUnchanged(
        live: GoogleDriveApi.DriveNode?,
        planned: RemoteFileNode,
        allowAlreadyGone: Boolean,
    ): ToctouDecision {
        if (live == null || live.trashed) {
            return if (allowAlreadyGone) ToctouDecision.ALREADY_GONE else ToctouDecision.DEFER_CHANGED
        }
        if (planned.name.isNotBlank() && live.name.isNotBlank() && live.name != planned.name) {
            return ToctouDecision.DEFER_CHANGED
        }
        if (planned.parentDriveId.isNotBlank() && live.parents.isNotEmpty() && planned.parentDriveId !in live.parents) {
            return ToctouDecision.DEFER_CHANGED
        }
        if (planned.md5.isNotBlank() && live.md5Checksum.isNotBlank()) {
            if (!live.md5Checksum.equals(planned.md5, ignoreCase = true)) {
                return ToctouDecision.DEFER_CHANGED
            }
        }
        if (planned.modified > 0L && live.modifiedTimeMs > 0L && live.modifiedTimeMs != planned.modified) {
            return ToctouDecision.DEFER_CHANGED
        }
        if (planned.size > 0L && live.size > 0L && live.size != planned.size) {
            return ToctouDecision.DEFER_CHANGED
        }
        return ToctouDecision.PROCEED
    }

    /**
     * Quick TOCTOU guard (Item 13) before trashing a remote Drive folder:
     * ensures the folder wasn't renamed/moved and STILL contains zero non-trashed children
     * (so a deferred child file or a newly uploaded file on another device is never trashed along with it!).
     */
    internal fun verifyRemoteFolderSafeToTrash(
        liveFolder: GoogleDriveApi.DriveNode?,
        planned: RemoteFolderNode,
        liveChildren: List<GoogleDriveApi.DriveNode>,
    ): ToctouDecision {
        if (liveFolder == null || liveFolder.trashed) return ToctouDecision.ALREADY_GONE
        if (planned.name.isNotBlank() && liveFolder.name.isNotBlank() && liveFolder.name != planned.name) {
            return ToctouDecision.DEFER_CHANGED
        }
        if (planned.parentDriveId.isNotBlank() && liveFolder.parents.isNotEmpty() && planned.parentDriveId !in liveFolder.parents) {
            return ToctouDecision.DEFER_CHANGED
        }
        if (liveChildren.any { !it.trashed }) {
            return ToctouDecision.DEFER_CHANGED
        }
        return ToctouDecision.PROCEED
    }

    /**
     * Quick TOCTOU guard (Item 13) comparing a fresh local `querySingleMeta` `(modified, size)`
     * against the snapshot captured during Preview before overwriting or trashing a local file.
     */
    internal fun verifyLocalUnchanged(
        liveMeta: Pair<Long, Long>?,
        plannedModified: Long,
        plannedSize: Long,
        allowAlreadyGone: Boolean,
    ): ToctouDecision {
        if (liveMeta == null) {
            return if (allowAlreadyGone) ToctouDecision.ALREADY_GONE else ToctouDecision.DEFER_CHANGED
        }
        val (liveModified, liveSize) = liveMeta
        if (plannedModified > 0L && liveModified > 0L && liveModified != plannedModified) {
            return ToctouDecision.DEFER_CHANGED
        }
        if (plannedSize > 0L && liveSize > 0L && liveSize != plannedSize) {
            return ToctouDecision.DEFER_CHANGED
        }
        return ToctouDecision.PROCEED
    }

    internal data class EffectiveFileLinkMeta(
        val localFileName: String,
        val driveParentId: String,
        val driveName: String,
        val driveModified: Long,
        val driveMd5: String,
    )

    /**
     * Resolves the post-transfer `FileLink` metadata after a same-plan Move/Rename + Update/Conflict
     * so stale pre-move local names or remote parent/name/mtime values never overwrite `DriveSyncStore`.
     */
    internal fun resolvePostTransferFileMeta(
        plannedLocalName: String,
        updatedLocalName: String?,
        plannedRemote: RemoteFileNode,
        updatedRemoteSnapshot: RemoteFileNode?,
        liveRemote: GoogleDriveApi.DriveNode? = null,
    ): EffectiveFileLinkMeta {
        val effectiveLocalName = updatedLocalName?.takeIf { it.isNotBlank() } ?: plannedLocalName
        val effectiveRemote = updatedRemoteSnapshot ?: plannedRemote
        val driveParentId = liveRemote?.parents?.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: effectiveRemote.parentDriveId
        val driveName = liveRemote?.name?.takeIf { it.isNotBlank() }
            ?: effectiveRemote.name
        val driveModified = liveRemote?.modifiedTimeMs?.takeIf { it > 0L }
            ?: effectiveRemote.modified
        val driveMd5 = liveRemote?.md5Checksum?.takeIf { it.isNotBlank() }
            ?: effectiveRemote.md5
        return EffectiveFileLinkMeta(
            localFileName = effectiveLocalName,
            driveParentId = driveParentId,
            driveName = driveName,
            driveModified = driveModified,
            driveMd5 = driveMd5,
        )
    }

    internal fun isUnresolvedPlaceholder(id: String?): Boolean =
        id != null && (id.startsWith(NEW_DRIVE_PREFIX) || id.startsWith(NEW_LOCAL_PREFIX))

    data class PreviewItem(
        val kind: PreviewActionKind,
        val title: String,
        val detail: String = "",
        val hasLocalAnnotations: Boolean = false,
        val opIndex: Int = -1,
    )

    data class SelectionToggleResult(
        val selectedOpIndices: Set<Int>,
        val autoAddedCount: Int = 0,
        val autoRemovedCount: Int = 0,
    )

    internal fun allVisibleOpIndices(plan: SyncPlan): Set<Int> {
        val fromPreview = plan.previewItems.mapNotNullTo(LinkedHashSet()) {
            it.opIndex.takeIf { idx -> idx in plan.ops.indices }
        }
        if (fromPreview.isNotEmpty() || plan.previewItems.isEmpty()) return fromPreview
        return plan.ops.indices.filterTo(LinkedHashSet()) { !isSilentOp(plan.ops[it]) }
    }

    internal fun excludeDeletionOpIndices(plan: SyncPlan, currentSelected: Set<Int>): Set<Int> =
        currentSelected.filterTo(LinkedHashSet()) { idx ->
            val op = plan.ops.getOrNull(idx) ?: return@filterTo false
            !isDeletionOp(op)
        }

    private fun isSilentOp(op: SyncOp): Boolean = when (op) {
        is SyncOp.LinkFolderSilent,
        is SyncOp.LinkFileSilent,
        is SyncOp.CleanupStaleFolderLink,
        is SyncOp.CleanupStaleFileLink,
        -> true
        else -> false
    }

    private fun isDeletionOp(op: SyncOp): Boolean = when (op) {
        is SyncOp.TrashRemoteFile,
        is SyncOp.TrashLocalFile,
        is SyncOp.TrashRemoteFolder,
        is SyncOp.TrashLocalFolder,
        -> true
        else -> false
    }

    private fun producedPlaceholderFor(op: SyncOp): String? = when (op) {
        is SyncOp.CreateFolderRemote -> op.drivePlaceholder.takeIf { it.startsWith(NEW_DRIVE_PREFIX) }
        is SyncOp.CreateFolderLocal -> op.localPlaceholder.takeIf { it.startsWith(NEW_LOCAL_PREFIX) }
        else -> null
    }

    private fun requiredPlaceholderFor(
        op: SyncOp,
        moveFileRemoteIdxByDriveId: Map<String, Int>,
        activeSelection: Set<Int>,
    ): String? = when (op) {
        is SyncOp.CreateFolderRemote -> op.targetParentDriveId.takeIf { it.startsWith(NEW_DRIVE_PREFIX) }
        is SyncOp.CreateFolderLocal -> op.targetParentLocalId.takeIf { it.startsWith(NEW_LOCAL_PREFIX) }
        is SyncOp.MoveOrRenameFolderRemote -> op.newDriveParentId?.takeIf { it.startsWith(NEW_DRIVE_PREFIX) }
        is SyncOp.MoveOrRenameFolderLocal -> op.newLocalParentId?.takeIf { it.startsWith(NEW_LOCAL_PREFIX) }
        is SyncOp.MoveOrRenameFileRemote -> op.newDriveParentId?.takeIf { it.startsWith(NEW_DRIVE_PREFIX) }
        is SyncOp.MoveOrRenameFileLocal -> op.newLocalParentId?.takeIf { it.startsWith(NEW_LOCAL_PREFIX) }
        is SyncOp.UploadNewFile -> op.targetParentDriveId.takeIf { it.startsWith(NEW_DRIVE_PREFIX) }
        is SyncOp.UploadUpdateFile -> {
            val moveIdx = moveFileRemoteIdxByDriveId[op.remoteFile.driveId]
            // If a matching MoveOrRenameFileRemote exists and is currently unselected, filterSyncPlan
            // rewrites UploadUpdateFile back to remoteFile.parentDriveId so it no longer needs NEW_DRIVE:*.
            if (moveIdx != null && moveIdx !in activeSelection) {
                null
            } else {
                op.targetParentDriveId.takeIf { it.startsWith(NEW_DRIVE_PREFIX) }
            }
        }
        is SyncOp.DownloadNewFile -> op.targetParentLocalId.takeIf { it.startsWith(NEW_LOCAL_PREFIX) }
        else -> null
    }

    /**
     * Toggles a single operation [opIndex] in Drive Sync Preview (Item 25) while automatically
     * enforcing all bidirectional dependency invariants:
     * - Unchecking `CreateFolderRemote` / `CreateFolderLocal` transitively unchecks every op
     *   whose `targetParent*Id` or `new*ParentId` relies on its placeholder.
     * - Checking any op relying on `NEW_DRIVE:*` / `NEW_LOCAL:*` transitively re-checks ancestor
     *   `CreateFolder*` ops.
     * - Unchecking any `TrashRemoteFile` / `TrashRemoteFolder` (or local equivalent) transitively
     *   unchecks ancestor `Trash*Folder` ops so non-empty folders are never trashed or unlinked.
     * - Checking any `Trash*Folder` transitively re-checks all descendant `Trash*` ops inside it.
     */
    internal fun toggleSyncSelection(
        plan: SyncPlan,
        currentSelected: Set<Int>,
        opIndex: Int,
        checked: Boolean,
    ): SelectionToggleResult {
        if (opIndex !in plan.ops.indices || isSilentOp(plan.ops[opIndex])) {
            return SelectionToggleResult(currentSelected)
        }

        val placeholderToProducer = HashMap<String, Int>()
        val moveFileRemoteIdxByDriveId = HashMap<String, Int>()
        val trashRemoteFolderIdxByDriveId = HashMap<String, Int>()
        val trashLocalFolderIdxByLocalId = HashMap<String, Int>()
        val trashRemoteChildrenByParent = HashMap<String, MutableList<Int>>()
        val trashLocalChildrenByParent = HashMap<String, MutableList<Int>>()

        plan.ops.forEachIndexed { idx, op ->
            producedPlaceholderFor(op)?.let { placeholderToProducer[it] = idx }
            when (op) {
                is SyncOp.MoveOrRenameFileRemote -> moveFileRemoteIdxByDriveId[op.remoteFile.driveId] = idx
                is SyncOp.TrashRemoteFolder -> {
                    trashRemoteFolderIdxByDriveId[op.remoteFolder.driveId] = idx
                    trashRemoteChildrenByParent.getOrPut(op.remoteFolder.parentDriveId) { ArrayList() }.add(idx)
                }
                is SyncOp.TrashRemoteFile -> {
                    trashRemoteChildrenByParent.getOrPut(op.remoteFile.parentDriveId) { ArrayList() }.add(idx)
                }
                is SyncOp.TrashLocalFolder -> {
                    trashLocalFolderIdxByLocalId[op.localFolder.localId] = idx
                    trashLocalChildrenByParent.getOrPut(op.localFolder.parentLocalId) { ArrayList() }.add(idx)
                }
                is SyncOp.TrashLocalFile -> {
                    trashLocalChildrenByParent.getOrPut(op.localFile.parentLocalId) { ArrayList() }.add(idx)
                }
                else -> Unit
            }
        }

        val next = LinkedHashSet(currentSelected)
        if (!checked) {
            val queue = ArrayDeque<Int>()
            val removed = HashSet<Int>()
            if (next.remove(opIndex)) {
                removed.add(opIndex)
                queue.add(opIndex)
            }
            while (queue.isNotEmpty()) {
                val curIdx = queue.pollFirst()!!
                val curOp = plan.ops[curIdx]

                // 1. Cascade downward through NEW_DRIVE:* / NEW_LOCAL:* placeholders.
                val produced = producedPlaceholderFor(curOp)
                if (produced != null) {
                    plan.ops.forEachIndexed { candIdx, candOp ->
                        if (candIdx in next) {
                            val req = requiredPlaceholderFor(candOp, moveFileRemoteIdxByDriveId, currentSelected)
                            if (req == produced && next.remove(candIdx)) {
                                removed.add(candIdx)
                                queue.add(candIdx)
                            }
                        }
                    }
                }

                // 2. Cascade upward from unchecked TrashRemote* to ancestor TrashRemoteFolder.
                val remoteParentId = when (curOp) {
                    is SyncOp.TrashRemoteFile -> curOp.remoteFile.parentDriveId
                    is SyncOp.TrashRemoteFolder -> curOp.remoteFolder.parentDriveId
                    else -> null
                }
                if (remoteParentId != null) {
                    val parentFolderIdx = trashRemoteFolderIdxByDriveId[remoteParentId]
                    if (parentFolderIdx != null && next.remove(parentFolderIdx)) {
                        removed.add(parentFolderIdx)
                        queue.add(parentFolderIdx)
                    }
                }

                // 3. Cascade upward from unchecked TrashLocal* to ancestor TrashLocalFolder.
                val localParentId = when (curOp) {
                    is SyncOp.TrashLocalFile -> curOp.localFile.parentLocalId
                    is SyncOp.TrashLocalFolder -> curOp.localFolder.parentLocalId
                    else -> null
                }
                if (localParentId != null) {
                    val parentFolderIdx = trashLocalFolderIdxByLocalId[localParentId]
                    if (parentFolderIdx != null && next.remove(parentFolderIdx)) {
                        removed.add(parentFolderIdx)
                        queue.add(parentFolderIdx)
                    }
                }
            }
            val autoRemoved = (currentSelected - next - setOf(opIndex)).size
            return SelectionToggleResult(selectedOpIndices = next, autoRemovedCount = autoRemoved)
        } else {
            val queue = ArrayDeque<Int>()
            if (next.add(opIndex)) {
                queue.add(opIndex)
            }
            while (queue.isNotEmpty()) {
                val curIdx = queue.pollFirst()!!
                val curOp = plan.ops[curIdx]

                // 1. Cascade upward through required NEW_DRIVE:* / NEW_LOCAL:* ancestor folders.
                val reqPlaceholder = requiredPlaceholderFor(curOp, moveFileRemoteIdxByDriveId, next)
                if (reqPlaceholder != null) {
                    val prodIdx = placeholderToProducer[reqPlaceholder]
                    if (prodIdx != null && next.add(prodIdx)) {
                        queue.add(prodIdx)
                    }
                }

                // 2. Cascade downward when re-checking TrashRemoteFolder to include its trashed children.
                if (curOp is SyncOp.TrashRemoteFolder) {
                    for (childIdx in trashRemoteChildrenByParent[curOp.remoteFolder.driveId].orEmpty()) {
                        if (next.add(childIdx)) queue.add(childIdx)
                    }
                }

                // 3. Cascade downward when re-checking TrashLocalFolder to include its trashed children.
                if (curOp is SyncOp.TrashLocalFolder) {
                    for (childIdx in trashLocalChildrenByParent[curOp.localFolder.localId].orEmpty()) {
                        if (next.add(childIdx)) queue.add(childIdx)
                    }
                }
            }
            val autoAdded = (next - currentSelected - setOf(opIndex)).size
            return SelectionToggleResult(selectedOpIndices = next, autoAddedCount = autoAdded)
        }
    }

    /**
     * Filters [plan] strictly to [selectedOpIndices] while enforcing every safety invariant (Item 25):
     * - Drops unselected visible ops completely so `DriveSyncStore` Base rows remain untouched.
     * - Defensively drops any op whose `CreateFolder*` placeholder producer is not selected.
     * - Defensively drops any `Trash*Folder` if any descendant `Trash*` op is not selected.
     * - Rewrites `UploadUpdateFile` back to `(remoteFile.parentDriveId, remoteFile.name)` whenever
     *   a paired `MoveOrRenameFileRemote` for the same `driveFileId` was excluded (preventing silent
     *   re-application of a cancelled rename or dangling `NEW_DRIVE:*` reference).
     * - Excludes any `CleanupStaleFileLink` paired with an excluded `UploadNewFile` (`localId`) or
     *   `DownloadNewFile` (`driveId`), while keeping independent silent maintenance ops.
     * - Recomputes all `SyncPlan` counters and re-indexes `PreviewItem.opIndex`.
     */
    internal fun filterSyncPlan(plan: SyncPlan, selectedOpIndices: Set<Int>): SyncPlan {
        val keptVisible = selectedOpIndices.filterTo(LinkedHashSet()) { idx ->
            idx in plan.ops.indices && !isSilentOp(plan.ops[idx])
        }

        val placeholderToProducer = HashMap<String, Int>()
        val moveFileRemoteIdxByDriveId = HashMap<String, Int>()
        val trashRemoteFolderIdxByDriveId = HashMap<String, Int>()
        val trashLocalFolderIdxByLocalId = HashMap<String, Int>()

        plan.ops.forEachIndexed { idx, op ->
            producedPlaceholderFor(op)?.let { placeholderToProducer[it] = idx }
            when (op) {
                is SyncOp.MoveOrRenameFileRemote -> moveFileRemoteIdxByDriveId[op.remoteFile.driveId] = idx
                is SyncOp.TrashRemoteFolder -> trashRemoteFolderIdxByDriveId[op.remoteFolder.driveId] = idx
                is SyncOp.TrashLocalFolder -> trashLocalFolderIdxByLocalId[op.localFolder.localId] = idx
                else -> Unit
            }
        }

        // 1. Defensively enforce CreateFolder* placeholder closure.
        var changed = true
        while (changed) {
            changed = false
            val toDrop = ArrayList<Int>()
            for (idx in keptVisible) {
                val op = plan.ops[idx]
                // UploadUpdateFile with an unselected MoveOrRenameFileRemote will be rewritten below
                // to op.remoteFile.parentDriveId, so only require placeholder when no Move op exists
                // or the Move op is still selected.
                val req = requiredPlaceholderFor(op, moveFileRemoteIdxByDriveId, keptVisible) ?: continue
                val prodIdx = placeholderToProducer[req]
                if (prodIdx != null && prodIdx !in keptVisible) {
                    toDrop.add(idx)
                }
            }
            if (toDrop.isNotEmpty()) {
                keptVisible.removeAll(toDrop.toSet())
                changed = true
            }
        }

        // 2. Defensively enforce Trash*Folder closure (if any child trash is unselected, drop ancestor folder trash).
        fun dropRemoteTrashAncestors(startParentId: String) {
            var cur: String? = startParentId
            var guard = 0
            while (cur != null && guard++ < 256) {
                val folderIdx = trashRemoteFolderIdxByDriveId[cur] ?: break
                keptVisible.remove(folderIdx)
                val folderOp = plan.ops[folderIdx] as? SyncOp.TrashRemoteFolder ?: break
                cur = folderOp.remoteFolder.parentDriveId
            }
        }
        fun dropLocalTrashAncestors(startParentId: String) {
            var cur: String? = startParentId
            var guard = 0
            while (cur != null && guard++ < 256) {
                val folderIdx = trashLocalFolderIdxByLocalId[cur] ?: break
                keptVisible.remove(folderIdx)
                val folderOp = plan.ops[folderIdx] as? SyncOp.TrashLocalFolder ?: break
                cur = folderOp.localFolder.parentLocalId
            }
        }
        plan.ops.forEachIndexed { idx, op ->
            if (idx !in keptVisible) {
                when (op) {
                    is SyncOp.TrashRemoteFile -> dropRemoteTrashAncestors(op.remoteFile.parentDriveId)
                    is SyncOp.TrashRemoteFolder -> dropRemoteTrashAncestors(op.remoteFolder.parentDriveId)
                    is SyncOp.TrashLocalFile -> dropLocalTrashAncestors(op.localFile.parentLocalId)
                    is SyncOp.TrashLocalFolder -> dropLocalTrashAncestors(op.localFolder.parentLocalId)
                    else -> Unit
                }
            }
        }

        // 3. Identify unselected rescue transfers so their paired CleanupStaleFileLink stays untouched.
        val unselectedUploadNewLocalIds = HashSet<String>()
        val unselectedDownloadNewDriveIds = HashSet<String>()
        val selectedPlaceholders = HashSet<String>()
        plan.ops.forEachIndexed { idx, op ->
            if (idx in keptVisible) {
                producedPlaceholderFor(op)?.let { selectedPlaceholders.add(it) }
            } else {
                when (op) {
                    is SyncOp.UploadNewFile -> unselectedUploadNewLocalIds.add(op.localFile.localId)
                    is SyncOp.DownloadNewFile -> unselectedDownloadNewDriveIds.add(op.remoteFile.driveId)
                    else -> Unit
                }
            }
        }

        // 4. Assemble filtered ops in original topological order, applying UploadUpdateFile rewrite when needed.
        val filteredOps = ArrayList<SyncOp>(plan.ops.size)
        val oldToNewOpIdx = HashMap<Int, Int>(keptVisible.size)
        plan.ops.forEachIndexed { oldIdx, op ->
            when (op) {
                is SyncOp.CleanupStaleFileLink -> {
                    if (op.localId !in unselectedUploadNewLocalIds && op.driveId !in unselectedDownloadNewDriveIds) {
                        filteredOps.add(op)
                    }
                }
                is SyncOp.CleanupStaleFolderLink -> {
                    filteredOps.add(op)
                }
                is SyncOp.LinkFolderSilent -> {
                    if (!op.targetParentDriveId.startsWith(NEW_DRIVE_PREFIX) || op.targetParentDriveId in selectedPlaceholders) {
                        filteredOps.add(op)
                    }
                }
                is SyncOp.LinkFileSilent -> {
                    if (!op.targetParentDriveId.startsWith(NEW_DRIVE_PREFIX) || op.targetParentDriveId in selectedPlaceholders) {
                        filteredOps.add(op)
                    }
                }
                else -> {
                    if (oldIdx !in keptVisible) return@forEachIndexed
                    val emittedOp = if (op is SyncOp.UploadUpdateFile) {
                        val moveIdx = moveFileRemoteIdxByDriveId[op.remoteFile.driveId]
                        val moveExcluded = moveIdx != null && moveIdx !in keptVisible
                        val placeholderMissing = op.targetParentDriveId.startsWith(NEW_DRIVE_PREFIX) &&
                            op.targetParentDriveId !in selectedPlaceholders
                        if (moveExcluded || placeholderMissing) {
                            op.copy(
                                targetParentDriveId = op.remoteFile.parentDriveId,
                                targetDriveName = op.remoteFile.name,
                            )
                        } else {
                            op
                        }
                    } else {
                        op
                    }
                    oldToNewOpIdx[oldIdx] = filteredOps.size
                    filteredOps.add(emittedOp)
                }
            }
        }

        // 5. Filter & re-index previewItems preserving sort order, and recompute plan counters.
        val filteredPreview = plan.previewItems.mapNotNull { item ->
            val newIdx = oldToNewOpIdx[item.opIndex] ?: return@mapNotNull null
            item.copy(opIndex = newIdx)
        }

        var uploadCount = 0
        var downloadCount = 0
        var moveRenameCount = 0
        var deleteRemoteCount = 0
        var deleteLocalCount = 0
        var conflictCount = 0
        var annotatedLocalDeleteCount = 0

        for (op in filteredOps) {
            when (op) {
                is SyncOp.UploadNewFile,
                is SyncOp.UploadUpdateFile,
                is SyncOp.CreateFolderRemote,
                -> uploadCount++
                is SyncOp.DownloadNewFile,
                is SyncOp.DownloadUpdateFile,
                is SyncOp.CreateFolderLocal,
                -> downloadCount++
                is SyncOp.MoveOrRenameFolderRemote,
                is SyncOp.MoveOrRenameFolderLocal,
                is SyncOp.MoveOrRenameFileRemote,
                is SyncOp.MoveOrRenameFileLocal,
                -> moveRenameCount++
                is SyncOp.TrashRemoteFile,
                is SyncOp.TrashRemoteFolder,
                -> deleteRemoteCount++
                is SyncOp.TrashLocalFile -> {
                    deleteLocalCount++
                    if (op.localFile.isAnnotatedPdf) annotatedLocalDeleteCount++
                }
                is SyncOp.TrashLocalFolder -> deleteLocalCount++
                is SyncOp.ConflictCopyRemote -> conflictCount++
                is SyncOp.LinkFolderSilent,
                is SyncOp.LinkFileSilent,
                is SyncOp.CleanupStaleFolderLink,
                is SyncOp.CleanupStaleFileLink,
                -> Unit
            }
        }

        return plan.copy(
            ops = filteredOps,
            previewItems = filteredPreview,
            uploadCount = uploadCount,
            downloadCount = downloadCount,
            moveRenameCount = moveRenameCount,
            deleteRemoteCount = deleteRemoteCount,
            deleteLocalCount = deleteLocalCount,
            conflictCount = conflictCount,
            annotatedLocalDeleteCount = annotatedLocalDeleteCount,
        )
    }

    // --- Pure 3-Way Snapshot & Plan Data Classes (Android-independent for unit testing) ---

    data class BaseFolder(
        val localId: String,
        val localParentId: String,
        val driveId: String,
        val driveParentId: String,
        val localName: String,
        val driveName: String,
        val lastSyncedAt: Long = 0L,
        val pendingRemoteRename: Boolean = false,
        val localRenamedAt: Long = 0L,
        val pendingRemoteMove: Boolean = false,
    )

    data class BaseFile(
        val localId: String,
        val localParentId: String,
        val driveId: String,
        val driveParentId: String,
        val localName: String,
        val driveName: String,
        val localMd5: String,
        val driveMd5: String,
        val localModified: Long,
        val driveModified: Long,
        val localSize: Long,
        val lastSyncedAt: Long,
        val pendingRemoteRename: Boolean = false,
        val localRenamedAt: Long = 0L,
        val pendingRemoteMove: Boolean = false,
        val isCanvas: Boolean = false,
        val isMarkdown: Boolean = DocumentKind.ofName(localName) == DocumentKind.MARKDOWN ||
            DocumentKind.ofName(driveName) == DocumentKind.MARKDOWN,
    )

    data class LocalFolderNode(
        val localId: String,
        val parentLocalId: String,
        val name: String,
        val modified: Long,
        val depth: Int,
        val isLocalOnlyGhost: Boolean = false,
    )

    data class LocalFileNode(
        val localId: String,
        val parentLocalId: String,
        val name: String,
        val size: Long,
        val modified: Long,
        val cleanMd5: String,
        val isAnnotatedPdf: Boolean = false,
        val isCanvas: Boolean = false,
    ) {
        val isMarkdown: Boolean get() = DocumentKind.ofName(name) == DocumentKind.MARKDOWN
    }

    data class RemoteFolderNode(
        val driveId: String,
        val parentDriveId: String,
        val name: String,
        val modified: Long,
        val depth: Int,
    )

    data class RemoteFileNode(
        val driveId: String,
        val parentDriveId: String,
        val name: String,
        val md5: String,
        val size: Long,
        val modified: Long,
        val mimeType: String = "application/pdf",
        val isCanvasExport: Boolean = false,
    ) {
        val isMarkdown: Boolean
            get() = DocumentKind.ofName(name) == DocumentKind.MARKDOWN ||
                mimeType.equals(MIME_MARKDOWN, ignoreCase = true)
    }

    sealed class SyncOp {
        data class CreateFolderRemote(
            val localFolder: LocalFolderNode,
            val targetParentDriveId: String,
            val drivePlaceholder: String,
        ) : SyncOp()

        data class CreateFolderLocal(
            val remoteFolder: RemoteFolderNode,
            val targetParentLocalId: String,
            val localPlaceholder: String,
        ) : SyncOp()

        data class MoveOrRenameFolderRemote(
            val base: BaseFolder,
            val localFolder: LocalFolderNode,
            val remoteFolder: RemoteFolderNode,
            val newDriveParentId: String?,
            val newDriveName: String?,
        ) : SyncOp()

        data class MoveOrRenameFolderLocal(
            val base: BaseFolder,
            val localFolder: LocalFolderNode,
            val remoteFolder: RemoteFolderNode,
            val newLocalParentId: String?,
            val newLocalName: String?,
        ) : SyncOp()

        data class MoveOrRenameFileRemote(
            val base: BaseFile,
            val localFile: LocalFileNode,
            val remoteFile: RemoteFileNode,
            val newDriveParentId: String?,
            val newDriveName: String?,
        ) : SyncOp()

        data class MoveOrRenameFileLocal(
            val base: BaseFile,
            val localFile: LocalFileNode,
            val remoteFile: RemoteFileNode,
            val newLocalParentId: String?,
            val newLocalName: String?,
        ) : SyncOp()

        data class UploadNewFile(
            val localFile: LocalFileNode,
            val targetParentDriveId: String,
            val targetDriveName: String = driveNameForLocal(localFile.name),
        ) : SyncOp()

        data class UploadUpdateFile(
            val localFile: LocalFileNode,
            val remoteFile: RemoteFileNode,
            val targetParentDriveId: String,
            val targetDriveName: String,
        ) : SyncOp()

        data class DownloadNewFile(
            val remoteFile: RemoteFileNode,
            val targetParentLocalId: String,
        ) : SyncOp()

        data class DownloadUpdateFile(
            val localFile: LocalFileNode,
            val remoteFile: RemoteFileNode,
        ) : SyncOp()

        data class ConflictCopyRemote(
            val localFile: LocalFileNode,
            val remoteFile: RemoteFileNode,
            val uploadLocalCleanAfter: Boolean,
        ) : SyncOp()

        data class TrashRemoteFile(
            val remoteFile: RemoteFileNode,
            val base: BaseFile,
        ) : SyncOp()

        data class TrashLocalFile(
            val localFile: LocalFileNode,
            val base: BaseFile,
        ) : SyncOp()

        data class TrashRemoteFolder(
            val remoteFolder: RemoteFolderNode,
            val base: BaseFolder,
        ) : SyncOp()

        data class TrashLocalFolder(
            val localFolder: LocalFolderNode,
            val base: BaseFolder,
        ) : SyncOp()

        /** Silent metadata-only links (initial match with identical MD5 or refreshed metadata). */
        data class LinkFolderSilent(
            val localFolder: LocalFolderNode,
            val remoteFolder: RemoteFolderNode,
            val targetParentDriveId: String,
        ) : SyncOp()

        data class LinkFileSilent(
            val localFile: LocalFileNode,
            val remoteFile: RemoteFileNode,
            val targetParentDriveId: String,
        ) : SyncOp()

        data class CleanupStaleFolderLink(val localId: String, val driveId: String) : SyncOp()
        data class CleanupStaleFileLink(val localId: String, val driveId: String) : SyncOp()
    }

    data class SyncPlan(
        val scopeKey: String,
        val treeUri: String,
        val rootLocalId: String,
        val rootLocalName: String,
        val rootDriveId: String,
        val isInitialSync: Boolean,
        val ops: List<SyncOp>,
        val previewItems: List<PreviewItem>,
        val uploadCount: Int,
        val downloadCount: Int,
        val moveRenameCount: Int,
        val deleteRemoteCount: Int,
        val deleteLocalCount: Int,
        val conflictCount: Int,
        val annotatedLocalDeleteCount: Int,
        val skippedCount: Int,
    ) {
        val hasVisibleChanges: Boolean get() = previewItems.isNotEmpty()
        val hasSilentUpdates: Boolean get() = ops.any {
            it is SyncOp.LinkFolderSilent ||
                it is SyncOp.LinkFileSilent ||
                it is SyncOp.CleanupStaleFolderLink ||
                it is SyncOp.CleanupStaleFileLink
        }
    }

    interface Callbacks {
        fun onProgress(progress: SyncProgress)

        /**
         * Called whenever a remote rename or move is applied locally so open tabs, recents, pins,
         * and explorer navigation stack follow the new URI/name.
         */
        fun onLocalRenamedOrMoved(
            oldDocId: String,
            newDocId: String,
            oldUri: String,
            newUri: String,
            newName: String,
        ) {}

        /** Called when an existing local file's binary content is updated from Drive. */
        fun onLocalContentUpdated(docUri: String) {}

        /** Called when a local file or folder is moved to Trash / deleted by Drive sync. */
        fun onLocalDeleted(docId: String, docUri: String, isDir: Boolean) {}

        /**
         * Moves a local file or folder to the app's Trash (preferred) or deletes it if Trash is disabled.
         * Returns `true` if the item was removed from its synced location.
         */
        suspend fun trashLocalItem(
            docId: String,
            parentDocId: String,
            name: String,
            isDir: Boolean,
        ): Boolean
    }

    private data class RenamedLocal(
        val uri: Uri,
        val docId: String,
        val actualName: String,
    )

    private class PreparedUpload(
        val driveName: String,
        val mimeType: String,
        val md5: String,
        val size: Long,
        val tempFile: File?,
        val rawUri: Uri?,
        val isDerivedFromNote: Boolean,
        val appProperties: Map<String, String>? = null,
    ) {
        fun openInput(context: Context): InputStream = when {
            tempFile != null -> FileInputStream(tempFile)
            rawUri != null -> context.contentResolver.openInputStream(rawUri)
                ?: throw IOException("Cannot read $driveName")
            else -> throw IOException("No upload stream available for $driveName")
        }

        fun cleanup() {
            tempFile?.let { runCatching { it.delete() } }
        }
    }

    internal data class PostLocalMoveBase(
        val driveParentId: String,
        val driveName: String,
        val pendingRemoteMove: Boolean,
        val pendingRemoteRename: Boolean,
    )

    internal fun resolvePostLocalMoveBase(
        baseDriveParentId: String,
        baseDriveName: String,
        basePendingRemoteMove: Boolean,
        basePendingRemoteRename: Boolean,
        remoteParentDriveId: String,
        remoteName: String,
        moveSucceeded: Boolean,
        renameSucceeded: Boolean,
    ): PostLocalMoveBase = PostLocalMoveBase(
        driveParentId = if (moveSucceeded) remoteParentDriveId else baseDriveParentId,
        driveName = if (renameSucceeded) remoteName else baseDriveName,
        pendingRemoteMove = if (moveSucceeded) false else basePendingRemoteMove,
        pendingRemoteRename = if (renameSucceeded) false else basePendingRemoteRename,
    )

    private inline fun <T> withDriveToken(
        getToken: (forceRefresh: Boolean) -> String,
        block: (token: String) -> T,
    ): T {
        val token = getToken(false)
        return try {
            block(token)
        } catch (e: GoogleDriveApi.HttpStatusException) {
            if (e.code != 401) throw e
            val refreshed = getToken(true)
            block(refreshed)
        }
    }

    // ============================================================================================
    // PHASE 1: SCAN & BUILD 3-WAY SYNC PLAN (Read-Only, Fast, Cancellable)
    // ============================================================================================

    /**
     * Scans the entire local workspace root (`rootLocalDocId`) and Google Drive root folder (`AllamNotes`),
     * compares them against the `Base` snapshot in [DriveSyncStore], and builds a previewable [SyncPlan].
     * Makes ZERO mutations on Drive or local disk (except ensuring the Drive root folder exists).
     */
    suspend fun prepareSyncPlan(
        context: Context,
        treeUri: String,
        rootLocalDocId: String,
        rootLocalName: String,
        cancelled: () -> Boolean,
        onProgress: (SyncProgress) -> Unit,
    ): Result<SyncPlan> = runCatching {
        val store = DriveSyncStore.get(context)
        val tree = Uri.parse(treeUri)
        val creds = DriveAuthManager.load(context)
        val getToken: (Boolean) -> String = { force -> DriveAuthManager.getValidAccessToken(context, forceRefresh = force) }

        fun emit(phase: String, detail: String, processed: Int = 0, total: Int = 0) {
            onProgress(
                SyncProgress(
                    phase = phase,
                    detail = detail,
                    processed = processed,
                    total = total,
                    uploaded = 0,
                    downloaded = 0,
                    moved = 0,
                    conflicts = 0,
                ),
            )
        }

        fun checkCancelled() {
            if (cancelled()) throw GoogleDriveApi.CancelledException()
        }

        // 1. Ensure the AllamNotes Drive root folder exists.
        emit("Connecting", "Checking Google Drive folder…")
        checkCancelled()
        val rootDriveId = ensureAppRootFolder(context, getToken)
        val scopeKey = "${creds.userEmail.lowercase()}|$rootDriveId|$treeUri"
        val isInitialSync = !store.isScopeInitialized(scopeKey)

        // Load Base snapshot (empty on initial sync or scope switch).
        val baseFolders = if (isInitialSync) {
            emptyList()
        } else {
            store.getAllFolderLinks()
                .filter { it.localFolderId != rootLocalDocId && it.driveFolderId != rootDriveId }
                .map {
                    BaseFolder(
                        localId = it.localFolderId,
                        localParentId = it.localParentId.ifBlank { rootLocalDocId },
                        driveId = it.driveFolderId,
                        driveParentId = it.driveParentId.ifBlank { rootDriveId },
                        localName = it.folderName,
                        driveName = it.driveName.ifBlank { it.folderName },
                        lastSyncedAt = it.lastSyncedAt,
                        pendingRemoteRename = it.pendingRemoteRename,
                        localRenamedAt = it.localRenamedAt,
                        pendingRemoteMove = it.pendingRemoteMove,
                    )
                }
        }
        val baseFiles = if (isInitialSync) {
            emptyList()
        } else {
            store.getAllFileLinks().map {
                BaseFile(
                    localId = it.localFileId,
                    localParentId = it.localParentId.ifBlank { rootLocalDocId },
                    driveId = it.driveFileId,
                    driveParentId = it.driveParentId.ifBlank { rootDriveId },
                    localName = it.fileName,
                    driveName = it.driveName.ifBlank { driveNameForLocal(it.fileName) },
                    localMd5 = it.localMd5,
                    driveMd5 = it.driveMd5,
                    localModified = it.localModified,
                    driveModified = it.driveModified,
                    localSize = it.localSize,
                    lastSyncedAt = it.lastSyncedAt,
                    pendingRemoteRename = it.pendingRemoteRename,
                    localRenamedAt = it.localRenamedAt,
                    pendingRemoteMove = it.pendingRemoteMove,
                    isCanvas = it.isCanvas,
                    isMarkdown = it.isMarkdown,
                )
            }
        }

        // 2. Scan full Drive tree under rootDriveId (BFS with cycle guard).
        emit("Scanning Drive", creds.rootFolderName)
        val remoteFolders = ArrayList<RemoteFolderNode>()
        val remoteFiles = ArrayList<RemoteFileNode>()
        val visitedDriveFolders = HashSet<String>().apply { add(rootDriveId) }
        val driveQueue = ArrayDeque<Triple<String, String, Int>>().apply {
            add(Triple(rootDriveId, creds.rootFolderName, 0))
        }
        while (driveQueue.isNotEmpty()) {
            checkCancelled()
            val (folderId, folderName, depth) = driveQueue.removeFirst()
            emit("Scanning Drive", folderName)
            val children = withDriveToken(getToken) { tok ->
                GoogleDriveApi.listChildren(tok, folderId, cancelled)
            }
            for (child in children) {
                if (child.trashed) continue
                if (child.isFolder) {
                    if (!visitedDriveFolders.add(child.id)) continue
                    remoteFolders.add(
                        RemoteFolderNode(
                            driveId = child.id,
                            parentDriveId = folderId,
                            name = child.name,
                            modified = child.modifiedTimeMs,
                            depth = depth + 1,
                        ),
                    )
                    driveQueue.add(Triple(child.id, child.name, depth + 1))
                } else if (isSupportedSyncFile(child.name, child.mimeType)) {
                    remoteFiles.add(
                        RemoteFileNode(
                            driveId = child.id,
                            parentDriveId = folderId,
                            name = child.name,
                            md5 = child.md5Checksum,
                            size = child.size,
                            modified = child.modifiedTimeMs,
                            mimeType = child.mimeType,
                            isCanvasExport = child.appProperties[APP_PROP_ORIGIN] == ORIGIN_XCANVAS,
                        ),
                    )
                }
            }
        }

        // 3. Scan full local workspace tree under rootLocalDocId (.pdf, .md, .markdown, .xcanvas + folders).
        emit("Scanning Device", rootLocalName)
        val rawLocalFolders = ArrayList<RawLocalDir>()
        val rawLocalFiles = ArrayList<RawLocalFile>()
        val baseFolderIdSet = baseFolders.mapTo(HashSet()) { it.localId }
        val baseFileByLocalId = baseFiles.associateBy { it.localId }
        val remoteNamesByLower = remoteFiles.mapTo(HashSet()) { syncNameForRemote(it).lowercase() }
        val remoteCanvasNamesByLower = remoteFiles
            .filter { it.isCanvasExport }
            .mapTo(HashSet()) { ensurePdfExtension(sanitizeName(it.name)).lowercase() }

        val localQueue = ArrayDeque<Triple<String, String, Int>>().apply {
            add(Triple(rootLocalDocId, rootLocalName, 0))
        }
        val directSyncableCount = HashMap<String, Int>()
        val directIgnoredCount = HashMap<String, Int>()

        while (localQueue.isNotEmpty()) {
            checkCancelled()
            val (dirId, dirName, depth) = localQueue.removeFirst()
            emit("Scanning Device", dirName)
            val scan = scanLocalDirectory(context, tree, dirId)
            directSyncableCount[dirId] = scan.files.size
            directIgnoredCount[dirId] = scan.ignoredCount

            for (sub in scan.dirs) {
                rawLocalFolders.add(
                    RawLocalDir(
                        localId = sub.docId,
                        parentLocalId = dirId,
                        name = sub.name,
                        modified = sub.modified,
                        depth = depth + 1,
                    ),
                )
                localQueue.add(Triple(sub.docId, sub.name, depth + 1))
            }
            for (file in scan.files) {
                rawLocalFiles.add(
                    RawLocalFile(
                        localId = file.docId,
                        docUri = file.docUri,
                        parentLocalId = dirId,
                        name = file.name,
                        size = file.size,
                        modified = file.modified,
                        isCanvas = file.isCanvas,
                        isMarkdown = file.isMarkdown,
                    ),
                )
            }
        }

        // Compute bottom-up ghost status: a folder holding ONLY ignored files (.xnote/.docx)
        // and zero syncable files (.pdf/.md/.markdown/.xcanvas) (and not previously synced) is a local-only ghost
        // so we never create an empty Drive folder.
        val hasSyncableInSubtree = HashMap<String, Boolean>()
        val hasIgnoredInSubtree = HashMap<String, Boolean>()
        val childrenByParent = rawLocalFolders.groupBy { it.parentLocalId }
        for (dir in rawLocalFolders.sortedByDescending { it.depth }) {
            val childDirs = childrenByParent[dir.localId].orEmpty()
            val syncableHere = (directSyncableCount[dir.localId] ?: 0) > 0 || childDirs.any { hasSyncableInSubtree[it.localId] == true }
            val ignoredHere = (directIgnoredCount[dir.localId] ?: 0) > 0 || childDirs.any { hasIgnoredInSubtree[it.localId] == true }
            hasSyncableInSubtree[dir.localId] = syncableHere
            hasIgnoredInSubtree[dir.localId] = ignoredHere
        }

        val localFolders = rawLocalFolders.map { dir ->
            val ghost = dir.localId !in baseFolderIdSet &&
                hasSyncableInSubtree[dir.localId] != true &&
                hasIgnoredInSubtree[dir.localId] == true
            LocalFolderNode(
                localId = dir.localId,
                parentLocalId = dir.parentLocalId,
                name = dir.name,
                modified = dir.modified,
                depth = dir.depth,
                isLocalOnlyGhost = ghost,
            )
        }

        // 4. Smart lazy MD5 calculation: skip hashing completely when local (modified, size) matches Base!
        val localFiles = ArrayList<LocalFileNode>(rawLocalFiles.size)
        val totalFiles = rawLocalFiles.size
        for ((idx, entry) in rawLocalFiles.withIndex()) {
            checkCancelled()
            val base = baseFileByLocalId[entry.localId]
            val metadataUnchanged = base != null &&
                base.localMd5.isNotBlank() &&
                base.localModified == entry.modified &&
                base.localSize == entry.size

            val isAnnotated: Boolean
            val cleanMd5: String

            if (entry.isMarkdown) {
                isAnnotated = false
                cleanMd5 = if (metadataUnchanged) {
                    base!!.localMd5
                } else {
                    val needsHash = base != null || sanitizeName(entry.name).lowercase() in remoteNamesByLower
                    if (needsHash) {
                        emit("Checking files", entry.name, idx + 1, totalFiles)
                        computeUriMd5(context, entry.docUri, cancelled)
                    } else {
                        ""
                    }
                }
            } else if (entry.isCanvas) {
                isAnnotated = false
                if (metadataUnchanged) {
                    cleanMd5 = base!!.localMd5
                } else {
                    val defaultDriveLower = driveNameForLocal(entry.name).lowercase()
                    val fallbackDriveLower = canvasConflictDriveName(entry.name).lowercase()
                    val needsHash = base != null ||
                        defaultDriveLower in remoteCanvasNamesByLower ||
                        fallbackDriveLower in remoteCanvasNamesByLower
                    if (needsHash) {
                        emit("Checking files", entry.name, idx + 1, totalFiles)
                        cleanMd5 = runCatching { computeUriMd5(context, entry.docUri, cancelled) }.getOrDefault("")
                    } else {
                        cleanMd5 = ""
                    }
                }
            } else if (metadataUnchanged) {
                cleanMd5 = base!!.localMd5
                // Only inspect annotation status if the remote counterpart is missing or changed
                // (so unchanged files require ZERO disk reads!).
                val remoteStillSame = remoteFiles.any {
                    it.driveId == base.driveId &&
                        it.md5.equals(base.driveMd5, ignoreCase = true)
                }
                isAnnotated = if (remoteStillSame) false else isAnnotatedXnotesPdf(context, entry.docUri)
            } else {
                val needsHash = base != null || sanitizeName(entry.name).lowercase() in remoteNamesByLower
                if (needsHash) {
                    emit("Checking files", entry.name, idx + 1, totalFiles)
                    val inspected = inspectAndHashPdf(context, entry.docUri, cancelled)
                    isAnnotated = inspected.first
                    cleanMd5 = inspected.second.orEmpty()
                } else {
                    // Brand-new local PDF with no remote filename match: defer hashing until upload!
                    isAnnotated = false
                    cleanMd5 = ""
                }
            }

            localFiles.add(
                LocalFileNode(
                    localId = entry.localId,
                    parentLocalId = entry.parentLocalId,
                    name = entry.name,
                    size = entry.size,
                    modified = entry.modified,
                    cleanMd5 = cleanMd5,
                    isAnnotatedPdf = isAnnotated,
                    isCanvas = entry.isCanvas,
                ),
            )
        }

        // 5. Build the pure 3-way SyncPlan!
        emit("Planning sync", "Comparing device and Google Drive…")
        buildSyncPlan(
            scopeKey = scopeKey,
            treeUri = treeUri,
            rootLocalId = rootLocalDocId,
            rootLocalName = rootLocalName,
            rootDriveId = rootDriveId,
            isInitialSync = isInitialSync,
            baseFolders = baseFolders,
            baseFiles = baseFiles,
            localFolders = localFolders,
            localFiles = localFiles,
            remoteFolders = remoteFolders,
            remoteFiles = remoteFiles,
        )
    }

    // ============================================================================================
    // PURE 3-WAY PLANNER (Deterministic, Android-Free, Fully Unit-Testable)
    // ============================================================================================

    internal fun buildSyncPlan(
        scopeKey: String,
        treeUri: String,
        rootLocalId: String,
        rootLocalName: String,
        rootDriveId: String,
        isInitialSync: Boolean,
        baseFolders: List<BaseFolder>,
        baseFiles: List<BaseFile>,
        localFolders: List<LocalFolderNode>,
        localFiles: List<LocalFileNode>,
        remoteFolders: List<RemoteFolderNode>,
        remoteFiles: List<RemoteFileNode>,
    ): SyncPlan {
        val localFolderById = localFolders.associateBy { it.localId }
        val remoteFolderById = remoteFolders.associateBy { it.driveId }
        val localFileById = localFiles.associateBy { it.localId }
        val remoteFileById = remoteFiles.associateBy { it.driveId }

        val folderLocalToDrive = HashMap<String, String>().apply { put(rootLocalId, rootDriveId) }
        val folderDriveToLocal = HashMap<String, String>().apply { put(rootDriveId, rootLocalId) }

        val matchedLocalFolderIds = HashSet<String>()
        val matchedRemoteFolderIds = HashSet<String>()
        val aliveFolderPairs = ArrayList<Triple<BaseFolder, LocalFolderNode, RemoteFolderNode>>()

        val pendingTrashRemoteFolders = LinkedHashMap<String, Pair<RemoteFolderNode, BaseFolder>>()
        val pendingTrashLocalFolders = LinkedHashMap<String, Pair<LocalFolderNode, BaseFolder>>()

        val createFolderRemoteOps = ArrayList<SyncOp.CreateFolderRemote>()
        val createFolderLocalOps = ArrayList<SyncOp.CreateFolderLocal>()
        val moveRenameFolderRemoteOps = ArrayList<SyncOp.MoveOrRenameFolderRemote>()
        val moveRenameFolderLocalOps = ArrayList<SyncOp.MoveOrRenameFolderLocal>()
        val linkFolderSilentOps = ArrayList<SyncOp.LinkFolderSilent>()
        val cleanupFolderOps = ArrayList<SyncOp.CleanupStaleFolderLink>()

        // --- Step 1: Classify Base folders ---
        for (bf in baseFolders) {
            val lf = localFolderById[bf.localId]
            val rf = remoteFolderById[bf.driveId]
            when {
                lf != null && rf != null -> {
                    matchedLocalFolderIds.add(lf.localId)
                    matchedRemoteFolderIds.add(rf.driveId)
                    folderLocalToDrive[lf.localId] = rf.driveId
                    folderDriveToLocal[rf.driveId] = lf.localId
                    aliveFolderPairs.add(Triple(bf, lf, rf))
                }
                lf == null && rf != null -> {
                    matchedRemoteFolderIds.add(rf.driveId)
                    if (!isInitialSync) {
                        pendingTrashRemoteFolders[rf.driveId] = rf to bf
                    }
                }
                lf != null && rf == null -> {
                    matchedLocalFolderIds.add(lf.localId)
                    if (!isInitialSync) {
                        pendingTrashLocalFolders[lf.localId] = lf to bf
                    }
                }
                else -> {
                    cleanupFolderOps.add(SyncOp.CleanupStaleFolderLink(bf.localId, bf.driveId))
                }
            }
        }

        // --- Step 2: Match unmatched local & remote folders top-down (for Initial Merge or same-name creation) ---
        val unmatchedRemoteFoldersByParentAndName = HashMap<Pair<String, String>, ArrayDeque<RemoteFolderNode>>()
        for (rf in remoteFolders.sortedBy { it.depth }) {
            if (rf.driveId in matchedRemoteFolderIds) continue
            val key = rf.parentDriveId to sanitizeName(rf.name).lowercase()
            unmatchedRemoteFoldersByParentAndName.getOrPut(key) { ArrayDeque() }.add(rf)
        }

        // First pass: pair unmatched local folders against unmatched remote folders at the same mapped parent.
        val stillUnmatchedLocalFolders = ArrayList<LocalFolderNode>()
        for (lf in localFolders.sortedBy { it.depth }) {
            if (lf.localId in matchedLocalFolderIds) continue
            val mappedParentDrive = folderLocalToDrive[lf.parentLocalId]
            if (mappedParentDrive != null && !mappedParentDrive.startsWith(NEW_DRIVE_PREFIX)) {
                val key = mappedParentDrive to sanitizeName(lf.name).lowercase()
                val queue = unmatchedRemoteFoldersByParentAndName[key]
                val rf = queue?.pollFirst()
                if (rf != null) {
                    matchedLocalFolderIds.add(lf.localId)
                    matchedRemoteFolderIds.add(rf.driveId)
                    folderLocalToDrive[lf.localId] = rf.driveId
                    folderDriveToLocal[rf.driveId] = lf.localId
                    linkFolderSilentOps.add(SyncOp.LinkFolderSilent(lf, rf, mappedParentDrive))
                    continue
                }
            }
            stillUnmatchedLocalFolders.add(lf)
        }

        // Helper to rescue a local folder slated for deletion if a new local file or subfolder inside it needs Drive.
        fun ensureLocalFolderMappedToDrive(localFolderId: String): String {
            folderLocalToDrive[localFolderId]?.let { return it }
            if (localFolderId == rootLocalId) return rootDriveId
            val trashed = pendingTrashLocalFolders.remove(localFolderId)
            val lf = trashed?.first ?: localFolderById[localFolderId] ?: return rootDriveId
            val parentDrive = ensureLocalFolderMappedToDrive(lf.parentLocalId)
            val placeholder = "$NEW_DRIVE_PREFIX${lf.localId}"
            folderLocalToDrive[lf.localId] = placeholder
            folderDriveToLocal[placeholder] = lf.localId
            createFolderRemoteOps.add(SyncOp.CreateFolderRemote(lf, parentDrive, placeholder))
            return placeholder
        }

        // Helper to rescue a remote folder slated for deletion if a new remote file or subfolder inside it needs local.
        fun ensureRemoteFolderMappedToLocal(remoteFolderId: String): String {
            folderDriveToLocal[remoteFolderId]?.let { return it }
            if (remoteFolderId == rootDriveId) return rootLocalId
            val trashed = pendingTrashRemoteFolders.remove(remoteFolderId)
            val rf = trashed?.first ?: remoteFolderById[remoteFolderId] ?: return rootLocalId
            val parentLocal = ensureRemoteFolderMappedToLocal(rf.parentDriveId)
            val placeholder = "$NEW_LOCAL_PREFIX${rf.driveId}"
            folderDriveToLocal[rf.driveId] = placeholder
            folderLocalToDrive[placeholder] = rf.driveId
            createFolderLocalOps.add(SyncOp.CreateFolderLocal(rf, parentLocal, placeholder))
            return placeholder
        }

        // Create remaining unmatched non-ghost local folders on Drive (top-down).
        for (lf in stillUnmatchedLocalFolders.sortedBy { it.depth }) {
            if (lf.isLocalOnlyGhost) continue
            if (lf.localId in folderLocalToDrive) continue
            ensureLocalFolderMappedToDrive(lf.localId)
        }

        // Create remaining unmatched remote folders locally (top-down), skipping children of deleted-locally folders
        // unless they themselves are brand-new (in which case rescuing their ancestor preserves the new folder!).
        for (rf in remoteFolders.sortedBy { it.depth }) {
            if (rf.driveId in matchedRemoteFolderIds) continue
            if (rf.driveId in folderDriveToLocal) continue
            ensureRemoteFolderMappedToLocal(rf.driveId)
        }

        // --- Step 3: Detect Folder Moves & Renames for all alive-both folders ---
        // Build ancestor check maps to guard against folder move cycles.
        val localParentOf = localFolders.associate { it.localId to it.parentLocalId }
        val remoteParentOf = remoteFolders.associate { it.driveId to it.parentDriveId }

        fun isLocalAncestor(ancestorId: String, nodeId: String): Boolean {
            var cur: String? = nodeId
            var guard = 0
            while (cur != null && cur != rootLocalId && guard++ < 256) {
                if (cur == ancestorId) return true
                cur = localParentOf[cur]
            }
            return false
        }

        fun isRemoteAncestor(ancestorId: String, nodeId: String): Boolean {
            var cur: String? = nodeId
            var guard = 0
            while (cur != null && cur != rootDriveId && guard++ < 256) {
                if (cur == ancestorId) return true
                cur = remoteParentOf[cur]
            }
            return false
        }

        for ((bf, lf, rf) in aliveFolderPairs.sortedBy { it.second.depth }) {
            val mappedDriveParentReadOnly = folderLocalToDrive[lf.parentLocalId]
            val mappedLocalParentReadOnly = folderDriveToLocal[rf.parentDriveId]

            val localMoved = (mappedDriveParentReadOnly != null && mappedDriveParentReadOnly != bf.driveParentId) ||
                (mappedDriveParentReadOnly == null && (lf.parentLocalId != bf.localParentId || bf.pendingRemoteMove))
            val remoteMoved = rf.parentDriveId != bf.driveParentId
            val localRenamed = sanitizeName(lf.name) != sanitizeName(bf.driveName)
            val remoteRenamed = rf.name != bf.driveName

            val localWinsTime = maxOf(bf.localRenamedAt, lf.modified) >= rf.modified

            var pushDriveParent: String? = null
            var pushDriveName: String? = null
            var pullLocalParent: String? = null
            var pullLocalName: String? = null

            if (localMoved || remoteMoved) {
                val pushMove = when {
                    localMoved && !remoteMoved -> true
                    !localMoved && remoteMoved -> false
                    mappedDriveParentReadOnly != null && mappedDriveParentReadOnly == rf.parentDriveId -> false
                    else -> localWinsTime
                }
                if (pushMove) {
                    val targetDriveParent = ensureLocalFolderMappedToDrive(lf.parentLocalId)
                    if (targetDriveParent != rf.parentDriveId && !isRemoteAncestor(rf.driveId, targetDriveParent)) {
                        pushDriveParent = targetDriveParent
                    }
                } else {
                    val targetLocalParent = mappedLocalParentReadOnly ?: ensureRemoteFolderMappedToLocal(rf.parentDriveId)
                    if (targetLocalParent != lf.parentLocalId && !isLocalAncestor(lf.localId, targetLocalParent)) {
                        pullLocalParent = targetLocalParent
                    }
                }
            }

            if (localRenamed || remoteRenamed) {
                val pushRename = when {
                    localRenamed && !remoteRenamed -> true
                    !localRenamed && remoteRenamed -> false
                    sanitizeName(lf.name) == sanitizeName(rf.name) -> false
                    else -> localWinsTime
                }
                if (pushRename && sanitizeName(lf.name) != rf.name) {
                    pushDriveName = sanitizeName(lf.name)
                } else if (!pushRename && sanitizeName(rf.name) != lf.name) {
                    pullLocalName = sanitizeName(rf.name)
                }
            }

            if (pushDriveParent != null || pushDriveName != null) {
                moveRenameFolderRemoteOps.add(
                    SyncOp.MoveOrRenameFolderRemote(bf, lf, rf, pushDriveParent, pushDriveName),
                )
            }
            if (pullLocalParent != null || pullLocalName != null) {
                moveRenameFolderLocalOps.add(
                    SyncOp.MoveOrRenameFolderLocal(bf, lf, rf, pullLocalParent, pullLocalName),
                )
            }
            if (pushDriveParent == null && pushDriveName == null && pullLocalParent == null && pullLocalName == null) {
                // Keep link fresh if localParentId or driveName drifted silently.
                if (bf.localParentId != lf.parentLocalId || bf.driveParentId != rf.parentDriveId || bf.driveName != rf.name) {
                    linkFolderSilentOps.add(SyncOp.LinkFolderSilent(lf, rf, rf.parentDriveId))
                }
            }
        }

        // --- Step 4: Reconcile Files ---
        val matchedLocalFileIds = HashSet<String>()
        val matchedRemoteFileIds = HashSet<String>()

        val moveRenameFileRemoteOps = ArrayList<SyncOp.MoveOrRenameFileRemote>()
        val moveRenameFileLocalOps = ArrayList<SyncOp.MoveOrRenameFileLocal>()
        val uploadNewOps = ArrayList<SyncOp.UploadNewFile>()
        val uploadUpdateOps = ArrayList<SyncOp.UploadUpdateFile>()
        val downloadNewOps = ArrayList<SyncOp.DownloadNewFile>()
        val downloadUpdateOps = ArrayList<SyncOp.DownloadUpdateFile>()
        val conflictOps = ArrayList<SyncOp.ConflictCopyRemote>()
        val trashRemoteFileOps = ArrayList<SyncOp.TrashRemoteFile>()
        val trashLocalFileOps = ArrayList<SyncOp.TrashLocalFile>()
        val linkFileSilentOps = ArrayList<SyncOp.LinkFileSilent>()
        val cleanupFileOps = ArrayList<SyncOp.CleanupStaleFileLink>()
        var skippedCount = 0

        // Name collision indices for `.xcanvas` -> `.pdf` export naming:
        val localPdfNamesByParent = HashMap<String, MutableSet<String>>()
        for (lf in localFiles) {
            if (!lf.isCanvas && !lf.isMarkdown) {
                localPdfNamesByParent.getOrPut(lf.parentLocalId) { HashSet() }
                    .add(ensurePdfExtension(sanitizeName(lf.name)).lowercase())
            }
        }
        val nonCanvasRemoteByParentAndName = HashMap<Pair<String, String>, MutableList<RemoteFileNode>>()
        for (rf in remoteFiles) {
            if (!rf.isCanvasExport && !rf.isMarkdown) {
                val key = rf.parentDriveId to ensurePdfExtension(sanitizeName(rf.name)).lowercase()
                nonCanvasRemoteByParentAndName.getOrPut(key) { ArrayList() }.add(rf)
            }
        }

        fun resolveCanvasDriveName(
            lf: LocalFileNode,
            targetParentDriveId: String,
            excludeDriveId: String? = null,
        ): String {
            val baseName = driveNameForLocal(lf.name)
            val hasLocalPdfClash = baseName.lowercase() in localPdfNamesByParent[lf.parentLocalId].orEmpty()
            val hasRemoteNonCanvasClash = if (!targetParentDriveId.startsWith(NEW_DRIVE_PREFIX)) {
                nonCanvasRemoteByParentAndName[targetParentDriveId to baseName.lowercase()]
                    .orEmpty()
                    .any { it.driveId != excludeDriveId }
            } else {
                false
            }
            return if (hasLocalPdfClash || hasRemoteNonCanvasClash) canvasConflictDriveName(lf.name) else baseName
        }

        for (bf in baseFiles) {
            val lf = localFileById[bf.localId]
            val rf = remoteFileById[bf.driveId]
            val isCanvas = bf.isCanvas || lf?.isCanvas == true

            if (isCanvas) {
                when {
                    lf != null && rf != null -> {
                        matchedLocalFileIds.add(lf.localId)
                        matchedRemoteFileIds.add(rf.driveId)

                        // One-way Tablet -> Drive: local moves/renames push to Drive; remote moves/renames/edits NEVER mutate local .xcanvas.
                        val mappedDriveParentReadOnly = folderLocalToDrive[lf.parentLocalId]
                        val localMoved = (mappedDriveParentReadOnly != null && mappedDriveParentReadOnly != bf.driveParentId) ||
                            (mappedDriveParentReadOnly == null && (lf.parentLocalId != bf.localParentId || bf.pendingRemoteMove))
                        val localRenamed = bf.pendingRemoteRename || sanitizeName(lf.name) != sanitizeName(bf.localName)

                        var pushDriveParent: String? = null
                        var pushDriveName: String? = null

                        if (localMoved) {
                            val targetDriveParent = ensureLocalFolderMappedToDrive(lf.parentLocalId)
                            if (targetDriveParent != rf.parentDriveId) {
                                pushDriveParent = targetDriveParent
                            }
                        }
                        if (localRenamed || pushDriveParent != null) {
                            val targetDriveParent = pushDriveParent ?: rf.parentDriveId
                            val desiredName = resolveCanvasDriveName(lf, targetDriveParent, excludeDriveId = rf.driveId)
                            if (desiredName != rf.name) {
                                pushDriveName = desiredName
                            }
                        }

                        if (pushDriveParent != null || pushDriveName != null) {
                            moveRenameFileRemoteOps.add(
                                SyncOp.MoveOrRenameFileRemote(bf, lf, rf, pushDriveParent, pushDriveName),
                            )
                        }

                        // Content check: NEVER compare local .xcanvas MD5 with remote exported PDF MD5 (PdfBox is non-deterministic).
                        val localContentChanged = lf.cleanMd5.isNotBlank() &&
                            (bf.localMd5.isBlank() || !lf.cleanMd5.equals(bf.localMd5, ignoreCase = true))
                        if (localContentChanged) {
                            val effectiveDriveParent = pushDriveParent ?: rf.parentDriveId
                            val effectiveDriveName = pushDriveName ?: rf.name
                            uploadUpdateOps.add(
                                SyncOp.UploadUpdateFile(lf, rf, effectiveDriveParent, effectiveDriveName),
                            )
                        } else if (pushDriveParent == null && pushDriveName == null) {
                            skippedCount++
                            val metaDrifted = lf.modified != bf.localModified ||
                                lf.size != bf.localSize ||
                                rf.modified != bf.driveModified ||
                                !rf.md5.equals(bf.driveMd5, ignoreCase = true) ||
                                rf.name != bf.driveName ||
                                rf.parentDriveId != bf.driveParentId ||
                                bf.pendingRemoteMove ||
                                bf.pendingRemoteRename
                            if (metaDrifted) {
                                linkFileSilentOps.add(SyncOp.LinkFileSilent(lf, rf, rf.parentDriveId))
                            }
                        }
                    }

                    lf == null && rf != null -> {
                        matchedRemoteFileIds.add(rf.driveId)
                        if (!isInitialSync) {
                            trashRemoteFileOps.add(SyncOp.TrashRemoteFile(rf, bf))
                        }
                    }

                    lf != null && rf == null -> {
                        matchedLocalFileIds.add(lf.localId)
                        // Local .xcanvas is NEVER trashed because of Drive deletion — re-export & re-upload it!
                        val targetParentDrive = ensureLocalFolderMappedToDrive(lf.parentLocalId)
                        val targetDriveName = resolveCanvasDriveName(lf, targetParentDrive)
                        uploadNewOps.add(SyncOp.UploadNewFile(lf, targetParentDrive, targetDriveName))
                        cleanupFileOps.add(SyncOp.CleanupStaleFileLink(bf.localId, bf.driveId))
                    }

                    else -> {
                        cleanupFileOps.add(SyncOp.CleanupStaleFileLink(bf.localId, bf.driveId))
                    }
                }
                continue
            }

            when {
                lf != null && rf != null -> {
                    matchedLocalFileIds.add(lf.localId)
                    matchedRemoteFileIds.add(rf.driveId)

                    // 4a. Check Move & Rename (read-only lookup first so we never rescue a folder the file is moving OUT of!)
                    val mappedDriveParentReadOnly = folderLocalToDrive[lf.parentLocalId]
                    val mappedLocalParentReadOnly = folderDriveToLocal[rf.parentDriveId]

                    val localMoved = (mappedDriveParentReadOnly != null && mappedDriveParentReadOnly != bf.driveParentId) ||
                        (mappedDriveParentReadOnly == null && (lf.parentLocalId != bf.localParentId || bf.pendingRemoteMove))
                    val remoteMoved = rf.parentDriveId != bf.driveParentId
                    val localRenamed = sanitizeName(lf.name) != sanitizeName(bf.driveName)
                    val remoteRenamed = rf.name != bf.driveName
                    val localWinsTime = maxOf(bf.localRenamedAt, lf.modified) >= rf.modified

                    var pushDriveParent: String? = null
                    var pushDriveName: String? = null
                    var pullLocalParent: String? = null
                    var pullLocalName: String? = null

                    if (localMoved || remoteMoved) {
                        val pushMove = when {
                            localMoved && !remoteMoved -> true
                            !localMoved && remoteMoved -> false
                            mappedDriveParentReadOnly != null && mappedDriveParentReadOnly == rf.parentDriveId -> false
                            else -> localWinsTime
                        }
                        if (pushMove) {
                            val targetDriveParent = ensureLocalFolderMappedToDrive(lf.parentLocalId)
                            if (targetDriveParent != rf.parentDriveId) {
                                pushDriveParent = targetDriveParent
                            }
                        } else {
                            val targetLocalParent = mappedLocalParentReadOnly ?: ensureRemoteFolderMappedToLocal(rf.parentDriveId)
                            if (targetLocalParent != lf.parentLocalId) {
                                pullLocalParent = targetLocalParent
                            }
                        }
                    }

                    if (localRenamed || remoteRenamed) {
                        val pushRename = when {
                            localRenamed && !remoteRenamed -> true
                            !localRenamed && remoteRenamed -> false
                            sanitizeName(lf.name) == sanitizeName(rf.name) -> false
                            else -> localWinsTime
                        }
                        if (pushRename && sanitizeName(lf.name) != rf.name) {
                            pushDriveName = sanitizeName(lf.name)
                        } else if (!pushRename && syncNameForRemote(rf) != lf.name) {
                            pullLocalName = syncNameForRemote(rf)
                        }
                    }

                    if (pushDriveParent != null || pushDriveName != null) {
                        moveRenameFileRemoteOps.add(
                            SyncOp.MoveOrRenameFileRemote(bf, lf, rf, pushDriveParent, pushDriveName),
                        )
                    }
                    if (pullLocalParent != null || pullLocalName != null) {
                        moveRenameFileLocalOps.add(
                            SyncOp.MoveOrRenameFileLocal(bf, lf, rf, pullLocalParent, pullLocalName),
                        )
                    }

                    // 4b. Check Content (Clean PDF MD5 — ignores local handwriting!)
                    val sameContentNow = lf.cleanMd5.isNotBlank() &&
                        rf.md5.isNotBlank() &&
                        lf.cleanMd5.equals(rf.md5, ignoreCase = true)

                    if (sameContentNow) {
                        if (pushDriveParent == null && pushDriveName == null && pullLocalParent == null && pullLocalName == null) {
                            skippedCount++
                            if (lf.modified != bf.localModified || lf.size != bf.localSize || rf.modified != bf.driveModified) {
                                linkFileSilentOps.add(SyncOp.LinkFileSilent(lf, rf, rf.parentDriveId))
                            }
                        }
                    } else {
                        val localContentChanged = lf.cleanMd5.isNotBlank() &&
                            (bf.localMd5.isBlank() || !lf.cleanMd5.equals(bf.localMd5, ignoreCase = true))
                        val remoteContentChanged = rf.md5.isNotBlank() &&
                            (bf.driveMd5.isBlank() || !rf.md5.equals(bf.driveMd5, ignoreCase = true))

                        when {
                            localContentChanged && !remoteContentChanged -> {
                                val effectiveDriveParent = pushDriveParent ?: rf.parentDriveId
                                val effectiveDriveName = pushDriveName ?: rf.name
                                uploadUpdateOps.add(
                                    SyncOp.UploadUpdateFile(lf, rf, effectiveDriveParent, effectiveDriveName),
                                )
                            }
                            !localContentChanged && remoteContentChanged -> {
                                if (lf.isAnnotatedPdf) {
                                    // Never overwrite local handwriting — save remote update safely beside it.
                                    conflictOps.add(SyncOp.ConflictCopyRemote(lf, rf, uploadLocalCleanAfter = false))
                                } else {
                                    downloadUpdateOps.add(SyncOp.DownloadUpdateFile(lf, rf))
                                }
                            }
                            localContentChanged && remoteContentChanged -> {
                                val uploadLocal = lf.isAnnotatedPdf || lf.modified >= rf.modified
                                conflictOps.add(SyncOp.ConflictCopyRemote(lf, rf, uploadLocalCleanAfter = uploadLocal))
                            }
                            else -> {
                                skippedCount++
                            }
                        }
                    }
                }

                lf == null && rf != null -> {
                    matchedRemoteFileIds.add(rf.driveId)
                    if (!isInitialSync) {
                        val remoteEdited = rf.md5.isNotBlank() &&
                            bf.driveMd5.isNotBlank() &&
                            !rf.md5.equals(bf.driveMd5, ignoreCase = true)
                        if (remoteEdited) {
                            // Deleted locally, but edited on Drive -> rescue remote edit by downloading it!
                            val targetParentLocal = ensureRemoteFolderMappedToLocal(rf.parentDriveId)
                            downloadNewOps.add(SyncOp.DownloadNewFile(rf, targetParentLocal))
                            cleanupFileOps.add(SyncOp.CleanupStaleFileLink(bf.localId, bf.driveId))
                        } else {
                            trashRemoteFileOps.add(SyncOp.TrashRemoteFile(rf, bf))
                        }
                    }
                }

                lf != null && rf == null -> {
                    matchedLocalFileIds.add(lf.localId)
                    if (!isInitialSync) {
                        val localCleanPdfEdited = lf.cleanMd5.isNotBlank() &&
                            bf.localMd5.isNotBlank() &&
                            !lf.cleanMd5.equals(bf.localMd5, ignoreCase = true)
                        if (localCleanPdfEdited) {
                            // Deleted on Drive, but underlying PDF changed locally -> rescue by re-uploading!
                            val targetParentDrive = ensureLocalFolderMappedToDrive(lf.parentLocalId)
                            uploadNewOps.add(SyncOp.UploadNewFile(lf, targetParentDrive))
                            cleanupFileOps.add(SyncOp.CleanupStaleFileLink(bf.localId, bf.driveId))
                        } else {
                            trashLocalFileOps.add(SyncOp.TrashLocalFile(lf, bf))
                        }
                    }
                }

                else -> {
                    cleanupFileOps.add(SyncOp.CleanupStaleFileLink(bf.localId, bf.driveId))
                }
            }
        }

        // --- Step 5: Unmatched local & remote files (New files + Initial Merge matching) ---
        val unmatchedRemoteByParentAndName = HashMap<Pair<String, String>, ArrayDeque<RemoteFileNode>>()
        val unmatchedRemoteCanvasByParentAndName = HashMap<Pair<String, String>, ArrayDeque<RemoteFileNode>>()
        for (rf in remoteFiles) {
            if (rf.driveId in matchedRemoteFileIds) continue
            val key = rf.parentDriveId to syncNameForRemote(rf).lowercase()
            unmatchedRemoteByParentAndName.getOrPut(key) { ArrayDeque() }.add(rf)
            if (rf.isCanvasExport) {
                unmatchedRemoteCanvasByParentAndName.getOrPut(key) { ArrayDeque() }.add(rf)
            }
        }

        // Pass 5a: Local `.pdf` files first so they always claim matching `<stem>.pdf` on Drive before `.xcanvas`.
        for (lf in localFiles) {
            if (lf.isCanvas || lf.localId in matchedLocalFileIds) continue
            val targetParentDrive = ensureLocalFolderMappedToDrive(lf.parentLocalId)
            val key = targetParentDrive to driveNameForLocal(lf.name).lowercase()
            val rf = if (!targetParentDrive.startsWith(NEW_DRIVE_PREFIX)) {
                var candidate = unmatchedRemoteByParentAndName[key]?.pollFirst()
                while (candidate != null && candidate.driveId in matchedRemoteFileIds) {
                    candidate = unmatchedRemoteByParentAndName[key]?.pollFirst()
                }
                candidate
            } else {
                null
            }

            if (rf != null) {
                matchedLocalFileIds.add(lf.localId)
                matchedRemoteFileIds.add(rf.driveId)
                if (lf.cleanMd5.isNotBlank() && rf.md5.isNotBlank() && lf.cleanMd5.equals(rf.md5, ignoreCase = true)) {
                    skippedCount++
                    linkFileSilentOps.add(SyncOp.LinkFileSilent(lf, rf, targetParentDrive))
                } else {
                    // Initial merge collision with different content: preserve both safely!
                    val uploadLocal = lf.isAnnotatedPdf || lf.modified >= rf.modified
                    conflictOps.add(SyncOp.ConflictCopyRemote(lf, rf, uploadLocalCleanAfter = uploadLocal))
                }
            } else {
                matchedLocalFileIds.add(lf.localId)
                uploadNewOps.add(SyncOp.UploadNewFile(lf, targetParentDrive, driveNameForLocal(lf.name)))
            }
        }

        // Pass 5b: Local `.xcanvas` files (one-way export Tablet -> Drive, with collision-safe naming & tag re-linking).
        for (lf in localFiles) {
            if (!lf.isCanvas || lf.localId in matchedLocalFileIds) continue
            val targetParentDrive = ensureLocalFolderMappedToDrive(lf.parentLocalId)
            val desiredDriveName = resolveCanvasDriveName(lf, targetParentDrive)
            val key = targetParentDrive to desiredDriveName.lowercase()
            val matchedCanvasRemote = if (!targetParentDrive.startsWith(NEW_DRIVE_PREFIX)) {
                var candidate = unmatchedRemoteCanvasByParentAndName[key]?.pollFirst()
                while (candidate != null && candidate.driveId in matchedRemoteFileIds) {
                    candidate = unmatchedRemoteCanvasByParentAndName[key]?.pollFirst()
                }
                candidate
            } else {
                null
            }

            if (matchedCanvasRemote != null) {
                // Re-link to existing Drive PDF tagged with allamnotes_origin == "xcanvas" (e.g. after Reset Sync Links).
                matchedLocalFileIds.add(lf.localId)
                matchedRemoteFileIds.add(matchedCanvasRemote.driveId)
                skippedCount++
                linkFileSilentOps.add(SyncOp.LinkFileSilent(lf, matchedCanvasRemote, targetParentDrive))
            } else {
                matchedLocalFileIds.add(lf.localId)
                uploadNewOps.add(SyncOp.UploadNewFile(lf, targetParentDrive, desiredDriveName))
            }
        }

        for (rf in remoteFiles) {
            if (rf.driveId in matchedRemoteFileIds) continue
            matchedRemoteFileIds.add(rf.driveId)
            val targetParentLocal = ensureRemoteFolderMappedToLocal(rf.parentDriveId)
            downloadNewOps.add(SyncOp.DownloadNewFile(rf, targetParentLocal))
        }

        // --- Step 6: Assemble Folder Trash ops (deepest-first) & Final Topological Plan Order ---
        val trashRemoteFolderOps = pendingTrashRemoteFolders.values
            .sortedByDescending { it.first.depth }
            .map { (rf, bf) -> SyncOp.TrashRemoteFolder(rf, bf) }

        val trashLocalFolderOps = pendingTrashLocalFolders.values
            .sortedByDescending { it.first.depth }
            .map { (lf, bf) -> SyncOp.TrashLocalFolder(lf, bf) }

        val orderedOps = ArrayList<SyncOp>().apply {
            // 1. Silent cleanups & initial matches
            addAll(cleanupFileOps)
            addAll(cleanupFolderOps)
            addAll(linkFolderSilentOps)
            addAll(linkFileSilentOps)
            // 2. Create folders (top-down)
            addAll(createFolderRemoteOps.sortedBy { it.localFolder.depth })
            addAll(createFolderLocalOps.sortedBy { it.remoteFolder.depth })
            // 3. Move & Rename folders (top-down)
            addAll(moveRenameFolderRemoteOps)
            addAll(moveRenameFolderLocalOps)
            // 4. Move & Rename files
            addAll(moveRenameFileRemoteOps)
            addAll(moveRenameFileLocalOps)
            // 5. File transfers & conflicts
            addAll(uploadNewOps)
            addAll(uploadUpdateOps)
            addAll(downloadNewOps)
            addAll(downloadUpdateOps)
            addAll(conflictOps)
            // 6. Trash files
            addAll(trashRemoteFileOps)
            addAll(trashLocalFileOps)
            // 7. Trash folders (bottom-up deepest-first)
            addAll(trashRemoteFolderOps)
            addAll(trashLocalFolderOps)
        }

        // Build compact, human-readable Preview items linked by opIndex to orderedOps (Item 25).
        val preview = ArrayList<PreviewItem>()
        orderedOps.forEachIndexed { opIdx, op ->
            when (op) {
                is SyncOp.UploadNewFile -> preview.add(
                    if (op.localFile.isCanvas) {
                        PreviewItem(
                            PreviewActionKind.UPLOAD_NEW,
                            "${op.localFile.name} → ${op.targetDriveName}",
                            "Export canvas & upload PDF to Drive",
                            opIndex = opIdx,
                        )
                    } else if (op.localFile.isMarkdown) {
                        PreviewItem(PreviewActionKind.UPLOAD_NEW, op.localFile.name, "Upload Markdown to Drive", opIndex = opIdx)
                    } else {
                        PreviewItem(PreviewActionKind.UPLOAD_NEW, op.localFile.name, "Upload new PDF to Drive", opIndex = opIdx)
                    },
                )
                is SyncOp.UploadUpdateFile -> preview.add(
                    if (op.localFile.isCanvas) {
                        PreviewItem(
                            PreviewActionKind.UPLOAD_UPDATE,
                            "${op.localFile.name} → ${op.targetDriveName}",
                            "Export canvas & update PDF on Drive",
                            opIndex = opIdx,
                        )
                    } else if (op.localFile.isMarkdown) {
                        PreviewItem(PreviewActionKind.UPLOAD_UPDATE, op.localFile.name, "Update Markdown on Drive", opIndex = opIdx)
                    } else {
                        PreviewItem(PreviewActionKind.UPLOAD_UPDATE, op.localFile.name, "Update PDF on Drive", opIndex = opIdx)
                    },
                )
                is SyncOp.DownloadNewFile -> preview.add(
                    PreviewItem(PreviewActionKind.DOWNLOAD_NEW, syncNameForRemote(op.remoteFile), "Download from Drive", opIndex = opIdx),
                )
                is SyncOp.DownloadUpdateFile -> preview.add(
                    PreviewItem(
                        PreviewActionKind.DOWNLOAD_UPDATE,
                        op.localFile.name,
                        if (op.localFile.isMarkdown) "Update local Markdown from Drive" else "Update local PDF from Drive",
                        opIndex = opIdx,
                    ),
                )
                is SyncOp.CreateFolderRemote -> preview.add(
                    PreviewItem(PreviewActionKind.CREATE_FOLDER_REMOTE, op.localFolder.name, "Create folder on Drive", opIndex = opIdx),
                )
                is SyncOp.CreateFolderLocal -> preview.add(
                    PreviewItem(PreviewActionKind.CREATE_FOLDER_LOCAL, sanitizeName(op.remoteFolder.name), "Create folder on device", opIndex = opIdx),
                )
                is SyncOp.MoveOrRenameFolderRemote -> preview.add(
                    PreviewItem(
                        PreviewActionKind.MOVE_OR_RENAME_REMOTE,
                        op.newDriveName ?: op.localFolder.name,
                        buildMoveRenameDetail(op.newDriveParentId != null, op.newDriveName != null, "on Drive"),
                        opIndex = opIdx,
                    ),
                )
                is SyncOp.MoveOrRenameFolderLocal -> preview.add(
                    PreviewItem(
                        PreviewActionKind.MOVE_OR_RENAME_LOCAL,
                        op.newLocalName ?: op.localFolder.name,
                        buildMoveRenameDetail(op.newLocalParentId != null, op.newLocalName != null, "on device"),
                        opIndex = opIdx,
                    ),
                )
                is SyncOp.MoveOrRenameFileRemote -> preview.add(
                    PreviewItem(
                        PreviewActionKind.MOVE_OR_RENAME_REMOTE,
                        op.newDriveName ?: op.localFile.name,
                        buildMoveRenameDetail(op.newDriveParentId != null, op.newDriveName != null, "on Drive"),
                        opIndex = opIdx,
                    ),
                )
                is SyncOp.MoveOrRenameFileLocal -> preview.add(
                    PreviewItem(
                        PreviewActionKind.MOVE_OR_RENAME_LOCAL,
                        op.newLocalName ?: op.localFile.name,
                        buildMoveRenameDetail(op.newLocalParentId != null, op.newLocalName != null, "on device"),
                        opIndex = opIdx,
                    ),
                )
                is SyncOp.ConflictCopyRemote -> preview.add(
                    PreviewItem(
                        PreviewActionKind.CONFLICT,
                        op.localFile.name,
                        when {
                            op.localFile.isAnnotatedPdf && !op.uploadLocalCleanAfter ->
                                "Saves Drive copy as … (conflict).pdf · keeps local annotated PDF"
                            op.localFile.isAnnotatedPdf && op.uploadLocalCleanAfter ->
                                "Both changed · saves … (conflict).pdf & updates Drive with clean PDF"
                            op.uploadLocalCleanAfter ->
                                "Both changed · saves … (conflict).pdf & updates Drive"
                            else ->
                                "Both changed · saves Drive version as … (conflict).pdf"
                        },
                        hasLocalAnnotations = op.localFile.isAnnotatedPdf,
                        opIndex = opIdx,
                    ),
                )
                is SyncOp.TrashRemoteFile -> preview.add(
                    PreviewItem(
                        PreviewActionKind.TRASH_REMOTE_FILE,
                        op.remoteFile.name,
                        if (op.base.isCanvas) "Move exported canvas PDF to Google Drive Trash" else "Move to Google Drive Trash",
                        opIndex = opIdx,
                    ),
                )
                is SyncOp.TrashLocalFile -> preview.add(
                    PreviewItem(
                        PreviewActionKind.TRASH_LOCAL_FILE,
                        op.localFile.name,
                        if (op.localFile.isAnnotatedPdf) "Move to app Trash (has handwriting!)" else "Move to app Trash",
                        hasLocalAnnotations = op.localFile.isAnnotatedPdf,
                        opIndex = opIdx,
                    ),
                )
                is SyncOp.TrashRemoteFolder -> preview.add(
                    PreviewItem(PreviewActionKind.TRASH_REMOTE_FOLDER, op.remoteFolder.name, "Move folder to Google Drive Trash", opIndex = opIdx),
                )
                is SyncOp.TrashLocalFolder -> preview.add(
                    PreviewItem(PreviewActionKind.TRASH_LOCAL_FOLDER, op.localFolder.name, "Move folder to app Trash", opIndex = opIdx),
                )
                is SyncOp.LinkFolderSilent,
                is SyncOp.LinkFileSilent,
                is SyncOp.CleanupStaleFolderLink,
                is SyncOp.CleanupStaleFileLink,
                -> Unit
            }
        }

        val uploadCount = uploadNewOps.size + uploadUpdateOps.size + createFolderRemoteOps.size
        val downloadCount = downloadNewOps.size + downloadUpdateOps.size + createFolderLocalOps.size
        val moveRenameCount = moveRenameFolderRemoteOps.size + moveRenameFolderLocalOps.size +
            moveRenameFileRemoteOps.size + moveRenameFileLocalOps.size
        val deleteRemoteCount = trashRemoteFileOps.size + trashRemoteFolderOps.size
        val deleteLocalCount = trashLocalFileOps.size + trashLocalFolderOps.size
        val annotatedLocalDeleteCount = trashLocalFileOps.count { it.localFile.isAnnotatedPdf }

        return SyncPlan(
            scopeKey = scopeKey,
            treeUri = treeUri,
            rootLocalId = rootLocalId,
            rootLocalName = rootLocalName,
            rootDriveId = rootDriveId,
            isInitialSync = isInitialSync,
            ops = orderedOps,
            previewItems = sortPreviewItems(preview),
            uploadCount = uploadCount,
            downloadCount = downloadCount,
            moveRenameCount = moveRenameCount,
            deleteRemoteCount = deleteRemoteCount,
            deleteLocalCount = deleteLocalCount,
            conflictCount = conflictOps.size,
            annotatedLocalDeleteCount = annotatedLocalDeleteCount,
            skippedCount = skippedCount,
        )
    }

    private fun buildMoveRenameDetail(moved: Boolean, renamed: Boolean, target: String): String = when {
        moved && renamed -> "Move & rename $target"
        moved -> "Move $target"
        else -> "Rename $target"
    }

    // ============================================================================================
    // PHASE 3: EXECUTE CONFIRMED SYNC PLAN (Topological Order + Live ID Tracking + Atomic Base)
    // ============================================================================================

    /**
     * Executes a confirmed [SyncPlan] on `Dispatchers.IO`, updating [DriveSyncStore] atomically after
     * every single operation so mid-sync cancellation or network errors never corrupt the baseline.
     */
    suspend fun executeSyncPlan(
        context: Context,
        plan: SyncPlan,
        cancelled: () -> Boolean,
        callbacks: Callbacks,
    ): Result<SyncSummary> = runCatching {
        val store = DriveSyncStore.get(context)
        val tree = Uri.parse(plan.treeUri)
        val getToken: (Boolean) -> String = { force -> DriveAuthManager.getValidAccessToken(context, forceRefresh = force) }

        if (plan.isInitialSync && store.getMeta("scope_key") != plan.scopeKey) {
            store.resetForScope(plan.scopeKey)
        }

        // Live ID resolvers: handle placeholders (NEW_DRIVE:* / NEW_LOCAL:*) and SAF path prefix rewrites!
        val createdDriveIds = HashMap<String, String>()
        val createdLocalIds = HashMap<String, Pair<String, Int>>() // placeholder -> (realDocId, rewriteIndexAtCreation)
        val localRewrites = ArrayList<Pair<String, String>>()      // ordered (oldDocId, newDocId)
        // Track expected snapshot updates from earlier move/rename ops in THIS plan so TOCTOU checks & FileLink writes stay accurate.
        val updatedRemoteSnapshots = HashMap<String, RemoteFileNode>()
        val updatedLocalSnapshots = HashMap<String, Pair<Long, Long>>()
        val updatedLocalNames = HashMap<String, String>()
        // Track ancestor local folder IDs of any TOCTOU-deferred TrashLocalFile / TrashLocalFolder so
        // TrashLocalFolder never wipes their folder_links row from DriveSyncStore.
        val deferredLocalParentIds = HashSet<String>()
        val plannedLocalFolderParents = HashMap<String, String>().apply {
            for (plannedOp in plan.ops) {
                when (plannedOp) {
                    is SyncOp.TrashLocalFolder -> put(plannedOp.localFolder.localId, plannedOp.localFolder.parentLocalId)
                    is SyncOp.MoveOrRenameFolderLocal -> put(plannedOp.localFolder.localId, plannedOp.localFolder.parentLocalId)
                    is SyncOp.LinkFolderSilent -> put(plannedOp.localFolder.localId, plannedOp.localFolder.parentLocalId)
                    else -> Unit
                }
            }
        }

        fun resolveDriveId(idOrPlaceholder: String): String =
            createdDriveIds[idOrPlaceholder] ?: idOrPlaceholder

        fun resolveLocalId(idOrPlaceholder: String): String {
            val created = createdLocalIds[idOrPlaceholder]
            var cur = created?.first ?: idOrPlaceholder
            val startIdx = created?.second ?: 0
            for (i in startIdx until localRewrites.size) {
                val (oldId, newId) = localRewrites[i]
                cur = DocKeys.moved(cur, oldId, newId) ?: cur
            }
            return cur
        }

        fun markLocalAncestorsDeferred(startParentId: String) {
            var cur: String? = startParentId
            var guard = 0
            while (!cur.isNullOrBlank() && guard++ < 256) {
                val resolved = resolveLocalId(cur)
                if (!deferredLocalParentIds.add(resolved)) break
                cur = plannedLocalFolderParents[cur] ?: plannedLocalFolderParents[resolved]
            }
        }

        fun recordLocalRewrite(oldDocId: String, newDocId: String) {
            if (oldDocId != newDocId) {
                localRewrites.add(oldDocId to newDocId)
            }
        }

        var uploaded = 0
        var downloaded = 0
        var moved = 0
        var renamed = 0
        var deletedRemote = 0
        var deletedLocal = 0
        var conflicts = 0
        var deferred = 0
        var processed = 0
        val totalVisible = plan.previewItems.size

        fun emit(phase: String, detail: String) {
            callbacks.onProgress(
                SyncProgress(
                    phase = phase,
                    detail = detail,
                    processed = processed,
                    total = totalVisible,
                    uploaded = uploaded,
                    downloaded = downloaded,
                    moved = moved,
                    conflicts = conflicts,
                    renamed = renamed,
                    deleted = deletedRemote + deletedLocal,
                ),
            )
        }

        fun checkCancelled() {
            if (cancelled()) throw GoogleDriveApi.CancelledException()
        }

        for (op in plan.ops) {
            checkCancelled()
            when (op) {
                is SyncOp.CleanupStaleFileLink -> {
                    store.deleteFileLink(op.localId)
                    store.deleteFileLinkByDriveId(op.driveId)
                }

                is SyncOp.CleanupStaleFolderLink -> {
                    store.deleteFolderLink(op.localId)
                    store.deleteFolderLinkByDriveId(op.driveId)
                }

                is SyncOp.LinkFolderSilent -> {
                    val curLocalId = resolveLocalId(op.localFolder.localId)
                    val curLocalParent = resolveLocalId(op.localFolder.parentLocalId)
                    val curDriveParent = resolveDriveId(op.targetParentDriveId)
                    if (isUnresolvedPlaceholder(curLocalId) || isUnresolvedPlaceholder(curLocalParent) || isUnresolvedPlaceholder(curDriveParent)) {
                        deferred++
                        continue
                    }
                    store.upsertFolderLink(
                        DriveSyncStore.FolderLink(
                            localFolderId = curLocalId,
                            treeUri = plan.treeUri,
                            driveFolderId = op.remoteFolder.driveId,
                            driveParentId = curDriveParent,
                            folderName = op.localFolder.name,
                            lastSyncedAt = System.currentTimeMillis(),
                            driveName = op.remoteFolder.name,
                            localParentId = curLocalParent,
                        ),
                    )
                }

                is SyncOp.LinkFileSilent -> {
                    val curLocalId = resolveLocalId(op.localFile.localId)
                    val curLocalParent = resolveLocalId(op.localFile.parentLocalId)
                    val curDriveParent = resolveDriveId(op.targetParentDriveId)
                    if (isUnresolvedPlaceholder(curLocalId) || isUnresolvedPlaceholder(curLocalParent) || isUnresolvedPlaceholder(curDriveParent)) {
                        deferred++
                        continue
                    }
                    val resolvedLocalMd5 = if (op.localFile.isCanvas) {
                        op.localFile.cleanMd5.ifBlank {
                            val curUri = DocumentsContract.buildDocumentUriUsingTree(tree, curLocalId)
                            runCatching { computeUriMd5(context, curUri, cancelled) }.getOrDefault("")
                        }
                    } else {
                        op.localFile.cleanMd5.ifBlank { op.remoteFile.md5 }
                    }
                    store.upsertFileLink(
                        DriveSyncStore.FileLink(
                            localFileId = curLocalId,
                            treeUri = plan.treeUri,
                            localParentId = curLocalParent,
                            fileName = updatedLocalNames[curLocalId] ?: op.localFile.name,
                            driveFileId = op.remoteFile.driveId,
                            driveParentId = curDriveParent,
                            localMd5 = resolvedLocalMd5,
                            driveMd5 = op.remoteFile.md5.ifBlank { resolvedLocalMd5 },
                            localModified = op.localFile.modified,
                            driveModified = op.remoteFile.modified,
                            localSize = op.localFile.size,
                            lastSyncedAt = System.currentTimeMillis(),
                            driveName = op.remoteFile.name,
                            pendingRemoteRename = false,
                            localRenamedAt = 0L,
                            pendingRemoteMove = false,
                            localKind = syncKindForLocalFile(op.localFile),
                        ),
                    )
                }

                is SyncOp.CreateFolderRemote -> {
                    processed++
                    val curLocalId = resolveLocalId(op.localFolder.localId)
                    val curLocalParent = resolveLocalId(op.localFolder.parentLocalId)
                    val parentDriveId = resolveDriveId(op.targetParentDriveId)
                    if (isUnresolvedPlaceholder(curLocalId) || isUnresolvedPlaceholder(curLocalParent) || isUnresolvedPlaceholder(parentDriveId)) {
                        deferred++
                        continue
                    }
                    emit("Creating folder on Drive", op.localFolder.name)
                    val created = withDriveToken(getToken) { tok ->
                        GoogleDriveApi.createFolder(tok, sanitizeName(op.localFolder.name), parentDriveId)
                    }
                    createdDriveIds[op.drivePlaceholder] = created.id
                    uploaded++
                    store.upsertFolderLink(
                        DriveSyncStore.FolderLink(
                            localFolderId = curLocalId,
                            treeUri = plan.treeUri,
                            driveFolderId = created.id,
                            driveParentId = created.parents.firstOrNull() ?: parentDriveId,
                            folderName = op.localFolder.name,
                            lastSyncedAt = System.currentTimeMillis(),
                            driveName = created.name,
                            localParentId = curLocalParent,
                            pendingRemoteMove = false,
                        ),
                    )
                }

                is SyncOp.CreateFolderLocal -> {
                    processed++
                    val parentLocalId = resolveLocalId(op.targetParentLocalId)
                    if (isUnresolvedPlaceholder(parentLocalId)) {
                        deferred++
                        continue
                    }
                    val existingNames = listLocalDisplayNamesLower(context, tree, parentLocalId)
                    val safeName = uniqueSafeName(sanitizeName(op.remoteFolder.name), existingNames, isFolder = true)
                    emit("Creating folder on device", safeName)
                    val createdDocId = createLocalFolder(context, tree, parentLocalId, safeName) ?: run {
                        deferred++
                        continue
                    }
                    val actualName = queryDisplayName(
                        context,
                        DocumentsContract.buildDocumentUriUsingTree(tree, createdDocId),
                    ) ?: safeName
                    createdLocalIds[op.localPlaceholder] = createdDocId to localRewrites.size
                    downloaded++
                    store.upsertFolderLink(
                        DriveSyncStore.FolderLink(
                            localFolderId = createdDocId,
                            treeUri = plan.treeUri,
                            driveFolderId = op.remoteFolder.driveId,
                            driveParentId = op.remoteFolder.parentDriveId,
                            folderName = actualName,
                            lastSyncedAt = System.currentTimeMillis(),
                            driveName = op.remoteFolder.name,
                            localParentId = parentLocalId,
                            pendingRemoteMove = false,
                        ),
                    )
                }

                is SyncOp.MoveOrRenameFolderRemote -> {
                    processed++
                    val curLocalId = resolveLocalId(op.localFolder.localId)
                    val curLocalParent = resolveLocalId(op.localFolder.parentLocalId)
                    val newParentDrive = op.newDriveParentId?.let { resolveDriveId(it) }
                    if (isUnresolvedPlaceholder(curLocalId) || isUnresolvedPlaceholder(curLocalParent) || isUnresolvedPlaceholder(newParentDrive)) {
                        deferred++
                        continue
                    }
                    val targetParentForDedup = newParentDrive ?: op.remoteFolder.parentDriveId
                    val safeDriveName = op.newDriveName?.let { desired ->
                        val taken = withDriveToken(getToken) { tok ->
                            GoogleDriveApi.listChildren(tok, targetParentForDedup, cancelled)
                        }
                            .asSequence()
                            .filter { it.isFolder && it.id != op.remoteFolder.driveId }
                            .map { it.name.lowercase() }
                            .toMutableSet()
                        uniqueSafeName(desired, taken, isFolder = true)
                    }
                    emit(
                        if (newParentDrive != null) "Moving folder on Drive" else "Renaming folder on Drive",
                        safeDriveName ?: op.localFolder.name,
                    )
                    val updated = withDriveToken(getToken) { tok ->
                        GoogleDriveApi.moveAndRenameFile(
                            accessToken = tok,
                            fileId = op.remoteFolder.driveId,
                            newName = safeDriveName,
                            addParentId = newParentDrive,
                            removeParentIds = if (newParentDrive != null) listOf(op.remoteFolder.parentDriveId) else emptyList(),
                        )
                    }
                    if (newParentDrive != null) moved++
                    if (safeDriveName != null) renamed++
                    store.upsertFolderLink(
                        DriveSyncStore.FolderLink(
                            localFolderId = curLocalId,
                            treeUri = plan.treeUri,
                            driveFolderId = updated.id,
                            driveParentId = updated.parents.firstOrNull() ?: targetParentForDedup,
                            folderName = op.localFolder.name,
                            lastSyncedAt = System.currentTimeMillis(),
                            driveName = updated.name,
                            pendingRemoteRename = false,
                            localRenamedAt = 0L,
                            localParentId = curLocalParent,
                            pendingRemoteMove = false,
                        ),
                    )
                }

                is SyncOp.MoveOrRenameFolderLocal -> {
                    processed++
                    val oldLocalId = resolveLocalId(op.localFolder.localId)
                    val oldParentId = resolveLocalId(op.localFolder.parentLocalId)
                    val targetParentId = op.newLocalParentId?.let { resolveLocalId(it) }
                    if (isUnresolvedPlaceholder(oldLocalId) || isUnresolvedPlaceholder(oldParentId) || isUnresolvedPlaceholder(targetParentId)) {
                        deferred++
                        continue
                    }
                    var curDocId = oldLocalId
                    var curParentId = oldParentId
                    var curName = op.localFolder.name
                    var curUri = DocumentsContract.buildDocumentUriUsingTree(tree, curDocId)

                    val needsMove = targetParentId != null && targetParentId != curParentId
                    var moveSucceeded = !needsMove
                    if (needsMove) {
                        emit("Moving folder on device", curName)
                        val movedRes = moveLocalDocumentSafely(
                            context = context,
                            tree = tree,
                            docUri = curUri,
                            sourceParentDocId = curParentId,
                            targetParentDocId = targetParentId!!,
                            desiredName = op.newLocalName ?: curName,
                            isFolder = true,
                            cancelled = cancelled,
                        )
                        if (movedRes != null) {
                            moveSucceeded = true
                            val prevId = curDocId
                            val prevUriStr = curUri.toString()
                            curDocId = movedRes.docId
                            curUri = movedRes.uri
                            curName = movedRes.actualName
                            curParentId = targetParentId
                            recordLocalRewrite(prevId, curDocId)
                            store.renameFolderLinkAndDescendants(
                                oldLocalFolderId = prevId,
                                newLocalFolderId = curDocId,
                                newFolderName = curName,
                                renamedAt = System.currentTimeMillis(),
                                markPendingRemote = op.base.pendingRemoteRename,
                                newDriveName = op.base.driveName,
                                newLocalParentId = curParentId,
                                markPendingRemoteMove = false,
                            )
                            callbacks.onLocalRenamedOrMoved(prevId, curDocId, prevUriStr, curUri.toString(), curName)
                            moved++
                        }
                    }

                    val needsRename = op.newLocalName != null && !curName.equals(op.newLocalName, ignoreCase = false)
                    var renameSucceeded = !needsRename
                    if (needsRename) {
                        emit("Renaming folder on device", "$curName → ${op.newLocalName}")
                        val taken = listLocalDisplayNamesLower(context, tree, curParentId)
                        taken.remove(curName.lowercase())
                        val safeName = uniqueSafeName(op.newLocalName!!, taken, isFolder = true)
                        val renamedRes = renameLocalWithCollisionFallback(context, curUri, safeName, taken, isFolder = true)
                        if (renamedRes != null) {
                            renameSucceeded = true
                            val prevId = curDocId
                            val prevUriStr = curUri.toString()
                            curDocId = renamedRes.docId
                            curUri = renamedRes.uri
                            curName = renamedRes.actualName
                            recordLocalRewrite(prevId, curDocId)
                            store.renameFolderLinkAndDescendants(
                                oldLocalFolderId = prevId,
                                newLocalFolderId = curDocId,
                                newFolderName = curName,
                                renamedAt = System.currentTimeMillis(),
                                markPendingRemote = false,
                                newDriveName = op.remoteFolder.name,
                                newLocalParentId = curParentId,
                                markPendingRemoteMove = if (moveSucceeded) false else op.base.pendingRemoteMove,
                            )
                            callbacks.onLocalRenamedOrMoved(prevId, curDocId, prevUriStr, curUri.toString(), curName)
                            renamed++
                        }
                    }

                    val postBase = resolvePostLocalMoveBase(
                        baseDriveParentId = op.base.driveParentId,
                        baseDriveName = op.base.driveName,
                        basePendingRemoteMove = op.base.pendingRemoteMove,
                        basePendingRemoteRename = op.base.pendingRemoteRename,
                        remoteParentDriveId = op.remoteFolder.parentDriveId,
                        remoteName = op.remoteFolder.name,
                        moveSucceeded = moveSucceeded,
                        renameSucceeded = renameSucceeded,
                    )
                    store.upsertFolderLink(
                        DriveSyncStore.FolderLink(
                            localFolderId = curDocId,
                            treeUri = plan.treeUri,
                            driveFolderId = op.remoteFolder.driveId,
                            driveParentId = postBase.driveParentId,
                            folderName = curName,
                            lastSyncedAt = System.currentTimeMillis(),
                            driveName = postBase.driveName,
                            pendingRemoteRename = postBase.pendingRemoteRename,
                            localRenamedAt = if (postBase.pendingRemoteMove || postBase.pendingRemoteRename) op.base.localRenamedAt else 0L,
                            localParentId = curParentId,
                            pendingRemoteMove = postBase.pendingRemoteMove,
                        ),
                    )
                }

                is SyncOp.MoveOrRenameFileRemote -> {
                    processed++
                    val curLocalId = resolveLocalId(op.localFile.localId)
                    val curLocalParent = resolveLocalId(op.localFile.parentLocalId)
                    val newParentDrive = op.newDriveParentId?.let { resolveDriveId(it) }
                    if (isUnresolvedPlaceholder(curLocalId) || isUnresolvedPlaceholder(curLocalParent) || isUnresolvedPlaceholder(newParentDrive)) {
                        deferred++
                        continue
                    }
                    val targetParentForDedup = newParentDrive ?: op.remoteFile.parentDriveId
                    val safeDriveName = op.newDriveName?.let { desired ->
                        val taken = withDriveToken(getToken) { tok ->
                            GoogleDriveApi.listChildren(tok, targetParentForDedup, cancelled)
                        }
                            .asSequence()
                            .filter { !it.isFolder && it.id != op.remoteFile.driveId }
                            .map { it.name.lowercase() }
                            .toMutableSet()
                        uniqueSafeName(desired, taken, isFolder = false)
                    }
                    emit(
                        if (newParentDrive != null) "Moving PDF on Drive" else "Renaming PDF on Drive",
                        safeDriveName ?: op.localFile.name,
                    )
                    val updated = withDriveToken(getToken) { tok ->
                        GoogleDriveApi.moveAndRenameFile(
                            accessToken = tok,
                            fileId = op.remoteFile.driveId,
                            newName = safeDriveName,
                            addParentId = newParentDrive,
                            removeParentIds = if (newParentDrive != null) listOf(op.remoteFile.parentDriveId) else emptyList(),
                            appProperties = if (op.localFile.isCanvas) XCANVAS_APP_PROPS else null,
                        )
                    }
                    if (newParentDrive != null) moved++
                    if (safeDriveName != null) renamed++
                    updatedRemoteSnapshots[updated.id] = op.remoteFile.copy(
                        parentDriveId = updated.parents.firstOrNull() ?: targetParentForDedup,
                        name = updated.name,
                        md5 = updated.md5Checksum.ifBlank { op.remoteFile.md5 },
                        size = if (updated.size > 0L) updated.size else op.remoteFile.size,
                        modified = if (updated.modifiedTimeMs > 0L) updated.modifiedTimeMs else op.remoteFile.modified,
                    )
                    store.upsertFileLink(
                        DriveSyncStore.FileLink(
                            localFileId = curLocalId,
                            treeUri = plan.treeUri,
                            localParentId = curLocalParent,
                            fileName = op.localFile.name,
                            driveFileId = updated.id,
                            driveParentId = updated.parents.firstOrNull() ?: targetParentForDedup,
                            localMd5 = op.localFile.cleanMd5.ifBlank { op.base.localMd5 },
                            driveMd5 = updated.md5Checksum.ifBlank { op.remoteFile.md5 },
                            localModified = op.localFile.modified,
                            driveModified = updated.modifiedTimeMs,
                            localSize = op.localFile.size,
                            lastSyncedAt = System.currentTimeMillis(),
                            driveName = updated.name,
                            pendingRemoteRename = false,
                            localRenamedAt = 0L,
                            pendingRemoteMove = false,
                            localKind = syncKindForLocalFile(op.localFile),
                        ),
                    )
                }

                is SyncOp.MoveOrRenameFileLocal -> {
                    processed++
                    val oldLocalId = resolveLocalId(op.localFile.localId)
                    val oldParentId = resolveLocalId(op.localFile.parentLocalId)
                    val targetParentId = op.newLocalParentId?.let { resolveLocalId(it) }
                    if (isUnresolvedPlaceholder(oldLocalId) || isUnresolvedPlaceholder(oldParentId) || isUnresolvedPlaceholder(targetParentId)) {
                        deferred++
                        continue
                    }
                    var curDocId = oldLocalId
                    var curParentId = oldParentId
                    var curName = op.localFile.name
                    var curUri = DocumentsContract.buildDocumentUriUsingTree(tree, curDocId)

                    val needsMove = targetParentId != null && targetParentId != curParentId
                    var moveSucceeded = !needsMove
                    if (needsMove) {
                        emit("Moving PDF on device", curName)
                        val movedRes = moveLocalDocumentSafely(
                            context = context,
                            tree = tree,
                            docUri = curUri,
                            sourceParentDocId = curParentId,
                            targetParentDocId = targetParentId!!,
                            desiredName = op.newLocalName ?: curName,
                            isFolder = false,
                            cancelled = cancelled,
                        )
                        if (movedRes != null) {
                            moveSucceeded = true
                            val prevId = curDocId
                            val prevUriStr = curUri.toString()
                            curDocId = movedRes.docId
                            curUri = movedRes.uri
                            curName = movedRes.actualName
                            curParentId = targetParentId
                            recordLocalRewrite(prevId, curDocId)
                            store.renameFileLink(
                                oldLocalFileId = prevId,
                                newLocalFileId = curDocId,
                                newFileName = curName,
                                renamedAt = System.currentTimeMillis(),
                                markPendingRemote = op.base.pendingRemoteRename,
                                newDriveName = op.base.driveName,
                                newDriveModified = op.remoteFile.modified,
                                newLocalParentId = curParentId,
                                markPendingRemoteMove = false,
                            )
                            callbacks.onLocalRenamedOrMoved(prevId, curDocId, prevUriStr, curUri.toString(), curName)
                            moved++
                        }
                    }

                    val needsRename = op.newLocalName != null && !curName.equals(op.newLocalName, ignoreCase = false)
                    var renameSucceeded = !needsRename
                    if (needsRename) {
                        emit("Renaming PDF on device", "$curName → ${op.newLocalName}")
                        val taken = listLocalDisplayNamesLower(context, tree, curParentId)
                        taken.remove(curName.lowercase())
                        val safeName = uniqueSafeName(op.newLocalName!!, taken, isFolder = false)
                        val renamedRes = renameLocalWithCollisionFallback(context, curUri, safeName, taken, isFolder = false)
                        if (renamedRes != null) {
                            renameSucceeded = true
                            val prevId = curDocId
                            val prevUriStr = curUri.toString()
                            curDocId = renamedRes.docId
                            curUri = renamedRes.uri
                            curName = renamedRes.actualName
                            recordLocalRewrite(prevId, curDocId)
                            store.renameFileLink(
                                oldLocalFileId = prevId,
                                newLocalFileId = curDocId,
                                newFileName = curName,
                                renamedAt = System.currentTimeMillis(),
                                markPendingRemote = false,
                                newDriveName = op.remoteFile.name,
                                newDriveModified = op.remoteFile.modified,
                                newLocalParentId = curParentId,
                                markPendingRemoteMove = if (moveSucceeded) false else op.base.pendingRemoteMove,
                            )
                            callbacks.onLocalRenamedOrMoved(prevId, curDocId, prevUriStr, curUri.toString(), curName)
                            renamed++
                        }
                    }

                    val postBase = resolvePostLocalMoveBase(
                        baseDriveParentId = op.base.driveParentId,
                        baseDriveName = op.base.driveName,
                        basePendingRemoteMove = op.base.pendingRemoteMove,
                        basePendingRemoteRename = op.base.pendingRemoteRename,
                        remoteParentDriveId = op.remoteFile.parentDriveId,
                        remoteName = op.remoteFile.name,
                        moveSucceeded = moveSucceeded,
                        renameSucceeded = renameSucceeded,
                    )
                    val freshMeta = querySingleMeta(context, curUri)
                    if (freshMeta != null) updatedLocalSnapshots[curDocId] = freshMeta
                    updatedLocalNames[curDocId] = curName
                    store.upsertFileLink(
                        DriveSyncStore.FileLink(
                            localFileId = curDocId,
                            treeUri = plan.treeUri,
                            localParentId = curParentId,
                            fileName = curName,
                            driveFileId = op.remoteFile.driveId,
                            driveParentId = postBase.driveParentId,
                            localMd5 = op.localFile.cleanMd5.ifBlank { op.base.localMd5 },
                            driveMd5 = op.remoteFile.md5,
                            localModified = freshMeta?.first ?: op.localFile.modified,
                            driveModified = op.remoteFile.modified,
                            localSize = freshMeta?.second ?: op.localFile.size,
                            lastSyncedAt = System.currentTimeMillis(),
                            driveName = postBase.driveName,
                            pendingRemoteRename = postBase.pendingRemoteRename,
                            localRenamedAt = if (postBase.pendingRemoteMove || postBase.pendingRemoteRename) op.base.localRenamedAt else 0L,
                            pendingRemoteMove = postBase.pendingRemoteMove,
                            localKind = syncKindForLocalFile(op.localFile),
                        ),
                    )
                }

                is SyncOp.UploadNewFile -> {
                    processed++
                    val curLocalId = resolveLocalId(op.localFile.localId)
                    val curLocalParent = resolveLocalId(op.localFile.parentLocalId)
                    val targetDriveParent = resolveDriveId(op.targetParentDriveId)
                    if (isUnresolvedPlaceholder(curLocalId) || isUnresolvedPlaceholder(curLocalParent) || isUnresolvedPlaceholder(targetDriveParent)) {
                        deferred++
                        continue
                    }
                    val curUri = DocumentsContract.buildDocumentUriUsingTree(tree, curLocalId)
                    val driveName = op.targetDriveName
                    emit(
                        when {
                            op.localFile.isCanvas -> "Exporting & uploading canvas"
                            op.localFile.isMarkdown -> "Uploading Markdown"
                            else -> "Uploading PDF"
                        },
                        driveName,
                    )

                    val prepared = prepareSyncFileUpload(
                        context, curUri, driveName, op.localFile.size, cancelled,
                        op.localFile.isCanvas, op.localFile.isMarkdown,
                    )
                    try {
                        val created = withDriveToken(getToken) { tok ->
                            GoogleDriveApi.uploadNewFile(
                                accessToken = tok,
                                name = prepared.driveName,
                                mimeType = prepared.mimeType,
                                parentId = targetDriveParent,
                                contentLength = prepared.size.takeIf { it > 0L } ?: -1L,
                                openInput = { prepared.openInput(context) },
                                cancelled = cancelled,
                                appProperties = prepared.appProperties,
                            )
                        }
                        uploaded++
                        val freshMeta = querySingleMeta(context, curUri)
                        store.upsertFileLink(
                            DriveSyncStore.FileLink(
                                localFileId = curLocalId,
                                treeUri = plan.treeUri,
                                localParentId = curLocalParent,
                                fileName = op.localFile.name,
                                driveFileId = created.id,
                                driveParentId = created.parents.firstOrNull() ?: targetDriveParent,
                                localMd5 = prepared.md5,
                                driveMd5 = created.md5Checksum.ifBlank { prepared.md5 },
                                localModified = freshMeta?.first ?: op.localFile.modified,
                                driveModified = created.modifiedTimeMs,
                                localSize = freshMeta?.second ?: op.localFile.size,
                                lastSyncedAt = System.currentTimeMillis(),
                                driveName = created.name,
                                pendingRemoteRename = false,
                                localRenamedAt = 0L,
                                pendingRemoteMove = false,
                                localKind = syncKindForLocalFile(op.localFile),
                            ),
                        )
                    } finally {
                        prepared.cleanup()
                    }
                }

                is SyncOp.UploadUpdateFile -> {
                    processed++
                    val curLocalId = resolveLocalId(op.localFile.localId)
                    val curLocalParent = resolveLocalId(op.localFile.parentLocalId)
                    val targetDriveParent = resolveDriveId(op.targetParentDriveId)
                    if (isUnresolvedPlaceholder(curLocalId) || isUnresolvedPlaceholder(curLocalParent) || isUnresolvedPlaceholder(targetDriveParent)) {
                        deferred++
                        continue
                    }
                    val curUri = DocumentsContract.buildDocumentUriUsingTree(tree, curLocalId)
                    val expectedRemote = updatedRemoteSnapshots[op.remoteFile.driveId] ?: op.remoteFile
                    val effectiveUploadDriveName = if (op.remoteFile.driveId in updatedRemoteSnapshots) {
                        expectedRemote.name
                    } else {
                        op.targetDriveName
                    }
                    emit(
                        when {
                            op.localFile.isCanvas -> "Exporting & updating canvas"
                            op.localFile.isMarkdown -> "Updating Markdown on Drive"
                            else -> "Updating PDF on Drive"
                        },
                        effectiveUploadDriveName,
                    )

                    // Item 13 (TOCTOU): Verify remote Drive file & local file didn't change since Preview.
                    val liveRemote = withDriveToken(getToken) { tok ->
                        GoogleDriveApi.getFile(tok, op.remoteFile.driveId)
                    }
                    if (verifyRemoteUnchanged(liveRemote, expectedRemote, allowAlreadyGone = false) != ToctouDecision.PROCEED) {
                        deferred++
                        continue
                    }
                    val expectedLocal = updatedLocalSnapshots[curLocalId] ?: (op.localFile.modified to op.localFile.size)
                    val liveLocal = querySingleMeta(context, curUri)
                    if (verifyLocalUnchanged(liveLocal, expectedLocal.first, expectedLocal.second, allowAlreadyGone = false) != ToctouDecision.PROCEED) {
                        deferred++
                        continue
                    }

                    val prepared = prepareSyncFileUpload(
                        context, curUri, effectiveUploadDriveName, op.localFile.size, cancelled,
                        op.localFile.isCanvas, op.localFile.isMarkdown,
                    )
                    try {
                        val updated = withDriveToken(getToken) { tok ->
                            GoogleDriveApi.updateFileContent(
                                accessToken = tok,
                                fileId = op.remoteFile.driveId,
                                mimeType = prepared.mimeType,
                                contentLength = prepared.size.takeIf { it > 0L } ?: -1L,
                                openInput = { prepared.openInput(context) },
                                cancelled = cancelled,
                                name = prepared.driveName,
                                appProperties = prepared.appProperties,
                            )
                        }
                        uploaded++
                        val freshMeta = querySingleMeta(context, curUri)
                        val resolvedMeta = resolvePostTransferFileMeta(
                            plannedLocalName = op.localFile.name,
                            updatedLocalName = updatedLocalNames[curLocalId],
                            plannedRemote = op.remoteFile,
                            updatedRemoteSnapshot = updatedRemoteSnapshots[op.remoteFile.driveId],
                            liveRemote = updated,
                        )
                        store.upsertFileLink(
                            DriveSyncStore.FileLink(
                                localFileId = curLocalId,
                                treeUri = plan.treeUri,
                                localParentId = curLocalParent,
                                fileName = resolvedMeta.localFileName,
                                driveFileId = updated.id,
                                driveParentId = resolvedMeta.driveParentId.ifBlank { targetDriveParent },
                                localMd5 = prepared.md5,
                                driveMd5 = updated.md5Checksum.ifBlank { prepared.md5 },
                                localModified = freshMeta?.first ?: op.localFile.modified,
                                driveModified = resolvedMeta.driveModified,
                                localSize = freshMeta?.second ?: op.localFile.size,
                                lastSyncedAt = System.currentTimeMillis(),
                                driveName = resolvedMeta.driveName,
                                pendingRemoteRename = false,
                                localRenamedAt = 0L,
                                pendingRemoteMove = false,
                                localKind = syncKindForLocalFile(op.localFile),
                            ),
                        )
                    } finally {
                        prepared.cleanup()
                    }
                }

                is SyncOp.DownloadNewFile -> {
                    processed++
                    val parentLocalId = resolveLocalId(op.targetParentLocalId)
                    if (isUnresolvedPlaceholder(parentLocalId)) {
                        deferred++
                        continue
                    }
                    val existingNames = listLocalDisplayNamesLower(context, tree, parentLocalId)
                    val desiredName = syncNameForRemote(op.remoteFile)
                    val targetName = uniqueSafeName(desiredName, existingNames, isFolder = false)
                    emit(if (op.remoteFile.isMarkdown) "Downloading Markdown" else "Downloading PDF", targetName)

                    val createdUri = createLocalFile(
                        context, tree, parentLocalId, targetName,
                        if (op.remoteFile.isMarkdown) MIME_MARKDOWN else "application/pdf",
                    ) ?: run {
                        deferred++
                        continue
                    }
                    val localMd5 = try {
                        downloadIntoExistingUri(context, getToken, op.remoteFile.driveId, createdUri, op.remoteFile.size, cancelled)
                    } catch (t: Throwable) {
                        runCatching { DocumentsContract.deleteDocument(context.contentResolver, createdUri) }
                        throw t
                    }
                    val createdDocId = DocumentsContract.getDocumentId(createdUri)
                    val actualName = queryDisplayName(context, createdUri) ?: targetName
                    val meta = querySingleMeta(context, createdUri)
                    downloaded++
                    store.upsertFileLink(
                        DriveSyncStore.FileLink(
                            localFileId = createdDocId,
                            treeUri = plan.treeUri,
                            localParentId = parentLocalId,
                            fileName = actualName,
                            driveFileId = op.remoteFile.driveId,
                            driveParentId = op.remoteFile.parentDriveId,
                            localMd5 = localMd5,
                            driveMd5 = op.remoteFile.md5.ifBlank { localMd5 },
                            localModified = meta?.first ?: System.currentTimeMillis(),
                            driveModified = op.remoteFile.modified,
                            localSize = meta?.second ?: op.remoteFile.size,
                            lastSyncedAt = System.currentTimeMillis(),
                            driveName = op.remoteFile.name,
                            pendingRemoteMove = false,
                            localKind = if (op.remoteFile.isMarkdown) DriveSyncStore.KIND_MARKDOWN else DriveSyncStore.KIND_PDF,
                        ),
                    )
                }

                is SyncOp.DownloadUpdateFile -> {
                    processed++
                    val curLocalId = resolveLocalId(op.localFile.localId)
                    val curLocalParent = resolveLocalId(op.localFile.parentLocalId)
                    if (isUnresolvedPlaceholder(curLocalId) || isUnresolvedPlaceholder(curLocalParent)) {
                        deferred++
                        continue
                    }
                    val curLocalName = updatedLocalNames[curLocalId] ?: op.localFile.name
                    val curUri = DocumentsContract.buildDocumentUriUsingTree(tree, curLocalId)
                    emit(if (op.localFile.isMarkdown) "Updating local Markdown" else "Updating local PDF", curLocalName)

                    // Item 13 (TOCTOU): Verify local file wasn't edited & remote Drive file wasn't changed since Preview.
                    val expectedLocal = updatedLocalSnapshots[curLocalId] ?: (op.localFile.modified to op.localFile.size)
                    val liveLocal = querySingleMeta(context, curUri)
                    if (verifyLocalUnchanged(liveLocal, expectedLocal.first, expectedLocal.second, allowAlreadyGone = false) != ToctouDecision.PROCEED) {
                        deferred++
                        continue
                    }
                    val expectedRemote = updatedRemoteSnapshots[op.remoteFile.driveId] ?: op.remoteFile
                    val liveRemote = withDriveToken(getToken) { tok ->
                        GoogleDriveApi.getFile(tok, op.remoteFile.driveId)
                    }
                    if (verifyRemoteUnchanged(liveRemote, expectedRemote, allowAlreadyGone = false) != ToctouDecision.PROCEED) {
                        deferred++
                        continue
                    }

                    val newMd5 = downloadIntoExistingUri(context, getToken, op.remoteFile.driveId, curUri, op.remoteFile.size, cancelled)
                    val newMeta = querySingleMeta(context, curUri)
                    downloaded++
                    callbacks.onLocalContentUpdated(curUri.toString())
                    val resolvedMeta = resolvePostTransferFileMeta(
                        plannedLocalName = op.localFile.name,
                        updatedLocalName = updatedLocalNames[curLocalId],
                        plannedRemote = op.remoteFile,
                        updatedRemoteSnapshot = updatedRemoteSnapshots[op.remoteFile.driveId],
                        liveRemote = liveRemote,
                    )
                    store.upsertFileLink(
                        DriveSyncStore.FileLink(
                            localFileId = curLocalId,
                            treeUri = plan.treeUri,
                            localParentId = curLocalParent,
                            fileName = resolvedMeta.localFileName,
                            driveFileId = op.remoteFile.driveId,
                            driveParentId = resolvedMeta.driveParentId,
                            localMd5 = newMd5,
                            driveMd5 = resolvedMeta.driveMd5.ifBlank { newMd5 },
                            localModified = newMeta?.first ?: System.currentTimeMillis(),
                            driveModified = resolvedMeta.driveModified,
                            localSize = newMeta?.second ?: op.remoteFile.size,
                            lastSyncedAt = System.currentTimeMillis(),
                            driveName = resolvedMeta.driveName,
                            pendingRemoteMove = false,
                            localKind = syncKindForLocalFile(op.localFile),
                        ),
                    )
                }

                is SyncOp.ConflictCopyRemote -> {
                    processed++
                    val curLocalId = resolveLocalId(op.localFile.localId)
                    val curLocalParent = resolveLocalId(op.localFile.parentLocalId)
                    if (isUnresolvedPlaceholder(curLocalId) || isUnresolvedPlaceholder(curLocalParent)) {
                        deferred++
                        continue
                    }
                    val curLocalName = updatedLocalNames[curLocalId] ?: op.localFile.name
                    val expectedRemote = updatedRemoteSnapshots[op.remoteFile.driveId] ?: op.remoteFile
                    val curUri = DocumentsContract.buildDocumentUriUsingTree(tree, curLocalId)
                    emit("Resolving conflict", curLocalName)

                    // 1. Download remote copy safely beside the local file (never overwrites local handwriting!).
                    val existingNames = listLocalDisplayNamesLower(context, tree, curLocalParent)
                    val conflictName = uniqueConflictName(syncNameForRemote(expectedRemote), existingNames)
                    val conflictUri = createLocalFile(
                        context, tree, curLocalParent, conflictName,
                        if (expectedRemote.isMarkdown) MIME_MARKDOWN else "application/pdf",
                    )
                    if (conflictUri != null) {
                        try {
                            downloadIntoExistingUri(context, getToken, op.remoteFile.driveId, conflictUri, op.remoteFile.size, cancelled)
                        } catch (t: Throwable) {
                            runCatching { DocumentsContract.deleteDocument(context.contentResolver, conflictUri) }
                            throw t
                        }
                    }
                    conflicts++

                    // 2. Optionally upload the local content to Drive if local won the tie-break.
                    val prepared = prepareSyncFileUpload(
                        context, curUri, sanitizeName(curLocalName), op.localFile.size, cancelled,
                        isCanvas = false, isMarkdown = op.localFile.isMarkdown,
                    )
                    try {
                        val freshMeta = querySingleMeta(context, curUri)
                        if (op.uploadLocalCleanAfter) {
                            val updated = withDriveToken(getToken) { tok ->
                                GoogleDriveApi.updateFileContent(
                                    accessToken = tok,
                                    fileId = op.remoteFile.driveId,
                                    mimeType = prepared.mimeType,
                                    contentLength = prepared.size.takeIf { it > 0L } ?: -1L,
                                    openInput = { prepared.openInput(context) },
                                    cancelled = cancelled,
                                    name = prepared.driveName,
                                )
                            }
                            val resolvedMeta = resolvePostTransferFileMeta(
                                plannedLocalName = op.localFile.name,
                                updatedLocalName = updatedLocalNames[curLocalId],
                                plannedRemote = op.remoteFile,
                                updatedRemoteSnapshot = updatedRemoteSnapshots[op.remoteFile.driveId],
                                liveRemote = updated,
                            )
                            store.upsertFileLink(
                                DriveSyncStore.FileLink(
                                    localFileId = curLocalId,
                                    treeUri = plan.treeUri,
                                    localParentId = curLocalParent,
                                    fileName = resolvedMeta.localFileName,
                                    driveFileId = updated.id,
                                    driveParentId = resolvedMeta.driveParentId,
                                    localMd5 = prepared.md5,
                                    driveMd5 = updated.md5Checksum.ifBlank { prepared.md5 },
                                    localModified = freshMeta?.first ?: op.localFile.modified,
                                    driveModified = resolvedMeta.driveModified,
                                    localSize = freshMeta?.second ?: op.localFile.size,
                                    lastSyncedAt = System.currentTimeMillis(),
                                    driveName = resolvedMeta.driveName,
                                    pendingRemoteMove = false,
                                    localKind = syncKindForLocalFile(op.localFile),
                                ),
                            )
                        } else {
                            val resolvedMeta = resolvePostTransferFileMeta(
                                plannedLocalName = op.localFile.name,
                                updatedLocalName = updatedLocalNames[curLocalId],
                                plannedRemote = op.remoteFile,
                                updatedRemoteSnapshot = updatedRemoteSnapshots[op.remoteFile.driveId],
                                liveRemote = null,
                            )
                            store.upsertFileLink(
                                DriveSyncStore.FileLink(
                                    localFileId = curLocalId,
                                    treeUri = plan.treeUri,
                                    localParentId = curLocalParent,
                                    fileName = resolvedMeta.localFileName,
                                    driveFileId = op.remoteFile.driveId,
                                    driveParentId = resolvedMeta.driveParentId,
                                    localMd5 = prepared.md5,
                                    driveMd5 = resolvedMeta.driveMd5,
                                    localModified = freshMeta?.first ?: op.localFile.modified,
                                    driveModified = resolvedMeta.driveModified,
                                    localSize = freshMeta?.second ?: op.localFile.size,
                                    lastSyncedAt = System.currentTimeMillis(),
                                    driveName = resolvedMeta.driveName,
                                    pendingRemoteMove = false,
                                    localKind = syncKindForLocalFile(op.localFile),
                                ),
                            )
                        }
                    } finally {
                        prepared.cleanup()
                    }
                }

                is SyncOp.TrashRemoteFile -> {
                    processed++
                    emit("Moving to Drive Trash", op.remoteFile.name)
                    // Item 13 (TOCTOU): Verify remote file wasn't updated on another device since Preview.
                    val expectedRemote = updatedRemoteSnapshots[op.remoteFile.driveId] ?: op.remoteFile
                    val liveRemote = withDriveToken(getToken) { tok ->
                        GoogleDriveApi.getFile(tok, op.remoteFile.driveId)
                    }
                    when (verifyRemoteUnchanged(liveRemote, expectedRemote, allowAlreadyGone = true)) {
                        ToctouDecision.DEFER_CHANGED -> {
                            deferred++
                            continue
                        }
                        ToctouDecision.ALREADY_GONE -> {
                            store.deleteFileLink(op.base.localId)
                            store.deleteFileLinkByDriveId(op.remoteFile.driveId)
                            continue
                        }
                        ToctouDecision.PROCEED -> Unit
                    }
                    val trashed = withDriveToken(getToken) { tok ->
                        GoogleDriveApi.trashFile(tok, op.remoteFile.driveId)
                    }
                    if (trashed) {
                        deletedRemote++
                        store.deleteFileLink(op.base.localId)
                        store.deleteFileLinkByDriveId(op.remoteFile.driveId)
                    }
                }

                is SyncOp.TrashLocalFile -> {
                    processed++
                    val curLocalId = resolveLocalId(op.localFile.localId)
                    val curParentId = resolveLocalId(op.localFile.parentLocalId)
                    if (isUnresolvedPlaceholder(curLocalId) || isUnresolvedPlaceholder(curParentId)) {
                        deferred++
                        continue
                    }
                    val curUri = DocumentsContract.buildDocumentUriUsingTree(tree, curLocalId)
                    emit("Moving to App Trash", op.localFile.name)
                    // Item 13 (TOCTOU): Verify local file wasn't edited/annotated since Preview before trashing.
                    val expectedLocal = updatedLocalSnapshots[curLocalId] ?: (op.localFile.modified to op.localFile.size)
                    val liveLocal = querySingleMeta(context, curUri)
                    when (verifyLocalUnchanged(liveLocal, expectedLocal.first, expectedLocal.second, allowAlreadyGone = true)) {
                        ToctouDecision.DEFER_CHANGED -> {
                            markLocalAncestorsDeferred(curParentId)
                            deferred++
                            continue
                        }
                        ToctouDecision.ALREADY_GONE -> {
                            store.deleteFileLink(curLocalId)
                            store.deleteFileLinkByDriveId(op.base.driveId)
                            continue
                        }
                        ToctouDecision.PROCEED -> Unit
                    }
                    val ok = callbacks.trashLocalItem(curLocalId, curParentId, op.localFile.name, isDir = false)
                    if (ok) {
                        deletedLocal++
                        store.deleteFileLink(curLocalId)
                        store.deleteFileLinkByDriveId(op.base.driveId)
                        callbacks.onLocalDeleted(curLocalId, curUri.toString(), isDir = false)
                    } else {
                        markLocalAncestorsDeferred(curParentId)
                        deferred++
                    }
                }

                is SyncOp.TrashRemoteFolder -> {
                    processed++
                    emit("Moving folder to Drive Trash", op.remoteFolder.name)
                    // Item 13 (TOCTOU): Never trash a remote folder if any child was deferred/added or folder changed since Preview!
                    val liveFolder = withDriveToken(getToken) { tok ->
                        GoogleDriveApi.getFile(tok, op.remoteFolder.driveId)
                    }
                    val liveChildren = if (liveFolder != null && !liveFolder.trashed) {
                        withDriveToken(getToken) { tok ->
                            GoogleDriveApi.listChildren(tok, op.remoteFolder.driveId, cancelled)
                        }
                    } else {
                        emptyList()
                    }
                    when (verifyRemoteFolderSafeToTrash(liveFolder, op.remoteFolder, liveChildren)) {
                        ToctouDecision.DEFER_CHANGED -> {
                            deferred++
                            continue
                        }
                        ToctouDecision.ALREADY_GONE -> {
                            store.deleteFolderLink(op.base.localId)
                            store.deleteFolderLinkByDriveId(op.remoteFolder.driveId)
                            continue
                        }
                        ToctouDecision.PROCEED -> Unit
                    }
                    val trashed = withDriveToken(getToken) { tok ->
                        GoogleDriveApi.trashFile(tok, op.remoteFolder.driveId)
                    }
                    if (trashed) {
                        deletedRemote++
                        store.deleteFolderLink(op.base.localId)
                        store.deleteFolderLinkByDriveId(op.remoteFolder.driveId)
                    }
                }

                is SyncOp.TrashLocalFolder -> {
                    processed++
                    val curLocalId = resolveLocalId(op.localFolder.localId)
                    val curParentId = resolveLocalId(op.localFolder.parentLocalId)
                    if (isUnresolvedPlaceholder(curLocalId) || isUnresolvedPlaceholder(curParentId)) {
                        deferred++
                        continue
                    }
                    // Protect folder_links if any descendant file/folder trash was deferred (e.g. TOCTOU).
                    if (curLocalId in deferredLocalParentIds) {
                        markLocalAncestorsDeferred(curParentId)
                        deferred++
                        continue
                    }
                    val curUri = DocumentsContract.buildDocumentUriUsingTree(tree, curLocalId)
                    // Safety invariant: NEVER delete a local folder if ANY file/folder (e.g. .xnote/.xcanvas/.docx)
                    // still lives inside it on disk!
                    if (hasAnyRawLocalChildren(context, tree, curLocalId)) {
                        store.deleteFolderLink(curLocalId)
                        store.deleteFolderLinkByDriveId(op.base.driveId)
                        continue
                    }
                    emit("Moving folder to App Trash", op.localFolder.name)
                    val ok = callbacks.trashLocalItem(curLocalId, curParentId, op.localFolder.name, isDir = true)
                    if (ok) {
                        deletedLocal++
                        store.deleteFolderLink(curLocalId)
                        store.deleteFolderLinkByDriveId(op.base.driveId)
                        callbacks.onLocalDeleted(curLocalId, curUri.toString(), isDir = true)
                    } else {
                        markLocalAncestorsDeferred(curParentId)
                        deferred++
                    }
                }
            }
        }

        // Mark scope initialized once the full plan completes cleanly.
        store.markScopeInitialized(plan.scopeKey)

        SyncSummary(
            uploaded = uploaded,
            downloaded = downloaded,
            moved = moved,
            skipped = plan.skippedCount,
            conflicts = conflicts,
            renamed = renamed,
            deletedRemote = deletedRemote,
            deletedLocal = deletedLocal,
            deferred = deferred,
        )
    }

    // ============================================================================================
    // HELPERS: Naming, Clean PDF Extraction & Hashing, SAF I/O
    // ============================================================================================

    internal fun driveNameForLocal(localName: String): String =
        if (DocumentKind.ofName(localName) == DocumentKind.CANVAS) {
            ensurePdfExtension(sanitizeName(DocumentKind.stripSuffix(localName)))
        } else {
            sanitizeName(localName)
        }

    internal fun canvasConflictDriveName(localName: String): String =
        "${sanitizeName(DocumentKind.stripSuffix(localName))} (Canvas).pdf"

    internal fun sanitizeName(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .trim()
            .trim('.')
            .ifBlank { "Untitled" }

    internal fun ensurePdfExtension(name: String): String =
        if (name.endsWith(".pdf", ignoreCase = true)) name else "$name.pdf"

    internal fun ensureMarkdownExtension(name: String): String =
        if (DocumentKind.ofName(name) == DocumentKind.MARKDOWN) name else "$name.md"

    private fun syncNameForRemote(file: RemoteFileNode): String =
        if (file.isMarkdown) ensureMarkdownExtension(sanitizeName(file.name))
        else ensurePdfExtension(sanitizeName(file.name))

    private fun syncKindForLocalFile(file: LocalFileNode): String = when {
        file.isCanvas -> DriveSyncStore.KIND_XCANVAS
        file.isMarkdown -> DriveSyncStore.KIND_MARKDOWN
        else -> DriveSyncStore.KIND_PDF
    }

    internal fun isSupportedSyncFile(name: String, mimeType: String): Boolean {
        if (mimeType.startsWith("application/vnd.google-apps.")) return false
        return isSupportedSyncPdf(name, mimeType) ||
            DocumentKind.ofName(name) == DocumentKind.MARKDOWN ||
            mimeType.equals(MIME_MARKDOWN, ignoreCase = true)
    }

    internal fun isSupportedSyncPdf(name: String, mimeType: String): Boolean {
        if (mimeType.startsWith("application/vnd.google-apps.")) return false
        return DocumentKind.ofName(name) == DocumentKind.PDF || mimeType.equals("application/pdf", ignoreCase = true)
    }

    /**
     * Computes the exact base byte range `[0, baseEnd)` for a note-backed `XnotesPdf` (one without
     * `assets/source.pdf`), stripping any incremental edit tail so both MD5 calculation and upload
     * operate on identical bytes and match Drive's `md5Checksum` without re-upload loops.
     */
    internal fun computeXnotesPdfBaseEnd(insp: XnotesPdf.Inspection, fileSize: Long): Long = when (insp) {
        is XnotesPdf.Inspection.Ours -> (insp.tailStart ?: fileSize).coerceIn(0L, fileSize)
        is XnotesPdf.Inspection.Torn -> (insp.own.tailStart ?: insp.ownLength).coerceIn(0L, fileSize)
        is XnotesPdf.Inspection.Appended -> fileSize
        is XnotesPdf.Inspection.Plain,
        is XnotesPdf.Inspection.Unreadable,
        -> fileSize
    }

    internal fun inspectXnotesPdfBaseEnd(ch: FileChannel): Long =
        computeXnotesPdfBaseEnd(XnotesPdf.inspect(ch), ch.size())

    /**
     * Resolves a collision-free name by appending ` (1)`, ` (2)`, … (preserving file extension
     * when [isFolder] is false) whenever [desiredName] already exists in [takenLower].
     */
    internal fun uniqueSafeName(
        desiredName: String,
        takenLower: MutableSet<String>,
        isFolder: Boolean,
    ): String {
        if (desiredName.lowercase() !in takenLower) {
            takenLower.add(desiredName.lowercase())
            return desiredName
        }
        val dot = if (isFolder) -1 else desiredName.lastIndexOf('.')
        val stem = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val ext = if (dot > 0) desiredName.substring(dot) else ""
        var n = 1
        var candidate = "$stem ($n)$ext"
        while (candidate.lowercase() in takenLower) {
            n++
            candidate = "$stem ($n)$ext"
        }
        takenLower.add(candidate.lowercase())
        return candidate
    }

    private fun uniqueConflictName(originalName: String, takenLower: MutableSet<String>): String {
        val dot = originalName.lastIndexOf('.')
        val stem = if (dot > 0) originalName.substring(0, dot) else originalName
        val ext = if (dot > 0) originalName.substring(dot) else ""
        var candidate = "$stem (conflict)$ext"
        var n = 2
        while (candidate.lowercase() in takenLower) {
            candidate = "$stem (conflict $n)$ext"
            n++
        }
        takenLower.add(candidate.lowercase())
        return candidate
    }

    /**
     * Inspects a `.pdf` once under [PdfExports.locked] and computes its sync MD5:
     * - PDF-backed `XnotesPdf` (with `assets/source.pdf`): hashes clean `assets/source.pdf` only
     *   (using `FileWindow(ch, 0L, insp.ownLength)` for `Appended` and `Torn` bounds safety).
     * - Note-backed `XnotesPdf` (without `assets/source.pdf`, e.g. blank notes / summaries): hashes
     *   exact base byte range `[0, baseEnd)` from [computeXnotesPdfBaseEnd].
     * - Plain `.pdf`: hashes entire file bytes.
     */
    private fun inspectAndHashPdf(
        context: Context,
        uri: Uri,
        cancelled: () -> Boolean,
    ): Pair<Boolean, String?> = PdfExports.locked(uri.toString()) {
        try {
            val inspected = context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { fis ->
                    val ch = fis.channel
                    val fileSize = ch.size()
                    val insp = XnotesPdf.inspect(ch)
                    val oursAndWin: Pair<XnotesPdf.Inspection.Ours, FileChannel>? = when (insp) {
                        is XnotesPdf.Inspection.Ours -> insp to ch
                        is XnotesPdf.Inspection.Appended -> insp.own to FileWindow(ch, 0L, insp.ownLength)
                        is XnotesPdf.Inspection.Torn -> insp.own to FileWindow(ch, 0L, insp.ownLength)
                        else -> null
                    }
                    if (oursAndWin != null) {
                        val (ours, targetCh) = oursAndWin
                        val embeddedWin = XnotesPdf.embedded(targetCh, ours)
                        if (embeddedWin != null) {
                            val sourceHash = streamSourcePdfFromZip(Channels.newInputStream(embeddedWin), out = null, cancelled = cancelled)
                            if (sourceHash != null) return@use true to sourceHash
                        }
                        val baseEnd = computeXnotesPdfBaseEnd(insp, fileSize)
                        val baseHash = computeStreamMd5(Channels.newInputStream(FileWindow(ch, 0L, baseEnd)), cancelled)
                        true to baseHash
                    } else {
                        false to computeStreamMd5(Channels.newInputStream(FileWindow(ch, 0L, fileSize)), cancelled)
                    }
                }
            }
            inspected ?: (false to runCatching { computeUriMd5(context, uri, cancelled) }.getOrNull())
        } catch (c: GoogleDriveApi.CancelledException) {
            throw c
        } catch (_: Throwable) {
            false to runCatching { computeUriMd5(context, uri, cancelled) }.getOrNull()
        }
    }

    /**
     * Computes clean PDF MD5 without creating any temp file (identical byte range to [prepareCleanPdfUpload]).
     */
    private fun computeQuickCleanPdfMd5(
        context: Context,
        uri: Uri,
        cancelled: () -> Boolean,
    ): String? = inspectAndHashPdf(context, uri, cancelled).second

    private fun prepareSyncFileUpload(
        context: Context,
        uri: Uri,
        driveName: String,
        localSize: Long,
        cancelled: () -> Boolean,
        isCanvas: Boolean,
        isMarkdown: Boolean,
    ): PreparedUpload = when {
        isCanvas -> prepareCanvasPdfUpload(context, uri, driveName, cancelled)
        isMarkdown -> prepareRawMarkdownUpload(context, uri, driveName, localSize, cancelled)
        else -> prepareCleanPdfUpload(context, uri, driveName, localSize, cancelled)
    }

    private fun prepareRawMarkdownUpload(
        context: Context,
        uri: Uri,
        driveName: String,
        localSize: Long,
        cancelled: () -> Boolean,
    ): PreparedUpload {
        val targetDriveName = ensureMarkdownExtension(sanitizeName(driveName))
        val prepared = context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { fis ->
                val size = fis.channel.size()
                val md5 = computeStreamMd5(Channels.newInputStream(FileWindow(fis.channel, 0L, size)), cancelled)
                md5 to size
            }
        } ?: (computeUriMd5(context, uri, cancelled) to localSize)
        return PreparedUpload(
            driveName = targetDriveName,
            mimeType = MIME_MARKDOWN,
            md5 = prepared.first,
            size = prepared.second,
            tempFile = null,
            rawUri = uri,
            isDerivedFromNote = false,
        )
    }

    /**
     * Prepares the clean upload payload for a `.pdf`:
     * - PDF-backed `XnotesPdf` (`assets/source.pdf`): extracts clean `assets/source.pdf` (ignoring handwriting).
     * - Note-backed `XnotesPdf` (no `assets/source.pdf`): uploads exact `[0, baseEnd)` range
     *   (streams `rawUri` directly when `baseEnd == fileSize`; writes first `baseEnd` bytes when `baseEnd < fileSize`).
     * - Plain `.pdf`: streams original URI directly with zero temp copy.
     */
    @Throws(IOException::class)
    private fun prepareCleanPdfUpload(
        context: Context,
        uri: Uri,
        driveName: String,
        localSize: Long,
        cancelled: () -> Boolean,
    ): PreparedUpload = PdfExports.locked(uri.toString()) {
        val targetDriveName = ensurePdfExtension(driveName)
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { fis ->
                val ch = fis.channel
                val fileSize = ch.size()
                val insp = XnotesPdf.inspect(ch)
                val oursAndWin: Pair<XnotesPdf.Inspection.Ours, FileChannel>? = when (insp) {
                    is XnotesPdf.Inspection.Ours -> insp to ch
                    is XnotesPdf.Inspection.Appended -> insp.own to FileWindow(ch, 0L, insp.ownLength)
                    is XnotesPdf.Inspection.Torn -> insp.own to FileWindow(ch, 0L, insp.ownLength)
                    else -> null
                }
                if (oursAndWin != null) {
                    val (ours, targetCh) = oursAndWin
                    val embeddedWin = XnotesPdf.embedded(targetCh, ours)
                    if (embeddedWin != null) {
                        val tmp = File.createTempFile("drive_clean_pdf_", ".pdf", context.cacheDir)
                        try {
                            val extractedMd5 = FileOutputStream(tmp).use { out ->
                                streamSourcePdfFromZip(Channels.newInputStream(embeddedWin), out = out, cancelled = cancelled)
                            }
                            if (extractedMd5 != null && tmp.length() > 0L) {
                                return@locked PreparedUpload(
                                    driveName = targetDriveName,
                                    mimeType = "application/pdf",
                                    md5 = extractedMd5,
                                    size = tmp.length(),
                                    tempFile = tmp,
                                    rawUri = null,
                                    isDerivedFromNote = true,
                                )
                            }
                            runCatching { tmp.delete() }
                        } catch (t: Throwable) {
                            runCatching { tmp.delete() }
                            throw t
                        }
                    }

                    // Note-backed XnotesPdf (no assets/source.pdf): use exact [0, baseEnd) byte range!
                    val baseEnd = computeXnotesPdfBaseEnd(insp, fileSize)
                    if (baseEnd == fileSize) {
                        val md5 = computeStreamMd5(Channels.newInputStream(FileWindow(ch, 0L, fileSize)), cancelled)
                        return@locked PreparedUpload(
                            driveName = targetDriveName,
                            mimeType = "application/pdf",
                            md5 = md5,
                            size = fileSize,
                            tempFile = null,
                            rawUri = uri,
                            isDerivedFromNote = true,
                        )
                    } else {
                        val tmp = File.createTempFile("drive_base_pdf_", ".pdf", context.cacheDir)
                        try {
                            val md5 = FileOutputStream(tmp).use { out ->
                                copyAndHashStream(Channels.newInputStream(FileWindow(ch, 0L, baseEnd)), out, cancelled)
                            }
                            return@locked PreparedUpload(
                                driveName = targetDriveName,
                                mimeType = "application/pdf",
                                md5 = md5,
                                size = tmp.length(),
                                tempFile = tmp,
                                rawUri = null,
                                isDerivedFromNote = true,
                            )
                        } catch (t: Throwable) {
                            runCatching { tmp.delete() }
                            throw t
                        }
                    }
                }

                // Plain PDF
                val md5 = computeStreamMd5(Channels.newInputStream(FileWindow(ch, 0L, fileSize)), cancelled)
                return@locked PreparedUpload(
                    driveName = targetDriveName,
                    mimeType = "application/pdf",
                    md5 = md5,
                    size = fileSize,
                    tempFile = null,
                    rawUri = uri,
                    isDerivedFromNote = false,
                )
            }
        }

        // Fallback if SAF provider does not support FileDescriptor
        val md5 = computeUriMd5(context, uri, cancelled)
        PreparedUpload(
            driveName = targetDriveName,
            mimeType = "application/pdf",
            md5 = md5,
            size = localSize,
            tempFile = null,
            rawUri = uri,
            isDerivedFromNote = false,
        )
    }

    /**
     * Exports a local `.xcanvas` file to a temporary `.pdf` via [CanvasPdfExporter.export], using
     * `doc.background.paperColor ?: Rgba(255, 255, 255, 255)` so dark mode never exports black paper.
     * Stores the MD5 of the `.xcanvas` source file itself in [PreparedUpload.md5] and tags the Drive
     * file with `appProperties = {"allamnotes_origin": "xcanvas"}`.
     */
    @Throws(IOException::class)
    private fun prepareCanvasPdfUpload(
        context: Context,
        uri: Uri,
        targetDriveName: String,
        cancelled: () -> Boolean,
    ): PreparedUpload {
        val localCanvasMd5 = computeUriMd5(context, uri, cancelled)
        val imgDir = File(context.cacheDir, "drive_canvas_img_${System.nanoTime()}").apply { mkdirs() }
        val tmpPdf = File.createTempFile("drive_canvas_pdf_", ".pdf", context.cacheDir)
        var keepTemp = false
        try {
            val measurer = AndroidTextMeasurer()
            val codec = CanvasCodec(AndroidImageCodec(), measurer)
            val doc = context.contentResolver.openInputStream(uri)?.use { input ->
                codec.read(input, imgDir)
            } ?: throw IOException("Cannot read canvas $targetDriveName")
            if (cancelled()) throw GoogleDriveApi.CancelledException()
            val paper = doc.background.paperColor ?: Rgba(255, 255, 255, 255)
            measurer.autoTextColor = { autoTextColorForPaper(paper) }
            reflowTextForPaper(doc.items, paper)
            val safeName = ensurePdfExtension(targetDriveName)
            FileOutputStream(tmpPdf).use { out ->
                CanvasPdfExporter.export(
                    context = context,
                    doc = doc,
                    out = out,
                    paperColor = paper,
                    isCancelled = cancelled,
                    title = DocumentKind.stripSuffix(safeName),
                    allowEmpty = true,
                )
            }
            if (cancelled()) throw GoogleDriveApi.CancelledException()
            if (tmpPdf.length() <= 0L) throw IOException("Exported canvas PDF is empty.")
            keepTemp = true
            return PreparedUpload(
                driveName = safeName,
                mimeType = "application/pdf",
                md5 = localCanvasMd5,
                size = tmpPdf.length(),
                tempFile = tmpPdf,
                rawUri = null,
                isDerivedFromNote = true,
                appProperties = XCANVAS_APP_PROPS,
            )
        } catch (t: Throwable) {
            if (t is GoogleDriveApi.CancelledException) throw t
            if (t is IOException) throw t
            throw IOException("Failed to export canvas $targetDriveName: ${t.message}", t)
        } finally {
            runCatching { imgDir.deleteRecursively() }
            if (!keepTemp) runCatching { tmpPdf.delete() }
        }
    }

    private fun isAnnotatedXnotesPdf(context: Context, uri: Uri): Boolean = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { fis ->
                when (XnotesPdf.inspect(fis.channel)) {
                    is XnotesPdf.Inspection.Ours,
                    is XnotesPdf.Inspection.Appended,
                    is XnotesPdf.Inspection.Torn,
                    -> true
                    else -> false
                }
            }
        } ?: false
    }.getOrDefault(false)

    private fun streamSourcePdfFromZip(
        input: InputStream,
        out: OutputStream?,
        cancelled: () -> Boolean,
    ): String? {
        ZipInputStream(input).use { zis ->
            while (true) {
                if (cancelled()) throw GoogleDriveApi.CancelledException()
                val entry = zis.nextEntry ?: return null
                if (entry.name == SOURCE_PDF_ENTRY) {
                    val md = MessageDigest.getInstance("MD5")
                    val buf = ByteArray(IO_BUF)
                    while (true) {
                        if (cancelled()) throw GoogleDriveApi.CancelledException()
                        val n = zis.read(buf)
                        if (n < 0) break
                        md.update(buf, 0, n)
                        out?.write(buf, 0, n)
                    }
                    out?.flush()
                    return md.digest().joinToString("") { "%02x".format(it) }
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun copyAndHashStream(
        input: InputStream,
        out: OutputStream,
        cancelled: () -> Boolean,
    ): String {
        val md = MessageDigest.getInstance("MD5")
        val buf = ByteArray(IO_BUF)
        while (true) {
            if (cancelled()) throw GoogleDriveApi.CancelledException()
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
            out.write(buf, 0, n)
        }
        out.flush()
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Throws(IOException::class)
    private fun ensureAppRootFolder(context: Context, getToken: (Boolean) -> String): String {
        val creds = DriveAuthManager.load(context)
        if (creds.rootDriveFolderId.isNotBlank()) {
            val existing = withDriveToken(getToken) { tok ->
                GoogleDriveApi.getFile(tok, creds.rootDriveFolderId)
            }
            if (existing != null && !existing.trashed && existing.isFolder) {
                return existing.id
            }
        }
        val found = withDriveToken(getToken) { tok ->
            GoogleDriveApi.findFolder(tok, creds.rootFolderName, parentId = null)
        }
        val folder = found ?: withDriveToken(getToken) { tok ->
            GoogleDriveApi.createFolder(tok, creds.rootFolderName, parentId = null)
        }
        DriveAuthManager.save(context, creds.copy(rootDriveFolderId = folder.id))
        return folder.id
    }

    // --- SAF Scanning & File Operations ---

    private data class RawLocalDir(
        val localId: String,
        val parentLocalId: String,
        val name: String,
        val modified: Long,
        val depth: Int,
    )

    private data class RawLocalFile(
        val localId: String,
        val docUri: Uri,
        val parentLocalId: String,
        val name: String,
        val size: Long,
        val modified: Long,
        val isCanvas: Boolean,
        val isMarkdown: Boolean,
    )

    private data class ScannedDirResult(
        val dirs: List<LocalEntry>,
        val files: List<LocalEntry>,
        val ignoredCount: Int,
    )

    private data class LocalEntry(
        val docId: String,
        val docUri: Uri,
        val name: String,
        val size: Long,
        val modified: Long,
        val isCanvas: Boolean = false,
        val isMarkdown: Boolean = false,
    )

    /** `.pdf`, Markdown, and `.xcanvas` are syncable; `.xnote`, `.docx`, and other files remain local-only. */
    internal fun isLocalFileSyncable(name: String): Boolean {
        val kind = DocumentKind.ofName(name)
        return kind == DocumentKind.PDF || kind == DocumentKind.MARKDOWN || kind == DocumentKind.CANVAS
    }

    private fun scanLocalDirectory(context: Context, tree: Uri, parentDocId: String): ScannedDirResult {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
        val dirs = ArrayList<LocalEntry>()
        val files = ArrayList<LocalEntry>()
        var ignoredCount = 0

        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            ),
            null,
            null,
            null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2).orEmpty()
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val size = if (!c.isNull(3)) c.getLong(3) else 0L
                val modified = if (!c.isNull(4)) c.getLong(4) else 0L
                if (isDir) {
                    if (name.startsWith(".")) continue
                    dirs.add(LocalEntry(id, DocumentsContract.buildDocumentUriUsingTree(tree, id), name, size, modified))
                } else {
                    val kind = DocumentKind.ofName(name)
                    when {
                        kind == DocumentKind.PDF ->
                            files.add(LocalEntry(id, DocumentsContract.buildDocumentUriUsingTree(tree, id), name, size, modified, isCanvas = false))
                        kind == DocumentKind.MARKDOWN ->
                            files.add(LocalEntry(id, DocumentsContract.buildDocumentUriUsingTree(tree, id), name, size, modified, isMarkdown = true))
                        kind == DocumentKind.CANVAS ->
                            files.add(LocalEntry(id, DocumentsContract.buildDocumentUriUsingTree(tree, id), name, size, modified, isCanvas = true))
                        !name.startsWith(".") ->
                            // .xnote, .docx, or other user files remain local-only.
                            ignoredCount++
                    }
                }
            }
        }
        return ScannedDirResult(dirs, files, ignoredCount)
    }

    /** True if ANY non-hidden file or folder still exists inside [parentDocId] on disk. */
    private fun hasAnyRawLocalChildren(context: Context, tree: Uri, parentDocId: String): Boolean {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
        return runCatching {
            context.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0).orEmpty()
                    if (name.isNotBlank() && !name.startsWith(".")) return@use true
                }
                false
            } ?: true
        }.getOrDefault(true)
    }

    private fun listLocalDisplayNamesLower(context: Context, tree: Uri, parentDocId: String): MutableSet<String> {
        val out = HashSet<String>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
        runCatching {
            context.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    c.getString(0)?.let { out.add(it.lowercase()) }
                }
            }
        }
        return out
    }

    /**
     * Moves a local SAF document (file or folder) into [targetParentDocId], avoiding name collisions
     * and falling back cleanly to stream-copy + delete if the SAF provider rejects `moveDocument` on files.
     */
    private fun moveLocalDocumentSafely(
        context: Context,
        tree: Uri,
        docUri: Uri,
        sourceParentDocId: String,
        targetParentDocId: String,
        desiredName: String,
        isFolder: Boolean,
        cancelled: () -> Boolean,
    ): RenamedLocal? {
        val resolver = context.contentResolver
        val sourceParentUri = DocumentsContract.buildDocumentUriUsingTree(tree, sourceParentDocId)
        val targetParentUri = DocumentsContract.buildDocumentUriUsingTree(tree, targetParentDocId)
        val takenTarget = listLocalDisplayNamesLower(context, tree, targetParentDocId)
        val currentName = queryDisplayName(context, docUri) ?: desiredName

        var workingUri = docUri
        if (currentName.lowercase() in takenTarget) {
            val takenBoth = HashSet(takenTarget).apply {
                addAll(listLocalDisplayNamesLower(context, tree, sourceParentDocId))
            }
            val free = uniqueSafeName(currentName, takenBoth, isFolder = isFolder)
            val preRenamed = runCatching { DocumentsContract.renameDocument(resolver, workingUri, free) }.getOrNull()
            if (preRenamed != null) workingUri = preRenamed
        }

        // Primary path: native SAF moveDocument (instant, preserves handwriting & folder subtrees).
        val movedUri = runCatching {
            DocumentsContract.moveDocument(resolver, workingUri, sourceParentUri, targetParentUri)
        }.getOrNull()
        if (movedUri != null) {
            val newDocId = runCatching { DocumentsContract.getDocumentId(movedUri) }.getOrNull() ?: return null
            val actualName = queryDisplayName(context, movedUri) ?: desiredName
            return RenamedLocal(movedUri, newDocId, actualName)
        }

        // Safe fallback for files on SAF providers that do not support moveDocument: copy bytes then delete source.
        if (!isFolder) {
            val safeName = uniqueSafeName(currentName, takenTarget, isFolder = false)
            val destUri = createLocalFile(context, tree, targetParentDocId, safeName) ?: return null
            val copied = runCatching {
                resolver.openInputStream(workingUri)?.use { input ->
                    resolver.openOutputStream(destUri, "wt")?.use { output ->
                        val buf = ByteArray(IO_BUF)
                        while (true) {
                            if (cancelled()) throw GoogleDriveApi.CancelledException()
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                        }
                        output.flush()
                    } ?: return@runCatching false
                } ?: return@runCatching false
                true
            }.getOrDefault(false)
            if (!copied) {
                runCatching { DocumentsContract.deleteDocument(resolver, destUri) }
                return null
            }
            runCatching { DocumentsContract.deleteDocument(resolver, workingUri) }
            val newDocId = runCatching { DocumentsContract.getDocumentId(destUri) }.getOrNull() ?: return null
            val actualName = queryDisplayName(context, destUri) ?: safeName
            return RenamedLocal(destUri, newDocId, actualName)
        }

        return null
    }

    private fun renameLocalWithCollisionFallback(
        context: Context,
        docUri: Uri,
        desiredName: String,
        takenLower: MutableSet<String>,
        isFolder: Boolean,
    ): RenamedLocal? {
        val resolver = context.contentResolver
        var candidate = desiredName
        for (attempt in 0..10) {
            val renamedUri = runCatching {
                DocumentsContract.renameDocument(resolver, docUri, candidate)
            }.getOrNull()
            if (renamedUri != null) {
                val newDocId = runCatching { DocumentsContract.getDocumentId(renamedUri) }.getOrNull() ?: return null
                val actualName = queryDisplayName(context, renamedUri) ?: candidate
                takenLower.add(actualName.lowercase())
                return RenamedLocal(renamedUri, newDocId, actualName)
            }
            takenLower.add(candidate.lowercase())
            candidate = uniqueSafeName(desiredName, takenLower, isFolder = isFolder)
        }
        return null
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    private fun createLocalFolder(context: Context, tree: Uri, parentDocId: String, name: String): String? = runCatching {
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, parentDocId)
        val created = DocumentsContract.createDocument(
            context.contentResolver,
            parentUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            name,
        ) ?: return@runCatching null
        DocumentsContract.getDocumentId(created)
    }.getOrNull()

    private fun createLocalFile(
        context: Context,
        tree: Uri,
        parentDocId: String,
        name: String,
        mimeType: String = "application/pdf",
    ): Uri? = runCatching {
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, parentDocId)
        DocumentsContract.createDocument(
            context.contentResolver,
            parentUri,
            mimeType,
            name,
        )
    }.getOrNull()

    /**
     * Atomically downloads a Drive file into [targetUri]:
     * 1. Streams from Drive into a temp file in `context.cacheDir` (with 401 refresh retry).
     * 2. Verifies download completion & no cancellation BEFORE opening `targetUri` with `"wt"`.
     * 3. Copies completed temp file into `targetUri` under [PdfExports.locked] while computing MD5.
     * 4. Always deletes the temp file in `finally`.
     */
    @Throws(IOException::class)
    private fun downloadIntoExistingUri(
        context: Context,
        getToken: (Boolean) -> String,
        driveFileId: String,
        targetUri: Uri,
        expectedRemoteSize: Long,
        cancelled: () -> Boolean,
    ): String {
        val tmp = File.createTempFile("drive_dl_", ".pdf", context.cacheDir)
        try {
            withDriveToken(getToken) { tok ->
                FileOutputStream(tmp).use { stream ->
                    GoogleDriveApi.downloadFile(tok, driveFileId, stream, cancelled)
                }
            }
            if (cancelled()) throw GoogleDriveApi.CancelledException()
            if (expectedRemoteSize > 0L && tmp.length() == 0L) {
                throw IOException("Downloaded file was empty.")
            }
            return PdfExports.locked(targetUri.toString()) {
                PdfExports.gone(targetUri.toString())
                val out = context.contentResolver.openOutputStream(targetUri, "wt")
                    ?: throw IOException("Cannot open local file for writing.")
                FileInputStream(tmp).use { input ->
                    out.use { stream ->
                        copyAndHashStream(input, stream, cancelled = { false })
                    }
                }
            }
        } finally {
            runCatching { tmp.delete() }
        }
    }

    @Throws(IOException::class)
    private fun computeUriMd5(context: Context, uri: Uri, cancelled: () -> Boolean): String {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Cannot open local file for hashing.")
        return input.use { computeStreamMd5(it, cancelled) }
    }

    @Throws(IOException::class)
    private fun computeStreamMd5(stream: InputStream, cancelled: () -> Boolean): String {
        val md = MessageDigest.getInstance("MD5")
        val buf = ByteArray(IO_BUF)
        while (true) {
            if (cancelled()) throw GoogleDriveApi.CancelledException()
            val n = stream.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun querySingleMeta(context: Context, uri: Uri): Pair<Long, Long>? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_SIZE,
            ),
            null,
            null,
            null,
        )?.use { c ->
            if (!c.moveToFirst()) return@use null
            val m = if (!c.isNull(0)) c.getLong(0) else 0L
            val s = if (!c.isNull(1)) c.getLong(1) else 0L
            m to s
        }
    }.getOrNull()
}
