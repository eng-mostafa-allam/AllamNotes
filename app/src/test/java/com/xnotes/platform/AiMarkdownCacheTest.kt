package com.xnotes.platform

import com.xnotes.platform.AiMarkdownCache.AiMarkdownCacheCore
import com.xnotes.platform.AiMarkdownCache.CacheStorage
import com.xnotes.platform.AiMarkdownCache.CachedDocMeta
import com.xnotes.platform.AiMarkdownCache.CachedPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiMarkdownCacheTest {

    /** In-memory JVM implementation of [CacheStorage] matching SQLite behavior without Robolectric. */
    private class FakeCacheStorage : CacheStorage {
        private val docs = LinkedHashMap<Pair<String, String>, CachedDocMeta>()
        private val pages = LinkedHashMap<Pair<String, String>, MutableMap<Int, CachedPage>>()

        override fun getDoc(docKey: String, mode: String): CachedDocMeta? = docs[docKey to mode]

        override fun upsertDoc(meta: CachedDocMeta) {
            docs[meta.docKey to meta.mode] = meta
        }

        override fun deleteDoc(docKey: String, mode: String) {
            docs.remove(docKey to mode)
            pages.remove(docKey to mode)
        }

        override fun getPages(docKey: String, mode: String): List<CachedPage> =
            pages[docKey to mode]?.values?.sortedBy { it.pageIndex } ?: emptyList()

        override fun countPages(docKey: String, mode: String): Int =
            pages[docKey to mode]?.size ?: 0

        override fun upsertPage(docKey: String, mode: String, page: CachedPage) {
            val map = pages.getOrPut(docKey to mode) { LinkedHashMap() }
            map[page.pageIndex] = page
        }

        override fun listDocsOldestFirst(): List<CachedDocMeta> =
            docs.values.sortedBy { it.updatedAt }

        override fun totalApproxBytes(): Long =
            pages.values.sumOf { m -> m.values.sumOf { it.markdownText.length.toLong() * 2L } } +
                docs.values.sumOf { it.outlineJson.length.toLong() * 2L }

        override fun counts(): Pair<Int, Int> =
            docs.size to pages.values.sumOf { it.size }

        override fun clearAll() {
            docs.clear()
            pages.clear()
        }
    }

    @Test
    fun perPageSaveAndResumeKeepsAlreadyExtractedPagesAfterCancel() {
        var clock = 1000L
        val storage = FakeCacheStorage()
        val cache = AiMarkdownCacheCore(storage, maxBytes = 50L * 1024L * 1024L, nowProvider = { clock++ })

        // First run: extracts pages 0, 1, 2 out of 5, then user cancels
        val initial = cache.prepareOrResumeDoc("doc://lec1", "smart_hybrid", 1024L, 5000L, "[]", 5)
        assertTrue(initial.isEmpty())
        cache.savePage("doc://lec1", "smart_hybrid", 0, "h0", "## Page 1", "local")
        cache.savePage("doc://lec1", "smart_hybrid", 1, "h1", "## Page 2", "vision")
        cache.savePage("doc://lec1", "smart_hybrid", 2, "h2", "## Page 3", "local")

        // Probe reports 3 of 5 cached; getCompleteDoc is still null because 2 pages remain
        assertEquals(3 to 5, cache.countValidCachedPages("doc://lec1", "smart_hybrid", 1024L, 5000L))
        assertNull(cache.getCompleteDoc("doc://lec1", "smart_hybrid", 1024L, 5000L))

        // Second run (Resume): gets pages 0, 1, 2 immediately and only finishes 3 and 4
        val resumed = cache.prepareOrResumeDoc("doc://lec1", "smart_hybrid", 1024L, 5000L, "[]", 5)
        assertEquals(3, resumed.size)
        assertEquals("## Page 2", resumed[1]!!.markdownText)
        assertEquals("vision", resumed[1]!!.sourceKind)

        cache.savePage("doc://lec1", "smart_hybrid", 3, "h3", "## Page 4", "local")
        cache.savePage("doc://lec1", "smart_hybrid", 4, "h4", "## Page 5", "local")
        cache.finishDoc("doc://lec1", "smart_hybrid")

        val complete = cache.getCompleteDoc("doc://lec1", "smart_hybrid", 1024L, 5000L)
        assertNotNull(complete)
        assertEquals(5, complete!!.second.size)
    }

    @Test
    fun invalidatesAutomaticallyWhenFileSizeOrMtimeChangesAndIsolatesModes() {
        var clock = 2000L
        val storage = FakeCacheStorage()
        val cache = AiMarkdownCacheCore(storage, maxBytes = 50L * 1024L * 1024L, nowProvider = { clock++ })

        cache.prepareOrResumeDoc("doc://lec1", "fast_local", 1000L, 100L, "[]", 2)
        cache.savePage("doc://lec1", "fast_local", 0, "h0", "Fast p1", "local")
        cache.savePage("doc://lec1", "fast_local", 1, "h1", "Fast p2", "local")

        cache.prepareOrResumeDoc("doc://lec1", "smart_hybrid", 1000L, 100L, "[]", 2)
        cache.savePage("doc://lec1", "smart_hybrid", 0, "h0", "Hybrid p1", "vision")
        cache.savePage("doc://lec1", "smart_hybrid", 1, "h1", "Hybrid p2", "vision")

        // Modes stay completely independent
        assertEquals("Fast p1", cache.getCompleteDoc("doc://lec1", "fast_local", 1000L, 100L)!!.second[0].markdownText)
        assertEquals("Hybrid p1", cache.getCompleteDoc("doc://lec1", "smart_hybrid", 1000L, 100L)!!.second[0].markdownText)

        // Modified mtime invalidates cache immediately
        assertEquals(0 to 0, cache.countValidCachedPages("doc://lec1", "smart_hybrid", 1000L, 200L))
        assertNull(cache.getCompleteDoc("doc://lec1", "smart_hybrid", 1000L, 200L))
        val afterEdit = cache.prepareOrResumeDoc("doc://lec1", "smart_hybrid", 1000L, 200L, "[]", 2)
        assertTrue("Stale pages must be purged on mtime change", afterEdit.isEmpty())

        // Modified size invalidates fast_local too
        val afterResize = cache.prepareOrResumeDoc("doc://lec1", "fast_local", 1500L, 100L, "[]", 2)
        assertTrue("Stale pages must be purged on fileSize change", afterResize.isEmpty())
    }

    @Test
    fun lruEvictionDropsOldestDocsWhenLimitExceeded() {
        var clock = 100L
        val storage = FakeCacheStorage()
        // Tiny maxBytes = 250 bytes so adding 3 docs of ~200 bytes each evicts the oldest
        val cache = AiMarkdownCacheCore(storage, maxBytes = 250L, nowProvider = { clock += 10; clock })

        cache.prepareOrResumeDoc("doc://old", "fast_local", 10L, 1L, "", 1)
        cache.savePage("doc://old", "fast_local", 0, "h", "A".repeat(100), "local")

        cache.prepareOrResumeDoc("doc://mid", "fast_local", 10L, 1L, "", 1)
        cache.savePage("doc://mid", "fast_local", 0, "h", "B".repeat(100), "local")

        cache.prepareOrResumeDoc("doc://new", "fast_local", 10L, 1L, "", 1)
        cache.savePage("doc://new", "fast_local", 0, "h", "C".repeat(100), "local")

        cache.enforceSizeLimit()

        assertNull("Oldest doc must be evicted", cache.getCompleteDoc("doc://old", "fast_local", 10L, 1L))
        assertNull("Second oldest evicted to fit under 250B limit", cache.getCompleteDoc("doc://mid", "fast_local", 10L, 1L))
        assertNotNull("Newest doc must survive LRU eviction", cache.getCompleteDoc("doc://new", "fast_local", 10L, 1L))
    }
}
