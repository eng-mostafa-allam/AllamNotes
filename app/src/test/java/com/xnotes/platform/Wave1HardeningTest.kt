package com.xnotes.platform

import com.xnotes.core.FakeTextMeasurer
import com.xnotes.platform.AiMarkdownCache.AiMarkdownCacheCore
import com.xnotes.platform.AiMarkdownCache.CacheStorage
import com.xnotes.platform.AiMarkdownCache.CachedDocMeta
import com.xnotes.platform.AiMarkdownCache.CachedPage
import com.xnotes.platform.AiStudyGenerator.DetailLevel
import com.xnotes.platform.AiStudyGenerator.OfflineOutlineSource
import com.xnotes.platform.AiStudyGenerator.StudyOutputKind
import com.xnotes.platform.DocumentMarkdownExtractor.OutlineItem
import com.xnotes.platform.DocumentMarkdownExtractor.PageRange
import com.xnotes.platform.DocumentMarkdownExtractor.VisionPendingPage
import com.xnotes.platform.DriveFolderSyncEngine.BaseFile
import com.xnotes.platform.DriveFolderSyncEngine.LocalFileNode
import com.xnotes.platform.DriveFolderSyncEngine.PreviewActionKind
import com.xnotes.platform.DriveFolderSyncEngine.PreviewFilter
import com.xnotes.platform.DriveFolderSyncEngine.RemoteFileNode
import com.xnotes.platform.DriveFolderSyncEngine.RemoteFolderNode
import com.xnotes.platform.DriveFolderSyncEngine.ToctouDecision
import com.xnotes.platform.MindMapCanvasBuilder.LayoutDirection
import com.xnotes.platform.MindMapTreeParser.MindMapNode
import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiProviderPreset
import com.xnotes.settings.Preferences
import com.xnotes.settings.Settings
import com.xnotes.ui.MdPreviewBlock
import com.xnotes.ui.parseMarkdownPreviewBlocks
import com.xnotes.ui.parseValidatedPageRange
import com.xnotes.ui.sanitizeStudySaveStem
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.StringReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive JVM unit test suite covering Wave 1 Stability, Safety & Core AI UX Hardening
 * (Items 1-fast, 4, 5, 7, 8, 9, 11, 12, 13, 14, 17, 19, 20).
 */
class Wave1HardeningTest {

    private class FakeCacheStorage : CacheStorage {
        private val docs = LinkedHashMap<Pair<String, String>, CachedDocMeta>()
        private val pages = LinkedHashMap<Pair<String, String>, MutableMap<Int, CachedPage>>()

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
            pages.values.sumOf { m -> m.values.sumOf { it.markdownText.length.toLong() * 2L } }
        override fun counts(): Pair<Int, Int> = docs.size to pages.values.sumOf { it.size }
        override fun clearAll() { docs.clear(); pages.clear() }
    }

    // --- Item 11: Vision Cache Poisoning Prevention ---

    @Test
    fun parseVisionBatchResponseRejectsUnmarkedMultiPageDumpAndHallucinatedPages() {
        // Multi-page response missing ALL markers must return emptyMap (never poison page 1!)
        val unmarked = "Page 2 content here\nPage 5 content here"
        assertTrue(
            "Unmarked multi-page response must return empty map so pages are retried individually",
            DocumentMarkdownUtils.parseVisionBatchResponse(unmarked, listOf(2, 5, 8)).isEmpty(),
        )

        // Partial markers + hallucinated page 99 -> only valid requested pages kept
        val partial = """
            <<<PAGE 2>>>
            Valid page 2 text
            <<<END_PAGE 2>>>
            <<<PAGE 99>>>
            Hallucinated page
            <<<END_PAGE 99>>>
        """.trimIndent()
        val parsed = DocumentMarkdownUtils.parseVisionBatchResponse(partial, listOf(2, 5))
        assertEquals(mapOf(2 to "Valid page 2 text"), parsed)
        assertFalse("Omitted page 5 must not be present", parsed.containsKey(5))

        // Single page with empty markers-only output -> emptyMap (not empty string!)
        assertTrue(
            DocumentMarkdownUtils.parseVisionBatchResponse("<<<PAGE 3>>>   <<<END_PAGE 3>>>", listOf(3)).isEmpty(),
        )

        // Multi-page response with trailing chatter after <<<END_PAGE N>>> must NOT leak chatter into page markdown
        val chattyMulti = """
            Here are your pages:
            <<<PAGE 1>>>
            Actual page 1 text
            <<<END_PAGE 1>>>
            Now moving to page 2:
            <<<PAGE 2>>>
            Actual page 2 text
            <<<END_PAGE 2>>>
            Let me know if you want anything else!
        """.trimIndent()
        assertEquals(
            mapOf(1 to "Actual page 1 text", 2 to "Actual page 2 text"),
            DocumentMarkdownUtils.parseVisionBatchResponse(chattyMulti, listOf(1, 2)),
        )

        // Single-page retry with preamble and postscript around markers extracts cleanly
        val chattySingle = "Sure!\n<<<PAGE 5>>>\nClean single page\n<<<END_PAGE 5>>>\nDone!"
        assertEquals(
            mapOf(5 to "Clean single page"),
            DocumentMarkdownUtils.parseVisionBatchResponse(chattySingle, listOf(5)),
        )
    }

    @Test
    fun processVisionBatchPersistsSucceededPagesEagerlyBeforeMidRetryCancel() {
        val batch = listOf(
            VisionPendingPage(0, "b1", "fb1", "", "h1"),
            VisionPendingPage(1, "b2", "fb2", "", "h2"),
            VisionPendingPage(2, "b3", "fb3", "", "h3"),
        )
        val cancelFlag = AtomicBoolean(false)
        val persisted = ArrayList<Int>()
        var threwCancel = false
        try {
            DocumentMarkdownExtractor.processVisionBatch(
                batch = batch,
                cancelled = { cancelFlag.get() },
                runBatch = { sub ->
                    if (sub.size > 1) {
                        Result.success(mapOf(1 to "P1 OK", 3 to "P3 OK"))
                    } else {
                        cancelFlag.set(true)
                        Result.failure(AiClient.CancelledException())
                    }
                },
                onPageReady = { outcome -> persisted.add(outcome.pageIndex) },
            )
        } catch (_: AiClient.CancelledException) {
            threwCancel = true
        }
        assertTrue("Cancellation must propagate", threwCancel)
        assertEquals(
            "Already-succeeded pages 0 and 2 must be persisted via onPageReady before retry cancels",
            listOf(0, 2),
            persisted,
        )
    }

