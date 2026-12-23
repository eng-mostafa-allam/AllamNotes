package com.xnotes.platform

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/**
 * Per-page persistent Markdown extraction cache stored strictly inside
 * `context.filesDir/ai_cache/md_cache.db` (completely isolated from the SAF Workspace so
 * Explorer and Google Drive Sync never see cache artifacts).
 *
 * Features:
 * - Automatic invalidation when `(fileSize, fileMtime)` changes.
 * - Page-by-page persistence enabling instant **Resume** after cancel or network drops.
 * - LRU eviction capped at ~50 MB.
 * - Shared by both Markdown Export (Idea 5) and Summary / Mind Map generation (Idea 6).
 */
class AiMarkdownCache private constructor(
    private val cacheRootDir: File,
    private val storage: SqliteCacheStorage,
) {
    private val core = AiMarkdownCacheCore(storage, maxBytes = MAX_CACHE_BYTES)
    private val mapCheckpointLock = Any()

    fun exportsDir(): File = File(cacheRootDir, "exports").apply { mkdirs() }

    fun prepareOrResumeDoc(
        docKey: String,
        mode: String,
        fileSize: Long,
        fileMtime: Long,
        outlineJson: String,
        totalPages: Int,
        excludeLocalFallback: Boolean = false,
    ): Map<Int, CachedPage> = core.prepareOrResumeDoc(
        docKey, mode, fileSize, fileMtime, outlineJson, totalPages, excludeLocalFallback,
    )

    fun countValidCachedPages(
        docKey: String,
        mode: String,
        fileSize: Long,
        fileMtime: Long,
        excludeLocalFallback: Boolean = false,
        pageRange0Based: IntRange? = null,
    ): Pair<Int, Int> = core.countValidCachedPages(
        docKey, mode, fileSize, fileMtime, excludeLocalFallback, pageRange0Based,
    )

    fun getCompleteDoc(
        docKey: String,
        mode: String,
        fileSize: Long,
        fileMtime: Long,
        excludeLocalFallback: Boolean = false,
    ): Pair<CachedDocMeta, List<CachedPage>>? = core.getCompleteDoc(
        docKey, mode, fileSize, fileMtime, excludeLocalFallback,
    )

    fun savePage(
        docKey: String,
        mode: String,
        pageIndex: Int,
        pageHash: String,
        markdownText: String,
        sourceKind: String,
    ) = core.savePage(docKey, mode, pageIndex, pageHash, markdownText, sourceKind)

    fun finishDoc(docKey: String, mode: String, outlineJson: String? = null, totalPages: Int? = null) {
        synchronized(mapCheckpointLock) {
            core.finishDoc(docKey, mode, outlineJson, totalPages)
            core.enforceSizeLimit()
        }
    }

    /** Loads unexpired Map-Reduce chunk checkpoints for [checkpointKey] (Item 30). */
    fun getMapCheckpoints(checkpointKey: String, totalChunks: Int): Map<Int, String> =
        synchronized(mapCheckpointLock) {
            core.getMapCheckpoints(checkpointKey, totalChunks)
        }

    /** Persists one completed Map-Reduce chunk output so interrupted runs resume cleanly (Item 30). */
    fun saveMapCheckpoint(checkpointKey: String, chunkIndex: Int, totalChunks: Int, condensedText: String) {
        synchronized(mapCheckpointLock) {
            core.saveMapCheckpoint(checkpointKey, chunkIndex, totalChunks, condensedText)
            core.enforceSizeLimit(protectedCheckpointKey = checkpointKey)
        }
    }

    fun deleteMapCheckpoints(checkpointKey: String) =
        synchronized(mapCheckpointLock) {
            core.deleteMapCheckpoints(checkpointKey)
        }

    fun stats(): CacheStats {
        val dbStats = core.stats()
        val dbBytes = File(cacheRootDir, DB_FILE_NAME).takeIf { it.exists() }?.length() ?: 0L
        val exportsBytes = exportsDir().listFiles()?.sumOf { it.length() } ?: 0L
        val diskBytes = (dbBytes + exportsBytes).coerceAtLeast(dbStats.totalBytes)
        return dbStats.copy(totalBytes = diskBytes)
    }

    fun clearAll() {
        core.clearAll()
        runCatching {
            exportsDir().listFiles()?.forEach { it.deleteRecursively() }
        }
        runCatching { storage.vacuum() }
    }

    data class CachedDocMeta(
        val docKey: String,
        val mode: String,
        val fileSize: Long,
        val fileMtime: Long,
        val outlineJson: String,
        val totalPages: Int,
        val updatedAt: Long,
    )

    data class CachedPage(
        val pageIndex: Int,
        val pageHash: String,
        val markdownText: String,
        val sourceKind: String,
        val updatedAt: Long,
    )

    data class CacheStats(
        val docCount: Int,
        val pageCount: Int,
        val totalBytes: Long,
    )

    data class MapCheckpoint(
        val checkpointKey: String,
        val chunkIndex: Int,
        val totalChunks: Int,
        val condensedText: String,
        val updatedAt: Long,
    )

    /** Pure storage abstraction so [AiMarkdownCacheCore] is 100% unit-testable on JVM. */
    internal interface CacheStorage {
        fun getDoc(docKey: String, mode: String): CachedDocMeta?
        fun upsertDoc(meta: CachedDocMeta)
        fun deleteDoc(docKey: String, mode: String)
        fun getPages(docKey: String, mode: String): List<CachedPage>
        fun countPages(docKey: String, mode: String): Int
        fun upsertPage(docKey: String, mode: String, page: CachedPage)
        fun listDocsOldestFirst(): List<CachedDocMeta>
        fun totalApproxBytes(): Long
        fun counts(): Pair<Int, Int>
        fun clearAll()

        // Item 30: Map-Reduce chunk checkpoints (default no-ops keep older test fakes source-compatible)
        fun getMapCheckpoints(checkpointKey: String): List<MapCheckpoint> = emptyList()
        fun upsertMapCheckpoint(checkpoint: MapCheckpoint) {}
        fun deleteMapCheckpoints(checkpointKey: String) {}
        fun deleteExpiredMapCheckpoints(cutoffTimestampMs: Long) {}
        fun listMapCheckpointKeysOldestFirst(): List<String> = emptyList()
    }

    internal class AiMarkdownCacheCore(
        private val storage: CacheStorage,
        private val maxBytes: Long = MAX_CACHE_BYTES,
        private val checkpointTtlMs: Long = MAP_CHECKPOINT_TTL_MS,
        private val nowProvider: () -> Long = { System.currentTimeMillis() },
    ) {
        private val checkpointLock = Any()

        private fun isValidFileMeta(fileSize: Long, fileMtime: Long): Boolean =
            fileSize > 0L && fileMtime > 0L

        fun prepareOrResumeDoc(
            docKey: String,
            mode: String,
            fileSize: Long,
            fileMtime: Long,
            outlineJson: String,
            totalPages: Int,
            excludeLocalFallback: Boolean = false,
        ): Map<Int, CachedPage> {
            val now = nowProvider()
            val existing = storage.getDoc(docKey, mode)
            // Item 20: Never trust cache matches when a SAF provider returned 0/unknown size or mtime.
            if (!isValidFileMeta(fileSize, fileMtime)) {
                if (existing != null) storage.deleteDoc(docKey, mode)
                return emptyMap()
            }
            if (existing != null && existing.fileSize == fileSize && existing.fileMtime == fileMtime) {
                storage.upsertDoc(
                    existing.copy(
                        outlineJson = outlineJson.ifBlank { existing.outlineJson },
                        totalPages = if (totalPages > 0) totalPages else existing.totalPages,
                        updatedAt = now,
                    ),
                )
                val pages = storage.getPages(docKey, mode)
                return if (excludeLocalFallback) {
                    pages.filter { it.sourceKind != SOURCE_LOCAL_FALLBACK }.associateBy { it.pageIndex }
                } else {
                    pages.associateBy { it.pageIndex }
                }
            }
            if (existing != null) {
                storage.deleteDoc(docKey, mode)
            }
            storage.upsertDoc(
                CachedDocMeta(
                    docKey = docKey,
                    mode = mode,
                    fileSize = fileSize,
                    fileMtime = fileMtime,
                    outlineJson = outlineJson,
                    totalPages = totalPages,
                    updatedAt = now,
                ),
            )
            return emptyMap()
        }

        fun countValidCachedPages(
            docKey: String,
            mode: String,
            fileSize: Long,
            fileMtime: Long,
            excludeLocalFallback: Boolean = false,
            pageRange0Based: IntRange? = null,
        ): Pair<Int, Int> {
            if (!isValidFileMeta(fileSize, fileMtime)) return 0 to 0
            val existing = storage.getDoc(docKey, mode) ?: return 0 to 0
            if (existing.fileSize != fileSize || existing.fileMtime != fileMtime) return 0 to 0
            if (!excludeLocalFallback && pageRange0Based == null) {
                return storage.countPages(docKey, mode) to existing.totalPages
            }
            val pages = storage.getPages(docKey, mode)
            val validCount = pages.count { p ->
                (!excludeLocalFallback || p.sourceKind != SOURCE_LOCAL_FALLBACK) &&
                    (pageRange0Based == null || p.pageIndex in pageRange0Based)
            }
            val expectedTotal = if (pageRange0Based != null && existing.totalPages > 0) {
                val clampedStart = pageRange0Based.first.coerceIn(0, existing.totalPages - 1)
                val clampedEnd = pageRange0Based.last.coerceIn(clampedStart, existing.totalPages - 1)
                (clampedEnd - clampedStart + 1).coerceAtLeast(0)
            } else {
                existing.totalPages
            }
            return validCount to expectedTotal
        }

        fun getCompleteDoc(
            docKey: String,
            mode: String,
            fileSize: Long,
            fileMtime: Long,
            excludeLocalFallback: Boolean = false,
        ): Pair<CachedDocMeta, List<CachedPage>>? {
            if (!isValidFileMeta(fileSize, fileMtime)) return null
            val existing = storage.getDoc(docKey, mode) ?: return null
            if (existing.fileSize != fileSize || existing.fileMtime != fileMtime) return null
            if (existing.totalPages <= 0) return null
            val pages = storage.getPages(docKey, mode).sortedBy { it.pageIndex }
            if (excludeLocalFallback && pages.any { it.sourceKind == SOURCE_LOCAL_FALLBACK }) return null
            if (pages.size < existing.totalPages) return null
            // Verify contiguous coverage of 0 until totalPages
            val indices = pages.mapTo(HashSet()) { it.pageIndex }
            for (i in 0 until existing.totalPages) {
                if (i !in indices) return null
            }
            storage.upsertDoc(existing.copy(updatedAt = nowProvider()))
            return existing to pages
        }

        fun savePage(
            docKey: String,
            mode: String,
            pageIndex: Int,
            pageHash: String,
            markdownText: String,
            sourceKind: String,
        ) {
            storage.upsertPage(
                docKey,
                mode,
                CachedPage(
                    pageIndex = pageIndex,
                    pageHash = pageHash,
                    markdownText = markdownText,
                    sourceKind = sourceKind,
                    updatedAt = nowProvider(),
                ),
            )
        }

        fun finishDoc(docKey: String, mode: String, outlineJson: String? = null, totalPages: Int? = null) {
            val existing = storage.getDoc(docKey, mode) ?: return
            storage.upsertDoc(
                existing.copy(
                    outlineJson = outlineJson ?: existing.outlineJson,
                    totalPages = totalPages ?: existing.totalPages,
                    updatedAt = nowProvider(),
                ),
            )
        }

        fun getMapCheckpoints(checkpointKey: String, totalChunks: Int): Map<Int, String> = synchronized(checkpointLock) {
            val now = nowProvider()
            val cutoff = now - checkpointTtlMs
            storage.deleteExpiredMapCheckpoints(cutoff)
            val rows = storage.getMapCheckpoints(checkpointKey)
            if (rows.isEmpty()) return@synchronized emptyMap()
            val out = LinkedHashMap<Int, String>(rows.size)
            for (r in rows) {
                if (r.totalChunks == totalChunks && r.updatedAt >= cutoff && r.condensedText.isNotBlank()) {
                    out[r.chunkIndex] = r.condensedText
                }
            }
            out
        }

        fun saveMapCheckpoint(checkpointKey: String, chunkIndex: Int, totalChunks: Int, condensedText: String) {
            if (condensedText.isBlank()) return
            synchronized(checkpointLock) {
                storage.upsertMapCheckpoint(
                    MapCheckpoint(
                        checkpointKey = checkpointKey,
                        chunkIndex = chunkIndex,
                        totalChunks = totalChunks,
                        condensedText = condensedText,
                        updatedAt = nowProvider(),
                    ),
                )
            }
        }

        fun deleteMapCheckpoints(checkpointKey: String) {
            synchronized(checkpointLock) {
                storage.deleteMapCheckpoints(checkpointKey)
            }
        }

        fun enforceSizeLimit(protectedCheckpointKey: String? = null) {
            synchronized(checkpointLock) {
                storage.deleteExpiredMapCheckpoints(nowProvider() - checkpointTtlMs)
                if (storage.totalApproxBytes() <= maxBytes) return
                // Evict oldest Map-Reduce checkpoints first (skipping active protectedCheckpointKey), then oldest extracted docs
                for (cpKey in storage.listMapCheckpointKeysOldestFirst()) {
                    if (cpKey == protectedCheckpointKey) continue
                    if (storage.totalApproxBytes() <= maxBytes) break
                    storage.deleteMapCheckpoints(cpKey)
                }
                if (storage.totalApproxBytes() <= maxBytes) return
                val ordered = storage.listDocsOldestFirst()
                for (doc in ordered) {
                    if (storage.totalApproxBytes() <= maxBytes) break
                    storage.deleteDoc(doc.docKey, doc.mode)
                }
            }
        }

        fun stats(): CacheStats {
            val (docs, pages) = storage.counts()
            return CacheStats(docCount = docs, pageCount = pages, totalBytes = storage.totalApproxBytes())
        }

        fun clearAll() = storage.clearAll()
    }

    private class SqliteCacheStorage(
        context: Context,
        dbFile: File,
    ) : SQLiteOpenHelper(context.applicationContext, dbFile.absolutePath, null, DB_VERSION), CacheStorage {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS docs (
                    doc_key TEXT NOT NULL,
                    mode TEXT NOT NULL,
                    file_size INTEGER NOT NULL,
                    file_mtime INTEGER NOT NULL,
                    outline_json TEXT NOT NULL DEFAULT '',
                    total_pages INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (doc_key, mode)
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_docs_updated ON docs(updated_at)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS pages (
                    doc_key TEXT NOT NULL,
                    mode TEXT NOT NULL,
                    page_index INTEGER NOT NULL,
                    page_hash TEXT NOT NULL DEFAULT '',
                    markdown_text TEXT NOT NULL DEFAULT '',
                    source_kind TEXT NOT NULL DEFAULT 'local',
                    updated_at INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (doc_key, mode, page_index)
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_pages_doc_mode ON pages(doc_key, mode)")

            createMapCheckpointsTable(db)
        }

        private fun createMapCheckpointsTable(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS ai_map_checkpoints (
                    checkpoint_key TEXT NOT NULL,
                    chunk_index INTEGER NOT NULL,
                    total_chunks INTEGER NOT NULL,
                    condensed_text TEXT NOT NULL DEFAULT '',
                    updated_at INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (checkpoint_key, chunk_index)
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_map_cp_updated ON ai_map_checkpoints(updated_at)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // Non-destructive upgrade from v1 -> v2: keep existing docs/pages cache intact.
            if (oldVersion < 2) {
                createMapCheckpointsTable(db)
            }
        }

        override fun getDoc(docKey: String, mode: String): CachedDocMeta? {
            readableDatabase.query(
                "docs",
                null,
                "doc_key = ? AND mode = ?",
                arrayOf(docKey, mode),
                null, null, null,
            ).use { c ->
                if (!c.moveToFirst()) return null
                return CachedDocMeta(
                    docKey = c.getString(c.getColumnIndexOrThrow("doc_key")),
                    mode = c.getString(c.getColumnIndexOrThrow("mode")),
                    fileSize = c.getLong(c.getColumnIndexOrThrow("file_size")),
                    fileMtime = c.getLong(c.getColumnIndexOrThrow("file_mtime")),
                    outlineJson = c.getString(c.getColumnIndexOrThrow("outline_json")),
                    totalPages = c.getInt(c.getColumnIndexOrThrow("total_pages")),
                    updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
                )
            }
        }

        override fun upsertDoc(meta: CachedDocMeta) {
            val cv = ContentValues().apply {
                put("doc_key", meta.docKey)
                put("mode", meta.mode)
                put("file_size", meta.fileSize)
                put("file_mtime", meta.fileMtime)
                put("outline_json", meta.outlineJson)
                put("total_pages", meta.totalPages)
                put("updated_at", meta.updatedAt)
            }
            writableDatabase.insertWithOnConflict("docs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }

        override fun deleteDoc(docKey: String, mode: String) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete("pages", "doc_key = ? AND mode = ?", arrayOf(docKey, mode))
                db.delete("docs", "doc_key = ? AND mode = ?", arrayOf(docKey, mode))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        override fun getPages(docKey: String, mode: String): List<CachedPage> {
            val out = ArrayList<CachedPage>()
            readableDatabase.query(
                "pages",
                null,
                "doc_key = ? AND mode = ?",
                arrayOf(docKey, mode),
                null, null, "page_index ASC",
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        CachedPage(
                            pageIndex = c.getInt(c.getColumnIndexOrThrow("page_index")),
                            pageHash = c.getString(c.getColumnIndexOrThrow("page_hash")),
                            markdownText = c.getString(c.getColumnIndexOrThrow("markdown_text")),
                            sourceKind = c.getString(c.getColumnIndexOrThrow("source_kind")),
                            updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
                        ),
                    )
                }
            }
            return out
        }

        override fun countPages(docKey: String, mode: String): Int {
            readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM pages WHERE doc_key = ? AND mode = ?",
                arrayOf(docKey, mode),
            ).use { c ->
                return if (c.moveToFirst()) c.getInt(0) else 0
            }
        }

        override fun upsertPage(docKey: String, mode: String, page: CachedPage) {
            val cv = ContentValues().apply {
                put("doc_key", docKey)
                put("mode", mode)
                put("page_index", page.pageIndex)
                put("page_hash", page.pageHash)
                put("markdown_text", page.markdownText)
                put("source_kind", page.sourceKind)
                put("updated_at", page.updatedAt)
            }
            writableDatabase.insertWithOnConflict("pages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }

        override fun listDocsOldestFirst(): List<CachedDocMeta> {
            val out = ArrayList<CachedDocMeta>()
            readableDatabase.query("docs", null, null, null, null, null, "updated_at ASC").use { c ->
                while (c.moveToNext()) {
                    out.add(
                        CachedDocMeta(
                            docKey = c.getString(c.getColumnIndexOrThrow("doc_key")),
                            mode = c.getString(c.getColumnIndexOrThrow("mode")),
                            fileSize = c.getLong(c.getColumnIndexOrThrow("file_size")),
                            fileMtime = c.getLong(c.getColumnIndexOrThrow("file_mtime")),
                            outlineJson = c.getString(c.getColumnIndexOrThrow("outline_json")),
                            totalPages = c.getInt(c.getColumnIndexOrThrow("total_pages")),
                            updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
                        ),
                    )
                }
            }
            return out
        }

        override fun totalApproxBytes(): Long {
            var total = 0L
            readableDatabase.rawQuery("SELECT COALESCE(SUM(LENGTH(CAST(markdown_text AS BLOB))), 0) FROM pages", null).use { c ->
                if (c.moveToFirst()) total += c.getLong(0)
            }
            readableDatabase.rawQuery("SELECT COALESCE(SUM(LENGTH(CAST(outline_json AS BLOB))), 0) FROM docs", null).use { c ->
                if (c.moveToFirst()) total += c.getLong(0)
            }
            readableDatabase.rawQuery("SELECT COALESCE(SUM(LENGTH(CAST(condensed_text AS BLOB))), 0) FROM ai_map_checkpoints", null).use { c ->
                if (c.moveToFirst()) total += c.getLong(0)
            }
            return total
        }

        override fun counts(): Pair<Int, Int> {
            var d = 0
            var p = 0
            readableDatabase.rawQuery("SELECT COUNT(*) FROM docs", null).use { c ->
                if (c.moveToFirst()) d = c.getInt(0)
            }
            readableDatabase.rawQuery("SELECT COUNT(*) FROM pages", null).use { c ->
                if (c.moveToFirst()) p = c.getInt(0)
            }
            return d to p
        }

        override fun clearAll() {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete("ai_map_checkpoints", null, null)
                db.delete("pages", null, null)
                db.delete("docs", null, null)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        override fun getMapCheckpoints(checkpointKey: String): List<MapCheckpoint> {
            val out = ArrayList<MapCheckpoint>()
            readableDatabase.query(
                "ai_map_checkpoints",
                null,
                "checkpoint_key = ?",
                arrayOf(checkpointKey),
                null, null, "chunk_index ASC",
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        MapCheckpoint(
                            checkpointKey = c.getString(c.getColumnIndexOrThrow("checkpoint_key")),
                            chunkIndex = c.getInt(c.getColumnIndexOrThrow("chunk_index")),
                            totalChunks = c.getInt(c.getColumnIndexOrThrow("total_chunks")),
                            condensedText = c.getString(c.getColumnIndexOrThrow("condensed_text")),
                            updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
                        ),
                    )
                }
            }
            return out
        }

        override fun upsertMapCheckpoint(checkpoint: MapCheckpoint) {
            val cv = ContentValues().apply {
                put("checkpoint_key", checkpoint.checkpointKey)
                put("chunk_index", checkpoint.chunkIndex)
                put("total_chunks", checkpoint.totalChunks)
                put("condensed_text", checkpoint.condensedText)
                put("updated_at", checkpoint.updatedAt)
            }
            writableDatabase.insertWithOnConflict("ai_map_checkpoints", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }

        override fun deleteMapCheckpoints(checkpointKey: String) {
            writableDatabase.delete("ai_map_checkpoints", "checkpoint_key = ?", arrayOf(checkpointKey))
        }

        override fun deleteExpiredMapCheckpoints(cutoffTimestampMs: Long) {
            writableDatabase.delete("ai_map_checkpoints", "updated_at < ?", arrayOf(cutoffTimestampMs.toString()))
        }

        override fun listMapCheckpointKeysOldestFirst(): List<String> {
            val out = ArrayList<String>()
            readableDatabase.rawQuery(
                "SELECT checkpoint_key FROM ai_map_checkpoints GROUP BY checkpoint_key ORDER BY MIN(updated_at) ASC",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(c.getString(0))
                }
            }
            return out
        }

        fun vacuum() {
            writableDatabase.execSQL("VACUUM")
        }
    }

    companion object {
        private const val DB_FILE_NAME = "md_cache.db"
        private const val DB_VERSION = 2
        const val MAX_CACHE_BYTES = 50L * 1024L * 1024L // ~50 MB LRU cap
        const val MAP_CHECKPOINT_TTL_MS = 7L * 24L * 60L * 60L * 1000L // 7 days TTL
        const val SOURCE_VISION = "vision"
        const val SOURCE_LOCAL = "local"
        const val SOURCE_LOCAL_FALLBACK = "local_fallback"

        /** Builds a deterministic composite checkpoint key for one Map-Reduce level (Item 30). */
        fun buildMapCheckpointKey(
            docFingerprint: String,
            level: Int,
            totalChunks: Int,
            detailLevel: String,
            language: String,
            customFocusHash: String,
        ): String = "$docFingerprint|L$level|N$totalChunks|$detailLevel|$language|$customFocusHash"

        @Volatile
        private var instance: AiMarkdownCache? = null

        fun get(context: Context): AiMarkdownCache =
            instance ?: synchronized(this) {
                instance ?: run {
                    val dir = File(context.applicationContext.filesDir, "ai_cache").apply { mkdirs() }
                    val dbFile = File(dir, DB_FILE_NAME)
                    AiMarkdownCache(dir, SqliteCacheStorage(context.applicationContext, dbFile)).also {
                        instance = it
                    }
                }
            }
    }
}
