package com.xnotes.platform

import com.xnotes.core.model.PageEdge
import com.xnotes.core.model.StickyKind
import com.xnotes.core.model.StickyStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiMarginStoreTest {

    private class FakeMarginStorage : AiMarginStore.MarginStorage {
        val jobs = linkedMapOf<String, AiMarginJob>()
        val pages = linkedMapOf<Pair<String, Int>, AiMarginPageResult>()

        override fun upsertJob(job: AiMarginJob) {
            jobs[job.jobId] = job
        }

        override fun getJob(jobId: String): AiMarginJob? = jobs[jobId]

        override fun findLatestForDoc(docUri: String): AiMarginJob? =
            jobs.values.filter { it.docUri == docUri }.maxByOrNull { it.updatedAt }

        override fun listJobs(): List<AiMarginJob> =
            jobs.values.sortedByDescending { it.updatedAt }

        override fun savePageResultAndProgress(job: AiMarginJob, pageResult: AiMarginPageResult) {
            pages[pageResult.jobId to pageResult.pageIndex] = pageResult
            jobs[job.jobId] = job
        }

        override fun getPageResults(jobId: String): List<AiMarginPageResult> =
            pages.values.filter { it.jobId == jobId }.sortedBy { it.pageIndex }

        override fun markApplied(jobId: String, updatedAt: Long) {
            jobs[jobId]?.let { jobs[jobId] = it.copy(applied = true, updatedAt = updatedAt) }
        }

        override fun deleteJob(jobId: String) {
            jobs.remove(jobId)
            pages.keys.filter { it.first == jobId }.toList().forEach { pages.remove(it) }
        }
    }

    private fun sampleJob(
        id: String = "m1",
        docUri: String = "content://docs/lec1.pdf",
        status: AiMarginJobStatus = AiMarginJobStatus.RUNNING,
        completed: Int = 0,
        total: Int = 3,
        updatedAt: Long = 10L,
    ) = AiMarginJob(
        jobId = id,
        docUri = docUri,
        docName = "lec1.pdf",
        side = PageEdge.RIGHT,
        marginFraction = 0.45,
        extractionMode = DocumentMarkdownExtractor.ExtractionMode.SMART_HYBRID,
        language = "en",
        stickyKind = StickyKind.FIXED,
        startPage = 1,
        endPage = 3,
        completedPages = completed,
        totalPages = total,
        status = status,
        applied = false,
        lastError = null,
        createdAt = 1L,
        updatedAt = updatedAt,
    )

    @Test fun jobLifecyclePageByPageResumeAndMarkApplied() {
        val store = AiMarginStore.coreForTest(FakeMarginStorage())
        val initial = sampleJob(status = AiMarginJobStatus.RUNNING, completed = 0, updatedAt = 100L)
        store.saveJob(initial)
        assertEquals(initial, store.getJob("m1"))
        assertEquals("m1", store.findLatestForDoc("content://docs/lec1.pdf")?.jobId)

        // Page 0 saved atomically with progress
        store.savePageResultAndProgress(
            initial.copy(completedPages = 1, updatedAt = 200L),
            AiMarginPageResult("m1", 0, "Title 1", "- Bullet 1", "<svg viewBox='0 0 100 100'><rect x='0' y='0' width='50' height='50'/></svg>", "exam", StickyStyle.INDEX_CARD, 200L),
        )
        assertEquals(1, store.getJob("m1")?.completedPages)
        assertEquals(1, store.getPageResults("m1").size)

        // Crash protection: stale RUNNING becomes PAUSED when manager is idle
        assertEquals(AiMarginJobStatus.PAUSED, AiMarginStore.effectiveStatus(store.getJob("m1")!!, isJobManagerRunning = false))
        assertEquals(AiMarginJobStatus.RUNNING, AiMarginStore.effectiveStatus(store.getJob("m1")!!, isJobManagerRunning = true))

        // Resume and finish page 1
        store.savePageResultAndProgress(
            initial.copy(completedPages = 2, status = AiMarginJobStatus.COMPLETED, updatedAt = 300L),
            AiMarginPageResult("m1", 1, "Title 2", "- Bullet 2", null, "formula", StickyStyle.LINED, 300L),
        )
        assertEquals(AiMarginJobStatus.COMPLETED, store.getJob("m1")?.status)
        assertEquals(listOf(0, 1), store.getPageResults("m1").map { it.pageIndex })
        assertFalse(store.getJob("m1")!!.applied)

        // Mark applied
        store.markApplied("m1")
        assertTrue(store.getJob("m1")!!.applied)
    }

    @Test fun deleteJobRemovesJobAndPageResults() {
        val store = AiMarginStore.coreForTest(FakeMarginStorage())
        val job = sampleJob(id = "m-del", completed = 1, status = AiMarginJobStatus.COMPLETED)
        store.savePageResultAndProgress(
            job,
            AiMarginPageResult("m-del", 0, "Intro", "- Point", null, null, StickyStyle.CLASSIC, 10L),
        )
        assertEquals(1, store.getPageResults("m-del").size)
        store.deleteJob("m-del")
        assertNull(store.getJob("m-del"))
        assertTrue(store.getPageResults("m-del").isEmpty())
        assertTrue(store.listJobs().isEmpty())
    }
}
