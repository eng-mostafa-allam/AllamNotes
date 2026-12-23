package com.xnotes.platform

import android.content.Context
import android.util.Log
import com.xnotes.R
import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiExecutionMode
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

/**
 * Categorized, user-friendly AI error classes (Item 28).
 * Technical details stay in `Log.w` and are never pasted raw into Snackbars or UI dialogs.
 */
enum class AiErrorKind {
    NETWORK,
    AUTH,
    MODEL_NOT_FOUND,
    RATE_LIMIT,
    SERVER_BUSY,
    CONTEXT_TOO_LONG,
    NO_API,
    NO_VISION_API,
    NO_READABLE_TEXT,
    BAD_RESPONSE,
    CANCELLED,
    UNKNOWN,
}

/**
 * Exception carrying a classified [AiErrorKind] for clean localized UI messages alongside a
 * diagnostic [technicalDetail] reserved strictly for `Log.w`.
 */
class AiUserException(
    val kind: AiErrorKind,
    val technicalDetail: String,
    val providerName: String? = null,
    cause: Throwable? = null,
    val secondaryKind: AiErrorKind? = null,
    val secondaryProvider: String? = null,
) : IOException(AiErrorClassifier.defaultMessageFor(kind), cause)

/**
 * Unified classifier & localizer for AI network/HTTP/response failures (Item 28).
 * Pure JVM-testable (`android.util.Log` calls are safely guarded).
 */
object AiErrorClassifier {

    private const val TAG = "AllamNotesAI"

    private val NON_RETRYABLE_HTTP_CODES = setOf(400, 401, 403, 404, 413)
    private val RETRYABLE_HTTP_CODES = setOf(429, 502, 503, 504)

    /** Returns true for transient network / socket / TLS / DNS errors worth retrying on flaky links. */
    fun isTransientNetworkError(t: Throwable?): Boolean {
        var cur = t
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is AiClient.CancelledException || cur is AiClient.HttpApiException) return false
            if (cur is SocketTimeoutException ||
                cur is ConnectException ||
                cur is UnknownHostException ||
                cur is SSLException ||
                cur is EOFException ||
                cur is SocketException
            ) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    /**
     * Returns true ONLY when retrying the SAME provider is safe & useful:
     * - Transient HTTP `429`, `502`, `503`, `504`
     * - Transient network `IOException`s (`SocketTimeoutException`, `ConnectException`,
     *   `UnknownHostException`, `SSLException`, `EOFException`, `SocketException`)
     * Never retries `400`, `401`, `403`, `404`, `413`, or [AiClient.CancelledException].
     */
    fun isRetryableError(t: Throwable?): Boolean {
        if (t == null || t is AiClient.CancelledException) return false
        val http = findInCauseChain<AiClient.HttpApiException>(t)
        if (http != null) {
            if (http.code in NON_RETRYABLE_HTTP_CODES) return false
            return http.code in RETRYABLE_HTTP_CODES
        }
        return isTransientNetworkError(t)
    }

    fun classify(t: Throwable?): AiErrorKind {
        if (t == null) return AiErrorKind.UNKNOWN
        findInCauseChain<AiUserException>(t)?.let { return it.kind }
        if (findInCauseChain<AiClient.CancelledException>(t) != null) return AiErrorKind.CANCELLED
        if (findInCauseChain<AiClient.NoVisionApiException>(t) != null) return AiErrorKind.NO_VISION_API

        val http = findInCauseChain<AiClient.HttpApiException>(t)
        if (http != null) {
            val lower = http.message.orEmpty().lowercase()
            return when {
                http.code == 401 || http.code == 403 -> AiErrorKind.AUTH
                http.code == 404 -> AiErrorKind.MODEL_NOT_FOUND
                http.code == 429 -> AiErrorKind.RATE_LIMIT
                http.code == 413 -> AiErrorKind.CONTEXT_TOO_LONG
                http.code in 500..599 -> AiErrorKind.SERVER_BUSY
                http.code == 400 && isContextOverflowCue(lower) -> AiErrorKind.CONTEXT_TOO_LONG
                else -> AiErrorKind.UNKNOWN
            }
        }

        if (isTransientNetworkError(t)) return AiErrorKind.NETWORK
        if (findInCauseChain<JSONException>(t) != null) return AiErrorKind.BAD_RESPONSE

        val msgLower = t.message.orEmpty().lowercase()
        return when {
            msgLower.contains("no configured ai api") -> AiErrorKind.NO_API
            msgLower.contains("no vision") -> AiErrorKind.NO_VISION_API
            msgLower.contains("no readable text") -> AiErrorKind.NO_READABLE_TEXT
            msgLower.contains("empty model response") || msgLower.contains("invalid json") || msgLower.contains("parse json") ->
                AiErrorKind.BAD_RESPONSE
            isContextOverflowCue(msgLower) -> AiErrorKind.CONTEXT_TOO_LONG
            else -> AiErrorKind.UNKNOWN
        }
    }

    private fun isContextOverflowCue(lowerMsg: String): Boolean =
        lowerMsg.contains("context length") ||
            lowerMsg.contains("context_length") ||
            lowerMsg.contains("maximum context") ||
            lowerMsg.contains("token limit") ||
            lowerMsg.contains("too many tokens") ||
            lowerMsg.contains("too large") ||
            lowerMsg.contains("exceeds the maximum") ||
            lowerMsg.contains("request too large") ||
            lowerMsg.contains("payload too large") ||
            lowerMsg.contains("input is too long")

