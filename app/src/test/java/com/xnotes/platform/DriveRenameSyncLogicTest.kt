package com.xnotes.platform

import com.xnotes.core.util.DocKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveRenameSyncLogicTest {

    @Test
    fun sanitizeAndPdfExtensionHelpers() {
        assertEquals("Slides.pdf", DriveFolderSyncEngine.ensurePdfExtension("Slides.pdf"))
        assertEquals("Slides.pdf", DriveFolderSyncEngine.ensurePdfExtension("Slides"))
        assertEquals("Ch 1_ Intro.pdf", DriveFolderSyncEngine.sanitizeName("Ch 1: Intro.pdf"))
        assertEquals("Untitled", DriveFolderSyncEngine.sanitizeName("   ...  "))
        assertEquals("Board.pdf", DriveFolderSyncEngine.driveNameForLocal("Board.xcanvas"))
        assertEquals("Board (Canvas).pdf", DriveFolderSyncEngine.canvasConflictDriveName("Board.xcanvas"))
        assertEquals("Lec1.pdf", DriveFolderSyncEngine.driveNameForLocal("Lec1.pdf"))
    }

    @Test
    fun supportedSyncTypesIncludePdfAndMarkdown() {
        assertTrue(DriveFolderSyncEngine.isSupportedSyncPdf("Lecture 1.pdf", "application/pdf"))
        assertTrue(DriveFolderSyncEngine.isSupportedSyncPdf("NoExtPdf", "application/pdf"))
        assertTrue(DriveFolderSyncEngine.isSupportedSyncFile("notes.md", "text/markdown"))
        assertTrue(DriveFolderSyncEngine.isSupportedSyncFile("notes.markdown", "text/plain"))
        assertTrue(DriveFolderSyncEngine.isSupportedSyncFile("Markdown", "text/markdown"))
        assertFalse(DriveFolderSyncEngine.isSupportedSyncPdf("Notebook.xnote", "application/octet-stream"))
        assertFalse(DriveFolderSyncEngine.isSupportedSyncPdf("Board.xcanvas", "application/octet-stream"))
        assertFalse(DriveFolderSyncEngine.isSupportedSyncPdf("Sheet.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
        assertFalse(DriveFolderSyncEngine.isSupportedSyncPdf("Doc", "application/vnd.google-apps.document"))
        assertFalse(DriveFolderSyncEngine.isSupportedSyncFile("Doc", "application/vnd.google-apps.document"))
        assertEquals("notes.md", DriveFolderSyncEngine.ensureMarkdownExtension("notes"))
        assertEquals("notes.markdown", DriveFolderSyncEngine.ensureMarkdownExtension("notes.markdown"))
    }

    @Test
    fun uniqueSafeNameResolvesCollisionsWithoutOverwriting() {
        val takenFiles = mutableSetOf("lecture 1.pdf", "lecture 1 (1).pdf")
        assertEquals(
            "Lecture 1 (2).pdf",
            DriveFolderSyncEngine.uniqueSafeName("Lecture 1.pdf", takenFiles, isFolder = false),
        )

        val takenFolders = mutableSetOf("semiconductor")
        assertEquals(
            "Semiconductor (1)",
            DriveFolderSyncEngine.uniqueSafeName("Semiconductor", takenFolders, isFolder = true),
        )
    }

    @Test
    fun descendantDocIdsRewriteOnParentFolderRename() {
        assertEquals(
            "root/Physics 101/Ch1/Lec1.pdf",
            DocKeys.moved("root/Physics/Ch1/Lec1.pdf", "root/Physics", "root/Physics 101"),
        )
        assertEquals(
            null,
            DocKeys.moved("root/PhysicsLab/Lec1.pdf", "root/Physics", "root/Physics 101"),
        )
    }
}
