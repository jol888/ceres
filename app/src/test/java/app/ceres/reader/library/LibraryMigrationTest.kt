package app.ceres.reader.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure migration helpers used when Room opens for the first time on v3. */
class LibraryMigrationTest {
    @Test
    fun placeExistingPutsOnlyShelfBooksAndNewestOnDesk() {
        val books = listOf(
            SnapBook(id = "a", name = "A", durChapterTime = 1, addTime = 1),
            SnapBook(id = "b", name = "B", durChapterTime = 9, addTime = 2),
            SnapBook(id = "c", name = "C", durChapterTime = 3, addTime = 3),
        )
        val state = placeExisting(books, "shelf-x")
        assertEquals("b", state.focusId)
        assertTrue(state.books.single { it.id == "b" }.onDesk)
        assertNull(state.books.single { it.id == "b" }.shelfId)
        assertEquals("shelf-x", state.shelves.single().id)
        assertEquals("书架", state.shelves.single().name)
        assertEquals(
            setOf("a", "c"),
            state.books.filter { !it.onDesk }.map { it.id }.toSet(),
        )
        state.books.filter { !it.onDesk }.forEach {
            assertEquals("shelf-x", it.shelfId)
            assertNull(it.originShelfId)
        }
    }

    @Test
    fun placeExistingWithSingleBookNeedsNoShelf() {
        val state = placeExisting(
            listOf(SnapBook(id = "only", name = "独", durChapterTime = 5, addTime = 1)),
            "unused",
        )
        assertTrue(state.shelves.isEmpty())
        assertEquals("only", state.focusId)
        assertTrue(state.books.single().onDesk)
    }

    @Test
    fun codecRoundTripsOpsAndState() {
        val op = Op(
            time = 42,
            type = Ops.INTRODUCE,
            card = BookCard(id = "local:abc", name = "甲"),
            chapters = listOf(LocalSpan(0, "一", 0, 4)),
        )
        val again = LibraryCodec.opFromJson(LibraryCodec.opToJson(op))
        assertEquals(op, again)
        val state = LibraryState(
            shelves = listOf(ShelfRec("s", "架", 1)),
            books = listOf(SnapBook(id = "local:abc", name = "甲", onDesk = true, deskEnteredAt = 42)),
            focusId = "local:abc",
            localChapters = mapOf("local:abc" to listOf(LocalSpan(0, "一", 0, 4))),
            foldedThrough = 10,
            watermarks = mapOf("dev" to 10L),
        )
        val back = LibraryCodec.stateFromJson(LibraryCodec.stateToJson(state))
        assertEquals(state, back)
    }
}
