package com.xnotes.platform

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

enum class McqJobStatus { PENDING, RUNNING, PAUSED, COMPLETED, FAILED }
enum class McqMode { FULL_OUTLINE, QUICK_QUIZ }
enum class McqDifficulty { EASY, MEDIUM, HARD }

data class McqJob(
    val jobId: String,
    val title: String,
    val subjectKey: String,
    val mode: McqMode,
    val status: McqJobStatus,
    val sourcesJson: String,
    val chunksJson: String,
    val completedChunks: Int,
    val totalChunks: Int,
    val language: String,
    val lastError: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

data class McqQuestion(
    val id: String,
    val jobId: String,
    val subjectKey: String,
    val chunkIndex: Int,
    val question: String,
    val options: List<String>,
    val correctIndex: Int,
    val explanation: String,
    val topic: String,
    val sourceFile: String,
    val pageNumber: Int,
    val difficulty: McqDifficulty,
    val normalizedHash: String,
    val createdAt: Long,
)

data class McqAttempt(
    val questionId: String,
    val subjectKey: String,
    val timesAnswered: Int,
    val timesWrong: Int,
    val lastSelectedIndex: Int?,
    val isMistake: Boolean,
    val isBookmarked: Boolean,
    val updatedAt: Long,
)

data class McqMistakeRow(
    val question: McqQuestion,
    val attempt: McqAttempt,
)

class McqStore private constructor(
    private val core: McqStoreCore,
) {
    fun saveJob(job: McqJob) = core.saveJob(job)
    fun getJob(jobId: String): McqJob? = core.getJob(jobId)
    fun listJobs(): List<McqJob> = core.listJobs()
    fun getQuestionCountByJob(): Map<String, Int> = core.getQuestionCountByJob()
    fun saveChunkQuestionsAndProgress(job: McqJob, chunkIndex: Int, questions: List<McqQuestion>) =
        core.saveChunkQuestionsAndProgress(job, chunkIndex, questions)
    fun deleteJob(jobId: String) = core.deleteJob(jobId)
    fun getQuestions(jobId: String): List<McqQuestion> = core.getQuestions(jobId)
    fun recordAnswer(questionId: String, selectedIndex: Int, reviewMistakes: Boolean) =
        core.recordAnswer(questionId, selectedIndex, reviewMistakes)
    fun setBookmarked(questionId: String, bookmarked: Boolean) = core.setBookmarked(questionId, bookmarked)
    fun getMistakes(subjectKey: String? = null): List<McqMistakeRow> = core.getMistakes(subjectKey)
    fun getBookmarked(subjectKey: String? = null): List<McqMistakeRow> = core.getBookmarked(subjectKey)
    fun getAttempts(questionIds: Collection<String>): Map<String, McqAttempt> = core.getAttempts(questionIds)

    internal interface McqStorage {
        fun upsertJob(job: McqJob)
        fun getJob(jobId: String): McqJob?
        fun listJobs(): List<McqJob>
        fun getQuestionCountByJob(): Map<String, Int>
        fun insertQuestionsAndCompleteChunk(job: McqJob, chunkIndex: Int, questions: List<McqQuestion>)
        fun deleteJob(jobId: String)
        fun getQuestions(jobId: String): List<McqQuestion>
        fun recordAnswer(questionId: String, selectedIndex: Int, reviewMistakes: Boolean)
        fun setBookmarked(questionId: String, bookmarked: Boolean)
        fun getMistakes(subjectKey: String?): List<McqMistakeRow>
        fun getBookmarked(subjectKey: String?): List<McqMistakeRow>
        fun getAttempts(questionIds: Collection<String>): Map<String, McqAttempt>
    }

    internal class McqStoreCore(
        private val storage: McqStorage,
    ) {
        fun saveJob(job: McqJob) = synchronized(this) { storage.upsertJob(job) }
        fun getJob(jobId: String) = synchronized(this) { storage.getJob(jobId) }
        fun listJobs() = synchronized(this) { storage.listJobs() }
        fun getQuestionCountByJob() = synchronized(this) { storage.getQuestionCountByJob() }
        fun saveChunkQuestionsAndProgress(job: McqJob, chunkIndex: Int, questions: List<McqQuestion>) =
            synchronized(this) {
                storage.insertQuestionsAndCompleteChunk(
                    job.copy(completedChunks = maxOf(job.completedChunks, chunkIndex + 1)),
                    chunkIndex,
                    questions,
                )
            }
        fun deleteJob(jobId: String) = synchronized(this) { storage.deleteJob(jobId) }
        fun getQuestions(jobId: String) = synchronized(this) { storage.getQuestions(jobId) }
        fun recordAnswer(questionId: String, selectedIndex: Int, reviewMistakes: Boolean) =
            synchronized(this) { storage.recordAnswer(questionId, selectedIndex, reviewMistakes) }
        fun setBookmarked(questionId: String, bookmarked: Boolean) =
            synchronized(this) { storage.setBookmarked(questionId, bookmarked) }
        fun getMistakes(subjectKey: String?) = synchronized(this) { storage.getMistakes(subjectKey) }
        fun getBookmarked(subjectKey: String?) = synchronized(this) { storage.getBookmarked(subjectKey) }
        fun getAttempts(questionIds: Collection<String>) =
            synchronized(this) { storage.getAttempts(questionIds) }
    }

    private class SqliteMcqStorage(context: Context, dbFile: File) :
        SQLiteOpenHelper(context.applicationContext, dbFile.absolutePath, null, DB_VERSION),
        McqStorage {

        override fun onCreate(db: SQLiteDatabase) = createSchema(db)

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS mcq_attempts")
            db.execSQL("DROP TABLE IF EXISTS mcq_questions")
            db.execSQL("DROP TABLE IF EXISTS mcq_jobs")
            createSchema(db)
        }

        private fun createSchema(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS mcq_jobs (job_id TEXT PRIMARY KEY,title TEXT,subject_key TEXT,mode TEXT,status TEXT,sources_json TEXT,chunks_json TEXT,completed_chunks INTEGER,total_chunks INTEGER,language TEXT,last_error TEXT,created_at INTEGER,updated_at INTEGER)")
            db.execSQL("CREATE TABLE IF NOT EXISTS mcq_questions (id TEXT PRIMARY KEY,job_id TEXT,subject_key TEXT,chunk_index INTEGER,question TEXT,options_json TEXT,correct_index INTEGER,explanation TEXT,topic TEXT,source_file TEXT,page_number INTEGER,difficulty TEXT,normalized_hash TEXT,created_at INTEGER)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_mcq_questions_job_chunk ON mcq_questions(job_id,chunk_index)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_mcq_questions_subject ON mcq_questions(subject_key)")
            db.execSQL("CREATE TABLE IF NOT EXISTS mcq_attempts (question_id TEXT PRIMARY KEY,subject_key TEXT,times_answered INTEGER,times_wrong INTEGER,last_selected_index INTEGER,is_mistake INTEGER,is_bookmarked INTEGER,updated_at INTEGER)")
        }

        private fun enumStatus(s: String) = runCatching { McqJobStatus.valueOf(s) }.getOrElse { McqJobStatus.FAILED }
        private fun enumMode(s: String) = runCatching { McqMode.valueOf(s) }.getOrElse { McqMode.FULL_OUTLINE }
        private fun enumDifficulty(s: String) = runCatching { McqDifficulty.valueOf(s) }.getOrElse { McqDifficulty.MEDIUM }

        private fun readJob(cursor: android.database.Cursor): McqJob = McqJob(
            cursor.getString(0), cursor.getString(1), cursor.getString(2), enumMode(cursor.getString(3)),
            enumStatus(cursor.getString(4)), cursor.getString(5), cursor.getString(6),
            cursor.getInt(7), cursor.getInt(8), cursor.getString(9),
            cursor.getString(10), cursor.getLong(11), cursor.getLong(12),
        )

        override fun upsertJob(job: McqJob) {
            val cv = jobValues(job)
            writableDatabase.insertWithOnConflict("mcq_jobs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }

        private fun jobValues(job: McqJob) = ContentValues().apply {
            put("job_id", job.jobId); put("title", job.title); put("subject_key", job.subjectKey)
            put("mode", job.mode.name); put("status", job.status.name); put("sources_json", job.sourcesJson)
            put("chunks_json", job.chunksJson); put("completed_chunks", job.completedChunks)
            put("total_chunks", job.totalChunks); put("language", job.language)
            put("last_error", job.lastError); put("created_at", job.createdAt); put("updated_at", job.updatedAt)
        }

        override fun getJob(jobId: String): McqJob? =
            readableDatabase.rawQuery("SELECT job_id,title,subject_key,mode,status,sources_json,chunks_json,completed_chunks,total_chunks,language,last_error,created_at,updated_at FROM mcq_jobs WHERE job_id=?", arrayOf(jobId)).use {
                if (it.moveToFirst()) readJob(it) else null
            }

        override fun listJobs(): List<McqJob> =
            readableDatabase.rawQuery("SELECT job_id,title,subject_key,mode,status,sources_json,chunks_json,completed_chunks,total_chunks,language,last_error,created_at,updated_at FROM mcq_jobs ORDER BY updated_at DESC", null).use {
                buildList { while (it.moveToNext()) add(readJob(it)) }
            }

        override fun getQuestionCountByJob(): Map<String, Int> =
            readableDatabase.rawQuery("SELECT job_id, COUNT(*) FROM mcq_questions GROUP BY job_id", null).use { c ->
                buildMap { while (c.moveToNext()) put(c.getString(0), c.getInt(1)) }
            }

        override fun insertQuestionsAndCompleteChunk(job: McqJob, chunkIndex: Int, questions: List<McqQuestion>) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.insertWithOnConflict("mcq_jobs", null, jobValues(job.copy(updatedAt = System.currentTimeMillis(), status = job.status)), SQLiteDatabase.CONFLICT_REPLACE)
                for (q in questions) {
                    val cv = ContentValues().apply {
                        put("id", q.id); put("job_id", q.jobId); put("subject_key", q.subjectKey)
                        put("chunk_index", q.chunkIndex); put("question", q.question)
                        put("options_json", org.json.JSONArray(q.options).toString()); put("correct_index", q.correctIndex)
                        put("explanation", q.explanation); put("topic", q.topic); put("source_file", q.sourceFile)
                        put("page_number", q.pageNumber); put("difficulty", q.difficulty.name)
                        put("normalized_hash", q.normalizedHash); put("created_at", q.createdAt)
                    }
                    db.insertWithOnConflict("mcq_questions", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        override fun deleteJob(jobId: String) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.execSQL(
                    "DELETE FROM mcq_attempts WHERE question_id IN (SELECT id FROM mcq_questions WHERE job_id=?)",
                    arrayOf(jobId),
                )
                db.delete("mcq_questions", "job_id=?", arrayOf(jobId))
                db.delete("mcq_jobs", "job_id=?", arrayOf(jobId))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }

        private fun readQuestion(c: android.database.Cursor): McqQuestion {
            val arr = runCatching { org.json.JSONArray(c.getString(5)) }.getOrElse { org.json.JSONArray() }
            val options = (0 until arr.length()).map { arr.optString(it) }
            return McqQuestion(c.getString(0), c.getString(1), c.getString(2), c.getInt(3), c.getString(4),
                options, c.getInt(6), c.getString(7), c.getString(8), c.getString(9), c.getInt(10),
                enumDifficulty(c.getString(11)), c.getString(12), c.getLong(13))
        }

        override fun getQuestions(jobId: String): List<McqQuestion> =
            readableDatabase.rawQuery("SELECT id,job_id,subject_key,chunk_index,question,options_json,correct_index,explanation,topic,source_file,page_number,difficulty,normalized_hash,created_at FROM mcq_questions WHERE job_id=? ORDER BY chunk_index,created_at", arrayOf(jobId)).use {
                buildList { while (it.moveToNext()) add(readQuestion(it)) }
            }

        override fun recordAnswer(questionId: String, selectedIndex: Int, reviewMistakes: Boolean) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.rawQuery("SELECT subject_key,is_mistake,is_bookmarked,times_answered,times_wrong FROM mcq_attempts WHERE question_id=?", arrayOf(questionId)).use { c ->
                    val found = c.moveToFirst()
                    var questionExists = false
                    var correctIndex = -1
                    var subjectFromQuestion = ""
                    db.rawQuery("SELECT subject_key,correct_index FROM mcq_questions WHERE id=?", arrayOf(questionId)).use { q ->
                        questionExists = q.moveToFirst()
                        if (questionExists) {
                            subjectFromQuestion = q.getString(0)
                            correctIndex = q.getInt(1)
                        }
                    }
                    if (!questionExists) return
                    val subject = if (found) c.getString(0) else subjectFromQuestion
                    val oldWrong = if (found) c.getInt(4) else 0
                    val oldAnswered = if (found) c.getInt(3) else 0
                    val oldMistake = if (found) c.getInt(1) == 1 else false
                    val oldBookmark = if (found) c.getInt(2) == 1 else false
                    run {
                        val wrong = selectedIndex != correctIndex
                        val mistake = if (wrong) true else if (reviewMistakes) false else oldMistake
                        val cv = ContentValues().apply {
                            put("question_id", questionId); put("subject_key", subject)
                            put("times_answered", oldAnswered + 1); put("times_wrong", oldWrong + if (wrong) 1 else 0)
                            put("last_selected_index", selectedIndex); put("is_mistake", if (mistake) 1 else 0)
                            put("is_bookmarked", if (oldBookmark) 1 else 0); put("updated_at", System.currentTimeMillis())
                        }
                        db.insertWithOnConflict("mcq_attempts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }

        override fun setBookmarked(questionId: String, bookmarked: Boolean) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val exists = db.rawQuery("SELECT 1 FROM mcq_questions WHERE id=?", arrayOf(questionId)).use { it.moveToFirst() }
                if (!exists) return
                db.rawQuery("SELECT subject_key,times_answered,times_wrong,last_selected_index,is_mistake FROM mcq_attempts WHERE question_id=?", arrayOf(questionId)).use { c ->
                    val found = c.moveToFirst()
                    val subject = if (found) c.getString(0) else db.rawQuery("SELECT subject_key FROM mcq_questions WHERE id=?", arrayOf(questionId)).use { q -> if (q.moveToFirst()) q.getString(0) else "" }
                    val cv = ContentValues().apply {
                        put("question_id", questionId); put("subject_key", subject)
                        put("times_answered", if (found) c.getInt(1) else 0)
                        put("times_wrong", if (found) c.getInt(2) else 0)
                        put("last_selected_index", if (found && !c.isNull(3)) c.getInt(3) else null)
                        put("is_mistake", if (found && c.getInt(4) == 1) 1 else 0)
                        put("is_bookmarked", if (bookmarked) 1 else 0)
                        put("updated_at", System.currentTimeMillis())
                    }
                    db.insertWithOnConflict("mcq_attempts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }

        private fun readMistakeRows(db: SQLiteDatabase, where: String, args: Array<String>): List<McqMistakeRow> {
            val sql = "SELECT q.id,q.job_id,q.subject_key,q.chunk_index,q.question,q.options_json,q.correct_index,q.explanation,q.topic,q.source_file,q.page_number,q.difficulty,q.normalized_hash,q.created_at,a.question_id,a.subject_key,a.times_answered,a.times_wrong,a.last_selected_index,a.is_mistake,a.is_bookmarked,a.updated_at FROM mcq_questions q JOIN mcq_attempts a ON a.question_id=q.id WHERE $where ORDER BY a.updated_at DESC"
            return db.rawQuery(sql, args).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val arr = org.json.JSONArray(c.getString(5)); val options = (0 until arr.length()).map { arr.optString(it) }
                        val q = McqQuestion(c.getString(0), c.getString(1), c.getString(2), c.getInt(3), c.getString(4), options,
                            c.getInt(6), c.getString(7), c.getString(8), c.getString(9), c.getInt(10), enumDifficulty(c.getString(11)), c.getString(12), c.getLong(13))
                        val attempt = McqAttempt(c.getString(14), c.getString(15), c.getInt(16), c.getInt(17),
                            if (c.isNull(18)) null else c.getInt(18), c.getInt(19) == 1, c.getInt(20) == 1, c.getLong(21))
                        add(McqMistakeRow(q, attempt))
                    }
                }
            }
        }

        override fun getMistakes(subjectKey: String?): List<McqMistakeRow> {
            val db = readableDatabase
            return if (subjectKey == null) readMistakeRows(db, "a.is_mistake=1", emptyArray())
            else readMistakeRows(db, "a.is_mistake=1 AND q.subject_key=?", arrayOf(subjectKey))
        }

        override fun getBookmarked(subjectKey: String?): List<McqMistakeRow> {
            val db = readableDatabase
            return if (subjectKey == null) readMistakeRows(db, "a.is_bookmarked=1", emptyArray())
            else readMistakeRows(db, "a.is_bookmarked=1 AND q.subject_key=?", arrayOf(subjectKey))
        }

        override fun getAttempts(questionIds: Collection<String>): Map<String, McqAttempt> {
            if (questionIds.isEmpty()) return emptyMap()
            val result = LinkedHashMap<String, McqAttempt>()
            val db = readableDatabase
            for (batch in questionIds.distinct().chunked(450)) {
                val placeholders = batch.joinToString(",") { "?" }
                db.rawQuery("SELECT question_id,subject_key,times_answered,times_wrong,last_selected_index,is_mistake,is_bookmarked,updated_at FROM mcq_attempts WHERE question_id IN ($placeholders)", batch.toTypedArray()).use { c ->
                    while (c.moveToNext()) result[c.getString(0)] = McqAttempt(c.getString(0), c.getString(1), c.getInt(2), c.getInt(3),
                        if (c.isNull(4)) null else c.getInt(4), c.getInt(5) == 1, c.getInt(6) == 1, c.getLong(7))
                }
            }
            return result
        }
    }

    companion object {
        private const val DB_VERSION = 1
        @Volatile private var instance: McqStore? = null

        fun get(context: Context): McqStore =
            instance ?: synchronized(this) {
                instance ?: run {
                    val dir = File(context.applicationContext.filesDir, "study_mcq").apply { mkdirs() }
                    val dbFile = File(dir, "mcq_bank.db")
                    val storage = SqliteMcqStorage(context.applicationContext, dbFile)
                    McqStore(McqStoreCore(storage)).also { instance = it }
                }
            }

        internal fun coreForTest(storage: McqStorage): McqStore = McqStore(McqStoreCore(storage))

        /**
         * Crash-recovery guard: if a persisted job is marked [McqJobStatus.RUNNING] while no
         * background job is active in [AiStudyJobManager], surface it as [McqJobStatus.PAUSED]
         * so the user can resume cleanly without ever getting stuck.
         */
        fun effectiveStatus(
            job: McqJob,
            isJobManagerRunning: Boolean = AiStudyJobManager.isRunning,
        ): McqJobStatus =
            if (job.status == McqJobStatus.RUNNING && !isJobManagerRunning) McqJobStatus.PAUSED else job.status
    }
}