    /**
     * Logs the full diagnostic chain to `Log.w` and returns a single clean [AiUserException]
     * representing the most actionable root cause across all failed providers.
     */
    fun choosePrimaryFailure(failures: List<Pair<String, Throwable>>): AiUserException {
        if (failures.isEmpty()) {
            return AiUserException(AiErrorKind.UNKNOWN, "No provider failure details recorded")
        }
        val technical = failures.joinToString(" | ") { (provider, err) ->
            val detail = (err as? AiUserException)?.technicalDetail
                ?: "${err.javaClass.simpleName}: ${err.message.orEmpty()}"
            "$provider: $detail"
        }
        logWarning("AI request failed across ${failures.size} provider(s): $technical")

        val classified = failures.map { (provider, err) -> Triple(provider, err, classify(err)) }
        // Prioritize actionable causes without letting a late fallback MODEL_NOT_FOUND overshadow
        // a primary provider's RATE_LIMIT or AUTH error (Item 33).
        val priority = listOf(
            AiErrorKind.CONTEXT_TOO_LONG,
            AiErrorKind.NO_READABLE_TEXT,
            AiErrorKind.NO_VISION_API,
            AiErrorKind.NO_API,
            AiErrorKind.AUTH,
            AiErrorKind.RATE_LIMIT,
            AiErrorKind.MODEL_NOT_FOUND,
            AiErrorKind.NETWORK,
            AiErrorKind.SERVER_BUSY,
            AiErrorKind.BAD_RESPONSE,
            AiErrorKind.UNKNOWN,
        )
        val chosen = priority.firstNotNullOfOrNull { kind ->
            classified.firstOrNull { it.third == kind }
        } ?: classified.first()

        // Capture a distinct actionable secondary failure (e.g. primary hit 429, fallback hit 404)
        // so the user sees both causes briefly without raw " | " exception dumps.
        val secondary = classified.firstOrNull { entry ->
            entry !== chosen &&
                entry.third != chosen.third &&
                entry.third in setOf(AiErrorKind.MODEL_NOT_FOUND, AiErrorKind.AUTH, AiErrorKind.RATE_LIMIT)
        }

        return AiUserException(
            kind = chosen.third,
            technicalDetail = technical,
            providerName = chosen.first,
            cause = chosen.second,
            secondaryKind = secondary?.third,
            secondaryProvider = secondary?.first,
        )
    }

    /** Formats any AI error into a short, clear, localized string safe for Snackbars & UI alerts. */
    fun formatForUser(context: Context, t: Throwable?): String {
        val kind = classify(t)
        val base = when (kind) {
            AiErrorKind.NETWORK -> context.getString(R.string.ai_err_network)
            AiErrorKind.AUTH -> context.getString(R.string.ai_err_auth)
            AiErrorKind.MODEL_NOT_FOUND -> context.getString(R.string.ai_err_model_not_found)
            AiErrorKind.RATE_LIMIT -> context.getString(R.string.ai_err_rate_limit)
            AiErrorKind.SERVER_BUSY -> context.getString(R.string.ai_err_server_busy)
            AiErrorKind.CONTEXT_TOO_LONG -> context.getString(R.string.ai_err_context_too_long)
            AiErrorKind.NO_API -> context.getString(R.string.ai_err_no_api)
            AiErrorKind.NO_VISION_API -> context.getString(R.string.ai_err_no_vision_api)
            AiErrorKind.NO_READABLE_TEXT -> context.getString(R.string.ai_err_no_readable_text)
            AiErrorKind.BAD_RESPONSE -> context.getString(R.string.ai_err_bad_response)
            AiErrorKind.CANCELLED -> context.getString(R.string.md_job_cancelled_cached)
            AiErrorKind.UNKNOWN -> context.getString(R.string.ai_err_unknown)
        }
        return formatWithProvider(t, kind, base)
    }

    /**
     * Pure JVM-testable formatter that attaches the short provider/model label on `MODEL_NOT_FOUND`,
     * `AUTH`, and `RATE_LIMIT` errors (Item 33), plus a concise secondary-failure hint when a
     * fallback also failed with a distinct actionable error.
     */
    internal fun formatWithProvider(t: Throwable?, kind: AiErrorKind = classify(t), baseMessage: String = defaultMessageFor(kind)): String {
        val userEx = t?.let { findInCauseChain<AiUserException>(it) }
        val showProvider = kind == AiErrorKind.MODEL_NOT_FOUND ||
            kind == AiErrorKind.AUTH ||
            kind == AiErrorKind.RATE_LIMIT
        val primaryTag = if (showProvider) shortProviderTag(userEx?.providerName) else null
        val sb = StringBuilder()
        if (primaryTag != null) {
            sb.append('[').append(primaryTag).append("] ")
        }
        sb.append(baseMessage)
        val secKind = userEx?.secondaryKind
        val secTag = shortProviderTag(userEx?.secondaryProvider)
        if (showProvider && secKind != null && secTag != null) {
            sb.append(" · ").append(shortCodeFor(secKind)).append(": ").append(secTag)
        }
        return sb.toString()
    }

    internal fun shortProviderTag(providerName: String?): String? {
        val raw = providerName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (raw.length <= 44) raw else raw.take(41) + "…"
    }

    private fun shortCodeFor(kind: AiErrorKind): String = when (kind) {
        AiErrorKind.MODEL_NOT_FOUND -> "404"
        AiErrorKind.AUTH -> "401/403"
        AiErrorKind.RATE_LIMIT -> "429"
        AiErrorKind.SERVER_BUSY -> "5xx"
        AiErrorKind.CONTEXT_TOO_LONG -> "413"
        else -> kind.name.lowercase()
    }

    /** Non-Context concise English fallback (used for exception.message and JVM tests). */
    fun defaultMessageFor(kind: AiErrorKind): String = when (kind) {
        AiErrorKind.NETWORK -> "Could not connect or network is slow — please try again."
        AiErrorKind.AUTH -> "Invalid or unauthorized API key — check Settings → AI."
        AiErrorKind.MODEL_NOT_FOUND -> "Model not found — check the Model ID in Settings → AI."
        AiErrorKind.RATE_LIMIT -> "API rate limit reached — wait a moment or add a fallback provider."
        AiErrorKind.SERVER_BUSY -> "AI server is temporarily busy — please try again shortly."
        AiErrorKind.CONTEXT_TOO_LONG -> "Input exceeds the model's context limit — try a smaller page range."
        AiErrorKind.NO_API -> "No AI API configured — add an API key in Settings → AI."
        AiErrorKind.NO_VISION_API -> "No Vision-capable AI API enabled — turn on “Supports Vision” in Settings → AI."
        AiErrorKind.NO_READABLE_TEXT -> "No readable text found — try Smart Hybrid or Full with Handwriting mode."
        AiErrorKind.BAD_RESPONSE -> "Received an unexpected response from the AI model — please try again."
        AiErrorKind.CANCELLED -> "Cancelled."
        AiErrorKind.UNKNOWN -> "AI request failed — please check your connection or API settings."
    }

