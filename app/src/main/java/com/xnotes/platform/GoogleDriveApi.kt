package com.xnotes.platform

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URL
import java.net.URLEncoder
import java.time.Instant

/**
 * Lightweight Google Drive API v3 HTTP client (pure `HttpURLConnection`, streaming I/O for low-RAM devices).
 * Supports folder lookup/create, instant parent reparenting (`addParents`/`removeParents`),
 * paginated directory listings, resumable streaming uploads (preserving native `.pdf` MIME type),
 * and streaming downloads with mid-transfer cancellation.
 */
object GoogleDriveApi {

    const val MIME_FOLDER = "application/vnd.google-apps.folder"
    private const val FILES_API = "https://www.googleapis.com/drive/v3/files"
    private const val UPLOAD_API = "https://www.googleapis.com/upload/drive/v3/files"
    private const val ABOUT_API = "https://www.googleapis.com/drive/v3/about"
    private const val NODE_FIELDS = "id,name,mimeType,md5Checksum,modifiedTime,size,parents,trashed,appProperties"
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val IO_BUFFER_BYTES = 32 * 1024

    data class DriveNode(
        val id: String,
        val name: String,
        val mimeType: String,
        val md5Checksum: String,
        val modifiedTimeMs: Long,
        val size: Long,
        val parents: List<String>,
        val trashed: Boolean,
        val appProperties: Map<String, String> = emptyMap(),
    ) {
        val isFolder: Boolean get() = mimeType == MIME_FOLDER
    }

    @Throws(IOException::class)
    fun fetchUserEmail(accessToken: String): String {
        val url = "$ABOUT_API?fields=${enc("user(emailAddress,displayName)")}"
        val json = requestJson("GET", url, accessToken)
        val user = json.optJSONObject("user") ?: return ""
        return user.optString("emailAddress", "").ifBlank { user.optString("displayName", "") }
    }

    /** Returns the Drive node for [fileId], or `null` if it no longer exists (404). */
    @Throws(IOException::class)
    fun getFile(accessToken: String, fileId: String): DriveNode? {
        val url = "$FILES_API/${enc(fileId)}?fields=${enc(NODE_FIELDS)}"
        val conn = openConn("GET", url, accessToken)
        try {
            val code = conn.responseCode
            if (code == 404) return null
            val text = readBody(conn, code)
            if (code !in 200..299) throw apiError("getFile", code, text)
            return parseNode(JSONObject(text))
        } finally {
            conn.disconnect()
        }
    }

    /** Finds a non-trashed folder named [name] inside [parentId] (or My Drive root if null). */
    @Throws(IOException::class)
    fun findFolder(accessToken: String, name: String, parentId: String?): DriveNode? {
        val escaped = escapeQuery(name)
        val parentClause = if (parentId != null) "'${escapeQuery(parentId)}' in parents" else "'root' in parents"
        val q = "mimeType='$MIME_FOLDER' and name='$escaped' and $parentClause and trashed=false"
        val url = "$FILES_API?q=${enc(q)}&fields=${enc("files($NODE_FIELDS)")}&pageSize=5"
        val json = requestJson("GET", url, accessToken)
        val arr = json.optJSONArray("files") ?: return null
        if (arr.length() == 0) return null
        return parseNode(arr.getJSONObject(0))
    }

    /** Creates a Drive folder named [name] under [parentId] (or My Drive root if null). */
    @Throws(IOException::class)
    fun createFolder(accessToken: String, name: String, parentId: String?): DriveNode {
        val meta = JSONObject()
            .put("name", name)
            .put("mimeType", MIME_FOLDER)
        if (parentId != null) {
            meta.put("parents", JSONArray().put(parentId))
        }
        val url = "$FILES_API?fields=${enc(NODE_FIELDS)}"
        val json = requestJson("POST", url, accessToken, meta.toString())
        return parseNode(json)
    }

    /**
     * Moves an existing Drive folder/file instantly via `addParents` and `removeParents`
     * without re-uploading or re-downloading any of its contents.
     */
    @Throws(IOException::class)
    fun moveFolder(
        accessToken: String,
        fileId: String,
        addParentId: String,
        removeParentIds: List<String>,
    ): DriveNode {
        val params = buildString {
            append("addParents=").append(enc(addParentId))
            val toRemove = removeParentIds.filter { it.isNotBlank() && it != addParentId }
            if (toRemove.isNotEmpty()) {
                append("&removeParents=").append(enc(toRemove.joinToString(",")))
            }
            append("&fields=").append(enc(NODE_FIELDS))
        }
        val url = "$FILES_API/${enc(fileId)}?$params"
        val json = requestJson("PATCH", url, accessToken, "{}")
        return parseNode(json)
    }

    /**
     * Renames an existing Drive file or folder via `PATCH /drive/v3/files/{fileId}`
     * without re-uploading or touching its binary contents.
     */
    @Throws(IOException::class)
    fun renameFile(
        accessToken: String,
        fileId: String,
        newName: String,
    ): DriveNode {
        val meta = JSONObject().put("name", newName)
        val url = "$FILES_API/${enc(fileId)}?fields=${enc(NODE_FIELDS)}"
        val json = requestJson("PATCH", url, accessToken, meta.toString())
        return parseNode(json)
    }

