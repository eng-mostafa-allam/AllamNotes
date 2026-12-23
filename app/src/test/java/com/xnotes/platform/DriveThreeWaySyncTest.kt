package com.xnotes.platform

import com.xnotes.format.MiniPdf
import com.xnotes.format.XnotesPdf
import com.xnotes.platform.DriveFolderSyncEngine.BaseFile
import com.xnotes.platform.DriveFolderSyncEngine.BaseFolder
import com.xnotes.platform.DriveFolderSyncEngine.LocalFileNode
import com.xnotes.platform.DriveFolderSyncEngine.LocalFolderNode
import com.xnotes.platform.DriveFolderSyncEngine.RemoteFileNode
import com.xnotes.platform.DriveFolderSyncEngine.RemoteFolderNode
import com.xnotes.platform.DriveFolderSyncEngine.SyncOp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile

class DriveThreeWaySyncTest {

    private fun plan(
        isInitialSync: Boolean = false,
        baseFolders: List<BaseFolder> = emptyList(),
        baseFiles: List<BaseFile> = emptyList(),
        localFolders: List<LocalFolderNode> = emptyList(),
        localFiles: List<LocalFileNode> = emptyList(),
        remoteFolders: List<RemoteFolderNode> = emptyList(),
        remoteFiles: List<RemoteFileNode> = emptyList(),
    ) = DriveFolderSyncEngine.buildSyncPlan(
        scopeKey = "user@test|driveRoot|tree://root",
        treeUri = "tree://root",
        rootLocalId = "root",
        rootLocalName = "Notes",
        rootDriveId = "driveRoot",
        isInitialSync = isInitialSync,
        baseFolders = baseFolders,
        baseFiles = baseFiles,
        localFolders = localFolders,
        localFiles = localFiles,
        remoteFolders = remoteFolders,
        remoteFiles = remoteFiles,
    )

    @Test
    fun initialSyncMergesWithoutDeletingAnythingAndLinksIdenticalFiles() {
        val p = plan(
            isInitialSync = true,
            localFolders = listOf(LocalFolderNode("root/Math", "root", "Math", 100L, 1)),
            remoteFolders = listOf(RemoteFolderNode("dMath", "driveRoot", "Math", 100L, 1)),
            localFiles = listOf(
                LocalFileNode("root/Math/Same.pdf", "root/Math", "Same.pdf", 10, 100, "md5_same"),
                LocalFileNode("root/Math/OnlyLocal.pdf", "root/Math", "OnlyLocal.pdf", 10, 100, "md5_loc"),
            ),
            remoteFiles = listOf(
                RemoteFileNode("dSame", "dMath", "Same.pdf", "md5_same", 10, 100),
                RemoteFileNode("dOnlyRem", "dMath", "OnlyRemote.pdf", "md5_rem", 10, 100),
            ),
        )
        assertEquals(0, p.deleteLocalCount)
        assertEquals(0, p.deleteRemoteCount)
        assertEquals(1, p.ops.filterIsInstance<SyncOp.LinkFolderSilent>().size)
        assertEquals(1, p.ops.filterIsInstance<SyncOp.LinkFileSilent>().size)
        assertEquals(1, p.ops.filterIsInstance<SyncOp.UploadNewFile>().size)
        assertEquals(1, p.ops.filterIsInstance<SyncOp.DownloadNewFile>().size)
    }

    @Test
    fun initialSyncUploadsAndDownloadsMarkdownWithoutChangingItsExtension() {
        val p = plan(
            isInitialSync = true,
            localFiles = listOf(
                LocalFileNode("root/Local.md", "root", "Local.md", 20, 100, "local_md5"),
            ),
            remoteFiles = listOf(
                RemoteFileNode(
                    "dRemote",
                    "driveRoot",
                    "Remote.markdown",
                    "remote_md5",
                    30,
                    100,
                    mimeType = "text/markdown",
                ),
            ),
        )

        assertEquals("Local.md", p.ops.filterIsInstance<SyncOp.UploadNewFile>().single().targetDriveName)
        assertEquals("Remote.markdown", p.ops.filterIsInstance<SyncOp.DownloadNewFile>().single().remoteFile.name)
        assertTrue(p.previewItems.any { it.title == "Local.md" && it.detail == "Upload Markdown to Drive" })
        assertTrue(p.previewItems.any { it.title == "Remote.markdown" })
    }

    @Test
    fun localDeleteTrashesRemoteAndRemoteDeleteTrashesLocal() {
        val baseFiles = listOf(
            BaseFile("root/A.pdf", "root", "dA", "driveRoot", "A.pdf", "A.pdf", "m1", "m1", 100, 100, 10, 100),
            BaseFile("root/B.pdf", "root", "dB", "driveRoot", "B.pdf", "B.pdf", "m2", "m2", 100, 100, 10, 100),
        )
        val p = plan(
            baseFiles = baseFiles,
            localFiles = listOf(LocalFileNode("root/B.pdf", "root", "B.pdf", 10, 100, "m2", isAnnotatedPdf = true)),
            remoteFiles = listOf(RemoteFileNode("dA", "driveRoot", "A.pdf", "m1", 10, 100)),
        )
        assertEquals(1, p.ops.filterIsInstance<SyncOp.TrashRemoteFile>().size)
        assertEquals("dA", p.ops.filterIsInstance<SyncOp.TrashRemoteFile>().first().remoteFile.driveId)
        assertEquals(1, p.ops.filterIsInstance<SyncOp.TrashLocalFile>().size)
        assertEquals("root/B.pdf", p.ops.filterIsInstance<SyncOp.TrashLocalFile>().first().localFile.localId)
        assertEquals(1, p.annotatedLocalDeleteCount)
    }

    @Test
    fun annotatedPdfWithUnchangedCleanSourceMd5NeverReuploads() {
        val baseFiles = listOf(
            BaseFile("root/Lec1.pdf", "root", "d1", "driveRoot", "Lec1.pdf", "Lec1.pdf", "clean_md5", "clean_md5", 100, 100, 1000, 100),
        )
        val p = plan(
            baseFiles = baseFiles,
            // Size & modified grew because user drew ink, but cleanMd5 is still "clean_md5"
            localFiles = listOf(LocalFileNode("root/Lec1.pdf", "root", "Lec1.pdf", 2500, 999, "clean_md5", isAnnotatedPdf = true)),
            remoteFiles = listOf(RemoteFileNode("d1", "driveRoot", "Lec1.pdf", "clean_md5", 1000, 100)),
        )
        assertFalse(p.hasVisibleChanges)
        assertTrue(p.ops.filterIsInstance<SyncOp.UploadUpdateFile>().isEmpty())
        assertEquals(1, p.ops.filterIsInstance<SyncOp.LinkFileSilent>().size)
    }

