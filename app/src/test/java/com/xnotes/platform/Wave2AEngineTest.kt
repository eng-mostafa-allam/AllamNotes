package com.xnotes.platform

import com.xnotes.platform.AiMarkdownCache.AiMarkdownCacheCore
import com.xnotes.platform.AiMarkdownCache.CacheStorage
import com.xnotes.platform.AiMarkdownCache.CachedDocMeta
import com.xnotes.platform.AiMarkdownCache.CachedPage
import com.xnotes.platform.AiMarkdownCache.MapCheckpoint
import com.xnotes.platform.AiStudyGenerator.GapCheckMode
import com.xnotes.platform.AiStudyGenerator.StudyOutputKind
import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiProviderPreset
import com.xnotes.settings.AiRoleHint
import com.xnotes.settings.Preferences
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException

/**
 * Focused JVM unit test suite for Wave 2A / Phase 13A (Items 28, 29, and 30):
 * - Item 28: [AiErrorClassifier] + transient network retry & non-retryable HTTP/cancel rules
 * - Item 29: `Preferences.lastQuickAskAction` persistence
 * - Item 30: Gap-Checker context budget modes, Map-Reduce context-budget filtering + parallel
 *   per-provider lock + fallback + ordering, SQLite Map-Reduce Checkpointing (save/resume/TTL/LRU),
 *   and backward-compatible [AiRoleHint] ordering.
 */
class Wave2AEngineTest {

    private fun cfg(
        id: String,
        name: String,
        preset: AiProviderPreset = AiProviderPreset.GEMINI,
        model: String = preset.defaultModel,
        maxContextChars: Int = preset.defaultMaxContextChars,
        roleHint: AiRoleHint = AiRoleHint.ANY,
        supportsVision: Boolean = preset.defaultSupportsVision,
    ): AiApiConfig = AiApiConfig(
        id = id,
        name = name,
        preset = preset,
        baseUrl = preset.defaultBaseUrl.ifBlank { "https://example.com/v1" },
        model = model.ifBlank { "custom-model" },
        apiKey = "sk-test-$id",
        supportsVision = supportsVision,
        maxContextChars = maxContextChars,
        roleHint = roleHint,
    )

    private class CheckpointFakeStorage : CacheStorage {
        private val docs = LinkedHashMap<Pair<String, String>, CachedDocMeta>()
        private val pages = LinkedHashMap<Pair<String, String>, MutableMap<Int, CachedPage>>()
        private val checkpoints = LinkedHashMap<String, MutableMap<Int, MapCheckpoint>>()

        override fun getDoc(docKey: String, mode: String): CachedDocMeta? = docs[docKey to mode]
        override fun upsertDoc(meta: CachedDocMeta) { docs[meta.docKey to meta.mode] = meta }
        override fun deleteDoc(docKey: String, mode: String) {
            docs.remove(docKey to mode)
            pages.remove(docKey to mode)
        }
        override fun getPages(docKey: String, mode: String): List<CachedPage> =
            pages[docKey to mode]?.values?.sortedBy { it.pageIndex } ?: emptyList()
        override fun countPages(docKey: String, mode: String): Int = pages[docKey to mode]?.size ?: 0
        override fun upsertPage(docKey: String, mode: String, page: CachedPage) {
            pages.getOrPut(docKey to mode) { LinkedHashMap() }[page.pageIndex] = page
        }
        override fun listDocsOldestFirst(): List<CachedDocMeta> = docs.values.sortedBy { it.updatedAt }
        override fun totalApproxBytes(): Long =
            pages.values.sumOf { m -> m.values.sumOf { it.markdownText.length.toLong() * 2L } } +
                checkpoints.values.sumOf { m -> m.values.sumOf { it.condensedText.length.toLong() * 2L } }
        override fun counts(): Pair<Int, Int> = docs.size to pages.values.sumOf { it.size }
        override fun clearAll() {
            docs.clear()
            pages.clear()
            checkpoints.clear()
        }