    /**
     * Atomically moves and/or renames an existing Drive file or folder in a single PATCH request.
     */
    @Throws(IOException::class)
    fun moveAndRenameFile(
        accessToken: String,
        fileId: String,
        newName: String? = null,
        addParentId: String? = null,
        removeParentIds: List<String> = emptyList(),
        appProperties: Map<String, String>? = null,
    ): DriveNode {
        val params = ArrayList<String>(4)
        if (!addParentId.isNullOrBlank()) {
            params.add("addParents=${enc(addParentId)}")
            val toRemove = removeParentIds.filter { it.isNotBlank() && it != addParentId }
            if (toRemove.isNotEmpty()) {
                params.add("removeParents=${enc(toRemove.joinToString(","))}")
            }
        }
        params.add("fields=${enc(NODE_FIELDS)}")
        val meta = JSONObject().apply {
            if (!newName.isNullOrBlank()) put("name", newName)
            if (!appProperties.isNullOrEmpty()) put("appProperties", JSONObject(appProperties))
        }
        val url = "$FILES_API/${enc(fileId)}?${params.joinToString("&")}"
        val json = requestJson("PATCH", url, accessToken, meta.toString())
        return parseNode(json)
    }

    /**
     * Moves an existing Drive file or folder to Google Drive Trash (`trashed = true`) instead of
     * permanently deleting it, so deleted items remain recoverable for 30 days.
     * Treats HTTP 404 as already gone (idempotent).
     */
    @Throws(IOException::class)
    fun trashFile(
        accessToken: String,
        fileId: String,
    ): Boolean {
        val url = "$FILES_API/${enc(fileId)}?fields=${enc(NODE_FIELDS)}"
        val body = JSONObject().put("trashed", true).toString()
        val conn = openConn("PATCH", url, accessToken).apply {
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code == 404) return true
            val text = readBody(conn, code)
            if (code !in 200..299) throw apiError("trashFile", code, text)
            return true
        } finally {
            conn.disconnect()
        }
    }

    /** Lists all non-trashed children inside [folderId], following pagination tokens cleanly. */
    @Throws(IOException::class)
    fun listChildren(
        accessToken: String,
        folderId: String,
        cancelled: () -> Boolean,
    ): List<DriveNode> {
        val out = ArrayList<DriveNode>()
        var pageToken: String? = null
        val q = "'${escapeQuery(folderId)}' in parents and trashed=false"
        do {
            if (cancelled()) throw CancelledException()
            val url = buildString {
                append(FILES_API)
                append("?q=").append(enc(q))
                append("&fields=").append(enc("nextPageToken,files($NODE_FIELDS)"))
                append("&pageSize=200")
                if (!pageToken.isNullOrBlank()) {
                    append("&pageToken=").append(enc(pageToken!!))
                }
            }
            val json = requestJson("GET", url, accessToken)
            val arr = json.optJSONArray("files")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    out.add(parseNode(arr.getJSONObject(i)))
                }
            }
            pageToken = json.optString("nextPageToken", "").ifBlank { null }
        } while (pageToken != null)
        return out
    }

    /**
     * Uploads a brand-new file into [parentId] using Google Drive's resumable upload protocol,
     * streaming bytes directly from [openInput] so large PDFs never buffer in RAM.
     */
    @Throws(IOException::class)
    fun uploadNewFile(
        accessToken: String,
        name: String,
        mimeType: String,
        parentId: String,
        contentLength: Long,
        openInput: () -> InputStream,
        cancelled: () -> Boolean,
        appProperties: Map<String, String>? = null,
    ): DriveNode {
        val meta = JSONObject()
            .put("name", name)
            .put("mimeType", mimeType)
            .put("parents", JSONArray().put(parentId))
            .apply {
                if (!appProperties.isNullOrEmpty()) put("appProperties", JSONObject(appProperties))
            }
        val initUrl = "$UPLOAD_API?uploadType=resumable&fields=${enc(NODE_FIELDS)}"
        val sessionUri = startResumableSession("POST", initUrl, accessToken, mimeType, contentLength, meta.toString())
        return streamResumableBody(sessionUri, accessToken, mimeType, contentLength, openInput, cancelled)
    }

    /**
     * Updates an existing Drive file's binary content (and optionally its name/MIME type/appProperties)
     * in-place using resumable streaming upload.
     */
    @Throws(IOException::class)
    fun updateFileContent(
        accessToken: String,
        fileId: String,
        mimeType: String,
        contentLength: Long,
        openInput: () -> InputStream,
        cancelled: () -> Boolean,
        name: String? = null,
        appProperties: Map<String, String>? = null,
    ): DriveNode {
        val meta = JSONObject().put("mimeType", mimeType).apply {
            if (!name.isNullOrBlank()) put("name", name)
            if (!appProperties.isNullOrEmpty()) put("appProperties", JSONObject(appProperties))
        }
        val initUrl = "$UPLOAD_API/${enc(fileId)}?uploadType=resumable&fields=${enc(NODE_FIELDS)}"
        val sessionUri = startResumableSession("PATCH", initUrl, accessToken, mimeType, contentLength, meta.toString())
        return streamResumableBody(sessionUri, accessToken, mimeType, contentLength, openInput, cancelled)
    }

    /**
     * Streams a Drive file's binary contents directly into [output] in 32 KB chunks, checking
     * [cancelled] continuously.
     */
    @Throws(IOException::class)
    fun downloadFile(
        accessToken: String,
        fileId: String,
        output: OutputStream,
        cancelled: () -> Boolean,
    ) {
        val url = "$FILES_API/${enc(fileId)}?alt=media"
        val conn = openConn("GET", url, accessToken)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw apiError("downloadFile", code, readBody(conn, code))
            }
            val buf = ByteArray(IO_BUFFER_BYTES)
            conn.inputStream.use { input ->
                while (true) {
                    if (cancelled()) throw CancelledException()
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                }
            }
            output.flush()
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun startResumableSession(
        method: String,
        url: String,
        accessToken: String,
        contentMime: String,
        contentLength: Long,
        metaJson: String,
    ): String {
        val conn = openConn(method, url, accessToken).apply {
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("X-Upload-Content-Type", contentMime)
            if (contentLength >= 0L) {
                setRequestProperty("X-Upload-Content-Length", contentLength.toString())
            }
        }
        try {
            conn.outputStream.use { it.write(metaJson.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw apiError("resumableInit", code, readBody(conn, code))
            }
            return conn.getHeaderField("Location")
                ?: throw IOException("Google Drive did not return an upload session URL.")
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun streamResumableBody(
        sessionUrl: String,
        accessToken: String,
        contentMime: String,
        contentLength: Long,
        openInput: () -> InputStream,
        cancelled: () -> Boolean,
    ): DriveNode {
        val conn = (URL(sessionUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = 90_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Content-Type", contentMime)
            if (contentLength >= 0L) {
                setFixedLengthStreamingMode(contentLength)
            } else {
                setChunkedStreamingMode(IO_BUFFER_BYTES)
            }
        }
        try {
            val buf = ByteArray(IO_BUFFER_BYTES)
            openInput().use { input ->
                conn.outputStream.use { out ->
                    while (true) {
                        if (cancelled()) throw CancelledException()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            }
            val code = conn.responseCode
            val body = readBody(conn, code)
            if (code !in 200..299) {
                throw apiError("uploadBody", code, body)
            }
            return parseNode(JSONObject(body))
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun requestJson(
        method: String,
        url: String,
        accessToken: String,
        jsonBody: String? = null,
    ): JSONObject {
        val conn = openConn(method, url, accessToken)
        if (jsonBody != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        try {
            if (jsonBody != null) {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = readBody(conn, code)
            if (code !in 200..299) throw apiError(method, code, text)
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun openConn(method: String, url: String, accessToken: String): HttpURLConnection {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Accept", "application/json")
        }
        if (method == "PATCH") {
            try {
                conn.requestMethod = "PATCH"
            } catch (_: ProtocolException) {
                conn.requestMethod = "POST"
                conn.setRequestProperty("X-HTTP-Method-Override", "PATCH")
            }
        } else {
            conn.requestMethod = method
        }
        return conn
    }

    private fun readBody(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
    }

    private fun apiError(op: String, code: Int, body: String): IOException {
        val detail = runCatching {
            val err = JSONObject(body).optJSONObject("error")
            err?.optString("message").orEmpty()
        }.getOrDefault("")
        val suffix = if (detail.isNotBlank()) ": $detail" else ""
        return HttpStatusException(code, "Drive $op HTTP $code$suffix")
    }

    private fun parseNode(o: JSONObject): DriveNode {
        val parents = ArrayList<String>()
        val arr = o.optJSONArray("parents")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val p = arr.optString(i, "")
                if (p.isNotBlank()) parents.add(p)
            }
        }
        val appProps = LinkedHashMap<String, String>()
        val propsObj = o.optJSONObject("appProperties")
        if (propsObj != null) {
            val keys = propsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = propsObj.optString(k, "")
                if (k.isNotBlank()) appProps[k] = v
            }
        }
        return DriveNode(
            id = o.optString("id", ""),
            name = o.optString("name", ""),
            mimeType = o.optString("mimeType", ""),
            md5Checksum = o.optString("md5Checksum", "").lowercase(),
            modifiedTimeMs = parseRfc3339Millis(o.optString("modifiedTime", "")),
            size = o.optString("size", "0").toLongOrNull() ?: o.optLong("size", 0L),
            parents = parents,
            trashed = o.optBoolean("trashed", false),
            appProperties = appProps,
        )
    }

    private fun parseRfc3339Millis(raw: String): Long {
        if (raw.isBlank()) return 0L
        return runCatching { Instant.parse(raw).toEpochMilli() }.getOrDefault(0L)
    }

    private fun escapeQuery(s: String): String = s.replace("\\", "\\\\").replace("'", "\\'")

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    class HttpStatusException(val code: Int, message: String) : IOException(message)

    class CancelledException : IOException("Sync cancelled")
}
