package app.ceres.reader.library

import app.ceres.reader.util.isJsonLike
import app.ceres.reader.util.parseStringMap
import app.ceres.reader.util.toJsonString

/** Keys in [SnapBook.variable] that change only through [Ops.META], not progress. */
val BOOK_META_KEYS = setOf("autoIndent", "txtChapterRegex")

/** One library: shelves, the desk, focus, progress, and book sources. Replay is pure. */
data class ShelfRec(val id: String, val name: String, val createdAt: Long)

data class LocalSpan(val index: Int, val title: String, val start: Long, val length: Int)

data class BookCard(
    val id: String,
    val origin: String = "",
    val originName: String = "",
    val name: String = "",
    val author: String = "",
    val kind: String? = null,
    val coverUrl: String? = null,
    val intro: String? = null,
    val tocUrl: String = "",
    val latestChapterTitle: String? = null,
    val wordCount: String? = null,
    val score: String? = null,
    val totalChapterNum: Int = 0,
    val variable: String? = null,
    val addTime: Long = 0,
)

data class SnapBook(
    val id: String,
    val origin: String = "",
    val originName: String = "",
    val name: String = "",
    val author: String = "",
    val kind: String? = null,
    val coverUrl: String? = null,
    val intro: String? = null,
    val tocUrl: String = "",
    val latestChapterTitle: String? = null,
    val wordCount: String? = null,
    val score: String? = null,
    val totalChapterNum: Int = 0,
    val durChapterIndex: Int = 0,
    val durChapterPos: Int = 0,
    val durChapterTitle: String? = null,
    val durChapterTime: Long = 0,
    val addTime: Long = 0,
    val variable: String? = null,
    val onDesk: Boolean = false,
    val shelfId: String? = null,
    val originShelfId: String? = null,
    val deskEnteredAt: Long = 0,
)

data class SourceRec(
    val url: String,
    val name: String,
    val group: String? = null,
    val enabled: Boolean = true,
    val sortOrder: Int = 0,
    val hasReview: Boolean = false,
    val json: String = "",
    val updatedAt: Long = 0,
)

data class Move(val bookId: String, val dest: String)

data class Op(
    val time: Long,
    val type: String,
    val resolution: String? = null,
    val shelfId: String? = null,
    val shelfName: String? = null,
    val bookId: String? = null,
    val card: BookCard? = null,
    val fromShelf: String? = null,
    val toShelf: String? = null,
    val moves: List<Move>? = null,
    val index: Int = 0,
    val pos: Int = 0,
    val title: String? = null,
    val variable: String? = null,
    val chapters: List<LocalSpan>? = null,
    val sources: List<SourceRec>? = null,
    val sourceUrl: String? = null,
    val enabled: Boolean = true,
)

data class LibraryState(
    val shelves: List<ShelfRec> = emptyList(),
    val books: List<SnapBook> = emptyList(),
    val focusId: String? = null,
    val sources: List<SourceRec> = emptyList(),
    /** Chapter tables survive leaving the library. The first introduction wins until a META replaces them. */
    val localChapters: Map<String, List<LocalSpan>> = emptyMap(),
    val foldedThrough: Long = 0,
    val watermarks: Map<String, Long> = emptyMap(),
)

data class ReplayResult(
    val state: LibraryState,
    val pending: Op? = null,
    val reason: String? = null,
)

object Ops {
    const val CREATE_SHELF = "createShelf"
    const val RENAME_SHELF = "renameShelf"
    const val DELETE_SHELF = "deleteShelf"
    const val TAKE = "take"
    const val FOCUS = "focus"
    const val PUT = "put"
    const val MOVE = "move"
    const val LEAVE = "leave"
    const val PROGRESS = "progress"
    const val INTRODUCE = "introduce"
    const val META = "meta"
    const val IMPORT_SOURCE = "importSource"
    const val DELETE_SOURCE = "deleteSource"
    const val SET_SOURCE = "setSource"
    const val SET_ALL_SOURCES = "setAllSources"
    const val SKIP = "skip"
    const val FORCE = "force"
    const val OUT = "out"
    const val DESK = "desk"
}

