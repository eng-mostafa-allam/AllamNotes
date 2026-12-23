package com.xnotes.platform

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.xnotes.BuildConfig
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local-only OAuth 2.0 manager for Google Drive Sync (zero Google Play Services dependencies).
 * Supports:
 * 1. Loopback PKCE OAuth 2.0 Sign-In (`http://127.0.0.1:<port>`) with automatic refresh token rotation.
 * 2. Direct OAuth Access Token / Refresh Token entry for immediate setup.
 *
 * Credentials are stored strictly locally in `files/config/drive_auth.json` and never exported.
 */
object DriveAuthManager {

    private const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
    private const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive"
    private const val DEFAULT_ROOT_FOLDER = "AllamNotes"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 25_000

    data class DriveCredentials(
        val clientId: String = "",
        val clientSecret: String = "",
        val accessToken: String = "",
        val refreshToken: String = "",
        val expiresAtMs: Long = 0L,
        val userEmail: String = "",
        val rootFolderName: String = DEFAULT_ROOT_FOLDER,
        val rootDriveFolderId: String = "",
    ) {
        val isConnected: Boolean
            get() = accessToken.isNotBlank() || (refreshToken.isNotBlank() && clientId.isNotBlank())
    }

    class ReauthorizationRequiredException(message: String, cause: Throwable? = null) : IOException(message, cause)

    private class OAuthHttpException(
        val oauthError: String,
        message: String,
    ) : IOException(message)

    private fun store(context: Context): JsonStore =
        JsonStore(File(File(context.applicationContext.filesDir, "config"), "drive_auth.json"))

    fun load(context: Context): DriveCredentials {
        val o = store(context).read()
        val storedId = o.optString("client_id", "")
        val storedSecret = o.optString("client_secret", "")
        return DriveCredentials(
            clientId = storedId.ifBlank { BuildConfig.DRIVE_CLIENT_ID },
            clientSecret = storedSecret.ifBlank { BuildConfig.DRIVE_CLIENT_SECRET },
            accessToken = o.optString("access_token", ""),
            refreshToken = o.optString("refresh_token", ""),
            expiresAtMs = o.optLong("expires_at_ms", 0L),
            userEmail = o.optString("user_email", ""),
            rootFolderName = o.optString("root_folder_name", DEFAULT_ROOT_FOLDER).ifBlank { DEFAULT_ROOT_FOLDER },
            rootDriveFolderId = o.optString("root_drive_folder_id", ""),
        )
    }

    val hasBuiltInClient: Boolean
        get() = BuildConfig.DRIVE_CLIENT_ID.isNotBlank()

    fun save(context: Context, creds: DriveCredentials) {
        val o = JSONObject()
            .put("client_id", creds.clientId)
            .put("client_secret", creds.clientSecret)
            .put("access_token", creds.accessToken)
            .put("refresh_token", creds.refreshToken)
            .put("expires_at_ms", creds.expiresAtMs)
            .put("user_email", creds.userEmail)
            .put("root_folder_name", creds.rootFolderName.ifBlank { DEFAULT_ROOT_FOLDER })
            .put("root_drive_folder_id", creds.rootDriveFolderId)
        store(context).write(o)
    }

    fun disconnect(context: Context) {
        val prev = load(context)
        save(
            context,
            prev.copy(
                accessToken = "",
                refreshToken = "",
                expiresAtMs = 0L,
                userEmail = "",
                rootDriveFolderId = "",
            ),
        )
    }