    private inline fun <reified T : Throwable> findInCauseChain(root: Throwable): T? {
        var cur: Throwable? = root
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is T) return cur
            cur = cur.cause
            depth++
        }
        return null
    }

    internal fun logWarning(msg: String) {
        try {
            Log.w(TAG, msg)
        } catch (_: Throwable) {
            // Safe no-op in pure JVM unit tests where android.util.Log is stubbed.
        }
    }
}

/**
 * Unified OpenAI-compatible AI client shared by Auto-Organize, Vision Markdown Extraction,
 * Study Summaries, and Mind Maps.
 *
 * Uses pure `HttpURLConnection` + `org.json` (zero reflection/Gson; safe under R8 minification
 * and low-RAM 2 GB tablets). Supports:
 * - Text completions and Multimodal Vision (batched base64 JPEG `image_url` parts).
 * - Automatic filtering of `supportsVision == true` configs for image tasks.
 * - Retry + exponential backoff for transient `429` / `503` (respecting `Retry-After`) with
 *   responsive mid-backoff cancellation.
 * - Both [AiExecutionMode.FALLBACK] and [AiExecutionMode.TWO_MODEL_REVIEW].
 */
object AiClient {

    private const val CONNECT_TIMEOUT_MS = 20_000
    const val DEFAULT_TEXT_READ_TIMEOUT_MS = 105_000
    const val DEEP_EXAM_READ_TIMEOUT_MS = 240_000
    const val DEFAULT_VISION_READ_TIMEOUT_MS = 120_000
    internal const val MAX_TEXT_RETRIES_PER_PROVIDER = 2
    internal const val MAX_VISION_RETRIES_PER_PROVIDER = 1
    internal const val DEFAULT_MAX_CHAT_TURNS = 8
    private const val MAX_BACKOFF_MS = 15_000L

    /** Tracks the latest active in-flight HTTP connection (Item 17). */
    private val activeConnection = AtomicReference<HttpURLConnection?>(null)

    /** Maps every currently in-flight connection to its own cancel predicate so concurrent callers never collide. */
    private val activeConnections = ConcurrentHashMap<HttpURLConnection, () -> Boolean>()

    /**
     * Immediately disconnects any cancelled in-flight [HttpURLConnection] on a background daemon thread
     * so blocked `responseCode` / `readText()` calls abort promptly on Cancel instead of stalling
     * for 105–120s.
     */
    fun abortActiveRequest() {
        val toDisconnect = ArrayList<HttpURLConnection>(2)
        for ((conn, isCancelled) in activeConnections) {
            if (runCatching { isCancelled() }.getOrDefault(false)) {
                toDisconnect.add(conn)
            }
        }
        // Fallback: if activeConnection was set without an active map entry (should not happen), disconnect if cancelled
        val primary = activeConnection.get()
        if (primary != null && toDisconnect.isEmpty() && activeConnections[primary]?.let { runCatching { it() }.getOrDefault(false) } == true) {
            toDisconnect.add(primary)
        }
        if (toDisconnect.isEmpty()) return
        Thread({
            for (conn in toDisconnect) {
                runCatching { conn.disconnect() }
            }
        }, "ai-http-cancel").apply { isDaemon = true }.start()
    }

    data class ImageAttachment(
        val base64Jpeg: String,
        val mimeType: String = "image/jpeg",
    )

    /** Single turn in a multi-turn vision/text chat session (Item 34). */
    data class ChatTurn(
        val role: String,
        val text: String,
        val images: List<ImageAttachment> = emptyList(),
    )

    internal data class RawCompletion(
        val content: String,
        val finishReason: String? = null,
    )

    data class CompletionResult(
        val content: String,
        val providerLabel: String,
        val model: String,
        val config: AiApiConfig,
        val wasReviewed: Boolean = false,
        val wasLengthTruncated: Boolean = false,
    )

    /** Concise provider + model identifier attached to errors so users immediately see which model failed (Item 33). */
    internal fun providerTag(cfg: AiApiConfig): String {
        val name = cfg.name.trim()
        val model = cfg.model.trim()
        return when {
            model.isEmpty() -> name.ifEmpty { cfg.preset.displayName }
            name.isEmpty() -> model
            name.contains(model, ignoreCase = true) -> name
            else -> "$name ($model)"
        }
    }

    class CancelledException : IOException("Cancelled")

    class NoVisionApiException(message: String) : IllegalStateException(message)

    class HttpApiException(
        val code: Int,
        val retryAfterMs: Long?,
        message: String,
    ) : IOException(message)

    /**
     * Executes a text completion across [configs] using [mode] (`FALLBACK` or `TWO_MODEL_REVIEW`).
     * When [mode] is [AiExecutionMode.TWO_MODEL_REVIEW] and [reviewPromptBuilder] / [reviewPromptForReviewer]
     * is provided with at least 2 usable configs:
     * 1. Tries usable models in priority order until the first **Draft** succeeds.
     * 2. Tries remaining usable models strictly excluding the draft author (`config.id != draftConfig.id`)
     *    in priority order as **Reviewer** until one succeeds (never skipping review due to a single
     *    reviewer failure, and never letting a model review its own draft).
     * When [autoContinueOnLength] is enabled and a provider returns `finish_reason == "length"`,
     * performs at most **one** bounded continuation call on that same provider to avoid loops.
     */
    fun completeText(
        configs: List<AiApiConfig>,
        mode: AiExecutionMode,
        systemPrompt: String,
        userPrompt: String,
        reviewSystemPrompt: String? = null,
        reviewPromptBuilder: ((draft: String) -> String)? = null,
        reviewPromptForReviewer: ((draft: String, reviewer: AiApiConfig) -> String)? = null,
        temperature: Double = 0.25,
        maxTokens: Int? = null,
        readTimeoutMs: Int = DEFAULT_TEXT_READ_TIMEOUT_MS,
        autoContinueOnLength: Boolean = false,
        cancelled: () -> Boolean = { false },
        onStatus: (label: String, isReview: Boolean) -> Unit = { _, _ -> },
    ): Result<CompletionResult> = completeTextInternal(
        configs = configs,
        mode = mode,
        systemPrompt = systemPrompt,
        userPrompt = userPrompt,
        reviewSystemPrompt = reviewSystemPrompt,
        reviewPromptBuilder = reviewPromptBuilder,
        reviewPromptForReviewer = reviewPromptForReviewer,
        autoContinueOnLength = autoContinueOnLength,
        cancelled = cancelled,
        onStatus = onStatus,
        callProvider = { cfg, sys, messages ->
            executeWithRetryRaw(
                maxRetries = MAX_TEXT_RETRIES_PER_PROVIDER,
                cancelled = cancelled,
                sleeper = { waitMs, isCancelled -> sleepInterruptible(waitMs, isCancelled) },
                attemptBlock = {
                    val payloadMsgs = messages ?: buildMessagesPayload(
                        model = cfg.model.trim(),
                        systemPrompt = sys,
                        userPrompt = "",
                        images = emptyList(),
                    )
                    callSingleMessagesRaw(
                        config = cfg,
                        messages = payloadMsgs,
                        temperature = temperature,
                        maxTokens = maxTokens,
                        readTimeoutMs = readTimeoutMs,
                        cancelled = cancelled,
                    )
                },
            )
        },
    )