    @Test
    fun remoteReplacementNeverOverwritesLocalAnnotatedPdf() {
        val baseFiles = listOf(
            BaseFile("root/Lec1.pdf", "root", "d1", "driveRoot", "Lec1.pdf", "Lec1.pdf", "old_md5", "old_md5", 100, 100, 1000, 100),
        )
        val p = plan(
            baseFiles = baseFiles,
            localFiles = listOf(LocalFileNode("root/Lec1.pdf", "root", "Lec1.pdf", 2500, 200, "old_md5", isAnnotatedPdf = true)),
            remoteFiles = listOf(RemoteFileNode("d1", "driveRoot", "Lec1.pdf", "new_remote_md5", 1200, 500)),
        )
        assertEquals(0, p.ops.filterIsInstance<SyncOp.DownloadUpdateFile>().size)
        val conflicts = p.ops.filterIsInstance<SyncOp.ConflictCopyRemote>()
        assertEquals(1, conflicts.size)
        assertFalse(conflicts.first().uploadLocalCleanAfter)
    }

    @Test
    fun localOnlyGhostFolderIsNotCreatedOnDrive() {
        val p = plan(
            localFolders = listOf(
                LocalFolderNode("root/OnlyXnote", "root", "OnlyXnote", 100, 1, isLocalOnlyGhost = true),
                LocalFolderNode("root/EmptyNew", "root", "EmptyNew", 100, 1, isLocalOnlyGhost = false),
            ),
        )
        val created = p.ops.filterIsInstance<SyncOp.CreateFolderRemote>()
        assertEquals(1, created.size)
        assertEquals("EmptyNew", created.first().localFolder.name)
    }

    @Test
    fun moveFileOutOfFolderAndDeleteOldFolderOnDrivePreservesFile() {
        val baseFolders = listOf(
            BaseFolder("root/OldDir", "root", "dOld", "driveRoot", "OldDir", "OldDir", 100),
        )
        val baseFiles = listOf(
            BaseFile("root/OldDir/Lec1.pdf", "root/OldDir", "dLec1", "dOld", "Lec1.pdf", "Lec1.pdf", "m1", "m1", 100, 100, 50, 100),
        )
        // On Drive: OldDir was deleted, and dLec1 was moved out of OldDir into driveRoot.
        val p = plan(
            baseFolders = baseFolders,
            baseFiles = baseFiles,
            localFolders = listOf(LocalFolderNode("root/OldDir", "root", "OldDir", 100, 1)),
            localFiles = listOf(LocalFileNode("root/OldDir/Lec1.pdf", "root/OldDir", "Lec1.pdf", 50, 100, "m1")),
            remoteFolders = emptyList(),
            remoteFiles = listOf(RemoteFileNode("dLec1", "driveRoot", "Lec1.pdf", "m1", 50, 200)),
        )
        // OldDir must NOT be recreated on Drive! File moves to root, then OldDir trashed locally.
        assertEquals(0, p.ops.filterIsInstance<SyncOp.CreateFolderRemote>().size)
        val moves = p.ops.filterIsInstance<SyncOp.MoveOrRenameFileLocal>()
        assertEquals(1, moves.size)
        assertEquals("root", moves.first().newLocalParentId)
        val trashDirs = p.ops.filterIsInstance<SyncOp.TrashLocalFolder>()
        assertEquals(1, trashDirs.size)
        assertEquals("root/OldDir", trashDirs.first().localFolder.localId)
        // Topological ordering: MoveOrRenameFileLocal must run BEFORE TrashLocalFolder!
        val moveIdx = p.ops.indexOfFirst { it is SyncOp.MoveOrRenameFileLocal }
        val trashIdx = p.ops.indexOfFirst { it is SyncOp.TrashLocalFolder }
        assertTrue(moveIdx in 0 until trashIdx)
    }

    @Test
    fun localMoveIntoNewSubfolderMovesOnDriveWithoutReuploading() {
        val baseFiles = listOf(
            BaseFile("root/Sub/Lec1.pdf", "root/Sub", "dLec1", "driveRoot", "Lec1.pdf", "Lec1.pdf", "m1", "m1", 200, 100, 50, 100, pendingRemoteRename = true, localRenamedAt = 200),
        )
        val p = plan(
            baseFiles = baseFiles,
            localFolders = listOf(LocalFolderNode("root/Sub", "root", "Sub", 200, 1)),
            localFiles = listOf(LocalFileNode("root/Sub/Lec1.pdf", "root/Sub", "Lec1.pdf", 50, 200, "m1")),
            remoteFiles = listOf(RemoteFileNode("dLec1", "driveRoot", "Lec1.pdf", "m1", 50, 100)),
        )
        assertEquals(1, p.ops.filterIsInstance<SyncOp.CreateFolderRemote>().size)
        assertEquals(0, p.ops.filterIsInstance<SyncOp.UploadNewFile>().size)
        val moves = p.ops.filterIsInstance<SyncOp.MoveOrRenameFileRemote>()
        assertEquals(1, moves.size)
        assertEquals("${DriveFolderSyncEngine.NEW_DRIVE_PREFIX}root/Sub", moves.first().newDriveParentId)
    }

    @Test
    fun deletedFolderOnDriveIsRescuedWhenNewLocalPdfWasAddedInside() {
        val baseFolders = listOf(
            BaseFolder("root/Course", "root", "dCourse", "driveRoot", "Course", "Course", 100),
        )
        val p = plan(
            baseFolders = baseFolders,
            localFolders = listOf(LocalFolderNode("root/Course", "root", "Course", 200, 1)),
            localFiles = listOf(LocalFileNode("root/Course/BrandNew.pdf", "root/Course", "BrandNew.pdf", 50, 200, "m_new")),
            remoteFolders = emptyList(),
            remoteFiles = emptyList(),
        )
        assertEquals(0, p.ops.filterIsInstance<SyncOp.TrashLocalFolder>().size)
        assertEquals(1, p.ops.filterIsInstance<SyncOp.CreateFolderRemote>().size)
        assertEquals(1, p.ops.filterIsInstance<SyncOp.UploadNewFile>().size)
    }

    // --- Stage 1 Fixes: Pending Remote Move, Failed Local Move, Conflict Non-Loop ---