    @Test
    fun processVisionBatchRetriesMissingPagesIndividuallyAndMarksFailuresAsLocalFallback() {
        val batch = listOf(
            VisionPendingPage(0, "b64_1", "fallback_1", "", "h1"),
            VisionPendingPage(1, "b64_2", "fallback_2", "note_2", "h2"),
            VisionPendingPage(2, "b64_3", "fallback_3", "", "h3"),
        )
        val calls = ArrayList<List<Int>>()
        val outcome = DocumentMarkdownExtractor.processVisionBatch(
            batch = batch,
            cancelled = { false },
            runBatch = { sub ->
                val nums = sub.map { it.pageIndex + 1 }
                calls.add(nums)
                when (nums) {
                    // Initial 3-page batch only returns page 1; omits pages 2 and 3!
                    listOf(1, 2, 3) -> Result.success(mapOf(1 to "Vision Page 1"))
                    // Individual retry for page 2 succeeds!
                    listOf(2) -> Result.success(mapOf(2 to "Vision Page 2"))
                    // Individual retry for page 3 fails (network/429)!
                    listOf(3) -> Result.failure(RuntimeException("HTTP 429 rate limit"))
                    else -> Result.success(emptyMap())
                }
            },
        )

        // Must have attempted the 3-page batch, then retried missing page 2 and page 3 individually
        assertEquals(listOf(listOf(1, 2, 3), listOf(2), listOf(3)), calls)
        assertEquals(2, outcome.visionPagesUsed)
        assertNotNull(outcome.warning)

        val byPage = outcome.results.associateBy { it.pageIndex }
        assertEquals(AiMarkdownCache.SOURCE_VISION, byPage[0]!!.sourceKind)
        assertEquals("Vision Page 1", byPage[0]!!.markdownText)

        assertEquals(AiMarkdownCache.SOURCE_VISION, byPage[1]!!.sourceKind)
        assertTrue(byPage[1]!!.markdownText.contains("Vision Page 2"))
        assertTrue(byPage[1]!!.markdownText.contains("note_2"))

        // Failed page 3 MUST be marked local_fallback, NEVER "vision"!
        assertEquals(AiMarkdownCache.SOURCE_LOCAL_FALLBACK, byPage[2]!!.sourceKind)
        assertEquals("fallback_3", byPage[2]!!.markdownText)
        assertFalse(byPage[2]!!.usedVision)
    }

    @Test
    fun processVisionBatchHandlesSinglePageEmptyAndFullBatchFailureWithoutPoisoning() {
        // 1. Single-page empty response -> 1 attempt only, stored as local_fallback (never "vision")
        var singleAttempts = 0
        val singleOutcome = DocumentMarkdownExtractor.processVisionBatch(
            batch = listOf(VisionPendingPage(4, "b64", "loc_5", "", "h5")),
            cancelled = { false },
            runBatch = {
                singleAttempts++
                Result.success(emptyMap())
            },
        )
        assertEquals(1, singleAttempts)
        assertEquals(0, singleOutcome.visionPagesUsed)
        assertEquals(AiMarkdownCache.SOURCE_LOCAL_FALLBACK, singleOutcome.results.single().sourceKind)

        // 2. Full batch network failure -> all saved as local_fallback, warning populated
        val failOutcome = DocumentMarkdownExtractor.processVisionBatch(
            batch = listOf(
                VisionPendingPage(0, "b1", "loc1", "", "h1"),
                VisionPendingPage(1, "b2", "loc2", "", "h2"),
            ),
            cancelled = { false },
            runBatch = { Result.failure(RuntimeException("Offline")) },
        )
        assertEquals(0, failOutcome.visionPagesUsed)
        assertTrue(failOutcome.results.all { it.sourceKind == AiMarkdownCache.SOURCE_LOCAL_FALLBACK })
        assertTrue(failOutcome.warning!!.contains("Offline"))
    }

    @Test
    fun cacheExcludesLocalFallbackPagesOnResumeWhenVisionApiIsAvailable() {
        var clock = 1000L
        val cache = AiMarkdownCacheCore(FakeCacheStorage(), nowProvider = { clock++ })
        cache.prepareOrResumeDoc("doc://scan", "smart_hybrid", 2048L, 9000L, "[]", 3)
        cache.savePage("doc://scan", "smart_hybrid", 0, "h0", "Good vision", AiMarkdownCache.SOURCE_VISION)
        cache.savePage("doc://scan", "smart_hybrid", 1, "h1", "", AiMarkdownCache.SOURCE_LOCAL_FALLBACK)
        cache.savePage("doc://scan", "smart_hybrid", 2, "h2", "Clean text", AiMarkdownCache.SOURCE_LOCAL)

        // With Vision API available (excludeLocalFallback = true): page 1 is NOT a cache hit!
        val resumedWithVision = cache.prepareOrResumeDoc(
            "doc://scan", "smart_hybrid", 2048L, 9000L, "[]", 3, excludeLocalFallback = true,
        )
        assertEquals(setOf(0, 2), resumedWithVision.keys)
        assertEquals(2 to 3, cache.countValidCachedPages("doc://scan", "smart_hybrid", 2048L, 9000L, excludeLocalFallback = true))
        assertNull(cache.getCompleteDoc("doc://scan", "smart_hybrid", 2048L, 9000L, excludeLocalFallback = true))

        // Without Vision API (offline): all 3 entries still count
        val resumedOffline = cache.prepareOrResumeDoc(
            "doc://scan", "smart_hybrid", 2048L, 9000L, "[]", 3, excludeLocalFallback = false,
        )
        assertEquals(3, resumedOffline.size)
        assertNotNull(cache.getCompleteDoc("doc://scan", "smart_hybrid", 2048L, 9000L, excludeLocalFallback = false))

        // Page wanting Vision when no Vision API was configured yet MUST be tagged SOURCE_LOCAL_FALLBACK
        // (never SOURCE_LOCAL / "local_canvas") so adding a Vision API later retries it automatically!
        assertEquals(AiMarkdownCache.SOURCE_LOCAL_FALLBACK, DocumentMarkdownExtractor.resolveLocalOnlySourceKind(pageWantsVision = true))
        assertEquals(AiMarkdownCache.SOURCE_LOCAL, DocumentMarkdownExtractor.resolveLocalOnlySourceKind(pageWantsVision = false))
        assertEquals(
            AiMarkdownCache.SOURCE_LOCAL_FALLBACK,
            DocumentMarkdownExtractor.resolveLocalOnlySourceKind(pageWantsVision = true, normalLocalKind = "local_canvas"),
        )
        assertEquals(
            "local_canvas",
            DocumentMarkdownExtractor.resolveLocalOnlySourceKind(pageWantsVision = false, normalLocalKind = "local_canvas"),
        )
    }

