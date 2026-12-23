package com.xnotes.platform

import com.xnotes.platform.AiMarkdownCache.AiMarkdownCacheCore
import com.xnotes.platform.AiMarkdownCache.CacheStorage
import com.xnotes.platform.AiMarkdownCache.CachedDocMeta
import com.xnotes.platform.AiMarkdownCache.CachedPage
import com.xnotes.platform.AiMarkdownCache.MapCheckpoint
import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiProviderPreset
import com.xnotes.ui.MdPreviewBlock
import com.xnotes.ui.parseMarkdownPreviewBlocks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Targeted JVM unit tests for Phase 13B maintenance & hardening fixes:
 * - `MarkdownPreviewUi` `$$` single-line multi-formula & unclosed multi-line safety
 * - `AiErrorKind.NO_READABLE_TEXT` classification
 * - `AiMarkdownCache.enforceSizeLimit(protectedCheckpointKey)` active checkpoint protection
 * - `AiStudyGenerator` preserving first real API error over sibling cancellation in parallel runs
 * - `AiStudyGenerator.pickSecondaryParallelProvider` context-budget check in `StudyOutputKind.BOTH`
 */
class Wave2BHardeningTest {

    private class CheckpointAndDocFakeStorage : CacheStorage {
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
            checkpoints.values.forEach { it.entries.removeIf { (_, cp) -> cp.updatedAt < cutoffTimestampMs } }
            checkpoints.entries.removeIf { it.value.isEmpty() }
        }
        override fun listMapCheckpointKeysOldestFirst(): List<String> =
            checkpoints.entries.sortedBy { e -> e.value.values.minOfOrNull { it.updatedAt } ?: Long.MAX_VALUE }.map { it.key }
        override fun totalApproxBytes(): Long =
            pages.values.sumOf { m -> m.values.sumOf { it.markdownText.length.toLong() * 2L } } +
                checkpoints.values.sumOf { m -> m.values.sumOf { it.condensedText.length.toLong() * 2L } }
    }

    private fun cfg(
        id: String,
        name: String,
        preset: AiProviderPreset = AiProviderPreset.GEMINI,
        maxContextChars: Int = preset.defaultMaxContextChars,
    ) = AiApiConfig(
        id = id,
        name = name,
        preset = preset,
        baseUrl = preset.defaultBaseUrl,
        model = preset.defaultModel,
        apiKey = "sk-test-$id",
        maxContextChars = maxContextChars,
    )

    // --- MarkdownPreviewUi $$ fixes ---

    @Test
    fun markdownPreview_twoInlineDoubleDollarFormulasOnOneLineStayParagraph() {
        val md = "${'$'}${'$'}a${'$'}${'$'} and ${'$'}${'$'}b${'$'}${'$'}"
        val blocks = parseMarkdownPreviewBlocks(md)
        assertEquals(1, blocks.size)
        assertTrue("Expected Paragraph, got $blocks", blocks[0] is MdPreviewBlock.Paragraph)
        assertEquals(md, (blocks[0] as MdPreviewBlock.Paragraph).text)

        // Single valid display block still parses as MathBlock
        val single = "${'$'}${'$'}E = mc^2${'$'}${'$'}"
        val singleBlocks = parseMarkdownPreviewBlocks(single)
        assertEquals(1, singleBlocks.size)
        assertEquals(MdPreviewBlock.MathBlock("E = mc^2"), singleBlocks[0])
    }

    @Test
    fun markdownPreview_unclosedDoubleDollarDoesNotSwallowDocumentOrCrossCodeFence() {
        val unclosedAtEof = """
            ${'$'}${'$'}
            x = 1 + 2

            ## Next Heading

            Important paragraph that must NOT be swallowed.
        """.trimIndent()
        val blocksEof = parseMarkdownPreviewBlocks(unclosedAtEof)
        assertTrue("Unclosed $$ must NOT produce a MathBlock", blocksEof.none { it is MdPreviewBlock.MathBlock })
        assertTrue(blocksEof.any { it is MdPreviewBlock.Heading && it.text == "Next Heading" })
        assertTrue(blocksEof.any { it is MdPreviewBlock.Paragraph && it.text.contains("Important paragraph") })

        val separatedByFence = """
            ${'$'}${'$'}
            unclosed formula
            ```kotlin
            val keepMe = 42
            ```
            ${'$'}${'$'}
        """.trimIndent()
        val blocksFence = parseMarkdownPreviewBlocks(separatedByFence)
        assertTrue("Unclosed $$ before code fence must NOT swallow fence", blocksFence.none { it is MdPreviewBlock.MathBlock })
        assertTrue(blocksFence.any { it is MdPreviewBlock.CodeBlock && it.code.contains("val keepMe = 42") })

        // Valid multi-line opener `$$formula` followed by closing `$$` MUST parse as MathBlock
        val validMulti = """
            ${'$'}${'$'}a^2 + b^2
            = c^2
            ${'$'}${'$'}
        """.trimIndent()
        val multiBlocks = parseMarkdownPreviewBlocks(validMulti)
        assertEquals(1, multiBlocks.size)
        assertEquals(MdPreviewBlock.MathBlock("a^2 + b^2\n= c^2"), multiBlocks[0])
    }

    // --- AiErrorKind.NO_READABLE_TEXT ---

    @Test
    fun aiErrorClassifier_classifiesNoReadableTextSeparatelyFromNetworkAndUnknown() {
        val explicit = AiUserException(AiErrorKind.NO_READABLE_TEXT, "Blank extracted markdown")
        assertEquals(AiErrorKind.NO_READABLE_TEXT, AiErrorClassifier.classify(explicit))
        assertFalse(AiErrorClassifier.isTransientNetworkError(explicit))
        assertFalse(AiErrorClassifier.isRetryableError(explicit))
        assertTrue(AiErrorClassifier.defaultMessageFor(AiErrorKind.NO_READABLE_TEXT).contains("Smart Hybrid"))

        val legacyMsg = IllegalStateException("No readable text was extracted from the selected file(s).")
        assertEquals(AiErrorKind.NO_READABLE_TEXT, AiErrorClassifier.classify(legacyMsg))
    }

    // --- AiMarkdownCache.enforceSizeLimit(protectedCheckpointKey) ---

    @Test
    fun aiMarkdownCache_enforceSizeLimitNeverSelfEvictsActiveProtectedCheckpointKey() {
        var now = 1_000L
        val storage = CheckpointAndDocFakeStorage()
        // Tiny budget (500 bytes): active checkpoint alone (600 bytes) exceeds budget!
        val cache = AiMarkdownCacheCore(storage = storage, maxBytes = 500L, nowProvider = { now += 10; now })

        // Old cached doc + old checkpoint
        cache.prepareOrResumeDoc("doc://old", "fast_local", 10L, 1L, "", 1)
        cache.savePage("doc://old", "fast_local", 0, "h", "D".repeat(150), "local")
        val oldKey = AiMarkdownCache.buildMapCheckpointKey("old", 1, 2, "BRIEF", "ENGLISH", "none")
        cache.saveMapCheckpoint(oldKey, 0, 2, "O".repeat(150))

        // Active checkpoint exceeds maxBytes all by itself
        val activeKey = AiMarkdownCache.buildMapCheckpointKey("active", 1, 4, "BALANCED", "ENGLISH", "none")
        cache.saveMapCheckpoint(activeKey, 0, 4, "A".repeat(300))

        cache.enforceSizeLimit(protectedCheckpointKey = activeKey)

        // Old checkpoint and old doc are evicted to free space, while activeKey MUST survive!
        assertTrue("Old checkpoint should be evicted", cache.getMapCheckpoints(oldKey, 2).isEmpty())
        assertNull("Old doc should be evicted before active checkpoint", cache.getCompleteDoc("doc://old", "fast_local", 10L, 1L))
        val survived = cache.getMapCheckpoints(activeKey, 4)
        assertEquals(1, survived.size)
        assertEquals("A".repeat(300), survived[0])
    }

    // --- AiStudyGenerator parallel error vs cancellation race & BOTH context check ---

    @Test
    fun aiStudyGenerator_runParallelPairPreservesFirstRealErrorOverSiblingCancellation() {
        val started = CountDownLatch(2)
        val thrown = runCatching {
            AiStudyGenerator.runParallelPair(
                cancelled = { false },
                first = { _ ->
                    started.countDown()
                    started.await(2, TimeUnit.SECONDS)
                    throw AiUserException(AiErrorKind.RATE_LIMIT, "Simulated HTTP 429")
                },
                second = { cancelCheck ->
                    started.countDown()
                    val deadline = System.currentTimeMillis() + 2_000L
                    while (!cancelCheck() && System.currentTimeMillis() < deadline) {
                        Thread.sleep(5L)
                    }
                    throw AiClient.CancelledException()
                },
            )
        }.exceptionOrNull()

        assertNotNull(thrown)
        assertTrue("Expected AiUserException(RATE_LIMIT), got $thrown", thrown is AiUserException)
        assertEquals(AiErrorKind.RATE_LIMIT, (thrown as AiUserException).kind)
    }

    @Test
    fun aiStudyGenerator_executeLevelChunksParallelPreservesFirstRealErrorOverLevelAbort() {
        val p1 = cfg("p1", "Gemini", AiProviderPreset.GEMINI, maxContextChars = 400_000)
        val p2 = cfg("p2", "Groq", AiProviderPreset.GROQ, maxContextChars = 80_000)
        // Chunk 0 exceeds Groq's safe context budget so only p1 runs it (no lock contention on p2),
        // while Chunk 1 runs concurrently on p2 (orderPos=1 -> startIdx=1) and aborts on levelAbort.
        val largeChunk0 = "Physics lecture notes and derivations. ".repeat(1_800) // ~70,200 chars
        val bothRunning = CountDownLatch(2)

        val thrown = runCatching {
            AiStudyGenerator.executeLevelChunksParallel(
                chunks = listOf(largeChunk0, "Small Chunk 1"),
                aiConfigs = listOf(p1, p2),
                targetMaxTokens = 1000,
                cancelled = { false },
                callChunkWithProvider = { idx, _, _, _, cancelCheck ->
                    bothRunning.countDown()
                    bothRunning.await(2, TimeUnit.SECONDS)
                    if (idx == 0) {
                        Result.failure(AiClient.HttpApiException(401, null, "Unauthorized key"))
                    } else {
                        val deadline = System.currentTimeMillis() + 2_000L
                        while (!cancelCheck() && System.currentTimeMillis() < deadline) {
                            Thread.sleep(5L)
                        }
                        Result.failure(AiClient.CancelledException())
                    }
                },
            )
        }.exceptionOrNull()

        assertNotNull(thrown)
        assertTrue("Expected AiUserException(AUTH), got $thrown", thrown is AiUserException)
        assertEquals(AiErrorKind.AUTH, (thrown as AiUserException).kind)
    }

    @Test
    fun aiStudyGenerator_pickSecondaryParallelProviderRespectsContextWindow() {
        val gemini = cfg("p1", "Gemini", AiProviderPreset.GEMINI, maxContextChars = 400_000)
        val groq = cfg("p2", "Groq", AiProviderPreset.GROQ, maxContextChars = 80_000)
        val openRouter = cfg("p3", "OpenRouter", AiProviderPreset.OPENROUTER, maxContextChars = 240_000)

        val bigSource = "Detailed physics lecture notes and equations. ".repeat(2_000) // ~92,000 chars

        // When Groq (80K) is second and OpenRouter (240K) is third -> skips Groq, picks OpenRouter!
        val picked = AiStudyGenerator.pickSecondaryParallelProvider(
            usable = listOf(gemini, groq, openRouter),
            synthesizedSource = bigSource,
            targetMaxTokens = 3600,
        )
        assertEquals("p3", picked?.id)

        // When only Gemini + Groq exist and source exceeds Groq -> returns null (sequential fallback!)
        val none = AiStudyGenerator.pickSecondaryParallelProvider(
            usable = listOf(gemini, groq),
            synthesizedSource = bigSource,
            targetMaxTokens = 3600,
        )
        assertNull(none)

        // Small source fits Groq -> picks Groq cleanly!
        val smallPicked = AiStudyGenerator.pickSecondaryParallelProvider(
            usable = listOf(gemini, groq),
            synthesizedSource = "Short chapter summary text.",
            targetMaxTokens = 2000,
        )
        assertEquals("p2", smallPicked?.id)
    }
}
