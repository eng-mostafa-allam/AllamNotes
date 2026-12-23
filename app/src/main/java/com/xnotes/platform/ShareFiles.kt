package com.xnotes.platform

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/** Files for the share sheet, written alone into the cache directory the FileProvider exposes. */
object ShareFiles {

    /** [bmp] as `[stem].png`, or null when it could not be written. */
    fun png(context: Context, bmp: Bitmap, stem: String): File? = runCatching {
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        File(dir, "$stem.png").also { file -> FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }.getOrNull()

    /**
     * Streams [sourceFile] into `cacheDir/share/[stem].md` for FileProvider sharing
     * (`text/markdown` / `text/plain`, e.g. to Gemini or NotebookLM).
     */
    fun markdown(context: Context, sourceFile: File, stem: String): File? = runCatching {
        val safeStem = stem.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().ifBlank { "Notes" }
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val outFile = File(dir, "$safeStem.md")
        FileInputStream(sourceFile).use { input ->
            FileOutputStream(outFile).use { out ->
                input.copyTo(out, 32 * 1024)
                out.flush()
            }
        }
        outFile
    }.getOrNull()

    /**
     * Streams [sourceFile] into `cacheDir/share/[stem].pdf` for FileProvider sharing
     * (`application/pdf`, e.g. generated MCQ exams and Mistakes Bank PDFs).
     */
    fun pdf(context: Context, sourceFile: File, stem: String): File? = runCatching {
        val safeStem = stem
            .replace(Regex("(?i)\\.pdf$"), "")
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .trim()
            .trim('.')
            .ifBlank { "Exam" }
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val outFile = File(dir, "$safeStem.pdf")
        FileInputStream(sourceFile).use { input ->
            FileOutputStream(outFile).use { out ->
                input.copyTo(out, 32 * 1024)
                out.flush()
            }
        }
        outFile
    }.getOrNull()
}
