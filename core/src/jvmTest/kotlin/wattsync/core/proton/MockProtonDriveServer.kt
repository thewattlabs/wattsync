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
 * It is a writer in the narrow sense a write needs: it answers the requests an upload is made of, names the
 * ids a client then addresses, and keeps what arrived — the JSON body of every write and the bytes of every block —
 * so a test reads what the client actually sent. It does not remember the tree it was told to create, because a mock
 * that did would be a second implementation of the service and would hide a client that never recorded the answer.
 *
 * What it is not: an SRP or key server (`MockProtonAuthServer` answers those), and not a checker of a write's
 * cryptography — nothing here decrypts a name or verifies a manifest. That half is measured in `crypto-core` against
 * vectors Proton's own libraries produced.
 */
class MockProtonDriveServer(val fixtures: Fixtures = Fixtures.load()) {

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    /** Every request that reached the server, in order, with the body it carried. */
    val requests = mutableListOf<Request>()

    /** Every block that arrived on an upload URL, in order, so a test can read the bytes that were sent. */
    val uploadedBlocks = mutableListOf<UploadedBlock>()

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
     * The code `trash_multiple` answers for every link it is given.
     *
     * A `200` with a per-link refusal is what the service does when a node is already gone or was renamed elsewhere, so a
     * code rather than a status is what a test can set to measure a client that reads the answer.
     */
    var trashResponseCode: Int = 1000

