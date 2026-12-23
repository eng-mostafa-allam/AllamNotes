package com.xnotes.platform

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import com.xnotes.core.text.MarkdownMathNormalizer
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil

/**
 * Pure JVM-testable representation of one question block as rendered into an MCQ PDF:
 * question stem, A–D options, and directly beneath them the answer, explanation, and source badge.
 */
data class PdfQuestionBlock(
    val number: Int,
    val questionLine: String,
    val optionLines: List<String>,
    val correctIndex: Int,
    val answerLine: String,
    val explanationLine: String,
    val sourceLine: String,
)

/**
 * Exports MCQ exams and Mistakes Bank collections into a clean, print-ready A4 PDF
 * (`595 × 842 pt`) using Android's built-in [PdfDocument] + [StaticLayout] (zero extra libraries,
 * zero reflection, 2 GB RAM safe).
 *
 * Each question keeps its answer and explanation immediately underneath it inside one atomic block
 * that is never split across a page boundary.
 */
object McqPdfExporter {

    private const val PAGE_WIDTH = 595
    private const val PAGE_HEIGHT = 842
    private const val MARGIN_X = 38f
    private const val MARGIN_TOP = 38f
    private const val MARGIN_BOTTOM = 42f
    private const val CONTENT_WIDTH = PAGE_WIDTH - 2f * MARGIN_X
    private const val CARD_PAD_X = 12f
    private const val CARD_PAD_Y = 10f
    private const val ANSWER_PAD_X = 10f
    private const val ANSWER_PAD_Y = 8f
    private const val CARD_GAP = 12f

    private val OPTION_LETTERS = listOf("A", "B", "C", "D")

    /**
     * Formats [questions] into atomic [PdfQuestionBlock]s where each question carries its options,
     * correct answer, explanation, and source line together (never deferred to an end-of-file key).
     */
    fun formatPdfQuestionBlocks(questions: List<McqQuestion>): List<PdfQuestionBlock> =
        questions.mapIndexed { idx, q ->
            val normalizedQuestion = normalizeForPdf(q.question)
            val normalizedOptions = q.options.take(4).map { normalizeForPdf(it) }
            val optionLines = normalizedOptions.mapIndexed { optIdx, text ->
                val letter = OPTION_LETTERS.getOrElse(optIdx) { ('A' + optIdx).toString() }
                "$letter) $text"
            }
            val safeCorrect = if (normalizedOptions.isEmpty()) 0 else q.correctIndex.coerceIn(0, normalizedOptions.lastIndex)
            val correctLetter = OPTION_LETTERS.getOrElse(safeCorrect) { "A" }
            val correctText = normalizedOptions.getOrElse(safeCorrect) { "" }
            val normalizedExplanation = normalizeForPdf(q.explanation)
                .ifBlank { "Review the source page to verify the correct answer." }
            val sourceName = normalizeForPdf(q.sourceFile).ifBlank { "Source" }
            val pageNum = q.pageNumber.coerceAtLeast(1)
            PdfQuestionBlock(
                number = idx + 1,
                questionLine = "${idx + 1}. $normalizedQuestion",
                optionLines = optionLines,
                correctIndex = safeCorrect,
                answerLine = "Answer: $correctLetter — $correctText",
                explanationLine = "Explanation: $normalizedExplanation",
                sourceLine = "$sourceName • p. $pageNum • ${q.difficulty.name}",
            )
        }

    internal fun normalizeForPdf(raw: String): String =
        MarkdownMathNormalizer.normalizeAiMarkdownMath(raw)
            .replace("\r\n", "\n")
            .replace(Regex("[ \\t]+"), " ")
            .trim()

