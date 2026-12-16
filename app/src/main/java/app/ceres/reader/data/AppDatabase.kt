package app.ceres.reader.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import app.ceres.reader.data.model.Book
import app.ceres.reader.data.model.BookChapter
import app.ceres.reader.data.model.KvEntry
import app.ceres.reader.data.model.LibraryMetaEntity
import app.ceres.reader.data.model.OpEntity
import app.ceres.reader.data.model.ShelfEntity
import app.ceres.reader.data.model.SourceEntity
import app.ceres.reader.data.model.SourceItem
import kotlinx.coroutines.flow.Flow

@Dao
interface BookDao {
    @Query("SELECT * FROM books WHERE inShelf = 1 ORDER BY durChapterTime DESC, addTime DESC")
    fun shelf(): Flow<List<Book>>

    @Query("SELECT * FROM books WHERE inShelf = 1 ORDER BY durChapterTime DESC, addTime DESC")
    suspend fun shelfList(): List<Book>

    @Query("SELECT * FROM books WHERE inShelf = 1 AND onDesk = 1 ORDER BY deskEnteredAt DESC, bookUrl")
    fun desk(): Flow<List<Book>>

    @Query("SELECT * FROM books WHERE inShelf = 1 AND onDesk = 1 ORDER BY deskEnteredAt DESC, bookUrl")
    suspend fun deskList(): List<Book>

    @Query("SELECT * FROM books WHERE inShelf = 1 AND onDesk = 0 AND shelfId = :shelfId ORDER BY name, bookUrl")
    fun onShelf(shelfId: String): Flow<List<Book>>

    @Query("SELECT * FROM books WHERE inShelf = 1 AND onDesk = 0 AND shelfId = :shelfId ORDER BY name, bookUrl")
    suspend fun onShelfList(shelfId: String): List<Book>

    @Query("SELECT * FROM books WHERE inShelf = 1")
    suspend fun inLibrary(): List<Book>

    @Query("SELECT * FROM books WHERE bookUrl = :url")
    suspend fun get(url: String): Book?

    @Query("SELECT * FROM books WHERE bookUrl = :url")
    fun observe(url: String): Flow<Book?>

    @Upsert
    suspend fun upsert(book: Book)

    @Upsert
    suspend fun upsertAll(books: List<Book>)

    @Query("DELETE FROM books WHERE bookUrl = :url")
    suspend fun delete(url: String)

    @Query("DELETE FROM books WHERE inShelf = 0")
    suspend fun deleteNotInLibrary()

    @Query("DELETE FROM books")
    suspend fun deleteAll()

    @Query(
        "UPDATE books SET durChapterIndex = :index, durChapterPos = :pos, " +
            "durChapterTitle = :title, durChapterTime = :time, variable = COALESCE(:variable, variable) " +
            "WHERE bookUrl = :url",
    )
    suspend fun saveProgress(url: String, index: Int, pos: Int, title: String?, time: Long, variable: String? = null)

    @Query("DELETE FROM books WHERE inShelf = 0 AND durChapterTime < :before")
    suspend fun deleteStaleNonShelf(before: Long)
}

@Dao
interface ChapterDao {
    @Query("SELECT * FROM chapters WHERE bookUrl = :bookUrl ORDER BY `index`")
    suspend fun list(bookUrl: String): List<BookChapter>

    @Query("SELECT COUNT(*) FROM chapters WHERE bookUrl = :bookUrl")
    suspend fun count(bookUrl: String): Int

    @Query("DELETE FROM chapters WHERE bookUrl = :bookUrl")
    suspend fun deleteByBook(bookUrl: String)

    @Query("UPDATE chapters SET bookUrl = :newUrl WHERE bookUrl = :oldUrl")
    suspend fun rekey(oldUrl: String, newUrl: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(chapters: List<BookChapter>)

    @Transaction
    suspend fun replace(bookUrl: String, chapters: List<BookChapter>) {
        deleteByBook(bookUrl)
        insertAll(chapters)
    }
}

@Dao
interface SourceDao {
    @Query("SELECT url, name, `group`, enabled, hasReview FROM sources ORDER BY sortOrder, name")
    fun observeItems(): Flow<List<SourceItem>>

    @Query("SELECT * FROM sources WHERE enabled = 1 ORDER BY sortOrder, name")
    suspend fun enabled(): List<SourceEntity>

    @Query("SELECT * FROM sources ORDER BY sortOrder, name")
    suspend fun all(): List<SourceEntity>