    @Test
    fun localMoveIntoRemotelyDeletedFolderRescuesFolderViaPendingRemoteMove() {
        val baseFolders = listOf(
            BaseFolder("root/Course", "root", "dCourse", "driveRoot", "Course", "Course", 100),
        )
        // moveFileLink updated localParentId to "root/Course" and set pendingRemoteMove = true while dCourse was deleted on Drive.
        val baseFiles = listOf(
            BaseFile(
                localId = "root/Course/Lec1.pdf",
                localParentId = "root/Course",
                driveId = "dLec1",
                driveParentId = "driveRoot",
                localName = "Lec1.pdf",
                driveName = "Lec1.pdf",
                localMd5 = "m1",
                driveMd5 = "m1",
                localModified = 200,
                driveModified = 100,
                localSize = 50,
                lastSyncedAt = 100,
                localRenamedAt = 200,
                pendingRemoteMove = true,
            ),
        )
        val p = plan(
            baseFolders = baseFolders,
            baseFiles = baseFiles,
            localFolders = listOf(LocalFolderNode("root/Course", "root", "Course", 200, 1)),
            localFiles = listOf(LocalFileNode("root/Course/Lec1.pdf", "root/Course", "Lec1.pdf", 50, 200, "m1")),
            remoteFolders = emptyList(),
            remoteFiles = listOf(RemoteFileNode("dLec1", "driveRoot", "Lec1.pdf", "m1", 50, 100)),
        )
        assertEquals(0, p.ops.filterIsInstance<SyncOp.TrashLocalFolder>().size)
        assertEquals(1, p.ops.filterIsInstance<SyncOp.CreateFolderRemote>().size)
        val moves = p.ops.filterIsInstance<SyncOp.MoveOrRenameFileRemote>()
        assertEquals(1, moves.size)
        assertEquals("${DriveFolderSyncEngine.NEW_DRIVE_PREFIX}root/Course", moves.first().newDriveParentId)
    }

    @Test
    fun failedLocalMovePreservesBaseDriveParentAndName() {
        val failedBoth = DriveFolderSyncEngine.resolvePostLocalMoveBase(
            baseDriveParentId = "dOldParent",
            baseDriveName = "OldName.pdf",
            basePendingRemoteMove = true,
            basePendingRemoteRename = true,
            remoteParentDriveId = "dNewParent",
            remoteName = "NewName.pdf",
            moveSucceeded = false,
            renameSucceeded = false,
        )
        assertEquals("dOldParent", failedBoth.driveParentId)
        assertEquals("OldName.pdf", failedBoth.driveName)
        assertTrue(failedBoth.pendingRemoteMove)
        assertTrue(failedBoth.pendingRemoteRename)

        val moveFailedRenameOk = DriveFolderSyncEngine.resolvePostLocalMoveBase(
            baseDriveParentId = "dOldParent",
            baseDriveName = "OldName.pdf",
            basePendingRemoteMove = false,
            basePendingRemoteRename = true,
            remoteParentDriveId = "dNewParent",
            remoteName = "NewName.pdf",
            moveSucceeded = false,
            renameSucceeded = true,
        )
        assertEquals("dOldParent", moveFailedRenameOk.driveParentId)
        assertEquals("NewName.pdf", moveFailedRenameOk.driveName)
        assertFalse(moveFailedRenameOk.pendingRemoteRename)

        val succeededBoth = DriveFolderSyncEngine.resolvePostLocalMoveBase(
            baseDriveParentId = "dOldParent",
            baseDriveName = "OldName.pdf",
            basePendingRemoteMove = true,
            basePendingRemoteRename = true,
            remoteParentDriveId = "dNewParent",
            remoteName = "NewName.pdf",
            moveSucceeded = true,
            renameSucceeded = true,
        )
        assertEquals("dNewParent", succeededBoth.driveParentId)
        assertEquals("NewName.pdf", succeededBoth.driveName)
        assertFalse(succeededBoth.pendingRemoteMove)
        assertFalse(succeededBoth.pendingRemoteRename)
    }

    @Test
    fun conflictResolutionDoesNotCauseRepeatedConflictLoopOnNextSync() {
        // After ConflictCopyRemote(uploadLocalCleanAfter = false), Base records localMd5 = "old_md5" and driveMd5 = "new_remote_md5".
        val baseFiles = listOf(
            BaseFile("root/Lec1.pdf", "root", "d1", "driveRoot", "Lec1.pdf", "Lec1.pdf", "old_md5", "new_remote_md5", 200, 500, 2500, 600),
        )
        val p = plan(
            baseFiles = baseFiles,
            localFiles = listOf(LocalFileNode("root/Lec1.pdf", "root", "Lec1.pdf", 2500, 200, "old_md5", isAnnotatedPdf = true)),
            remoteFiles = listOf(RemoteFileNode("d1", "driveRoot", "Lec1.pdf", "new_remote_md5", 1200, 500)),
        )
        assertFalse(p.hasVisibleChanges)
        assertEquals(0, p.conflictCount)
        assertEquals(0, p.ops.filterIsInstance<SyncOp.UploadUpdateFile>().size)
        assertEquals(0, p.ops.filterIsInstance<SyncOp.DownloadUpdateFile>().size)
    }

    // --- Gate 0 Rule 2-b: XnotesPdf without assets/source.pdf baseEnd calculation ---