fun replay(base: LibraryState, ops: List<Op>): ReplayResult {
    var state = base
    for (op in ops.sortedBy { it.time }) {
        if (op.time <= state.foldedThrough || op.resolution == Ops.SKIP) continue
        val force = op.resolution == Ops.FORCE
        val step = apply(state, op, force)
        if (step.reason != null) return ReplayResult(state, op, step.reason)
        state = step.state
    }
    return ReplayResult(state)
}

/** Fold ops at or before every known device's watermark into the snapshot. */
fun fold(base: LibraryState, ops: List<Op>, watermarks: Map<String, Long>): Pair<LibraryState, List<Op>> {
    if (watermarks.isEmpty()) return base to ops.sortedBy { it.time }
    val point = watermarks.values.min()
    val sorted = ops.sortedBy { it.time }
    val played = replay(base, sorted.filter { it.time <= point })
    if (played.pending != null) return base to sorted
    val state = played.state.copy(foldedThrough = point, watermarks = watermarks)
    return state to sorted.filter { it.time > point }
}

/** Existing in-shelf books: the latest progress goes to the desk, the rest onto 「书架」. */
fun placeExisting(books: List<SnapBook>, shelfId: String): LibraryState {
    if (books.isEmpty()) return LibraryState()
    val focus = books.maxWith(compareBy({ it.durChapterTime }, { it.addTime }, { it.id }))
    val rest = books.filter { it.id != focus.id }
    val shelves = if (rest.isEmpty()) emptyList() else listOf(ShelfRec(shelfId, "书架", focus.durChapterTime))
    val placed = books.map { b ->
        if (b.id == focus.id) b.copy(onDesk = true, shelfId = null, originShelfId = null, deskEnteredAt = b.durChapterTime)
        else b.copy(onDesk = false, shelfId = shelfId, originShelfId = null, deskEnteredAt = 0)
    }
    return LibraryState(shelves = shelves, books = placed, focusId = focus.id)
}

fun Op.explain(): String {
    val who = card?.name?.takeIf { it.isNotBlank() } ?: bookId.orEmpty()
    return when (type) {
        Ops.CREATE_SHELF -> "新建架「${shelfName.orEmpty()}」"
        Ops.RENAME_SHELF -> "把架改名为「${shelfName.orEmpty()}」"
        Ops.DELETE_SHELF -> "删除一架"
        Ops.TAKE, Ops.INTRODUCE -> "把「$who」拿到案头"
        Ops.FOCUS -> "把焦点改到「$who」"
        Ops.PUT, Ops.MOVE -> "把「$who」放到架上"
        Ops.LEAVE -> "把「$who」送出库"
        Ops.PROGRESS -> "记录「$who」的进度"
        Ops.META -> "更新「$who」的元数据"
        Ops.IMPORT_SOURCE -> "导入书源"
        Ops.DELETE_SOURCE -> "删除书源"
        Ops.SET_SOURCE -> if (enabled) "启用书源" else "禁用书源"
        Ops.SET_ALL_SOURCES -> if (enabled) "全部启用书源" else "全部禁用书源"
        else -> type
    }
}

fun LibraryState.where(id: String): String {
    val book = books.find { it.id == id } ?: return "不在库里"
    if (book.onDesk) return "在案头"
    val name = shelves.find { it.id == book.shelfId }?.name ?: "某一架"
    return "在「$name」"
}

fun LibraryState.deskBooks(): List<SnapBook> =
    books.filter { it.onDesk }.sortedByDescending { it.deskEnteredAt }

private data class Step(val state: LibraryState, val reason: String?)