    @Query("SELECT * FROM sources WHERE url = :url")
    suspend fun get(url: String): SourceEntity?

    @Upsert
    suspend fun upsertAll(list: List<SourceEntity>)

    @Query("UPDATE sources SET enabled = :enabled, updatedAt = :at WHERE url = :url")
    suspend fun setEnabled(url: String, enabled: Boolean, at: Long)

    @Query("UPDATE sources SET enabled = :enabled, updatedAt = :at WHERE enabled != :enabled")
    suspend fun setAllEnabled(enabled: Boolean, at: Long)

    @Query("DELETE FROM sources WHERE url = :url")
    suspend fun delete(url: String)

    @Query("DELETE FROM sources WHERE url IN (:urls)")
    suspend fun deleteAll(urls: List<String>)

    @Query("DELETE FROM sources")
    suspend fun clear()
}

@Dao
interface ShelfDao {
    @Query("SELECT * FROM shelves ORDER BY createdAt, id")
    fun observe(): Flow<List<ShelfEntity>>

    @Query("SELECT * FROM shelves ORDER BY createdAt, id")
    suspend fun all(): List<ShelfEntity>

    @Query("SELECT * FROM shelves WHERE id = :id")
    suspend fun get(id: String): ShelfEntity?

    @Upsert
    suspend fun upsert(shelf: ShelfEntity)

    @Upsert
    suspend fun upsertAll(shelves: List<ShelfEntity>)

    @Query("DELETE FROM shelves WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM shelves")
    suspend fun clear()
}

@Dao
interface OpDao {
    @Query("SELECT * FROM ops ORDER BY time")
    suspend fun all(): List<OpEntity>

    @Query("SELECT * FROM ops ORDER BY time")
    fun observe(): Flow<List<OpEntity>>

    @Upsert
    suspend fun upsert(op: OpEntity)

    @Upsert
    suspend fun upsertAll(ops: List<OpEntity>)

    @Query("DELETE FROM ops WHERE time = :time")
    suspend fun delete(time: Long)

    @Query("DELETE FROM ops WHERE time <= :through")
    suspend fun deleteThrough(through: Long)

    @Query("DELETE FROM ops")
    suspend fun clear()

    @Query("DELETE FROM ops WHERE time = :time AND json LIKE '%\"type\":\"progress\"%'")
    suspend fun deleteProgressAt(time: Long)
}

@Dao
interface LibraryMetaDao {
    @Query("SELECT value FROM library_meta WHERE `key` = :key")
    suspend fun get(key: String): String?

    @Upsert
    suspend fun put(entry: LibraryMetaEntity)

    @Query("DELETE FROM library_meta WHERE `key` = :key")
    suspend fun delete(key: String)
}

@Dao
interface KvDao {
    @Query("SELECT value FROM kv WHERE `key` = :key")
    fun get(key: String): String?

    @Upsert
    fun put(entry: KvEntry)

    @Query("DELETE FROM kv WHERE `key` = :key")
    fun delete(key: String)
}

@Database(
    entities = [
        Book::class,
        BookChapter::class,
        SourceEntity::class,
        KvEntry::class,
        ShelfEntity::class,
        OpEntity::class,
        LibraryMetaEntity::class,
    ],
    version = 3,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun bookDao(): BookDao
    abstract fun chapterDao(): ChapterDao
    abstract fun sourceDao(): SourceDao
    abstract fun kvDao(): KvDao
    abstract fun shelfDao(): ShelfDao
    abstract fun opDao(): OpDao
    abstract fun libraryMetaDao(): LibraryMetaDao

    companion object {
        /** Book rating + per-source change time for source sync. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE books ADD COLUMN score TEXT")
                db.execSQL("ALTER TABLE sources ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `shelves` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `ops` (" +
                        "`time` INTEGER NOT NULL, `json` TEXT NOT NULL, PRIMARY KEY(`time`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `library_meta` (" +
                        "`key` TEXT NOT NULL, `value` TEXT NOT NULL, PRIMARY KEY(`key`))",
                )
                db.execSQL("ALTER TABLE books ADD COLUMN onDesk INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE books ADD COLUMN shelfId TEXT")
                db.execSQL("ALTER TABLE books ADD COLUMN originShelfId TEXT")
                db.execSQL("ALTER TABLE books ADD COLUMN deskEnteredAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "ceres.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .fallbackToDestructiveMigration(true)
                .build()
    }
}