    @Test
    fun xnotesPdfBaseEndMatchesExactRulesForOursTailTornAndAppended() {
        val note1 = "PK-fake-note-v1".repeat(30).toByteArray(Charsets.ISO_8859_1)
        val note2 = "PK-fake-note-v2-longer".repeat(40).toByteArray(Charsets.ISO_8859_1)

        // 1. Freshly exported XnotesPdf (Inspection.Ours, tailStart == null) -> baseEnd == fileSize
        val pdfFile = File.createTempFile("xnotes_base_test_", ".pdf").apply { deleteOnExit() }
        pdfFile.writeBytes(MiniPdf.exported(note1))
        val exportSize = pdfFile.length()
        RandomAccessFile(pdfFile, "rw").use { raf ->
            assertTrue(XnotesPdf.stamp(raf.channel))
            val insp = XnotesPdf.inspect(raf.channel)
            assertTrue(insp is XnotesPdf.Inspection.Ours)
            assertEquals(null, (insp as XnotesPdf.Inspection.Ours).tailStart)
            assertEquals(exportSize, DriveFolderSyncEngine.inspectXnotesPdfBaseEnd(raf.channel))
        }

        // 2. After appending an edit tail (Inspection.Ours, tailStart == exportSize) -> baseEnd == exportSize (< fileSize)
        val zipTmp = File.createTempFile("xnotes_tail_", ".xnote").apply {
            writeBytes(note2)
            deleteOnExit()
        }
        val sizeWithTail = RandomAccessFile(pdfFile, "rw").use { raf ->
            FileInputStream(zipTmp).use { zis ->
                val tail = XnotesPdf.appendTail(raf.channel, zis.channel)
                assertTrue(tail != null)
                assertEquals(exportSize, tail!!.start)
            }
            val insp = XnotesPdf.inspect(raf.channel)
            assertTrue(insp is XnotesPdf.Inspection.Ours)
            assertEquals(exportSize, (insp as XnotesPdf.Inspection.Ours).tailStart)
            assertEquals(exportSize, DriveFolderSyncEngine.inspectXnotesPdfBaseEnd(raf.channel))
            raf.channel.size()
        }
        assertTrue(sizeWithTail > exportSize)

        // 3. Torn unfinished tail (Inspection.Torn over freshly exported base) -> baseEnd == ownLength == exportSize
        val tornFile = File.createTempFile("xnotes_torn_test_", ".pdf").apply { deleteOnExit() }
        tornFile.writeBytes(pdfFile.readBytes().copyOf(exportSize.toInt()) + "\n%xnotes-tail\npartial".toByteArray(Charsets.ISO_8859_1))
        RandomAccessFile(tornFile, "r").use { raf ->
            val insp = XnotesPdf.inspect(raf.channel)
            assertTrue(insp is XnotesPdf.Inspection.Torn)
            assertEquals(exportSize, DriveFolderSyncEngine.inspectXnotesPdfBaseEnd(raf.channel))
        }

        // 4. Torn unfinished tail stacked after an existing completed tail -> baseEnd == own.tailStart == exportSize
        val tornAfterTailFile = File.createTempFile("xnotes_torn2_test_", ".pdf").apply { deleteOnExit() }
        tornAfterTailFile.writeBytes(pdfFile.readBytes() + "\n%xnotes-tail\npartial".toByteArray(Charsets.ISO_8859_1))
        RandomAccessFile(tornAfterTailFile, "r").use { raf ->
            val insp = XnotesPdf.inspect(raf.channel)
            assertTrue(insp is XnotesPdf.Inspection.Torn)
            assertEquals(sizeWithTail, (insp as XnotesPdf.Inspection.Torn).ownLength)
            assertEquals(exportSize, DriveFolderSyncEngine.inspectXnotesPdfBaseEnd(raf.channel))
        }

        // 5. External app appended non-tail incremental PDF update (Inspection.Appended) -> baseEnd == ch.size()
        val appendedFile = File.createTempFile("xnotes_appended_test_", ".pdf").apply { deleteOnExit() }
        val baseBytes = pdfFile.readBytes().copyOf(exportSize.toInt())
        val baseText = String(baseBytes, Charsets.ISO_8859_1)
        val prevXref = Regex("startxref\\s+(\\d+)").find(baseText)!!.groupValues[1].toLong()
        val extraStart = baseBytes.size
        val extraObj = "9 0 obj\n<< /External true >>\nendobj\n"
        val xrefPos = extraStart + extraObj.length
        val externalAppend = extraObj +
            "xref\n9 1\n" +
            "%010d 00000 n \n".format(java.util.Locale.ROOT, extraStart) +
            "trailer\n<< /Size 10 /Root 1 0 R /Prev $prevXref >>\nstartxref\n$xrefPos\n%%EOF\n"
        appendedFile.writeBytes(baseBytes + externalAppend.toByteArray(Charsets.ISO_8859_1))
        RandomAccessFile(appendedFile, "r").use { raf ->
            val insp = XnotesPdf.inspect(raf.channel)
            assertTrue(insp is XnotesPdf.Inspection.Appended)
            assertEquals(raf.channel.size(), DriveFolderSyncEngine.inspectXnotesPdfBaseEnd(raf.channel))
        }
    }

    // --- Gate 0 Rule 3: .xcanvas One-Way Export Sync (Tablet -> Drive as .pdf) ---

    @Test
    fun xcanvasWithUnchangedLocalMd5DoesNotReuploadDespiteDifferentDrivePdfMd5() {
        val baseFiles = listOf(
            BaseFile(
                localId = "root/Board.xcanvas",
                localParentId = "root",
                driveId = "dBoard",
                driveParentId = "driveRoot",
                localName = "Board.xcanvas",
                driveName = "Board.pdf",
                localMd5 = "canvas_md5_v1",
                driveMd5 = "pdfbox_md5_v1",
                localModified = 100,
                driveModified = 100,
                localSize = 500,
                lastSyncedAt = 100,
                isCanvas = true,
            ),
        )
        val p = plan(
            baseFiles = baseFiles,
            localFiles = listOf(LocalFileNode("root/Board.xcanvas", "root", "Board.xcanvas", 500, 100, "canvas_md5_v1", isCanvas = true)),
            remoteFiles = listOf(RemoteFileNode("dBoard", "driveRoot", "Board.pdf", "pdfbox_md5_v1", 9000, 100, isCanvasExport = true)),
        )
        assertFalse(p.hasVisibleChanges)
        assertEquals(0, p.ops.filterIsInstance<SyncOp.UploadUpdateFile>().size)
        assertEquals(0, p.ops.filterIsInstance<SyncOp.DownloadUpdateFile>().size)
        assertEquals(0, p.conflictCount)
    }

    @Test
    fun xcanvasLocalEditRenameMoveAndDeletePushOneWayToDrive() {
        val baseFolders = listOf(
            BaseFolder("root/Sub", "root", "dSub", "driveRoot", "Sub", "Sub", 100),
        )
        val baseFiles = listOf(
            // Edited + moved + renamed locally
            BaseFile(
                localId = "root/Sub/MindMap.xcanvas",
                localParentId = "root/Sub",
                driveId = "d1",
                driveParentId = "driveRoot",
                localName = "OldBoard.xcanvas",
                driveName = "OldBoard.pdf",
                localMd5 = "canvas_v1",
                driveMd5 = "pdf_v1",
                localModified = 200,
                driveModified = 100,
                localSize = 600,
                lastSyncedAt = 100,
                pendingRemoteRename = true,
                localRenamedAt = 200,
                pendingRemoteMove = true,
                isCanvas = true,
            ),
            // Deleted locally
            BaseFile(
                localId = "root/Gone.xcanvas",
                localParentId = "root",
                driveId = "dGone",
                driveParentId = "driveRoot",
                localName = "Gone.xcanvas",
                driveName = "Gone.pdf",
                localMd5 = "c_gone",
                driveMd5 = "p_gone",
                localModified = 100,
                driveModified = 100,
                localSize = 400,
                lastSyncedAt = 100,
                isCanvas = true,
            ),
        )
        val p = plan(
            baseFolders = baseFolders,
            baseFiles = baseFiles,
            localFolders = listOf(LocalFolderNode("root/Sub", "root", "Sub", 100, 1)),
            localFiles = listOf(LocalFileNode("root/Sub/MindMap.xcanvas", "root/Sub", "MindMap.xcanvas", 700, 300, "canvas_v2", isCanvas = true)),
            remoteFolders = listOf(RemoteFolderNode("dSub", "driveRoot", "Sub", 100, 1)),
            remoteFiles = listOf(
                RemoteFileNode("d1", "driveRoot", "OldBoard.pdf", "pdf_v1", 8000, 100, isCanvasExport = true),
                RemoteFileNode("dGone", "driveRoot", "Gone.pdf", "p_gone", 4000, 100, isCanvasExport = true),
            ),
        )
        val moves = p.ops.filterIsInstance<SyncOp.MoveOrRenameFileRemote>()
        assertEquals(1, moves.size)
        assertEquals("dSub", moves.first().newDriveParentId)
        assertEquals("MindMap.pdf", moves.first().newDriveName)

        val updates = p.ops.filterIsInstance<SyncOp.UploadUpdateFile>()
        assertEquals(1, updates.size)
        assertEquals("d1", updates.first().remoteFile.driveId)
        assertEquals("MindMap.pdf", updates.first().targetDriveName)

        val trashed = p.ops.filterIsInstance<SyncOp.TrashRemoteFile>()
        assertEquals(1, trashed.size)
        assertEquals("dGone", trashed.first().remoteFile.driveId)
    }