        override fun getMapCheckpoints(checkpointKey: String): List<MapCheckpoint> =
            checkpoints[checkpointKey]?.values?.sortedBy { it.chunkIndex } ?: emptyList()

        override fun upsertMapCheckpoint(checkpoint: MapCheckpoint) {
            checkpoints.getOrPut(checkpoint.checkpointKey) { LinkedHashMap() }[checkpoint.chunkIndex] = checkpoint
        }

        override fun deleteMapCheckpoints(checkpointKey: String) {
            checkpoints.remove(checkpointKey)
        }

        override fun deleteExpiredMapCheckpoints(cutoffTimestampMs: Long) {
            val it = checkpoints.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                entry.value.entries.removeIf { (_, cp) -> cp.updatedAt < cutoffTimestampMs }
                if (entry.value.isEmpty()) it.remove()
            }
        }

        override fun listMapCheckpointKeysOldestFirst(): List<String> =
            checkpoints.entries
                .sortedBy { (_, map) -> map.values.minOfOrNull { it.updatedAt } ?: Long.MAX_VALUE }
                .map { it.key }
    }

    // --- Item 28: AiErrorClassifier & Smart Network Retry ---

    @Test
    fun errorClassifierMapsNetworkHttpAndContextErrorsCleanly() {
        assertEquals(AiErrorKind.NETWORK, AiErrorClassifier.classify(SocketTimeoutException("Read timed out")))
        assertEquals(AiErrorKind.NETWORK, AiErrorClassifier.classify(ConnectException("Failed to connect to 142.250.1.1")))
        assertEquals(AiErrorKind.NETWORK, AiErrorClassifier.classify(UnknownHostException("generativelanguage.googleapis.com")))
        assertEquals(AiErrorKind.NETWORK, AiErrorClassifier.classify(SSLException("Connection reset by peer")))
        assertEquals(AiErrorKind.NETWORK, AiErrorClassifier.classify(EOFException("Unexpected EOF")))
        assertEquals(AiErrorKind.NETWORK, AiErrorClassifier.classify(SocketException("Software caused connection abort")))

        assertEquals(AiErrorKind.AUTH, AiErrorClassifier.classify(AiClient.HttpApiException(401, null, "HTTP 401 (bad key)")))
        assertEquals(AiErrorKind.AUTH, AiErrorClassifier.classify(AiClient.HttpApiException(403, null, "HTTP 403 (forbidden)")))
        assertEquals(AiErrorKind.MODEL_NOT_FOUND, AiErrorClassifier.classify(AiClient.HttpApiException(404, null, "HTTP 404 (not found)")))
        assertEquals(AiErrorKind.RATE_LIMIT, AiErrorClassifier.classify(AiClient.HttpApiException(429, 5000L, "HTTP 429 (quota)")))
        assertEquals(AiErrorKind.SERVER_BUSY, AiErrorClassifier.classify(AiClient.HttpApiException(503, null, "HTTP 503 (overloaded)")))
        assertEquals(AiErrorKind.CONTEXT_TOO_LONG, AiErrorClassifier.classify(AiClient.HttpApiException(413, null, "HTTP 413 (payload too large)")))
        assertEquals(
            AiErrorKind.CONTEXT_TOO_LONG,
            AiErrorClassifier.classify(AiClient.HttpApiException(400, null, "HTTP 400 (maximum context length exceeded)")),
        )
        assertEquals(AiErrorKind.BAD_RESPONSE, AiErrorClassifier.classify(JSONException("Unterminated string")))
        assertEquals(AiErrorKind.CANCELLED, AiErrorClassifier.classify(AiClient.CancelledException()))

        // choosePrimaryFailure must never leak raw " | " exception dumps in user-facing message
        val combined = AiErrorClassifier.choosePrimaryFailure(
            listOf(
                "Gemini" to SocketTimeoutException("failed to connect to 142.250.185.10:443"),
                "Groq" to AiClient.HttpApiException(429, 3000L, "HTTP 429 (rate limit)"),
            ),
        )
        assertEquals(AiErrorKind.RATE_LIMIT, combined.kind)
        assertFalse(combined.message.orEmpty().contains(" | "))
        assertFalse(combined.message.orEmpty().contains("142.250.185.10"))
        assertTrue(combined.technicalDetail.contains("Gemini") && combined.technicalDetail.contains("Groq"))
    }

    @Test
    fun executeWithRetryRetriesTransientNetworkErrorsAndNeverRetriesNonRetryableCodes() {
        // 1. Transient SocketTimeoutException succeeds on 3rd attempt (2 retries for text)
        var attempts = 0
        val waits = ArrayList<Long>()
        val okRes = AiClient.executeWithRetry(
            maxRetries = AiClient.MAX_TEXT_RETRIES_PER_PROVIDER,
            cancelled = { false },
            sleeper = { ms, _ -> waits.add(ms); true },
            attemptBlock = {
                attempts++
                if (attempts < 3) Result.failure(SocketTimeoutException("slow network"))
                else Result.success("Recovered")
            },
        )
        assertTrue(okRes.isSuccess)
        assertEquals("Recovered", okRes.getOrThrow())
        assertEquals(3, attempts)
        assertEquals(2, waits.size)

        // 2. Vision retry budget (1 retry -> max 2 total attempts)
        var visionAttempts = 0
        val visionRes = AiClient.executeWithRetry(
            maxRetries = AiClient.MAX_VISION_RETRIES_PER_PROVIDER,
            cancelled = { false },
            sleeper = { _, _ -> true },
            attemptBlock = {
                visionAttempts++
                Result.failure(SSLException("TLS reset"))
            },
        )
        assertTrue(visionRes.isFailure)
        assertEquals(2, visionAttempts)

        // 3. Strictly NO retry on 400, 401, 403, 404, 413, or CancelledException
        for (code in listOf(400, 401, 403, 404, 413)) {
            var calls = 0
            val r = AiClient.executeWithRetry(
                maxRetries = 2,
                cancelled = { false },
                sleeper = { _, _ -> true },
                attemptBlock = {
                    calls++
                    Result.failure(AiClient.HttpApiException(code, null, "HTTP $code"))
                },
            )
            assertTrue("HTTP $code should fail", r.isFailure)
            assertEquals("HTTP $code must NOT be retried on same provider", 1, calls)
        }

        // 4. Cancellation during backoff aborts immediately as CancelledException
        val cancelFlag = AtomicBoolean(false)
        var cancelCalls = 0
        val cancelRes = AiClient.executeWithRetry(
            maxRetries = 2,
            cancelled = { cancelFlag.get() },
            sleeper = { _, _ ->
                cancelFlag.set(true)
                false
            },
            attemptBlock = {
                cancelCalls++
                Result.failure(UnknownHostException("offline"))
            },
        )
        assertEquals(1, cancelCalls)
        assertTrue(cancelRes.exceptionOrNull() is AiClient.CancelledException)
    }

    // --- Item 29: Quick Ask AI Preference Persistence ---

    @Test
    fun preferencesPersistLastQuickAskActionWithSafeFallback() {
        val prefs = Preferences(lastQuickAskAction = "solve")
        val roundTrip = Preferences.fromJson(prefs.toJson())
        assertEquals("solve", roundTrip.lastQuickAskAction)

        // Unknown/legacy value safely falls back to default "translate_ar"
        val legacyJson = JSONObject().put("last_quick_ask_action", "invalid_chip")
        assertEquals("translate_ar", Preferences.fromJson(legacyJson).lastQuickAskAction)
    }

    // --- Item 30.1: Gap-Checker Context Budget ---

    @Test
    fun gapCheckerAdaptsBetweenFullSourceOutlineAndDraftOnlyByReviewerBudget() {
        val smallReviewer = cfg(
            id = "groq",
            name = "Groq",
            preset = AiProviderPreset.GROQ,
            model = "llama-3.3-70b-versatile",
            maxContextChars = 40_000,
        )
        val bigReviewer = cfg(
            id = "gemini",
            name = "Gemini",
            preset = AiProviderPreset.GEMINI,
            model = "gemini-2.5-flash",
            maxContextChars = 400_000,
        )

        val draft = "Draft summary: Newton's second law is F = ma.\n".repeat(40) // ~1,840 chars
        val mediumSource = "Source chapter details with equations and theorems.\n".repeat(800) // ~41,600 chars
        val outline = "- Chapter 1: Mechanics\n- Chapter 2: Thermodynamics\n"

        // Big reviewer fits FULL_SOURCE
        assertEquals(
            GapCheckMode.FULL_SOURCE,
            AiStudyGenerator.selectGapCheckMode(draft, mediumSource, outline, bigReviewer, outputMaxTokens = 4000),
        )
        val fullPrompt = AiStudyGenerator.buildGapCheckerReviewPrompt(
            kind = StudyOutputKind.SUMMARY,
            draft = draft,
            synthesizedSource = mediumSource,
            outlineSkeleton = outline,
            customFocus = "Formulas only",
            reviewer = bigReviewer,
            outputMaxTokens = 4000,
        )
        assertTrue(fullPrompt.contains("=== SOURCE STUDY MATERIAL ==="))
        assertTrue(fullPrompt.contains("FROM THE SOURCE ONLY"))
        assertTrue(fullPrompt.contains("Formulas only"))

        // Small reviewer overflows on full source -> safely drops to OUTLINE_ONLY
        assertEquals(
            GapCheckMode.OUTLINE_ONLY,
            AiStudyGenerator.selectGapCheckMode(draft, mediumSource, outline, smallReviewer, outputMaxTokens = 4000),
        )
        val outlinePrompt = AiStudyGenerator.buildGapCheckerReviewPrompt(
            kind = StudyOutputKind.SUMMARY,
            draft = draft,
            synthesizedSource = mediumSource,
            outlineSkeleton = outline,
            customFocus = "",
            reviewer = smallReviewer,
            outputMaxTokens = 4000,
        )
        assertTrue(outlinePrompt.contains("=== DOCUMENT OUTLINE ==="))
        assertFalse(outlinePrompt.contains("=== SOURCE STUDY MATERIAL ==="))

        // When outline is also too large (or blank) -> safely drops to DRAFT_ONLY
        val hugeOutline = "- Section item title\n".repeat(2500)
        assertEquals(
            GapCheckMode.DRAFT_ONLY,
            AiStudyGenerator.selectGapCheckMode(draft, mediumSource, hugeOutline, smallReviewer, outputMaxTokens = 4000),
        )
    }

    // --- Item 30.3 & 30.4: Context-Budget Map-Reduce Parallelism + Checkpointing ---

    @Test
    fun mapReduceFiltersProvidersByContextEnforcesSingleInFlightPerProviderFallsBackAndPreservesOrder() {
        val gemini = cfg("p1", "Gemini", AiProviderPreset.GEMINI, maxContextChars = 400_000)
        val groq = cfg("p2", "Groq", AiProviderPreset.GROQ, maxContextChars = 80_000)
        val openRouter = cfg("p3", "OpenRouter", AiProviderPreset.OPENROUTER, maxContextChars = 240_000)

        // Chunk of 75,000 English chars exceeds Groq's safe budget (~56K) -> Groq MUST be excluded!
        val largeChunk = "Physics lecture content with equations. ".repeat(1875) // 75,000 chars
        val eligibleForLarge = AiStudyGenerator.filterEligibleConfigsForChunk(
            configs = listOf(gemini, groq, openRouter),
            chunkText = largeChunk,
            targetMaxTokens = 1800,
        )
        assertEquals(listOf("p1", "p3"), eligibleForLarge.map { it.id })

        // Parallel run across 6 small chunks where all 3 providers are eligible:
        // - Verify max 1 concurrent request per provider
        // - Simulate p2 failing on chunk 2 -> must automatically fall back to another eligible provider
        // - Verify exact original order 0..5 on output and checkpoint save/resume!
        val chunks = (0 until 6).map { i -> "Chunk #$i study notes content." }
        val inFlightPerProvider = ConcurrentHashMap<String, AtomicInteger>()
        val maxObservedPerProvider = ConcurrentHashMap<String, AtomicInteger>()
        val savedCheckpoints = ConcurrentHashMap<Int, String>()

        // Pre-seed chunk 0 as already resumed from checkpoint (must NOT call provider!)
        val calledChunks = ConcurrentHashMap.newKeySet<Int>()

        val outputs = AiStudyGenerator.executeLevelChunksParallel(
            chunks = chunks,
            aiConfigs = listOf(gemini, groq, openRouter),
            targetMaxTokens = 1000,
            existingCheckpoints = mapOf(0 to "RESUMED_CHUNK_0"),
            onChunkSaved = { idx, text -> savedCheckpoints[idx] = text },
            callChunkWithProvider = { idx, _, _, provider, _ ->
                calledChunks.add(idx)
                val active = inFlightPerProvider.computeIfAbsent(provider.id) { AtomicInteger(0) }
                val peak = maxObservedPerProvider.computeIfAbsent(provider.id) { AtomicInteger(0) }
                val cur = active.incrementAndGet()
                peak.accumulateAndGet(cur, Math::max)
                try {
                    Thread.sleep(25L)
                    if (provider.id == "p2" && idx == 2) {
                        Result.failure(SocketTimeoutException("Simulated provider p2 timeout on chunk 2"))
                    } else {
                        Result.success("OUT_$idx")
                    }
                } finally {
                    active.decrementAndGet()
                }
            },
        )

        assertFalse("Resumed chunk 0 must not invoke any AI provider", calledChunks.contains(0))
        assertEquals(listOf("RESUMED_CHUNK_0", "OUT_1", "OUT_2", "OUT_3", "OUT_4", "OUT_5"), outputs)
        for ((pid, peak) in maxObservedPerProvider) {
            assertTrue("Provider $pid must never exceed 1 concurrent request (observed ${peak.get()})", peak.get() <= 1)
        }
        assertEquals(5, savedCheckpoints.size)
        assertEquals("OUT_2", savedCheckpoints[2])
    }

    @Test
    fun mapCheckpointCacheSupportsResumeTtlExpiryAndLruEviction() {
        var now = 10_000L
        val storage = CheckpointFakeStorage()
        val cache = AiMarkdownCacheCore(
            storage = storage,
            maxBytes = 1_000L,
            checkpointTtlMs = 5_000L,
            nowProvider = { now },
        )

        val cpKey = AiMarkdownCache.buildMapCheckpointKey(
            docFingerprint = "abc123",
            level = 1,
            totalChunks = 14,
            detailLevel = "BALANCED",
            language = "ARABIC_WITH_TERMS",
            customFocusHash = "none",
        )
        // Simulate chunks 0..9 completed before network drops at chunk 10
        for (i in 0 until 10) {
            cache.saveMapCheckpoint(cpKey, i, 14, "Condensed part $i")
        }
        val resumed = cache.getMapCheckpoints(cpKey, totalChunks = 14)
        assertEquals(10, resumed.size)
        assertEquals("Condensed part 9", resumed[9])

        // Mismatched totalChunks returns empty
        assertTrue(cache.getMapCheckpoints(cpKey, totalChunks = 12).isEmpty())

        // Advance past TTL -> checkpoints expire automatically
        now += 6_000L
        assertTrue(cache.getMapCheckpoints(cpKey, totalChunks = 14).isEmpty())

        // LRU eviction trims oldest checkpoint keys when over maxBytes
        val keyOld = AiMarkdownCache.buildMapCheckpointKey("old", 1, 2, "BRIEF", "ENGLISH", "none")
        val keyNew = AiMarkdownCache.buildMapCheckpointKey("new", 1, 2, "BRIEF", "ENGLISH", "none")
        cache.saveMapCheckpoint(keyOld, 0, 2, "A".repeat(400))
        now += 100L
        cache.saveMapCheckpoint(keyNew, 0, 2, "B".repeat(400))
        cache.enforceSizeLimit()
        assertTrue("Oldest checkpoint should be evicted under LRU cap", cache.getMapCheckpoints(keyOld, 2).isEmpty())
        assertEquals(1, cache.getMapCheckpoints(keyNew, 2).size)
    }

    // --- Item 30.5: Optional Lightweight AiRoleHint ---

    @Test
    fun aiRoleHintIsBackwardCompatibleAndPrioritizesWithFullFallback() {
        // Legacy JSON missing "role_hint" must default cleanly to ANY
        val legacyJson = JSONObject()
            .put("id", "legacy-1")
            .put("name", "Legacy Gemini")
            .put("preset", "gemini")
            .put("base_url", AiProviderPreset.GEMINI.defaultBaseUrl)
            .put("model", "gemini-2.5-flash")
            .put("api_key", "sk-12345")
        val parsedLegacy = AiApiConfig.fromJson(legacyJson)!!
        assertEquals(AiRoleHint.ANY, parsedLegacy.roleHint)

        // Round-trip FAST and HEAVY
        val fastGroq = cfg("fast1", "Groq Fast", AiProviderPreset.GROQ, roleHint = AiRoleHint.FAST)
        val anyGemini = cfg("any1", "Gemini Any", AiProviderPreset.GEMINI, roleHint = AiRoleHint.ANY)
        val heavyDeepSeek = cfg("heavy1", "DeepSeek Heavy", AiProviderPreset.DEEPSEEK, roleHint = AiRoleHint.HEAVY)
        val fastOpenRouter = cfg("fast2", "OR Fast", AiProviderPreset.OPENROUTER, roleHint = AiRoleHint.FAST)

        assertEquals(AiRoleHint.FAST, AiApiConfig.fromJson(fastGroq.toJson())!!.roleHint)
        assertEquals(AiRoleHint.HEAVY, AiApiConfig.fromJson(heavyDeepSeek.toJson())!!.roleHint)

        val userOrder = listOf(anyGemini, heavyDeepSeek, fastGroq, fastOpenRouter)

        // FAST tasks (Ask AI / Auto-Organize): FAST first (preserving order) -> ANY -> HEAVY (all kept as fallback!)
        val fastOrdered = AiApiConfig.prioritizedFor(userOrder, AiRoleHint.FAST)
        assertEquals(listOf("fast1", "fast2", "any1", "heavy1"), fastOrdered.map { it.id })

        // HEAVY tasks (Summaries / Mind Maps): HEAVY first -> ANY -> FAST (all kept as fallback!)
        val heavyOrdered = AiApiConfig.prioritizedFor(userOrder, AiRoleHint.HEAVY)
        assertEquals(listOf("heavy1", "any1", "fast1", "fast2"), heavyOrdered.map { it.id })

        // ANY preserves user order exactly
        val anyOrdered = AiApiConfig.prioritizedFor(userOrder, AiRoleHint.ANY)
        assertEquals(listOf("any1", "heavy1", "fast1", "fast2"), anyOrdered.map { it.id })
    }

    // --- Item 34: Multi-Turn Vision Chat (completeVisionChat) ---

    @Test
    fun visionChatAttachesImageOnlyToFirstUserTurnAndRespectsGemmaSystemMerge() {
        val img1 = AiClient.ImageAttachment("BASE64_IMG_1", "image/jpeg")
        val imgDup = AiClient.ImageAttachment("BASE64_IMG_DUP", "image/jpeg")
        val turns = listOf(
            AiClient.ChatTurn("user", "Explain this equation.", listOf(img1)),
            AiClient.ChatTurn("assistant", "It is Euler's identity: \$e^{i\\pi} + 1 = 0\$."),
            // Even if a caller accidentally includes an image on a follow-up turn, it MUST be stripped!
            AiClient.ChatTurn("user", "How is it derived from Taylor series?", listOf(imgDup)),
        )

        // 1. Standard model (Gemini / OpenAI-compatible): keeps separate system message, image ONLY in first user turn
        val standardPayload = AiClient.buildChatMessagesPayload(
            model = "gemini-2.5-flash",
            systemPrompt = "You are a concise study assistant.",
            turns = turns,
        )
        assertEquals(4, standardPayload.length()) // system + 3 turns
        assertEquals("system", standardPayload.getJSONObject(0).getString("role"))
        assertEquals("You are a concise study assistant.", standardPayload.getJSONObject(0).getString("content"))

        val firstUserContent = standardPayload.getJSONObject(1).getJSONArray("content")
        assertEquals(2, firstUserContent.length())
        assertEquals("text", firstUserContent.getJSONObject(0).getString("type"))
        assertEquals("Explain this equation.", firstUserContent.getJSONObject(0).getString("text"))
        assertEquals("image_url", firstUserContent.getJSONObject(1).getString("type"))
        assertTrue(firstUserContent.getJSONObject(1).getJSONObject("image_url").getString("url").contains("BASE64_IMG_1"))

        assertEquals("assistant", standardPayload.getJSONObject(2).getString("role"))
        assertTrue(standardPayload.getJSONObject(2).get("content") is String)

        // Follow-up user turn MUST be plain text (no image_url array, no duplicate Base64!)
        val followUpUser = standardPayload.getJSONObject(3)
        assertEquals("user", followUpUser.getString("role"))
        assertTrue(followUpUser.get("content") is String)
        assertEquals("How is it derived from Taylor series?", followUpUser.getString("content"))
        assertFalse(standardPayload.toString().contains("BASE64_IMG_DUP"))

        // 2. Gemma model: NEVER emits role = "system"; merges systemPrompt into FIRST user turn only
        val gemmaPayload = AiClient.buildChatMessagesPayload(
            model = "gemma-3-27b-it",
            systemPrompt = "Answer briefly in Arabic.",
            turns = turns,
        )
        assertEquals(3, gemmaPayload.length()) // no separate system role
        for (i in 0 until gemmaPayload.length()) {
            assertFalse("Gemma payload must not contain system role", gemmaPayload.getJSONObject(i).getString("role") == "system")
        }
        val gemmaFirstParts = gemmaPayload.getJSONObject(0).getJSONArray("content")
        val gemmaFirstText = gemmaFirstParts.getJSONObject(0).getString("text")
        assertTrue(gemmaFirstText.startsWith("Answer briefly in Arabic."))
        assertTrue(gemmaFirstText.contains("Explain this equation."))
        assertEquals("image_url", gemmaFirstParts.getJSONObject(1).getString("type"))
        // Follow-up user turn must NOT repeat the system prompt or the image
        assertEquals("How is it derived from Taylor series?", gemmaPayload.getJSONObject(2).getString("content"))
    }

    @Test
    fun visionChatTrimsHistoryToMaxTurnsWhilePreservingInitialImageAndAlternatingRoles() {
        val img = AiClient.ImageAttachment("CROPPED_EQ", "image/jpeg")
        val longHistory = listOf(
            AiClient.ChatTurn("user", "U0 initial", listOf(img)),
            AiClient.ChatTurn("assistant", "A1 initial"),
            AiClient.ChatTurn("user", "U2 old"),
            AiClient.ChatTurn("assistant", "A3 old"),
            AiClient.ChatTurn("user", "U4 mid"),
            AiClient.ChatTurn("assistant", "A5 mid"),
            AiClient.ChatTurn("user", "U6 recent"),
            AiClient.ChatTurn("assistant", "A7 recent"),
            AiClient.ChatTurn("user", "U8 newest"),
        )

        // Cap at 8 turns -> preserves U0(with image) + A1 + recent turns, strictly <= 8, alternating roles
        val trimmed8 = AiClient.prepareChatTurns(longHistory, maxTurns = 8)
        assertTrue("Trimmed history must not exceed maxTurns=8 (got ${trimmed8.size})", trimmed8.size <= 8)
        assertEquals("U0 initial", trimmed8.first().text)
        assertEquals(1, trimmed8.first().images.size)
        assertEquals("U8 newest", trimmed8.last().text)
        assertTrue("No follow-up turn may carry images", trimmed8.drop(1).all { it.images.isEmpty() })
        for (i in 1 until trimmed8.size) {
            assertFalse(
                "Adjacent roles must alternate cleanly at index $i",
                trimmed8[i].role == trimmed8[i - 1].role,
            )
        }

        // Cap at 6 turns -> still preserves U0(with image), A1, and newest follow-up U8
        val trimmed6 = AiClient.prepareChatTurns(longHistory, maxTurns = 6)
        assertTrue("Trimmed history must not exceed maxTurns=6 (got ${trimmed6.size})", trimmed6.size <= 6)
        assertEquals("U0 initial", trimmed6.first().text)
        assertEquals(1, trimmed6.first().images.size)
        assertEquals("U8 newest", trimmed6.last().text)
        assertFalse(trimmed6.any { it.text == "U2 old" })
    }

    @Test
    fun completeVisionChatHandlesFallbackErrorsNoVisionAndCancellation() {
        val textOnly = cfg("t1", "DeepSeek", AiProviderPreset.DEEPSEEK, supportsVision = false)
        val groqVision = cfg("v1", "Groq Vision", AiProviderPreset.GROQ, model = "meta-llama/llama-4-scout-17b-16e-instruct", supportsVision = true)
        val gemmaVision = cfg("v2", "Gemma Vision", AiProviderPreset.GEMINI, model = "gemma-3-27b-it", supportsVision = true)
        val img = AiClient.ImageAttachment("EQ_IMG", "image/jpeg")
        val turns = listOf(
            AiClient.ChatTurn("user", "Solve this", listOf(img)),
            AiClient.ChatTurn("assistant", "Step 1: x = 2"),
            AiClient.ChatTurn("user", "Why x = 2?"),
        )

        // 1. No vision-capable config -> NoVisionApiException
        val noVisionRes = AiClient.completeVisionChatInternal(
            configs = listOf(textOnly),
            systemPrompt = "Help",
            turns = turns,
            callProvider = { _, _, _ -> Result.success("unreachable") },
        )
        assertTrue(noVisionRes.exceptionOrNull() is AiClient.NoVisionApiException)

        // 2. Primary vision provider hits 429 -> falls back seamlessly to secondary Gemma provider
        val seenProviders = ArrayList<String>()
        val seenHasSystem = HashMap<String, Boolean>()
        val fallbackRes = AiClient.completeVisionChatInternal(
            configs = listOf(textOnly, groqVision, gemmaVision),
            systemPrompt = "Be concise.",
            turns = turns,
            callProvider = { cfg, messages, hasImages ->
                assertTrue(hasImages)
                seenProviders.add(cfg.id)
                var hasSys = false
                for (i in 0 until messages.length()) {
                    if (messages.getJSONObject(i).getString("role") == "system") hasSys = true
                }
                seenHasSystem[cfg.id] = hasSys
                if (cfg.id == "v1") {
                    Result.failure(AiClient.HttpApiException(429, 2000L, "HTTP 429 (rate limit)"))
                } else {
                    Result.success("Because 2 + 2 = 4.")
                }
            },
        )
        assertTrue(fallbackRes.isSuccess)
        assertEquals(listOf("v1", "v2"), seenProviders)
        assertEquals(true, seenHasSystem["v1"])
        assertEquals(false, seenHasSystem["v2"])
        assertEquals("Because 2 + 2 = 4.", fallbackRes.getOrThrow().content)
        assertEquals("gemma-3-27b-it", fallbackRes.getOrThrow().model)

        // 3. Cancellation aborts immediately without calling providers
        val cancelledRes = AiClient.completeVisionChatInternal(
            configs = listOf(groqVision, gemmaVision),
            systemPrompt = "Be concise.",
            turns = turns,
            cancelled = { true },
            callProvider = { _, _, _ -> Result.success("should not run") },
        )
        assertTrue(cancelledRes.exceptionOrNull() is AiClient.CancelledException)
    }
}