    private const val CONTINUE_ON_LENGTH_PROMPT =
        "Your previous response stopped mid-way due to the output length limit. Continue directly from where you stopped without repeating any previous text."

    /** Pure JVM-testable core for [completeText] supporting resilient 2-Model Review and bounded 1-shot length continuation. */
    internal fun completeTextInternal(
        configs: List<AiApiConfig>,
        mode: AiExecutionMode,
        systemPrompt: String,
        userPrompt: String,
        reviewSystemPrompt: String? = null,
        reviewPromptBuilder: ((draft: String) -> String)? = null,
        reviewPromptForReviewer: ((draft: String, reviewer: AiApiConfig) -> String)? = null,
        autoContinueOnLength: Boolean = false,
        cancelled: () -> Boolean = { false },
        onStatus: (label: String, isReview: Boolean) -> Unit = { _, _ -> },
        callProvider: (cfg: AiApiConfig, systemPrompt: String, messages: JSONArray?) -> Result<RawCompletion>,
    ): Result<CompletionResult> {
        val usable = configs.filter { it.isUsable }
        if (usable.isEmpty()) {
            return Result.failure(AiUserException(AiErrorKind.NO_API, "No configured AI APIs"))
        }
        if (cancelled()) return Result.failure(CancelledException())

        fun invokeWithSingleContinuation(
            cfg: AiApiConfig,
            sys: String,
            usr: String,
        ): Result<Pair<String, Boolean>> {
            val initialMsgs = buildMessagesPayload(
                model = cfg.model.trim(),
                systemPrompt = sys,
                userPrompt = usr,
                images = emptyList(),
            )
            val firstRes = callProvider(cfg, sys, initialMsgs)
            if (cancelled()) return Result.failure(CancelledException())
            val first = firstRes.getOrElse { return Result.failure(it) }
            val hitLength = first.finishReason.equals("length", ignoreCase = true)
            if (!hitLength || !autoContinueOnLength) {
                return Result.success(first.content to hitLength)
            }
            // Bounded to strictly ONE continuation attempt to prevent infinite loops.
            val contMsgs = buildChatMessagesPayload(
                model = cfg.model.trim(),
                systemPrompt = sys,
                turns = listOf(
                    ChatTurn("user", usr),
                    ChatTurn("assistant", first.content),
                    ChatTurn("user", CONTINUE_ON_LENGTH_PROMPT),
                ),
                maxTurns = 4,
            )
            val contRes = callProvider(cfg, sys, contMsgs)
            if (cancelled()) return Result.failure(CancelledException())
            val contErr = contRes.exceptionOrNull()
            if (contErr is CancelledException) return Result.failure(CancelledException())
            val cont = contRes.getOrNull()
            if (cont == null || cont.content.isBlank()) {
                contErr?.let { err ->
                    AiErrorClassifier.logWarning("Length continuation skipped for ${cfg.name}: ${err.javaClass.simpleName}: ${err.message}")
                }
                return Result.success(first.content to true)
            }
            val merged = mergeLengthContinuation(first.content, cont.content)
            val stillTruncated = cont.finishReason.equals("length", ignoreCase = true)
            return Result.success(merged to stillTruncated)
        }

        val hasReviewBuilder = reviewPromptForReviewer != null || reviewPromptBuilder != null
        if (mode == AiExecutionMode.TWO_MODEL_REVIEW &&
            usable.size >= 2 &&
            reviewSystemPrompt != null &&
            hasReviewBuilder
        ) {
            // Phase 1: Try usable configs in priority order to obtain the first successful Draft.
            val draftFailures = ArrayList<Pair<String, Throwable>>()
            var draftConfig: AiApiConfig? = null
            var draftText = ""
            var draftTruncated = false
            for (candidate in usable) {
                if (cancelled()) return Result.failure(CancelledException())
                onStatus("${candidate.name} (${candidate.model})", false)
                val res = invokeWithSingleContinuation(candidate, systemPrompt, userPrompt)
                if (cancelled()) return Result.failure(CancelledException())
                if (res.isSuccess) {
                    val (text, trunc) = res.getOrThrow()
                    if (text.isNotBlank()) {
                        draftConfig = candidate
                        draftText = text
                        draftTruncated = trunc
                        break
                    }
                    draftFailures.add(providerTag(candidate) to IOException("Empty model response"))
                } else {
                    val err = res.exceptionOrNull()
                    if (err is CancelledException) return Result.failure(CancelledException())
                    draftFailures.add(providerTag(candidate) to (err ?: IOException("request failed")))
                }
            }
            val author = draftConfig ?: return Result.failure(AiErrorClassifier.choosePrimaryFailure(draftFailures))

            // Phase 2: Try remaining usable configs strictly excluding the draft author as Reviewer.
            val reviewerCandidates = usable.filter { it.id != author.id }
            for (reviewer in reviewerCandidates) {
                if (cancelled()) return Result.failure(CancelledException())
                onStatus("${reviewer.name} (${reviewer.model})", true)
                val reviewUserPrompt = reviewPromptForReviewer?.invoke(draftText, reviewer)
                    ?: reviewPromptBuilder!!.invoke(draftText)
                val reviewRes = invokeWithSingleContinuation(reviewer, reviewSystemPrompt, reviewUserPrompt)
                if (cancelled()) return Result.failure(CancelledException())
                val reviewErr = reviewRes.exceptionOrNull()
                if (reviewErr is CancelledException) return Result.failure(CancelledException())
                val refinedPair = reviewRes.getOrNull()
                if (refinedPair != null && refinedPair.first.isNotBlank()) {
                    return Result.success(
                        CompletionResult(
                            content = refinedPair.first,
                            providerLabel = "${author.name} → reviewed by ${reviewer.name}",
                            model = reviewer.model,
                            config = reviewer,
                            wasReviewed = true,
                            wasLengthTruncated = refinedPair.second,
                        ),
                    )
                }
                reviewErr?.let { err ->
                    AiErrorClassifier.logWarning("Reviewer ${reviewer.name} failed, trying next reviewer: ${err.javaClass.simpleName}: ${err.message}")
                }
            }

            return Result.success(
                CompletionResult(
                    content = draftText,
                    providerLabel = "${author.name} (review skipped)",
                    model = author.model,
                    config = author,
                    wasReviewed = false,
                    wasLengthTruncated = draftTruncated,
                ),
            )
        }

        // Default: Primary + Auto-Fallback across usable configs in priority order.
        val failures = ArrayList<Pair<String, Throwable>>()
        for (cfg in usable) {
            if (cancelled()) return Result.failure(CancelledException())
            onStatus("${cfg.name} (${cfg.model})", false)
            val res = invokeWithSingleContinuation(cfg, systemPrompt, userPrompt)
            if (cancelled()) return Result.failure(CancelledException())
            if (res.isSuccess) {
                val (text, trunc) = res.getOrThrow()
                return Result.success(
                    CompletionResult(
                        content = text,
                        providerLabel = "${cfg.name} (${cfg.model})",
                        model = cfg.model,
                        config = cfg,
                        wasReviewed = false,
                        wasLengthTruncated = trunc,
                    ),
                )
            }
            val err = res.exceptionOrNull()
            if (err is CancelledException) return Result.failure(CancelledException())
            failures.add(providerTag(cfg) to (err ?: IOException("request failed")))
        }
        return Result.failure(AiErrorClassifier.choosePrimaryFailure(failures))
    }

