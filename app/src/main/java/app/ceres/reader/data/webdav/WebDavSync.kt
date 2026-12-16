package app.ceres.reader.data.webdav

import app.ceres.reader.data.BookRepository
import app.ceres.reader.data.Settings
import app.ceres.reader.data.SourceRepository
import app.ceres.reader.data.SourceSubscription
import app.ceres.reader.data.WebDavSettings
import app.ceres.reader.data.localHashOf
import app.ceres.reader.data.model.Book
import app.ceres.reader.data.model.SourceEntity
import app.ceres.reader.library.LibraryCodec
import app.ceres.reader.library.LibraryState
import app.ceres.reader.library.LibraryStore
import app.ceres.reader.library.Op
import app.ceres.reader.library.Ops
import app.ceres.reader.library.SnapBook
import app.ceres.reader.library.explain
import app.ceres.reader.library.fold
import app.ceres.reader.library.placeExisting
import app.ceres.reader.library.replay
import app.ceres.reader.util.sha256
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/** Legacy shelf file (v1); kept on the server and read once when no snapshot exists. */
data class SyncBook(
    val bookUrl: String = "",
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
)

data class SyncRemoval(
    val bookUrl: String = "",
    val removedAt: Long = 0,
)

data class SyncSnapshot(
    val version: Int = 1,
    val app: String = "ceres",
    val updatedAt: Long = 0,
    val books: List<SyncBook> = emptyList(),
    val removed: List<SyncRemoval> = emptyList(),
)

data class SyncSource(
    val url: String = "",
    val name: String = "",
    val group: String? = null,
    val enabled: Boolean = true,
    val sortOrder: Int = 0,
    val hasReview: Boolean = false,
    val json: String = "",
    val updatedAt: Long = 0,
)

data class SourceSnapshot(
    val version: Int = 1,
    val app: String = "ceres",
    val updatedAt: Long = 0,
    val sources: List<SyncSource> = emptyList(),
    val removed: List<SyncRemoval> = emptyList(),
    val subscriptions: List<SourceSubscription> = emptyList(),
)

data class SyncResult(
    val uploaded: Int,
    val downloaded: Int,
    val merged: Int,
    val message: String,
)

