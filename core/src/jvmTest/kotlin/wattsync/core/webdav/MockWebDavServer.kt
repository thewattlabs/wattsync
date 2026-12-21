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

    /** One scripted answer: a status, and an optional `Retry-After` to send with it. */
    data class ScriptedAnswer(val status: Int, val retryAfter: String? = null)

    /** How many requests reached a path, scripted or not. */
    val requests = mutableListOf<String>()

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
        try {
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
        exchange.requestBody.readBytes()
        if (!files.containsKey(path) && !dirs.contains(path)) {
            respond(exchange, 404)
            return
        }
        val body = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<D:multistatus xmlns:D=\"DAV:\">")
            appendResponse(path, dirs.contains(path), files[path]?.size?.toLong())
            if (depth != "0") {
                for (dir in dirs) {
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
            append("<D:getetag>\"etag-").append(href.hashCode()).append("\"</D:getetag>")
        }
        append("<D:getlastmodified>Mon, 01 Jan 2024 00:00:00 GMT</D:getlastmodified>")
        if (isDir) {
            append("<D:resourcetype><D:collection/></D:resourcetype>")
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
        respond(exchange, 201)
    }

    private fun handleDelete(exchange: HttpExchange, path: String) {
        val existed = files.remove(path) != null || dirs.remove(path)
        val prefix = "$path/"
        files.keys.filter { it.startsWith(prefix) }.forEach { files.remove(it) }
        dirs.removeIf { it.startsWith(prefix) }
        respond(exchange, if (existed) 204 else 404)
    }

    private fun handleMkcol(exchange: HttpExchange, path: String) {
        if (dirs.contains(path) || files.containsKey(path)) {
            respond(exchange, 405)
            return
        }
        dirs.add(path)
        respond(exchange, 201)
    }

    private fun handleMove(exchange: HttpExchange, path: String) {
        val destination = exchange.requestHeaders.getFirst("Destination")
        if (destination == null) {
            respond(exchange, 400)
            return
        }
        val destPath = if (destination.startsWith("http")) {
            "/" + destination.substringAfter("://").substringAfter('/', "")
        } else {
            destination
        }
        val bytes = files.remove(path)
        if (bytes == null) {
            respond(exchange, 404)
            return
        }
        files[destPath] = bytes
        dirs.add(parentOf(destPath))
        respond(exchange, 201)
    }

    private fun respond(exchange: HttpExchange, status: Int, retryAfter: String? = null) {
        retryAfter?.let { exchange.responseHeaders.add("Retry-After", it) }
        exchange.sendResponseHeaders(status, -1)
    }

    private fun parentOf(path: String): String {
        val parent = path.substringBeforeLast('/', "")
        return parent.ifEmpty { "/" }
    }
}
