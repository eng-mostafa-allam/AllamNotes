package com.xnotes.platform

import com.xnotes.core.FakeTextMeasurer
import com.xnotes.core.geometry.Pt
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.TextItem
import com.xnotes.core.model.autoTextColorForPaper
import com.xnotes.core.model.reflowTextForPaper
import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiProviderPreset
import com.xnotes.settings.AiRoleHint
import com.xnotes.settings.Preferences
import com.xnotes.ui.StudySaveFormat
import com.xnotes.ui.sanitizeStudySaveStem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Focused JVM unit tests for Wave 3 (Phase 14):
 * - Item 33: AI error diagnostics (provider tag + 429/401 beating fallback 404), Gemma system-prompt
 *   merging, Groq Vision batch size = 1, preset model suggestions, and curated recommended list builder.
 * - Items 1 & 24 Phase 2: `autoTextColorForPaper`, `reflowTextForPaper`, `Preferences.lastMindMapSaveFormat`,
 *   and `.xcanvas` save format handling in `StudyResultUi`.
 */
class Wave3Test {

    // --- Item 33: Error Diagnostics & Provider Priority ---

    @Test
    fun errorFormatterAttachesProviderNameAndPrioritizesRateLimitOverFallback404() {
        val primary429 = AiClient.HttpApiException(429, 2000L, "HTTP 429 (quota exceeded)")
        val fallback404 = AiClient.HttpApiException(404, null, "HTTP 404 (model not found)")

        val combined = AiErrorClassifier.choosePrimaryFailure(
            listOf(
                "Gemini 4 Hydrogen (gemini-4-hydrogen)" to primary429,
                "Groq (bad-model-id)" to fallback404,
            ),
        )
        assertEquals(AiErrorKind.RATE_LIMIT, combined.kind)
        assertEquals("Gemini 4 Hydrogen (gemini-4-hydrogen)", combined.providerName)
        assertEquals(AiErrorKind.MODEL_NOT_FOUND, combined.secondaryKind)
        assertEquals("Groq (bad-model-id)", combined.secondaryProvider)

        val formatted = AiErrorClassifier.formatWithProvider(combined)
        assertTrue("Primary provider/model tag must appear: $formatted", formatted.contains("gemini-4-hydrogen"))
        assertTrue("Secondary 404 fallback hint must appear briefly: $formatted", formatted.contains("404") && formatted.contains("bad-model-id"))
        assertFalse("Must never dump raw ' | ' exception chains", formatted.contains(" | "))

        // Auth failure also beats fallback 404
        val authVs404 = AiErrorClassifier.choosePrimaryFailure(
            listOf(
                "Gemini (gemini-3.8-flash)" to AiClient.HttpApiException(401, null, "HTTP 401 (bad key)"),
                "OpenRouter (missing-model)" to fallback404,
            ),
        )
        assertEquals(AiErrorKind.AUTH, authVs404.kind)
        val formattedAuth = AiErrorClassifier.formatWithProvider(authVs404)
        assertTrue(formattedAuth.contains("gemini-3.8-flash"))
        assertTrue(formattedAuth.contains("404") && formattedAuth.contains("missing-model"))

        // Standalone 404 still includes the failing model name
        val lone404 = AiErrorClassifier.choosePrimaryFailure(listOf("Groq (missing-xyz)" to fallback404))
        assertEquals(AiErrorKind.MODEL_NOT_FOUND, lone404.kind)
        assertTrue(AiErrorClassifier.formatWithProvider(lone404).contains("missing-xyz"))
    }

    // --- Item 33: Gemma System-Prompt Compatibility ---

