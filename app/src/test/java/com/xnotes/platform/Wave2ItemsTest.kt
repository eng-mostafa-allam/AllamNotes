package com.xnotes.platform

import com.xnotes.core.text.MarkdownMathNormalizer
import com.xnotes.core.text.MarkdownMathNormalizer.InlineToken
import com.xnotes.core.util.DocumentKind
import com.xnotes.settings.Preferences
import com.xnotes.ui.MdPreviewBlock
import com.xnotes.ui.StudySaveFormat
import com.xnotes.ui.findMatchingMarkdownBlockIndices
import com.xnotes.ui.isRtlDominant
import com.xnotes.ui.parseMarkdownPreviewBlocks
import com.xnotes.ui.sanitizeStudySaveStem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * Focused JVM unit tests for Wave 1 / Phase 12 (Items 23, 24-Phase 1, 26, and 27-Option A1):
 * - `normalizeAiMarkdownMath` & `tokenizeInlineMarkdown` (delimiters, code fences, prices, shell vars, Arabic RTL)
 * - `StudySaveFormat` + `Preferences` persistence (`lastStudySaveFormat`, `aiStartInBackground`)
 * - `DocumentKind.MARKDOWN` + Gate 0 Drive Sync exclusion + local-only ghost folder invariant
 * - `DocumentMarkdownExtractor.readMarkdownStreamDirect` (direct UTF-8 + BOM strip + 2 MB RAM cap, zero OCR)
 */
class Wave2ItemsTest {

    // --- Item 23: normalizeAiMarkdownMath & inline math tokenizer ---

    @Test
    fun normalizeAiMarkdownMath_convertsBracketsAndMathFences_withoutTouchingCode() {
        val input = """
            # قوانين الفيزياء

            المعادلة المضمنة: \(E = mc^2\) مع نص عربي.

            \[
            \int_0^\infty e^{-x^2}\,dx = \frac{\sqrt{\pi}}{2}
            \]

            Single line display:
            \[ F = G \frac{m_1 m_2}{r^2} \]

            ```latex
            \nabla \cdot \mathbf{E} = \frac{\rho}{\varepsilon_0}
            ```

            ```math
            ${'$'}${'$'}a^2 + b^2 = c^2${'$'}${'$'}
            ```

            ```kotlin
            val keepBracket = "\\[x\\] and \\(y\\)"
            val price = "$50"
            ```

            Inline code `\(not_math\)` and `\[also_not\]` stays untouched.
        """.trimIndent()

        val out = MarkdownMathNormalizer.normalizeAiMarkdownMath(input)

        // Inline \(...\) converted to $...$
        assertTrue(out.contains("المعادلة المضمنة: \$E = mc^2\$ مع نص عربي."))
        // Multi-line \[...\] converted to $$...$$
        assertTrue(out.contains("$$\n\\int_0^\\infty e^{-x^2}\\,dx = \\frac{\\sqrt{\\pi}}{2}\n$$"))
        // Single-line \[...\] converted to $$...$$
        assertTrue(out.contains("$$\nF = G \\frac{m_1 m_2}{r^2}\n$$"))
        // ```latex and ```math converted to $$...$$ without double-wrapping
        assertTrue(out.contains("$$\n\\nabla \\cdot \\mathbf{E} = \\frac{\\rho}{\\varepsilon_0}\n$$"))
        assertTrue(out.contains("$$\na^2 + b^2 = c^2\n$$"))
        assertFalse(out.contains("\$\$a^2 + b^2 = c^2\$\$\n\$\$"))
        // Regular Kotlin fence untouched
        assertTrue(out.contains("```kotlin\nval keepBracket = \"\\\\[x\\\\] and \\\\(y\\\\)\"\nval price = \"\$50\"\n```"))
        // Inline code spans untouched
        assertTrue(out.contains("Inline code `\\(not_math\\)` and `\\[also_not\\]` stays untouched."))
    }