    @Test
    fun xcanvasIsProtectedFromRemoteDeleteEditMoveAndRename() {
        val baseFolders = listOf(
            BaseFolder("root/Other", "root", "dOther", "driveRoot", "Other", "Other", 100),
        )
        val baseFiles = listOf(
            // Deleted on Drive while still present locally
            BaseFile("root/DeletedOnDrive.xcanvas", "root", "dDel", "driveRoot", "DeletedOnDrive.xcanvas", "DeletedOnDrive.pdf", "c1", "p1", 100, 100, 500, 100, isCanvas = true),
            // Edited, renamed, and moved on Drive while unchanged locally
            BaseFile("root/EditedOnDrive.xcanvas", "root", "dEd", "driveRoot", "EditedOnDrive.xcanvas", "EditedOnDrive.pdf", "c2", "p2", 100, 100, 500, 100, isCanvas = true),
        )
        val p = plan(
            baseFolders = baseFolders,
            baseFiles = baseFiles,
            localFolders = listOf(LocalFolderNode("root/Other", "root", "Other", 100, 1)),
            localFiles = listOf(
                LocalFileNode("root/DeletedOnDrive.xcanvas", "root", "DeletedOnDrive.xcanvas", 500, 100, "c1", isCanvas = true),
                LocalFileNode("root/EditedOnDrive.xcanvas", "root", "EditedOnDrive.xcanvas", 500, 100, "c2", isCanvas = true),
            ),
            remoteFolders = listOf(RemoteFolderNode("dOther", "driveRoot", "Other", 100, 1)),
            remoteFiles = listOf(
                RemoteFileNode("dEd", "dOther", "RenamedOnDrive.pdf", "p2_changed_on_drive", 9999, 500, isCanvasExport = true),
            ),
        )
        // NEVER trash, overwrite, conflict, or move/rename local .xcanvas!
        assertEquals(0, p.ops.filterIsInstance<SyncOp.TrashLocalFile>().size)
        assertEquals(0, p.ops.filterIsInstance<SyncOp.DownloadUpdateFile>().size)
        assertEquals(0, p.ops.filterIsInstance<SyncOp.MoveOrRenameFileLocal>().size)
        assertEquals(0, p.ops.filterIsInstance<SyncOp.ConflictCopyRemote>().size)

        // Deleted-on-Drive canvas is re-uploaded from local .xcanvas
        val reuploads = p.ops.filterIsInstance<SyncOp.UploadNewFile>()
        assertEquals(1, reuploads.size)
        assertEquals("DeletedOnDrive.pdf", reuploads.first().targetDriveName)

        // Edited/moved/renamed-on-Drive canvas silently updates metadata without touching local file
        val silentLinks = p.ops.filterIsInstance<SyncOp.LinkFileSilent>()
        assertEquals(1, silentLinks.size)
        assertEquals("root/EditedOnDrive.xcanvas", silentLinks.first().localFile.localId)
    }

    @Test
    fun xcanvasResolvesNameCollisionWithLocalOrRemotePdfAndRelinksTaggedExport() {
        // Case A: Local folder has BOTH Notes.pdf and Notes.xcanvas -> canvas uploads as "Notes (Canvas).pdf"
        val pLocalClash = plan(
            localFiles = listOf(
                LocalFileNode("root/Notes.pdf", "root", "Notes.pdf", 100, 100, "pdf_md5"),
                LocalFileNode("root/Notes.xcanvas", "root", "Notes.xcanvas", 200, 100, "cvs_md5", isCanvas = true),
            ),
        )
        val uploadsA = pLocalClash.ops.filterIsInstance<SyncOp.UploadNewFile>()
        assertEquals(2, uploadsA.size)
        assertEquals("Notes.pdf", uploadsA.first { !it.localFile.isCanvas }.targetDriveName)
        assertEquals("Notes (Canvas).pdf", uploadsA.first { it.localFile.isCanvas }.targetDriveName)

        // Case B: Drive has independent Notes.pdf (NO allamnotes_origin == "xcanvas"), local has Notes.xcanvas
        // -> canvas uploads as "Notes (Canvas).pdf", independent Drive PDF downloads as "Notes.pdf"!
        val pRemoteClash = plan(
            isInitialSync = true,
            localFiles = listOf(
                LocalFileNode("root/Notes.xcanvas", "root", "Notes.xcanvas", 200, 100, "cvs_md5", isCanvas = true),
            ),
            remoteFiles = listOf(
                RemoteFileNode("dIndep", "driveRoot", "Notes.pdf", "indep_md5", 300, 100, isCanvasExport = false),
            ),
        )
        val uploadsB = pRemoteClash.ops.filterIsInstance<SyncOp.UploadNewFile>()
        assertEquals(1, uploadsB.size)
        assertEquals("Notes (Canvas).pdf", uploadsB.first().targetDriveName)
        val downloadsB = pRemoteClash.ops.filterIsInstance<SyncOp.DownloadNewFile>()
        assertEquals(1, downloadsB.size)
        assertEquals("dIndep", downloadsB.first().remoteFile.driveId)

        // Case C: After Reset Sync Links (isInitialSync = true), Drive has Notes.pdf tagged allamnotes_origin == "xcanvas"
        // and NO local Notes.pdf -> re-links silently to Notes.xcanvas without downloading a duplicate!
        val pRelink = plan(
            isInitialSync = true,
            localFiles = listOf(
                LocalFileNode("root/Notes.xcanvas", "root", "Notes.xcanvas", 200, 100, "cvs_md5", isCanvas = true),
            ),
            remoteFiles = listOf(
                RemoteFileNode("dExported", "driveRoot", "Notes.pdf", "pdfbox_md5", 3000, 100, isCanvasExport = true),
            ),
        )
        assertFalse(pRelink.hasVisibleChanges)
        assertEquals(0, pRelink.ops.filterIsInstance<SyncOp.UploadNewFile>().size)
        assertEquals(0, pRelink.ops.filterIsInstance<SyncOp.DownloadNewFile>().size)
        val links = pRelink.ops.filterIsInstance<SyncOp.LinkFileSilent>()
        assertEquals(1, links.size)
        assertEquals("dExported", links.first().remoteFile.driveId)
        assertEquals("root/Notes.xcanvas", links.first().localFile.localId)
    }

