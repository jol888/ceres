package app.ceres.reader.data.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoIndentTest {
    @Test
    fun missingKeyDefaultsOn() {
        assertTrue(Book(bookUrl = "a").autoIndentEnabled())
    }

    @Test
    fun zeroTurnsIndentOff() {
        val book = Book(bookUrl = "a")
        book.putVariable(VAR_AUTO_INDENT, "0")
        assertFalse(book.autoIndentEnabled())
        book.putVariable(VAR_AUTO_INDENT, "1")
        assertTrue(book.autoIndentEnabled())
    }
}