    /**
     * Returns a valid Bearer token, refreshing silently via [DriveCredentials.refreshToken] if
     * expired, within 60 seconds of expiry, or when [forceRefresh] is true (e.g. after HTTP 401).
     */
    @Throws(IOException::class)
    fun getValidAccessToken(context: Context, forceRefresh: Boolean = false): String {
        val creds = load(context)
        if (!creds.isConnected) throw IOException("Google Drive is not connected.")
        val now = System.currentTimeMillis()
        val hasValidAccess = !forceRefresh &&
            creds.accessToken.isNotBlank() &&
            (creds.expiresAtMs == 0L || now < creds.expiresAtMs - 60_000L)
        if (hasValidAccess) return creds.accessToken

        if (creds.refreshToken.isBlank() || creds.clientId.isBlank()) {
            if (!forceRefresh && creds.accessToken.isNotBlank()) return creds.accessToken
            throw ReauthorizationRequiredException("Google Drive authorization expired. Sign in again to continue syncing.")
        }

        val form = LinkedHashMap<String, String>().apply {
            put("grant_type", "refresh_token")
            put("client_id", creds.clientId)
            if (creds.clientSecret.isNotBlank()) put("client_secret", creds.clientSecret)
            put("refresh_token", creds.refreshToken)
        }
        val json = try {
            postForm(TOKEN_ENDPOINT, form)
        } catch (e: OAuthHttpException) {
            if (e.oauthError == "invalid_grant") {
                throw ReauthorizationRequiredException(
                    "Google Drive authorization expired or was revoked. Sign in again to continue syncing.",
                    e,
                )
            }
            throw e
        }
        val newAccess = json.optString("access_token", "")
        if (newAccess.isBlank()) {
            throw IOException("Failed to refresh Google Drive token.")
        }
        val expiresIn = json.optLong("expires_in", 3600L)
        val newRefresh = json.optString("refresh_token", "").ifBlank { creds.refreshToken }
        val updated = creds.copy(
            accessToken = newAccess,
            refreshToken = newRefresh,
            expiresAtMs = now + expiresIn * 1000L,
        )
        save(context, updated)
        return newAccess
    }