    /**
     * Executes a multimodal Vision completion (supports batching multiple JPEG images in one request).
     * Automatically filters to configs with `supportsVision == true`, returning [NoVisionApiException]
     * if none are configured.
     */
    fun completeVision(
        configs: List<AiApiConfig>,
        systemPrompt: String,
        userPrompt: String,
        images: List<ImageAttachment>,
        temperature: Double = 0.1,
        maxTokens: Int? = null,
        readTimeoutMs: Int = DEFAULT_VISION_READ_TIMEOUT_MS,
        cancelled: () -> Boolean = { false },
        onStatus: (label: String) -> Unit = {},
    ): Result<CompletionResult> {
        val visionConfigs = configs.filter { it.isUsable && it.supportsVision }
        if (visionConfigs.isEmpty()) {
            return Result.failure(
                NoVisionApiException(
                    AiErrorClassifier.defaultMessageFor(AiErrorKind.NO_VISION_API),
                ),
            )
        }
        val failures = ArrayList<Pair<String, Throwable>>()
        for (cfg in visionConfigs) {
            if (cancelled()) return Result.failure(CancelledException())
            onStatus("${cfg.name} (${cfg.model})")
            val res = callSingleWithRetry(
                config = cfg,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                images = images,
                temperature = temperature,
                maxTokens = maxTokens,
                readTimeoutMs = readTimeoutMs,
                cancelled = cancelled,
            )
            if (cancelled()) return Result.failure(CancelledException())
            if (res.isSuccess) {
                return Result.success(
                    CompletionResult(
                        content = res.getOrThrow(),
                        providerLabel = "${cfg.name} (${cfg.model})",
                        model = cfg.model,
                        config = cfg,
                    ),
                )
            }
            val err = res.exceptionOrNull()
            if (err is CancelledException) return Result.failure(CancelledException())
            failures.add(providerTag(cfg) to (err ?: IOException("vision request failed")))
        }
        return Result.failure(AiErrorClassifier.choosePrimaryFailure(failures))
    }

    /**
     * Executes a multi-turn Vision chat completion across [configs] (Item 34).
     *
     * Shares the exact retry, fallback, [AiErrorClassifier], instant `activeConnections` cancel,
     * and `gemma*` system-prompt rules as [completeVision], while:
     * - Attaching images ONLY on the first `user` turn (never repeating Base64 images on follow-ups,
     *   protecting Groq's 8K TPM quota and keeping latency low).
     * - Trimming older middle turns once [turns] exceeds [maxTurns] while preserving the initial
     *   image-bearing user turn and the most recent context.
     */
    fun completeVisionChat(
        configs: List<AiApiConfig>,
        systemPrompt: String,
        turns: List<ChatTurn>,
        maxTurns: Int = DEFAULT_MAX_CHAT_TURNS,
        temperature: Double = 0.2,
        maxTokens: Int? = null,
        readTimeoutMs: Int = DEFAULT_VISION_READ_TIMEOUT_MS,
        cancelled: () -> Boolean = { false },
        onStatus: (label: String) -> Unit = {},
    ): Result<CompletionResult> = completeVisionChatInternal(
        configs = configs,
        systemPrompt = systemPrompt,
        turns = turns,
        maxTurns = maxTurns,
        temperature = temperature,
        maxTokens = maxTokens,
        readTimeoutMs = readTimeoutMs,
        cancelled = cancelled,
        onStatus = onStatus,
        callProvider = { cfg, messages, hasImages ->
            val maxRetries = if (hasImages) MAX_VISION_RETRIES_PER_PROVIDER else MAX_TEXT_RETRIES_PER_PROVIDER
            executeWithRetry(
                maxRetries = maxRetries,
                cancelled = cancelled,
                sleeper = { waitMs, isCancelled -> sleepInterruptible(waitMs, isCancelled) },
                attemptBlock = {
                    callSingleMessages(
                        config = cfg,
                        messages = messages,
                        temperature = temperature,
                        maxTokens = maxTokens,
                        readTimeoutMs = readTimeoutMs,
                        cancelled = cancelled,
                    )
                },
            )
        },
    )