    // --- Item 20: Cache Invalid Metadata Guard ---

    @Test
    fun cacheRejectsZeroOrNegativeFileSizeAndMtime() {
        val cache = AiMarkdownCacheCore(FakeCacheStorage())
        // Seed valid cache first
        cache.prepareOrResumeDoc("doc://saf", "fast_local", 500L, 12345L, "", 1)
        cache.savePage("doc://saf", "fast_local", 0, "h", "Old text", AiMarkdownCache.SOURCE_LOCAL)
        assertNotNull(cache.getCompleteDoc("doc://saf", "fast_local", 500L, 12345L))

        // Querying with 0L size or 0L mtime must NEVER match!
        assertEquals(0 to 0, cache.countValidCachedPages("doc://saf", "fast_local", 0L, 12345L))
        assertEquals(0 to 0, cache.countValidCachedPages("doc://saf", "fast_local", 500L, 0L))
        assertNull(cache.getCompleteDoc("doc://saf", "fast_local", 0L, 0L))
        assertTrue(cache.prepareOrResumeDoc("doc://saf", "fast_local", 0L, 0L, "", 1).isEmpty())
        // Even calling again with (0L, 0L) must still miss (never matches 0L == 0L)
        assertTrue(cache.prepareOrResumeDoc("doc://saf", "fast_local", 0L, 0L, "", 1).isEmpty())
        assertEquals(0 to 0, cache.countValidCachedPages("doc://saf", "fast_local", 0L, 0L))
    }

    // --- Item 12: Map-Reduce Context Budget & Hierarchical Reduce ---

    @Test
    fun splitMarkdownChunksNeverExceedsBudgetEvenBeyondFourteenChunksOrGiantLine() {
        val chunkBudget = 600
        // Build 30 distinct sections (~15,000 chars -> ~25+ chunks, well above legacy MAX_MAP_CHUNKS = 14)
        val bigDoc = buildString {
            for (i in 1..30) {
                append("## Chapter $i\n")
                append("Detailed physics lecture explanation for section $i. ".repeat(10))
                append("\n\n")
            }
            // Add a single giant unbroken line exceeding chunkBudget!
            append("GiantLineWithoutNewlines ".repeat(80))
        }
        val chunks = AiStudyGenerator.splitMarkdownChunks(bigDoc, chunkBudget)
        assertTrue("Expected > 14 chunks without unsafe coalescing, got ${chunks.size}", chunks.size > 14)
        for ((idx, c) in chunks.withIndex()) {
            assertTrue(
                "Chunk $idx length (${c.length}) MUST NEVER exceed chunkBudget ($chunkBudget)",
                c.length <= chunkBudget,
            )
        }
    }

    @Test
    fun condenseToBudgetRunsHierarchicalReduceWhenLevelOneExceedsPrimaryBudget() {
        val primaryBudget = 1200
        val chunkBudget = 700
        val hugeSource = (1..12).joinToString("\n\n") { i ->
            "## Part $i\n" + "Lecture details and equations for topic $i. ".repeat(15)
        }
        val levelsSeen = LinkedHashSet<Int>()
        val result = AiStudyGenerator.condenseToBudget(
            sourceMarkdown = hugeSource,
            primaryBudgetChars = primaryBudget,
            chunkBudgetChars = chunkBudget,
            baseMaxTokens = 1000,
        ) { level, idx, _, chunkText, _ ->
            levelsSeen.add(level)
            assertTrue("Every input chunk must stay <= chunkBudget", chunkText.length <= chunkBudget)
            // Level 1 produces 350 chars per chunk (too big in aggregate -> forces Level 2!), Level 2 shrinks cleanly
            if (level == 1) "Summary L1 #$idx: " + "fact ".repeat(65) else "Compact L2 #$idx: core points"
        }

        assertTrue("Hierarchical Level 2 reduce must have executed", 2 in levelsSeen)
        assertTrue(
            "Final synthesized source (${result.length}) must fit within primaryBudget ($primaryBudget)",
            result.length <= primaryBudget,
        )

        // Also test non-shrinking misbehaving model -> final safety clamp still enforces primaryBudget!
        val clamped = AiStudyGenerator.condenseToBudget(
            sourceMarkdown = "word ".repeat(600),
            primaryBudgetChars = 800,
            chunkBudgetChars = 400,
            baseMaxTokens = 500,
        ) { _, _, _, chunkText, _ ->
            // Returns text just as long as input (refuses to condense)
            chunkText
        }
        assertTrue("Hard clamp must guarantee result <= primaryBudget", clamped.length <= 800)

        // Small baseMaxTokens (< 380) must NOT throw IllegalArgumentException
        val tinyMax = AiStudyGenerator.condenseToBudget(
            sourceMarkdown = "word ".repeat(400),
            primaryBudgetChars = 600,
            chunkBudgetChars = 300,
            baseMaxTokens = 200,
        ) { _, idx, _, _, targetMaxTokens ->
            assertTrue("targetMaxTokens ($targetMaxTokens) must respect baseMaxTokens <= 200", targetMaxTokens in 1..200)
            "Tiny #$idx"
        }
        assertTrue(tinyMax.length <= 600)

        // English 15k intro followed by Arabic body -> head+mid+tail sampling detects Arabic and tightens budget
        val cfg = AiApiConfig(
            id = "id",
            preset = AiProviderPreset.GROQ,
            name = "G",
            baseUrl = "https://api.groq.com/openai/v1",
            model = "m",
            apiKey = "k",
            maxContextChars = 80_000,
        )
        val pureEnglish = "English technical prose explaining fluid mechanics. ".repeat(1200)
        val englishIntroArabicBody = "English cover page and TOC text. ".repeat(500) +
            "شرح تفصيلي لميكانيكا الموائع والدوائر الكهربية والقوانين الهندسية الأساسية. ".repeat(800)
        val enBudget = AiStudyGenerator.computeEffectiveInputBudgetChars(cfg, pureEnglish)
        val mixedBudget = AiStudyGenerator.computeEffectiveInputBudgetChars(cfg, englishIntroArabicBody)
        assertTrue(
            "Arabic body after >12k English intro ($mixedBudget) must get tighter budget than pure English ($enBudget)",
            mixedBudget < enBudget,
        )
    }