    // --- Item 25: Interactive Preview Checkboxes, Dependency Closure & Plan Filtering ---

    @Test
    fun previewItemsLinkToOpsAndFilterSyncPlanExcludesUnselectedAndRecomputesCounters() {
        val baseFiles = listOf(
            BaseFile("root/DelRemote.pdf", "root", "dDelRem", "driveRoot", "DelRemote.pdf", "DelRemote.pdf", "m1", "m1", 100, 100, 10, 100),
            BaseFile("root/DelLocal.pdf", "root", "dDelLoc", "driveRoot", "DelLocal.pdf", "DelLocal.pdf", "m2", "m2", 100, 100, 10, 100),
        )
        val full = plan(
            baseFiles = baseFiles,
            localFiles = listOf(
                LocalFileNode("root/DelLocal.pdf", "root", "DelLocal.pdf", 10, 100, "m2", isAnnotatedPdf = true),
                LocalFileNode("root/NewLocal.pdf", "root", "NewLocal.pdf", 20, 200, "m3"),
            ),
            remoteFiles = listOf(
                RemoteFileNode("dDelRem", "driveRoot", "DelRemote.pdf", "m1", 10, 100),
                RemoteFileNode("dNewRem", "driveRoot", "NewRemote.pdf", "m4", 30, 300),
            ),
        )
        assertEquals(4, full.previewItems.size)
        assertTrue(full.previewItems.all { it.opIndex in full.ops.indices })

        // Exclude both deletions via excludeDeletionOpIndices — only UploadNew + DownloadNew remain.
        val allSel = DriveFolderSyncEngine.allVisibleOpIndices(full)
        val withoutDeletes = DriveFolderSyncEngine.excludeDeletionOpIndices(full, allSel)
        val filtered = DriveFolderSyncEngine.filterSyncPlan(full, withoutDeletes)

        assertEquals(2, filtered.previewItems.size)
        assertEquals(1, filtered.uploadCount)
        assertEquals(1, filtered.downloadCount)
        assertEquals(0, filtered.deleteLocalCount)
        assertEquals(0, filtered.deleteRemoteCount)
        assertEquals(0, filtered.annotatedLocalDeleteCount)
        assertTrue(filtered.ops.none { it is SyncOp.TrashLocalFile || it is SyncOp.TrashRemoteFile })
        assertTrue(filtered.previewItems.all { it.opIndex in filtered.ops.indices })
    }

    @Test
    fun toggleSyncSelectionEnforcesCreateFolderDependenciesBidirectionally() {
        val full = plan(
            localFolders = listOf(
                LocalFolderNode("root/A", "root", "A", 100L, 1),
                LocalFolderNode("root/A/B", "root/A", "B", 100L, 2),
            ),
            localFiles = listOf(
                LocalFileNode("root/A/B/Lec1.pdf", "root/A/B", "Lec1.pdf", 50, 100, "m1"),
            ),
            remoteFolders = listOf(
                RemoteFolderNode("dX", "driveRoot", "X", 100L, 1),
                RemoteFolderNode("dY", "dX", "Y", 100L, 2),
            ),
            remoteFiles = listOf(
                RemoteFileNode("dG", "dY", "Guide.pdf", "m2", 50, 100),
            ),
        )
        val allSel = DriveFolderSyncEngine.allVisibleOpIndices(full)
        val createAIdx = full.ops.indexOfFirst { it is SyncOp.CreateFolderRemote && it.localFolder.localId == "root/A" }
        val createBIdx = full.ops.indexOfFirst { it is SyncOp.CreateFolderRemote && it.localFolder.localId == "root/A/B" }
        val uploadLecIdx = full.ops.indexOfFirst { it is SyncOp.UploadNewFile && it.localFile.localId == "root/A/B/Lec1.pdf" }
        val createXIdx = full.ops.indexOfFirst { it is SyncOp.CreateFolderLocal && it.remoteFolder.driveId == "dX" }
        val createYIdx = full.ops.indexOfFirst { it is SyncOp.CreateFolderLocal && it.remoteFolder.driveId == "dY" }
        val downloadGIdx = full.ops.indexOfFirst { it is SyncOp.DownloadNewFile && it.remoteFile.driveId == "dG" }

        // 1. Unchecking parent CreateFolderRemote(A) transitively unchecks B and Lec1.pdf
        val uncheckA = DriveFolderSyncEngine.toggleSyncSelection(full, allSel, createAIdx, checked = false)
        assertEquals(2, uncheckA.autoRemovedCount)
        assertFalse(createAIdx in uncheckA.selectedOpIndices)
        assertFalse(createBIdx in uncheckA.selectedOpIndices)
        assertFalse(uploadLecIdx in uncheckA.selectedOpIndices)
        assertTrue(createXIdx in uncheckA.selectedOpIndices)

        // 2. Re-checking Lec1.pdf transitively re-checks ancestor CreateFolderRemote(B) and (A)
        val recheckLec = DriveFolderSyncEngine.toggleSyncSelection(full, uncheckA.selectedOpIndices, uploadLecIdx, checked = true)
        assertEquals(2, recheckLec.autoAddedCount)
        assertTrue(createAIdx in recheckLec.selectedOpIndices)
        assertTrue(createBIdx in recheckLec.selectedOpIndices)
        assertTrue(uploadLecIdx in recheckLec.selectedOpIndices)

        // 3. Same bidirectional behavior for CreateFolderLocal(X -> Y -> Guide.pdf)
        val uncheckX = DriveFolderSyncEngine.toggleSyncSelection(full, allSel, createXIdx, checked = false)
        assertEquals(2, uncheckX.autoRemovedCount)
        assertFalse(createYIdx in uncheckX.selectedOpIndices)
        assertFalse(downloadGIdx in uncheckX.selectedOpIndices)

        val recheckG = DriveFolderSyncEngine.toggleSyncSelection(full, uncheckX.selectedOpIndices, downloadGIdx, checked = true)
        assertEquals(2, recheckG.autoAddedCount)
        assertTrue(createXIdx in recheckG.selectedOpIndices)
        assertTrue(createYIdx in recheckG.selectedOpIndices)
        assertTrue(downloadGIdx in recheckG.selectedOpIndices)

        // 4. Defensive filterSyncPlan drops orphaned children even if caller omitted CreateFolderRemote(A) directly
        val rawWithoutA = allSel - createAIdx
        val defensive = DriveFolderSyncEngine.filterSyncPlan(full, rawWithoutA)
        assertTrue(defensive.ops.none { it is SyncOp.CreateFolderRemote || it is SyncOp.UploadNewFile })
    }

