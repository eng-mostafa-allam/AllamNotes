package com.xnotes.platform

import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiProviderPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentMarkdownUtilsTest {

    @Test
    fun naturalSortOrdersMultiDigitAndArabicIndicNumeralsCorrectly() {
        val files = listOf("Lec 10.pdf", "Lec 2.pdf", "Lec 1.pdf", "Lec 11.pdf", "Lec 3.pdf")
        val sorted = files.sortedWith(DocumentMarkdownUtils::naturalCompare)
        assertEquals(listOf("Lec 1.pdf", "Lec 2.pdf", "Lec 3.pdf", "Lec 10.pdf", "Lec 11.pdf"), sorted)

        val arabicFiles = listOf("محاضرة ١٠.pdf", "محاضرة ٢.pdf", "محاضرة ١.pdf")
        val sortedAr = arabicFiles.sortedWith(DocumentMarkdownUtils::naturalCompare)
        assertEquals(listOf("محاضرة ١.pdf", "محاضرة ٢.pdf", "محاضرة ١٠.pdf"), sortedAr)
    }

    @Test
    fun nfkcNormalizationConvertsArabicPresentationFormsToStandardLetters() {
        // Arabic Presentation Forms-B ligature Lam-Alef + isolated forms
        val presentation = "\uFEFB\u0628 \uFEE1\uFEAE\uFEA3\uFE92\uFE8E"
        val normalized = DocumentMarkdownUtils.normalizeExtractedText(presentation)
        assertTrue("Normalized text should contain standard Arabic letters", normalized.contains("لا"))
        assertFalse("Should not contain control characters", normalized.contains('\r'))
    }

    @Test
    fun garbledArabicAndScanDetectorIdentifiesCorruptedTextAndAcceptsCleanText() {
        // Clean Arabic lecture paragraph -> NOT garbled
        val cleanArabic = "تُعرف ميكانيكا الموائع بأنها فرع الفيزياء الذي يدرس سلوك السوائل والغازات في حالتي السكون والحركة وتطبيقاتها الهندسية."
        assertFalse("Clean Arabic text must not be flagged as garbled", DocumentMarkdownUtils.isGarbledText(cleanArabic))

        // Clean English paragraph -> NOT garbled
        val cleanEnglish = "Maxwell's equations form the foundation of classical electromagnetism, classical optics, and electric circuits."
        assertFalse("Clean English text must not be flagged as garbled", DocumentMarkdownUtils.isGarbledText(cleanEnglish))

        // Disconnected single Arabic letters (common broken PDF CMap) -> GARBLED
        val brokenSpacedArabic = "ا ل ف ي ز ي ا ء ا ل ك ه ر ب ا ئ ي ة و ا ل م غ ن ا ط ي س ي ة"
        assertTrue("Disconnected spaced Arabic letters must be detected as garbled", DocumentMarkdownUtils.isGarbledText(brokenSpacedArabic))

        // High U+FFFD / Private Use Area characters -> GARBLED
        val brokenPua = "Lecture \uFFFD\uFFFD\uE001\uE002\uE003\uFFFD equations"
        assertTrue("High replacement/PUA glyph ratio must be detected as garbled", DocumentMarkdownUtils.isGarbledText(brokenPua))

        // Sparse scanned page -> needs Vision in SMART_HYBRID
        assertTrue(
            "Nearly empty scanned page needs Vision",
            DocumentMarkdownUtils.pageNeedsVisionHybrid("Page 1", null, 595f, 842f),
        )

        // Clean text page with NO large image -> local extraction suffices
        assertFalse(
            "Clean text page without large image should not invoke Vision",
            DocumentMarkdownUtils.pageNeedsVisionHybrid(cleanEnglish, null, 595f, 842f),
        )

        // Clean text page WITH a prominent diagram covering > 25% of page -> needs Vision
        val bigDiagram = floatArrayOf(50f, 100f, 500f, 500f) // 450*400 = 180k / 500k = 36%
        assertTrue(
            "Page with large diagram should invoke Vision in SMART_HYBRID",
            DocumentMarkdownUtils.pageNeedsVisionHybrid(cleanEnglish, bigDiagram, 595f, 842f),
        )
    }

    @Test
    fun arabicAwareTokenEstimatorAccountsForHigherArabicTokenDensity() {
        val english = "a".repeat(350) // ~100 tokens at 3.5 chars/token
        val arabic = "م".repeat(200)  // ~100 tokens at 2.0 chars/token
        assertEquals(100, DocumentMarkdownUtils.estimateTokens(english))
        assertEquals(100, DocumentMarkdownUtils.estimateTokens(arabic))
        assertTrue(DocumentMarkdownUtils.isPredominantlyArabic("مقدمة في هندسة الاتصالات والأنظمة الرقمية"))
        assertFalse(DocumentMarkdownUtils.isPredominantlyArabic("Introduction to Digital Communication Systems"))

        // Arabic budget must be stricter than English budget for the same API config
        val cfg = AiApiConfig(
            id = "test",
            preset = AiProviderPreset.GROQ,
            name = "Groq",
            baseUrl = "https://api.groq.com/openai/v1",
            model = "llama-3.3-70b-versatile",
            apiKey = "k",
            maxContextChars = 80_000,
        )
        val enBudget = AiStudyGenerator.computeEffectiveInputBudgetChars(cfg, "Hello world ".repeat(500))
        val arBudget = AiStudyGenerator.computeEffectiveInputBudgetChars(cfg, "مادة هندسة الاتصالات ".repeat(500))
        assertTrue("Arabic char budget ($arBudget) must be smaller than English budget ($enBudget)", arBudget < enBudget)
    }

    @Test
    fun visionBatchResponseParserSplitsMultiplePagesCleanly() {
        val response = """
            <<<PAGE 2>>>
            ## Circuit Analysis
            - Ohm's Law: ${'$'}V = I R${'$'}
            <<<END_PAGE 2>>>

            <<<PAGE 5>>>
            ## ملخص المحاضرة
            - قانون كيرشوف للجهد
            <<<END_PAGE 5>>>
        """.trimIndent()

        val parsed = DocumentMarkdownUtils.parseVisionBatchResponse(response, listOf(2, 5))
        assertEquals(2, parsed.size)
        assertTrue(parsed[2]!!.contains("Ohm's Law"))
        assertTrue(parsed[5]!!.contains("قانون كيرشوف"))
    }
}
