package wattsync.core.webdav

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpMethod
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import wattsync.core.net.Failure
import wattsync.core.net.RetryPolicy
import wattsync.core.net.RetryableHttpFailure
import wattsync.core.net.isRetryable
import wattsync.core.net.parseRetryAfter
import wattsync.core.net.retrying
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.ValidationException
import kotlin.io.encoding.Base64

class WebDavBackend(
    private val client: HttpClient,
    baseUrl: String,
    private val username: String? = null,
    private val password: String? = null,
    private val allowInsecureConnection: Boolean = false,
    private val retry: RetryPolicy = RetryPolicy(),
    private val retrySleep: (suspend (Long) -> Unit)? = null,
    private val wallClockMillis: (() -> Long)? = null,
) : Backend {

    private val rootUrl = baseUrl.trimEnd('/')
    private val secure: Boolean = rootUrl.startsWith("https://")

    init {
        require(rootUrl.startsWith("https://") || rootUrl.startsWith("http://")) {
            "WebDAV URL must be an http:// or https:// URL"
        }
        if (!secure && username != null && !allowInsecureConnection) {
            throw ValidationException(
                "refusing to send WebDAV credentials over plain HTTP; use https:// or enable the explicit " +
                    "insecure-connection option for this pair",
            )
        }
    }

    private val rootPath: String = run {
        val afterScheme = rootUrl.substringAfter("://")
        val path = afterScheme.substringAfter('/', "")
        if (path.isEmpty()) "/" else "/" + path.trimEnd('/')
    }

    override suspend fun list(path: String): List<FileEntry> {
        val normalized = Paths.normalize(path)
        val out = mutableListOf<FileEntry>()
        collect(normalized, out, mutableSetOf())
        return out
    }

    private suspend fun collect(dir: String, out: MutableList<FileEntry>, visited: MutableSet<String>) {
        if (!visited.add(dir)) return
        val entries = propfind(dir, depth = 1)
        if (entries.any { relativePath(it.href) == dir && !it.isCollection }) {
            throw BackendException("not a directory: $dir")
        }
        for (entry in entries) {
            val rel = relativePath(entry.href) ?: continue
            if (rel.isEmpty() || rel == dir) continue
            if (dir.isNotEmpty() && !rel.startsWith("$dir/")) continue
            out.add(FileEntry(rel, entry.isCollection, entry.contentLength, entry.modifiedAtEpochMillis, entry.etag))
            if (entry.isCollection) {
                collect(rel, out, visited)
            }
        }
    }

    override suspend fun metadata(path: String): FileMetadata {
        val normalized = Paths.normalize(path)
        val entries = propfind(normalized, depth = 0)
        val entry = entries.firstOrNull { relativePath(it.href) == normalized }
            ?: entries.singleOrNull()
            ?: throw BackendException("PROPFIND $normalized returned an unexpected entry set")
        return FileMetadata(entry.contentLength ?: 0, entry.modifiedAtEpochMillis, entry.etag, entry.isCollection)
    }

    override suspend fun read(path: String): ByteArray {
        val normalized = Paths.normalize(path)
        val response = send(normalized, HttpMethod.Get, "GET $normalized")
        requireSuccess(response.status.value, "GET $normalized")
        return response.body()
    }

    override suspend fun write(path: String, content: ByteArray) {
        val normalized = Paths.normalize(path)
        val parent = Paths.parent(normalized)
        if (parent.isNotEmpty()) {
            createDirectory(parent)
        }
        val response = send(normalized, HttpMethod.Put, "PUT $normalized") { setBody(content) }
        requireSuccess(response.status.value, "PUT $normalized")
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val normalized = Paths.normalize(path)
        if (!recursive) refuseNonEmptyCollection(normalized)
        val response = send(normalized, HttpMethod.Delete, "DELETE $normalized")
        val status = response.status.value
        if (status == 404) return
        requireSuccess(status, "DELETE $normalized")
    }

    /**
     * DELETE on a collection removes it and everything inside, whatever the caller asked for, so the
     * `recursive = false` case cannot be left to the server: the guard has to happen before the
     * request. A path that does not exist needs no guard (the DELETE is a no-op), and a listing that
     * fails for any other reason propagates rather than being read as "empty".
     */
    private suspend fun refuseNonEmptyCollection(normalized: String) {
        if (normalized.isEmpty()) return
        val self = try {
            metadata(normalized)
        } catch (notFound: NotFoundException) {
            return
        }
        if (!self.isDirectory) return
        val children = propfind(normalized, depth = 1).filter { entry ->
            val relative = relativePath(entry.href)
            relative != null && relative != normalized
        }
        if (children.isNotEmpty()) {
            throw BackendException(
                "refusing to delete the non-empty directory $normalized without recursive: " +
                    "WebDAV removes the whole collection",
            )
        }
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val src = Paths.normalize(sourcePath)
        val dst = Paths.normalize(targetPath)
        val parent = Paths.parent(dst)
        if (parent.isNotEmpty()) {
            createDirectory(parent)
        }
        val response = send(src, HttpMethod.parse("MOVE"), "MOVE $src -> $dst") {
            header("Destination", urlFor(dst))
            header("Overwrite", "T")
        }
        requireSuccess(response.status.value, "MOVE $src -> $dst")
    }

    override suspend fun createDirectory(path: String) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return
        val current = StringBuilder()
        for (segment in normalized.split('/')) {
            if (current.isNotEmpty()) current.append('/')
            current.append(segment)
            val response = send(
                current.toString(),
                HttpMethod.parse("MKCOL"),
                "MKCOL $current",
            )
            val status = response.status.value
            if (status !in 200..299 && status != 405) {
                throw BackendException("MKCOL $current failed: HTTP $status")
            }
        }
    }

    private suspend fun propfind(path: String, depth: Int): List<DavEntry> {
        val response = send(path, HttpMethod.parse("PROPFIND"), "PROPFIND $path") {
            header("Depth", depth.toString())
            header("Content-Type", "application/xml; charset=\"utf-8\"")
            setBody(PROPFIND_BODY)
        }
        val status = response.status.value
        if (status == 404) throw NotFoundException("not found: $path")
        if (status !in 200..299) throw BackendException("PROPFIND $path failed: HTTP $status")
        val text = response.body<String>()
        return DavParser.parseMultistatus(text)
    }

    /**
     * One request under the retry policy.
     *
     * A status the policy calls transient — 408, 425, 429, 500, 502, 503, 504 — is thrown as a
     * [RetryableHttpFailure] carrying any `Retry-After`, so the wait comes from the server's own answer where
     * it gives one and from the backoff where it does not. Anything else is returned as-is and refused by the
     * caller, because a 403 or a 404 is an answer about the request and repeating it only spends quota: this
     * is the Nextcloud-behind-a-proxy case, where a 429 or a 503 used to fail the whole run.
     *
     * Every method here is safe to repeat: PROPFIND and GET read, PUT replaces, DELETE and MKCOL answer the
     * same thing the second time, and MOVE overwrites a destination that already exists. When the attempts run
     * out the failure is reported as a [BackendException], because that is what a caller's `catch` expects —
     * a transient status that never cleared is a failed operation, not a different kind of thing.
     */
    private suspend fun send(
        path: String,
        method: HttpMethod,
        operation: String,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse =
        try {
            withRetries {
                val response = client.request(urlFor(path)) {
                    this.method = method
                    applyAuth()
                    configure()
                }
                val status = response.status.value
                if (Failure.Status(status).isRetryable()) {
                    throw RetryableHttpFailure(
                        code = status,
                        retryAfter = retryAfterOf(response),
                        message = "$operation failed: HTTP $status",
                    )
                }
                response
            }
        } catch (exhausted: RetryableHttpFailure) {
            throw BackendException(exhausted.message ?: "$operation failed", exhausted)
        }

    /**
     * [retrying], with the caller's own sleep when it supplied one.
     *
     * The two shapes exist so that waiting stays the policy's business: this file never names a `delay`, and a
     * test that injects a sleep can drive a backoff of minutes in microseconds.
     */
    private suspend fun <T> withRetries(block: suspend () -> T): T =
        if (retrySleep == null) retrying(policy = retry) { block() }
        else retrying(policy = retry, sleep = retrySleep) { block() }

    /**
     * The wait the server asked for, in either form it may ask.
     *
     * Delta-seconds needs nothing but the number. The date form is an instant, so turning it into a wait needs
     * a wall clock and `core` has no calendar: a caller that supplies [wallClockMillis] gets the date honoured,
     * and one that does not falls back to the policy's own backoff rather than inventing a wait.
     */
    private fun retryAfterOf(response: HttpResponse): Duration? {
        val raw = response.headers["Retry-After"] ?: return null
        raw.toLongOrNull()?.let { seconds -> return if (seconds >= 0) seconds.seconds else null }
        val now = wallClockMillis?.invoke() ?: return null
        return parseRetryAfter(raw, now)
    }

    private fun requireSuccess(status: Int, operation: String) {
        if (status == 404) throw NotFoundException("$operation: HTTP 404")
        if (status !in 200..299) throw BackendException("$operation failed: HTTP $status")
    }

    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private fun HttpRequestBuilder.applyAuth() {
        if (username != null) {
            val token = "$username:${password ?: ""}".encodeToByteArray()
            header("Authorization", "Basic " + Base64.Default.encode(token))
        }
    }

    private fun urlFor(path: String): String {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return rootUrl
        val encoded = normalized.split('/').joinToString("/") { Paths.percentEncodeSegment(it) }
        return "$rootUrl/$encoded"
    }

    private fun relativePath(href: String): String? {
        val rawPath = if (href.startsWith("http://") || href.startsWith("https://")) {
            val afterScheme = href.substringAfter("://")
            "/" + afterScheme.substringAfter('/', "")
        } else {
            href
        }
        val decoded = Paths.percentDecode(rawPath)
        val root = Paths.percentDecode(rootPath).trimEnd('/')
        return when {
            root.isEmpty() -> {
                val rel = decoded.removePrefix("/")
                if (rel.isEmpty()) "" else Paths.normalize(rel)
            }
            decoded == root -> ""
            decoded.startsWith("$root/") -> Paths.normalize(decoded.removePrefix("$root/"))
            else -> null
        }
    }

    companion object {
        private val PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8"?>""" +
                """<propfind xmlns="DAV:"><prop><getetag/><getlastmodified/><getcontentlength/><resourcetype/><displayname/></prop></propfind>"""

        fun parseLastModified(value: String?): Long? {
            if (value.isNullOrBlank()) return null
            return try {
                Instant.parse(value.trim()).toEpochMilliseconds()
            } catch (e: Exception) {
                null
            }
        }
    }
}

fun DavEntry.toFileEntry(path: String): FileEntry = FileEntry(
    path,
    isCollection,
    contentLength,
    modifiedAtEpochMillis,
    etag,
)