private fun apply(state: LibraryState, op: Op, force: Boolean): Step = when (op.type) {
    Ops.CREATE_SHELF -> createShelf(state, op)
    Ops.RENAME_SHELF -> renameShelf(state, op, force)
    Ops.DELETE_SHELF -> deleteShelf(state, op, force)
    Ops.TAKE -> take(state, op, force)
    Ops.FOCUS -> focus(state, op, force)
    Ops.PUT -> put(state, op, force)
    Ops.MOVE -> move(state, op, force)
    Ops.LEAVE -> leave(state, op, force)
    Ops.PROGRESS -> progress(state, op, force)
    Ops.INTRODUCE -> introduce(state, op)
    Ops.META -> meta(state, op, force)
    Ops.IMPORT_SOURCE -> Step(importSources(state, op), null)
    Ops.DELETE_SOURCE -> Step(state.copy(sources = state.sources.filter { it.url != op.sourceUrl }), null)
    Ops.SET_SOURCE -> setSource(state, op, force)
    Ops.SET_ALL_SOURCES -> Step(
        state.copy(sources = state.sources.map { it.copy(enabled = op.enabled, updatedAt = op.time) }),
        null,
    )
    else -> Step(state, "未知操作")
}

private fun createShelf(state: LibraryState, op: Op): Step {
    val id = op.shelfId ?: return Step(state, "没有架")
    if (state.shelves.any { it.id == id }) return Step(state, null)
    val name = op.shelfName?.takeIf { it.isNotBlank() } ?: "架"
    return Step(state.copy(shelves = state.shelves + ShelfRec(id, name, op.time)), null)
}

private fun renameShelf(state: LibraryState, op: Op, force: Boolean): Step {
    val id = op.shelfId ?: return Step(state, "没有架")
    val name = op.shelfName?.takeIf { it.isNotBlank() } ?: return Step(state, "没有名字")
    val shelf = state.shelves.find { it.id == id }
    if (shelf == null) {
        if (!force) return Step(state, "架不存在")
        return Step(state.copy(shelves = state.shelves + ShelfRec(id, name, op.time)), null)
    }
    return Step(state.copy(shelves = state.shelves.map { if (it.id == id) it.copy(name = name) else it }), null)
}

private fun deleteShelf(state: LibraryState, op: Op, force: Boolean): Step {
    val id = op.shelfId ?: return Step(state, "没有架")
    if (state.shelves.none { it.id == id } && !force) return Step(state, "架不存在")
    var next = state
    val moves = op.moves.orEmpty()
    val listed = moves.map { it.bookId }.toSet()
    val staying = next.books.filter { it.shelfId == id && it.id !in listed }
    if (staying.isNotEmpty() && !force) return Step(state, "还有书没有去处")
    for (book in staying) next = next.without(book.id)
    for (move in moves) {
        if (move.dest == id) return Step(state, "不能放到正在删除的架上")
        val book = next.books.find { it.id == move.bookId } ?: continue
        next = when (move.dest) {
            Ops.OUT -> next.without(book.id)
            Ops.DESK -> next.upsert(book.onDesk(op.time, book.shelfId)).copy(focusId = book.id)
            else -> {
                val ensured = next.ensureShelf(move.dest, "架", op.time, force)
                if (ensured.reason != null) return ensured
                ensured.state.upsert(book.onShelf(move.dest))
            }
        }
    }
    return Step(
        next.copy(
            shelves = next.shelves.filter { it.id != id },
            books = next.books.map { if (it.originShelfId == id) it.copy(originShelfId = null) else it },
        ),
        null,
    )
}

private fun take(state: LibraryState, op: Op, force: Boolean): Step {
    val id = op.bookId ?: op.card?.id ?: return Step(state, "没有书")
    val existing = state.books.find { it.id == id }
    if (existing?.onDesk == true) return Step(state.copy(focusId = id), null)
    if (existing != null) {
        if (op.fromShelf != null && existing.shelfId != op.fromShelf && !force) return Step(state, "这本书不在那一架上")
        val moved = existing.onDesk(op.time, existing.shelfId)
        return Step(state.upsert(moved).copy(focusId = id), null)
    }
    if (op.fromShelf != null && !force) return Step(state, "这本书不在库里")
    val card = op.card ?: return Step(state, "没有这本书的信息")
    return Step(state.upsert(card.toBook().onDesk(op.time, null)).copy(focusId = id), null)
}

private fun focus(state: LibraryState, op: Op, force: Boolean): Step {
    val id = op.bookId ?: return Step(state, "没有书")
    val book = state.books.find { it.id == id }
    if (book?.onDesk == true) return Step(state.copy(focusId = id), null)
    if (!force) return Step(state, if (book == null) "这本书不在库里" else "这本书不在案头")
    if (book == null) return Step(state, "没有这本书的信息")
    return Step(state.upsert(book.onDesk(op.time, book.shelfId)).copy(focusId = id), null)
}