    @Test
    fun toggleSyncSelectionEnforcesTrashFolderDependenciesWithChildren() {
        val baseFolders = listOf(
            BaseFolder("root/A", "root", "dA", "driveRoot", "A", "A"),
            BaseFolder("root/A/B", "root/A", "dB", "dA", "B", "B"),
            BaseFolder("root/L", "root", "dL", "driveRoot", "L", "L"),
        )
        val baseFiles = listOf(
            BaseFile("root/A/B/Rem.pdf", "root/A/B", "dRem", "dB", "Rem.pdf", "Rem.pdf", "m1", "m1", 100, 100, 10, 100),
            BaseFile("root/L/Loc.pdf", "root/L", "dLoc", "dL", "Loc.pdf", "Loc.pdf", "m2", "m2", 100, 100, 10, 100),
        )
        // A/B/Rem.pdf deleted locally -> TrashRemoteFile + TrashRemoteFolder(B) + TrashRemoteFolder(A)
        // L/Loc.pdf deleted on Drive -> TrashLocalFile + TrashLocalFolder(L)
        val full = plan(
            baseFolders = baseFolders,
            baseFiles = baseFiles,
            localFolders = listOf(LocalFolderNode("root/L", "root", "L", 100, 1)),
            localFiles = listOf(LocalFileNode("root/L/Loc.pdf", "root/L", "Loc.pdf", 10, 100, "m2")),
            remoteFolders = listOf(
                RemoteFolderNode("dA", "driveRoot", "A", 100, 1),
                RemoteFolderNode("dB", "dA", "B", 100, 2),
            ),
            remoteFiles = listOf(RemoteFileNode("dRem", "dB", "Rem.pdf", "m1", 10, 100)),
        )
        val allSel = DriveFolderSyncEngine.allVisibleOpIndices(full)
        val trashRemFileIdx = full.ops.indexOfFirst { it is SyncOp.TrashRemoteFile }
        val trashRemBIdx = full.ops.indexOfFirst { it is SyncOp.TrashRemoteFolder && it.remoteFolder.driveId == "dB" }
        val trashRemAIdx = full.ops.indexOfFirst { it is SyncOp.TrashRemoteFolder && it.remoteFolder.driveId == "dA" }
        val trashLocFileIdx = full.ops.indexOfFirst { it is SyncOp.TrashLocalFile }
        val trashLocLIdx = full.ops.indexOfFirst { it is SyncOp.TrashLocalFolder }

        // Unchecking child TrashRemoteFile automatically unchecks ancestor TrashRemoteFolder(B) and (A)
        val uncheckRemFile = DriveFolderSyncEngine.toggleSyncSelection(full, allSel, trashRemFileIdx, checked = false)
        assertEquals(2, uncheckRemFile.autoRemovedCount)
        assertFalse(trashRemFileIdx in uncheckRemFile.selectedOpIndices)
        assertFalse(trashRemBIdx in uncheckRemFile.selectedOpIndices)
        assertFalse(trashRemAIdx in uncheckRemFile.selectedOpIndices)

        // Re-checking TrashRemoteFolder(A) automatically re-checks descendant B and Rem.pdf
        val recheckA = DriveFolderSyncEngine.toggleSyncSelection(full, uncheckRemFile.selectedOpIndices, trashRemAIdx, checked = true)
        assertEquals(2, recheckA.autoAddedCount)
        assertTrue(trashRemFileIdx in recheckA.selectedOpIndices)
        assertTrue(trashRemBIdx in recheckA.selectedOpIndices)
        assertTrue(trashRemAIdx in recheckA.selectedOpIndices)

        // Same for local TrashLocalFile -> TrashLocalFolder(L)
        val uncheckLocFile = DriveFolderSyncEngine.toggleSyncSelection(full, allSel, trashLocFileIdx, checked = false)
        assertEquals(1, uncheckLocFile.autoRemovedCount)
        assertFalse(trashLocLIdx in uncheckLocFile.selectedOpIndices)

        // Defensive filterSyncPlan drops TrashLocalFolder(L) if TrashLocalFile is missing
        val defensive = DriveFolderSyncEngine.filterSyncPlan(full, allSel - trashLocFileIdx)
        assertTrue(defensive.ops.none { it is SyncOp.TrashLocalFolder || it is SyncOp.TrashLocalFile })
    }

