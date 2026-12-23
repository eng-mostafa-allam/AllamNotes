package com.xnotes.platform

import com.xnotes.core.FakeTextMeasurer
import com.xnotes.core.geometry.Affine
import com.xnotes.core.infinite.EraseSession
import com.xnotes.core.model.ConnectorItem
import com.xnotes.core.model.EraseRule
import com.xnotes.core.model.Glue
import com.xnotes.core.model.GlueFollow
import com.xnotes.core.model.PagePattern
import com.xnotes.core.model.Routing
import com.xnotes.core.model.TextItem
import com.xnotes.core.text.ParaAlign
import com.xnotes.platform.MindMapCanvasBuilder.LayoutDirection
import com.xnotes.platform.MindMapTreeParser.MindMapNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MindMapLayoutTest {

    private val measurer = FakeTextMeasurer()

    /** Builds a 57-node Mind Map tree (1 root + 8 branches + 16 sub-branches + 32 leaves). */
    private fun buildLargeTree(arabic: Boolean = false): MindMapNode {
        var id = 1
        val branches = (1..8).map { b ->
            val subs = (1..2).map { s ->
                val leaves = (1..2).map { l ->
                    MindMapNode(
                        id = "n${id++}",
                        title = if (arabic) "مفهوم فرعي $b.$s.$l" else "Leaf Topic $b.$s.$l",
                        bullets = listOf(
                            if (arabic) "نقطة تفصيلية هامة للامتحان حول الموضوع $b.$s.$l" else "Important exam detail for item $b.$s.$l",
                            "Formula: \$x_{$b} = y_{$s} + z_{$l}\$",
                        ),
                    )
                }
                MindMapNode(
                    id = "n${id++}",
                    title = if (arabic) "فرع ثانوي $b.$s" else "Sub-branch $b.$s",
                    bullets = listOf(if (arabic) "ملخص سريع للفرع الثانوي" else "Quick sub-branch takeaway"),
                    children = leaves,
                )
            }
            MindMapNode(
                id = "n${id++}",
                title = if (arabic) "المحور الرئيسي $b" else "Main Branch $b",
                bullets = listOf(
                    if (arabic) "تعريف أساسي للمحور رقم $b" else "Core definition for branch $b",
                    if (arabic) "ملاحظة تطبيقية عملية" else "Practical application note",
                ),
                children = subs,
            )
        }
        return MindMapNode(
            id = "n0",
            title = if (arabic) "الخريطة الذهنية الشاملة للمادة" else "Comprehensive Course Mind Map",
            bullets = listOf(if (arabic) "ملخص جميع الفصول" else "Full syllabus overview"),
            children = branches,
        )
    }

    private fun assertZeroOverlapAndValidConnectors(
        built: MindMapCanvasBuilder.BuiltMindMapPage,
        expectedDirection: LayoutDirection,
    ) {
        assertEquals(expectedDirection, built.resolvedDirection)
        assertEquals(57, built.cards.size)
        assertEquals(56, built.connectors.size)

        val page = built.page
        val items = page.items

        // 1. Z-Order: ALL ConnectorItems MUST appear BEFORE ALL TextItems
        val firstCardIndex = items.indexOfFirst { it is TextItem }
        val lastConnectorIndex = items.indexOfLast { it is ConnectorItem }
        assertTrue("All connectors must precede all TextItems in Z-order", lastConnectorIndex < firstCardIndex)

        // 2. Every card is inside auto-sized page bounds and uses theme-adaptive defaultColor == null
        for (card in built.cards) {
            assertNull("TextItem must use defaultColor == null for Light/Dark compatibility", card.flow.defaultColor)
            val b = card.bounds()
            assertTrue("Card left ${b.left} >= 0", b.left >= 0.0)
            assertTrue("Card top ${b.top} >= 0", b.top >= 0.0)
            assertTrue("Card right ${b.right} <= pageW ${page.width}", b.right <= page.width + 0.1)
            assertTrue("Card bottom ${b.bottom} <= pageH ${page.height}", b.bottom <= page.height + 0.1)
        }

        // 3. Pairwise ZERO overlap across all 57 TextItem cards!
        for (i in built.cards.indices) {
            val a = built.cards[i].bounds()
            for (j in i + 1 until built.cards.size) {
                val b = built.cards[j].bounds()
                assertFalse(
                    "Cards $i ($a) and $j ($b) must NOT overlap in $expectedDirection",
                    MindMapCanvasBuilder.rectsOverlap(a, b),
                )
            }
        }

        // 4. Every connector is CURVED and glued strictly to confirmed ports 5 (right) and 7 (left)
        for (conn in built.connectors) {
            assertEquals(Routing.CURVED, conn.routing)
            assertTrue("Start must be glued", conn.start.glued)
            assertTrue("End must be glued", conn.end.glued)
            val sp = conn.start.point
            val ep = conn.end.point
            assertTrue(
                "Connector ports must be (5->7) or (7->5), got ($sp->$ep)",
                (sp == MindMapCanvasBuilder.PORT_RIGHT && ep == MindMapCanvasBuilder.PORT_LEFT) ||
                    (sp == MindMapCanvasBuilder.PORT_LEFT && ep == MindMapCanvasBuilder.PORT_RIGHT),
            )
            // Verify Glue.point resolves cleanly on target TextItem
            val startPt = Glue.point(conn.start.target!!, sp)
            val endPt = Glue.point(conn.end.target!!, ep)
            assertNotNull(startPt)
            assertNotNull(endPt)
            assertTrue("Start point matches Glue port", startPt!!.at.distanceTo(conn.start.at) < 0.01)
            assertTrue("End point matches Glue port", endPt!!.at.distanceTo(conn.end.at) < 0.01)
            assertTrue("Route has at least 2 points", conn.route().size >= 2)
        }
    }

    @Test
    fun zeroOverlapInLtrFor57Nodes() {
        val tree = buildLargeTree(arabic = false)
        val built = MindMapCanvasBuilder.buildMindMapPage(tree, measurer, LayoutDirection.LTR)
        assertZeroOverlapAndValidConnectors(built, LayoutDirection.LTR)
        assertTrue(
            "In LTR all connectors go parent PORT_RIGHT(5) -> child PORT_LEFT(7)",
            built.connectors.all { it.start.point == 5 && it.end.point == 7 },
        )
    }

    @Test
    fun zeroOverlapInRtlFor57ArabicNodes() {
        val tree = buildLargeTree(arabic = true)
        val built = MindMapCanvasBuilder.buildMindMapPage(tree, measurer, LayoutDirection.RTL)
        assertZeroOverlapAndValidConnectors(built, LayoutDirection.RTL)
        assertTrue(
            "In RTL all connectors go parent PORT_LEFT(7) -> child PORT_RIGHT(5)",
            built.connectors.all { it.start.point == 7 && it.end.point == 5 },
        )
    }

    @Test
    fun zeroOverlapInBilateralForLargeTree() {
        val tree = buildLargeTree(arabic = false)
        val built = MindMapCanvasBuilder.buildMindMapPage(tree, measurer, LayoutDirection.BILATERAL)
        assertZeroOverlapAndValidConnectors(built, LayoutDirection.BILATERAL)
        assertTrue("Bilateral has rightward connectors (5->7)", built.connectors.any { it.start.point == 5 && it.end.point == 7 })
        assertTrue("Bilateral has leftward connectors (7->5)", built.connectors.any { it.start.point == 7 && it.end.point == 5 })
    }

    @Test
    fun autoDirectionDefaultsToTopDownHierarchical() {
        val arabicSmall = MindMapNode(
            id = "n0",
            title = "الدوائر الكهربائية",
            children = listOf(
                MindMapNode("n1", "قانون أوم", listOf("الجهد يساوي التيار في المقاومة")),
                MindMapNode("n2", "قوانين كيرشوف", listOf("مجموع التيارات عند العقدة يساوي صفر")),
            ),
        )
        assertEquals(LayoutDirection.TOP_DOWN, MindMapCanvasBuilder.resolveDirection(arabicSmall, LayoutDirection.AUTO))
        assertEquals(LayoutDirection.TOP_DOWN, MindMapCanvasBuilder.resolveDirection(buildLargeTree(arabic = false), LayoutDirection.AUTO))
    }

    @Test
    fun topDownEnglishTreeHasZeroOverlapNumberedBranchesAndCleanTrunkWires() {
        val tree = buildLargeTree(arabic = false)
        val built = MindMapCanvasBuilder.buildMindMapPage(tree, measurer, LayoutDirection.AUTO)
        assertEquals(LayoutDirection.TOP_DOWN, built.resolvedDirection)
        assertEquals(57, built.cards.size)
        assertEquals(56, built.connectors.size)

        // Z-order: ALL connectors before ALL TextItems
        val firstCardIndex = built.page.items.indexOfFirst { it is TextItem }
        val lastConnectorIndex = built.page.items.indexOfLast { it is ConnectorItem }
        assertTrue("All connectors must precede all cards", lastConnectorIndex < firstCardIndex)

        // Zero pairwise overlap & all cards within page bounds + auto-color
        for (i in built.cards.indices) {
            val a = built.cards[i].bounds()
            assertNull(built.cards[i].flow.defaultColor)
            assertTrue(a.left >= 0.0 && a.top >= 0.0)
            assertTrue(a.right <= built.page.width + 0.1 && a.bottom <= built.page.height + 0.1)
            for (j in i + 1 until built.cards.size) {
                val b = built.cards[j].bounds()
                assertFalse("TOP_DOWN cards $i and $j must NOT overlap", MindMapCanvasBuilder.rectsOverlap(a, b))
            }
        }

        // Root is at top; Depth 1 branches are aligned on the same horizontal row and numbered 1..8 left-to-right
        val rootCard = built.cards.first()
        val depth1Connectors = built.connectors.filter { it.start.target === rootCard }
        assertEquals(8, depth1Connectors.size)
        val depth1Cards = depth1Connectors.map { it.end.target as TextItem }
        for ((idx, card) in depth1Cards.withIndex()) {
            assertTrue("Branch ${idx + 1} must be below root", card.bounds().top > rootCard.bounds().bottom)
            assertEquals("All Depth 1 branches align on one horizontal row", depth1Cards.first().bounds().top, card.bounds().top, 0.01)
            assertTrue("Branch ${idx + 1} must be auto-numbered", card.text.contains("${idx + 1}. Main Branch ${idx + 1}"))
        }
        for (i in 0 until depth1Cards.lastIndex) {
            assertTrue("LTR branches increase left-to-right", depth1Cards[i].bounds().right < depth1Cards[i + 1].bounds().left)
        }

        // All connectors are ROUNDED and cleanly glued (PORT_BOTTOM->PORT_TOP for root->branch, PORT_LEFT->PORT_LEFT for LTR children)
        for (conn in built.connectors) {
            assertEquals(Routing.ROUNDED, conn.routing)
            assertTrue(conn.start.glued && conn.end.glued)
            if (conn.start.target === rootCard) {
                assertEquals(MindMapCanvasBuilder.PORT_BOTTOM, conn.start.point)
                assertEquals(MindMapCanvasBuilder.PORT_TOP, conn.end.point)
            } else {
                assertEquals(MindMapCanvasBuilder.PORT_LEFT, conn.start.point)
                assertEquals(MindMapCanvasBuilder.PORT_LEFT, conn.end.point)
            }
        }
    }

    @Test
    fun topDownArabicTreeOrdersBranchesRtlWithZeroOverlapAndNoDoubleNumbering() {
        val tree = buildLargeTree(arabic = true)
        val built = MindMapCanvasBuilder.buildMindMapPage(tree, measurer, LayoutDirection.TOP_DOWN)
        assertEquals(LayoutDirection.TOP_DOWN, built.resolvedDirection)
        assertEquals(57, built.cards.size)

        for (i in built.cards.indices) {
            for (j in i + 1 until built.cards.size) {
                assertFalse(
                    "Arabic TOP_DOWN cards $i and $j must NOT overlap",
                    MindMapCanvasBuilder.rectsOverlap(built.cards[i].bounds(), built.cards[j].bounds()),
                )
            }
        }

        val rootCard = built.cards.first()
        val depth1Connectors = built.connectors.filter { it.start.target === rootCard }
        assertEquals(8, depth1Connectors.size)
        // RTL: branch #1 appears on the right, branch #8 on the left
        val b1 = built.cards.first { it.text.contains("1. المحور الرئيسي 1") }
        val b8 = built.cards.first { it.text.contains("8. المحور الرئيسي 8") }
        assertTrue("Arabic RTL branch 1 must be to the right of branch 8", b1.bounds().left > b8.bounds().right)

        val childConnectors = built.connectors.filter { it.start.target !== rootCard }
        assertTrue(
            "Arabic TOP_DOWN child spines use PORT_RIGHT -> PORT_RIGHT",
            childConnectors.all { it.start.point == MindMapCanvasBuilder.PORT_RIGHT && it.end.point == MindMapCanvasBuilder.PORT_RIGHT },
        )

        // Already-numbered titles should NOT get double-numbered
        assertEquals("1. Intro", MindMapCanvasBuilder.numberedBranchTitle("1. Intro", 1))
        assertEquals("2. Basics", MindMapCanvasBuilder.numberedBranchTitle("Basics", 2))
    }

    @Test
    fun buildMindMapCanvasCreatesInfiniteDocumentWithOverviewAndBranchWaypoints() {
        val tree = buildLargeTree(arabic = false)
        val built = MindMapCanvasBuilder.buildMindMapCanvas(tree, measurer, LayoutDirection.AUTO, title = "Course Map")
        val doc = built.document

        assertEquals(LayoutDirection.TOP_DOWN, built.resolvedDirection)
        assertEquals(PagePattern.DOTS, doc.background.pattern)
        assertNull("lastView must be null so opening auto-fits", doc.lastView)
        assertEquals(57 + 56, doc.itemCount)

        // Z-order in InfiniteDocument: connectors first, cards second
        val firstCard = doc.items.indexOfFirst { it is TextItem }
        val lastConn = doc.items.indexOfLast { it is ConnectorItem }
        assertTrue(lastConn < firstCard)

        // Waypoints: 1 Overview + 8 Depth-1 branches = 9 waypoints
        assertEquals(9, doc.waypoints.size)
        assertEquals("Overview", doc.waypoints[0].name)
        assertTrue(doc.waypoints[1].name.startsWith("1. "))
        assertTrue(doc.waypoints[8].name.startsWith("8. "))
        assertTrue(doc.waypoints.all { it.zoom > 0.0 && it.cx.isFinite() && it.cy.isFinite() })
    }

    @Test
    fun summaryPagesPaginateCleanlyWithZeroCardOverlap() {
        val longSummary = buildString {
            append("# Final Exam Summary\n\n")
            for (i in 1..10) {
                append("## Section $i: Important Concepts\n")
                for (j in 1..6) {
                    append("- Key point $i.$j explaining core principles, derivations, and applications.\n")
                }
                append("\n")
            }
        }
        val pages = MindMapCanvasBuilder.buildSummaryPages(longSummary, 840.0, 1188.0, measurer)
        assertTrue("Long summary splits across multiple pages", pages.size >= 2)
        for (page in pages) {
            val cards = page.items.filterIsInstance<TextItem>()
            for (i in cards.indices) {
                assertNull(cards[i].flow.defaultColor)
                for (j in i + 1 until cards.size) {
                    assertFalse(
                        "Summary cards on same page must not overlap",
                        MindMapCanvasBuilder.rectsOverlap(cards[i].bounds(), cards[j].bounds()),
                    )
                }
            }
        }
    }

    @Test
    fun mindMapAlignsRootAndBranchesCenteredAndArabicBodyRight() {
        val arabicTree = buildLargeTree(arabic = true)
        val builtAr = MindMapCanvasBuilder.buildMindMapCanvas(arabicTree, measurer, LayoutDirection.TOP_DOWN)
        val rootAr = builtAr.cards.first()
        assertEquals("Root heading must be centered", ParaAlign.CENTER, rootAr.flow.paragraphs.first().align)
        val depth1Ar = builtAr.connectors.filter { it.start.target === rootAr }.map { it.end.target as TextItem }
        assertTrue(depth1Ar.isNotEmpty())
        for (branch in depth1Ar) {
            assertEquals("Depth 1 heading must be centered", ParaAlign.CENTER, branch.flow.paragraphs.first().align)
            val bodyParas = branch.flow.paragraphs.drop(1)
            assertTrue(bodyParas.isNotEmpty())
            assertTrue("Arabic bullets must align RIGHT", bodyParas.all { it.align == ParaAlign.RIGHT })
        }

        val englishTree = buildLargeTree(arabic = false)
        val builtEn = MindMapCanvasBuilder.buildMindMapCanvas(englishTree, measurer, LayoutDirection.TOP_DOWN)
        val rootEn = builtEn.cards.first()
        assertEquals("English root heading must be centered", ParaAlign.CENTER, rootEn.flow.paragraphs.first().align)
        val depth1En = builtEn.connectors.filter { it.start.target === rootEn }.map { it.end.target as TextItem }
        for (branch in depth1En) {
            assertEquals("English Depth 1 heading must be centered", ParaAlign.CENTER, branch.flow.paragraphs.first().align)
            val bodyParas = branch.flow.paragraphs.drop(1)
            assertTrue("English bullets must align LEFT", bodyParas.all { it.align == ParaAlign.LEFT })
        }

        // Verify wider cards and spacious branch gaps for readability & handwriting
        assertTrue("Root card width >= 540", rootEn.bounds().w >= 540.0)
        assertTrue("Branch card width >= 400", depth1En.first().bounds().w >= 400.0)
        val sortedBranches = depth1En.sortedBy { it.bounds().left }
        val minGap = sortedBranches.zipWithNext().minOf { (a, b) -> b.bounds().left - a.bounds().right }
        assertTrue("Horizontal gap between branches must allow handwriting (>= 100px), got $minGap", minGap >= 100.0)
    }

    @Test
    fun crowdedBulletsExpandIntoChildTreeCardsWithZeroOverlap() {
        val crowded = MindMapNode(
            id = "root",
            title = "أنظمة التشغيل",
            children = listOf(
                MindMapNode(
                    id = "b1",
                    title = "إدارة الذاكرة",
                    bullets = listOf(
                        "التقسيم إلى صفحات: تقسيم الذاكرة الافتراضية إلى وحدات ثابتة الحجم لسهولة التخصيص",
                        "التجزئة: تقسيم البرنامج حسب الوحدات المنطقية مثل الكود والبيانات والمكدس",
                        "الذاكرة الافتراضية: السماح بتشغيل برامج أكبر من حجم الذاكرة الفيزيائية المتاحة",
                        "استبدال الصفحات: خوارزميات مثل LRU و FIFO لإخراج الصفحات الأقل استخداماً",
                    ),
                ),
                MindMapNode(
                    id = "b2",
                    title = "جدولة المعالج",
                    bullets = listOf(
                        "Round Robin: توزيع شريحة زمنية متساوية على كل عملية بالتناوب",
                        "Shortest Job First: اختيار العملية الأقصر زمنياً لتقليل متوسط وقت الانتظار",
                        "Priority Scheduling: تنفيذ العمليات ذات الأولوية الأعلى أولاً مع منع التجويع",
                    ),
                ),
            ),
        )
        val built = MindMapCanvasBuilder.buildMindMapCanvas(crowded, measurer, LayoutDirection.TOP_DOWN)
        // 1 root + 2 branches + 4 expanded details + 3 expanded details = 10 cards, 9 connectors
        assertEquals(10, built.cards.size)
        assertEquals(9, built.connectors.size)
        for (i in built.cards.indices) {
            for (j in i + 1 until built.cards.size) {
                assertFalse(
                    "Expanded detail cards $i and $j must not overlap",
                    MindMapCanvasBuilder.rectsOverlap(built.cards[i].bounds(), built.cards[j].bounds()),
                )
            }
        }
    }

    @Test
    fun mindMapConnectorsAreProtectedFromEraserYetFollowMovedCards() {
        val tree = MindMapNode(
            id = "n0",
            title = "Physics",
            children = listOf(
                MindMapNode("n1", "Mechanics", listOf("Force = mass * acceleration")),
                MindMapNode("n2", "Optics", listOf("Snell's law of refraction")),
            ),
        )
        val built = MindMapCanvasBuilder.buildMindMapCanvas(tree, measurer, LayoutDirection.TOP_DOWN)
        val doc = built.document
        assertEquals(2, built.connectors.size)

        for (conn in built.connectors) {
            assertTrue("Mind map connector should be locked", conn.locked)
            assertFalse("EraseRule.erasable must be false for locked mind map connector", EraseRule.erasable(conn))
            val mid = conn.route()[conn.route().size / 2]
            assertFalse("EraseRule.takes must be false", EraseRule.takes(conn, mid.x, mid.y, 40.0))

            // Normal unlocked user connectors glued between TextItems remain erasable; locked mind-map connectors are protected
            conn.locked = false
            assertTrue("Unlocked user connector glued between TextItems must remain erasable", EraseRule.erasable(conn))
            conn.locked = true

            // Infinite Canvas EraseSession (both whole-item and area modes) must not erase the connector
            val wholeSession = EraseSession(doc)
            wholeSession.erase(mid.x, mid.y, 40.0, area = false)
            assertTrue("Whole-item EraseSession must take nothing on mind map connector", wholeSession.isEmpty)

            val areaSession = EraseSession(doc)
            areaSession.erase(mid.x, mid.y, 40.0, area = true)
            assertTrue("Area EraseSession must take nothing on mind map connector", areaSession.isEmpty)
        }
        assertEquals("All mind map connectors remain in document after erasing", 2, doc.items.count { it is ConnectorItem })

        // Verify GlueFollow STILL moves a locked connector's glued end when its card is moved!
        val branchCard = built.connectors.first().end.target as TextItem
        val conn = built.connectors.first()
        val endBefore = conn.end.at
        val follow = GlueFollow.of(listOf(branchCard), doc.items, doc::holds, rigid = true, pin = true)
        assertFalse("GlueFollow must include locked connector glued to moving card", follow.isEmpty)
        val dx = 120.0
        val dy = 45.0
        branchCard.translate(dx, dy)
        follow.follow(Affine.translateBy(dx, dy))
        assertEquals(endBefore.x + dx, conn.end.at.x, 0.5)
        assertEquals(endBefore.y + dy, conn.end.at.y, 0.5)
    }
}
