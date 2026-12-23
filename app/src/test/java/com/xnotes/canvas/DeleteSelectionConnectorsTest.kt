package com.xnotes.canvas

import com.xnotes.core.FakeSurfaceFactory
import com.xnotes.core.FakeTextMeasurer
import com.xnotes.core.geometry.Pt
import com.xnotes.core.history.History
import com.xnotes.core.model.ConnectorEnd
import com.xnotes.core.model.ConnectorItem
import com.xnotes.core.model.Document
import com.xnotes.core.model.Glue
import com.xnotes.core.model.Page
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.Routing
import com.xnotes.core.model.TextItem
import com.xnotes.core.pal.FontFace
import com.xnotes.platform.MindMapCanvasBuilder
import com.xnotes.ui.theme.Palette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards Item 18: deleting a Mind Map node (or any glued item) via [InteractionController.deleteSelection]
 * must also erase every [ConnectorItem] on the same page glued to that item (`start.target` or `end.target`)
 * inside the SAME `EraseItems` command so zero orphan connectors remain and a single Undo restores everything.
 */
class DeleteSelectionConnectorsTest {

    private val measurer = FakeTextMeasurer()

    private fun card(x: Double, y: Double, label: String): TextItem {
        val flow = TextItem.boxFlow(rgba = null, pointSize = 13.0, face = FontFace.SANS)
        flow.paragraphs.addAll(com.xnotes.core.text.MarkdownParser.parse("**$label**"))
        return TextItem(pos = Pt(x, y), width = 180.0, autoWidth = false, flow = flow, measurer = measurer)
    }

    private fun connect(from: TextItem, to: TextItem): ConnectorItem {
        val sPt = Glue.point(from, MindMapCanvasBuilder.PORT_RIGHT)!!.at
        val ePt = Glue.point(to, MindMapCanvasBuilder.PORT_LEFT)!!.at
        return ConnectorItem(
            routing = Routing.CURVED,
            start = ConnectorEnd(sPt, from, MindMapCanvasBuilder.PORT_RIGHT),
            end = ConnectorEnd(ePt, to, MindMapCanvasBuilder.PORT_LEFT),
            strokeRgba = Rgba(37, 118, 210, 255),
            strokeWidth = 2.5,
        )
    }

    @Test
    fun deletingNodeRemovesGluedConnectorsAndSingleUndoRestoresBothInZOrder() {
        val root = card(50.0, 200.0, "Root")
        val childA = card(340.0, 100.0, "Child A")
        val childB = card(340.0, 300.0, "Child B")
        val other1 = card(50.0, 500.0, "Other 1")
        val other2 = card(340.0, 500.0, "Other 2")

        val connA = connect(root, childA)
        val connB = connect(root, childB)
        val connOther = connect(other1, other2)

        // Z-order: connectors before cards (same as MindMapCanvasBuilder)
        val page = Page(
            800.0,
            800.0,
            mutableListOf(connA, connB, connOther, root, childA, childB, other1, other2),
        )
        page.pdfPage = 0
        val doc = Document(mutableListOf(page))
        val st = CanvasState(doc, FakeSurfaceFactory(), Palette.DEFAULT).apply {
            viewportW = 900
            viewportH = 900
            relayout()
            paintPageBackground = { _, _, _, _ -> }
        }
        val history = History()
        val ctrl = InteractionController(st, history, measurer, requestRender = {})

        // Warm caches so we also verify in-place cache repair (no full cache drop!)
        st.cacheFor(page)
        st.backgroundFor(page)
        val inkBuiltBefore = st.inkLayer(page)!!.built()
        val bgBuiltBefore = st.backgroundLayer(page)!!.built()
        assertTrue("Ink cache should be warm before delete", inkBuiltBefore > 0)
        assertTrue("Background cache should be warm before delete", bgBuiltBefore > 0)

        // 1. Select ONLY childA (NOT connA) and delete
        ctrl.selectPlaced(0, listOf(childA))
        ctrl.deleteSelection()

        assertFalse("childA must be deleted", page.items.any { it === childA })
        assertFalse("Glued connector connA must NOT be left orphaned", page.items.any { it === connA })
        assertTrue("Sibling connector connB must remain", page.items.any { it === connB })
        assertTrue("Unrelated connector connOther must remain", page.items.any { it === connOther })
        assertTrue("Root card must remain", page.items.any { it === root })
        assertEquals("Ink cache must be repaired in place, not dropped", inkBuiltBefore, st.inkLayer(page)!!.built())
        assertEquals("Background cache must stay intact", bgBuiltBefore, st.backgroundLayer(page)!!.built())

        // 2. Single Undo must restore BOTH childA AND connA (with connA before childA in Z-order!)
        assertTrue(history.canUndo)
        history.undo()
        assertTrue("childA restored on single Undo", page.items.any { it === childA })
        assertTrue("connA restored on single Undo", page.items.any { it === connA })
        val idxConnA = page.items.indexOfFirst { it === connA }
        val idxChildA = page.items.indexOfFirst { it === childA }
        assertTrue("Restored connector must stay behind card in Z-order", idxConnA < idxChildA)

        // 3. Single Redo must remove BOTH childA AND connA again
        assertTrue(history.canRedo)
        history.redo()
        assertFalse(page.items.any { it === childA })
        assertFalse(page.items.any { it === connA })

        // 4. Undo back, then delete root -> BOTH outgoing connectors (connA and connB) must be deleted!
        history.undo()
        ctrl.selectPlaced(0, listOf(root))
        ctrl.deleteSelection()
        assertFalse(page.items.any { it === root })
        assertFalse("Outgoing connA must be removed when root deleted", page.items.any { it === connA })
        assertFalse("Outgoing connB must be removed when root deleted", page.items.any { it === connB })
        assertTrue("Unrelated connOther must stay intact", page.items.any { it === connOther })
        assertTrue("Child cards stay intact when only root deleted", page.items.any { it === childA } && page.items.any { it === childB })

        // 5. Undo back from root delete -> connA and connB must return BEHIND untouched childA/childB too!
        history.undo()
        assertTrue(
            "Undo after deleting root must restore connB behind untouched childB",
            page.items.indexOfFirst { it === connB } < page.items.indexOfFirst { it === childB },
        )
        assertTrue(
            "Undo after deleting root must restore connA behind untouched childA",
            page.items.indexOfFirst { it === connA } < page.items.indexOfFirst { it === childA },
        )
        // Select BOTH childB AND connB together (card BEFORE connector in selection order!) ->
        // no duplicate removal, AND single Undo restores exact Z-order (connB behind childB)!
        val countBefore = page.items.size
        ctrl.selectPlaced(0, listOf(childB, connB))
        ctrl.deleteSelection()
        assertEquals(countBefore - 2, page.items.size)
        history.undo()
        assertEquals(countBefore, page.items.size)
        assertEquals(1, page.items.count { it === connB })
        assertEquals(1, page.items.count { it === childB })
        val idxConnB = page.items.indexOfFirst { it === connB }
        val idxChildB = page.items.indexOfFirst { it === childB }
        assertTrue(
            "When both card and glued connector are selected together, Undo must preserve connB ($idxConnB) behind childB ($idxChildB)",
            idxConnB < idxChildB,
        )
    }
}