    private var createdFiles: Int = 0
    private var createdFolders: Int = 0
    private var draftRevisions: Int = 0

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
        val method = exchange.requestMethod.uppercase()
        val path = exchange.requestURI.path.removePrefix("/api")
        val raw = exchange.requestBody.readBytes()
        val uploadIndex = uploadIndexFor(method, path)
        val request = Request(
            method = method,
            path = path,
            query = exchange.requestURI.rawQuery ?: "",
            headers = exchange.requestHeaders.entries.associate { (name, values) ->
                name.lowercase() to values.joinToString(",")
            },
            body = if (uploadIndex == null) raw.decodeToString() else "",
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

        if (uploadIndex != null) {
            uploadedBlocks += UploadedBlock(
                index = uploadIndex,
                bareUrl = path,
                token = request.header(BLOCK_TOKEN_HEADER),
                contentType = request.header("content-type"),
                bytes = raw,
            )
            json(exchange, 200, buildJsonObject { put("Code", 1000) })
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

        val body = if (method == "GET") route(path, request.queryParameters()) else write(method, path, request)
        if (body == null) {
            json(exchange, 404, error(2001, "no fixture answers $path"))
            return
        }
        json(exchange, 200, body)
    }

    /**
     * Which block an upload carries, or `null` when this request is not one.
     *
     * An upload URL is this server's own (`/upload/blocks/{index}`) rather than one a revision declares, so an upload
     * cannot be mistaken for a download of the recorded blocks.
     */
    private fun uploadIndexFor(method: String, path: String): Int? = if (
        method == "POST" && path.startsWith("/upload/blocks/")
    ) {
        path.substringAfterLast('/').toIntOrNull()
    } else {
        null
    }

    /**
     * The writes Proton accepts, answered with the ids a client then addresses.
     *
     * Each body is the shape the API's own document declares, cut down to the fields this client sends: a create names
     * the link and, for a file, the draft revision its blocks go into; a block request is answered with one place per
     * block it named; a commit is answered with the code Proton answers it with. Nothing is stored.
     */
    private fun write(method: String, path: String, request: Request): JsonObject? = when {
        method == "POST" && Regex("/drive/shares/[^/]+/files").matches(path) -> {
            val n = ++createdFiles
            buildJsonObject {
                put(
                    "File",
                    buildJsonObject {
                        put("ID", "$CREATED_FILE-$n")
                        put("RevisionID", "$CREATED_REVISION-$n")
                    },
                )
            }
        }
        method == "POST" && Regex("/drive/shares/[^/]+/folders").matches(path) -> buildJsonObject {
            put("Folder", buildJsonObject { put("ID", "$CREATED_FOLDER-${++createdFolders}") })
        }
        method == "POST" && Regex("/drive/shares/[^/]+/files/[^/]+/revisions").matches(path) -> buildJsonObject {
            put("Revision", buildJsonObject { put("ID", "$DRAFT_REVISION-${++draftRevisions}") })
        }
        method == "PUT" && Regex("/drive/shares/[^/]+/files/[^/]+/revisions/[^/]+").matches(path) ->
            buildJsonObject { put("Code", 1000) }
        method == "POST" && path == "/drive/blocks" -> uploadLinks(request)
        method == "POST" && Regex("/drive/v2/volumes/[^/]+/trash_multiple").matches(path) ->
            trashed(request)
        method == "PUT" && Regex("/drive/shares/[^/]+/links/[^/]+/move").matches(path) ->
            buildJsonObject { put("Code", 1000) }
        else -> null
    }

    /**
     * One answer per link the trash request named.
     *
     * The envelope's own code is `1001`, as Proton's `MultiResponsesPerLinkFactory` declares: the request went through,
     * and each link has an answer of its own.
     */
    private fun trashed(request: Request): JsonObject {
        val linkIds = request.jsonBody()["LinkIDs"]?.jsonArray ?: JsonArray(emptyList())
        return buildJsonObject {
            put("Code", 1001)
            put(
                "Responses",
                JsonArray(
                    linkIds.map { element ->
                        buildJsonObject {
                            put("LinkID", element.jsonPrimitive.content)
                            put("Response", buildJsonObject { put("Code", trashResponseCode) })
                        }
                    },
                ),
            )
        }
    }

    /**
     * One place to put each block the request named, indexed as it asked.
     *
     * The index is echoed rather than counted here, because what a client sends is what Proton answers for and a mock
     * that renumbered would hide a client that got the order wrong.
     */
    private fun uploadLinks(request: Request): JsonObject {
        val blocks = request.jsonBody()["BlockList"]?.jsonArray ?: JsonArray(emptyList())
        return buildJsonObject {
            put(
                "UploadLinks",
                JsonArray(
                    blocks.map { element ->
                        val index = element.jsonObject["Index"]?.jsonPrimitive?.int ?: 0
                        buildJsonObject {
                            put("Index", index)
                            put("Token", "upload-token-$index")
                            put("BareURL", "$baseUrl/upload/blocks/$index")
                        }
                    },
                ),
            )
        }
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

    companion object {
        /**
         * The prefixes a create answers with, so a test asserts a client used the answer rather than a guess.
         *
         * The answer to the *first* create of each kind is the constant itself, and later ones are numbered after it:
         * a tree walked with more than one write in it — a folder, then a folder inside it — needs two answers it can
         * tell apart, and a mock that answered one id twice would hide a client that kept the first.
         */
        const val CREATED_FILE: String = "created-file"
        const val CREATED_REVISION: String = "created-revision"
        const val CREATED_FOLDER: String = "created-folder"
        const val DRAFT_REVISION: String = "draft-revision"

        const val CREATED_FILE_ID: String = "$CREATED_FILE-1"
        const val CREATED_REVISION_ID: String = "$CREATED_REVISION-1"
        const val CREATED_FOLDER_ID: String = "$CREATED_FOLDER-1"
        const val DRAFT_REVISION_ID: String = "$DRAFT_REVISION-1"

        /** Proton's header for the token that entitles the account to a block. */
        const val BLOCK_TOKEN_HEADER: String = "pm-storage-token"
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

    data class Request(
        val method: String,
        val path: String,
        val query: String,
        val headers: Map<String, String>,
        val body: String = "",
    ) {
        fun header(name: String): String? = headers[name.lowercase()]

        /** The JSON body a write carried, which is what a client's own values are asserted through. */
        fun jsonBody(): JsonObject = Json.parseToJsonElement(body).jsonObject

        fun queryParameters(): Map<String, String> = query.split('&')
            .filter { it.isNotEmpty() }
            .associate { it.substringBefore('=') to it.substringAfter('=', "") }

        fun queryParameter(name: String): String? = queryParameters()[name]
    }

    /**
     * One block that arrived on an upload URL: where, with which token, and the body exactly as it was sent.
     *
     * [bytes] is the whole `multipart/form-data` envelope, because that is what Proton's storage host receives. What a
     * test usually wants is [blockPayload], the part inside it.
     */
    data class UploadedBlock(
        val index: Int,
        val bareUrl: String,
        val token: String?,
        val contentType: String?,
        val bytes: ByteArray,
    ) {
        /**
         * The payload of the single `Block` part this upload carried.
         *
         * The boundary is read from the request's own `Content-Type`, which is the only way to find the part without
         * assuming an encoder's layout: what matters is that the payload is the ciphertext and nothing beside it.
         */
        fun blockPayload(): ByteArray {
            val boundary = contentType?.substringAfter("boundary=", "")?.trim('"')
                ?.takeIf { it.isNotEmpty() }
                ?: error("a block upload without a multipart boundary is not a block upload")
            val separator = "\r\n\r\n".encodeToByteArray()
            val from = bytes.indexOfSlice(separator)
            check(from >= 0) { "a body with no header separator is not a multipart body" }
            val payloadFrom = from + separator.size
            val to = bytes.indexOfSlice("\r\n--$boundary--".encodeToByteArray(), payloadFrom)
            check(to >= 0) { "a multipart body without its closing boundary has no readable part" }
            return bytes.copyOfRange(payloadFrom, to)
        }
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

private fun ByteArray.indexOfSlice(slice: ByteArray, from: Int = 0): Int {
    if (slice.isEmpty()) return from
    outer@ for (start in from..size - slice.size) {
        for (offset in slice.indices) {
            if (this[start + offset] != slice[offset]) continue@outer
        }
        return start
    }
    return -1
}

private fun JsonObject.string(name: String): String? =
    this[name]?.let { if (it is kotlinx.serialization.json.JsonNull) null else it.jsonPrimitive.content }
