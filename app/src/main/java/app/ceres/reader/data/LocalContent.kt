package app.ceres.reader.data

import app.ceres.reader.library.LocalSpan
import java.io.ByteArrayOutputStream

/** The immutable reading file: one UTF-8 blob, chapters addressed by byte ranges. */
object LocalContent {
    data class Written(val bytes: ByteArray, val spans: List<LocalSpan>)

    fun write(chapters: List<Pair<String, List<String>>>): Written {
        val out = ByteArrayOutputStream()
        val spans = ArrayList<LocalSpan>(chapters.size)
        var pos = 0L
        chapters.forEachIndexed { i, (title, paragraphs) ->
            val bytes = paragraphs.joinToString("\n").toByteArray()
            out.write(bytes)
            spans += LocalSpan(i, title, pos, bytes.size)
            pos += bytes.size
        }
        return Written(out.toByteArray(), spans)
    }
}

fun localBookId(hash: String) = "local:$hash"

fun localHashOf(bookUrl: String): String? {
    if (!bookUrl.startsWith("local:")) return null
    val rest = bookUrl.removePrefix("local:")
    if (rest.startsWith("/")) return null
    return rest.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
}