    // --- Item 13: Drive Sync TOCTOU Guards ---

    @Test
    fun driveToctouGuardsDetectRemoteAndLocalMutationsBeforeDestructiveOps() {
        val plannedRemote = RemoteFileNode("d1", "p1", "Lec.pdf", md5 = "abc123", size = 5000L, modified = 1000L)
        val identicalLive = GoogleDriveApi.DriveNode("d1", "Lec.pdf", "application/pdf", "abc123", 1000L, 5000L, listOf("p1"), trashed = false)
        assertEquals(ToctouDecision.PROCEED, DriveFolderSyncEngine.verifyRemoteUnchanged(identicalLive, plannedRemote, allowAlreadyGone = false))

        // Remote MD5 updated on another device after Preview -> DEFER_CHANGED
        assertEquals(
            ToctouDecision.DEFER_CHANGED,
            DriveFolderSyncEngine.verifyRemoteUnchanged(identicalLive.copy(md5Checksum = "fff999"), plannedRemote, allowAlreadyGone = true),
        )
        // Remote modifiedTime bumped -> DEFER_CHANGED
        assertEquals(
            ToctouDecision.DEFER_CHANGED,
            DriveFolderSyncEngine.verifyRemoteUnchanged(identicalLive.copy(modifiedTimeMs = 2000L), plannedRemote, allowAlreadyGone = true),
        )
        // Remote trashed on Drive: ALREADY_GONE for TrashRemoteFile, DEFER_CHANGED for UploadUpdateFile
        assertEquals(
            ToctouDecision.ALREADY_GONE,
            DriveFolderSyncEngine.verifyRemoteUnchanged(identicalLive.copy(trashed = true), plannedRemote, allowAlreadyGone = true),
        )
        assertEquals(
            ToctouDecision.DEFER_CHANGED,
            DriveFolderSyncEngine.verifyRemoteUnchanged(null, plannedRemote, allowAlreadyGone = false),
        )

        // Remote renamed or moved during Preview -> DEFER_CHANGED
        assertEquals(
            ToctouDecision.DEFER_CHANGED,
            DriveFolderSyncEngine.verifyRemoteUnchanged(identicalLive.copy(name = "Renamed.pdf"), plannedRemote, allowAlreadyGone = true),
        )
        assertEquals(
            ToctouDecision.DEFER_CHANGED,
            DriveFolderSyncEngine.verifyRemoteUnchanged(identicalLive.copy(parents = listOf("otherFolder")), plannedRemote, allowAlreadyGone = true),
        )

        // Remote folder trash TOCTOU: must DEFER if any live child remains (e.g. deferred child file or new remote upload!)
        val plannedFolder = RemoteFolderNode("f1", "driveRoot", "Physics", modified = 1000L, depth = 1)
        val liveFolder = GoogleDriveApi.DriveNode("f1", "Physics", GoogleDriveApi.MIME_FOLDER, "", 1000L, 0L, listOf("driveRoot"), trashed = false)
        assertEquals(
            ToctouDecision.PROCEED,
            DriveFolderSyncEngine.verifyRemoteFolderSafeToTrash(liveFolder, plannedFolder, emptyList()),
        )
        assertEquals(
            ToctouDecision.DEFER_CHANGED,
            DriveFolderSyncEngine.verifyRemoteFolderSafeToTrash(liveFolder, plannedFolder, listOf(identicalLive)),
        )
        assertEquals(
            ToctouDecision.PROCEED,
            DriveFolderSyncEngine.verifyRemoteFolderSafeToTrash(liveFolder, plannedFolder, listOf(identicalLive.copy(trashed = true))),
        )
        assertEquals(
            ToctouDecision.DEFER_CHANGED,
            DriveFolderSyncEngine.verifyRemoteFolderSafeToTrash(liveFolder.copy(name = "Physics Renamed"), plannedFolder, emptyList()),
        )
        assertEquals(
            ToctouDecision.ALREADY_GONE,
            DriveFolderSyncEngine.verifyRemoteFolderSafeToTrash(liveFolder.copy(trashed = true), plannedFolder, emptyList()),
        )

        // Local meta verification
        assertEquals(ToctouDecision.PROCEED, DriveFolderSyncEngine.verifyLocalUnchanged(1000L to 5000L, 1000L, 5000L, allowAlreadyGone = false))
        assertEquals(ToctouDecision.DEFER_CHANGED, DriveFolderSyncEngine.verifyLocalUnchanged(2000L to 5000L, 1000L, 5000L, allowAlreadyGone = true))
        assertEquals(ToctouDecision.DEFER_CHANGED, DriveFolderSyncEngine.verifyLocalUnchanged(1000L to 6200L, 1000L, 5000L, allowAlreadyGone = true))
        assertEquals(ToctouDecision.ALREADY_GONE, DriveFolderSyncEngine.verifyLocalUnchanged(null, 1000L, 5000L, allowAlreadyGone = true))
        assertEquals(ToctouDecision.DEFER_CHANGED, DriveFolderSyncEngine.verifyLocalUnchanged(null, 1000L, 5000L, allowAlreadyGone = false))
    }

