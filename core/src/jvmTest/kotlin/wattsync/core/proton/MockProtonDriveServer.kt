package wattsync.core.proton

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The Drive reads a client of Proton's v1 REST surface makes, served from the fixtures under
 * `crypto-core/tests/vectors/proton/drive/`.
 *
 * Its purpose is to be the same server twice: once behind the SDK adapter and once behind our own client
 * (#117), so the two can be compared through one harness instead of against two different ideas of what Proton
 * answers. Every response is a body someone can read in a fixture, and the failures Proton is known to produce —
 * a rate limit with and without `Retry-After`, a session that expired once, a cursor too old to resume — are
 * switches rather than a second implementation of the service.
 *
 * Two things it insists on, because Proton does. `x-pm-appversion` must be on every request, and a request
 * without it is answered `5001`, the code Proton uses for exactly that. And a block download serves bytes that
 * must match the digest the fixture declares, so a client that does not verify what it downloaded fails here
 * rather than in production.
 *
 * What it is not: an SRP or key server (`MockProtonAuthServer` answers those), and not a writer. The write path
 * is measured by the write-semantics fixtures and belongs with the gateway that performs the writes.
 */
class MockProtonDriveServer(val fixtures: Fixtures = Fixtures.load()) {

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    /** Every request that reached the server, in order. */
    val requests = mutableListOf<Request>()

    /** Paths that arrived without `x-pm-appversion`; Proton answers those `5001`. */
    val missingAppVersion = mutableListOf<String>()

    /** How many links the children endpoint puts in one page, so paging is exercised rather than assumed. */
    var pageSize: Int = 2

    /** Answers the next request with this status once, then behaves again. */
    var failNextStatus: Int? = null

    /** Sends this `Retry-After` with [failNextStatus], as a server that knows when to come back does. */
    var failNextRetryAfterSeconds: Long? = null

    /**
     * Answers this many requests `401`, as an expired session does, before behaving again.
     *
     * A count rather than a flag because the client renews once: one expired answer measures the replay, two measure
     * that the second refusal is the answer rather than the start of a loop.
     */
    var expireSessionTimes: Int = 0

    /** Serves block bytes that do not match the digest the fixture declares. */
    var corruptBlock: Boolean = false

    /**
     * Links the children endpoint serves after the fixture's own, whatever their parent.
     *
     * A folder in the recorded tree holds one child, so paging over more than one full page — and a server that repeats
     * a link across two of them, which is what a tree that changed while it was being walked does — cannot be measured
     * without more of them. They are the test's, not the fixture's.
     */
    val extraChildren: MutableList<JsonObject> = mutableListOf()

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/api"

    init {
        server.createContext("/") { exchange -> handle(exchange) }
        server.start()
    }

    fun close() {
        server.stop(0)
    }

    fun requestsTo(path: String): List<Request> = requests.filter { it.path == path }

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path.removePrefix("/api")
        val request = Request(
            path = path,
            query = exchange.requestURI.rawQuery ?: "",
            headers = exchange.requestHeaders.entries.associate { (name, values) ->
                name.lowercase() to values.joinToString(",")
            },
        )
        requests += request

        if (request.header("x-pm-appversion").isNullOrBlank()) {
            missingAppVersion += path
            json(exchange, 400, error(5001, "A required app version header is missing"))
            return
        }

        val injected = failNextStatus
        if (injected != null) {
            val retryAfter = failNextRetryAfterSeconds
            failNextStatus = null
            failNextRetryAfterSeconds = null
            json(exchange, injected, error(2001, "injected failure"), retryAfter)
            return
        }

        if (expireSessionTimes > 0) {
            expireSessionTimes -= 1
            json(exchange, 401, error(10013, "Invalid refresh token"))
            return
        }

        val blockIndex = blockIndexFor(path)
        if (blockIndex != null) {
            val bytes = fixtures.block(blockIndex, corruptBlock)
            exchange.responseHeaders.add("Content-Type", "application/octet-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            return
        }

        val body = route(path, request.queryParameters())
        if (body == null) {
            json(exchange, 404, error(2001, "no fixture answers $path"))
            return
        }
        json(exchange, 200, body)
    }

    /** The block a bare URL names, or `null` when this path is not one. */
    private fun blockIndexFor(path: String): Int? = fixtures.blocks
        .firstOrNull { it.bareUrl.removePrefix("/api") == path }
        ?.index

    private fun route(path: String, query: Map<String, String>): JsonObject? = when {
        path == "/drive/shares" -> buildJsonObject { put("Shares", fixtures.shares["Shares"]!!) }
        Regex("/drive/shares/[^/]+").matches(path) ->
            buildJsonObject { put("Share", fixtures.shares["Share"]!!) }
        Regex("/drive/shares/[^/]+/folders/[^/]+/children").matches(path) -> children(path, query)
        Regex("/drive/shares/[^/]+/links/[^/]+").matches(path) ->
            buildJsonObject { put("Link", fixtures.linkAt(path.substringAfterLast('/')) ?: JsonObject(emptyMap())) }
        Regex("/drive/shares/[^/]+/files/[^/]+/revisions").matches(path) ->
            buildJsonObject { put("Revisions", fixtures.file["Revisions"]!!) }
        Regex("/drive/shares/[^/]+/files/[^/]+/revisions/[^/]+").matches(path) ->
            buildJsonObject { put("Revision", fixtures.file["Revision"]!!) }
        Regex("/drive/volumes/[^/]+/events/latest").matches(path) ->
            buildJsonObject { put("EventID", fixtures.events["latestEventID"]!!) }
        Regex("/drive/volumes/[^/]+/events/[^/]+").matches(path) -> events(path.substringAfterLast('/'))
        else -> null
    }

    private fun children(path: String, query: Map<String, String>): JsonObject {
        val folderID = path.split('/')[5]
        val page = query["Page"]?.toIntOrNull() ?: 0
        val size = (query["PageSize"]?.toIntOrNull() ?: pageSize).coerceAtLeast(1)
        val children = fixtures.tree.filter { it.string("ParentLinkID") == folderID } +
            extraChildren.filter { it.string("ParentLinkID") == folderID }
        val from = (page * size).coerceAtMost(children.size)
        val to = (from + size).coerceAtMost(children.size)
        return buildJsonObject { put("Links", JsonArray(children.subList(from, to))) }
    }

    /**
     * One page of a volume's events, or the "you are too far behind" answer.
     *
     * Proton does not reject a stale cursor with a status: it answers `Refresh: 1` and no events, which is what
     * tells a client to walk the tree again instead of believing it has missed nothing. A cursor the fixture
     * does not name is answered that way, which is what makes the case testable.
     */
    private fun events(cursor: String): JsonObject {
        val responses = fixtures.events["responses"]!!.jsonObject
        responses[cursor]?.let { return it.jsonObject }
        return buildJsonObject {
            put("EventID", fixtures.events["latestEventID"]!!)
            put("Events", JsonArray(emptyList()))
            put("Refresh", 1)
            put("More", 0)
        }
    }

    private fun json(exchange: HttpExchange, status: Int, body: JsonObject, retryAfterSeconds: Long? = null) {
        val bytes = body.toString().encodeToByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        retryAfterSeconds?.let { exchange.responseHeaders.add("Retry-After", it.toString()) }
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun error(code: Int, message: String): JsonObject = buildJsonObject {
        put("Code", code)
        put("Error", message)
    }

    data class Request(val path: String, val query: String, val headers: Map<String, String>) {
        fun header(name: String): String? = headers[name.lowercase()]

        fun queryParameters(): Map<String, String> = query.split('&')
            .filter { it.isNotEmpty() }
            .associate { it.substringBefore('=') to it.substringAfter('=', "") }

        fun queryParameter(name: String): String? = queryParameters()[name]
    }

    /** One block as the revision describes it, with the bytes a download of it serves. */
    data class Block(val index: Int, val bareUrl: String, val token: String, val digest: String, val bytes: ByteArray)

    /**
     * The fixtures, read from the vectors directory.
     *
     * `BlockContent` in `file.json` is the one place a fixture holds content rather than a wire object: the wire
     * carries a URL and a digest, and a mock has to serve something at that URL. It is real ciphertext — an OpenPGP
     * message under `report-link`'s own session key, produced by `gopenpgp` and recorded with the digest its revision
     * declares — so a download of this fixture decrypts rather than being faked at the last step. [block] answers with
     * reversed bytes when asked to corrupt, which is how a digest mismatch is produced without inventing a second block.
     */
    class Fixtures(
        val shares: JsonObject,
        val tree: List<JsonObject>,
        val file: JsonObject,
        val events: JsonObject,
    ) {
        val blocks: List<Block> = file["Revision"]!!.jsonObject["Blocks"]!!.jsonArray.map { element ->
            val block = element.jsonObject
            val index = block["Index"]!!.jsonPrimitive.int
            Block(
                index = index,
                bareUrl = block.string("BareURL")!!,
                token = block.string("Token")!!,
                digest = block.string("Hash")!!,
                bytes = content(index),
            )
        }

        fun linkAt(linkID: String): JsonObject? = tree.firstOrNull { it.string("LinkID") == linkID }

        fun block(index: Int, corrupt: Boolean): ByteArray {
            val bytes = blocks.first { it.index == index }.bytes
            return if (corrupt) bytes.reversedArray() else bytes
        }

        private fun content(index: Int): ByteArray {
            val encoded = file["BlockContent"]!!.jsonObject[index.toString()]!!.jsonPrimitive.content
            return Base64.getDecoder().decode(encoded)
        }

        companion object {
            fun load(): Fixtures {
                val root = System.getProperty("wattsync.projectRoot")
                    ?: throw IllegalStateException("wattsync.projectRoot is not set")
                return load(java.nio.file.Path.of(root, "crypto-core", "tests", "vectors", "proton", "drive"))
            }

            fun load(directory: java.nio.file.Path): Fixtures {
                fun read(name: String): JsonObject =
                    Json.parseToJsonElement(java.nio.file.Files.readString(directory.resolve(name))).jsonObject

                return Fixtures(
                    shares = read("shares.json"),
                    tree = read("tree.json")["Links"]!!.jsonArray.map { it.jsonObject },
                    file = read("file.json"),
                    events = read("events.json"),
                )
            }
        }
    }
}

private fun JsonObject.string(name: String): String? =
    this[name]?.let { if (it is kotlinx.serialization.json.JsonNull) null else it.jsonPrimitive.content }
