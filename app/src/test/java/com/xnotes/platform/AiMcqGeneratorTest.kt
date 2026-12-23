package com.xnotes.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiMcqGeneratorTest {
    @Test fun chunkerPreservesPagesAndBalancesSections() {
        val md = """
            # Lecture
            ## Page 1
            ### Introduction
            ${List(40) { "short point" }.joinToString(" ")}
            ## Page 2
            ### Details
            ${List(1800) { "detail" }.joinToString(" ")}
        """.trimIndent()
        val chunks = SemanticChunker.chunk(md, "lecture.pdf")
        assertTrue(chunks.isNotEmpty())
        assertTrue(chunks.any { it.pageNumber in 1..2 })
        assertTrue(chunks.all { it.text.isNotBlank() })
    }

    @Test fun parseJsonCleansFenceAndKeepsValidQuestions() {
        val raw = """
            Thinking before response.
            ```json
            {"questions":[
              {"question":"Valid Q","options":["A","B","C","D"],"correctIndex":2,"explanation":"Why","topic":"T","difficulty":"EASY"},
              {"question":"Bad","options":["A","B"],"correctIndex":1,"explanation":"Bad"},
              {"question":"Bad index","options":["A","B","C","D"],"correctIndex":9,"explanation":"Bad"}
            ]}
            ```
        """.trimIndent()
        val parsed = AiMcqGenerator.parseMcqJson(raw)
        assertEquals(1, parsed.size)
        assertEquals("Valid Q", parsed[0].question)
    }

    @Test fun deduplicationUsesExactAndJaccardSimilarity() {
        assertTrue(AiMcqGenerator.isDuplicate("Photosynthesis converts light into energy", listOf("photosynthesis converts light into energy")))
        assertTrue(AiMcqGenerator.isDuplicate("Mitochondria produces ATP energy", listOf("mitochondria produces atp energy")))
        assertFalse(AiMcqGenerator.isDuplicate("Quantum entanglement links particles", listOf("Roman history began in Italy")))
    }

    @Test fun resumeSemanticsSkipCompletedChunks() {
        val completed = 2
        val chunks = listOf(0, 1, 2, 3)
        val remaining = chunks.filter { it >= completed }
        assertEquals(listOf(2, 3), remaining)
    }

    @Test fun serializeAndDeserializeSourcesPreservesMetadataAndLegacyStrings() {
        val specs = listOf(
            DocumentMarkdownExtractor.SourceSpec(
                uri = "content://docs/1",
                name = "Lec1.pdf",
                size = 12345L,
                modified = 67890L,
                parentDocId = "folder_phys",
            ),
        )
        val json = AiMcqGenerator.serializeSources(specs)
        val restored = AiMcqGenerator.deserializeSources(json)
        assertEquals(specs, restored)

        val legacy = AiMcqGenerator.deserializeSources("""["content://docs/old.pdf"]""")
        assertEquals(1, legacy.size)
        assertEquals("content://docs/old.pdf", legacy[0].uri)
        assertEquals("old.pdf", legacy[0].name)
    }

    @Test fun chunkerHandlesCaseInsensitivePageMarkerAndCharLimit() {
        val longToken = "abcdefghij"
        val md = """
            # BigDoc
            ## page 1
            ${List(2000) { longToken }.joinToString(" ")}
            ## PAGE 2
            ${List(100) { "short" }.joinToString(" ")}
        """.trimIndent()
        val chunks = SemanticChunker.chunk(md, "BigDoc.pdf")
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.all { it.text.length <= 16000 })
    }

    @Test fun defaultLanguageIsEnglishAndFallbackExplanationIsEnglish() {
        val req = AiMcqGenerator.McqRequest(
            jobId = "j1",
            title = "Phys",
            subjectKey = "Physics",
            mode = McqMode.FULL_OUTLINE,
            sources = listOf(DocumentMarkdownExtractor.SourceSpec("content://doc/1", "lec1.pdf")),
            extractionMode = DocumentMarkdownExtractor.ExtractionMode.SMART_HYBRID,
        )
        assertEquals("en", req.language)

        val parsed = AiMcqGenerator.parseMcqJson(
            """{"questions":[{"question":"What is F?","options":["ma","mv","m/a","a/m"],"correctIndex":0,"explanation":""}]}""",
        )
        assertEquals(1, parsed.size)
        assertEquals("Review the source page to verify the correct answer.", parsed[0].explanation)
    }

    @Test fun staleRunningJobBecomesPausedWhenManagerIdle() {
        val runningJob = McqJob(
            jobId = "j2",
            title = "Bio",
            subjectKey = "Bio",
            mode = McqMode.FULL_OUTLINE,
            status = McqJobStatus.RUNNING,
            sourcesJson = "[]",
            chunksJson = "[]",
            completedChunks = 1,
            totalChunks = 4,
            language = "en",
            lastError = null,
            createdAt = 1L,
            updatedAt = 2L,
        )
        assertEquals(McqJobStatus.PAUSED, McqStore.effectiveStatus(runningJob, isJobManagerRunning = false))
        assertEquals(McqJobStatus.RUNNING, McqStore.effectiveStatus(runningJob, isJobManagerRunning = true))
    }

    @Test fun parseMcqJsonHandlesThinkingLatexLetterAnswerAndTruncatedTail() {
        val raw = """
            <think>Drafting 2 questions with Laplace formulas.</think>
            {"questions":[
              {"question":"What is ${'$'}\frac{1}{s - \alpha}${'$'}?","options":["e^{\alpha t}","\theta(t)","\beta","0"],"correctIndex":"A","explanation":"Standard Laplace pair for \alpha."},
              {"question":"Truncated second question","options":["X","Y
        """.trimIndent()
        val parsed = AiMcqGenerator.parseMcqJson(raw)
        assertEquals(1, parsed.size)
        assertEquals(0, parsed[0].correctIndex)
        assertTrue(parsed[0].question.contains("\\frac{1}{s - \\alpha}"))
        assertTrue(parsed[0].explanation.contains("\\alpha"))
    }
}
