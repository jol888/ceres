package app.ceres.reader.data.webdav

import app.ceres.reader.data.SourceSubscription
import app.ceres.reader.data.model.bookStats
import app.ceres.reader.library.BookCard
import app.ceres.reader.library.LibraryState
import app.ceres.reader.library.Op
import app.ceres.reader.library.Ops
import app.ceres.reader.library.SnapBook
import app.ceres.reader.library.fold
import app.ceres.reader.library.placeExisting
import app.ceres.reader.library.replay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebDavSyncTest {
    private val now = System.currentTimeMillis()

    @Test
    fun legacyShelfBecomesFirstSnapshotViaPlaceExisting() {
        val books = listOf(
            SnapBook(id = "a", name = "A", durChapterTime = now - 1000, addTime = now - 10_000),
            SnapBook(id = "b", name = "B", durChapterTime = now, addTime = now - 9_000),
        )
        val state = placeExisting(books, "migrated")
        assertEquals("b", state.focusId)
        assertTrue(state.books.single { it.id == "b" }.onDesk)
        assertEquals("书架", state.shelves.single().name)
    }

    @Test
    fun foldSharedPrefixLeavesLaterOpsInQueue() {
        val ops = listOf(
            Op(time = 1, type = Ops.TAKE, bookId = "a", card = BookCard(id = "a", name = "A")),
            Op(time = 5, type = Ops.TAKE, bookId = "b", card = BookCard(id = "b", name = "B")),
            Op(time = 9, type = Ops.PROGRESS, bookId = "b", index = 2, pos = 3),
        )
        val (snap, rest) = fold(LibraryState(), ops, mapOf("phone" to 5L, "tablet" to 6L))
        assertEquals(5L, snap.foldedThrough)
        assertEquals(setOf("a", "b"), snap.books.map { it.id }.toSet())
        assertEquals(listOf(9L), rest.map { it.time })
        val again = replay(snap, rest)
        assertNull(again.pending)
        assertEquals(2, again.state.books.single { it.id == "b" }.durChapterIndex)
    }

    @Test
    fun mergeSourcesKeepsNewerChangeAndUnionsRest() {
        fun src(url: String, at: Long, enabled: Boolean = true) =
            SyncSource(url = url, name = url, enabled = enabled, json = "{\"bookSourceUrl\":\"$url\"}", updatedAt = at)
        val local = SourceSnapshot(
            sources = listOf(src("a", now - 1000, enabled = false), src("onlyLocal", now - 1000)),
            subscriptions = listOf(SourceSubscription("https://x/s.json", now - 5000)),
        )
        val remote = SourceSnapshot(
            sources = listOf(src("a", now, enabled = true), src("onlyRemote", now - 3000)),
            subscriptions = listOf(SourceSubscription("https://x/s.json", now - 9000), SourceSubscription("https://y/s.json", now)),
        )
        val merged = WebDavSync.mergeSources(local, remote)
        assertEquals(setOf("a", "onlyLocal", "onlyRemote"), merged.sources.map { it.url }.toSet())
        assertTrue(merged.sources.first { it.url == "a" }.enabled)
        assertEquals(listOf("https://x/s.json", "https://y/s.json"), merged.subscriptions.map { it.url })
    }

    @Test
    fun bookStatsFormatsScoreAndWords() {
        assertEquals("评分 9.9 · 320.1万字", bookStats("9.9", "320.1万"))
        assertEquals("120万字", bookStats(null, "120万字"))
        assertEquals("评分 8.5", bookStats("8.5", ""))
        assertNull(bookStats("0", null))
    }

    @Test
    fun moveDestinationIsAbsoluteUriUnderRoot() {
        val root = WebDavClient.normalizeRoot("https://dav.example/remote.php/dav/files/u")
        assertEquals(
            "https://dav.example/remote.php/dav/files/u/ceres/blobs/abc",
            WebDavClient.join(root, "ceres/blobs/abc"),
        )
        assertEquals(
            "https://dav.example/remote.php/dav/files/u/ceres/incoming/abc",
            WebDavClient.join(root, "ceres/incoming/abc"),
        )
    }
}