    /**
     * Renders [questions] to [outputFile] as an A4 PDF and returns [outputFile].
     * Always call on `Dispatchers.IO`.
     */
    fun exportToPdfFile(
        title: String,
        subject: String?,
        questions: List<McqQuestion>,
        outputFile: File,
    ): File {
        val blocks = formatPdfQuestionBlocks(questions)
        val cleanTitle = normalizeForPdf(title).ifBlank { "MCQ Exam" }
        val cleanSubject = subject?.let { normalizeForPdf(it) }?.takeIf { it.isNotBlank() }

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(22, 34, 56)
            textSize = 17f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(75, 88, 112)
            textSize = 10.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val questionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(24, 30, 42)
            textSize = 11.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val optionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(44, 52, 66)
            textSize = 10.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val correctOptionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(23, 94, 48)
            textSize = 10.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val answerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(20, 96, 48)
            textSize = 10.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val explanationPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(38, 48, 64)
            textSize = 9.8f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val sourcePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(104, 116, 136)
            textSize = 8.8f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC)
        }
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(122, 132, 148)
            textSize = 8.8f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }

        val headerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(240, 245, 253)
            style = Paint.Style.FILL
        }
        val headerAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(46, 102, 204)
            style = Paint.Style.FILL
        }
        val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(252, 253, 255)
            style = Paint.Style.FILL
        }
        val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(214, 222, 234)
            style = Paint.Style.STROKE
            strokeWidth = 0.85f
        }
        val answerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(235, 247, 239)
            style = Paint.Style.FILL
        }
        val answerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(176, 218, 189)
            style = Paint.Style.STROKE
            strokeWidth = 0.75f
        }

        val pdf = PdfDocument()
        try {
            var pageNumber = 1
            var page = pdf.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageNumber).create())
            var canvas = page.canvas
            var cursorY = MARGIN_TOP
            val bottomLimit = PAGE_HEIGHT - MARGIN_BOTTOM

            fun finishCurrentPage() {
                canvas.drawText(
                    "AllamNotes • Page $pageNumber",
                    PAGE_WIDTH / 2f,
                    PAGE_HEIGHT - 18f,
                    footerPaint,
                )
                pdf.finishPage(page)
            }

            fun startNextPage() {
                finishCurrentPage()
                pageNumber++
                page = pdf.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageNumber).create())
                canvas = page.canvas
                cursorY = MARGIN_TOP
            }

            // Draw page 1 header banner
            val headerInnerWidth = (CONTENT_WIDTH - 28f).toInt().coerceAtLeast(100)
            val titleLayout = buildLayout(cleanTitle, titlePaint, headerInnerWidth)
            val metaParts = buildList {
                if (cleanSubject != null && !cleanSubject.equals(cleanTitle, ignoreCase = true)) {
                    add("Subject: $cleanSubject")
                }
                add("${blocks.size} ${if (blocks.size == 1) "Question" else "Questions"}")
                add("Answers & Explanations Included")
            }
            val subtitleLayout = buildLayout(metaParts.joinToString("  •  "), subtitlePaint, headerInnerWidth)
            val headerHeight = 14f + titleLayout.height + 5f + subtitleLayout.height + 14f
            val headerRect = RectF(MARGIN_X, cursorY, MARGIN_X + CONTENT_WIDTH, cursorY + headerHeight)
            canvas.drawRoundRect(headerRect, 8f, 8f, headerBgPaint)
            canvas.drawRoundRect(RectF(MARGIN_X, cursorY, MARGIN_X + 5f, cursorY + headerHeight), 4f, 4f, headerAccentPaint)
            drawLayout(canvas, titleLayout, MARGIN_X + 16f, cursorY + 12f)
            drawLayout(canvas, subtitleLayout, MARGIN_X + 16f, cursorY + 12f + titleLayout.height + 5f)
            cursorY += headerHeight + 16f

            val cardInnerWidth = (CONTENT_WIDTH - 2f * CARD_PAD_X).toInt().coerceAtLeast(120)
            val answerInnerWidth = (cardInnerWidth - 2f * ANSWER_PAD_X).toInt().coerceAtLeast(100)

            for (block in blocks) {
                val qLayout = buildLayout(block.questionLine, questionPaint, cardInnerWidth)
                val optLayouts = block.optionLines.mapIndexed { optIdx, line ->
                    val paint = if (optIdx == block.correctIndex) correctOptionPaint else optionPaint
                    buildLayout(line, paint, (cardInnerWidth - 10).coerceAtLeast(100))
                }
                val ansLayout = buildLayout(block.answerLine, answerPaint, answerInnerWidth)
                val expLayout = buildLayout(block.explanationLine, explanationPaint, answerInnerWidth)
                val srcLayout = buildLayout(block.sourceLine, sourcePaint, answerInnerWidth)

                val optionsHeight = optLayouts.sumOf { it.height + 4 }.toFloat()
                val answerBoxHeight = ANSWER_PAD_Y + ansLayout.height + 4f + expLayout.height + 5f + srcLayout.height + ANSWER_PAD_Y
                val cardHeight = CARD_PAD_Y + qLayout.height + 7f + optionsHeight + 6f + answerBoxHeight + CARD_PAD_Y

                // Keep every question + options + answer + explanation together on the same page.
                val hasSpaceOnCurrentPage = cursorY + cardHeight <= bottomLimit
                val isFreshPageTop = cursorY <= MARGIN_TOP + 1f
                if (!hasSpaceOnCurrentPage && !isFreshPageTop) {
                    startNextPage()
                }

                val cardTop = cursorY
                val cardRect = RectF(MARGIN_X, cardTop, MARGIN_X + CONTENT_WIDTH, cardTop + cardHeight)
                canvas.drawRoundRect(cardRect, 7f, 7f, cardBgPaint)
                canvas.drawRoundRect(cardRect, 7f, 7f, cardBorderPaint)

                var y = cardTop + CARD_PAD_Y
                drawLayout(canvas, qLayout, MARGIN_X + CARD_PAD_X, y)
                y += qLayout.height + 7f

                for (optLayout in optLayouts) {
                    drawLayout(canvas, optLayout, MARGIN_X + CARD_PAD_X + 8f, y)
                    y += optLayout.height + 4f
                }

                y += 6f
                val ansBoxLeft = MARGIN_X + CARD_PAD_X
                val ansBoxRect = RectF(ansBoxLeft, y, ansBoxLeft + cardInnerWidth, y + answerBoxHeight)
                canvas.drawRoundRect(ansBoxRect, 5f, 5f, answerBgPaint)
                canvas.drawRoundRect(ansBoxRect, 5f, 5f, answerBorderPaint)

                var ay = y + ANSWER_PAD_Y
                drawLayout(canvas, ansLayout, ansBoxLeft + ANSWER_PAD_X, ay)
                ay += ansLayout.height + 4f
                drawLayout(canvas, expLayout, ansBoxLeft + ANSWER_PAD_X, ay)
                ay += expLayout.height + 5f
                drawLayout(canvas, srcLayout, ansBoxLeft + ANSWER_PAD_X, ay)

                cursorY = cardTop + cardHeight + CARD_GAP
            }

            finishCurrentPage()
            outputFile.parentFile?.mkdirs()
            FileOutputStream(outputFile).use { out ->
                pdf.writeTo(out)
                out.flush()
            }
            return outputFile
        } finally {
            pdf.close()
        }
    }

    private fun buildLayout(text: String, paint: TextPaint, widthPx: Int): StaticLayout =
        StaticLayout.Builder
            .obtain(text, 0, text.length, paint, ceil(widthPx.toDouble()).toInt().coerceAtLeast(32))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(2f, 1.12f)
            .setIncludePad(false)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .build()

    private fun drawLayout(canvas: Canvas, layout: StaticLayout, x: Float, y: Float) {
        canvas.save()
        canvas.translate(x, y)
        layout.draw(canvas)
        canvas.restore()
    }
}
