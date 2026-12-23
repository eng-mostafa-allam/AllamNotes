package com.xnotes.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McqStoreTest {
    private class FakeStorage : McqStore.McqStorage {
        val jobs = linkedMapOf<String, McqJob>()
        val questions = linkedMapOf<String, McqQuestion>()
        val attempts = linkedMapOf<String, McqAttempt>()
        override fun upsertJob(job: McqJob) { jobs[job.jobId] = job }
        override fun getJob(jobId: String) = jobs[jobId]
        override fun listJobs() = jobs.values.sortedByDescending { it.updatedAt }
        override fun getQuestionCountByJob() = questions.values.groupingBy { it.jobId }.eachCount()
        override fun insertQuestionsAndCompleteChunk(job: McqJob, chunkIndex: Int, questions: List<McqQuestion>) {
            upsertJob(job)
            questions.forEach { this.questions[it.id] = it }
        }
        override fun deleteJob(jobId: String) {
            jobs.remove(jobId)
            val ids = questions.values.filter { it.jobId == jobId }.map { it.id }.toSet()
            ids.forEach { questions.remove(it); attempts.remove(it) }
        }
        override fun getQuestions(jobId: String) = questions.values.filter { it.jobId == jobId }.sortedBy { it.chunkIndex }
        override fun recordAnswer(questionId: String, selectedIndex: Int, reviewMistakes: Boolean) {
            val q = questions.getValue(questionId)
            val old = attempts[questionId]
            val wrong = selectedIndex != q.correctIndex
            val mistake = if (wrong) true else if (reviewMistakes) false else old?.isMistake == true
            attempts[questionId] = McqAttempt(questionId, q.subjectKey, (old?.timesAnswered ?: 0) + 1,
                (old?.timesWrong ?: 0) + if (wrong) 1 else 0, selectedIndex, mistake, old?.isBookmarked ?: false,
                System.currentTimeMillis())
        }
        override fun setBookmarked(questionId: String, bookmarked: Boolean) {
            val q = questions.getValue(questionId)
            val old = attempts[questionId]
            attempts[questionId] = McqAttempt(questionId, q.subjectKey, old?.timesAnswered ?: 0,
                old?.timesWrong ?: 0, old?.lastSelectedIndex, old?.isMistake ?: false, bookmarked,
                System.currentTimeMillis())
        }
        override fun getMistakes(subjectKey: String?): List<McqMistakeRow> =
            attempts.values.filter { it.isMistake && (subjectKey == null || it.subjectKey == subjectKey) }.map { McqMistakeRow(questions.getValue(it.questionId), it) }
        override fun getBookmarked(subjectKey: String?): List<McqMistakeRow> =
            attempts.values.filter { it.isBookmarked && (subjectKey == null || it.subjectKey == subjectKey) }.map { McqMistakeRow(questions.getValue(it.questionId), it) }
        override fun getAttempts(questionIds: Collection<String>) =
            attempts.filterKeys { it in questionIds }
    }

    private fun job(status: McqJobStatus = McqJobStatus.PENDING, completed: Int = 0) = McqJob(
        "job", "Title", "Physics", McqMode.FULL_OUTLINE, status, "[]", "[]",
        completed, 3, "auto", null, 1L, 1L,
    )
    private fun question(id: String = "q1") = McqQuestion(
        id, "job", "Physics", 0, "What is energy?", listOf("A", "B", "C", "D"),
        1, "Explanation", "Energy", "lecture.pdf", 2, McqDifficulty.MEDIUM,
        "what is energy", 1L,
    )

    @Test fun jobLifecycleAndChunkResume() {
        val core = McqStore.coreForTest(FakeStorage())
        core.saveJob(job(status = McqJobStatus.RUNNING))
        val first = job(status = McqJobStatus.RUNNING, completed = 1)
        core.saveChunkQuestionsAndProgress(first, 0, listOf(question()))
        assertEquals(1, core.getJob("job")!!.completedChunks)
        val resumed = core.getJob("job")!!.copy(status = McqJobStatus.RUNNING, completedChunks = 2)
        core.saveChunkQuestionsAndProgress(resumed, 1, listOf(question("q2")))
        assertEquals(2, core.getJob("job")!!.completedChunks)
        assertEquals(2, core.getQuestions("job").size)
    }

    @Test fun mistakeClearsOnlyInReviewAndBookmarkIsIndependent() {
        val core = McqStore.coreForTest(FakeStorage())
        core.saveJob(job())
        core.saveChunkQuestionsAndProgress(job(), 0, listOf(question()))
        core.recordAnswer("q1", 0, false)
        assertTrue(core.getMistakes("Physics").single().attempt.isMistake)
        core.setBookmarked("q1", true)
        core.recordAnswer("q1", 1, true)
        assertTrue(core.getMistakes("Physics").isEmpty())
        assertTrue(core.getBookmarked("Physics").single().attempt.isBookmarked)
    }

    @Test fun deletingJobRemovesQuestionsAndAttempts() {
        val core = McqStore.coreForTest(FakeStorage())
        core.saveJob(job())
        core.saveChunkQuestionsAndProgress(job(), 0, listOf(question()))
        assertEquals(1, core.getQuestionCountByJob()["job"])
        core.recordAnswer("q1", 0, false)
        core.deleteJob("job")
        assertTrue(core.getQuestions("job").isEmpty())
        assertTrue(core.getMistakes().isEmpty())
        assertEquals(null, core.getJob("job"))
        assertEquals(null, core.getQuestionCountByJob()["job"])
    }
}
