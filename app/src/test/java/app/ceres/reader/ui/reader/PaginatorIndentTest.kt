package app.ceres.reader.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class PaginatorIndentTest {
    @Test
    fun addsTwoIdeographicSpacesWhenEnabledAndMissing() {
        assertEquals("\u3000\u3000", Paginator.indentPrefix("段一", true))
    }

    @Test
    fun leavesExistingIndentAlone() {
        assertEquals("", Paginator.indentPrefix("　　段一", true))
        assertEquals("", Paginator.indentPrefix("  段一", true))
        assertEquals("", Paginator.indentPrefix("\t段一", true))
    }

    @Test
    fun addsNothingWhenDisabled() {
        assertEquals("", Paginator.indentPrefix("段一", false))
        assertEquals("", Paginator.indentPrefix("　　段一", false))
    }
}
