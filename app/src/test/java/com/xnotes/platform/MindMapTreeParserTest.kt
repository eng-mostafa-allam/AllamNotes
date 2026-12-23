package com.xnotes.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MindMapTreeParserTest {

    @Test
    fun parsesArabicAndEnglishIndentedMarkdownTreeWithLatex() {
        val md = """
            # ميكانيكا الموائع (Fluid Mechanics)
            - دراسة سلوك الموائع الساكنة والمتحركة

            ## خصائص الموائع (Fluid Properties)
            - الكثافة: ${'$'}\rho = \frac{m}{V}${'$'}
            - اللزوجة الديناميكية ${'$'}\mu${'$'}

            ### قانون نيوتن للزوجة
            - إجهاد القص يتناسب طردياً مع معدل الانفعال
            $$
            \tau = \mu \frac{du}{dy}
            $$

            #### الموائع النيوتونية
            - الماء والهواء عند درجات حرارة قياسية

            ## معادلة برنولي (Bernoulli Equation)
            - حفظ الطاقة على خط الانسياب: ${'$'}P + \frac{1}{2}\rho v^2 + \rho g z = \text{const}${'$'}
        """.trimIndent()

        val root = MindMapTreeParser.parse(md)
        assertEquals("ميكانيكا الموائع (Fluid Mechanics)", root.title)
        assertEquals(1, root.bullets.size)
        assertEquals(2, root.children.size)

        val props = root.children[0]
        assertEquals("خصائص الموائع (Fluid Properties)", props.title)
        assertTrue(props.bullets.any { it.contains("\\frac{m}{V}") })
        assertEquals(1, props.children.size)

        val newton = props.children[0]
        assertEquals("قانون نيوتن للزوجة", newton.title)
        assertTrue("Display LaTeX block preserved", newton.bullets.any { it.contains("\\tau = \\mu") })
        assertEquals(1, newton.children.size)
        assertEquals("الموائع النيوتونية", newton.children[0].title)

        val bernoulli = root.children[1]
        assertTrue(bernoulli.bullets.any { it.contains("\\rho g z") })
    }

    @Test
    fun enforcesMaxDepthFourByFoldingDeeperHeadingsIntoBullets() {
        val md = """
            # Root
            ## Level 1
            ### Level 2
            #### Level 3 Leaf
            - Leaf detail
            ##### Level 4 Too Deep
            - Deep bullet
            ###### Level 5 Even Deeper
        """.trimIndent()

        val root = MindMapTreeParser.parse(md)
        assertTrue("Max depth must not exceed 3 (4 levels total)", root.maxDepth() <= MindMapTreeParser.MAX_DEPTH)
        val leaf = root.children[0].children[0].children[0]
        assertEquals("Level 3 Leaf", leaf.title)
        assertTrue("Deeper heading folded safely as bold bullet", leaf.bullets.any { it.contains("Level 4 Too Deep") })
        assertTrue("Deeper bullet preserved", leaf.bullets.any { it.contains("Deep bullet") })
    }

    @Test
    fun handlesTruncatedMarkdownOutputGracefullyWithoutCrashing() {
        val truncated = """
            ```markdown
            # Semiconductor Physics
            ## PN Junction
            - Built-in potential ${'$'}V_{bi} = \frac{kT}{q}\ln\left(\frac{N_A N_D}{n_i^2}\right)${'$'}
            ### Depletion Region
            $$
            W = \sqrt{\frac{2\epsilon}{q}
        """.trimIndent()

        val root = MindMapTreeParser.parse(truncated)
        assertEquals("Semiconductor Physics", root.title)
        assertEquals(1, root.children.size)
        assertEquals("PN Junction", root.children[0].title)
        assertEquals("Depletion Region", root.children[0].children[0].title)
        assertTrue("Truncated LaTeX kept safely", root.children[0].children[0].bullets.any { it.contains("W =") })
    }

    @Test
    fun fallsBackToJsonTreeAndRecoversTruncatedJson() {
        val json = """
            {
              "title": "الإلكترونيات التناظرية",
              "bullets": ["تضخيم الإشارات المستمرة"],
              "children": [
                {
                  "title": "BJT Amplifier",
                  "bullets": ["Current-controlled: I_C = \\beta I_B"],
                  "children": [
                    { "title": "Common Emitter", "bullets": ["High voltage gain", "180° phase shift"] }
                  ]
                }
              ]
            }
        """.trimIndent()

        val root = MindMapTreeParser.parse(json)
        assertEquals("الإلكترونيات التناظرية", root.title)
        assertEquals(1, root.children.size)
        assertEquals("BJT Amplifier", root.children[0].title)
        assertEquals(1, root.children[0].children.size)
        assertEquals("Common Emitter", root.children[0].children[0].title)

        // Truncated JSON cut off mid-stream
        val truncatedJson = """{"title": "Signals", "children": [{"title": "Fourier", "bullets": ["Frequency domain"""
        val recovered = MindMapTreeParser.parse(truncatedJson)
        assertEquals("Signals", recovered.title)
        assertEquals(1, recovered.children.size)
        assertEquals("Fourier", recovered.children[0].title)
    }

    @Test
    fun editableMarkdownRoundTripsCleanlyAndOfflineOutlineBuildsTree() {
        val outline = listOf(
            MindMapTreeParser.OutlineEntry("Chapter 1: Intro", level = 0, page = 1),
            MindMapTreeParser.OutlineEntry("1.1 Definitions", level = 1, page = 2),
            MindMapTreeParser.OutlineEntry("1.2 Units", level = 1, page = 5),
            MindMapTreeParser.OutlineEntry("Chapter 2: Kinematics", level = 0, page = 10),
        )
        val built = MindMapTreeParser.fromOutlines("Course Notes", outline)
        assertEquals("Course Notes", built.title)
        assertEquals(2, built.children.size)
        assertEquals(2, built.children[0].children.size)

        val serialized = MindMapTreeParser.toEditableMarkdown(built)
        val reparsed = MindMapTreeParser.parse(serialized)
        assertEquals(built.title, reparsed.title)
        assertEquals(built.totalNodes(), reparsed.totalNodes())
    }

    @Test
    fun extractsOptionalStickerTagsAndRemovesThemFromVisibleNodeText() {
        val parsed = MindMapTreeParser.parse(
            """
                # Revision [sticker:exam]
                - Key equation [sticker:formula]
                ## Important [sticker:warning] [sticker:star]
                - Verify result [sticker:check]
            """.trimIndent(),
        )

        assertEquals("Revision", parsed.title)
        assertEquals(
            listOf(MindMapTreeParser.StickerTag.EXAM, MindMapTreeParser.StickerTag.FORMULA),
            parsed.stickers,
        )
        assertEquals(listOf("Key equation"), parsed.bullets)
        assertEquals("Important", parsed.children.single().title)
        assertEquals(
            listOf(
                MindMapTreeParser.StickerTag.WARNING,
                MindMapTreeParser.StickerTag.STAR,
                MindMapTreeParser.StickerTag.CHECK,
            ),
            parsed.children.single().stickers,
        )
        assertEquals(listOf("Verify result"), parsed.children.single().bullets)
        assertTrue(MindMapTreeParser.toEditableMarkdown(parsed).contains("[sticker:exam]"))
        assertTrue(MindMapTreeParser.toEditableMarkdown(parsed).contains("[sticker:warning]"))
    }
}
