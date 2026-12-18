package app.ceres.reader.data.webdav

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class WebDavClientProbeTest {
    private val server = MockWebServer()
    private val payload = ByteArray(2652084) { i -> (i * 17).toByte() }

    @Before
    fun setUp() {
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun client() = WebDavClient(server.url("/dav").toString(), "u", "p")

    @Test
    fun probeLengthIgnoresGzipHeadContentLengthWhenIdentityRequested() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val identity = request.headers["Accept-Encoding"]?.contains("identity") == true
                if (request.method == "HEAD") {
                    return if (identity) {
                        MockResponse.Builder()
                            .code(200)
                            .addHeader("Content-Length", payload.size.toString())
                            .build()
                    } else {
                        MockResponse.Builder()
                            .code(200)
                            .addHeader("Content-Encoding", "gzip")
                            .addHeader("Content-Length", "23")
                            .build()
                    }
                }
                return MockResponse.Builder().code(200).body(Buffer().write(payload)).build()
            }
        }
        assertEquals(payload.size.toLong(), client().probeLength("ceres/blobs/x"))
    }

    @Test
    fun probeLengthFallsBackToGetWhenHeadStaysGzipEncoded() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "HEAD") {
                    return MockResponse.Builder()
                        .code(200)
                        .addHeader("Content-Encoding", "gzip")
                        .addHeader("Content-Length", "23")
                        .build()
                }
                return MockResponse.Builder().code(200).body(Buffer().write(payload)).build()
            }
        }
        assertEquals(payload.size.toLong(), client().probeLength("ceres/blobs/x"))
    }

    @Test
    fun probeLengthMissingFileIsNull() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse.Builder().code(404).body("Not Found").build()
            }
        }
        assertNull(client().probeLength("ceres/blobs/missing"))
    }
}
