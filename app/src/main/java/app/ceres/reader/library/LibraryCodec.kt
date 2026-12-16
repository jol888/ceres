package app.ceres.reader.library

import app.ceres.reader.data.model.Book
import app.ceres.reader.data.model.SourceEntity
import app.ceres.reader.util.toJsonString
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken

/** JSON for ops, snapshots, and the local queue. Keeps the pure model free of Android. */
object LibraryCodec {
    val gson: Gson = GsonBuilder().disableHtmlEscaping().create()

    fun opToJson(op: Op): String = gson.toJson(op)
    fun opFromJson(json: String): Op = gson.fromJson(json, Op::class.java)

    fun stateToJson(state: LibraryState): String = gson.toJson(state)
    fun stateFromJson(json: String): LibraryState = gson.fromJson(json, LibraryState::class.java)

    fun opsToJson(ops: List<Op>): String = gson.toJson(ops)
    fun opsFromJson(json: String): List<Op> =
        gson.fromJson(json, object : TypeToken<List<Op>>() {}.type) ?: emptyList()

    fun watermarksToJson(map: Map<String, Long>): String = toJsonString(map)
    fun watermarksFromJson(json: String?): Map<String, Long> {
        if (json.isNullOrBlank()) return emptyMap()
        return gson.fromJson(json, object : TypeToken<Map<String, Long>>() {}.type) ?: emptyMap()
    }
}

fun Book.toSnap(): SnapBook = SnapBook(
    id = bookUrl,
    origin = origin,
    originName = originName,
    name = name,
    author = author,
    kind = kind,
    coverUrl = coverUrl,
    intro = intro,
    tocUrl = tocUrl,
    latestChapterTitle = latestChapterTitle,
    wordCount = wordCount,
    score = score,
    totalChapterNum = totalChapterNum,
    durChapterIndex = durChapterIndex,
    durChapterPos = durChapterPos,
    durChapterTitle = durChapterTitle,
    durChapterTime = durChapterTime,
    addTime = addTime,
    variable = variable,
    onDesk = onDesk,
    shelfId = shelfId,
    originShelfId = originShelfId,
    deskEnteredAt = deskEnteredAt,
)

fun SnapBook.toBook(inLibrary: Boolean = true): Book = Book(
    bookUrl = id,
    origin = origin,
    originName = originName,
    name = name,
    author = author,
    kind = kind,
    coverUrl = coverUrl,
    intro = intro,
    tocUrl = tocUrl,
    latestChapterTitle = latestChapterTitle,
    wordCount = wordCount,
    score = score,
    totalChapterNum = totalChapterNum,
    durChapterIndex = durChapterIndex,
    durChapterPos = durChapterPos,
    durChapterTitle = durChapterTitle,
    durChapterTime = durChapterTime,
    inShelf = inLibrary,
    onDesk = onDesk,
    shelfId = shelfId,
    originShelfId = originShelfId,
    deskEnteredAt = deskEnteredAt,
    addTime = addTime,
    variable = variable,
)

fun Book.toCard(): BookCard = BookCard(
    id = bookUrl,
    origin = origin,
    originName = originName,
    name = name,
    author = author,
    kind = kind,
    coverUrl = coverUrl,
    intro = intro,
    tocUrl = tocUrl,
    latestChapterTitle = latestChapterTitle,
    wordCount = wordCount,
    score = score,
    totalChapterNum = totalChapterNum,
    variable = variable,
    addTime = addTime,
)

fun SourceEntity.toRec(): SourceRec = SourceRec(
    url = url,
    name = name,
    group = group,
    enabled = enabled,
    sortOrder = sortOrder,
    hasReview = hasReview,
    json = json,
    updatedAt = updatedAt,
)

fun SourceRec.toEntity(): SourceEntity = SourceEntity(
    url = url,
    name = name,
    group = group,
    enabled = enabled,
    sortOrder = sortOrder,
    hasReview = hasReview,
    json = json,
    updatedAt = updatedAt,
)
