package com.xnotes.platform

import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiExecutionMode
import com.xnotes.settings.AiProviderPreset
import com.xnotes.settings.AiRoleHint
import com.xnotes.ui.PROVIDER_TEST_MAX_TOKENS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Targeted JVM unit tests for Wave 1 (Item #6):
 * - Resilient 2-Model Review (fallback draft + fallback reviewer, never self-reviewing).
 * - Bounded 1-shot `finish_reason == "length"` auto-continuation (no infinite loops).
 * - Checklist Audit Gap-Checker prompt.
 * - Updated `AiConfig` defaults, `nemotron` (240K) and `gemma-4` (128K) context budgets,
 *   and reasoning-safe `PROVIDER_TEST_MAX_TOKENS`.
 */
class AiResilienceWaveTest {

    private fun cfg(id: String, name: String, model: String = "model-$id") = AiApiConfig(
        id = id,
        name = name,
        preset = AiProviderPreset.OPENROUTER,
        baseUrl = AiProviderPreset.OPENROUTER.defaultBaseUrl,
        model = model,
        apiKey = "sk-test-$id",
    )

    @Test
    fun twoModelReviewFallsBackForBothDraftAndReviewerAndNeverSelfReviews() {
        val m1 = cfg("m1", "Primary")
        val m2 = cfg("m2", "Second")
        val m3 = cfg("m3", "Third")
        val calls = mutableListOf<Pair<String, Boolean>>() // (id, isReview)

        val res = AiClient.completeTextInternal(
            configs = listOf(m1, m2, m3),
            mode = AiExecutionMode.TWO_MODEL_REVIEW,
            systemPrompt = "sys",
            userPrompt = "usr",
            reviewSystemPrompt = "rev-sys",
            reviewPromptForReviewer = { draft, reviewer ->
                calls.add(reviewer.id to true)
                "audit:$draft"
            },
            callProvider = { cfg, sys, _ ->
                val isReview = sys == "rev-sys"
                if (!isReview) calls.add(cfg.id to false)
                when {
                    // Draft: m1 fails, m2 succeeds
                    !isReview && cfg.id == "m1" -> Result.failure(IOException("m1 down"))
                    !isReview && cfg.id == "m2" -> Result.success(AiClient.RawCompletion("Draft by m2", "stop"))
                    // Review: m1 fails again, m3 succeeds; m2 must NEVER be asked to review itself!
                    isReview && cfg.id == "m1" -> Result.failure(IOException("m1 still down"))
                    isReview && cfg.id == "m3" -> Result.success(AiClient.RawCompletion("Refined by m3", "stop"))
                    else -> Result.failure(AssertionError("Unexpected call: ${cfg.id} isReview=$isReview"))
                }
            },
        ).getOrThrow()

        assertEquals("Refined by m3", res.content)
        assertTrue(res.wasReviewed)
        assertEquals("m3", res.config.id)
        assertEquals("Second → reviewed by Third", res.providerLabel)
        assertFalse("Draft author m2 must never review itself", calls.contains("m2" to true))
    }

    @Test
    fun twoModelReviewTriesThirdModelWhenSecondReviewerFails() {
        val m1 = cfg("m1", "Writer")
        val m2 = cfg("m2", "BrokenReviewer")
        val m3 = cfg("m3", "BackupReviewer")

        val res = AiClient.completeTextInternal(
            configs = listOf(m1, m2, m3),
            mode = AiExecutionMode.TWO_MODEL_REVIEW,
            systemPrompt = "sys",
            userPrompt = "usr",
            reviewSystemPrompt = "rev-sys",
            reviewPromptBuilder = { "review $it" },
            callProvider = { cfg, sys, _ ->
                if (sys == "sys") {
                    Result.success(AiClient.RawCompletion("Initial draft", "stop"))
                } else if (cfg.id == "m2") {
                    Result.failure(AiClient.HttpApiException(429, null, "HTTP 429"))
                } else {
                    Result.success(AiClient.RawCompletion("Audited draft", "stop"))
                }
            },
        ).getOrThrow()

        assertEquals("Audited draft", res.content)
        assertTrue(res.wasReviewed)
        assertEquals("m3", res.config.id)
        assertEquals("Writer → reviewed by BackupReviewer", res.providerLabel)
    }

    @Test
    fun finishReasonLengthTriggersAtMostOneAutoContinuation() {
        val m1 = cfg("m1", "DeepModel")
        var callCount = 0

        // Case 1: Continuation completes cleanly ("stop") -> merged & wasLengthTruncated == false
        val okRes = AiClient.completeTextInternal(
            configs = listOf(m1),
            mode = AiExecutionMode.FALLBACK,
            systemPrompt = "sys",
            userPrompt = "usr",
            autoContinueOnLength = true,
            callProvider = { _, _, _ ->
                callCount++
                if (callCount == 1) {
                    Result.success(AiClient.RawCompletion("Part 1", "length"))
                } else {
                    Result.success(AiClient.RawCompletion("Part 2", "stop"))
                }
            },
        ).getOrThrow()

        assertEquals(2, callCount)
        assertEquals("Part 1Part 2", okRes.content)
        assertFalse(okRes.wasLengthTruncated)

        // Case 2: Both initial and continuation hit "length" -> stops at 2 calls (1 continuation max) & marks truncated
        var loopCount = 0
        val truncRes = AiClient.completeTextInternal(
            configs = listOf(m1),
            mode = AiExecutionMode.FALLBACK,
            systemPrompt = "sys",
            userPrompt = "usr",
            autoContinueOnLength = true,
            callProvider = { _, _, _ ->
                loopCount++
                Result.success(AiClient.RawCompletion("Chunk $loopCount", "length"))
            },
        ).getOrThrow()

        assertEquals("Must cap at strictly 1 continuation attempt", 2, loopCount)
        assertEquals("Chunk 1Chunk 2", truncRes.content)
        assertTrue(truncRes.wasLengthTruncated)
    }

    @Test
    fun extractChoiceResultParsesFinishReason() {
        val json = """{"choices":[{"finish_reason":"length","message":{"content":"Partial answer"}}]}"""
        val parsed = AiClient.extractChoiceResult(json)
        assertEquals("Partial answer", parsed.content)
        assertEquals("length", parsed.finishReason)
    }

    @Test
    fun aiConfigContextBudgetsAndDefaultsAreUpdated() {
        assertFalse(AiProviderPreset.GEMINI.defaultModel.contains("gemini-2.5-flash"))
        assertFalse(AiProviderPreset.OPENROUTER.defaultModel.contains("gemini-2.5-flash"))

        val nemotron = AiApiConfig(
            name = "Nemotron",
            preset = AiProviderPreset.CUSTOM,
            baseUrl = "https://openrouter.ai/api/v1",
            model = "nvidia/nemotron-3-ultra-550b-a55b:free",
            apiKey = "sk-test",
            roleHint = AiRoleHint.HEAVY,
        )
        assertEquals(240_000, nemotron.effectiveMaxContextChars())

        val gemma4 = AiApiConfig(
            name = "Gemma 4",
            preset = AiProviderPreset.CUSTOM,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            model = "gemma-4-31b-it",
            apiKey = "AIza-test",
        )
        assertEquals(128_000, gemma4.effectiveMaxContextChars())

        assertTrue(
            "PROVIDER_TEST_MAX_TOKENS must be within 128..256 for reasoning models",
            PROVIDER_TEST_MAX_TOKENS in 128..256,
        )
    }

    @Test
    fun gapCheckerPromptUsesChecklistAuditStyle() {
        val reviewer = cfg("r1", "Nemotron", "nvidia/nemotron-3.5-super-vl:free")
        val prompt = AiStudyGenerator.buildGapCheckerReviewPrompt(
            kind = AiStudyGenerator.StudyOutputKind.SUMMARY,
            draft = "Short draft",
            synthesizedSource = "Full lecture text with F = ma and Ohm's law.",
            outlineSkeleton = "",
            customFocus = "",
            reviewer = reviewer,
            outputMaxTokens = 4000,
        )
        assertTrue(prompt.contains("Checklist Audit"))
        assertTrue(prompt.contains("Headings & Sections"))
        assertTrue(prompt.contains("Laws, Rules & Formulas"))
        assertTrue(prompt.contains("Definitions & Key Terms"))
        assertTrue(prompt.contains("Tables & Comparisons"))
        assertTrue(prompt.contains("Worked Examples"))
    }
}
