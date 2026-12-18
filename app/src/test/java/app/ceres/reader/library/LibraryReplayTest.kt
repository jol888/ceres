package app.ceres.reader.library

import app.ceres.reader.util.parseStringMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryReplayTest {
    private fun card(id: String, name: String = id) = BookCard(id = id, name = name, origin = "o", originName = "源")

    @Test
    fun timeOrderAndLaterProgressWins() {
        val ops = listOf(
            Op(time = 2, type = Ops.PROGRESS, bookId = "a", index = 5, pos = 8, title = "五", variable = "v2"),
            Op(time = 1, type = Ops.TAKE, bookId = "a", card = card("a")),
            Op(time = 3, type = Ops.PROGRESS, bookId = "a", index = 1, pos = 1, title = "一", variable = "v1"),
        )
        val end = replay(LibraryState(), ops).state
        val book = end.books.single()
        assertEquals(1, book.durChapterIndex)
        assertEquals("v1", book.variable)
        assertEquals("a", end.focusId)
        assertTrue(book.onDesk)
    }

    @Test
    fun sameHashIntroduceKeepsFirstChaptersAndMoves() {
        val chapters = listOf(LocalSpan(0, "一", 0, 4))
        val again = listOf(LocalSpan(0, "改", 0, 9))
        val shelf = Op(time = 1, type = Ops.CREATE_SHELF, shelfId = "s", shelfName = "玄幻")
        val intro = Op(time = 2, type = Ops.INTRODUCE, card = card("local:ab", "甲"), chapters = chapters)
        val put = Op(time = 3, type = Ops.PUT, bookId = "local:ab", toShelf = "s")
        val re = Op(time = 4, type = Ops.INTRODUCE, card = card("local:ab", "甲"), chapters = again)
        val end = replay(LibraryState(), listOf(re, put, intro, shelf)).state
        assertEquals(chapters, end.localChapters["local:ab"])
        assertTrue(end.books.single().onDesk)
        assertEquals("s", end.books.single().originShelfId)
        assertEquals("local:ab", end.focusId)
    }

    @Test
    fun deleteShelfClearsOriginAndNeedsADestination() {
        val ops = listOf(
            Op(time = 1, type = Ops.CREATE_SHELF, shelfId = "s", shelfName = "玄幻"),
            Op(time = 2, type = Ops.PUT, bookId = "a", toShelf = "s", card = card("a")),
            Op(time = 3, type = Ops.TAKE, bookId = "a", fromShelf = "s"),
        )
        val onDesk = replay(LibraryState(), ops).state
        assertEquals("s", onDesk.books.single().originShelfId)
        val deleted = replay(onDesk, listOf(Op(time = 4, type = Ops.DELETE_SHELF, shelfId = "s", moves = emptyList())))
        assertNull(deleted.pending)
        assertNull(deleted.state.books.single().originShelfId)
        assertTrue(deleted.state.shelves.isEmpty())
    }

    @Test
    fun deleteShelfStopsWhenABookHasNowhereToGo() {
        val state = replay(
            LibraryState(),
            listOf(
                Op(time = 1, type = Ops.CREATE_SHELF, shelfId = "s", shelfName = "玄幻"),
                Op(time = 2, type = Ops.PUT, bookId = "a", toShelf = "s", card = card("a")),
            ),
        ).state
        val stopped = replay(state, listOf(Op(time = 3, type = Ops.DELETE_SHELF, shelfId = "s")))
        assertEquals("还有书没有去处", stopped.reason)
        assertEquals("s", stopped.state.books.single().shelfId)
    }

    @Test
    fun focusFallsToTheLatestDeskBook() {
        val end = replay(
            LibraryState(),
            listOf(
                Op(time = 1, type = Ops.TAKE, bookId = "a", card = card("a")),
                Op(time = 2, type = Ops.TAKE, bookId = "b", card = card("b")),
                Op(time = 3, type = Ops.LEAVE, bookId = "b"),
            ),
        ).state
        assertEquals("a", end.focusId)
        assertEquals(listOf("a"), end.books.map { it.id })
    }

    @Test
    fun preconditionFailureThenSkipAndForce() {
        val taken = replay(LibraryState(), listOf(Op(time = 1, type = Ops.TAKE, bookId = "a", card = card("a")))).state
        val left = replay(taken, listOf(Op(time = 2, type = Ops.LEAVE, bookId = "a"))).state
        val stopped = replay(left, listOf(Op(time = 3, type = Ops.PROGRESS, bookId = "a", index = 4, pos = 1)))
        assertEquals("这本书不在库里", stopped.reason)
        val skipped = replay(left, listOf(Op(time = 3, type = Ops.PROGRESS, bookId = "a", index = 4, resolution = Ops.SKIP)))
        assertNull(skipped.pending)
        assertTrue(skipped.state.books.isEmpty())
        val forced = replay(
            left,
            listOf(Op(time = 3, type = Ops.PROGRESS, bookId = "a", card = card("a"), index = 4, pos = 9, resolution = Ops.FORCE)),
        )
        assertNull(forced.pending)
        assertTrue(forced.state.books.single().onDesk)
        assertEquals(4, forced.state.books.single().durChapterIndex)
    }

    @Test
    fun placeExistingPutsLatestOnTheDesk() {
        val books = listOf(
            SnapBook(id = "old", name = "旧", durChapterTime = 10, addTime = 1),
            SnapBook(id = "new", name = "新", durChapterTime = 50, addTime = 2),
            SnapBook(id = "mid", name = "中", durChapterTime = 20, addTime = 3),
        )
        val state = placeExisting(books, "shelf-1")
        assertEquals("new", state.focusId)
        assertTrue(state.books.single { it.id == "new" }.onDesk)
        assertEquals("书架", state.shelves.single().name)
        assertEquals(setOf("old", "mid"), state.books.filter { !it.onDesk }.map { it.id }.toSet())
    }

    @Test
    fun foldDropsOnlyTheSharedPrefix() {
        val ops = listOf(
            Op(time = 1, type = Ops.TAKE, bookId = "a", card = card("a")),
            Op(time = 5, type = Ops.TAKE, bookId = "b", card = card("b")),
        )
        val (state, rest) = fold(LibraryState(), ops, mapOf("dev-a" to 3L, "dev-b" to 4L))
        assertEquals(listOf(5L), rest.map { it.time })
        assertEquals(3L, state.foldedThrough)
        assertEquals(setOf("a"), state.books.map { it.id }.toSet())
        val again = replay(state, ops)
        assertEquals(setOf("a", "b"), again.state.books.map { it.id }.toSet())
        assertNull(again.pending)
    }

    @Test
    fun metaUpdatesIndentAndLaterProgressKeepsIt() {
        val taken = replay(LibraryState(), listOf(Op(time = 1, type = Ops.TAKE, bookId = "a", card = card("a")))).state
        val meta = Op(
            time = 2,
            type = Ops.META,
            bookId = "a",
            variable = """{"autoIndent":"0","note":"keep"}""",
        )
        val afterMeta = replay(taken, listOf(meta)).state
        assertEquals("0", parseStringMap(afterMeta.books.single().variable)["autoIndent"])
        val later = replay(
            afterMeta,
            listOf(Op(time = 3, type = Ops.PROGRESS, bookId = "a", index = 2, pos = 4, variable = """{"note":"page"}""")),
        ).state
        val vars = parseStringMap(later.books.single().variable)
        assertEquals("0", vars["autoIndent"])
        assertEquals("page", vars["note"])
        assertEquals(2, later.books.single().durChapterIndex)
    }

    @Test
    fun metaReplacesChapterTable() {
        val first = listOf(LocalSpan(0, "一", 0, 4))
        val recut = listOf(LocalSpan(0, "前言", 0, 2), LocalSpan(1, "卷一", 2, 2))
        val intro = Op(time = 1, type = Ops.INTRODUCE, card = card("local:ab", "甲"), chapters = first)
        val again = Op(time = 2, type = Ops.INTRODUCE, card = card("local:ab", "甲"), chapters = recut)
        val kept = replay(LibraryState(), listOf(intro, again)).state
        assertEquals(first, kept.localChapters["local:ab"])
        val meta = Op(
            time = 3,
            type = Ops.META,
            bookId = "local:ab",
            variable = """{"txtChapterRegex":"^卷"}""",
            chapters = recut,
        )
        val end = replay(kept, listOf(meta)).state
        assertEquals(recut, end.localChapters["local:ab"])
        assertEquals(2, end.books.single().totalChapterNum)
        assertEquals("卷一", end.books.single().latestChapterTitle)
        assertEquals("^卷", parseStringMap(end.books.single().variable)["txtChapterRegex"])
    }

    @Test
    fun metaStopsWhenBookLeftLibrary() {
        val taken = replay(LibraryState(), listOf(Op(time = 1, type = Ops.TAKE, bookId = "a", card = card("a")))).state
        val left = replay(taken, listOf(Op(time = 2, type = Ops.LEAVE, bookId = "a"))).state
        val stopped = replay(left, listOf(Op(time = 3, type = Ops.META, bookId = "a", variable = """{"autoIndent":"0"}""")))
        assertEquals("这本书不在库里", stopped.reason)
    }

    @Test
    fun laterMetaWinsAndMergeKeepsChapters() {
        val first = listOf(LocalSpan(0, "一", 0, 4))
        val recut = listOf(LocalSpan(0, "改", 0, 9))
        val start = replay(
            LibraryState(),
            listOf(Op(time = 1, type = Ops.INTRODUCE, card = card("local:ab", "甲"), chapters = first)),
        ).state
        val resplit = Op(
            time = 2,
            type = Ops.META,
            bookId = "local:ab",
            variable = """{"txtChapterRegex":"^改"}""",
            chapters = recut,
        )
        val indent = Op(
            time = 3,
            type = Ops.META,
            bookId = "local:ab",
            variable = """{"txtChapterRegex":"^改","autoIndent":"0"}""",
        )
        val merged = mergeMetaOps(resplit, indent)
        assertEquals(recut, merged.chapters)
        assertEquals("0", parseStringMap(merged.variable)["autoIndent"])
        val end = replay(start, listOf(merged.copy(time = 3))).state
        assertEquals(recut, end.localChapters["local:ab"])
        assertEquals("0", parseStringMap(end.books.single().variable)["autoIndent"])
    }
}
