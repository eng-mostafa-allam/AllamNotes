package com.xnotes.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McqPdfExporterTest {

    private fun sampleQuestion(
        id: String,
        text: String,
        options: List<String>,
        correctIndex: Int,
        explanation: String,
        source: String = "Lecture1.pdf",
        page: Int = 4,
        difficulty: McqDifficulty = McqDifficulty.MEDIUM,
    ) = McqQuestion(
        id = id,
        jobId = "job-1",
        subjectKey = "Physics",
        chunkIndex = 0,
        question = text,
        options = options,
        correctIndex = correctIndex,
        explanation = explanation,
        topic = "Mechanics",
        sourceFile = source,
        pageNumber = page,
        difficulty = difficulty,
        normalizedHash = id,
        createdAt = 100L,
    )

    @Test fun blocksKeepAnswerAndExplanationDirectlyUnderEachQuestionWithADOptions() {
        val questions = listOf(
            sampleQuestion(
                id = "q1",
                text = "What is Newton's second law \\(F = ma\\)?",
                options = listOf("Force equals mass times acceleration", "Energy is conserved", "Momentum is zero", "Velocity is constant"),
                correctIndex = 0,
                explanation = "By Newton's second law, \\(F = ma\\).",
                source = "Mechanics.pdf",
                page = 3,
                difficulty = McqDifficulty.EASY,
            ),
            sampleQuestion(
                id = "q2",
                text = "Which organelle synthesizes ATP?",
                options = listOf("Ribosome", "Golgi apparatus", "Mitochondria", "Lysosome"),
                correctIndex = 2,
                explanation = "Mitochondria generate ATP via oxidative phosphorylation.",
                source = "CellBio.pdf",
                page = 11,
                difficulty = McqDifficulty.HARD,
            ),
        )

        val blocks = McqPdfExporter.formatPdfQuestionBlocks(questions)
        assertEquals(2, blocks.size)

        val first = blocks[0]
        assertEquals(1, first.number)
        assertTrue(first.questionLine.startsWith("1. "))
        assertTrue(first.questionLine.contains("\$F = ma\$"))
        assertEquals(4, first.optionLines.size)
        assertTrue(first.optionLines[0].startsWith("A) "))
        assertTrue(first.optionLines[1].startsWith("B) "))
        assertTrue(first.optionLines[2].startsWith("C) "))
        assertTrue(first.optionLines[3].startsWith("D) "))
        assertEquals("Answer: A — Force equals mass times acceleration", first.answerLine)
        assertTrue(first.explanationLine.startsWith("Explanation: "))
        assertTrue(first.explanationLine.contains("\$F = ma\$"))
        assertEquals("Mechanics.pdf • p. 3 • EASY", first.sourceLine)

        val second = blocks[1]
        assertEquals(2, second.number)
        assertEquals("Answer: C — Mitochondria", second.answerLine)
        assertEquals("Explanation: Mitochondria generate ATP via oxidative phosphorylation.", second.explanationLine)
        assertEquals("CellBio.pdf • p. 11 • HARD", second.sourceLine)
    }

    @Test fun blankExplanationFallsBackToEnglishAndWhitespaceIsNormalized() {
        val q = sampleQuestion(
            id = "q3",
            text = "  Find   kinetic   energy  ",
            options = listOf("  mv  ", "  1/2 mv^2  ", "  mgh  ", "  ma  "),
            correctIndex = 1,
            explanation = "   ",
            page = 0,
        )
        val block = McqPdfExporter.formatPdfQuestionBlocks(listOf(q)).single()
        assertEquals("1. Find kinetic energy", block.questionLine)
        assertEquals("B) 1/2 mv^2", block.optionLines[1])
        assertEquals("Answer: B — 1/2 mv^2", block.answerLine)
        assertEquals("Explanation: Review the source page to verify the correct answer.", block.explanationLine)
        assertEquals("Lecture1.pdf • p. 1 • MEDIUM", block.sourceLine)
    }
}