    // --- Item 14: Drive Preview Ordering & Filters ---

    @Test
    fun driveSyncPreviewPlacesDeletionsAndConflictsAtTopEvenWithOverSixtyUploads() {
        val localFiles = ArrayList<LocalFileNode>()
        for (i in 1..70) {
            localFiles.add(LocalFileNode("root/New_$i.pdf", "root", "New_$i.pdf", 100, 200, "m_$i"))
        }
        // Add an annotated local file deleted on Drive, a plain local file deleted on Drive, and a conflict
        localFiles.add(LocalFileNode("root/AnnDel.pdf", "root", "AnnDel.pdf", 300, 100, "m_ann", isAnnotatedPdf = true))
        localFiles.add(LocalFileNode("root/PlainDel.pdf", "root", "PlainDel.pdf", 100, 100, "m_pln", isAnnotatedPdf = false))
        localFiles.add(LocalFileNode("root/BothEdit.pdf", "root", "BothEdit.pdf", 400, 300, "m_loc_new", isAnnotatedPdf = false))

        val baseFiles = listOf(
            BaseFile("root/AnnDel.pdf", "root", "dAnn", "driveRoot", "AnnDel.pdf", "AnnDel.pdf", "m_ann", "m_ann", 100, 100, 300, 100),
            BaseFile("root/PlainDel.pdf", "root", "dPln", "driveRoot", "PlainDel.pdf", "PlainDel.pdf", "m_pln", "m_pln", 100, 100, 100, 100),
            BaseFile("root/RemDel.pdf", "root", "dRem", "driveRoot", "RemDel.pdf", "RemDel.pdf", "m_rem", "m_rem", 100, 100, 100, 100),
            BaseFile("root/BothEdit.pdf", "root", "dBoth", "driveRoot", "BothEdit.pdf", "BothEdit.pdf", "m_old", "m_old", 100, 100, 200, 100),
        )
        val remoteFiles = listOf(
            RemoteFileNode("dRem", "driveRoot", "RemDel.pdf", "m_rem", 100, 100),
            RemoteFileNode("dBoth", "driveRoot", "BothEdit.pdf", "m_rem_new", 500, 400),
        )

        val plan = DriveFolderSyncEngine.buildSyncPlan(
            scopeKey = "s",
            treeUri = "t",
            rootLocalId = "root",
            rootLocalName = "Notes",
            rootDriveId = "driveRoot",
            isInitialSync = false,
            baseFolders = emptyList(),
            baseFiles = baseFiles,
            localFolders = emptyList(),
            localFiles = localFiles,
            remoteFolders = emptyList(),
            remoteFiles = remoteFiles,
        )

        assertEquals(74, plan.previewItems.size)
        // First 4 items MUST be the 3 deletions (annotated local delete #0!) followed by the conflict (#3)
        assertEquals(PreviewActionKind.TRASH_LOCAL_FILE, plan.previewItems[0].kind)
        assertEquals("AnnDel.pdf", plan.previewItems[0].title)
        assertTrue(plan.previewItems[0].hasLocalAnnotations)
        assertEquals(PreviewActionKind.TRASH_LOCAL_FILE, plan.previewItems[1].kind)
        assertEquals(PreviewActionKind.TRASH_REMOTE_FILE, plan.previewItems[2].kind)
        assertEquals(PreviewActionKind.CONFLICT, plan.previewItems[3].kind)
        assertEquals(PreviewActionKind.UPLOAD_NEW, plan.previewItems[4].kind)

        // Filter helpers match accurately
        assertEquals(3, plan.previewItems.count { it.kind.matchesFilter(PreviewFilter.DELETE) })
        assertEquals(1, plan.previewItems.count { it.kind.matchesFilter(PreviewFilter.CONFLICT) })
        assertEquals(70, plan.previewItems.count { it.kind.matchesFilter(PreviewFilter.UPLOAD) })
    }

    // --- Item 17: Immediate AI Cancel Disconnects Stalled HttpURLConnection ---