    /** Pure JVM-testable core for [completeVisionChat] (Item 34). */
    internal fun completeVisionChatInternal(
        configs: List<AiApiConfig>,
        systemPrompt: String,
        turns: List<ChatTurn>,
        maxTurns: Int = DEFAULT_MAX_CHAT_TURNS,
        temperature: Double = 0.2,
        maxTokens: Int? = null,
        readTimeoutMs: Int = DEFAULT_VISION_READ_TIMEOUT_MS,
        cancelled: () -> Boolean = { false },
        onStatus: (label: String) -> Unit = {},
        callProvider: (cfg: AiApiConfig, messages: JSONArray, hasImages: Boolean) -> Result<String>,
    ): Result<CompletionResult> {
        val visionConfigs = configs.filter { it.isUsable && it.supportsVision }
        if (visionConfigs.isEmpty()) {
            return Result.failure(
                NoVisionApiException(
                    AiErrorClassifier.defaultMessageFor(AiErrorKind.NO_VISION_API),
                ),
            )
        }
        val prepared = prepareChatTurns(turns, maxTurns)
        if (prepared.isEmpty()) {
            return Result.failure(AiUserException(AiErrorKind.UNKNOWN, "Empty chat turns"))
        }
        val hasImages = prepared.any { it.images.isNotEmpty() }
        val failures = ArrayList<Pair<String, Throwable>>()
        for (cfg in visionConfigs) {
            if (cancelled()) return Result.failure(CancelledException())
            onStatus("${cfg.name} (${cfg.model})")
            val messages = buildChatMessagesPayload(
                model = cfg.model.trim(),
                systemPrompt = systemPrompt,
                turns = prepared,
                maxTurns = maxTurns,
            )
            val res = callProvider(cfg, messages, hasImages)
            if (cancelled()) return Result.failure(CancelledException())
            if (res.isSuccess) {
                return Result.success(
                    CompletionResult(
                        content = res.getOrThrow(),
                        providerLabel = "${cfg.name} (${cfg.model})",
                        model = cfg.model,
                        config = cfg,
                    ),
                )
            }
            val err = res.exceptionOrNull()
            if (err is CancelledException) return Result.failure(CancelledException())
            failures.add(providerTag(cfg) to (err ?: IOException("vision chat request failed")))
        }
        return Result.failure(AiErrorClassifier.choosePrimaryFailure(failures))
    }

    /**
     * Calls a single OpenAI-compatible provider with bounded retry + interruptible backoff on
     * transient HTTP `429`/`502`/`503`/`504` AND transient network `IOException`s
     * (`SocketTimeoutException`, `ConnectException`, `UnknownHostException`, `SSLException`,
     * `EOFException`, `SocketException`).
     *
     * Never retries `400`, `401`, `403`, `404`, `413`, or [CancelledException].
     */
    fun callSingleWithRetry(
        config: AiApiConfig,
        systemPrompt: String,
        userPrompt: String,
        images: List<ImageAttachment> = emptyList(),
        temperature: Double = 0.15,
        maxTokens: Int? = null,
        readTimeoutMs: Int = if (images.isEmpty()) DEFAULT_TEXT_READ_TIMEOUT_MS else DEFAULT_VISION_READ_TIMEOUT_MS,
        maxRetries: Int = if (images.isEmpty()) MAX_TEXT_RETRIES_PER_PROVIDER else MAX_VISION_RETRIES_PER_PROVIDER,
        cancelled: () -> Boolean = { false },
    ): Result<String> {
        return executeWithRetry(
            maxRetries = maxRetries,
            cancelled = cancelled,
            sleeper = { waitMs, isCancelled -> sleepInterruptible(waitMs, isCancelled) },
            attemptBlock = {
                callSingle(
                    config = config,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    images = images,
                    temperature = temperature,
                    maxTokens = maxTokens,
                    readTimeoutMs = readTimeoutMs,
                    cancelled = cancelled,
                )
            },
        )
    }

    /** Pure JVM-testable retry engine backing [callSingleWithRetry] (Item 28). */
    internal fun executeWithRetry(
        maxRetries: Int,
        cancelled: () -> Boolean,
        sleeper: (waitMs: Long, cancelled: () -> Boolean) -> Boolean = { ms, c -> sleepInterruptible(ms, c) },
        attemptBlock: (attempt: Int) -> Result<String>,
    ): Result<String> = executeWithRetryRaw(
        maxRetries = maxRetries,
        cancelled = cancelled,
        sleeper = sleeper,
        attemptBlock = { attempt -> attemptBlock(attempt).map { RawCompletion(it) } },
    ).map { it.content }

    private fun executeWithRetryRaw(
        maxRetries: Int,
        cancelled: () -> Boolean,
        sleeper: (waitMs: Long, cancelled: () -> Boolean) -> Boolean = { ms, c -> sleepInterruptible(ms, c) },
        attemptBlock: (attempt: Int) -> Result<RawCompletion>,
    ): Result<RawCompletion> {
        val safeMaxRetries = maxRetries.coerceAtLeast(0)
        var lastError: Throwable? = null
        for (attempt in 0..safeMaxRetries) {
            if (cancelled()) return Result.failure(CancelledException())
            val res = attemptBlock(attempt)
            if (res.isSuccess) return res
            val err = res.exceptionOrNull()
            if (err is CancelledException || cancelled()) return Result.failure(CancelledException())
            lastError = err
            val retryable = AiErrorClassifier.isRetryableError(err)
            if (!retryable || attempt >= safeMaxRetries) break
            val waitMs = when (err) {
                is HttpApiException -> (err.retryAfterMs ?: (2_000L shl attempt)).coerceIn(1_000L, MAX_BACKOFF_MS)
                else -> (1_200L shl attempt).coerceIn(800L, MAX_BACKOFF_MS)
            }
            AiErrorClassifier.logWarning(
                "Transient AI error on attempt ${attempt + 1}/${safeMaxRetries + 1} (${err?.javaClass?.simpleName}: ${err?.message}); retrying in ${waitMs}ms",
            )
            if (!sleeper(waitMs, cancelled)) return Result.failure(CancelledException())
        }
        return Result.failure(lastError ?: IOException("AI request failed"))
    }