    @Test
    fun gemmaModelsMergeSystemPromptIntoUserMessageForTextAndVision() {
        // 1. Gemma text-only
        val gemmaText = AiClient.buildMessagesPayload(
            model = "gemma-4-31b-it",
            systemPrompt = "You are a strict summarizer.",
            userPrompt = "Summarize chapter 1.",
            images = emptyList(),
        )
        assertEquals(1, gemmaText.length())
        val msg0 = gemmaText.getJSONObject(0)
        assertEquals("user", msg0.getString("role"))
        val content = msg0.getString("content")
        assertTrue(content.startsWith("You are a strict summarizer."))
        assertTrue(content.contains("Summarize chapter 1."))

        // 2. Gemma Vision (images)
        val gemmaVision = AiClient.buildMessagesPayload(
            model = "google/Gemma-4-31b-it",
            systemPrompt = "Extract exact markdown.",
            userPrompt = "Transcribe this page.",
            images = listOf(AiClient.ImageAttachment("AAA", "Page 1")),
        )
        assertEquals(1, gemmaVision.length())
        assertEquals("user", gemmaVision.getJSONObject(0).getString("role"))
        val parts = gemmaVision.getJSONObject(0).getJSONArray("content")
        val textPart = parts.getJSONObject(0).getString("text")
        assertTrue(textPart.startsWith("Extract exact markdown."))
        assertTrue(textPart.contains("Transcribe this page."))
        assertEquals("image_url", parts.getJSONObject(1).getString("type"))

        // 3. Non-Gemma keeps standard system + user roles
        val geminiMsgs = AiClient.buildMessagesPayload(
            model = "gemini-4-hydrogen",
            systemPrompt = "System rules.",
            userPrompt = "User question.",
            images = emptyList(),
        )
        assertEquals(2, geminiMsgs.length())
        assertEquals("system", geminiMsgs.getJSONObject(0).getString("role"))
        assertEquals("user", geminiMsgs.getJSONObject(1).getString("role"))
    }

    // --- Item 33: Groq Vision Single-Image Batching ---

    @Test
    fun groqFirstVisionProviderForcesSingleImageBatchSize() {
        val groqVision = AiApiConfig(
            name = "Groq Vision",
            preset = AiProviderPreset.GROQ,
            baseUrl = AiProviderPreset.GROQ.defaultBaseUrl,
            model = "qwen/qwen3.8-27b",
            apiKey = "gsk_test",
            supportsVision = true,
        )
        val geminiVision = AiApiConfig(
            name = "Gemini",
            preset = AiProviderPreset.GEMINI,
            baseUrl = AiProviderPreset.GEMINI.defaultBaseUrl,
            model = "gemini-4-hydrogen",
            apiKey = "AIza_test",
            supportsVision = true,
        )
        val groqTextOnly = groqVision.copy(id = "g-text", supportsVision = false)

        assertEquals(1, DocumentMarkdownExtractor.visionBatchSizeFor(listOf(groqVision, geminiVision)))
        assertEquals(3, DocumentMarkdownExtractor.visionBatchSizeFor(listOf(groqTextOnly, geminiVision)))
        assertEquals(3, DocumentMarkdownExtractor.visionBatchSizeFor(listOf(geminiVision, groqVision)))
    }

    // --- Item 33: Suggested Models & Recommended List Builder ---

