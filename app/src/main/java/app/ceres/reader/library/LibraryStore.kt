package app.ceres.reader.library

import app.ceres.reader.data.AppDatabase
import app.ceres.reader.data.localBookId
import app.ceres.reader.data.localHashOf
import app.ceres.reader.data.model.Book
import app.ceres.reader.data.model.BookChapter
import app.ceres.reader.data.model.LOCAL_ORIGIN
import app.ceres.reader.data.model.LibraryMetaEntity
import app.ceres.reader.data.model.OpEntity
import app.ceres.reader.data.model.ShelfEntity
import app.ceres.reader.util.md5
import app.ceres.reader.util.sha256
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

data class LibraryConflict(
    val op: Op,
    val reason: String,
    val where: String,
)

/**
 * Local library: Room holds the current view; [ops] holds everything not yet folded into the
 * published snapshot. New actions append and apply; sync rebuilds from snapshot + merged queue.
 */
class LibraryStore(
    private val db: AppDatabase,
    private val cacheRoot: File,
) {
    private val books = db.bookDao()
    private val chapters = db.chapterDao()
    private val shelves = db.shelfDao()
    private val ops = db.opDao()
    private val meta = db.libraryMetaDao()
    private val sources = db.sourceDao()
    private val mutex = Mutex()
    private var lastTime = 0L

    private val _conflict = MutableStateFlow<LibraryConflict?>(null)
    val conflict: StateFlow<LibraryConflict?> = _conflict.asStateFlow()

    private val _focusId = MutableStateFlow<String?>(null)
    val focusIdFlow: StateFlow<String?> = _focusId.asStateFlow()

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    suspend fun ensureReady() {
        mutex.withLock {
            if (_ready.value) return
            ensureDeviceId()
            if (meta.get(META_PLACED) != "1") {
                migratePlacementAndHashes()
                meta.put(LibraryMetaEntity(META_PLACED, "1"))
            }
            restoreConflict()
            _focusId.value = meta.get(META_FOCUS)?.takeIf { it.isNotBlank() }
            _ready.value = true
        }
    }

    suspend fun deviceId(): String = ensureDeviceId()

    suspend fun nextTime(at: Long = System.currentTimeMillis()): Long = mutex.withLock {
        val t = maxOf(at, lastTime + 1)
        lastTime = t
        t
    }

    suspend fun unpublishedOps(): List<Op> = ops.all().map { LibraryCodec.opFromJson(it.json) }

    suspend fun foldedThrough(): Long = meta.get(META_FOLDED)?.toLongOrNull() ?: 0L

    suspend fun watermarks(): Map<String, Long> = LibraryCodec.watermarksFromJson(meta.get(META_WATERMARKS))

    /** Current Room state as a [LibraryState] (display = snapshot ⊕ unpublished ops already applied). */
    suspend fun currentState(): LibraryState {
        val shelfRows = shelves.all().map { ShelfRec(it.id, it.name, it.createdAt) }
        val bookRows = books.inLibrary().map { it.toSnap() }
        val sourceRows = sources.all().map { it.toRec() }
        val localChapters = linkedMapOf<String, List<LocalSpan>>()
        for (book in bookRows) {
            if (localHashOf(book.id) == null) continue
            val spans = chapters.list(book.id).map {
                val m = LOCAL_RANGE.matchEntire(it.url) ?: return@map null
                LocalSpan(it.index, it.title, m.groupValues[1].toLong(), m.groupValues[2].toInt())
            }.filterNotNull()
            if (spans.isNotEmpty()) localChapters[book.id] = spans
        }
        return LibraryState(
            shelves = shelfRows,
            books = bookRows,
            focusId = meta.get(META_FOCUS),
            sources = sourceRows,
            localChapters = localChapters,
            foldedThrough = foldedThrough(),
            watermarks = watermarks(),
        )
    }

    /**
     * Snapshot suitable for upload: fold every watermark's shared prefix out of the queue first
     * when [foldNow] is true; otherwise export Room as-is with the remaining unpublished ops.
     */
    suspend fun exportSnapshotAndQueue(): Pair<LibraryState, List<Op>> {
        val state = currentState()
        val queue = unpublishedOps()
        // Room already has queue applied; the published snapshot is state with ops emptied after fold.
        // Callers that finished sync write the folded pair back via [replaceAll].
        return state.copy(foldedThrough = state.foldedThrough, watermarks = state.watermarks) to queue
    }

    /** Append one op, coalesce progress, apply to Room. Returns a conflict when replay stops. */
    suspend fun append(op: Op): LibraryConflict? = mutex.withLock {
        ensureReadyLocked()
        if (_conflict.value != null) return _conflict.value
        var next = op
        if (next.time <= lastTime) {
            lastTime += 1
            next = next.copy(time = lastTime)
        } else {
            lastTime = next.time
        }
        if (next.type == Ops.PROGRESS && next.bookId != null) {
            coalesceProgress(next.bookId)
        }
        if (next.type == Ops.META && next.bookId != null) {
            next = coalesceMeta(next)
        }
        ops.upsert(OpEntity(next.time, LibraryCodec.opToJson(next)))
        return applyOne(next)
    }

    suspend fun resolve(skip: Boolean): LibraryConflict? = mutex.withLock {
        val pending = _conflict.value ?: return null
        val resolved = pending.op.copy(resolution = if (skip) Ops.SKIP else Ops.FORCE)
        ops.upsert(OpEntity(resolved.time, LibraryCodec.opToJson(resolved)))
        meta.delete(META_PENDING)
        _conflict.value = null
        val step = applyOne(resolved)
        if (step != null) return step
        return applyRest(after = resolved.time)
    }

    /**
     * Rebuild Room from a published snapshot and the remaining queue (already merged).
     * Stops and surfaces a conflict when an op's precondition fails.
     */
    suspend fun replaceAll(snapshot: LibraryState, queue: List<Op>): LibraryConflict? = mutex.withLock {
        writeSnapshot(snapshot)
        ops.clear()
        ops.upsertAll(queue.map { OpEntity(it.time, LibraryCodec.opToJson(it)) })
        lastTime = maxOf(lastTime, queue.maxOfOrNull { it.time } ?: 0L, snapshot.foldedThrough)
        meta.delete(META_PENDING)
        _conflict.value = null
        for (op in queue.sortedBy { it.time }) {
            val conflict = applyOne(op)
            if (conflict != null) return conflict
        }
        null
    }

    /** After a successful sync publish: keep only ops after [through], update watermarks. */
    suspend fun markPublished(snapshot: LibraryState, remaining: List<Op>) = mutex.withLock {
        writeSnapshot(snapshot)
        ops.clear()
        ops.upsertAll(remaining.map { OpEntity(it.time, LibraryCodec.opToJson(it)) })
        meta.put(LibraryMetaEntity(META_FOLDED, snapshot.foldedThrough.toString()))
        meta.put(LibraryMetaEntity(META_WATERMARKS, LibraryCodec.watermarksToJson(snapshot.watermarks)))
        meta.put(LibraryMetaEntity(META_FOCUS, snapshot.focusId.orEmpty()))
        lastTime = maxOf(lastTime, remaining.maxOfOrNull { it.time } ?: 0L, snapshot.foldedThrough)
        meta.delete(META_PENDING)
        _conflict.value = null
    }

    suspend fun focusId(): String? = meta.get(META_FOCUS)?.takeIf { it.isNotBlank() }

    suspend fun setFocusMeta(id: String?) {
        meta.put(LibraryMetaEntity(META_FOCUS, id.orEmpty()))
    }

    fun contentFile(bookUrl: String): File = File(File(cacheRoot, md5(bookUrl)), CONTENT)

    fun contentFileForHash(hash: String): File = contentFile(localBookId(hash))

    // ---- internals ----

    private suspend fun ensureReadyLocked() {
        if (_ready.value) return
        ensureDeviceId()
        if (meta.get(META_PLACED) != "1") {
            migratePlacementAndHashes()
            meta.put(LibraryMetaEntity(META_PLACED, "1"))
        }
        restoreConflict()
        _focusId.value = meta.get(META_FOCUS)?.takeIf { it.isNotBlank() }
        _ready.value = true
    }

    private suspend fun ensureDeviceId(): String {
        val existing = meta.get(META_DEVICE)
        if (!existing.isNullOrBlank()) return existing
        val id = UUID.randomUUID().toString()
        meta.put(LibraryMetaEntity(META_DEVICE, id))
        return id
    }

    private suspend fun restoreConflict() {
        val raw = meta.get(META_PENDING) ?: return
        val op = runCatching { LibraryCodec.opFromJson(raw) }.getOrNull() ?: return
        val state = currentState()
        val trial = step(state, op, force = false)
        if (trial.reason != null) {
            _conflict.value = LibraryConflict(op, trial.reason, state.where(op.bookId ?: op.card?.id.orEmpty()))
        }
    }

    private suspend fun coalesceProgress(bookId: String) {
        val existing = ops.all().map { LibraryCodec.opFromJson(it.json) }
        for (op in existing) {
            if (op.type == Ops.PROGRESS && op.bookId == bookId && op.resolution == null) {
                ops.delete(op.time)
            }
        }
    }

    private suspend fun coalesceMeta(next: Op): Op {
        val bookId = next.bookId ?: return next
        var merged = next
        val existing = ops.all().map { LibraryCodec.opFromJson(it.json) }
        for (op in existing.sortedBy { it.time }) {
            if (op.type == Ops.META && op.bookId == bookId && op.resolution == null) {
                merged = mergeMetaOps(op, merged)
                ops.delete(op.time)
            }
        }
        return merged
    }

    private suspend fun applyRest(after: Long): LibraryConflict? {
        for (row in ops.all()) {
            if (row.time <= after) continue
            val op = LibraryCodec.opFromJson(row.json)
            val conflict = applyOne(op)
            if (conflict != null) return conflict
        }
        return null
    }

    private suspend fun applyOne(op: Op): LibraryConflict? {
        if (op.resolution == Ops.SKIP) return null
        val before = currentState()
        val force = op.resolution == Ops.FORCE
        val stepped = step(before, op, force)
        if (stepped.reason != null) {
            val conflict = LibraryConflict(op, stepped.reason, before.where(op.bookId ?: op.card?.id.orEmpty()))
            meta.put(LibraryMetaEntity(META_PENDING, LibraryCodec.opToJson(op)))
            _conflict.value = conflict
            return conflict
        }
        writeDisplay(stepped.state)
        return null
    }

    /** Writes shelves, books, sources, focus from [state] into Room (chapters for locals kept). */
    private suspend fun writeDisplay(state: LibraryState) {
        shelves.clear()
        shelves.upsertAll(state.shelves.map { ShelfEntity(it.id, it.name, it.createdAt) })
        val keep = state.books.map { it.id }.toSet()
        for (old in books.inLibrary()) {
            if (old.bookUrl !in keep) {
                books.delete(old.bookUrl)
            }
        }
        for (snap in state.books) {
            books.upsert(snap.toBook(inLibrary = true))
            val spans = state.localChapters[snap.id]
            if (spans != null) {
                chapters.replace(
                    snap.id,
                    spans.map {
                        BookChapter(
                            bookUrl = snap.id,
                            index = it.index,
                            url = "local:${it.start}+${it.length}",
                            title = it.title,
                        )
                    },
                )
            }
        }
        // Sources: replace with snapshot set when applying source ops; writeDisplay always syncs.
        sources.clear()
        if (state.sources.isNotEmpty()) {
            sources.upsertAll(state.sources.map { it.toEntity() })
        }
        meta.put(LibraryMetaEntity(META_FOCUS, state.focusId.orEmpty()))
        meta.put(LibraryMetaEntity(META_FOLDED, state.foldedThrough.toString()))
        meta.put(LibraryMetaEntity(META_WATERMARKS, LibraryCodec.watermarksToJson(state.watermarks)))
        _focusId.value = state.focusId
    }

    private suspend fun writeSnapshot(state: LibraryState) {
        writeDisplay(state)
    }

    private suspend fun migratePlacementAndHashes() {
        books.deleteNotInLibrary()
        rehashLocalBooks()
        val inLib = books.inLibrary()
        if (inLib.isEmpty()) {
            meta.put(LibraryMetaEntity(META_FOCUS, ""))
            return
        }
        val placed = placeExisting(inLib.map { it.toSnap() }, UUID.randomUUID().toString())
        shelves.clear()
        shelves.upsertAll(placed.shelves.map { ShelfEntity(it.id, it.name, it.createdAt) })
        for (snap in placed.books) {
            val row = books.get(snap.id) ?: continue
            books.upsert(
                row.copy(
                    onDesk = snap.onDesk,
                    shelfId = snap.shelfId,
                    originShelfId = snap.originShelfId,
                    deskEnteredAt = snap.deskEnteredAt,
                    inShelf = true,
                ),
            )
        }
        meta.put(LibraryMetaEntity(META_FOCUS, placed.focusId.orEmpty()))
    }

    private suspend fun rehashLocalBooks() {
        val locals = books.inLibrary().filter { it.origin == LOCAL_ORIGIN && localHashOf(it.bookUrl) == null }
        for (book in locals) {
            val file = contentFile(book.bookUrl)
            if (!file.isFile) continue
            val hash = sha256(file)
            val newId = localBookId(hash)
            if (newId == book.bookUrl) continue
            val destDir = File(cacheRoot, md5(newId))
            val srcDir = File(cacheRoot, md5(book.bookUrl))
            if (srcDir.exists() && srcDir.absolutePath != destDir.absolutePath) {
                if (destDir.exists()) destDir.deleteRecursively()
                srcDir.copyRecursively(destDir, overwrite = true)
                srcDir.deleteRecursively()
            }
            chapters.rekey(book.bookUrl, newId)
            books.delete(book.bookUrl)
            books.upsert(book.copy(bookUrl = newId))
        }
    }

    companion object {
        private const val CONTENT = "content.txt"
        private const val META_DEVICE = "deviceId"
        private const val META_FOCUS = "focusId"
        private const val META_FOLDED = "foldedThrough"
        private const val META_WATERMARKS = "watermarks"
        private const val META_PLACED = "placed"
        private const val META_PENDING = "pendingOp"
        private val LOCAL_RANGE = Regex("local:(\\d+)\\+(\\d+)")
    }
}

/** Pure single-op step used by [LibraryStore]. */
internal fun step(state: LibraryState, op: Op, force: Boolean): ReplayResult {
    val result = replay(state, listOf(op.copy(resolution = if (force) Ops.FORCE else op.resolution)))
    return if (result.pending != null) ReplayResult(state, result.pending, result.reason)
    else result
}