class WebDavSync(
    private val books: BookRepository,
    private val sources: SourceRepository,
    private val settings: Settings,
    private val library: LibraryStore,
) {
    private val gson = LibraryCodec.gson
    private val mutex = Mutex()

    fun configured(): Boolean = settings.webDav.value.let { it.enabled && it.url.isNotBlank() }

    suspend fun test(): String = withContext(Dispatchers.IO) {
        client().test()
    }

    suspend fun sync(): SyncResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            library.ensureReady()
            val cfg = settings.webDav.value
            requireConfigured(cfg)
            val client = client(cfg)
            client.ensureDir(DIR)
            client.ensureDir(BLOBS_DIR)
            client.ensureDir(INCOMING_DIR)

            uploadReferencedBlobs(client)

            val deviceId = library.deviceId()
            val localOps = library.unpublishedOps()
            val remoteSnap = downloadLibrarySnapshot(client) ?: migrateLegacyShelf(client)
            val remoteQueue = downloadQueue(client)

            val mergedQueue = mergeQueues(remoteQueue, localOps)
            val played = replay(remoteSnap, mergedQueue)
            if (played.pending != null) {
                library.replaceAll(remoteSnap, mergedQueue)
                return@withContext SyncResult(
                    0, remoteQueue.size, 0,
                    "同步停下：${played.reason}（${played.pending.explain()}）",
                )
            }

            val marks = remoteSnap.watermarks.toMutableMap()
            marks[deviceId] = mergedQueue.maxOfOrNull { it.time } ?: maxOf(remoteSnap.foldedThrough, System.currentTimeMillis())
            val (folded, remaining) = fold(remoteSnap, mergedQueue, marks)
            uploadLibrary(client, folded, remaining)
            library.replaceAll(folded, remaining)
            settings.touchWebDavSync(System.currentTimeMillis())
            SyncResult(
                uploaded = remaining.size,
                downloaded = remoteQueue.size,
                merged = mergedQueue.size,
                message = "已同步：快照折到 ${folded.foldedThrough}，队列 ${remaining.size} 条、书 ${folded.books.size} 本、书源 ${folded.sources.size} 个",
            )
        }
    }

    /** Clause 50: local result replaces the cloud. */
    suspend fun uploadOnly(): SyncResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            library.ensureReady()
            val cfg = settings.webDav.value
            requireConfigured(cfg)
            val client = client(cfg)
            client.ensureDir(DIR)
            client.ensureDir(BLOBS_DIR)
            client.ensureDir(INCOMING_DIR)
            uploadReferencedBlobs(client)
            val deviceId = library.deviceId()
            val state = library.currentState()
            val queue = library.unpublishedOps()
            val marks = state.watermarks.toMutableMap()
            marks[deviceId] = queue.maxOfOrNull { it.time } ?: maxOf(state.foldedThrough, System.currentTimeMillis())
            val published = state.copy(watermarks = marks, foldedThrough = marks.values.minOrNull() ?: state.foldedThrough)
            // Publish current display as snapshot with empty queue (local ops already applied).
            uploadLibrary(client, published, emptyList())
            library.replaceAll(published, emptyList())
            settings.touchWebDavSync(System.currentTimeMillis())
            SyncResult(
                published.books.size, 0, published.books.size,
                "已上传案头快照 ${published.books.size} 本、${published.sources.size} 个书源",
            )
        }
    }

    /** Clause 50: drop unpublished local ops and take the cloud. */
    suspend fun downloadOnly(): SyncResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            library.ensureReady()
            val cfg = settings.webDav.value
            requireConfigured(cfg)
            val client = client(cfg)
            val remoteSnap = downloadLibrarySnapshot(client) ?: migrateLegacyShelf(client)
            val remoteQueue = downloadQueue(client)
            val conflict = library.replaceAll(remoteSnap, remoteQueue)
            downloadMissingBlobs(client, remoteSnap, remoteQueue)
            settings.touchWebDavSync(System.currentTimeMillis())
            if (conflict != null) {
                SyncResult(0, remoteQueue.size, 0, "已下载，但停下：${conflict.reason}")
            } else {
                SyncResult(0, remoteQueue.size, remoteSnap.books.size, "已下载快照 ${remoteSnap.books.size} 本、队列 ${remoteQueue.size} 条")
            }
        }
    }

    suspend fun uploadBackup(fileName: String, json: String): String = withContext(Dispatchers.IO) {
        val cfg = settings.webDav.value
        requireConfigured(cfg)
        val client = client(cfg)
        client.ensureDir(BACKUP_DIR)
        val path = "$BACKUP_DIR/$fileName"
        client.putText(path, json)
        path
    }

    /** Fetch a missing local content blob by hash when opening a book. */
    suspend fun ensureBlob(hash: String): Boolean = withContext(Dispatchers.IO) {
        val local = library.contentFileForHash(hash)
        if (local.isFile && local.length() > 0) return@withContext true
        if (!configured()) return@withContext false
        val client = client()
        val bytes = client.getBytes("$BLOBS_DIR/$hash") ?: return@withContext false
        local.parentFile?.mkdirs()
        local.writeBytes(bytes)
        true
    }

    private fun requireConfigured(cfg: WebDavSettings) {
        if (!cfg.enabled) throw WebDavException("未启用 WebDAV")
        if (cfg.url.isBlank()) throw WebDavException("请填写 WebDAV 地址")
    }

    private fun client(cfg: WebDavSettings = settings.webDav.value) =
        WebDavClient(cfg.url, cfg.username, cfg.password)

    private fun downloadLibrarySnapshot(client: WebDavClient): LibraryState? {
        val text = client.getText(SNAPSHOT_FILE) ?: return null
        return runCatching { LibraryCodec.stateFromJson(text) }
            .getOrElse { throw WebDavException("云端快照无法解析：${it.message}") }
    }

    private fun downloadQueue(client: WebDavClient): List<Op> {
        val text = client.getText(QUEUE_FILE) ?: return emptyList()
        return runCatching { LibraryCodec.opsFromJson(text) }
            .getOrElse { throw WebDavException("云端队列无法解析：${it.message}") }
    }

    private fun uploadLibrary(client: WebDavClient, snapshot: LibraryState, queue: List<Op>) {
        client.putText(SNAPSHOT_FILE, LibraryCodec.stateToJson(snapshot))
        client.putText(QUEUE_FILE, LibraryCodec.opsToJson(queue))
    }

    private fun migrateLegacyShelf(client: WebDavClient): LibraryState {
        val text = client.getText(LEGACY_FILE) ?: return LibraryState()
        val legacy = runCatching { gson.fromJson(text, SyncSnapshot::class.java) }.getOrNull()
            ?: return LibraryState()
        val snaps = legacy.books.map { it.toSnap() }
        return placeExisting(snaps, UUID.randomUUID().toString())
    }

    private fun mergeQueues(remote: List<Op>, local: List<Op>): List<Op> {
        val byTime = LinkedHashMap<Long, Op>()
        for (op in remote.sortedBy { it.time }) byTime[op.time] = op
        for (op in local.sortedBy { it.time }) {
            val cur = byTime[op.time]
            if (cur == null) byTime[op.time] = op
            else if (op.resolution != null) byTime[op.time] = op
        }
        return byTime.values.sortedBy { it.time }
    }

    private suspend fun uploadReferencedBlobs(client: WebDavClient) {
        val hashes = linkedSetOf<String>()
        for (book in library.currentState().books) {
            localHashOf(book.id)?.let { hashes += it }
        }
        for (op in library.unpublishedOps()) {
            if (op.type == Ops.INTRODUCE) localHashOf(op.card?.id.orEmpty())?.let { hashes += it }
        }
        for (hash in hashes) {
            val file = library.contentFileForHash(hash)
            if (!file.isFile) continue
            val bytes = file.readBytes()
            val size = bytes.size.toLong()
            // Book id is sha256(content); refuse to upload a mismatched local file under that name.
            val digest = sha256(bytes)
            if (digest != hash) {
                throw WebDavException(
                    "本地正文与书名哈希不一致\n" +
                        "期望：$hash\n实际：$digest\n本地字节：$size",
                )
            }
            val blobPath = "$BLOBS_DIR/$hash"
            val existing = client.probeLengthRetry(blobPath, expect = size)
            if (existing == size) continue
            val incoming = "$INCOMING_DIR/$hash"
            val staged = client.probeLengthRetry(incoming, expect = size)
            if (staged != size) {
                client.putBytes(incoming, bytes)
                val len = client.probeLengthRetry(incoming, expect = size)
                    ?: throw WebDavException(
                        "上传后无法读取 staging\n哈希：$hash\n本地字节：$size",
                    )
                if (len != size) {
                    throw WebDavException(
                        "上传校验失败（长度不一致）\n" +
                            "哈希：$hash\n云端探测：$len\n本地字节：$size\n差值：${len - size}",
                    )
                }
            }
            // Verified staging → final path (same-volume rename; not a second upload).
            client.move(incoming, blobPath, overwrite = true)
            val finalLen = client.probeLengthRetry(blobPath, expect = size)
            if (finalLen != size) {
                throw WebDavException(
                    "MOVE 后校验失败（长度不一致）\n" +
                        "哈希：$hash\nblobs 探测：$finalLen\n本地字节：$size\n差值：${(finalLen ?: -1) - size}",
                )
            }
        }
    }

    private suspend fun downloadMissingBlobs(client: WebDavClient, snap: LibraryState, queue: List<Op>) {
        val hashes = linkedSetOf<String>()
        for (book in snap.books) localHashOf(book.id)?.let { hashes += it }
        for (op in queue) if (op.type == Ops.INTRODUCE) localHashOf(op.card?.id.orEmpty())?.let { hashes += it }
        for (hash in hashes) {
            val file = library.contentFileForHash(hash)
            if (file.isFile && file.length() > 0) continue
            val bytes = client.getBytes("$BLOBS_DIR/$hash") ?: continue
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
    }

    companion object {
        const val DIR = "ceres"
        const val SNAPSHOT_FILE = "ceres/snapshot.json"
        const val QUEUE_FILE = "ceres/queue.json"
        const val BLOBS_DIR = "ceres/blobs"
        const val INCOMING_DIR = "ceres/incoming"
        const val LEGACY_FILE = "ceres/bookshelf.json"
        const val SOURCES_FILE = "ceres/sources.json"
        const val BACKUP_DIR = "ceres/backups"
        private const val REMOVAL_KEEP_MS = 90L * 24 * 3600 * 1000

        fun SyncBook.toSnap() = SnapBook(
            id = bookUrl, origin = origin, originName = originName, name = name, author = author,
            kind = kind, coverUrl = coverUrl, intro = intro, tocUrl = tocUrl,
            latestChapterTitle = latestChapterTitle, wordCount = wordCount, score = score,
            totalChapterNum = totalChapterNum, durChapterIndex = durChapterIndex, durChapterPos = durChapterPos,
            durChapterTitle = durChapterTitle, durChapterTime = durChapterTime, addTime = addTime, variable = variable,
        )

        /** Kept for unit tests of the legacy merge helpers until those tests are rewritten. */
        fun mergeSources(local: SourceSnapshot, remote: SourceSnapshot): SourceSnapshot {
            val byUrl = LinkedHashMap<String, SyncSource>()
            for (s in remote.sources + local.sources) {
                if (s.url.isBlank() || s.json.isBlank()) continue
                val cur = byUrl[s.url]
                if (cur == null || s.updatedAt >= cur.updatedAt) byUrl[s.url] = s
            }
            val removed = mergeRemovals(local.removed, remote.removed, emptySet())
                .associate { it.bookUrl to it.removedAt }.toMutableMap()
            val kept = byUrl.values.filter { s ->
                val removedAt = removed[s.url] ?: return@filter true
                if (removedAt >= s.updatedAt) false else {
                    removed.remove(s.url); true
                }
            }
            return SourceSnapshot(
                updatedAt = System.currentTimeMillis(),
                sources = kept.sortedWith(compareBy({ it.sortOrder }, { it.name })),
                removed = removed.map { SyncRemoval(it.key, it.value) }.sortedByDescending { it.removedAt },
                subscriptions = mergeSubscriptions(local.subscriptions, remote.subscriptions),
            )
        }

        fun mergeSubscriptions(a: List<SourceSubscription>, b: List<SourceSubscription>): List<SourceSubscription> {
            val map = LinkedHashMap<String, Long>()
            (a + b).forEach { s ->
                val url = s.url.trim()
                if (url.isEmpty()) return@forEach
                val prev = map[url]
                map[url] = if (prev == null || prev == 0L) s.addedAt else if (s.addedAt == 0L) prev else minOf(prev, s.addedAt)
            }
            return map.map { SourceSubscription(it.key, it.value) }.sortedBy { it.addedAt }
        }

        fun SourceEntity.toSync() = SyncSource(
            url = url, name = name, group = group, enabled = enabled, sortOrder = sortOrder,
            hasReview = hasReview, json = json, updatedAt = updatedAt,
        )

        fun SyncSource.toEntity() = SourceEntity(
            url = url, name = name.ifBlank { url }, group = group, enabled = enabled, sortOrder = sortOrder,
            hasReview = hasReview, json = json, updatedAt = updatedAt,
        )

        fun merge(
            localBooks: List<Book>,
            localRemoved: List<SyncRemoval>,
            remote: SyncSnapshot,
        ): SyncSnapshot {
            val removedMap = LinkedHashMap<String, Long>()
            mergeRemovals(localRemoved, remote.removed, emptySet()).forEach {
                removedMap[it.bookUrl] = it.removedAt
            }
            val bookMap = LinkedHashMap<String, Book>()
            for (b in localBooks) bookMap[b.bookUrl] = b.copy(inShelf = true)
            for (sb in remote.books) {
                val remoteBook = sb.toBook(bookMap[sb.bookUrl])
                val cur = bookMap[sb.bookUrl]
                bookMap[sb.bookUrl] = if (cur == null) remoteBook else pickNewer(cur, remoteBook)
            }
            val now = System.currentTimeMillis()
            removedMap.entries.removeIf { (_, at) -> now - at > REMOVAL_KEEP_MS }
            val books = bookMap.values.filter { book ->
                val removedAt = removedMap[book.bookUrl] ?: return@filter true
                val stamp = maxOf(book.durChapterTime, book.addTime)
                if (removedAt >= stamp) false else {
                    removedMap.remove(book.bookUrl); true
                }
            }.sortedByDescending { it.durChapterTime }
            return SyncSnapshot(
                updatedAt = System.currentTimeMillis(),
                books = books.map { it.toSync() },
                removed = removedMap.map { SyncRemoval(it.key, it.value) }.sortedByDescending { it.removedAt },
            )
        }

        fun mergeRemovals(
            local: List<SyncRemoval>,
            remote: List<SyncRemoval>,
            presentUrls: Set<String>,
        ): List<SyncRemoval> {
            val map = LinkedHashMap<String, Long>()
            (remote + local).forEach { r ->
                if (r.bookUrl.isBlank()) return@forEach
                map[r.bookUrl] = maxOf(map[r.bookUrl] ?: 0L, r.removedAt)
            }
            presentUrls.forEach { map.remove(it) }
            val now = System.currentTimeMillis()
            return map.map { SyncRemoval(it.key, it.value) }
                .filter { now - it.removedAt <= REMOVAL_KEEP_MS }
                .sortedByDescending { it.removedAt }
        }

        fun pickNewer(a: Book, b: Book): Book {
            val (newer, older) = when {
                b.durChapterTime > a.durChapterTime -> b to a
                b.durChapterTime < a.durChapterTime -> a to b
                b.addTime > a.addTime -> b to a
                else -> a to b
            }
            return newer.copy(
                inShelf = true,
                name = newer.name.ifBlank { older.name },
                author = newer.author.ifBlank { older.author },
                origin = newer.origin.ifBlank { older.origin },
                originName = newer.originName.ifBlank { older.originName },
                kind = newer.kind ?: older.kind,
                coverUrl = newer.coverUrl ?: older.coverUrl,
                intro = newer.intro ?: older.intro,
                tocUrl = newer.tocUrl.ifBlank { older.tocUrl },
                latestChapterTitle = newer.latestChapterTitle ?: older.latestChapterTitle,
                wordCount = newer.wordCount ?: older.wordCount,
                score = newer.score ?: older.score,
                totalChapterNum = maxOf(newer.totalChapterNum, older.totalChapterNum),
                addTime = when {
                    newer.addTime == 0L -> older.addTime
                    older.addTime == 0L -> newer.addTime
                    else -> minOf(newer.addTime, older.addTime)
                },
                variable = newer.variable ?: older.variable,
            )
        }

        fun Book.toSync() = SyncBook(
            bookUrl = bookUrl, origin = origin, originName = originName, name = name, author = author,
            kind = kind, coverUrl = coverUrl, intro = intro, tocUrl = tocUrl,
            latestChapterTitle = latestChapterTitle, wordCount = wordCount, score = score, totalChapterNum = totalChapterNum,
            durChapterIndex = durChapterIndex, durChapterPos = durChapterPos,
            durChapterTitle = durChapterTitle, durChapterTime = durChapterTime,
            addTime = addTime, variable = variable,
        )

        fun SyncBook.toBook(existing: Book?): Book {
            val base = existing ?: Book(bookUrl = bookUrl)
            return base.copy(
                bookUrl = bookUrl.ifBlank { base.bookUrl },
                origin = origin.ifBlank { base.origin },
                originName = originName.ifBlank { base.originName },
                name = name.ifBlank { base.name },
                author = author.ifBlank { base.author },
                kind = kind ?: base.kind,
                coverUrl = coverUrl ?: base.coverUrl,
                intro = intro ?: base.intro,
                tocUrl = tocUrl.ifBlank { base.tocUrl },
                latestChapterTitle = latestChapterTitle ?: base.latestChapterTitle,
                wordCount = wordCount ?: base.wordCount,
                score = score ?: base.score,
                totalChapterNum = maxOf(totalChapterNum, base.totalChapterNum),
                durChapterIndex = durChapterIndex,
                durChapterPos = durChapterPos,
                durChapterTitle = durChapterTitle,
                durChapterTime = durChapterTime,
                inShelf = true,
                addTime = if (addTime > 0) addTime else base.addTime,
                variable = variable ?: base.variable,
            )
        }
    }
}