    @Test
    fun normalizeAiMarkdownMath_preservesTablesAndCallouts() {
        val input = """
            | Law | Formula |
            | --- | --- |
            | Newton | \(F = ma\) |
            | Ohm | \[V = IR\] |

            > [!IMPORTANT]
            > تذكر دائماً: \(P = IV\)
        """.trimIndent()

        val out = MarkdownMathNormalizer.normalizeAiMarkdownMath(input)
        assertTrue(out.contains("| Newton | \$F = ma\$ |"))
        assertTrue(out.contains("| Ohm | \$\$V = IR\$\$ |"))
        assertTrue(out.contains("> تذكر دائماً: \$P = IV\$"))

        val blocks = parseMarkdownPreviewBlocks(input)
        assertTrue(blocks.any { it is MdPreviewBlock.Table && it.rows.size == 2 })
        assertTrue(blocks.any { it is MdPreviewBlock.Callout && it.tag == "IMPORTANT" })
    }

    @Test
    fun tokenizeInlineMarkdown_neverCorruptsPricesOrShellVariables() {
        val cases = listOf(
            "Total cost is \$50 today.",
            "Range is \$10 and \$20 per book.",
            "Tickets cost \$10-\$20 or (\$15/\$25).",
            "Export \$HOME and \$PATH in shell.",
            "Escaped \\\$x\\\$ stays literal.",
        )
        for (line in cases) {
            val tokens = MarkdownMathNormalizer.tokenizeInlineMarkdown(line)
            val mathTokens = tokens.filterIsInstance<InlineToken.Math>()
            assertTrue("Should not treat currency/shell var as math in: $line (got $mathTokens)", mathTokens.isEmpty())
        }

        // Genuine inline math + Arabic + price in the SAME line
        val mixed = "السعر \$50 بينما المعادلة \$x^2 + y^2 = r^2\$ و `\$HOME` صحيحة."
        val tokens = MarkdownMathNormalizer.tokenizeInlineMarkdown(mixed)
        val maths = tokens.filterIsInstance<InlineToken.Math>()
        val codes = tokens.filterIsInstance<InlineToken.Code>()
        assertEquals(1, maths.size)
        assertEquals("x^2 + y^2 = r^2", maths[0].latex)
        assertFalse(maths[0].display)
        assertEquals(1, codes.size)
        assertEquals("\$HOME", codes[0].text)
    }

    @Test
    fun rtlDetectionAndSearchJump_workForArabicAndEnglish() {
        assertTrue(isRtlDominant("قانون أوم: \$V = IR\$"))
        assertFalse(isRtlDominant("Ohm's law: \$V = IR\$"))

        val blocks = parseMarkdownPreviewBlocks(
            """
            # Thermodynamics
            First law: \(\Delta U = Q - W\)
            ## القانون الثاني
            الانتروبي تزداد دائماً.
            """.trimIndent(),
        )
        assertEquals(listOf(1), findMatchingMarkdownBlockIndices(blocks, "Delta U"))
        assertEquals(listOf(3), findMatchingMarkdownBlockIndices(blocks, "الانتروبي"))
    }

    // --- Items 24 & 26: Save format + Start in background preferences ---

    @Test
    fun studySaveFormatAndPreferences_roundTripCleanly() {
        assertEquals("Lecture 1", sanitizeStudySaveStem("Lecture 1.pdf", "Fallback"))
        assertEquals("Lecture 1", sanitizeStudySaveStem("Lecture 1.xnote", "Fallback"))
        assertEquals("Ch_1_Notes", sanitizeStudySaveStem("Ch/1:Notes", "Fallback"))
        assertEquals(StudySaveFormat.NOTE, StudySaveFormat.fromId("xnote"))
        assertEquals(StudySaveFormat.PDF, StudySaveFormat.fromId("pdf"))
        assertEquals(StudySaveFormat.PDF, StudySaveFormat.fromId("unknown"))

        val prefs = Preferences(
            lastStudyOutputKind = "mind_map",
            lastStudySaveFormat = "xnote",
            aiStartInBackground = true,
        )
        val restored = Preferences.fromJson(prefs.toJson())
        assertEquals("mind_map", restored.lastStudyOutputKind)
        assertEquals("xnote", restored.lastStudySaveFormat)
        assertTrue(restored.aiStartInBackground)

        val defaults = Preferences.fromJson(org.json.JSONObject())
        assertEquals("pdf", defaults.lastStudySaveFormat)
        assertFalse(defaults.aiStartInBackground)
    }