    /**
     * Runs an interactive OAuth 2.0 Authorization Code + PKCE sign-in using a temporary loopback
     * HTTP server on `127.0.0.1:<port>`. Must be called from a background thread (IO).
     */
    fun signInWithBrowser(
        context: Context,
        clientId: String,
        clientSecret: String,
        rootFolderName: String,
        cancelled: AtomicBoolean,
    ): Result<DriveCredentials> = runCatching {
        val cleanClientId = clientId.trim()
        val cleanSecret = clientSecret.trim()
        if (cleanClientId.isBlank()) throw IOException("Enter a Google OAuth Client ID first.")

        val verifier = randomUrlSafe(48)
        val challenge = base64UrlNoPad(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        val state = randomUrlSafe(24)

        val ipv4Loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        ServerSocket(0, 16, ipv4Loopback).use { server ->
            server.reuseAddress = true
            server.soTimeout = 1000
            val port = server.localPort
            val redirectUri = "http://127.0.0.1:$port"
            Log.d("DriveAuth", "Loopback OAuth server listening on $redirectUri")

            val authUrl = buildString {
                append(AUTH_ENDPOINT)
                append("?client_id=").append(enc(cleanClientId))
                append("&redirect_uri=").append(enc(redirectUri))
                append("&response_type=code")
                append("&scope=").append(enc(DRIVE_SCOPE))
                append("&access_type=offline")
                append("&prompt=consent")
                append("&code_challenge=").append(enc(challenge))
                append("&code_challenge_method=S256")
                append("&state=").append(enc(state))
            }

            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)

            var authCode: String? = null
            var authError: String? = null
            val deadline = System.currentTimeMillis() + 180_000L

            while (authCode == null && authError == null) {
                if (cancelled.get()) throw IOException("Sign-in cancelled.")
                if (System.currentTimeMillis() > deadline) throw IOException("Sign-in timed out.")
                val socket = try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                }
                socket.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                    val requestLine = reader.readLine().orEmpty()
                    Log.d("DriveAuth", "Loopback request: $requestLine")
                    if (requestLine.isBlank()) return@use
                    val path = requestLine.split(" ").getOrNull(1).orEmpty()
                    if (path.startsWith("/favicon")) {
                        val empty = "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
                        s.getOutputStream().write(empty.toByteArray(Charsets.UTF_8))
                        s.getOutputStream().flush()
                        return@use
                    }
                    val parsed = Uri.parse("http://127.0.0.1$path")
                    val gotState = parsed.getQueryParameter("state")
                    val gotCode = parsed.getQueryParameter("code")
                    val gotError = parsed.getQueryParameter("error")

                    val ok = gotCode != null && gotState == state
                    val body = if (ok) {
                        "<html><body style='font-family:sans-serif;text-align:center;padding:40px;'>" +
                            "<h2>AllamNotes connected to Google Drive</h2>" +
                            "<p>You can close this tab and return to AllamNotes.</p></body></html>"
                    } else {
                        "<html><body style='font-family:sans-serif;text-align:center;padding:40px;'>" +
                            "<h2>Connection could not be completed</h2>" +
                            "<p>${gotError ?: "Invalid state"}</p></body></html>"
                    }
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                    s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    s.getOutputStream().flush()

                    if (ok) {
                        authCode = gotCode
                        runCatching {
                            val bringBack = Intent(context, Class.forName("com.xnotes.EditorActivity")).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                            }
                            context.startActivity(bringBack)
                        }
                    } else if (gotError != null) {
                        authError = gotError
                    } else if (gotCode != null) {
                        authError = "OAuth state mismatch"
                    }
                }
            }

            if (authError != null) throw IOException("Google Sign-In error: $authError")
            val code = authCode ?: throw IOException("No authorization code received.")

            val form = LinkedHashMap<String, String>().apply {
                put("code", code)
                put("client_id", cleanClientId)
                if (cleanSecret.isNotBlank()) put("client_secret", cleanSecret)
                put("redirect_uri", redirectUri)
                put("grant_type", "authorization_code")
                put("code_verifier", verifier)
            }
            val tokenJson = postForm(TOKEN_ENDPOINT, form)
            val access = tokenJson.optString("access_token", "")
            if (access.isBlank()) throw IOException("Token exchange returned no access token.")
            val refresh = tokenJson.optString("refresh_token", "")
            val expiresIn = tokenJson.optLong("expires_in", 3600L)
            val email = runCatching { GoogleDriveApi.fetchUserEmail(access) }.getOrDefault("")
            val prev = load(context)
            val updated = DriveCredentials(
                clientId = cleanClientId,
                clientSecret = cleanSecret,
                accessToken = access,
                refreshToken = refresh.ifBlank { prev.refreshToken },
                expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L,
                userEmail = email,
                rootFolderName = rootFolderName.trim().ifBlank { DEFAULT_ROOT_FOLDER },
                rootDriveFolderId = if (prev.userEmail == email && prev.rootFolderName == rootFolderName.trim().ifBlank { DEFAULT_ROOT_FOLDER }) prev.rootDriveFolderId else "",
            )
            save(context, updated)
            updated
        }
    }

    /**
     * Validates and saves manually entered credentials (e.g. an OAuth access token or refresh token).
     */
    fun saveManualCredentials(
        context: Context,
        clientId: String,
        clientSecret: String,
        tokenInput: String,
        rootFolderName: String,
    ): Result<DriveCredentials> = runCatching {
        val prev = load(context)
        val cleanRoot = rootFolderName.trim().ifBlank { DEFAULT_ROOT_FOLDER }
        val cleanToken = tokenInput.trim()
        val isRefresh = cleanToken.startsWith("1//")
        val next = prev.copy(
            clientId = clientId.trim(),
            clientSecret = clientSecret.trim(),
            accessToken = if (cleanToken.isNotBlank() && !isRefresh) cleanToken else prev.accessToken,
            refreshToken = if (isRefresh) cleanToken else prev.refreshToken,
            expiresAtMs = if (cleanToken.isNotBlank() && !isRefresh) 0L else prev.expiresAtMs,
            rootFolderName = cleanRoot,
            rootDriveFolderId = if (prev.rootFolderName == cleanRoot) prev.rootDriveFolderId else "",
        )
        save(context, next)
        val bearer = getValidAccessToken(context)
        val email = GoogleDriveApi.fetchUserEmail(bearer)
        val verified = load(context).copy(userEmail = email)
        save(context, verified)
        verified
    }

    @Throws(IOException::class)
    private fun postForm(endpoint: String, params: Map<String, String>): JSONObject {
        val body = params.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val error = runCatching {
                    val j = JSONObject(text)
                    j.optString("error") to j.optString("error_description")
                }.getOrDefault("" to "")
                val detail = error.second.ifBlank { error.first }
                throw OAuthHttpException(
                    oauthError = error.first,
                    message = "OAuth HTTP $code${if (detail.isNotBlank()) ": $detail" else ""}",
                )
            }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun randomUrlSafe(bytes: Int): String {
        val buf = ByteArray(bytes)
        SecureRandom().nextBytes(buf)
        return base64UrlNoPad(buf)
    }

    private fun base64UrlNoPad(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
