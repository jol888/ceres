package app.ceres.reader.data.webdav

import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class WebDavException(message: String) : IOException(message)

/** WebDAV client (Basic auth) for Ceres shelf sync: MKCOL, GET/HEAD, PUT, DELETE, MOVE, PROPFIND. */
class WebDavClient(
    baseUrl: String,
    private val username: String,
    private val password: String,
) {
    private val root = normalizeRoot(baseUrl)
    private val auth = Credentials.basic(username, password)
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /**
     * Dedicated client: WebDAV must not follow redirects (MOVE/PUT would break), and blob
     * uploads need far longer than the shared book-source HTTP timeouts (30s).
     */
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(10, TimeUnit.MINUTES)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .build()

    fun ensureDir(relative: String = "") {
        val parts = relative.trim('/').split('/').filter { it.isNotBlank() }
        var path = root
        for (part in parts) {
            path = join(path, part) + "/"
            val code = request("MKCOL", path).use { it.code }
            if (code !in listOf(201, 405, 301, 200, 204)) {
                // 405 = already exists on many servers
                if (code == 401 || code == 403) throw WebDavException("WebDAV 认证失败 ($code)")
                if (code !in 400..499) throw WebDavException("创建目录失败 HTTP $code：$path")
            }
        }
    }

    fun getText(relative: String): String? {
        val url = join(root, relative)
        return request("GET", url).use { resp ->
            when (resp.code) {
                200 -> resp.body.string()
                404 -> null
                401, 403 -> throw WebDavException("WebDAV 认证失败 (${resp.code})")
                else -> throw WebDavException("下载失败 HTTP ${resp.code}：$url")
            }
        }
    }

    fun putText(relative: String, body: String) {
        putBytes(relative, body.toByteArray(Charsets.UTF_8), jsonType)
    }

    fun putBytes(relative: String, body: ByteArray, mediaType: okhttp3.MediaType = "application/octet-stream".toMediaType()) {
        val url = join(root, relative)
        val reqBody = body.toRequestBody(mediaType)
        request("PUT", url, reqBody).use { resp ->
            when (resp.code) {
                in 200..299 -> Unit
                401, 403 -> throw WebDavException("WebDAV 认证失败 (${resp.code})")
                else -> throw WebDavException("上传失败 HTTP ${resp.code}：$url")
            }
        }
    }

    fun getBytes(relative: String): ByteArray? {
        val url = join(root, relative)
        return request("GET", url).use { resp ->
            when (resp.code) {
                200 -> resp.body.bytes()
                404 -> null
                401, 403 -> throw WebDavException("WebDAV 认证失败 (${resp.code})")
                else -> throw WebDavException("下载失败 HTTP ${resp.code}：$url")
            }
        }
    }

    /**
     * Uncompressed byte length via HEAD when possible; otherwise GET.
     * Encoded Content-Length (gzip HEAD often reports the compressed size) is ignored.
     */
    fun probeLength(relative: String): Long? {
        val url = join(root, relative)
        request("HEAD", url).use { resp ->
            when (resp.code) {
                200 -> uncompressedLength(resp)?.let { return it }
                404 -> return null
                401, 403 -> throw WebDavException("WebDAV 认证失败 (${resp.code})")
                else -> Unit // 405/501/etc. → GET fallback
            }
        }
        return request("GET", url).use { resp ->
            when (resp.code) {
                200 -> {
                    val declared = uncompressedLength(resp)
                    if (declared != null) {
                        resp.body.close()
                        declared
                    } else {
                        resp.body.bytes().size.toLong()
                    }
                }
                404 -> null
                401, 403 -> throw WebDavException("WebDAV 认证失败 (${resp.code})")
                else -> throw WebDavException("探测失败 HTTP ${resp.code}：$url")
            }
        }
    }

    private fun uncompressedLength(resp: okhttp3.Response): Long? {
        val encoding = resp.header("Content-Encoding")?.trim().orEmpty()
        if (encoding.isNotEmpty() && !encoding.equals("identity", ignoreCase = true)) return null
        return resp.header("Content-Length")?.toLongOrNull()
    }

    /** HEAD/GET length with short retries — some DAV stacks lag right after PUT. */
    fun probeLengthRetry(relative: String, expect: Long? = null, attempts: Int = 5): Long? {
        var last: Long? = null
        repeat(attempts) { i ->
            last = runCatching { probeLength(relative) }.getOrNull()
            if (last != null && (expect == null || last == expect)) return last
            if (i < attempts - 1) Thread.sleep(250L * (i + 1))
        }
        return last
    }

    /** MOVE [from] → [to]. Destination is an absolute URI (RFC 4918). */
    fun move(from: String, to: String, overwrite: Boolean = true) {
        val fromUrl = join(root, from)
        val toUrl = join(root, to)
        request(
            "MOVE",
            fromUrl,
            headers = mapOf(
                "Destination" to toUrl,
                "Overwrite" to if (overwrite) "T" else "F",
            ),
        ).use { resp ->
            when (resp.code) {
                201, 204, 207 -> Unit
                401, 403 -> throw WebDavException("WebDAV 认证失败 (${resp.code})")
                409 -> throw WebDavException("移动冲突 HTTP 409：$from → $to")
                412 -> throw WebDavException("目标已存在且禁止覆盖：$to")
                else -> throw WebDavException("移动失败 HTTP ${resp.code}：$from → $to")
            }
        }
    }

    fun delete(relative: String) {
        val url = join(root, relative)
        request("DELETE", url).use { resp ->
            when (resp.code) {
                in 200..299, 404 -> Unit
                401, 403 -> throw WebDavException("WebDAV 认证失败 (${resp.code})")
                else -> throw WebDavException("删除失败 HTTP ${resp.code}：$url")
            }
        }
    }

    fun exists(relative: String): Boolean = probeLength(relative) != null

    fun test(): String {
        ensureDir("")
        request("PROPFIND", root, depth = 0).use { resp ->
            when (resp.code) {
                in 200..299, 207 -> return root
                401, 403 -> throw WebDavException("WebDAV 认证失败 (${resp.code})")
                404, 405, 501 -> {
                    // Some providers reject PROPFIND on root but accept MKCOL/PUT.
                    ensureDir("ceres")
                    return root
                }
                else -> throw WebDavException("连接失败 HTTP ${resp.code}：$root")
            }
        }
    }

    private fun request(
        method: String,
        url: String,
        body: okhttp3.RequestBody? = null,
        depth: Int? = null,
        headers: Map<String, String> = emptyMap(),
    ) = http.newCall(
        Request.Builder()
            .url(url)
            .method(method, body)
            .header("Authorization", auth)
            // OkHttp adds Accept-Encoding: gzip by default. Cloudreve/nginx then gzip HEAD
            // and report Content-Length of the compressed empty body (often 23).
            .header("Accept-Encoding", "identity")
            .apply {
                if (depth != null) header("Depth", depth.toString())
                headers.forEach { (k, v) -> header(k, v) }
            }
            .build(),
    ).execute()

    companion object {
        fun normalizeRoot(url: String): String {
            var u = url.trim()
            if (u.isEmpty()) throw WebDavException("WebDAV 地址为空")
            if (!u.startsWith("http://") && !u.startsWith("https://")) {
                u = "https://$u"
            }
            return if (u.endsWith("/")) u else "$u/"
        }

        fun join(root: String, relative: String): String {
            val r = root.trimEnd('/') + "/"
            val rel = relative.trimStart('/')
            return r + rel
        }
    }
}
