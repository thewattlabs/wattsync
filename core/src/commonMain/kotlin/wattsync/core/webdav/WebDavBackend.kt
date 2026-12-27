package wattsync.core.webdav

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import wattsync.core.net.Failure
import wattsync.core.net.FailureClassifier
import wattsync.core.net.RetryPolicy
import wattsync.core.net.RetryableHttpFailure
import wattsync.core.net.isRetryable
import wattsync.core.net.parseRetryAfter
import wattsync.core.net.retrying
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.ChangeFeed
import wattsync.core.spi.ContentWitness
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.ProviderDigestKind
import wattsync.core.spi.STREAM_BUFFER_BYTES
import wattsync.core.spi.Streaming
import wattsync.core.spi.readAll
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

    /**
     * Where a streamed `PUT` runs.
     *
     * A channel body is consumed while the caller produces it, so the request cannot be the same coroutine as the
     * writer. One scope per backend, with a supervisor so a failed upload cannot cancel the next one.
     */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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

    /**
     * The changes this backend can report without walking the tree it already walked.
     *
     * The feed is the incremental path; [list] stays exactly as it is, because the contract says `list` is recursive
     * and the engines use a scan as their reconciliation. See [WebDavChangeFeed] for what a "cursor" has to be when the
     * server keeps no event log.
     */
    override val changeFeed: ChangeFeed = WebDavChangeFeed(this)

    /**
     * WebDAV's `getetag`, reported as a token and not as content.
     *
     * Whether an etag is derived from the bytes is the server's business, and the two common answers are both
     * real: Apache answers an MD5 of the body for a static file, while other servers answer an inode-mtime-size
     * token. `contentDerived = false` is what keeps a verify report from calling the second kind a content check —
     * a token that changes when the file changes still detects damage the server did not cause, and detects
     * nothing at all if the server re-derived it from its own damaged copy.
     */
    override val contentWitness: ContentWitness = WebDavContentWitness


    /** Whether the collection advertises `sync-collection`, asked once and remembered for this backend's lifetime. */
    private var syncCollection: Boolean? = null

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
        val source = streaming.openSource(path)
        return try {
            source.readAll()
        } finally {
            source.close()
        }
    }

    /**
     * A ranged `GET`, and nothing else counts.
     *
     * `206` is the only answer that is a range: a server that ignores the header answers `200` with the whole body,
     * and returning that as a sample would read — and bill — a file the caller asked to sample. It is refused
     * instead, so the sample depth reports "this provider cannot read a range" rather than silently reading
     * everything.
     */
    override suspend fun readRange(path: String, offset: Long, length: Int): ByteArray? {
        if (length <= 0) return ByteArray(0)
        val normalized = Paths.normalize(path)
        val response = send(normalized, HttpMethod.Get, "GET $normalized range") {
            header(HttpHeaders.Range, "bytes=$offset-${offset + length - 1}")
        }
        val status = response.status.value
        if (status == 206) return response.body()
        if (status == 200) {
            throw BackendException("GET $normalized ignored a range request and answered with the whole file")
        }
        requireSuccess(status, "GET $normalized")
        return null
    }

    /**
     * A whole-body `PUT`, which is the one the retry policy can repeat.
     *
     * [streaming]'s sink exists for callers that never hold the file; this path stays because a caller that does hold it
     * gets the HTTP-level retry a channel body cannot have — a 503 or a 429 on a `PUT` is waited out and retried, and
     * `WebDavRetryTest` holds that promise. The two agree byte for byte, which the conformance suite asserts.
     */
    override suspend fun write(path: String, content: ByteArray) {
        val normalized = Paths.normalize(path)
        val parent = Paths.parent(normalized)
        if (parent.isNotEmpty()) {
            createDirectory(parent)
        }
        val response = send(normalized, HttpMethod.Put, "PUT $normalized") { setBody(content) }
        requireSuccess(response.status.value, "PUT $normalized")
    }

    /**
     * WebDAV over the two Ktor channels, which is what the transport already had.
     *
     * The read is a `GET` whose body is consumed as it arrives. The write is a `PUT` fed by a `ByteChannel` the caller
     * writes into: the request runs in [scope] because a channel body is consumed *while* it is produced, so a caller
     * and a request cannot be the same coroutine without deadlocking. That also means a streamed `PUT` is not retried at
     * the HTTP level — a channel cannot be replayed — which is why [write] stages and why a failure is reported as a
     * failed file rather than silently resent.
     */
    override val streaming: Streaming = object : Streaming {

        override suspend fun openSource(path: String): ByteSource {
            val normalized = Paths.normalize(path)
            val response = send(normalized, HttpMethod.Get, "GET $normalized")
            requireSuccess(response.status.value, "GET $normalized")
            val channel = response.bodyAsChannel()
            return object : ByteSource {
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    channel.readAvailable(buffer, offset, length).let { if (it < 0) 0 else it }

                override suspend fun close() {
                    runCatching { channel.cancel(null) }
                }
            }
        }

        override suspend fun openSink(path: String): ByteSink {
            val normalized = Paths.normalize(path)
            val parent = Paths.parent(normalized)
            if (parent.isNotEmpty()) createDirectory(parent)
            val body = ByteChannel(autoFlush = true)
            val put = scope.async {
                val response = client.request(urlFor(normalized)) {
                    method = HttpMethod.Put
                    applyAuth()
                    setBody(body)
                }
                requireSuccess(response.status.value, "PUT $normalized")
            }
            return object : ByteSink {
                private var finished = false

                override suspend fun write(buffer: ByteArray, offset: Int, length: Int) =
                    body.writeFully(buffer, offset, length)

                override suspend fun flush() = body.flush()

                override suspend fun close() {
                    if (finished) return
                    finished = true
                    body.flush()
                    body.close()
                    put.await()
                }

                override suspend fun abort() {
                    if (finished) return
                    finished = true
                    runCatching { body.cancel(CancellationException("the upload was abandoned")) }
                    put.cancel()
                }
            }
        }
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val normalized = Paths.normalize(path)
        if (!recursive) refuseNonEmptyCollection(normalized)
        val response = send(normalized, HttpMethod.Delete, "DELETE $normalized")
        val status = response.status.value
        // Already gone, which the SPI defines as a no-op — and the reason a repeated DELETE needs no gate.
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
        // The one method here that may not be repeated once the request has left: a rename the server applied and never
        // confirmed is already at its destination, and asking again would find no source.
        val response = send(
            src,
            HttpMethod.parse("MOVE"),
            "MOVE $src -> $dst",
            classify = WebDavFailures.beforeRequest,
        ) {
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
            // 405 is the server saying the collection is already there, and the reason a repeated MKCOL needs no gate.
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
     * Whether a *lost answer* may be repeated is the caller's decision, which is why the classifier is a parameter.
     * `PROPFIND` and `GET` read, `PUT` replaces, and `DELETE` and `MKCOL` answer the same thing the second time, so
     * those pass [WebDavFailures.repeatable]. `MOVE` is not on that list: a rename the server applied and never
     * confirmed is already at its destination, so it passes [WebDavFailures.beforeRequest], which repeats only what
     * proves the request never left this machine. A failure that classifier refuses is reported as
     * [WebDavOutcomeUnknown] rather than repeated, because repeating it is what turns a successful move into "not
     * found" (`SPECS.md` §9).
     *
     * When the attempts run out the failure is reported as a [BackendException], because that is what a caller's
     * `catch` expects — a transient status that never cleared is a failed operation, not a different kind of thing.
     */
    private suspend fun send(
        path: String,
        method: HttpMethod,
        operation: String,
        classify: FailureClassifier = WebDavFailures.repeatable,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse =
        try {
            withRetries(classify) {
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
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (reported: Exception) {
            if (classify.classify(reported) !is Failure.Fatal) throw reported
            throw WebDavOutcomeUnknown(
                "$operation: the request may have reached the server and its answer was lost, so it is reported " +
                    "rather than repeated — the server may already have applied it",
                reported,
            )
        }

    /**
     * [retrying], with the caller's own sleep when it supplied one.
     *
     * The two shapes exist so that waiting stays the policy's business: this file never names a `delay`, and a
     * test that injects a sleep can drive a backoff of minutes in microseconds.
     */
    private suspend fun <T> withRetries(classify: FailureClassifier, block: suspend () -> T): T =
        if (retrySleep == null) retrying(policy = retry, classify = classify) { block() }
        else retrying(policy = retry, classify = classify, sleep = retrySleep) { block() }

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

    /**
     * One directory's own entry and its direct children, or `null` when the server says the collection is unchanged.
     *
     * The conditional header is the whole of tier 1: an etag on a collection changes when something under it changes, so
     * a `304` is the server saying "this subtree is the one you recorded" and the walk stops there instead of descending
     * into it. A server that ignores `If-None-Match` answers `207` with the listing, which is the safe direction — it
     * costs what a scan costs and never claims a change did not happen.
     *
     * `If-Modified-Since` is deliberately *not* sent as a fallback. An HTTP date has one-second resolution, so a change
     * made in the same second as the recorded time answers `304`, and a feed that misses a change is a file that never
     * syncs; a listing that arrives when it could have been skipped is one request. The issue that asked for the
     * fallback asked for a cheaper run, not for a silent one.
     */
    internal suspend fun feedListing(path: String, ifNoneMatch: String?): WebDavListing? {
        val response = send(path, HttpMethod.parse("PROPFIND"), "PROPFIND $path") {
            header("Depth", "1")
            header("Content-Type", "application/xml; charset=\"utf-8\"")
            if (ifNoneMatch != null) header("If-None-Match", ifNoneMatch)
            setBody(PROPFIND_BODY)
        }
        val status = response.status.value
        if (status == NOT_MODIFIED) return null
        if (status == 404) throw NotFoundException("not found: $path")
        if (status !in 200..299) throw BackendException("PROPFIND $path failed: HTTP $status")
        val entries = DavParser.parseMultistatus(response.body<String>())
        val self = entries.firstOrNull { relativePath(it.href) == path }
        val children = entries
            .mapNotNull { entry -> relativePath(entry.href)?.let { it to entry } }
            .filter { (relative, _) -> relative.isNotEmpty() && relative != path }
            .filter { (relative, _) -> Paths.parent(relative) == path }
            .map { (_, entry) -> entry }
        return WebDavListing(self = self, children = children)
    }

    /** Every path under the root, unconditionally, as the entry the cursor records. */
    internal suspend fun feedSnapshot(): Map<String, WebDavFeedEntry> {
        val out = LinkedHashMap<String, WebDavFeedEntry>()
        val pending = ArrayDeque<String>()
        pending.add("")
        while (pending.isNotEmpty()) {
            val dir = pending.removeFirst()
            val listing = feedListing(dir, ifNoneMatch = null) ?: continue
            val self = listing.self
            out[dir] = if (self != null) {
                entryOf(self)
            } else {
                WebDavFeedEntry(etag = null, sizeBytes = null, modifiedAtEpochMillis = null, isDirectory = true)
            }
            for (child in listing.children) {
                val relative = relativePath(child.href) ?: continue
                out[relative] = entryOf(child)
                if (child.isCollection) pending.add(relative)
            }
        }
        return out
    }

    /**
     * Whether this collection advertises `sync-collection` (RFC 6578).
     *
     * Asked once, from the server's own `supported-report-set`, rather than by trying a `REPORT` and reading the failure:
     * a collection that does not support it answers `403` or `405` to a `REPORT`, and RFC 6578 reserves `403` for a token
     * it refuses — so a client that used a failed `REPORT` as its probe could not tell "this server has no sync" from
     * "this cursor is stale", which are the two answers that lead it in opposite directions.
     */
    internal suspend fun syncCollectionSupported(): Boolean {
        syncCollection?.let { return it }
        val supported = try {
            val response = send("", HttpMethod.parse("PROPFIND"), "PROPFIND (report probe)") {
                header("Depth", "0")
                header("Content-Type", "application/xml; charset=\"utf-8\"")
                setBody(SUPPORTED_REPORT_BODY)
            }
            val status = response.status.value
            status in 200..299 && response.body<String>().contains("sync-collection")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        syncCollection = supported
        return supported
    }

    /**
     * A `sync-collection` report, or `null` when this server will not answer one.
     *
     * [syncToken] is the token of the previous report; `null` asks for the initial sync, which returns every member plus
     * a token — that is what makes a bootstrap one request instead of a walk. A token the server refuses is a
     * [WebDavCursorInvalid]: RFC 6578 answers `403`, `409` or `507` for one it will not resume from, and answering
     * "nothing changed" would leave every later run blind.
     */
    internal suspend fun syncReport(syncToken: String?): WebDavSyncReport? {
        val response = send("", HttpMethod.parse("REPORT"), "REPORT sync-collection") {
            header("Depth", "infinity")
            header("Content-Type", "application/xml; charset=\"utf-8\"")
            setBody(syncReportBody(syncToken))
        }
        val status = response.status.value
        if (status == 403 || status == 409 || status == 507) {
            throw WebDavCursorInvalid(
                cursor = syncToken ?: "",
                message = "the server refused the change token with HTTP $status; the tree has to be walked again",
            )
        }
        if (status == 405 || status == 501) {
            syncCollection = false
            return null
        }
        if (status == 404) throw NotFoundException("not found: the backend root refused a sync report")
        if (status !in 200..299) throw BackendException("REPORT sync-collection failed: HTTP $status")
        val parsed = DavParser.parseSyncReport(response.body<String>())
        val members = parsed.members.mapNotNull { member ->
            val path = relativePath(member.href) ?: return@mapNotNull null
            WebDavSyncMember(path, member.entry?.let { entryOf(it) })
        }
        return WebDavSyncReport(token = parsed.token, members = members, truncated = parsed.truncated)
    }

    /** What the cursor records about one entry, so a later report can be compared with it. */
    internal fun entryOf(entry: DavEntry): WebDavFeedEntry = WebDavFeedEntry(
        etag = entry.etag,
        sizeBytes = entry.contentLength,
        modifiedAtEpochMillis = entry.modifiedAtEpochMillis,
        isDirectory = entry.isCollection,
    )

    private fun syncReportBody(syncToken: String?): String =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:sync-collection xmlns:D=\"DAV:\">" +
            "<D:sync-token>" + (syncToken ?: "") + "</D:sync-token>" +
            "<D:sync-level>infinite</D:sync-level>" +
            "<D:prop><D:getetag/><D:getlastmodified/><D:getcontentlength/><D:resourcetype/></D:prop>" +
            "</D:sync-collection>"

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

    private object WebDavContentWitness : ContentWitness {

        override val kind: ProviderDigestKind = ProviderDigestKind.PROVIDER_ETAG

        override val contentDerived: Boolean = false
    }

    private fun urlFor(path: String): String {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) return rootUrl
        val encoded = normalized.split('/').joinToString("/") { Paths.percentEncodeSegment(it) }
        return "$rootUrl/$encoded"
    }

    internal fun relativePath(href: String): String? {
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
        internal const val NOT_MODIFIED = 304

        private val SUPPORTED_REPORT_BODY =
            """<?xml version="1.0" encoding="utf-8"?>""" +
                """<propfind xmlns="DAV:"><prop><supported-report-set/></prop></propfind>"""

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
