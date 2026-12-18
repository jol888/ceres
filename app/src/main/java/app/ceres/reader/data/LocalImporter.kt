package app.ceres.reader.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.ceres.reader.data.model.Book
import app.ceres.reader.data.model.BookChapter
import app.ceres.reader.data.model.LOCAL_ORIGIN
import app.ceres.reader.library.BookCard
import app.ceres.reader.library.LibraryStore
import app.ceres.reader.library.LocalSpan
import app.ceres.reader.library.Op
import app.ceres.reader.library.Ops
import app.ceres.reader.library.toCard
import app.ceres.reader.util.htmlToParagraphs
import app.ceres.reader.util.sha256
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream

class LocalImporter(
    private val context: Context,
    private val books: BookRepository,
    private val db: AppDatabase,
    private val library: LibraryStore,
) {

    data class Parsed(val title: String, val author: String, val chapters: List<Pair<String, List<String>>>)

    suspend fun import(uri: Uri): Book = withContext(Dispatchers.IO) {
        val name = displayName(uri)
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("无法读取文件")
        val now = System.currentTimeMillis()
        if (name.endsWith(".epub", true)) {
            val parsed = parseEpub(bytes, name)
            require(parsed.chapters.isNotEmpty()) { "没有解析到内容" }
            val written = LocalContent.write(parsed.chapters)
            return@withContext introduce(written.bytes, written.spans, parsed.title, parsed.author, now)
        }
        val indexed = indexTxt(bytes, name, null)
        require(indexed.spans.isNotEmpty()) { "没有解析到内容" }
        introduce(indexed.bytes, indexed.spans, indexed.title, "", now)
    }

    /**
     * Re-cut chapters of an existing local TXT using [pattern] (blank = built-in).
     * Does not change the content file or its hash — only the chapter table and a per-book variable.
     * In-library books emit a META op so the other device gets the same table after sync.
     */
    suspend fun resplit(bookUrl: String, pattern: String): Book = withContext(Dispatchers.IO) {
        val book = books.get(bookUrl) ?: error("书不存在")
        require(book.isLocal) { "只有本地书可以重切章节" }
        val hash = localHashOf(bookUrl) ?: error("本地书身份无效")
        val file = library.contentFileForHash(hash)
        require(file.isFile) { "正文文件不存在" }
        val indexed = indexTxt(file.readBytes(), "${book.name}.txt", pattern)
        require(indexed.spans.isNotEmpty()) { "没有解析到章节" }
        val rows = indexed.spans.map {
            BookChapter(
                bookUrl = bookUrl,
                index = it.index,
                url = "local:${it.start}+${it.length}",
                title = it.title,
            )
        }
        val trimmed = pattern.trim()
        book.putVariable(VAR_TXT_CHAPTER_REGEX, trimmed.ifEmpty { null })
        book.totalChapterNum = rows.size
        book.latestChapterTitle = rows.lastOrNull()?.title
        book.durChapterIndex = book.durChapterIndex.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
        if (book.inShelf) {
            val conflict = library.append(
                Op(
                    time = System.currentTimeMillis(),
                    type = Ops.META,
                    bookId = bookUrl,
                    card = book.toCard(),
                    variable = book.variable,
                    chapters = indexed.spans,
                ),
            )
            if (conflict != null) error(conflict.reason)
            return@withContext books.get(bookUrl) ?: book
        }
        db.chapterDao().replace(bookUrl, rows)
        books.save(book)
        book
    }

    private suspend fun introduce(
        fileBytes: ByteArray,
        spans: List<LocalSpan>,
        title: String,
        author: String,
        now: Long,
    ): Book {
        val hash = sha256(fileBytes)
        val id = localBookId(hash)
        library.contentFileForHash(hash).apply {
            parentFile?.mkdirs()
            writeBytes(fileBytes)
        }
        val chapterRows = spans.map {
            BookChapter(
                bookUrl = id,
                index = it.index,
                url = "local:${it.start}+${it.length}",
                title = it.title,
            )
        }
        db.chapterDao().replace(id, chapterRows)
        val card = BookCard(
            id = id,
            origin = LOCAL_ORIGIN,
            originName = "本地",
            name = title,
            author = author,
            totalChapterNum = spans.size,
            latestChapterTitle = spans.last().title,
            addTime = now,
        )
        val conflict = library.append(
            Op(time = now, type = Ops.INTRODUCE, card = card, chapters = spans),
        )
        if (conflict != null) error(conflict.reason)
        return books.get(id) ?: Book(
            bookUrl = id,
            origin = LOCAL_ORIGIN,
            originName = "本地",
            name = title,
            author = author,
            inShelf = true,
            onDesk = true,
            deskEnteredAt = now,
            totalChapterNum = spans.size,
            latestChapterTitle = spans.last().title,
            addTime = now,
        )
    }

    private fun displayName(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return uri.lastPathSegment ?: "未命名"
    }

    companion object {
        const val VAR_TXT_CHAPTER_REGEX = "txtChapterRegex"

        /** Built-in heading pattern used when the setting is blank. */
        const val DEFAULT_CHAPTER_REGEX =
            "((第[0-9零〇一二两三四五六七八九十百千万]+[章节回卷集部篇])|序章|序言|楔子|引子|番外|尾声|后记|Chapter\\s*\\d+).{0,40}"

        private val CHAPTER = Regex(DEFAULT_CHAPTER_REGEX)
        private const val MAX_HEADING = 60
        private const val CHUNK_CHARS = 6000

        data class IndexedTxt(val title: String, val bytes: ByteArray, val spans: List<LocalSpan>)

        fun decodeText(bytes: ByteArray): String {
            val utf8 = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val text = try {
                utf8.decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                String(bytes, Charset.forName("GB18030"))
            }
            return text.removePrefix("\uFEFF")
        }

        /** Compiles [pattern]; blank or invalid falls back to the built-in regex. */
        fun chapterRegex(pattern: String?): Regex {
            val raw = pattern?.trim().orEmpty()
            if (raw.isEmpty()) return CHAPTER
            return runCatching { Regex(raw) }.getOrDefault(CHAPTER)
        }

        fun isValidChapterRegex(pattern: String): Boolean {
            val raw = pattern.trim()
            if (raw.isEmpty()) return true
            return runCatching { Regex(raw); true }.getOrDefault(false)
        }

        private fun blank(c: Char) = c.isWhitespace() || c == '\u3000' || c == '\u00A0'

        /**
         * One continuous UTF-8 text file (decoded original). Chapters are byte ranges only —
         * the file is never reassembled from chapter bodies.
         */
        fun indexTxt(bytes: ByteArray, fileName: String, chapterPattern: String? = null): IndexedTxt {
            var text = decodeText(bytes)
            // One continuous file: normalize newlines, do not reassemble from chapter bodies.
            text = text.replace("\r\n", "\n").replace('\r', '\n')
            val title = fileName.substringBeforeLast('.').substringBefore("作者").trim('《', '》', ' ')
            val fileBytes = text.toByteArray(Charsets.UTF_8)
            val spans = splitTxtSpans(text, fileBytes, chapterPattern)
            return IndexedTxt(title.ifBlank { "未命名" }, fileBytes, spans)
        }

        /** Test helper: chapter titles and paragraph lists derived from [indexTxt] ranges. */
        fun parseTxt(bytes: ByteArray, fileName: String, chapterPattern: String? = null): Parsed {
            val indexed = indexTxt(bytes, fileName, chapterPattern)
            val chapters = indexed.spans.map { sp ->
                val body = String(indexed.bytes, sp.start.toInt(), sp.length, Charsets.UTF_8)
                sp.title to body.split('\n').filter { it.isNotEmpty() }
            }
            return Parsed(indexed.title, "", chapters)
        }

        private fun splitTxtSpans(text: String, fileBytes: ByteArray, chapterPattern: String?): List<LocalSpan> {
            val heading = chapterRegex(chapterPattern)
            data class Seg(val title: String?, val bodyStart: Int, val bodyEnd: Int)
            val segs = ArrayList<Seg>()
            var sectionTitle: String? = null
            var bodyStart = 0
            var headings = 0
            var i = 0
            val n = text.length
            while (i < n) {
                var j = text.indexOf('\n', i)
                if (j < 0) j = n
                var s = i
                var e = j
                while (s < e && blank(text[s])) s++
                while (e > s && blank(text[e - 1])) e--
                if (e > s) {
                    val line = text.substring(s, e)
                    if (e - s <= MAX_HEADING && heading.matches(line)) {
                        segs += Seg(sectionTitle, bodyStart, i)
                        headings++
                        sectionTitle = line
                        bodyStart = if (j < n) j + 1 else n
                    }
                }
                i = j + 1
            }
            segs += Seg(sectionTitle, bodyStart, n)

            val charToByte = charToByteOffsets(text, fileBytes)
            fun spanOf(index: Int, title: String, from: Int, to: Int): LocalSpan {
                val a = from.coerceIn(0, n)
                val b = to.coerceIn(a, n)
                val start = charToByte[a].toLong()
                val length = charToByte[b] - charToByte[a]
                return LocalSpan(index, title, start, length)
            }

            val raw = ArrayList<LocalSpan>()
            if (headings >= 2) {
                segs.forEach { seg ->
                    val chTitle = seg.title ?: "前言"
                    if (seg.title == null && seg.bodyStart >= seg.bodyEnd) return@forEach
                    raw += spanOf(raw.size, chTitle, seg.bodyStart, seg.bodyEnd)
                }
            } else {
                var start = 0
                while (start < n) {
                    var end = minOf(start + CHUNK_CHARS, n)
                    if (end < n) {
                        val nl = text.lastIndexOf('\n', end - 1)
                        if (nl >= start) end = nl + 1
                    }
                    raw += spanOf(raw.size, "第 ${raw.size + 1} 部分", start, end)
                    start = end
                }
            }
            val kept = raw.filter { it.length > 0 || raw.size == 1 }
            return kept.mapIndexed { i, sp -> sp.copy(index = i) }
        }

        /** Byte offset in [fileBytes] for each character index in [text] (same UTF-8 encoding). */
        private fun charToByteOffsets(text: String, fileBytes: ByteArray): IntArray {
            val out = IntArray(text.length + 1)
            var bi = 0
            var ci = 0
            while (ci < text.length) {
                out[ci] = bi
                val cp = text.codePointAt(ci)
                val nChars = Character.charCount(cp)
                val nBytes = when {
                    cp <= 0x7F -> 1
                    cp <= 0x7FF -> 2
                    cp <= 0xFFFF -> 3
                    else -> 4
                }
                for (k in 1 until nChars) {
                    if (ci + k < out.size) out[ci + k] = bi
                }
                bi += nBytes
                ci += nChars
            }
            out[text.length] = bi
            require(bi == fileBytes.size) { "UTF-8 offset map mismatch: $bi != ${fileBytes.size}" }
            return out
        }

        private val EPUB_TEXT = Regex("(?i)\\.(x?html?|opf|ncx|xml)$")

        fun parseEpub(bytes: ByteArray, fileName: String): Parsed {
            val files = HashMap<String, ByteArray>()
            ZipInputStream(bytes.inputStream()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    if (!e.isDirectory && EPUB_TEXT.containsMatchIn(e.name)) files[e.name] = zip.readBytes()
                }
            }
            val container = files["META-INF/container.xml"]?.let { String(it) } ?: error("不是有效的 EPUB")
            val opfPath = Jsoup.parse(container, "", Parser.xmlParser()).selectFirst("rootfile")?.attr("full-path")
                ?: error("EPUB 缺少 OPF")
            val opfDir = opfPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
            val opf = Jsoup.parse(String(files[opfPath] ?: error("EPUB 缺少 OPF")), "", Parser.xmlParser())
            val title = opf.selectFirst("metadata > dc|title, title")?.text()?.takeIf { it.isNotBlank() }
                ?: fileName.substringBeforeLast('.')
            val author = opf.selectFirst("metadata > dc|creator, creator")?.text().orEmpty()
            val manifest = opf.select("manifest > item").associate { it.attr("id") to it }
            val tocTitles = HashMap<String, String>()
            manifest.values.firstOrNull { it.attr("properties").contains("nav") }?.let { nav ->
                val path = resolve(opfDir, nav.attr("href"))
                val navDir = path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
                files[path]?.let { Jsoup.parse(String(it)) }?.select("nav a[href]")?.forEach { a ->
                    tocTitles.putIfAbsent(resolve(navDir, a.attr("href").substringBefore('#')), a.text().trim())
                }
            }
            val ncxId = opf.selectFirst("spine")?.attr("toc").orEmpty()
            manifest[ncxId]?.let { ncx ->
                val path = resolve(opfDir, ncx.attr("href"))
                val ncxDir = path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
                files[path]?.let { Jsoup.parse(String(it), "", Parser.xmlParser()) }?.select("navPoint")?.forEach { np ->
                    val src = np.selectFirst("content")?.attr("src")?.substringBefore('#') ?: return@forEach
                    val label = np.selectFirst("navLabel text")?.text()?.trim().orEmpty()
                    if (label.isNotEmpty()) tocTitles.putIfAbsent(resolve(ncxDir, src), label)
                }
            }
            val chapters = ArrayList<Pair<String, List<String>>>()
            opf.select("spine > itemref").forEach { ref ->
                val item = manifest[ref.attr("idref")] ?: return@forEach
                val path = resolve(opfDir, item.attr("href"))
                val html = files[path]?.let { decodeText(it) } ?: return@forEach
                val doc = Jsoup.parse(html)
                val paras = htmlToParagraphs(doc.body()?.html().orEmpty())
                if (paras.isEmpty()) return@forEach
                val heading = doc.selectFirst("h1, h2, h3")?.text()?.trim()
                val chTitle = tocTitles[path] ?: heading ?: doc.title().takeIf { it.isNotBlank() }
                    ?: "第 ${chapters.size + 1} 节"
                val body = if (paras.first() == chTitle) paras.drop(1) else paras
                chapters.add(chTitle to body)
            }
            return Parsed(title, author, chapters)
        }

        private fun resolve(dir: String, href: String): String {
            val decoded = java.net.URLDecoder.decode(href, "UTF-8")
            val parts = ArrayList<String>()
            (dir + decoded).split('/').forEach { p ->
                when (p) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                    else -> parts.add(p)
                }
            }
            return parts.joinToString("/")
        }
    }
}
