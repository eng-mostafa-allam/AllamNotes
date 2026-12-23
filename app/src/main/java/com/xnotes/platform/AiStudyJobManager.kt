package com.xnotes.platform

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Application-scoped singleton managing long-running AI extraction, Summary, and Mind Map jobs.
 *
 * Runs on an independent [applicationScope] (`SupervisorJob + Dispatchers.IO`) so rotating the
 * tablet or temporarily closing a dialog never interrupts an active job, while enforcing at most
 * one active job at a time to protect 2 GB RAM devices.
 */
object AiStudyJobManager {

    enum class JobKind {
        MARKDOWN_EXPORT,
        STUDY_SUMMARY,
        STUDY_MIND_MAP,
        STUDY_MCQ,
        STUDY_VISUAL_MARGIN,
    }

    sealed class AiJobState {
        object Idle : AiJobState()

        data class Running(
            val jobId: Long,
            val kind: JobKind,
            val title: String,
            val phase: String,
            val detail: String,
            val processed: Int,
            val total: Int,
            val cachedPages: Int = 0,
            val visionPages: Int = 0,
            val cancelling: Boolean = false,
        ) : AiJobState()

        data class Completed(
            val jobId: Long,
            val kind: JobKind,
            val title: String,
            val payload: Any,
        ) : AiJobState()

        data class Failed(
            val jobId: Long,
            val kind: JobKind,
            val title: String,
            val message: String,
            val cancelled: Boolean = false,
            val error: Throwable? = null,
        ) : AiJobState()
    }

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nextId = AtomicLong(1L)
    private val _state = MutableStateFlow<AiJobState>(AiJobState.Idle)
    val state: StateFlow<AiJobState> = _state.asStateFlow()

    /**
     * In-memory user draft edits for a completed `StudyResultDialog` (Quick Edit Summary/Mind Map text,
     * custom save filenames, active tab, and layout direction), keyed by `jobId` so minimizing to Pill
     * or rotating the tablet never discards unsaved edits — and avoids Binder `TransactionTooLargeException`.
     */
    data class StudyResultDraft(
        val activeTab: Int = 0,
        val summaryMarkdown: String? = null,
        val mindMapMarkdown: String? = null,
        val summaryFileName: String? = null,
        val mindMapFileName: String? = null,
        val layoutDirection: MindMapCanvasBuilder.LayoutDirection = MindMapCanvasBuilder.LayoutDirection.AUTO,
        val visualStyle: MindMapCanvasBuilder.VisualStyle = MindMapCanvasBuilder.VisualStyle.AUTO,
    )

    private val studyDrafts = java.util.concurrent.ConcurrentHashMap<Long, StudyResultDraft>()

    fun getStudyDraft(jobId: Long): StudyResultDraft? = studyDrafts[jobId]

    fun updateStudyDraft(jobId: Long, draft: StudyResultDraft) {
        studyDrafts[jobId] = draft
    }

    @Volatile
    private var activeCancelFlag: AtomicBoolean? = null

    @Volatile
    private var activeJobId: Long = 0L

    val isRunning: Boolean
        get() = _state.value is AiJobState.Running

    /**
     * Launches a background AI study job if no other job is currently running.
     * Returns `true` if started, `false` if another job is already active.
     */
    @Synchronized
    fun start(
        kind: JobKind,
        title: String,
        initialPhase: String = "Preparing…",
        work: suspend (
            cancelled: () -> Boolean,
            updateProgress: (phase: String, detail: String, processed: Int, total: Int, cachedPages: Int, visionPages: Int) -> Unit,
        ) -> Any,
    ): Boolean {
        if (_state.value is AiJobState.Running) return false
        studyDrafts.clear()
        val id = nextId.getAndIncrement()
        val cancelFlag = AtomicBoolean(false)
        activeJobId = id
        activeCancelFlag = cancelFlag
        _state.value = AiJobState.Running(
            jobId = id,
            kind = kind,
            title = title,
            phase = initialPhase,
            detail = "",
            processed = 0,
            total = 0,
        )
        applicationScope.launch {
            try {
                val payload = work(
                    { cancelFlag.get() },
                    { phase, detail, processed, total, cachedPages, visionPages ->
                        if (activeJobId == id) {
                            _state.value = AiJobState.Running(
                                jobId = id,
                                kind = kind,
                                title = title,
                                phase = phase,
                                detail = detail,
                                processed = processed,
                                total = total,
                                cachedPages = cachedPages,
                                visionPages = visionPages,
                                cancelling = cancelFlag.get(),
                            )
                        }
                    },
                )
                if (cancelFlag.get()) {
                    _state.value = AiJobState.Failed(id, kind, title, "Cancelled", cancelled = true)
                } else {
                    _state.value = AiJobState.Completed(id, kind, title, payload)
                }
            } catch (c: AiClient.CancelledException) {
                _state.value = AiJobState.Failed(id, kind, title, c.message ?: "Cancelled", cancelled = true)
            } catch (t: Throwable) {
                if (cancelFlag.get()) {
                    _state.value = AiJobState.Failed(id, kind, title, "Cancelled", cancelled = true)
                } else {
                    AiErrorClassifier.logWarning("AI background job failed ($kind): ${t.javaClass.simpleName}: ${t.message}")
                    _state.value = AiJobState.Failed(
                        jobId = id,
                        kind = kind,
                        title = title,
                        message = t.message ?: t.javaClass.simpleName,
                        cancelled = false,
                        error = t,
                    )
                }
            } finally {
                if (activeJobId == id) {
                    activeCancelFlag = null
                }
            }
        }
        return true
    }

    /** Signals the currently running job to cancel promptly (disconnecting any active HTTP request and preserving already-cached pages). */
    fun cancel() {
        activeCancelFlag?.set(true)
        val cur = _state.value
        if (cur is AiJobState.Running) {
            _state.value = cur.copy(cancelling = true)
        }
        AiClient.abortActiveRequest()
    }

    /** Clears a Completed or Failed state back to [AiJobState.Idle]. Does not affect a Running job. */
    fun dismiss(jobId: Long? = null) {
        val cur = _state.value
        when (cur) {
            is AiJobState.Completed -> if (jobId == null || cur.jobId == jobId) {
                studyDrafts.remove(cur.jobId)
                _state.value = AiJobState.Idle
            }
            is AiJobState.Failed -> if (jobId == null || cur.jobId == jobId) {
                studyDrafts.remove(cur.jobId)
                _state.value = AiJobState.Idle
            }
            else -> Unit
        }
    }
}