    @Test
    fun suggestedModelsAndRecommendedListRespectSavedKeysOnly() {
        assertEquals(4, AiProviderPreset.GEMINI.suggestedModels().size)
        assertTrue(AiProviderPreset.GEMINI.suggestedModels().none { it.model.contains("gemini-2.5-flash") })
        assertEquals(2, AiProviderPreset.GROQ.suggestedModels().size)
        assertEquals(3, AiProviderPreset.OPENROUTER.suggestedModels().size)
        assertTrue(AiProviderPreset.OPENROUTER.suggestedModels().any { it.model == "nvidia/nemotron-3-ultra-550b-a55b:free" })
        assertEquals(2, AiProviderPreset.DEEPSEEK.suggestedModels().size)
        assertTrue(AiProviderPreset.CUSTOM.suggestedModels().isEmpty())

        val existing = listOf(
            AiApiConfig(name = "Old Gemini", preset = AiProviderPreset.GEMINI, baseUrl = AiProviderPreset.GEMINI.defaultBaseUrl, model = "gemini-3.8-flash", apiKey = "AIza_mykey"),
            AiApiConfig(name = "My DeepSeek", preset = AiProviderPreset.DEEPSEEK, baseUrl = AiProviderPreset.DEEPSEEK.defaultBaseUrl, model = "deepseek-chat", apiKey = "sk-ds"),
            AiApiConfig(name = "Old OpenRouter", preset = AiProviderPreset.OPENROUTER, baseUrl = AiProviderPreset.OPENROUTER.defaultBaseUrl, model = "openrouter/free", apiKey = "sk-or"),
        )
        assertTrue(AiApiConfig.hasRecommendedSeedKeys(existing))
        val curated = AiApiConfig.buildRecommendedList(existing)

        // Gemini (3) + OpenRouter (2) + preserved DeepSeek (1) = 6; NO Groq invented since user has no Groq key!
        assertEquals(6, curated.size)
        assertEquals(
            listOf(
                "gemini-4-hydrogen",
                "gemini-3.8-flash",
                "gemma-4-31b-it",
                "nvidia/nemotron-3-ultra-550b-a55b:free",
                "nvidia/nemotron-3.5-super-vl:free",
                "deepseek-chat",
            ),
            curated.map { it.model },
        )
        assertEquals("AIza_mykey", curated[0].apiKey)
        assertEquals(AiRoleHint.FAST, curated[0].roleHint)
        assertTrue(curated[0].supportsVision)
        assertTrue(curated[2].supportsVision)
        assertFalse(curated[3].supportsVision)
        assertEquals(AiRoleHint.HEAVY, curated[3].roleHint)
        assertEquals("sk-or", curated[3].apiKey)
        assertTrue(curated[4].supportsVision)
        assertEquals("sk-or", curated[4].apiKey)
        assertEquals("sk-ds", curated[5].apiKey)

        // When user has ONLY DeepSeek, hasRecommendedSeedKeys is false
        assertFalse(AiApiConfig.hasRecommendedSeedKeys(listOf(existing[1])))
    }

    // --- Items 1 & 24 Phase 2: Paper Contrast autoTextColor & Mind Map .xcanvas Prefs ---

    @Test
    fun autoTextColorAdaptsToPaperBrightnessAndPreventsInvisibleWhiteTextOnWhitePaper() {
        val whitePaper = Rgba(255, 255, 255, 255)
        val darkPaper = Rgba(22, 24, 28, 255)

        val onWhite = autoTextColorForPaper(whitePaper)
        val onDark = autoTextColorForPaper(darkPaper)
        assertTrue("Light paper must yield dark ink", onWhite.r < 60 && onWhite.g < 60 && onWhite.b < 60)
        assertTrue("Dark paper must yield light ink", onDark.r > 200 && onDark.g > 200 && onDark.b > 200)

        // Simulate a TextItem created without a paper-bound autoColor (defaults to light #ECECEC)
        val measurer = FakeTextMeasurer()
        val autoCard = TextItem(Pt.ZERO, width = 200.0, text = "Auto card", rgba = null, measurer = measurer)
        val redCard = TextItem(Pt.ZERO, width = 200.0, text = "Red card", rgba = Rgba(210, 30, 30, 255), measurer = measurer)
        assertEquals(TextItem.DEFAULT_COLOR, autoCard.rgba)

        reflowTextForPaper(listOf(autoCard, redCard), whitePaper)
        assertEquals("Auto-color TextItem must flip to dark ink on white paper", onWhite, autoCard.rgba)
        assertNotEquals("Explicit color TextItem must NOT be overwritten", onWhite, redCard.rgba)
        assertEquals(Rgba(210, 30, 30, 255), redCard.rgba)
    }

    @Test
    fun mindMapSaveFormatPreferenceDefaultsToXcanvasAndPersistsIndependently() {
        val defaults = Preferences()
        assertEquals("xcanvas", defaults.lastMindMapSaveFormat)
        assertEquals("pdf", defaults.lastStudySaveFormat)

        val custom = Preferences(lastStudySaveFormat = "xnote", lastMindMapSaveFormat = "pdf")
        val back = Preferences.fromJson(custom.toJson())
        assertEquals("xnote", back.lastStudySaveFormat)
        assertEquals("pdf", back.lastMindMapSaveFormat)

        assertEquals(StudySaveFormat.CANVAS, StudySaveFormat.fromId("xcanvas", allowCanvas = true))
        assertEquals(StudySaveFormat.PDF, StudySaveFormat.fromId("xcanvas", allowCanvas = false))
        assertEquals("Lecture_Map", sanitizeStudySaveStem("Lecture_Map.xcanvas", "Fallback"))
    }
}
