package app.focal.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageMenuLayoutTest {

    @Test
    fun savedLayoutReadsBackTheSame() {
        val layout = PageMenuLayout()
            .moved(PageMenuAction.HISTORY, up = true)
            .withVisibility(PageMenuAction.TRANSLATE, visible = false)
        assertEquals(layout, PageMenuLayout.decode(layout.encodeOrder(), layout.encodeHidden()))
        assertEquals(PageMenuLayout(), PageMenuLayout.decode(null, null))
    }

    @Test
    fun rowsMoveOnlyInsideTheirCard() {
        val start = PageMenuLayout()
        assertEquals(start, start.moved(PageMenuAction.BOOKMARKS, up = true))
        assertEquals(start, start.moved(PageMenuAction.SUMMARIZE, up = false))
        assertEquals(start, start.moved(PageMenuAction.FIND_IN_PAGE, up = true))

        val moved = start.moved(PageMenuAction.READER_MODE, up = true)
        assertEquals(PageMenuAction.READER_MODE, moved.actions(PageMenuCard.PAGE).first())
        assertEquals(start.actions(PageMenuCard.TOOLS), moved.actions(PageMenuCard.TOOLS))
        assertEquals(start, moved.moved(PageMenuAction.READER_MODE, up = false))
    }

    @Test
    fun settingsCannotBeHidden() {
        assertEquals(PageMenuLayout(), PageMenuLayout().withVisibility(PageMenuAction.SETTINGS, visible = false))
        assertTrue(PageMenuLayout.decode(null, "settings").hidden.isEmpty())
    }

    @Test
    fun oldAndDamagedDataNeverLosesARow() {
        val layout = PageMenuLayout.decode("history,gone_in_v9,history,,bookmarks", "translate,gone_in_v9")
        assertEquals(PageMenuAction.entries.size, layout.order.size)
        assertEquals(PageMenuAction.entries.toSet(), layout.order.toSet())
        assertEquals(listOf(PageMenuAction.HISTORY, PageMenuAction.BOOKMARKS), layout.order.take(2))
        assertEquals(setOf(PageMenuAction.TRANSLATE), layout.hidden)
        assertFalse(PageMenuAction.TRANSLATE in layout.visibleActions(PageMenuCard.PAGE))
    }
}