private fun put(state: LibraryState, op: Op, force: Boolean): Step {
    val shelfId = op.toShelf ?: return Step(state, "没有架")
    val ensured = state.ensureShelf(shelfId, op.shelfName ?: "架", op.time, force || state.shelves.any { it.id == shelfId })
    if (ensured.reason != null) return ensured
    val id = op.bookId ?: op.card?.id ?: return Step(state, "没有书")
    val existing = ensured.state.books.find { it.id == id }
    val base = existing ?: op.card?.toBook() ?: return Step(state, "没有这本书的信息")
    if (existing == null && op.card == null) return Step(state, "这本书不在库里")
    return Step(ensured.state.upsert(base.onShelf(shelfId)).copy(focusId = ensured.state.focusAfter(id)), null)
}

private fun move(state: LibraryState, op: Op, force: Boolean): Step {
    val id = op.bookId ?: return Step(state, "没有书")
    val dest = op.toShelf ?: return Step(state, "没有架")
    val existing = state.books.find { it.id == id } ?: return Step(state, "这本书不在库里")
    if (existing.onDesk && !force) return Step(state, "这本书在案头")
    val ensured = state.ensureShelf(dest, "架", op.time, force)
    if (ensured.reason != null) return ensured
    return Step(ensured.state.upsert(existing.onShelf(dest)).copy(focusId = ensured.state.focusAfter(id)), null)
}

private fun leave(state: LibraryState, op: Op, force: Boolean): Step {
    val id = op.bookId ?: return Step(state, "没有书")
    if (state.books.none { it.id == id }) return if (force) Step(state, null) else Step(state, "这本书不在库里")
    return Step(state.without(id), null)
}

private fun progress(state: LibraryState, op: Op, force: Boolean): Step {
    val id = op.bookId ?: return Step(state, "没有书")
    val existing = state.books.find { it.id == id }
    if (existing == null) {
        if (!force) return Step(state, "这本书不在库里")
        val card = op.card ?: return Step(state, "没有这本书的信息")
        val restored = card.toBook().onDesk(op.time, null).withProgress(op)
        return Step(state.upsert(restored).copy(focusId = id), null)
    }
    return Step(state.upsert(existing.withProgress(op)), null)
}

private fun meta(state: LibraryState, op: Op, force: Boolean): Step {
    val id = op.bookId ?: op.card?.id ?: return Step(state, "没有书")
    val existing = state.books.find { it.id == id }
    val base = existing ?: run {
        if (!force) return Step(state, "这本书不在库里")
        val card = op.card ?: return Step(state, "没有这本书的信息")
        card.toBook().onDesk(op.time, null)
    }
    var book = base.copy(variable = applyMetaKeys(base.variable, op.variable))
    var next = state
    val chapters = op.chapters
    if (!chapters.isNullOrEmpty()) {
        next = next.copy(localChapters = next.localChapters + (id to chapters))
        book = book.copy(
            totalChapterNum = chapters.size,
            latestChapterTitle = chapters.last().title,
            durChapterIndex = book.durChapterIndex.coerceIn(0, chapters.lastIndex),
        )
    }
    if (existing == null) {
        return Step(next.upsert(book).copy(focusId = id), null)
    }
    return Step(next.upsert(book), null)
}

/** Writes META keys from [incoming] onto [existing]; other variable keys stay. */
fun applyMetaKeys(existing: String?, incoming: String?): String? {
    if (incoming == null) return existing
    val out = if (existing?.isJsonLike() == true) parseStringMap(existing).toMutableMap() else mutableMapOf()
    val src = parseStringMap(incoming)
    for (key in BOOK_META_KEYS) {
        val value = src[key]
        if (value != null) out[key] = value else out.remove(key)
    }
    return out.takeIf { it.isNotEmpty() }?.let { toJsonString(it) }
}

/**
 * Progress may rewrite reading-state keys. META keys already on the book stay;
 * a missing META key may still arrive from an older progress op.
 */
