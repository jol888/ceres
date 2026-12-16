package app.ceres.reader.data

import app.ceres.reader.util.sha256
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Parses a fat EPUB twice and checks the reading file, its hash, and chapter ranges. */
class EpubStressTest {
    @Test
    fun parseHashAndRangesStayStable() {
        val chapters = if (System.getenv("CERES_BENCH") == "1") 2000 else 400
        val bytes = epub(chapters)
        println("[epub] zip ${bytes.size / 1024} KB, $chapters chapters")
        val first = timed("parse") { LocalImporter.parseEpub(bytes, "压测.epub") }
        val second = timed("parse again") { LocalImporter.parseEpub(bytes, "压测.epub") }
        assertEquals(chapters, first.chapters.size)
        assertEquals(first.chapters.map { it.first }, second.chapters.map { it.first })
        assertEquals("压测", first.title)
        assertEquals("测试", first.author)
        val written = timed("content") { LocalContent.write(first.chapters) }
        val again = LocalContent.write(second.chapters)
        assertEquals(sha256(written.bytes), sha256(again.bytes))
        var cursor = 0L
        written.spans.forEach { span ->
            assertEquals(cursor, span.start)
            assertTrue(span.length > 0)
            cursor += span.length
        }
        assertEquals(written.bytes.size.toLong(), cursor)
        println("[epub] content ${written.bytes.size / 1024} KB sha256 ${sha256(written.bytes).take(12)}")
    }

    private fun epub(chapters: Int): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            put(
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>""",
            )
            val manifest = StringBuilder()
            val spine = StringBuilder()
            repeat(chapters) { i ->
                manifest.append("""<item id="c$i" href="c$i.xhtml" media-type="application/xhtml+xml"/>""")
                spine.append("""<itemref idref="c$i"/>""")
            }
            put(
                "OEBPS/content.opf",
                """<?xml version="1.0" encoding="UTF-8"?>
                <package version="3.0" xmlns="http://www.idpf.org/2007/opf" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>压测</dc:title><dc:creator>测试</dc:creator>
                  </metadata>
                  <manifest>$manifest</manifest>
                  <spine>$spine</spine>
                </package>""",
            )
            val para = "　　这是压测用的一段正文，用来确认解析、拼装和哈希都稳定。"
            repeat(chapters) { i ->
                val body = buildString {
                    append("<h1>第${i + 1}章 标题$i</h1>")
                    repeat(12) { append("<p>$para$it</p>") }
                }
                put(
                    "OEBPS/c$i.xhtml",
                    """<?xml version="1.0" encoding="UTF-8"?>
                    <html xmlns="http://www.w3.org/1999/xhtml"><head><title>第${i + 1}章</title></head><body>$body</body></html>""",
                )
            }
        }
        return out.toByteArray()
    }

    private inline fun <T> timed(label: String, block: () -> T): T {
        val start = System.nanoTime()
        val value = block()
        println("[epub] %-12s %6.0f ms".format(label, (System.nanoTime() - start) / 1e6))
        return value
    }
}
