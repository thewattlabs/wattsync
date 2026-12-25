package wattsync.core.webdav

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

class MockWebDavServer {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val files = mutableMapOf<String, ByteArray>()
    val dirs = mutableSetOf<String>()

    /**
     * Paths that answer 403 to everything, which is how a test produces a path that exists but
     * cannot be read — the difference between "unknown" and "absent" that the contract is about.
     */
    val deniedPaths = mutableSetOf<String>()

    var lastAuthorization: String? = null

    /**
     * Answers to send for a path instead of handling the request, one per request, in order.
     *
     * This is how a test produces the thing a proxy in front of Nextcloud does: refuse the first attempt with
     * a status and a `Retry-After`, then serve the request normally. The queue is consumed, so the second
     * request for that path is handled as usual.
     */
    val scriptedAnswers = mutableMapOf<String, MutableList<ScriptedAnswer>>()

    /**
     * Paths whose next `MOVE` the server applies and then leaves unanswered.
     *
     * It is the failure the `MOVE` retry gate exists for: the rename happened on the server, the answer never arrived,
     * and the source is gone for any second attempt. The queue is consumed, so a scripted answer on the same path lands
     * on the *retry* — which is how a test proves the retry was never made rather than inferring it from an error.
     */
    val unansweredMoves = mutableSetOf<String>()

    /** One scripted answer: a status, and an optional `Retry-After` to send with it. */
    data class ScriptedAnswer(val status: Int, val retryAfter: String? = null)

    /** How many requests reached a path, scripted or not. */
    val requests = mutableListOf<String>()

    /** Every request as `METHOD path`, which is how a test counts the requests of one kind. */
    val methodRequests = mutableListOf<String>()

    /**
     * Whether `If-None-Match` is honoured on a `PROPFIND`.
     *
     * Turning it off is how the suite measures the fallback: a server that ignores the header answers the listing, and the
     * delta has to come out the same.
     */
    var conditionalRequests: Boolean = true

    /** Whether the collection advertises and answers `sync-collection` (RFC 6578). */
    var syncCollection: Boolean = true

    /** Refuses every token, the way a server that lost its change history does. */
    var refuseSyncTokens: Boolean = false

    /** Answers a report with the `507` RFC 6578 uses for "this holds only part of what changed". */
    var truncateReports: Boolean = false

    private var version: Int = 0
    private val touched = mutableListOf<Pair<Int, String>>()
    private var oldestTokenVersion: Int = 0

    /** The token this server would hand out now. */
    fun currentSyncToken(): String = "token-$version"

    /**
     * Forgets every token issued so far, as a server does when its change history is purged.
     *
     * The version moves on as well, because a server that has just refused every old token still has to issue one it
     * will accept next time — a purge that also broke the fresh token would be a server no client could ever resume from.
     */
    fun forgetSyncHistory() {
        version += 1
        oldestTokenVersion = version
    }

    val port: Int get() = server.address.port

    init {
        dirs.add("/dav")
        server.createContext("/") { exchange -> handle(exchange) }
        server.start()
    }

    fun close() {
        server.stop(0)
    }

    private fun handle(exchange: HttpExchange) {
        lastAuthorization = exchange.requestHeaders.getFirst("Authorization")
        val path = exchange.requestURI.path
        requests += path
        methodRequests += exchange.requestMethod + " " + path
        try {
            if (exchange.requestMethod == "MOVE" && unansweredMoves.remove(path)) {
                applyMove(exchange, path)
                return
            }
            scriptedAnswers[path]?.removeFirstOrNull()?.let { answer ->
                respond(exchange, answer.status, answer.retryAfter)
                return
            }
            if (path in deniedPaths) {
                respond(exchange, 403)
                return
            }
            when (exchange.requestMethod) {
                "PROPFIND" -> handlePropfind(exchange, path)
                "GET" -> handleGet(exchange, path)
                "PUT" -> handlePut(exchange, path)
                "DELETE" -> handleDelete(exchange, path)
                "MKCOL" -> handleMkcol(exchange, path)
                "MOVE" -> handleMove(exchange, path)
                "REPORT" -> handleReport(exchange, path)
                else -> respond(exchange, 405)
            }
        } catch (e: Exception) {
            respond(exchange, 500)
        } finally {
            exchange.close()
        }
    }

