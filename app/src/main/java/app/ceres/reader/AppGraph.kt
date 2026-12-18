package app.ceres.reader

import android.content.Context
import app.ceres.reader.data.AppDatabase
import app.ceres.reader.data.BackupManager
import app.ceres.reader.data.BookRepository
import app.ceres.reader.data.CacheManager
import app.ceres.reader.data.KvDao
import app.ceres.reader.data.LocalImporter
import app.ceres.reader.data.Settings
import app.ceres.reader.data.SourceRepository
import app.ceres.reader.data.model.KvEntry
import app.ceres.reader.data.webdav.WebDavSync
import app.ceres.reader.data.localHashOf
import app.ceres.reader.library.LibraryStore
import app.ceres.reader.library.Op
import app.ceres.reader.library.Ops
import app.ceres.reader.library.toCard
import app.ceres.reader.rule.KeyValueStore
import app.ceres.reader.rule.Kv
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/** Minimal service locator. */
object AppGraph {
    lateinit var db: AppDatabase
        private set
    lateinit var settings: Settings
        private set
    lateinit var sources: SourceRepository
        private set
    lateinit var books: BookRepository
        private set
    lateinit var library: LibraryStore
        private set
    lateinit var cache: CacheManager
        private set
    lateinit var importer: LocalImporter
        private set
    lateinit var webDav: WebDavSync
        private set
    lateinit var backup: BackupManager
        private set

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun init(context: Context) {
        db = AppDatabase.create(context)
        Kv.store = RoomKv(db.kvDao())
        settings = Settings(context)
        val assets = context.applicationContext.assets
        sources = SourceRepository(db.sourceDao(), settings) { name -> assets.open(name) }
        val booksDir = File(context.filesDir, "books")
        books = BookRepository(db, sources, booksDir)
        library = LibraryStore(db, booksDir)
        books.onProgress = { book, index, pos, title, time ->
            library.append(
                Op(
                    time = time,
                    type = Ops.PROGRESS,
                    bookId = book.bookUrl,
                    card = book.toCard(),
                    index = index,
                    pos = pos,
                    title = title,
                    variable = book.variable,
                ),
            )
        }
        books.onMeta = { book ->
            library.append(
                Op(
                    time = System.currentTimeMillis(),
                    type = Ops.META,
                    bookId = book.bookUrl,
                    card = book.toCard(),
                    variable = book.variable,
                ),
            )
        }
        books.onTake = { book ->
            library.append(
                Op(
                    time = System.currentTimeMillis(),
                    type = Ops.TAKE,
                    bookId = book.bookUrl,
                    card = book.toCard(),
                ),
            )
        }
        cache = CacheManager(appScope, books)
        importer = LocalImporter(context.applicationContext, books, db, library)
        webDav = WebDavSync(books, sources, settings, library)
        books.ensureLocalBlob = ensure@{ book ->
            val hash = localHashOf(book.bookUrl) ?: return@ensure
            if (!webDav.configured()) return@ensure
            webDav.ensureBlob(hash)
        }
        backup = BackupManager(sources, settings, webDav)
        appScope.launch { library.ensureReady() }
    }
}

private class RoomKv(private val dao: KvDao) : KeyValueStore {
    override fun get(key: String): String? = dao.get(key)
    override fun put(key: String, value: String?) {
        if (value == null) dao.delete(key) else dao.put(KvEntry(key, value))
    }
}