fun progressVariable(incoming: String?, existing: String?): String? {
    if (incoming == null) return existing
    if (!incoming.isJsonLike()) return incoming
    val out = parseStringMap(incoming).toMutableMap()
    val keep = parseStringMap(existing)
    for (key in BOOK_META_KEYS) {
        val value = keep[key]
        if (value != null) out[key] = value
    }
    return out.takeIf { it.isNotEmpty() }?.let { toJsonString(it) }
}

/** Collapse two unpublished META ops for one book; later keys and chapters win. */
fun mergeMetaOps(older: Op, newer: Op): Op = newer.copy(
    variable = applyMetaKeys(older.variable, newer.variable) ?: newer.variable ?: older.variable,
    chapters = newer.chapters ?: older.chapters,
    card = newer.card ?: older.card,
    bookId = newer.bookId ?: older.bookId,
)

private fun introduce(state: LibraryState, op: Op): Step {
    val card = op.card ?: return Step(state, "没有本地书")
    val id = card.id
    var next = state
    if (!next.localChapters.containsKey(id) && !op.chapters.isNullOrEmpty()) {
        next = next.copy(localChapters = next.localChapters + (id to op.chapters))
    }
    val existing = next.books.find { it.id == id }
    if (existing?.onDesk == true) return Step(next.copy(focusId = id), null)
    val origin = existing?.shelfId
    val book = (existing ?: card.toBook()).onDesk(op.time, origin)
    return Step(next.upsert(book).copy(focusId = id), null)
}

private fun importSources(state: LibraryState, op: Op): LibraryState {
    val incoming = op.sources.orEmpty()
    if (incoming.isEmpty()) return state
    val map = state.sources.associateBy { it.url }.toMutableMap()
    incoming.forEach { map[it.url] = it.copy(updatedAt = op.time) }
    return state.copy(sources = map.values.sortedWith(compareBy({ it.sortOrder }, { it.name })))
}

private fun setSource(state: LibraryState, op: Op, force: Boolean): Step {
    val url = op.sourceUrl ?: return Step(state, "没有书源")
    if (state.sources.none { it.url == url }) return if (force) Step(state, null) else Step(state, "书源不存在")
    return Step(
        state.copy(sources = state.sources.map { if (it.url == url) it.copy(enabled = op.enabled, updatedAt = op.time) else it }),
        null,
    )
}

private fun LibraryState.ensureShelf(id: String, name: String, time: Long, create: Boolean): Step {
    if (shelves.any { it.id == id }) return Step(this, null)
    if (!create) return Step(this, "架不存在")
    return Step(copy(shelves = shelves + ShelfRec(id, name.ifBlank { "架" }, time)), null)
}

private fun LibraryState.upsert(book: SnapBook) = copy(books = books.filter { it.id != book.id } + book)

private fun LibraryState.without(id: String) = copy(books = books.filter { it.id != id }, focusId = focusAfter(id))

private fun LibraryState.focusAfter(leaving: String): String? {
    if (focusId != leaving) return focusId
    return books.filter { it.onDesk && it.id != leaving }
        .maxWithOrNull(compareBy({ it.deskEnteredAt }, { it.id }))
        ?.id
}

private fun SnapBook.onDesk(time: Long, origin: String?) = copy(
    onDesk = true, shelfId = null, originShelfId = origin, deskEnteredAt = time,
)

private fun SnapBook.onShelf(shelfId: String) = copy(
    onDesk = false, shelfId = shelfId, originShelfId = null, deskEnteredAt = 0,
)

private fun SnapBook.withProgress(op: Op) = copy(
    durChapterIndex = op.index,
    durChapterPos = op.pos,
    durChapterTitle = op.title,
    durChapterTime = op.time,
    variable = progressVariable(op.variable, variable),
)

private fun BookCard.toBook() = SnapBook(
    id = id, origin = origin, originName = originName, name = name, author = author, kind = kind,
    coverUrl = coverUrl, intro = intro, tocUrl = tocUrl, latestChapterTitle = latestChapterTitle,
    wordCount = wordCount, score = score, totalChapterNum = totalChapterNum, variable = variable, addTime = addTime,
)