    private fun callSingle(
        config: AiApiConfig,
        systemPrompt: String,
        userPrompt: String,
        images: List<ImageAttachment>,
        temperature: Double,
        maxTokens: Int?,
        readTimeoutMs: Int,
        cancelled: () -> Boolean,
    ): Result<String> {
        if (cancelled()) return Result.failure(CancelledException())
        val messages = buildMessagesPayload(
            model = config.model.trim(),
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            images = images,
        )
        return callSingleMessages(
            config = config,
            messages = messages,
            temperature = temperature,
            maxTokens = maxTokens,
            readTimeoutMs = readTimeoutMs,
            cancelled = cancelled,
        )
    }

    private fun callSingleMessages(
        config: AiApiConfig,
        messages: JSONArray,
        temperature: Double,
        maxTokens: Int?,
        readTimeoutMs: Int,
        cancelled: () -> Boolean,
    ): Result<String> = callSingleMessagesRaw(
        config = config,
        messages = messages,
        temperature = temperature,
        maxTokens = maxTokens,
        readTimeoutMs = readTimeoutMs,
        cancelled = cancelled,
    ).map { it.content }

    private fun callSingleMessagesRaw(
        config: AiApiConfig,
        messages: JSONArray,
        temperature: Double,
        maxTokens: Int?,
        readTimeoutMs: Int,
        cancelled: () -> Boolean,
    ): Result<RawCompletion> = runCatching {
        if (cancelled()) throw CancelledException()
        // Build JSON payload bytes BEFORE opening/registering the HTTP connection so cancel
        // never races with slow base64 Vision JSON serialization.
        val resolvedMaxTokens = resolveMaxTokens(config, maxTokens)
        val payloadBytes = JSONObject()
            .put("model", config.model.trim())
            .put("temperature", temperature)
            .put("messages", messages)
            .apply {
                if (resolvedMaxTokens != null) put("max_tokens", resolvedMaxTokens)
            }
            .toString()
            .toByteArray(Charsets.UTF_8)

        if (cancelled()) throw CancelledException()
        val base = config.baseUrl.trim().trimEnd('/')
        val endpoint = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer ${config.apiKey.trim()}")
        }
        activeConnections[conn] = cancelled
        activeConnection.set(conn)
        if (cancelled()) {
            activeConnections.remove(conn)
            activeConnection.compareAndSet(conn, null)
            runCatching { conn.disconnect() }
            throw CancelledException()
        }
        try {
            if (cancelled()) throw CancelledException()
            conn.outputStream.use { out ->
                out.write(payloadBytes)
            }
            if (cancelled()) throw CancelledException()

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (cancelled()) throw CancelledException()

            if (code !in 200..299) {
                val errMsg = extractApiError(body) ?: "HTTP $code"
                val retryAfter = parseRetryAfterMs(conn.getHeaderField("Retry-After"))
                throw HttpApiException(code, retryAfter, "HTTP $code ($errMsg)")
            }

            val parsed = extractChoiceResult(body)
            if (parsed.content.isEmpty()) throw IOException("Empty model response")
            parsed
        } catch (t: Throwable) {
            if (cancelled()) throw CancelledException()
            throw t
        } finally {
            activeConnections.remove(conn)
            activeConnection.compareAndSet(conn, null)
            runCatching { conn.disconnect() }
        }
    }

    /**
     * Pure JVM-testable chat history sanitizer & trimmer (Item 34):
     * 1. Normalizes roles (`"user"` / `"assistant"`) and drops empty turns.
     * 2. Strips [ChatTurn.images] from EVERY turn except the first `"user"` turn so Base64 images
     *    are never duplicated across follow-up turns (protects Groq 8K TPM & quota).
     * 3. Caps the returned list to at most [maxTurns] (minimum 2) while preserving the first
     *    image-bearing `"user"` turn (plus its initial `"assistant"` reply when `maxTurns >= 3`)
     *    and the most recent turns with clean alternating roles.
     */
    internal fun prepareChatTurns(
        turns: List<ChatTurn>,
        maxTurns: Int = DEFAULT_MAX_CHAT_TURNS,
    ): List<ChatTurn> {
        val normalized = turns.mapNotNull { turn ->
            val trimmed = turn.text.trim()
            if (trimmed.isEmpty() && turn.images.isEmpty()) return@mapNotNull null
            val role = if (turn.role.equals("assistant", ignoreCase = true)) "assistant" else "user"
            ChatTurn(role = role, text = trimmed, images = turn.images)
        }
        if (normalized.isEmpty()) return emptyList()

        val firstUserIdx = normalized.indexOfFirst { it.role == "user" }
        val sanitized = normalized.mapIndexed { idx, turn ->
            if (idx == firstUserIdx) turn else turn.copy(images = emptyList())
        }

        val cap = maxTurns.coerceAtLeast(2)
        if (sanitized.size <= cap) return sanitized
        if (firstUserIdx < 0) return sanitized.takeLast(cap)

        val keepFirstPair = firstUserIdx + 1 < sanitized.size &&
            sanitized[firstUserIdx + 1].role == "assistant" &&
            cap >= 3
        val anchor = if (keepFirstPair) {
            listOf(sanitized[firstUserIdx], sanitized[firstUserIdx + 1])
        } else {
            listOf(sanitized[firstUserIdx])
        }
        val afterAnchor = sanitized.drop(firstUserIdx + anchor.size)
        val tailCap = (cap - anchor.size).coerceAtLeast(1)
        var tail = if (afterAnchor.size <= tailCap) afterAnchor else afterAnchor.takeLast(tailCap)
        if (tail.size > 1 && anchor.last().role == tail.first().role) {
            tail = tail.drop(1)
        }
        return anchor + tail
    }

    /**
     * Pure JVM-testable multi-turn messages array builder (Item 34):
     * Applies [prepareChatTurns] (first-user-only images + bounded history) and merges
     * [systemPrompt] into the first `"user"` turn when targeting `gemma*` endpoints.
     */
    internal fun buildChatMessagesPayload(
        model: String,
        systemPrompt: String,
        turns: List<ChatTurn>,
        maxTurns: Int = DEFAULT_MAX_CHAT_TURNS,
    ): JSONArray {
        val prepared = prepareChatTurns(turns, maxTurns)
        val isGemma = model.lowercase().contains("gemma")
        val trimmedSystem = systemPrompt.trim()
        val messages = JSONArray()
        if (!isGemma && trimmedSystem.isNotEmpty()) {
            messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
        }
        var mergedSystem = !isGemma || trimmedSystem.isEmpty()
        for (turn in prepared) {
            val effectiveText = if (!mergedSystem && turn.role == "user") {
                mergedSystem = true
                if (turn.text.isBlank()) trimmedSystem else "$trimmedSystem\n\n${turn.text}"
            } else {
                turn.text
            }
            val content: Any = if (turn.images.isEmpty()) {
                effectiveText
            } else {
                JSONArray().apply {
                    put(JSONObject().put("type", "text").put("text", effectiveText))
                    for (img in turn.images) {
                        put(
                            JSONObject()
                                .put("type", "image_url")
                                .put(
                                    "image_url",
                                    JSONObject().put("url", "data:${img.mimeType};base64,${img.base64Jpeg}"),
                                ),
                        )
                    }
                }
            }
            messages.put(JSONObject().put("role", turn.role).put("content", content))
        }
        return messages
    }

    /**
     * Pure JVM-testable messages array builder (Item 33):
     * When targeting a `gemma*` model, merges [systemPrompt] into the top of the `user` message
     * instead of emitting a separate `role = "system"` entry to avoid `HTTP 400` on Gemma endpoints.
     */
    internal fun buildMessagesPayload(
        model: String,
        systemPrompt: String,
        userPrompt: String,
        images: List<ImageAttachment> = emptyList(),
    ): JSONArray {
        val isGemma = model.lowercase().contains("gemma")
        val trimmedSystem = systemPrompt.trim()
        val effectiveUserPrompt = if (isGemma && trimmedSystem.isNotEmpty()) {
            if (userPrompt.isBlank()) trimmedSystem else "$trimmedSystem\n\n$userPrompt"
        } else {
            userPrompt
        }
        val userContent: Any = if (images.isEmpty()) {
            effectiveUserPrompt
        } else {
            JSONArray().apply {
                put(JSONObject().put("type", "text").put("text", effectiveUserPrompt))
                for (img in images) {
                    put(
                        JSONObject()
                            .put("type", "image_url")
                            .put(
                                "image_url",
                                JSONObject().put("url", "data:${img.mimeType};base64,${img.base64Jpeg}"),
                            ),
                    )
                }
            }
        }
        val messages = JSONArray()
        if (!isGemma && trimmedSystem.isNotEmpty()) {
            messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
        }
        messages.put(JSONObject().put("role", "user").put("content", userContent))
        return messages
    }

    /** Clamps [requestedMaxTokens] to [config]'s `effectiveMaxOutputTokens()` to avoid HTTP 400. */
    internal fun resolveMaxTokens(config: AiApiConfig, requestedMaxTokens: Int?): Int? {
        if (requestedMaxTokens == null || requestedMaxTokens <= 0) return null
        return minOf(requestedMaxTokens, config.effectiveMaxOutputTokens())
    }

    /**
     * Joins a `finish_reason == "length"` continuation onto [first] without injecting a blind
     * newline mid-word, mid-LaTeX formula, or mid-table row.
     */
    internal fun mergeLengthContinuation(first: String, continuation: String): String {
        if (first.isBlank()) return continuation.trimStart()
        if (continuation.isBlank()) return first
        if (first.endsWith('\n') || continuation.startsWith('\n')) {
            return first + continuation.trimStart('\r')
        }
        val trimmedCont = continuation.trimStart(' ', '\t', '\r')
        val startsBlock = trimmedCont.startsWith("#") ||
            trimmedCont.startsWith("- ") ||
            trimmedCont.startsWith("* ") ||
            trimmedCont.startsWith("+ ") ||
            trimmedCont.startsWith("> ") ||
            trimmedCont.startsWith("```") ||
            trimmedCont.startsWith("$$") ||
            (trimmedCont.startsWith("|") && first.trimEnd().endsWith("|")) ||
            ORDERED_LIST_PREFIX_REGEX.containsMatchIn(trimmedCont)
        if (startsBlock) {
            return first.trimEnd() + '\n' + trimmedCont
        }
        if (first.last().isWhitespace() || continuation.first().isWhitespace()) {
            return first + continuation
        }
        val last = first.last()
        val next = continuation.first()
        val needsSpace = last in SENTENCE_END_PUNCT && (next.isLetterOrDigit() || next == '$' || next == '*' || next == '(' || next == '[')
        return if (needsSpace) "$first $continuation" else first + continuation
    }

    private val ORDERED_LIST_PREFIX_REGEX = Regex("""^\d+[.)]\s+""")
    private val SENTENCE_END_PUNCT = setOf('.', '!', '?', '؟', '،', ',', ';', ':')

    internal fun extractChoiceContent(body: String): String = extractChoiceResult(body).content

    internal fun extractChoiceResult(body: String): RawCompletion {
        val root = JSONObject(body)
        val choice = root.optJSONArray("choices")?.optJSONObject(0) ?: return RawCompletion("", null)
        val finishReason = if (choice.isNull("finish_reason")) {
            null
        } else {
            choice.optString("finish_reason", "").trim().ifEmpty { null }
        }
        val message = choice.optJSONObject("message") ?: return RawCompletion("", finishReason)
        val raw = message.opt("content")
        val content = when (raw) {
            is String -> raw.trim()
            is JSONArray -> buildString {
                for (i in 0 until raw.length()) {
                    val part = raw.optJSONObject(i) ?: continue
                    val t = part.optString("text", "")
                    if (t.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(t)
                    }
                }
            }.trim()
            else -> message.optString("content", "").trim()
        }
        return RawCompletion(content = content, finishReason = finishReason)
    }

    private fun extractApiError(body: String): String? = runCatching {
        val o = JSONObject(body)
        o.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
            ?: o.optString("message").takeIf { it.isNotBlank() }
    }.getOrNull()?.take(160)

    internal fun parseRetryAfterMs(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val seconds = header.trim().toLongOrNull() ?: return null
        return (seconds * 1000L).coerceIn(1_000L, MAX_BACKOFF_MS)
    }

    private fun sleepInterruptible(totalMs: Long, cancelled: () -> Boolean): Boolean {
        var remaining = totalMs
        while (remaining > 0L) {
            if (cancelled()) return false
            val slice = minOf(remaining, 150L)
            try {
                Thread.sleep(slice)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            remaining -= slice
        }
        return !cancelled()
    }
}