    @Test
    fun abortActiveRequestUnblocksStalledAiHttpCallPromptly() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = CountDownLatch(1)
        val serverThread = Thread {
            runCatching {
                server.accept().use { sock ->
                    accepted.countDown()
                    // Intentionally stall forever without sending a response
                    Thread.sleep(20_000L)
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val cfg = AiApiConfig(
                id = "local-stall",
                preset = AiProviderPreset.CUSTOM,
                name = "StallTest",
                baseUrl = "http://127.0.0.1:${server.localPort}",
                model = "test-model",
                apiKey = "test-key",
            )
            val cancelled = AtomicBoolean(false)
            val resultRef = AtomicReference<Result<String>?>(null)
            val doneLatch = CountDownLatch(1)
            val startMs = System.currentTimeMillis()

            Thread {
                val r = AiClient.callSingleWithRetry(
                    config = cfg,
                    systemPrompt = "sys",
                    userPrompt = "hello",
                    readTimeoutMs = 30_000,
                    cancelled = { cancelled.get() },
                )
                resultRef.set(r)
                doneLatch.countDown()
            }.apply { isDaemon = true; start() }

            assertTrue("Client should connect to local test server", accepted.await(5, TimeUnit.SECONDS))
            Thread.sleep(150L) // Ensure client is blocked reading response headers

            cancelled.set(true)
            AiClient.abortActiveRequest()

            assertTrue("Stalled AI HTTP call must unblock promptly upon Cancel", doneLatch.await(4, TimeUnit.SECONDS))
            val elapsedMs = System.currentTimeMillis() - startMs
            assertTrue("Cancel should complete well under 30s timeout (took ${elapsedMs}ms)", elapsedMs < 5_000L)
            assertTrue(
                "Cancelled call must return CancelledException, got ${resultRef.get()?.exceptionOrNull()}",
                resultRef.get()?.exceptionOrNull() is AiClient.CancelledException,
            )
        } finally {
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun abortActiveRequestOnlyDisconnectsCancelledCallerAndSparesConcurrentCaller() {
        val serverA = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverB = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val acceptedA = CountDownLatch(1)
        val acceptedB = CountDownLatch(1)
        val releaseB = CountDownLatch(1)

        val threadA = Thread {
            runCatching {
                serverA.accept().use {
                    acceptedA.countDown()
                    Thread.sleep(15_000L)
                }
            }
        }.apply { isDaemon = true; start() }

        val threadB = Thread {
            runCatching {
                serverB.accept().use { sock ->
                    acceptedB.countDown()
                    // Wait until A is cancelled, then send a valid OpenAI JSON response to B!
                    releaseB.await(5, TimeUnit.SECONDS)
                    val json = """{"choices":[{"message":{"content":"Alive B"}}]}"""
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.toByteArray().size}\r\nConnection: close\r\n\r\n$json"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val cfgA = AiApiConfig(id = "a", preset = AiProviderPreset.CUSTOM, name = "A", baseUrl = "http://127.0.0.1:${serverA.localPort}", model = "m", apiKey = "k")
            val cfgB = AiApiConfig(id = "b", preset = AiProviderPreset.CUSTOM, name = "B", baseUrl = "http://127.0.0.1:${serverB.localPort}", model = "m", apiKey = "k")
            val cancelA = AtomicBoolean(false)
            val cancelB = AtomicBoolean(false)
            val resA = AtomicReference<Result<String>?>(null)
            val resB = AtomicReference<Result<String>?>(null)
            val doneA = CountDownLatch(1)
            val doneB = CountDownLatch(1)

            Thread {
                resA.set(AiClient.callSingleWithRetry(cfgA, "s", "a", readTimeoutMs = 20_000, cancelled = { cancelA.get() }))
                doneA.countDown()
            }.apply { isDaemon = true; start() }

            Thread {
                resB.set(AiClient.callSingleWithRetry(cfgB, "s", "b", readTimeoutMs = 20_000, cancelled = { cancelB.get() }))
                doneB.countDown()
            }.apply { isDaemon = true; start() }

            assertTrue(acceptedA.await(5, TimeUnit.SECONDS))
            assertTrue(acceptedB.await(5, TimeUnit.SECONDS))
            Thread.sleep(150L)

            // Cancel ONLY A -> A aborts immediately while B stays alive and succeeds!
            cancelA.set(true)
            AiClient.abortActiveRequest()
            assertTrue("Caller A should abort promptly", doneA.await(4, TimeUnit.SECONDS))
            assertTrue(resA.get()?.exceptionOrNull() is AiClient.CancelledException)

            releaseB.countDown()
            assertTrue("Unrelated caller B should still complete cleanly", doneB.await(4, TimeUnit.SECONDS))
            assertEquals("Alive B", resB.get()?.getOrNull())
        } finally {
            runCatching { serverA.close() }
            runCatching { serverB.close() }
            threadA.interrupt()
            threadB.interrupt()
        }
    }

    @Test
    fun studyResultDraftPersistsAcrossMinimizeAndClearsOnDismiss() {
        val started = AiStudyJobManager.start(
            kind = AiStudyJobManager.JobKind.STUDY_SUMMARY,
            title = "Draft Test",
        ) { _, _ -> "ok" }
        assertTrue("Expected test job to start cleanly", started)
        // Wait for tiny job to complete
        val deadline = System.currentTimeMillis() + 5_000L
        while (AiStudyJobManager.state.value !is AiStudyJobManager.AiJobState.Completed && System.currentTimeMillis() < deadline) {
            Thread.sleep(15L)
        }
        val completed = AiStudyJobManager.state.value as AiStudyJobManager.AiJobState.Completed
        val draft = AiStudyJobManager.StudyResultDraft(
            activeTab = 1,
            summaryMarkdown = "# Edited Summary",
            mindMapMarkdown = "# Edited Map\n## Branch A",
            summaryFileName = "Custom Summary Name",
            mindMapFileName = "Custom Map Name",
            layoutDirection = LayoutDirection.RTL,
        )
        AiStudyJobManager.updateStudyDraft(completed.jobId, draft)
        assertEquals(draft, AiStudyJobManager.getStudyDraft(completed.jobId))
        AiStudyJobManager.dismiss(completed.jobId)
        assertNull("Draft must be cleared on dismiss", AiStudyJobManager.getStudyDraft(completed.jobId))
    }

    // --- Item 19: Truncation Detection at Character Ceiling ---

    @Test
    fun readBoundedUtf8DetectsTruncationAccuratelyAtBoundary() {
        val tmp = File.createTempFile("bounded_read_", ".md").apply { deleteOnExit() }
        tmp.writeText("A".repeat(100), Charsets.UTF_8)

        val exact = AiStudyGenerator.readBoundedUtf8(tmp, 100)
        assertEquals(100, exact.text.length)
        assertFalse("File of exact maxChars must NOT report truncated", exact.wasTruncated)

        val over = AiStudyGenerator.readBoundedUtf8(tmp, 99)
        assertEquals(99, over.text.length)
        assertTrue("File exceeding maxChars by 1 char MUST report wasTruncated = true", over.wasTruncated)

        val under = AiStudyGenerator.readBoundedUtf8(tmp, 150)
        assertEquals(100, under.text.length)
        assertFalse(under.wasTruncated)
    }

    // --- Item 4: Page Range Validation, Clamping & Cache Probe ---

    @Test
    fun pageRangeValidationClampingAndOutlineFilteringWorkCleanly() {
        assertEquals(2..6, PageRange(3, 7).toZeroBasedRange(20))
        assertEquals(4..9, PageRange(5, 999).toZeroBasedRange(10))
        assertTrue(PageRange(1, 5).toZeroBasedRange(0).isEmpty())

        assertEquals(null to true, parseValidatedPageRange(false, "abc", "xyz", 10))
        assertEquals(null to true, parseValidatedPageRange(true, "1", "10", 10)) // full range normalizes to null
        assertEquals(PageRange(3, 8) to true, parseValidatedPageRange(true, "3", "8", 10))
        assertEquals(null to false, parseValidatedPageRange(true, "8", "3", 10))
        assertEquals(null to false, parseValidatedPageRange(true, "0", "5", 10))
        assertEquals(null to false, parseValidatedPageRange(true, "1", "11", 10))
        // Arabic-Indic & Eastern-Arabic digits must work cleanly on Arabic tablet keyboards
        assertEquals(PageRange(3, 7) to true, parseValidatedPageRange(true, "٣", "٧", 10))
        assertEquals(PageRange(2, 9) to true, parseValidatedPageRange(true, "۲", "۹", 10))

        // Streaming O(1)-RAM manifest page count for dense .xnote files (no full JSONObject DOM!)
        val sampleManifest = """
            {
              "version": 1,
              "title": "Dense Note",
              "pages": [
                {"width": 595.0, "height": 842.0, "items": [{"kind": "stroke", "pts": [[1.0, 2.0, 0.5], [3.0, 4.0, 0.6]]}]},
                {"width": 595.0, "height": 842.0, "items": []},
                {"width": 595.0, "height": 842.0, "items": []}
              ],
              "bookmarks": []
            }
        """.trimIndent()
        assertEquals(3, DocumentMarkdownExtractor.countManifestPagesStreaming(StringReader(sampleManifest)))

        // Study filename sanitization (Item 6)
        assertEquals("Ch 1_2_ Fluid Mechanics", sanitizeStudySaveStem("Ch 1/2: Fluid Mechanics.Pdf", "Fallback"))
        assertEquals("Fallback_Name", sanitizeStudySaveStem("   .pdf  ", "Fallback/Name"))

        val outlines = listOf(
            OutlineItem("Ch 1", page = 0, level = 0),
            OutlineItem("Ch 2", page = 5, level = 0),
            OutlineItem("Ch 3", page = 12, level = 0),
        )
        val filtered = DocumentMarkdownExtractor.filterOutlinesForRange(outlines, 4..9, isPartialRange = true)
        assertEquals(listOf("Ch 2"), filtered.map { it.title })

        // Cache count within a specific page range
        val cache = AiMarkdownCacheCore(FakeCacheStorage())
        cache.prepareOrResumeDoc("doc://book", "fast_local", 1000L, 5000L, "", 20)
        cache.savePage("doc://book", "fast_local", 4, "h4", "p5", AiMarkdownCache.SOURCE_LOCAL)
        cache.savePage("doc://book", "fast_local", 5, "h5", "p6", AiMarkdownCache.SOURCE_LOCAL)
        cache.savePage("doc://book", "fast_local", 15, "h15", "p16", AiMarkdownCache.SOURCE_LOCAL)
        assertEquals(
            2 to 6,
            cache.countValidCachedPages("doc://book", "fast_local", 1000L, 5000L, pageRange0Based = 4..9),
        )
    }

    // --- Item 5: Formatted Markdown Preview Block Parser ---

    @Test
    fun markdownPreviewParserRecognizesHeadingsTablesCalloutsCodeMathAndBullets() {
        val sample = """
            # Fluid Mechanics
            ## Key Equations
            - **Density:** ${'$'}\rho = m/V${'$'}
            1. First law

            > [!IMPORTANT]
            > Remember unit conversions!

            | Property | Symbol | Unit |
            | --- | --- | --- |
            | Pressure | P | Pa |
            | Viscosity | mu | Pa.s |

            $$
            P + \frac{1}{2}\rho v^2 = \text{const}
            $$

            ```kotlin
            val x = 42
            ```

            ---
            Plain concluding paragraph.
        """.trimIndent()

        val blocks = parseMarkdownPreviewBlocks(sample)
        assertTrue(blocks.any { it is MdPreviewBlock.Heading && it.level == 1 && it.text == "Fluid Mechanics" })
        assertTrue(blocks.any { it is MdPreviewBlock.Heading && it.level == 2 && it.text == "Key Equations" })
        assertTrue(blocks.any { it is MdPreviewBlock.BulletItem && it.marker == "•" })
        assertTrue(blocks.any { it is MdPreviewBlock.BulletItem && it.marker == "1." })
        val callout = blocks.filterIsInstance<MdPreviewBlock.Callout>().single()
        assertEquals("IMPORTANT", callout.tag)
        assertEquals(listOf("Remember unit conversions!"), callout.lines)
        val table = blocks.filterIsInstance<MdPreviewBlock.Table>().single()
        assertEquals(listOf("Property", "Symbol", "Unit"), table.headers)
        assertEquals(2, table.rows.size)
        assertTrue(blocks.any { it is MdPreviewBlock.MathBlock && it.latex.contains("\\rho v^2") })
        assertTrue(blocks.any { it is MdPreviewBlock.CodeBlock && it.language == "kotlin" })
        assertTrue(blocks.any { it is MdPreviewBlock.Rule })
        assertTrue(blocks.any { it is MdPreviewBlock.Paragraph && it.text.contains("Plain concluding") })
    }

    // --- Item 7: Custom Prompt Injection ---

    @Test
    fun customInstructionsAreIncludedInStudyPromptsWhenNonBlank() {
        val withFocus = AiStudyGenerator.buildSummaryUserPrompt(
            title = "Circuits",
            sourceMarkdown = "Ohm's Law",
            outlineSkeleton = "",
            detail = DetailLevel.BALANCED,
            customInstructions = "Formulas only",
        )
        assertTrue(withFocus.contains("Additional Student Instructions"))
        assertTrue(withFocus.contains("Formulas only"))

        val withoutFocus = AiStudyGenerator.buildMindMapUserPrompt(
            title = "Circuits",
            sourceMarkdown = "Ohm's Law",
            outlineSkeleton = "",
            detail = DetailLevel.BALANCED,
            customInstructions = "   ",
        )
        assertFalse(withoutFocus.contains("Additional Student Instructions"))
    }

    // --- Item 8: Remember StudyOutputKind in Preferences ---

    @Test
    fun preferencesPersistLastStudyOutputKindAndDefaultToSummary() {
        val defaults = Settings.fromJson(JSONObject()).prefs
        assertEquals("summary", defaults.lastStudyOutputKind)
        assertEquals(StudyOutputKind.SUMMARY, StudyOutputKind.fromId(defaults.lastStudyOutputKind))

        for (kind in StudyOutputKind.entries) {
            val saved = Settings(prefs = Preferences(lastStudyOutputKind = kind.id)).toJson()
            val loaded = Settings.fromJson(saved).prefs
            assertEquals(kind.id, loaded.lastStudyOutputKind)
            assertEquals(kind, StudyOutputKind.fromId(loaded.lastStudyOutputKind))
        }

        val malformed = JSONObject().put("prefs", JSONObject().put("last_study_output_kind", "invalid_value"))
        assertEquals("summary", Settings.fromJson(malformed).prefs.lastStudyOutputKind)
    }

    // --- Item 9: Offline Outline Heuristic Headings & Missing Outline Notice ---

    @Test
    fun offlineOutlineExtractsNumberedAndArabicHeadingsAndWarnsWhenNoneExist() {
        // Synthetic extractor headers ("# Physics", "## Page 1", "## Page 2") should NOT be mistaken for real headings,
        // and heuristic detector should pick up Chapter / 1.1 / الفصل headings cleanly!
        val plainPdfMd = """
            # Physics Notes

            ## Page 1

            Chapter 1: Kinematics of Particles
            Some regular body sentence explaining velocity and acceleration over time.
            1.1 Rectilinear Motion
            More prose text that ends with a period.

            ## Page 2

            الفصل الثاني: قوانين نيوتن
            المحاضرة الأولى: مقدمة في الديناميكا
            الوحدة الثالثة: الطاقة والشغل
            Ch. 3: Work and Energy
            شرح تفصيلي لقوانين الحركة الثلاثة وتطبيقاتها في الهندسة.
            2.1 تطبيقات الاحتكاك

            ```python
            # Not a markdown heading inside code block!
            x = 1
            ```
        """.trimIndent()

        val detected = AiStudyGenerator.resolveOfflineOutline(
            outlines = emptyList(),
            markdownText = plainPdfMd,
            sourceTitles = listOf("Physics Notes"),
        )
        assertEquals(OfflineOutlineSource.HEURISTIC_HEADINGS, detected.source)
        assertNotNull("Heuristic outline should include a clear notice", detected.notice)
        val titles = detected.entries.map { it.title }
        assertTrue("Expected Chapter 1 in $titles", titles.any { it.contains("Chapter 1") })
        assertTrue("Expected 1.1 Rectilinear Motion in $titles", titles.any { it.contains("1.1 Rectilinear Motion") })
        assertTrue("Expected Arabic chapter in $titles", titles.any { it.contains("الفصل الثاني") })
        assertTrue("Expected feminine Arabic المحاضرة الأولى in $titles", titles.any { it.contains("المحاضرة الأولى") })
        assertTrue("Expected feminine Arabic الوحدة الثالثة in $titles", titles.any { it.contains("الوحدة الثالثة") })
        assertTrue("Expected Ch. 3 in $titles", titles.any { it.contains("Ch. 3") })
        assertFalse("Code block # comment must NOT be picked up as Markdown heading", titles.any { it.contains("Not a markdown heading") })
        assertTrue("Page numbers should track ## Page N markers", detected.entries.first { it.title.contains("الفصل الثاني") }.page == 2)
        assertFalse("Synthetic 'Page 1' marker must never appear as outline entry", titles.any { it.equals("Page 1", ignoreCase = true) })

        // Plain file with NO headings at all -> FALLBACK_FILENAME_ONLY + helpful notice
        val noHeadings = AiStudyGenerator.resolveOfflineOutline(
            outlines = emptyList(),
            markdownText = "# Lecture 5\n\n## Page 1\n\nThis document only contains flowing paragraphs without any titles or numbered headings.",
            sourceTitles = listOf("Lecture 5"),
        )
        assertEquals(OfflineOutlineSource.FALLBACK_FILENAME_ONLY, noHeadings.source)
        assertNotNull("Must warn user clearly when no outline/headings exist", noHeadings.notice)
        assertEquals(listOf("Lecture 5"), noHeadings.entries.map { it.title })
    }

    // --- Item 1 (Fast Safe Part): Auto Bilateral >= 3 Branches & Wider Cards ---

    @Test
    fun mindMapAutoSelectsBilateralFromThreeBranchesWithZeroOverlap() {
        val threeBranchArabic = MindMapNode(
            id = "n0",
            title = "ميكانيكا الموائع",
            children = listOf(
                MindMapNode("n1", "خصائص الموائع", listOf("الكثافة واللزوجة")),
                MindMapNode("n2", "الاستاتيكا", listOf("الضغط الهيدروستاتيكي")),
                MindMapNode("n3", "الديناميكا", listOf("معادلة برنولي")),
            ),
        )
        assertEquals(
            "3 branches must auto-select TOP_DOWN (the intended hierarchical mind-map default)",
            LayoutDirection.TOP_DOWN,
            MindMapCanvasBuilder.resolveDirection(threeBranchArabic, LayoutDirection.AUTO),
        )

        val built = MindMapCanvasBuilder.buildMindMapPage(threeBranchArabic, FakeTextMeasurer(), LayoutDirection.AUTO)
        assertEquals(LayoutDirection.TOP_DOWN, built.resolvedDirection)
        assertTrue("Wider root card expected (>= 370px)", built.cards[0].bounds().w >= 370.0)
        for (i in built.cards.indices) {
            for (j in i + 1 until built.cards.size) {
                assertFalse(
                    "Cards $i and $j must not overlap",
                    MindMapCanvasBuilder.rectsOverlap(built.cards[i].bounds(), built.cards[j].bounds()),
                )
            }
        }
    }
}