    private fun handlePropfind(exchange: HttpExchange, path: String) {
        val depth = exchange.requestHeaders.getFirst("Depth") ?: "1"
        val ifNoneMatch = exchange.requestHeaders.getFirst("If-None-Match")
        exchange.requestBody.readBytes()
        if (!exists(path)) {
            respond(exchange, 404)
            return
        }
        if (conditionalRequests && ifNoneMatch != null && ifNoneMatch == etagOf(path)) {
            exchange.sendResponseHeaders(304, -1)
            return
        }
        val body = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<D:multistatus xmlns:D=\"DAV:\">")
            appendResponse(path, !files.containsKey(path), files[path]?.size?.toLong())
            if (depth != "0") {
                for (dir in allDirectories()) {
                    if (dir != path && parentOf(dir) == path) {
                        appendResponse(dir, true, null)
                    }
                }
                for ((filePath, bytes) in files) {
                    if (parentOf(filePath) == path) {
                        appendResponse(filePath, false, bytes.size.toLong())
                    }
                }
            }
            append("</D:multistatus>")
        }
        val bytes = body.encodeToByteArray()
        exchange.responseHeaders.add("Content-Type", "application/xml; charset=utf-8")
        exchange.sendResponseHeaders(207, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    /**
     * A `sync-collection` report.
     *
     * The model is a version counter and the paths each change touched: a token is a version, so a report answers "what
     * does this path look like now" for every path touched after the token, and `404` for the ones that no longer exist.
     * That is the net effect of the changes rather than a replay of them, which is what RFC 6578 asks for and what makes a
     * file that changed twice answer once.
     */
    private fun handleReport(exchange: HttpExchange, path: String) {
        val body = exchange.requestBody.readBytes().decodeToString()
        if (!syncCollection) {
            respond(exchange, 405)
            return
        }
        val token = TOKEN_PATTERN.find(body)?.groupValues?.get(1).orEmpty()
        val from = if (token.isEmpty()) {
            0
        } else {
            val parsed = VERSION_PATTERN.find(token)?.groupValues?.get(1)?.toIntOrNull()
            if (parsed == null || refuseSyncTokens || parsed < oldestTokenVersion || parsed > version) {
                respond(exchange, 403)
                return
            }
            parsed
        }
        val changed = if (token.isEmpty()) {
            pathsUnder(path)
        } else {
            touched.filter { (at, _) -> at > from }.map { (_, target) -> target }.distinct()
        }
        val reported = changed
            .filter { exists(it) }
            .filterNot { candidate -> changed.any { other -> other != candidate && candidate.startsWith("$other/") } }
        val gone = if (token.isEmpty()) {
            emptyList()
        } else {
            changed.filterNot { exists(it) }
        }
        val xml = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<D:multistatus xmlns:D=\"DAV:\">")
            for (member in reported.sorted()) appendResponse(member, !files.containsKey(member), files[member]?.size?.toLong())
            for (member in gone.sorted()) {
                append("<D:response><D:href>").append(encodedHref(member)).append("</D:href>")
                append("<D:status>HTTP/1.1 404 Not Found</D:status></D:response>")
            }
            if (truncateReports) {
                append("<D:response><D:href>").append(encodedHref(path)).append("</D:href>")
                append("<D:status>HTTP/1.1 507 Insufficient Storage</D:status></D:response>")
            }
            append("<D:sync-token>").append(currentSyncToken()).append("</D:sync-token>")
            append("</D:multistatus>")
        }
        val bytes = xml.encodeToByteArray()
        exchange.responseHeaders.add("Content-Type", "application/xml; charset=utf-8")
        exchange.sendResponseHeaders(207, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun pathsUnder(path: String): List<String> {
        val prefix = if (path == "/") "/" else "$path/"
        return (files.keys + allDirectories()).filter { it != path && it.startsWith(prefix) }.sorted()
    }

    /** Whether [path] is there, as a file or as a directory. */
    private fun exists(path: String): Boolean = files.containsKey(path) || allDirectories().contains(path)

    /**
     * Every directory the tree holds, including the ones a file's own path implies.
     *
     * A test that seeds `files` directly does not declare the folders above them, and a server that listed only the
     * folders somebody had sent a `MKCOL` for would answer a listing that disagrees with its own files.
     */
    private fun allDirectories(): Set<String> {
        val all = dirs.toMutableSet()
        for (path in files.keys) {
            var parent = parentOf(path)
            while (parent.isNotEmpty() && all.add(parent)) {
                parent = parentOf(parent)
            }
        }
        return all
    }

    /**
     * A file's etag is its content, so a rename keeps it and a write to the same bytes keeps it too; a collection's etag
     * folds in its children's, which is what makes a change to a deeply nested file change every directory above it and so
     * lets a conditional walk stop early.
     */
    private fun etagOf(path: String): String? = when {
        files.containsKey(path) -> "\"etag-" + files.getValue(path).contentHashCode() + "\""
        allDirectories().contains(path) -> {
            val children = (files.keys + allDirectories()).filter { it != path && parentOf(it) == path }.sorted()
            val folded = children.joinToString("|") { "$it=${etagOf(it)}" }
            "\"etag-col-" + folded.hashCode() + "\""
        }
        else -> null
    }

    private fun encodedHref(path: String): String =
        path.split('/').joinToString("/") { wattsync.core.paths.Paths.percentEncodeSegment(it) }

    private fun StringBuilder.appendResponse(href: String, isDir: Boolean, size: Long?) {
        val encodedHref = href.split('/').joinToString("/") { wattsync.core.paths.Paths.percentEncodeSegment(it) }
        val displayName = href.substringAfterLast('/')
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        append("<D:response><D:href>").append(encodedHref).append("</D:href><D:propstat><D:prop>")
        append("<D:displayname>").append(displayName).append("</D:displayname>")
        if (size != null) {
            append("<D:getcontentlength>").append(size).append("</D:getcontentlength>")
        }
        etagOf(href)?.let { append("<D:getetag>").append(it).append("</D:getetag>") }
        append("<D:getlastmodified>Mon, 01 Jan 2024 00:00:00 GMT</D:getlastmodified>")
        if (isDir) {
            append("<D:resourcetype><D:collection/></D:resourcetype>")
            if (syncCollection) {
                append("<D:supported-report-set><D:supported-report><D:report>")
                append("<D:sync-collection/></D:report></D:supported-report></D:supported-report-set>")
            }
        } else {
            append("<D:resourcetype/>")
        }
        append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
    }

    private fun handleGet(exchange: HttpExchange, path: String) {
        val bytes = files[path]
        if (bytes == null) {
            respond(exchange, 404)
            return
        }
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun handlePut(exchange: HttpExchange, path: String) {
        files[path] = exchange.requestBody.readBytes()
        dirs.add(parentOf(path))
        record(path)
        respond(exchange, 201)
    }

    /** One change, at a version of its own, which is what a token counts. */
    private fun record(vararg paths: String) {
        version += 1
        for (path in paths) touched += version to path
    }

    private fun handleDelete(exchange: HttpExchange, path: String) {
        val existed = files.remove(path) != null || dirs.remove(path)
        val prefix = "$path/"
        val removed = files.keys.filter { it.startsWith(prefix) } + dirs.filter { it.startsWith(prefix) }
        files.keys.filter { it.startsWith(prefix) }.forEach { files.remove(it) }
        dirs.removeIf { it.startsWith(prefix) }
        if (existed) record(path, *removed.toTypedArray())
        respond(exchange, if (existed) 204 else 404)
    }

    private fun handleMkcol(exchange: HttpExchange, path: String) {
        if (dirs.contains(path) || files.containsKey(path)) {
            respond(exchange, 405)
            return
        }
        dirs.add(path)
        record(path)
        respond(exchange, 201)
    }

    private fun handleMove(exchange: HttpExchange, path: String) {
        respond(exchange, applyMove(exchange, path))
    }

    /** The rename, answering what a server would: `201`, `404` for an absent source, `400` for no destination. */
    private fun applyMove(exchange: HttpExchange, path: String): Int {
        val destination = exchange.requestHeaders.getFirst("Destination") ?: return 400
        val destPath = if (destination.startsWith("http")) {
            "/" + destination.substringAfter("://").substringAfter('/', "")
        } else {
            destination
        }
        val bytes = files.remove(path) ?: return 404
        files[destPath] = bytes
        dirs.add(parentOf(destPath))
        record(path, destPath)
        return 201
    }

    private fun respond(exchange: HttpExchange, status: Int, retryAfter: String? = null) {
        retryAfter?.let { exchange.responseHeaders.add("Retry-After", it) }
        exchange.sendResponseHeaders(status, -1)
    }

    private fun parentOf(path: String): String {
        val parent = path.substringBeforeLast('/', "")
        return parent.ifEmpty { "/" }
    }

    private companion object {
        val TOKEN_PATTERN = Regex("<(?:D:|d:)?sync-token>([^<]*)</")
        val VERSION_PATTERN = Regex("^token-(\\d+)$")
    }
}