    @Test
    fun filterSyncPlanRewritesUploadUpdateWhenMoveOrRenameFileRemoteIsExcluded() {
        val baseFiles = listOf(
            // Local move/rename in-app updates BaseFile.localId/localParentId/localName & flags pendingRemote* while Drive still holds Old.pdf in driveRoot.
            BaseFile(
                localId = "root/NewDir/Renamed.pdf",
                localParentId = "root/NewDir",
                driveId = "dFile1",
                driveParentId = "driveRoot",
                localName = "Renamed.pdf",
                driveName = "Old.pdf",
                localMd5 = "md5_old",
                driveMd5 = "md5_old",
                localModified = 100,
                driveModified = 100,
                localSize = 100,
                lastSyncedAt = 100,
                pendingRemoteRename = true,
                localRenamedAt = 200,
                pendingRemoteMove = true,
            ),
        )
        // Locally moved into brand-new folder "NewDir", renamed to "Renamed.pdf", AND content edited!
        val full = plan(
            baseFiles = baseFiles,
            localFolders = listOf(LocalFolderNode("root/NewDir", "root", "NewDir", 200, 1)),
            localFiles = listOf(LocalFileNode("root/NewDir/Renamed.pdf", "root/NewDir", "Renamed.pdf", 120, 200, "md5_new")),
            remoteFiles = listOf(RemoteFileNode("dFile1", "driveRoot", "Old.pdf", "md5_old", 100, 100)),
        )
        val allSel = DriveFolderSyncEngine.allVisibleOpIndices(full)
        val createDirIdx = full.ops.indexOfFirst { it is SyncOp.CreateFolderRemote }
        val moveFileIdx = full.ops.indexOfFirst { it is SyncOp.MoveOrRenameFileRemote }
        val uploadUpdateIdx = full.ops.indexOfFirst { it is SyncOp.UploadUpdateFile }
        assertTrue(createDirIdx >= 0 && moveFileIdx >= 0 && uploadUpdateIdx >= 0)

        val origUpload = full.ops[uploadUpdateIdx] as SyncOp.UploadUpdateFile
        assertTrue(origUpload.targetParentDriveId.startsWith(DriveFolderSyncEngine.NEW_DRIVE_PREFIX))
        assertEquals("Renamed.pdf", origUpload.targetDriveName)

        // Case 1: Uncheck ONLY MoveOrRenameFileRemote -> UploadUpdateFile stays selected, rewritten to original remote name & parent!
        val afterUncheckMove = DriveFolderSyncEngine.toggleSyncSelection(full, allSel, moveFileIdx, checked = false)
        assertTrue(uploadUpdateIdx in afterUncheckMove.selectedOpIndices)
        val filtered = DriveFolderSyncEngine.filterSyncPlan(full, afterUncheckMove.selectedOpIndices)
        assertTrue(filtered.ops.none { it is SyncOp.MoveOrRenameFileRemote })
        val rewritten = filtered.ops.filterIsInstance<SyncOp.UploadUpdateFile>().single()
        assertEquals("driveRoot", rewritten.targetParentDriveId)
        assertEquals("Old.pdf", rewritten.targetDriveName)

        // Case 2: Exclude BOTH CreateFolderRemote and MoveOrRenameFileRemote, keep UploadUpdateFile ->
        // rewritten UploadUpdateFile must NOT reference any cancelled NEW_DRIVE:* placeholder!
        val onlyUpload = DriveFolderSyncEngine.filterSyncPlan(full, setOf(uploadUpdateIdx))
        val rewritten2 = onlyUpload.ops.filterIsInstance<SyncOp.UploadUpdateFile>().single()
        assertEquals("driveRoot", rewritten2.targetParentDriveId)
        assertEquals("Old.pdf", rewritten2.targetDriveName)
        assertFalse(DriveFolderSyncEngine.isUnresolvedPlaceholder(rewritten2.targetParentDriveId))
    }

    @Test
    fun filterSyncPlanExcludesPairedCleanupStaleFileLinkWhenRescueTransferIsUnchecked() {
        val baseFiles = listOf(
            // Rescue upload: deleted on Drive, edited locally -> UploadNewFile + CleanupStaleFileLink
            BaseFile("root/RescueUp.pdf", "root", "dUp", "driveRoot", "RescueUp.pdf", "RescueUp.pdf", "m_old", "m_old", 100, 100, 10, 100),
            // Rescue download: deleted locally, edited on Drive -> DownloadNewFile + CleanupStaleFileLink
            BaseFile("root/RescueDown.pdf", "root", "dDown", "driveRoot", "RescueDown.pdf", "RescueDown.pdf", "m_old2", "m_old2", 100, 100, 10, 100),
            // Both deleted -> independent CleanupStaleFileLink (must stay even when rescue ops are unchecked!)
            BaseFile("root/BothGone.pdf", "root", "dGone", "driveRoot", "BothGone.pdf", "BothGone.pdf", "m_old3", "m_old3", 100, 100, 10, 100),
        )
        val full = plan(
            baseFiles = baseFiles,
            localFiles = listOf(LocalFileNode("root/RescueUp.pdf", "root", "RescueUp.pdf", 20, 200, "m_new")),
            remoteFiles = listOf(RemoteFileNode("dDown", "driveRoot", "RescueDown.pdf", "m_new2", 20, 200)),
        )
        assertEquals(3, full.ops.filterIsInstance<SyncOp.CleanupStaleFileLink>().size)

        // Uncheck both visible rescue ops -> their paired CleanupStaleFileLink ops MUST be dropped so Base stays intact!
        val filtered = DriveFolderSyncEngine.filterSyncPlan(full, emptySet())
        assertTrue(filtered.ops.none { it is SyncOp.UploadNewFile || it is SyncOp.DownloadNewFile })
        val remainingCleanups = filtered.ops.filterIsInstance<SyncOp.CleanupStaleFileLink>()
        assertEquals(1, remainingCleanups.size)
        assertEquals("root/BothGone.pdf", remainingCleanups.single().localId)
    }

    @Test
    fun resolvePostTransferFileMetaKeepsUpdatedLocalNameAndRemoteSnapshotAfterSamePlanMove() {
        val staleRemote = RemoteFileNode("dFile", "oldParent", "Old.pdf", "md5_old", 100, 1000L)
        val movedRemote = RemoteFileNode("dFile", "newParent", "Renamed.pdf", "md5_old", 100, 2000L)
        val liveRemote = GoogleDriveApi.DriveNode(
            id = "dFile",
            name = "Renamed_Live.pdf",
            mimeType = "application/pdf",
            parents = listOf("liveParent"),
            md5Checksum = "md5_live",
            size = 150L,
            modifiedTimeMs = 3000L,
            trashed = false,
        )

        val withLive = DriveFolderSyncEngine.resolvePostTransferFileMeta(
            plannedLocalName = "Old.pdf",
            updatedLocalName = "RenamedLocal.pdf",
            plannedRemote = staleRemote,
            updatedRemoteSnapshot = movedRemote,
            liveRemote = liveRemote,
        )
        assertEquals("RenamedLocal.pdf", withLive.localFileName)
        assertEquals("liveParent", withLive.driveParentId)
        assertEquals("Renamed_Live.pdf", withLive.driveName)
        assertEquals(3000L, withLive.driveModified)
        assertEquals("md5_live", withLive.driveMd5)

        val withoutLive = DriveFolderSyncEngine.resolvePostTransferFileMeta(
            plannedLocalName = "Old.pdf",
            updatedLocalName = "RenamedLocal.pdf",
            plannedRemote = staleRemote,
            updatedRemoteSnapshot = movedRemote,
            liveRemote = null,
        )
        assertEquals("RenamedLocal.pdf", withoutLive.localFileName)
        assertEquals("newParent", withoutLive.driveParentId)
        assertEquals("Renamed.pdf", withoutLive.driveName)
        assertEquals(2000L, withoutLive.driveModified)

        assertTrue(DriveFolderSyncEngine.isUnresolvedPlaceholder("${DriveFolderSyncEngine.NEW_DRIVE_PREFIX}f1"))
        assertTrue(DriveFolderSyncEngine.isUnresolvedPlaceholder("${DriveFolderSyncEngine.NEW_LOCAL_PREFIX}d1"))
        assertFalse(DriveFolderSyncEngine.isUnresolvedPlaceholder("realDriveId123"))
    }
}
