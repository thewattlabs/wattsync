package wattsync.core.webdav

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.copyTo
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.BackendInputStream
import wattsync.core.spi.BackendOutputStream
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
) : Backend {

    private val rootUrl = baseUrl.trimEnd('/')
    private val uploads = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
        for (entry in propfind(dir, depth = 1)) {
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
        val response = client.request(urlFor(normalized)) {
            method = HttpMethod.Get
            applyAuth()
        }
        requireSuccess(response.status.value, "GET $normalized")
        return response.body()
    }

    override suspend fun write(path: String, content: ByteArray) {
        val normalized = Paths.normalize(path)
        val parent = Paths.parent(normalized)
        if (parent.isNotEmpty()) {
            createDirectory(parent)
        }
        val response = client.request(urlFor(normalized)) {
            method = HttpMethod.Put
            applyAuth()
            setBody(content)
        }
        requireSuccess(response.status.value, "PUT $normalized")
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val normalized = Paths.normalize(path)
        val response = client.request(urlFor(normalized)) {
            method = HttpMethod.Delete
            applyAuth()
        }
        val status = response.status.value
        if (status == 404) return
        requireSuccess(status, "DELETE $normalized")
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val src = Paths.normalize(sourcePath)
        val dst = Paths.normalize(targetPath)
        val parent = Paths.parent(dst)
        if (parent.isNotEmpty()) {
            createDirectory(parent)
        }
        val response = client.request(urlFor(src)) {
            method = HttpMethod.parse("MOVE")
            applyAuth()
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
            val response = client.request(urlFor(current.toString())) {
                method = HttpMethod.parse("MKCOL")
                applyAuth()
            }
            val status = response.status.value
            if (status !in 200..299 && status != 405) {
                throw BackendException("MKCOL $current failed: HTTP $status")
            }
        }
    }

    override suspend fun openOutputStream(path: String, sizeBytes: Long?): BackendOutputStream {
        val normalized = Paths.normalize(path)
        val parent = Paths.parent(normalized)
        if (parent.isNotEmpty()) {
            createDirectory(parent)
        }
        val body = StreamingPutBody(sizeBytes)
        val outcome = CompletableDeferred<Int>()
        uploads.launch {
            try {
                val response = client.request(urlFor(normalized)) {
                    method = HttpMethod.Put
                    applyAuth()
                    setBody(body)
                }
                outcome.complete(response.status.value)
            } catch (e: Throwable) {
                outcome.completeExceptionally(e)
            } finally {
                body.sink.cancel(CancellationException("PUT $normalized is finished"))
            }
        }
        return object : BackendOutputStream {
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                try {
                    body.sink.writeFully(buffer, offset, offset + length)
                } catch (e: CancellationException) {
                    if (currentCoroutineContext().isActive) {
                        throw BackendException("PUT $normalized stopped accepting the body", e)
                    }
                    throw e
                }
            }

            override suspend fun close() {
                try {
                    body.sink.flush()
                } catch (_: Exception) {
                }
                try {
                    body.sink.close()
                } catch (_: Exception) {
                }
                val status = withContext(Dispatchers.IO) {
                    withTimeoutOrNull(UPLOAD_COMPLETION_TIMEOUT_MILLIS) { outcome.await() }
                } ?: throw BackendException("PUT $normalized did not complete; the transfer was abandoned")
                requireSuccess(status, "PUT $normalized")
            }
        }
    }

    override suspend fun openInputStream(path: String): BackendInputStream {
        val normalized = Paths.normalize(path)
        val response = client.request(urlFor(normalized)) {
            method = HttpMethod.Get
            applyAuth()
        }
        requireSuccess(response.status.value, "GET $normalized")
        return KtorChannelInputStream(response.bodyAsChannel())
    }

    private suspend fun propfind(path: String, depth: Int): List<DavEntry> {
        val response = client.request(urlFor(path)) {
            method = HttpMethod.parse("PROPFIND")
            applyAuth()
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

        private const val UPLOAD_COMPLETION_TIMEOUT_MILLIS = 30 * 60 * 1000L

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

private class KtorChannelInputStream(private val channel: ByteReadChannel) : BackendInputStream {
    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (channel.isClosedForRead) return -1
        val read = channel.readAvailable(buffer, offset, length)
        if (read <= 0 && channel.isClosedForRead) return -1
        return read
    }

    override suspend fun close() {
        channel.cancel(null)
    }
}

private class StreamingPutBody(private val length: Long?) : OutgoingContent.WriteChannelContent() {
    val sink = ByteChannel(autoFlush = true)

    override val contentType: ContentType = ContentType.Application.OctetStream

    override val contentLength: Long? get() = length

    override suspend fun writeTo(channel: ByteWriteChannel) {
        sink.copyTo(channel)
    }
}
