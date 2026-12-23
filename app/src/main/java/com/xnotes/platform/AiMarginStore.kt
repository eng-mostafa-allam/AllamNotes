package com.xnotes.platform

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.xnotes.core.model.PageEdge
import com.xnotes.core.model.StickyKind
import com.xnotes.core.model.StickyStyle
import java.io.File

enum class AiMarginJobStatus { PENDING, RUNNING, PAUSED, COMPLETED, FAILED }

data class AiMarginJob(
    val jobId: String,
    val docUri: String,
    val docName: String,
    val side: PageEdge = PageEdge.RIGHT,
    val marginFraction: Double = 0.45,
    val extractionMode: DocumentMarkdownExtractor.ExtractionMode = DocumentMarkdownExtractor.ExtractionMode.SMART_HYBRID,
    val language: String = "en",
    val stickyKind: StickyKind = StickyKind.FIXED,
    val startPage: Int = 1,
    val endPage: Int = 1,
    val completedPages: Int = 0,
    val totalPages: Int = 0,
    val status: AiMarginJobStatus = AiMarginJobStatus.PENDING,
    val applied: Boolean = false,
    val lastError: String? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

data class AiMarginPageResult(
    val jobId: String,
    val pageIndex: Int,
    val title: String,
    val summaryMarkdown: String,
    val svgCode: String? = null,
    val stickerId: String? = null,
    val stickyStyle: StickyStyle = StickyStyle.INDEX_CARD,
    val updatedAt: Long = 0L,
)

/**
 * Isolated local SQLite checkpoint store for Batch AI Visual Margin jobs
 * (`context.filesDir/study_margin/margin_jobs.db`, strictly separated from SAF workspace & `md_cache.db`).
 *
 * Uses [MarginStorage] + [AiMarginStoreCore] for 100% JVM unit testability and never closes
 * `readableDatabase`/`writableDatabase` between queries (closing only [Cursor]s via `.use`).
 */
class AiMarginStore private constructor(
    private val core: AiMarginStoreCore,
) {
    fun saveJob(job: AiMarginJob) = core.saveJob(job)
    fun getJob(jobId: String): AiMarginJob? = core.getJob(jobId)
    fun findLatestForDoc(docUri: String): AiMarginJob? = core.findLatestForDoc(docUri)
    fun listJobs(): List<AiMarginJob> = core.listJobs()
    fun savePageResultAndProgress(job: AiMarginJob, pageResult: AiMarginPageResult) =
        core.savePageResultAndProgress(job, pageResult)
    fun getPageResults(jobId: String): List<AiMarginPageResult> = core.getPageResults(jobId)
    fun markApplied(jobId: String) = core.markApplied(jobId)
    fun deleteJob(jobId: String) = core.deleteJob(jobId)

    internal interface MarginStorage {
        fun upsertJob(job: AiMarginJob)
        fun getJob(jobId: String): AiMarginJob?
        fun findLatestForDoc(docUri: String): AiMarginJob?
        fun listJobs(): List<AiMarginJob>
        fun savePageResultAndProgress(job: AiMarginJob, pageResult: AiMarginPageResult)
        fun getPageResults(jobId: String): List<AiMarginPageResult>
        fun markApplied(jobId: String, updatedAt: Long)
        fun deleteJob(jobId: String)
    }

    internal class AiMarginStoreCore(
        private val storage: MarginStorage,
    ) {
        fun saveJob(job: AiMarginJob) = synchronized(this) { storage.upsertJob(job) }
        fun getJob(jobId: String): AiMarginJob? = synchronized(this) { storage.getJob(jobId) }
        fun findLatestForDoc(docUri: String): AiMarginJob? = synchronized(this) { storage.findLatestForDoc(docUri) }
        fun listJobs(): List<AiMarginJob> = synchronized(this) { storage.listJobs() }
        fun savePageResultAndProgress(job: AiMarginJob, pageResult: AiMarginPageResult) =
            synchronized(this) { storage.savePageResultAndProgress(job, pageResult) }
        fun getPageResults(jobId: String): List<AiMarginPageResult> =
            synchronized(this) { storage.getPageResults(jobId) }
        fun markApplied(jobId: String) =
            synchronized(this) { storage.markApplied(jobId, System.currentTimeMillis()) }
        fun deleteJob(jobId: String) = synchronized(this) { storage.deleteJob(jobId) }
    }

    private class SqliteMarginStorage(context: Context, dbFile: File) :
        SQLiteOpenHelper(context.applicationContext, dbFile.absolutePath, null, DB_VERSION),
        MarginStorage {

        override fun onCreate(db: SQLiteDatabase) = createSchema(db)

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS margin_page_results")
            db.execSQL("DROP TABLE IF EXISTS margin_jobs")
            createSchema(db)
        }

        private fun createSchema(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS margin_jobs (
                    job_id TEXT PRIMARY KEY,
                    doc_uri TEXT,
                    doc_name TEXT,
                    side TEXT,
                    margin_fraction REAL,
                    extraction_mode TEXT,
                    language TEXT,
                    sticky_kind TEXT,
                    start_page INTEGER,
                    end_page INTEGER,
                    completed_pages INTEGER,
                    total_pages INTEGER,
                    status TEXT,
                    applied INTEGER,
                    last_error TEXT,
                    created_at INTEGER,
                    updated_at INTEGER
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_margin_jobs_doc_uri ON margin_jobs(doc_uri, updated_at DESC)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS margin_page_results (
                    job_id TEXT,
                    page_index INTEGER,
                    title TEXT,
                    summary_markdown TEXT,
                    svg_code TEXT,
                    sticker_id TEXT,
                    sticky_style TEXT,
                    updated_at INTEGER,
                    PRIMARY KEY (job_id, page_index)
                )
                """.trimIndent(),
            )
        }

        private fun parseSide(raw: String?): PageEdge =
            if (raw.equals("LEFT", ignoreCase = true)) PageEdge.LEFT else PageEdge.RIGHT

        private fun parseExtraction(raw: String?): DocumentMarkdownExtractor.ExtractionMode =
            runCatching { DocumentMarkdownExtractor.ExtractionMode.valueOf(raw.orEmpty()) }
                .getOrElse { DocumentMarkdownExtractor.ExtractionMode.SMART_HYBRID }

        private fun parseStickyKind(raw: String?): StickyKind =
            runCatching { StickyKind.valueOf(raw.orEmpty()) }.getOrElse { StickyKind.FIXED }

        private fun parseStatus(raw: String?): AiMarginJobStatus =
            runCatching { AiMarginJobStatus.valueOf(raw.orEmpty()) }.getOrElse { AiMarginJobStatus.FAILED }

        private fun parseStickyStyle(raw: String?): StickyStyle =
            runCatching { StickyStyle.valueOf(raw.orEmpty()) }.getOrElse { StickyStyle.fromId(raw) }

        private fun jobValues(job: AiMarginJob): ContentValues = ContentValues().apply {
            put("job_id", job.jobId)
            put("doc_uri", job.docUri)
            put("doc_name", job.docName)
            put("side", if (job.side == PageEdge.LEFT) "LEFT" else "RIGHT")
            put("margin_fraction", job.marginFraction)
            put("extraction_mode", job.extractionMode.name)
            put("language", job.language)
            put("sticky_kind", job.stickyKind.name)
            put("start_page", job.startPage)
            put("end_page", job.endPage)
            put("completed_pages", job.completedPages)
            put("total_pages", job.totalPages)
            put("status", job.status.name)
            put("applied", if (job.applied) 1 else 0)
            put("last_error", job.lastError)
            put("created_at", job.createdAt)
            put("updated_at", job.updatedAt)
        }

        private fun pageValues(page: AiMarginPageResult): ContentValues = ContentValues().apply {
            put("job_id", page.jobId)
            put("page_index", page.pageIndex)
            put("title", page.title)
            put("summary_markdown", page.summaryMarkdown)
            put("svg_code", page.svgCode)
            put("sticker_id", page.stickerId)
            put("sticky_style", page.stickyStyle.name)
            put("updated_at", page.updatedAt)
        }

        private fun readJob(c: Cursor): AiMarginJob = AiMarginJob(
            jobId = c.getString(0),
            docUri = c.getString(1),
            docName = c.getString(2),
            side = parseSide(c.getString(3)),
            marginFraction = c.getDouble(4),
            extractionMode = parseExtraction(c.getString(5)),
            language = c.getString(6).ifBlank { "en" },
            stickyKind = parseStickyKind(c.getString(7)),
            startPage = c.getInt(8),
            endPage = c.getInt(9),
            completedPages = c.getInt(10),
            totalPages = c.getInt(11),
            status = parseStatus(c.getString(12)),
            applied = c.getInt(13) == 1,
            lastError = if (c.isNull(14)) null else c.getString(14),
            createdAt = c.getLong(15),
            updatedAt = c.getLong(16),
        )

        private fun readPageResult(c: Cursor): AiMarginPageResult = AiMarginPageResult(
            jobId = c.getString(0),
            pageIndex = c.getInt(1),
            title = c.getString(2),
            summaryMarkdown = c.getString(3),
            svgCode = if (c.isNull(4)) null else c.getString(4),
            stickerId = if (c.isNull(5)) null else c.getString(5),
            stickyStyle = parseStickyStyle(c.getString(6)),
            updatedAt = c.getLong(7),
        )

        override fun upsertJob(job: AiMarginJob) {
            writableDatabase.insertWithOnConflict("margin_jobs", null, jobValues(job), SQLiteDatabase.CONFLICT_REPLACE)
        }

        override fun getJob(jobId: String): AiMarginJob? =
            readableDatabase.rawQuery("$JOB_SELECT WHERE job_id=?", arrayOf(jobId)).use { c ->
                if (c.moveToFirst()) readJob(c) else null
            }

        override fun findLatestForDoc(docUri: String): AiMarginJob? =
            readableDatabase.rawQuery("$JOB_SELECT WHERE doc_uri=? ORDER BY updated_at DESC LIMIT 1", arrayOf(docUri)).use { c ->
                if (c.moveToFirst()) readJob(c) else null
            }

        override fun listJobs(): List<AiMarginJob> =
            readableDatabase.rawQuery("$JOB_SELECT ORDER BY updated_at DESC", null).use { c ->
                buildList { while (c.moveToNext()) add(readJob(c)) }
            }

        override fun savePageResultAndProgress(job: AiMarginJob, pageResult: AiMarginPageResult) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.insertWithOnConflict("margin_page_results", null, pageValues(pageResult), SQLiteDatabase.CONFLICT_REPLACE)
                db.insertWithOnConflict("margin_jobs", null, jobValues(job), SQLiteDatabase.CONFLICT_REPLACE)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        override fun getPageResults(jobId: String): List<AiMarginPageResult> =
            readableDatabase.rawQuery(
                "SELECT job_id,page_index,title,summary_markdown,svg_code,sticker_id,sticky_style,updated_at FROM margin_page_results WHERE job_id=? ORDER BY page_index ASC",
                arrayOf(jobId),
            ).use { c ->
                buildList { while (c.moveToNext()) add(readPageResult(c)) }
            }

        override fun markApplied(jobId: String, updatedAt: Long) {
            val cv = ContentValues().apply {
                put("applied", 1)
                put("updated_at", updatedAt)
            }
            writableDatabase.update("margin_jobs", cv, "job_id=?", arrayOf(jobId))
        }

        override fun deleteJob(jobId: String) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete("margin_page_results", "job_id=?", arrayOf(jobId))
                db.delete("margin_jobs", "job_id=?", arrayOf(jobId))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        private companion object {
            const val JOB_SELECT =
                "SELECT job_id,doc_uri,doc_name,side,margin_fraction,extraction_mode,language,sticky_kind,start_page,end_page,completed_pages,total_pages,status,applied,last_error,created_at,updated_at FROM margin_jobs"
        }
    }

    companion object {
        private const val DB_VERSION = 1
        @Volatile private var instance: AiMarginStore? = null

        fun get(context: Context): AiMarginStore =
            instance ?: synchronized(this) {
                instance ?: run {
                    val dir = File(context.applicationContext.filesDir, "study_margin").apply { mkdirs() }
                    val dbFile = File(dir, "margin_jobs.db")
                    val storage = SqliteMarginStorage(context.applicationContext, dbFile)
                    AiMarginStore(AiMarginStoreCore(storage)).also { instance = it }
                }
            }

        internal fun coreForTest(storage: MarginStorage): AiMarginStore =
            AiMarginStore(AiMarginStoreCore(storage))

        /**
         * Crash-recovery guard: if a persisted margin job is marked [AiMarginJobStatus.RUNNING]
         * while no background job is active in [AiStudyJobManager], surface it as
         * [AiMarginJobStatus.PAUSED] so the user can resume cleanly.
         */
        fun effectiveStatus(
            job: AiMarginJob,
            isJobManagerRunning: Boolean = AiStudyJobManager.isRunning,
        ): AiMarginJobStatus =
            if (job.status == AiMarginJobStatus.RUNNING && !isJobManagerRunning) AiMarginJobStatus.PAUSED else job.status
    }
}