    // --- Item 27: DocumentKind.MARKDOWN + Gate 0 Drive Sync Exclusion ---

    @Test
    fun documentKindMarkdown_extensionParsingAndSuffixHelpers() {
        assertEquals(DocumentKind.MARKDOWN, DocumentKind.ofName("summary.md"))
        assertEquals(DocumentKind.MARKDOWN, DocumentKind.ofName("LECTURE.MD"))
        assertEquals(DocumentKind.MARKDOWN, DocumentKind.ofName("notes.markdown"))
        assertTrue(DocumentKind.isDocument("chapter1.md"))
        assertEquals("summary", DocumentKind.stripSuffix("summary.md"))
        assertEquals("notes", DocumentKind.stripSuffix("notes.markdown"))
        assertEquals("summary.md", DocumentKind.withSuffix("summary", DocumentKind.MARKDOWN))
        assertEquals("summary.md", DocumentKind.withSuffix("summary.md", DocumentKind.MARKDOWN))
    }

    @Test
    fun driveSyncGate0_excludesMarkdownAndTreatsMarkdownOnlyFolderAsGhost() {
        // Gate 0 file-level invariant
        assertTrue(DriveFolderSyncEngine.isLocalFileSyncable("lecture.pdf"))
        assertTrue(DriveFolderSyncEngine.isLocalFileSyncable("board.xcanvas"))
        assertTrue(DriveFolderSyncEngine.isLocalFileSyncable("notes.md"))
        assertTrue(DriveFolderSyncEngine.isLocalFileSyncable("notes.markdown"))
        assertFalse(DriveFolderSyncEngine.isLocalFileSyncable("handwriting.xnote"))
        assertFalse(DriveFolderSyncEngine.isLocalFileSyncable("sheet.docx"))

        // Folder containing ONLY ignored local files (e.g. .md) -> isLocalOnlyGhost = true, no syncable files
        val plan = DriveFolderSyncEngine.buildSyncPlan(
            scopeKey = "user@test|driveRoot|tree://root",
            treeUri = "tree://root",
            rootLocalId = "local-root",
            rootLocalName = "Xnotes",
            rootDriveId = "drive-root",
            isInitialSync = false,
            baseFolders = emptyList(),
            baseFiles = emptyList(),
            localFolders = listOf(
                DriveFolderSyncEngine.LocalFolderNode(
                    localId = "local-root/MarkdownNotes",
                    parentLocalId = "local-root",
                    name = "MarkdownNotes",
                    modified = 100L,
                    depth = 1,
                    isLocalOnlyGhost = true,
                ),
            ),
            localFiles = emptyList(),
            remoteFolders = emptyList(),
            remoteFiles = emptyList(),
        )

        // Ghost folder with only .md files must NEVER create an empty remote folder or upload anything!
        assertTrue("Ghost .md-only folder should produce zero Drive sync ops, got: ${plan.ops}", plan.ops.isEmpty())
    }

    // --- Item 27: Direct .md extraction without OCR ---

    @Test
    fun documentMarkdownExtractor_readsMarkdownDirectlyWithBomStripAndSizeCap() {
        val raw = "\uFEFF# ملخص المحاضرة\n\nالقانون: \\(F = ma\\)\n\n\\[\nE = mc^2\n\\]\n"
        val extracted = DocumentMarkdownExtractor.readMarkdownStreamDirect(
            ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)),
        )
        assertNotNull(extracted)
        assertFalse("UTF-8 BOM must be stripped", extracted!!.startsWith("\uFEFF"))
        assertTrue(extracted.contains("# ملخص المحاضرة"))
        assertTrue(extracted.contains("القانون: \$F = ma\$"))
        assertTrue(extracted.contains("$$\nE = mc^2\n$$"))

        // Oversized stream rejected safely (2 GB RAM protection)
        val oversized = ByteArray(1024) { 'a'.code.toByte() }
        val rejected = DocumentMarkdownExtractor.readMarkdownStreamDirect(
            ByteArrayInputStream(oversized),
            maxBytes = 512,
        )
        assertNull("Oversized markdown stream must return null instead of allocating unbounded memory", rejected)
    }
}
