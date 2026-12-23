package com.xnotes.platform

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.xnotes.core.util.DocKeys

/**
 * Local SQLite 3-way sync baseline (`Base` snapshot) store for 1-to-1 Workspace <-> Google Drive mirror sync:
 * - [sync_meta]: stores active `scope_key` (`email|rootDriveId|treeUri`) and initialization flag so
 *   switching accounts, Drive roots, or local workspaces triggers a safe Initial Merge instead of false deletes.
 * - [folder_links]: `localFolderId <-> driveFolderId` with local & remote parent IDs and last-synced names.
 * - [file_links]: `localFileId <-> driveFileId` with local & remote parent IDs, clean-PDF MD5 checksums,
 *   modified timestamps, sizes, and last-synced names.
 */
class DriveSyncStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    data class FolderLink(
        val localFolderId: String,
        val treeUri: String,
        val driveFolderId: String,
        val driveParentId: String,
        val folderName: String,
        val isExternalLink: Boolean = false,
        val lastSyncedAt: Long = 0L,
        val driveName: String = folderName,
        val pendingRemoteRename: Boolean = false,
        val localRenamedAt: Long = 0L,
        val localParentId: String = "",
        val pendingRemoteMove: Boolean = false,
    )

    data class FileLink(
        val localFileId: String,
        val treeUri: String,
        val localParentId: String,
        val fileName: String,
        val driveFileId: String,
        val driveParentId: String,
        val localMd5: String,
        val driveMd5: String,
        val localModified: Long,
        val driveModified: Long,
        val localSize: Long,
        val lastSyncedAt: Long,
        val driveName: String = DriveFolderSyncEngine.driveNameForLocal(fileName),
        val pendingRemoteRename: Boolean = false,
        val localRenamedAt: Long = 0L,
        val pendingRemoteMove: Boolean = false,
        val localKind: String = KIND_PDF,
    ) {
        val isCanvas: Boolean get() = localKind.equals(KIND_XCANVAS, ignoreCase = true)
        val isMarkdown: Boolean get() = localKind.equals(KIND_MARKDOWN, ignoreCase = true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE sync_meta (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent(),
        )

        db.execSQL(
            """
            CREATE TABLE folder_links (
                local_folder_id TEXT PRIMARY KEY,
                tree_uri TEXT NOT NULL,
                local_parent_id TEXT NOT NULL DEFAULT '',
                drive_folder_id TEXT NOT NULL,
                drive_parent_id TEXT NOT NULL,
                folder_name TEXT NOT NULL,
                is_external_link INTEGER NOT NULL DEFAULT 0,
                last_synced_at INTEGER NOT NULL DEFAULT 0,
                drive_name TEXT NOT NULL DEFAULT '',
                pending_remote_rename INTEGER NOT NULL DEFAULT 0,
                local_renamed_at INTEGER NOT NULL DEFAULT 0,
                pending_remote_move INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_folder_links_drive ON folder_links(drive_folder_id)")
        db.execSQL("CREATE INDEX idx_folder_links_parent ON folder_links(local_parent_id)")

        db.execSQL(
            """
            CREATE TABLE file_links (
                local_file_id TEXT PRIMARY KEY,
                tree_uri TEXT NOT NULL,
                local_parent_id TEXT NOT NULL,
                file_name TEXT NOT NULL,
                drive_file_id TEXT NOT NULL,
                drive_parent_id TEXT NOT NULL,
                local_md5 TEXT NOT NULL,
                drive_md5 TEXT NOT NULL,
                local_modified INTEGER NOT NULL DEFAULT 0,
                drive_modified INTEGER NOT NULL DEFAULT 0,
                local_size INTEGER NOT NULL DEFAULT 0,
                last_synced_at INTEGER NOT NULL DEFAULT 0,
                drive_name TEXT NOT NULL DEFAULT '',
                pending_remote_rename INTEGER NOT NULL DEFAULT 0,
                local_renamed_at INTEGER NOT NULL DEFAULT 0,
                pending_remote_move INTEGER NOT NULL DEFAULT 0,
                local_kind TEXT NOT NULL DEFAULT 'pdf'
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_file_links_drive ON file_links(drive_file_id)")
        db.execSQL("CREATE INDEX idx_file_links_parent ON file_links(local_parent_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE folder_links ADD COLUMN drive_name TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE folder_links ADD COLUMN pending_remote_rename INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE folder_links ADD COLUMN local_renamed_at INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE folder_links SET drive_name = folder_name WHERE drive_name = ''")

            db.execSQL("ALTER TABLE file_links ADD COLUMN drive_name TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE file_links ADD COLUMN pending_remote_rename INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE file_links ADD COLUMN local_renamed_at INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 3) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS sync_meta (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL("ALTER TABLE folder_links ADD COLUMN local_parent_id TEXT NOT NULL DEFAULT ''")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_folder_links_parent ON folder_links(local_parent_id)")
            // Clear legacy v1/v2 per-folder mappings so the first 3-way 1-to-1 sync runs a safe Initial Merge.
            db.delete("file_links", null, null)
            db.delete("folder_links", null, null)
            db.delete("sync_meta", null, null)
        }
        if (oldVersion < 4) {
            // Non-destructive v4 upgrade: preserves all existing v3 links.
            db.execSQL("ALTER TABLE folder_links ADD COLUMN pending_remote_move INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE file_links ADD COLUMN pending_remote_move INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE file_links ADD COLUMN local_kind TEXT NOT NULL DEFAULT 'pdf'")
            db.execSQL("UPDATE file_links SET local_kind = 'xcanvas' WHERE lower(file_name) LIKE '%.xcanvas'")
        }
    }

    // --- Scope & Metadata ---

    fun getMeta(key: String): String? {
        readableDatabase.query(
            "sync_meta",
            arrayOf("value"),
            "key = ?",
            arrayOf(key),
            null,
            null,
            null,
        ).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun setMeta(key: String, value: String) {
        val cv = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        writableDatabase.insertWithOnConflict("sync_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun isScopeInitialized(scopeKey: String): Boolean =
        getMeta(META_SCOPE_KEY) == scopeKey && getMeta(META_INITIALIZED) == "1"

    fun resetForScope(scopeKey: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("file_links", null, null)
            db.delete("folder_links", null, null)
            db.delete("sync_meta", null, null)
            val cvScope = ContentValues().apply {
                put("key", META_SCOPE_KEY)
                put("value", scopeKey)
            }
            val cvInit = ContentValues().apply {
                put("key", META_INITIALIZED)
                put("value", "0")
            }
            db.insertWithOnConflict("sync_meta", null, cvScope, SQLiteDatabase.CONFLICT_REPLACE)
            db.insertWithOnConflict("sync_meta", null, cvInit, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun markScopeInitialized(scopeKey: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cvScope = ContentValues().apply {
                put("key", META_SCOPE_KEY)
                put("value", scopeKey)
            }
            val cvInit = ContentValues().apply {
                put("key", META_INITIALIZED)
                put("value", "1")
            }
            db.insertWithOnConflict("sync_meta", null, cvScope, SQLiteDatabase.CONFLICT_REPLACE)
            db.insertWithOnConflict("sync_meta", null, cvInit, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // --- Folder Links ---

    fun getAllFolderLinks(): List<FolderLink> {
        val out = ArrayList<FolderLink>()
        readableDatabase.query("folder_links", null, null, null, null, null, null).use { c ->
            while (c.moveToNext()) out.add(readFolderLink(c))
        }
        return out
    }

    fun getFolderLink(localFolderId: String): FolderLink? {
        readableDatabase.query(
            "folder_links",
            null,
            "local_folder_id = ?",
            arrayOf(localFolderId),
            null,
            null,
            null,
        ).use { c ->
            if (!c.moveToFirst()) return null
            return readFolderLink(c)
        }
    }

    fun getFolderLinkByDriveId(driveFolderId: String): FolderLink? {
        readableDatabase.query(
            "folder_links",
            null,
            "drive_folder_id = ?",
            arrayOf(driveFolderId),
            null,
            null,
            null,
        ).use { c ->
            if (!c.moveToFirst()) return null
            return readFolderLink(c)
        }
    }

    fun upsertFolderLink(link: FolderLink) {
        insertFolderLink(writableDatabase, link)
    }

    private fun insertFolderLink(db: SQLiteDatabase, link: FolderLink) {
        val cv = ContentValues().apply {
            put("local_folder_id", link.localFolderId)
            put("tree_uri", link.treeUri)
            put("local_parent_id", link.localParentId)
            put("drive_folder_id", link.driveFolderId)
            put("drive_parent_id", link.driveParentId)
            put("folder_name", link.folderName)
            put("is_external_link", if (link.isExternalLink) 1 else 0)
            put("last_synced_at", link.lastSyncedAt)
            put("drive_name", link.driveName.ifBlank { link.folderName })
            put("pending_remote_rename", if (link.pendingRemoteRename) 1 else 0)
            put("local_renamed_at", link.localRenamedAt)
            put("pending_remote_move", if (link.pendingRemoteMove) 1 else 0)
        }
        db.insertWithOnConflict("folder_links", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteFolderLink(localFolderId: String) {
        writableDatabase.delete("folder_links", "local_folder_id = ?", arrayOf(localFolderId))
    }

    fun deleteFolderLinkByDriveId(driveFolderId: String) {
        writableDatabase.delete("folder_links", "drive_folder_id = ?", arrayOf(driveFolderId))
    }

    // --- File Links ---

    fun getAllFileLinks(): List<FileLink> {
        val out = ArrayList<FileLink>()
        readableDatabase.query("file_links", null, null, null, null, null, null).use { c ->
            while (c.moveToNext()) out.add(readFileLink(c))
        }
        return out
    }

    fun getFileLink(localFileId: String): FileLink? {
        readableDatabase.query(
            "file_links",
            null,
            "local_file_id = ?",
            arrayOf(localFileId),
            null,
            null,
            null,
        ).use { c ->
            if (!c.moveToFirst()) return null
            return readFileLink(c)
        }
    }

    fun getFileLinkByDriveId(driveFileId: String): FileLink? {
        readableDatabase.query(
            "file_links",
            null,
            "drive_file_id = ?",
            arrayOf(driveFileId),
            null,
            null,
            null,
        ).use { c ->
            if (!c.moveToFirst()) return null
            return readFileLink(c)
        }
    }

    fun upsertFileLink(link: FileLink) {
        insertFileLink(writableDatabase, link)
    }

    private fun insertFileLink(db: SQLiteDatabase, link: FileLink) {
        val cv = ContentValues().apply {
            put("local_file_id", link.localFileId)
            put("tree_uri", link.treeUri)
            put("local_parent_id", link.localParentId)
            put("file_name", link.fileName)
            put("drive_file_id", link.driveFileId)
            put("drive_parent_id", link.driveParentId)
            put("local_md5", link.localMd5)
            put("drive_md5", link.driveMd5)
            put("local_modified", link.localModified)
            put("drive_modified", link.driveModified)
            put("local_size", link.localSize)
            put("last_synced_at", link.lastSyncedAt)
            put("drive_name", link.driveName.ifBlank { DriveFolderSyncEngine.driveNameForLocal(link.fileName) })
            put("pending_remote_rename", if (link.pendingRemoteRename) 1 else 0)
            put("local_renamed_at", link.localRenamedAt)
            put("pending_remote_move", if (link.pendingRemoteMove) 1 else 0)
            put("local_kind", link.localKind.ifBlank { KIND_PDF })
        }
        db.insertWithOnConflict("file_links", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteFileLink(localFileId: String) {
        writableDatabase.delete("file_links", "local_file_id = ?", arrayOf(localFileId))
    }

    fun deleteFileLinkByDriveId(driveFileId: String) {
        writableDatabase.delete("file_links", "drive_file_id = ?", arrayOf(driveFileId))
    }

    /** True when any linked subfolder or file lives beneath [localFolderId] in SAF path hierarchy. */
    fun hasLinkedDescendants(localFolderId: String): Boolean {
        val prefix = "$localFolderId/"
        val prefixLen = prefix.length.toString()
        readableDatabase.rawQuery(
            "SELECT 1 FROM folder_links WHERE local_parent_id = ? OR substr(local_folder_id, 1, ?) = ? OR substr(local_parent_id, 1, ?) = ? LIMIT 1",
            arrayOf(localFolderId, prefixLen, prefix, prefixLen, prefix),
        ).use { if (it.moveToFirst()) return true }
        readableDatabase.rawQuery(
            "SELECT 1 FROM file_links WHERE local_parent_id = ? OR substr(local_file_id, 1, ?) = ? OR substr(local_parent_id, 1, ?) = ? LIMIT 1",
            arrayOf(localFolderId, prefixLen, prefix, prefixLen, prefix),
        ).use { return it.moveToFirst() }
    }

    /**
     * Updates a linked file's `localFileId` and `fileName` atomically after a local SAF rename.
     * Preserves `driveName` when [markPendingRemote] is true so 3-way sync detects the rename cleanly.
     */
    fun renameFileLink(
        oldLocalFileId: String,
        newLocalFileId: String,
        newFileName: String,
        renamedAt: Long,
        markPendingRemote: Boolean = true,
        newDriveName: String? = null,
        newDriveModified: Long? = null,
        newLocalParentId: String? = null,
        markPendingRemoteMove: Boolean? = null,
    ): FileLink? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = queryFileLink(db, oldLocalFileId) ?: return null
            val nextPendingMove = markPendingRemoteMove ?: existing.pendingRemoteMove
            val updated = existing.copy(
                localFileId = newLocalFileId,
                localParentId = newLocalParentId ?: existing.localParentId,
                fileName = newFileName,
                driveName = newDriveName ?: existing.driveName,
                driveModified = newDriveModified ?: existing.driveModified,
                pendingRemoteRename = markPendingRemote,
                pendingRemoteMove = nextPendingMove,
                localRenamedAt = if (markPendingRemote || nextPendingMove) renamedAt else 0L,
            )
            if (oldLocalFileId != newLocalFileId) {
                db.delete("file_links", "local_file_id = ?", arrayOf(oldLocalFileId))
            }
            insertFileLink(db, updated)
            db.setTransactionSuccessful()
            return updated
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Updates a linked file's `localFileId`, `localParentId`, and `fileName` atomically after a local
     * SAF move (including AI Auto-Organize), setting `pendingRemoteMove = true` and preserving
     * `driveParentId` & `driveName` so the next Sync moves the existing Drive file instantaneously
     * by `driveFileId` without re-uploading (and rescues the destination folder even if deleted on Drive).
     */
    fun moveFileLink(
        oldLocalFileId: String,
        newLocalFileId: String,
        newLocalParentId: String,
        newFileName: String,
        movedAt: Long,
    ): FileLink? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = queryFileLink(db, oldLocalFileId) ?: return null
            val renamedDuringMove = existing.pendingRemoteRename || existing.fileName != newFileName
            val updated = existing.copy(
                localFileId = newLocalFileId,
                localParentId = newLocalParentId,
                fileName = newFileName,
                pendingRemoteRename = renamedDuringMove,
                pendingRemoteMove = true,
                localRenamedAt = movedAt,
            )
            if (oldLocalFileId != newLocalFileId) {
                db.delete("file_links", "local_file_id = ?", arrayOf(oldLocalFileId))
            }
            insertFileLink(db, updated)
            db.setTransactionSuccessful()
            return updated
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Updates a linked folder's `localFolderId`, `localParentId`, and `folderName` AND re-indexes all
     * descendant `folder_links` (`local_folder_id`, `local_parent_id`) and `file_links`
     * (`local_file_id`, `local_parent_id`) atomically inside one SQLite transaction whenever a folder
     * is renamed or moved locally.
     */
    fun renameFolderLinkAndDescendants(
        oldLocalFolderId: String,
        newLocalFolderId: String,
        newFolderName: String,
        renamedAt: Long,
        markPendingRemote: Boolean = true,
        newDriveName: String? = null,
        newLocalParentId: String? = null,
        markPendingRemoteMove: Boolean? = null,
    ): FolderLink? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = queryFolderLink(db, oldLocalFolderId)
            val nextPendingMove = markPendingRemoteMove ?: existing?.pendingRemoteMove ?: false
            val updatedSelf = existing?.copy(
                localFolderId = newLocalFolderId,
                localParentId = newLocalParentId ?: existing.localParentId,
                folderName = newFolderName,
                driveName = newDriveName ?: existing.driveName,
                pendingRemoteRename = markPendingRemote,
                pendingRemoteMove = nextPendingMove,
                localRenamedAt = if (markPendingRemote || nextPendingMove) renamedAt else 0L,
            )
            if (updatedSelf != null) {
                if (oldLocalFolderId != newLocalFolderId) {
                    db.delete("folder_links", "local_folder_id = ?", arrayOf(oldLocalFolderId))
                }
                insertFolderLink(db, updatedSelf)
            }

            if (oldLocalFolderId != newLocalFolderId) {
                val prefix = "$oldLocalFolderId/"
                val prefixLen = prefix.length.toString()

                // 1. Re-index all descendant folders (both direct children and deeper descendants).
                val childFolders = ArrayList<FolderLink>()
                db.rawQuery(
                    "SELECT * FROM folder_links WHERE local_parent_id = ? OR substr(local_folder_id, 1, ?) = ? OR substr(local_parent_id, 1, ?) = ?",
                    arrayOf(oldLocalFolderId, prefixLen, prefix, prefixLen, prefix),
                ).use { c ->
                    while (c.moveToNext()) childFolders.add(readFolderLink(c))
                }
                for (child in childFolders) {
                    if (child.localFolderId == newLocalFolderId) continue
                    val newId = DocKeys.moved(child.localFolderId, oldLocalFolderId, newLocalFolderId) ?: child.localFolderId
                    val newParent = DocKeys.moved(child.localParentId, oldLocalFolderId, newLocalFolderId) ?: child.localParentId
                    if (newId != child.localFolderId || newParent != child.localParentId) {
                        if (newId != child.localFolderId) {
                            db.delete("folder_links", "local_folder_id = ?", arrayOf(child.localFolderId))
                        }
                        insertFolderLink(db, child.copy(localFolderId = newId, localParentId = newParent))
                    }
                }

                // 2. Re-index all descendant files (both direct children and deeper descendants).
                val childFiles = ArrayList<FileLink>()
                db.rawQuery(
                    "SELECT * FROM file_links WHERE local_parent_id = ? OR substr(local_file_id, 1, ?) = ? OR substr(local_parent_id, 1, ?) = ?",
                    arrayOf(oldLocalFolderId, prefixLen, prefix, prefixLen, prefix),
                ).use { c ->
                    while (c.moveToNext()) childFiles.add(readFileLink(c))
                }
                for (file in childFiles) {
                    val newFileId = DocKeys.moved(file.localFileId, oldLocalFolderId, newLocalFolderId) ?: file.localFileId
                    val newParentId = DocKeys.moved(file.localParentId, oldLocalFolderId, newLocalFolderId) ?: file.localParentId
                    if (newFileId != file.localFileId || newParentId != file.localParentId) {
                        if (newFileId != file.localFileId) {
                            db.delete("file_links", "local_file_id = ?", arrayOf(file.localFileId))
                        }
                        insertFileLink(db, file.copy(localFileId = newFileId, localParentId = newParentId))
                    }
                }
            }

            db.setTransactionSuccessful()
            return updatedSelf
        } finally {
            db.endTransaction()
        }
    }

    /** Convenience alias for local folder moves (keeps `driveParentId` intact and sets `pendingRemoteMove`). */
    fun moveFolderLinkAndDescendants(
        oldLocalFolderId: String,
        newLocalFolderId: String,
        newLocalParentId: String,
        newFolderName: String,
        movedAt: Long,
    ): FolderLink? {
        val existing = getFolderLink(oldLocalFolderId)
        val renamedDuringMove = existing != null && (existing.pendingRemoteRename || existing.folderName != newFolderName)
        return renameFolderLinkAndDescendants(
            oldLocalFolderId = oldLocalFolderId,
            newLocalFolderId = newLocalFolderId,
            newFolderName = newFolderName,
            renamedAt = movedAt,
            markPendingRemote = renamedDuringMove,
            newLocalParentId = newLocalParentId,
            markPendingRemoteMove = true,
        )
    }

    fun isKnownDriveFolder(driveFolderId: String): Boolean {
        readableDatabase.rawQuery(
            "SELECT 1 FROM folder_links WHERE drive_folder_id = ? LIMIT 1",
            arrayOf(driveFolderId),
        ).use { return it.moveToFirst() }
    }

    fun countLinks(): Pair<Int, Int> {
        var folders = 0
        var files = 0
        readableDatabase.rawQuery("SELECT COUNT(*) FROM folder_links", null).use { c ->
            if (c.moveToFirst()) folders = c.getInt(0)
        }
        readableDatabase.rawQuery("SELECT COUNT(*) FROM file_links", null).use { c ->
            if (c.moveToFirst()) files = c.getInt(0)
        }
        return folders to files
    }

    fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("file_links", null, null)
            db.delete("folder_links", null, null)
            db.delete("sync_meta", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun queryFolderLink(db: SQLiteDatabase, localFolderId: String): FolderLink? {
        db.query("folder_links", null, "local_folder_id = ?", arrayOf(localFolderId), null, null, null).use { c ->
            if (!c.moveToFirst()) return null
            return readFolderLink(c)
        }
    }

    private fun queryFileLink(db: SQLiteDatabase, localFileId: String): FileLink? {
        db.query("file_links", null, "local_file_id = ?", arrayOf(localFileId), null, null, null).use { c ->
            if (!c.moveToFirst()) return null
            return readFileLink(c)
        }
    }

    private fun readFolderLink(c: Cursor): FolderLink {
        val folderName = c.getString(c.getColumnIndexOrThrow("folder_name"))
        val rawDriveName = c.getString(c.getColumnIndexOrThrow("drive_name"))
        val localParentIdx = c.getColumnIndex("local_parent_id")
        val pendingMoveIdx = c.getColumnIndex("pending_remote_move")
        return FolderLink(
            localFolderId = c.getString(c.getColumnIndexOrThrow("local_folder_id")),
            treeUri = c.getString(c.getColumnIndexOrThrow("tree_uri")),
            driveFolderId = c.getString(c.getColumnIndexOrThrow("drive_folder_id")),
            driveParentId = c.getString(c.getColumnIndexOrThrow("drive_parent_id")),
            folderName = folderName,
            isExternalLink = c.getInt(c.getColumnIndexOrThrow("is_external_link")) != 0,
            lastSyncedAt = c.getLong(c.getColumnIndexOrThrow("last_synced_at")),
            driveName = rawDriveName.ifBlank { folderName },
            pendingRemoteRename = c.getInt(c.getColumnIndexOrThrow("pending_remote_rename")) != 0,
            localRenamedAt = c.getLong(c.getColumnIndexOrThrow("local_renamed_at")),
            localParentId = if (localParentIdx >= 0) c.getString(localParentIdx).orEmpty() else "",
            pendingRemoteMove = pendingMoveIdx >= 0 && c.getInt(pendingMoveIdx) != 0,
        )
    }

    private fun readFileLink(c: Cursor): FileLink {
        val fileName = c.getString(c.getColumnIndexOrThrow("file_name"))
        val rawDriveName = c.getString(c.getColumnIndexOrThrow("drive_name"))
        val pendingMoveIdx = c.getColumnIndex("pending_remote_move")
        val localKindIdx = c.getColumnIndex("local_kind")
        val rawKind = if (localKindIdx >= 0) c.getString(localKindIdx).orEmpty() else ""
        return FileLink(
            localFileId = c.getString(c.getColumnIndexOrThrow("local_file_id")),
            treeUri = c.getString(c.getColumnIndexOrThrow("tree_uri")),
            localParentId = c.getString(c.getColumnIndexOrThrow("local_parent_id")),
            fileName = fileName,
            driveFileId = c.getString(c.getColumnIndexOrThrow("drive_file_id")),
            driveParentId = c.getString(c.getColumnIndexOrThrow("drive_parent_id")),
            localMd5 = c.getString(c.getColumnIndexOrThrow("local_md5")),
            driveMd5 = c.getString(c.getColumnIndexOrThrow("drive_md5")),
            localModified = c.getLong(c.getColumnIndexOrThrow("local_modified")),
            driveModified = c.getLong(c.getColumnIndexOrThrow("drive_modified")),
            localSize = c.getLong(c.getColumnIndexOrThrow("local_size")),
            lastSyncedAt = c.getLong(c.getColumnIndexOrThrow("last_synced_at")),
            driveName = rawDriveName.ifBlank { DriveFolderSyncEngine.driveNameForLocal(fileName) },
            pendingRemoteRename = c.getInt(c.getColumnIndexOrThrow("pending_remote_rename")) != 0,
            localRenamedAt = c.getLong(c.getColumnIndexOrThrow("local_renamed_at")),
            pendingRemoteMove = pendingMoveIdx >= 0 && c.getInt(pendingMoveIdx) != 0,
            localKind = rawKind.ifBlank { if (fileName.endsWith(".xcanvas", ignoreCase = true)) KIND_XCANVAS else KIND_PDF },
        )
    }

    companion object {
        private const val DB_NAME = "drive_sync.db"
        private const val DB_VERSION = 4
        private const val META_SCOPE_KEY = "scope_key"
        private const val META_INITIALIZED = "initialized"
        const val KIND_PDF = "pdf"
        const val KIND_XCANVAS = "xcanvas"
        const val KIND_MARKDOWN = "markdown"

        @Volatile
        private var instance: DriveSyncStore? = null

        fun get(context: Context): DriveSyncStore =
            instance ?: synchronized(this) {
                instance ?: DriveSyncStore(context).also { instance = it }
            }
    }
}
