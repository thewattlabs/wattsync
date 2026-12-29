package wattsync.core.proton

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
 * so a test reads what the client actually sent.
 *
 * Two modes, and the difference is a decision about what a test is measuring. By default it does **not** remember the
 * tree it was told to create, so a path that a client wrote is afterwards only where that client recorded it: a client
 * that never recorded its own write cannot find it again, and the gateway tests depend on exactly that. With
 * [remembersWrites] the server keeps what it was told — the link bodies, the revisions, the block bytes, the trash — and
 * answers later reads from them, which is what the backend contract needs, because a suite that writes a file and reads
 * it back cannot be run against a server that forgets. The recording is a replay of the client's own values, never a
 * second opinion about them: nothing here decrypts a name, checks a digest or invents a size, so a client that wrote
 * something unreadable fails here exactly as it would against Proton.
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

    /**
     * Whether the server keeps the tree it is told to create and answers later reads from it.
     *
     * Off by default, so a test that asserts what a client *sent* reads the requests rather than the server's memory.
     * On, the server is a recording stand-in: a created link is served back by [children] and by its own link path, a
     * committed revision becomes the file's active one and its blocks are served at the URLs that revision declares, and
     * a trashed link is gone from both. What it stores is what the client sent, byte for byte.
     */
    var remembersWrites: Boolean = false

    private var createdFiles: Int = 0
    private var createdFolders: Int = 0
    private var draftRevisions: Int = 0

    /** The links this server was told to create, or heard moved or renamed, by link id. */
    private val storedLinks = mutableMapOf<String, JsonObject>()

    /** The links that have been trashed, whose subtree is gone with them. */
    private val trashedLinks = mutableSetOf<String>()

    /** The digests each draft revision declared, in the order it declared them. */
    private val declaredBlocks = mutableMapOf<String, List<Pair<Int, String>>>()

    /** The revision bodies a commit made, by revision id. */
    private val committedRevisions = mutableMapOf<String, JsonObject>()

    /** The ciphertext of every block that arrived, by `<revisionID>/<index>`. */
    private val storedBlocks = mutableMapOf<String, ByteArray>()

    /**
     * The events this server made up from the writes it remembered, newest last.
     *
     * A create, a new revision, a trash and a move are the four things the service's log reports, so a server that
     * remembers a write can report it the way `go-proton-api`'s `LinkEvent` does: the type, the link body, and for a
     * rename the new `Data.Name`. Nothing here is recorded from an account and nothing is invented about the
     * cryptography — a link body is the one the client sent and a name is the one its own move sealed.
     */
    private val recordedEvents = mutableListOf<JsonObject>()

    /** The id the next derived event takes; the fixture's own newest event is where an account starts. */
    private var lastEventId: Long =
        fixtures.events["latestEventID"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L

    /**
     * Cursors this server no longer honours, answered `Refresh: 1` and no events.
     *
     * That is how Proton says "your cursor is too old, walk the tree again" — a body rather than a status — so it is a
     * switch here rather than a second endpoint.
     */
    val staleCursors: MutableSet<String> = mutableSetOf()

    /**
     * Makes the next derived event about a link whose parent this run cannot have seen.
     *
     * The one shape a page cannot be read past: an event placed at a path nothing in the index can name makes the page
     * a window, which is what keeps an incomplete page from being read as a set of deletions.
     */
    var unplaceableNextEvent: Boolean = false

    /** Reports the account's main share as locked, which is a key no client on this side can open. */
    var shareLocked: Boolean = false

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
            if (remembersWrites) {
                uploadRevisionFor(path)?.let { revision ->
                    storedBlocks["$revision/$uploadIndex"] = uploadedBlocks.last().blockPayload()
                }
            }
            json(exchange, 200, buildJsonObject { put("Code", 1000) })
            return
        }

        val committed = committedBlockFor(path)
        if (committed != null) {
            exchange.responseHeaders.add("Content-Type", "application/octet-stream")
            exchange.sendResponseHeaders(200, committed.size.toLong())
            exchange.responseBody.use { it.write(committed) }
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
     * An upload URL is this server's own (`/upload/blocks/{revisionID}/{index}`) rather than one a revision declares, so
     * an upload cannot be mistaken for a download of the recorded blocks — and the revision in the path is what lets a
     * remembered upload be filed under the revision whose commit will serve it back.
     */
    private fun uploadIndexFor(method: String, path: String): Int? = if (
        method == "POST" && path.startsWith("/upload/blocks/")
    ) {
        path.substringAfterLast('/').toIntOrNull()
    } else {
        null
    }

    /** The revision an upload URL names, which is the one whose commit will declare this block. */
    private fun uploadRevisionFor(path: String): String? = if (path.startsWith("/upload/blocks/")) {
        path.removePrefix("/upload/blocks/").substringBeforeLast('/').takeIf { it.isNotEmpty() }
    } else {
        null
    }

    /**
     * The writes Proton accepts, answered with the ids a client then addresses.
     *
     * Each body is the shape the API's own document declares, cut down to the fields this client sends: a create names
     * the link and, for a file, the draft revision its blocks go into; a block request is answered with one place per
     * block it named; a commit is answered with the code Proton answers it with. What is *kept* rather than answered is
     * [remembersWrites]' business: a link body as the client described it, the revision a commit declared, a move's new
     * parent and name, and the trash.
     */
    private fun write(method: String, path: String, request: Request): JsonObject? = when {
        method == "POST" && Regex("/drive/v2/volumes/[^/]+/folders").matches(path) -> {
            val linkId = "$CREATED_FOLDER-${++createdFolders}"
            if (remembersWrites) {
                storedLinks[linkId] = createdLink(linkId, FOLDER_TYPE, request).also { recordEvent(CREATED, it) }
            }
            buildJsonObject { put("Folder", buildJsonObject { put("ID", linkId) }) }
        }
        method == "POST" && Regex("/drive/v2/volumes/[^/]+/links").matches(path) -> linkDetails(request)
        method == "POST" && Regex("/drive/v2/volumes/[^/]+/files").matches(path) -> {
            val n = ++createdFiles
            val linkId = "$CREATED_FILE-$n"
            val revisionId = "$CREATED_REVISION-$n"
            if (remembersWrites) {
                storedLinks[linkId] = createdLink(linkId, FILE_TYPE, request).also { recordEvent(CREATED, it) }
            }
            buildJsonObject {
                put(
                    "File",
                    buildJsonObject {
                        put("ID", linkId)
                        put("RevisionID", revisionId)
                    },
                )
            }
        }
        method == "POST" && Regex("/drive/v2/volumes/[^/]+/files/[^/]+/revisions").matches(path) -> buildJsonObject {
            put("Revision", buildJsonObject { put("ID", "$DRAFT_REVISION-${++draftRevisions}") })
        }
        method == "PUT" && Regex("/drive/v2/volumes/[^/]+/files/[^/]+/revisions/[^/]+").matches(path) ->
            committed(path, request)
        method == "DELETE" && Regex("/drive/v2/volumes/[^/]+/files/[^/]+/revisions/[^/]+").matches(path) ->
            deletedDraftRevision(path)
        method == "DELETE" && Regex("/drive/v2/volumes/[^/]+/files/[^/]+\$").matches(path) -> deletedDraftNode(path)
        method == "POST" && path == "/drive/blocks" -> uploadLinks(request)
        method == "POST" && Regex("/drive/v2/volumes/[^/]+/trash_multiple").matches(path) ->
            trashed(request)
        method == "PUT" && Regex("/drive/v2/volumes/[^/]+/links/[^/]+/move").matches(path) ->
            moved(path, request)
        else -> null
    }

    /**
     * One answer per link the trash request named.
     *
     * The envelope's own code is `1001`, as Proton's `MultiResponsesPerLinkFactory` declares: the request went through,
     * and each link has an answer of its own.
     */
    /** A draft revision deleted before it committed, which leaves the file reading as it did and frees its blocks. */
    /**
     * The active revision body a remembered link carries.
     *
     * What a commit left is the only place the two ways of writing one file can be compared: the block digests it declares
     * are the value the manifest signature covers, and the attributes are sealed per file, so a test that compares what
     * went on the wire reads this rather than an attribute ciphertext.
     */
    fun activeRevisionOf(linkId: String): JsonObject? =
        storedLinks[linkId]?.get("FileProperties")?.jsonObject?.get("ActiveRevision")?.jsonObject

    private fun deletedDraftRevision(path: String): JsonObject {
        if (remembersWrites) {
            val revisionId = path.substringAfterLast('/')
            declaredBlocks.remove(revisionId)
            storedBlocks.keys.removeAll { key -> key.startsWith("$revisionId/") }
        }
        return buildJsonObject { put("Code", 1000) }
    }

    /** The node a draft made, deleted with it so a create that never committed leaves no name in the tree. */
    private fun deletedDraftNode(path: String): JsonObject {
        if (remembersWrites) {
            storedLinks.remove(path.substringAfterLast('/'))
        }
        return buildJsonObject { put("Code", 1000) }
    }

    private fun trashed(request: Request): JsonObject {
        val linkIds = request.jsonBody()["LinkIDs"]?.jsonArray ?: JsonArray(emptyList())
        if (remembersWrites) {
            linkIds.forEach { element ->
                val linkId = element.jsonPrimitive.content
                storedLinks[linkId]?.let { recordEvent(DELETED, it) }
                trashedLinks += linkId.withDescendants()
            }
        }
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
     * A link the service was told to move, put where it was sent.
     *
     * A move carries the same three values a create does — parent, encrypted name, node passphrase — so the remembered
     * link is rewritten from the request and nothing is re-encrypted here: whether the new name reads back under the new
     * parent's hash key is the client's claim to make, and a server that checked it would be a second implementation of
     * the cryptography.
     *
     * A link the fixture holds is seeded into [storedLinks] by the rewrite rather than left alone: after a rename the
     * service answers the new body to every later read, and a mock that kept answering the recorded one would be a tree
     * that disagrees with the log it just reported.
     */
    private fun moved(path: String, request: Request): JsonObject {
        if (!remembersWrites) return buildJsonObject { put("Code", 1000) }
        val linkId = path.substringAfter("/links/").substringBefore('/')
        val body = request.jsonBody()
        val link = storedLinks[linkId] ?: fixtures.linkAt(linkId) ?: return buildJsonObject { put("Code", 1000) }
        val fields = link.toMutableMap()
        for (name in listOf("ParentLinkID", "Name", "NodePassphrase", "Hash")) {
            body[name]?.let { value -> fields[name] = value }
        }
        val moved = JsonObject(fields)
        storedLinks[linkId] = moved
        recordEvent(METADATA_UPDATED, moved, data = buildJsonObject { put("Name", moved.string("Name") ?: "") })
        return buildJsonObject { put("Code", 1000) }
    }

    /**
     * One place to put each block the request named, indexed as it asked.
     *
     * The index is echoed rather than counted here, because what a client sends is what Proton answers for and a mock
     * that renumbered would hide a client that got the order wrong. What a request adds to the revision it names is
     * added rather than replaces: a whole-file upload asks for every block at once, and a streamed one asks as each
     * block fills, so a server that kept only the last answer would lose the blocks the commit has to declare.
     */
    private fun uploadLinks(request: Request): JsonObject {
        val body = request.jsonBody()
        val blocks = body["BlockList"]?.jsonArray ?: JsonArray(emptyList())
        val revisionId = body["RevisionID"]?.jsonPrimitive?.content.orEmpty()
        if (remembersWrites && revisionId.isNotEmpty()) {
            val asked = blocks.associate { element ->
                val block = element.jsonObject
                (block["Index"]?.jsonPrimitive?.int ?: 0) to
                    (block["Hash"]?.jsonPrimitive?.content.orEmpty())
            }
            declaredBlocks[revisionId] = (declaredBlocks[revisionId].orEmpty().toMap() + asked)
                .toList()
                .sortedBy { entry -> entry.first }
        }
        return buildJsonObject {
            put(
                "UploadLinks",
                JsonArray(
                    blocks.map { element ->
                        val index = element.jsonObject["Index"]?.jsonPrimitive?.int ?: 0
                        buildJsonObject {
                            put("Index", index)
                            put("Token", "upload-token-$index")
                            put(
                                "BareURL",
                                "$baseUrl/upload/blocks/" +
                                    (revisionId.ifEmpty { "draft" }) + "/$index",
                            )
                        }
                    },
                ),
            )
        }
    }

    /**
     * A link body as the client's own create described it, kept for a server that remembers.
     *
     * Every field is taken from the request, including the ones nothing here can read — the name, the key, the
     * passphrase and the hash are the client's values, and a later read hands them back unchanged. Nothing checks them,
     * because the check that matters is the one the client makes when it reads them again.
     */
    private fun createdLink(linkId: String, type: Int, request: Request): JsonObject {
        val body = request.jsonBody()
        fun field(name: String): String = body[name]?.jsonPrimitive?.content.orEmpty()
        return buildJsonObject {
            put("LinkID", linkId)
            put("ParentLinkID", field("ParentLinkID"))
            put("Type", type)
            put("Name", field("Name"))
            put("Hash", field("Hash"))
            put("Size", 0)
            put("State", 1)
            put("CreateTime", 1_700_000_000)
            put("ModifyTime", 1_700_000_000)
            put("NodeKey", field("NodeKey"))
            put("NodePassphrase", field("NodePassphrase"))
            put("NodePassphraseSignature", field("NodePassphraseSignature"))
            if (type == FOLDER_TYPE) {
                put("FolderProperties", buildJsonObject { put("NodeHashKey", field("NodeHashKey")) })
            } else {
                put(
                    "FileProperties",
                    buildJsonObject {
                        put("ContentKeyPacket", field("ContentKeyPacket"))
                        put("ContentKeyPacketSignature", field("ContentKeyPacketSignature"))
                    },
                )
            }
        }
    }

    /**
     * A commit, which makes the draft revision the file's active one.
     *
     * The revision body is assembled from the two things the client already said: the digests it declared when it asked
     * where the blocks go, and the manifest and attributes it is committing now. The indices are renumbered from 0
     * because that is how a committed revision is numbered, while an upload numbers its blocks from 1 — which is why the
     * URL a committed block is fetched from still names the upload's own number: they are two namespaces, and this
     * server keeps its bytes under the one that arrived.
     */
    private fun committed(path: String, request: Request): JsonObject {
        if (!remembersWrites) return buildJsonObject { put("Code", 1000) }
        val segments = path.split('/')
        val fileId = segments[segments.size - 3]
        val revisionId = segments.last()
        val body = request.jsonBody()
        val declared = declaredBlocks[revisionId].orEmpty()
        val blocks = declared.mapIndexed { position, entry ->
            buildJsonObject {
                put("Index", position)
                put("BareURL", "$baseUrl/committed/$revisionId/${entry.first}")
                put("Token", "committed-token-$position")
                put("Hash", digestOfStoredBlock(revisionId, entry.first) ?: entry.second)
            }
        }
        val revision = buildJsonObject {
            put("ID", revisionId)
            put("CreateTime", 1_700_000_000)
            put("State", 1)
            put("ManifestSignature", body["ManifestSignature"]?.jsonPrimitive?.content.orEmpty())
            put("SignatureEmail", body["SignatureAddress"]?.jsonPrimitive?.content.orEmpty())
            put("Thumbnail", 0)
            put("ThumbnailHash", "")
            put("XAttr", body["XAttr"]?.jsonPrimitive?.content.orEmpty())
            put("Blocks", JsonArray(blocks))
        }
        committedRevisions[revisionId] = revision
        storedLinks[fileId]?.let { link ->
            storedLinks[fileId] = withActiveRevision(link, revision).also { recordEvent(UPDATED, it) }
        }
        return buildJsonObject { put("Code", 1000) }
    }

    /** The same link with [revision] as its active one. */
    private fun withActiveRevision(link: JsonObject, revision: JsonObject): JsonObject {
        val properties = link["FileProperties"]?.jsonObject ?: JsonObject(emptyMap())
        val replaced = properties.toMutableMap()
        replaced["ActiveRevision"] = revision
        val linkFields = link.toMutableMap()
        linkFields["FileProperties"] = JsonObject(replaced)
        return JsonObject(linkFields)
    }

    /**
     * [linkId] and every remembered link below it.
     *
     * A trash takes the subtree in one request, so a server that remembered a tree has to forget a subtree in one step:
     * a child left behind would keep answering as a link whose parent no longer exists.
     */
    private fun String.withDescendants(): Set<String> {
        val out = mutableSetOf(this)
        var grown = true
        while (grown) {
            grown = false
            for ((id, link) in storedLinks) {
                if (id !in out && link.string("ParentLinkID") in out) {
                    out += id
                    grown = true
                }
            }
        }
        return out
    }

    /**
     * The share list, with the lock switch applied to it.
     *
     * Only the list: a lock is a property the service reports about a share's key, and the connection refuses on the
     * list, so a server that also locked the detail body would be measuring the same refusal twice.
     */
    private fun shares(): JsonElement {
        if (!shareLocked) return fixtures.shares["Shares"]!!
        return JsonArray(
            fixtures.shares["Shares"]!!.jsonArray.map { element ->
                val fields = element.jsonObject.toMutableMap()
                fields["Locked"] = JsonPrimitive(true)
                JsonObject(fields)
            },
        )
    }

    /** A committed block's ciphertext, or `null` when this path is not one. */
    /**
     * The digest of a block this server stored, which is what a committed revision declares.
     *
     * A legacy place request says the digest beside the block; a v2 one does not, and the digest a download checks has to
     * be the ciphertext's own either way. Reading it back from what was uploaded makes the answer the same for both
     * generations instead of trusting whichever body arrived.
     */
    private fun digestOfStoredBlock(revisionId: String, index: Int): String? =
        storedBlocks["$revisionId/$index"]?.let { bytes ->
            java.util.Base64.getEncoder().encodeToString(
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes),
            )
        }

    private fun committedBlockFor(path: String): ByteArray? {
        if (!path.startsWith("/committed/")) return null
        val rest = path.removePrefix("/committed/")
        return storedBlocks[rest]
    }

    /** The block a bare URL names, or `null` when this path is not one. */
    private fun blockIndexFor(path: String): Int? = fixtures.blocks
        .firstOrNull { it.bareUrl.removePrefix("/api") == path }
        ?.index

    private fun route(path: String, query: Map<String, String>): JsonObject? = when {
        Regex("/drive/v2/volumes/[^/]+/links/[^/]+/revisions/[^/]+/verification").matches(path) ->
            buildJsonObject {
                put("VerificationCode", "dmVyaWZpY2F0aW9uLWNvZGU=")
                put("ContentKeyPacket", "Y29udGVudC1rZXktcGFja2V0")
            }
        path == "/drive/shares" -> buildJsonObject { put("Shares", shares()) }
        Regex("/drive/shares/[^/]+").matches(path) ->
            buildJsonObject { put("Share", fixtures.shares["Share"]!!) }
        Regex("/drive/v2/volumes/[^/]+/folders/[^/]+/children").matches(path) -> children(path, query)
        Regex("/drive/v2/volumes/[^/]+/files/[^/]+/revisions/[^/]+").matches(path) -> {
            val revisionId = path.substringAfterLast('/')
            buildJsonObject {
                put("Revision", committedRevisions[revisionId] ?: fixtures.file["Revision"]!!)
            }
        }
        Regex("/drive/volumes/[^/]+/events/latest").matches(path) -> {
            val latest: JsonElement = if (remembersWrites) {
                JsonPrimitive("$lastEventId")
            } else {
                fixtures.events["latestEventID"]!!
            }
            buildJsonObject { put("EventID", latest) }
        }
        Regex("/drive/v2/volumes/[^/]+/events/[^/]+").matches(path) -> lightPage(events(path.substringAfterLast('/')))
        else -> null
    }

    /**
     * One page of a folder's children, as ids.
     *
     * The anchor is the last id of the page it came with, which is the shape the newer generation pages by: a request
     * that carries one starts after it, so a test measures the loop a client has to write rather than a page number it
     * was never given. [pageSize] is how many ids one page holds.
     */
    private fun children(path: String, query: Map<String, String>): JsonObject {
        val folderID = path.substringAfter("/folders/").substringBefore('/')
        val children = childrenOf(folderID)
        val anchor = query["AnchorID"]
        val after = if (anchor.isNullOrEmpty()) 0 else children.indexOfFirst { it.string("LinkID") == anchor } + 1
        val from = after.coerceAtMost(children.size)
        val page = children.subList(from, (from + pageSize).coerceAtMost(children.size))
        val more = from + page.size < children.size
        return buildJsonObject {
            put("LinkIDs", JsonArray(page.map { link -> JsonPrimitive(link.string("LinkID")!!) }))
            put("AnchorID", if (more) JsonPrimitive(page.last().string("LinkID")!!) else JsonNull)
            put("More", JsonPrimitive(more))
        }
    }

    /**
     * A link body by id, whether this run wrote it, a test added it, or the fixture holds it.
     *
     * This is what a light event sends a client to ask for: a rename or a move this run was told to make is already in
     * [storedLinks], so an event recorded before it reads the same way the service would — the node's body now.
     */
    private fun linkById(linkId: String): JsonObject? =
        storedLinks[linkId] ?: extraChildren.firstOrNull { it.string("LinkID") == linkId } ?: fixtures.linkAt(linkId)

    private fun childrenOf(folderID: String): List<JsonObject> =
        fixtures.tree.filter { it.string("ParentLinkID") == folderID } +
            extraChildren.filter { it.string("ParentLinkID") == folderID } +
            storedLinks.values
                .filter { it.string("LinkID") !in trashedLinks && it.string("ParentLinkID") == folderID }

    /**
     * The bodies of the links a request names, one per id it named.
     *
     * A link the server has never heard of is absent rather than invented, which is what a delete between a listing and
     * its fetch looks like from a client's side. What goes out is the newer generation's split of a link — every link's
     * own fields, then the part that belongs to a file or to a folder — built out of the flat link body the fixture
     * remembers, so one fixture still serves both shapes.
     */
    private fun linkDetails(request: Request): JsonObject {
        val ids = request.jsonBody()["LinkIDs"]?.jsonArray ?: JsonArray(emptyList())
        val details = ids.mapNotNull { element -> linkById(element.jsonPrimitive.content)?.let { link -> detailsOf(link) } }
        return buildJsonObject { put("Links", JsonArray(details)) }
    }

    /** One flat link body as the newer generation's link, file and folder parts. */
    private fun detailsOf(link: JsonObject): JsonObject {
        val file = link["FileProperties"] as? JsonObject
        val folder = link["FolderProperties"] as? JsonObject
        return buildJsonObject {
            put(
                "Link",
                buildJsonObject {
                    for (name in listOf("LinkID", "ParentLinkID", "Type", "State", "CreateTime", "ModifyTime")) {
                        link[name]?.let { value -> put(name, value) }
                    }
                    put("Name", link["Name"] ?: JsonPrimitive(""))
                    put("NameHash", link["Hash"] ?: JsonPrimitive(""))
                    for (name in listOf("NodeKey", "NodePassphrase", "NodePassphraseSignature")) {
                        link[name]?.let { value -> put(name, value) }
                    }
                },
            )
            if (file != null) {
                put(
                    "File",
                    buildJsonObject {
                        put("ContentKeyPacket", file["ContentKeyPacket"] ?: JsonPrimitive(""))
                        file["ContentKeyPacketSignature"]?.let { value -> put("ContentKeyPacketSignature", value) }
                        put("TotalEncryptedSize", link["Size"] ?: JsonPrimitive(0))
                        (file["ActiveRevision"] as? JsonObject)?.let { revision ->
                            put(
                                "ActiveRevision",
                                buildJsonObject {
                                    put("RevisionID", revision["ID"] ?: JsonPrimitive(""))
                                    put("EncryptedSize", link["Size"] ?: JsonPrimitive(0))
                                },
                            )
                        }
                    },
                )
            }
            if (folder != null) {
                put(
                    "Folder",
                    buildJsonObject { put("NodeHashKey", folder["NodeHashKey"] ?: JsonPrimitive("")) },
                )
            }
        }
    }

    /**
     * One page of a volume's events, or the "you are too far behind" answer.
     *
     * Proton does not reject a stale cursor with a status: it answers `Refresh: 1` and no events, which is what
     * tells a client to walk the tree again instead of believing it has missed nothing. A cursor the fixture
     * does not name is answered that way, which is what makes the case testable.
     *
     * A server that remembers answers from the events its writes produced instead: everything after [cursor] in one
     * page, because the four kinds of change this client acts on are few and the paging of a live log is not what a test
     * of the *run* is measuring. A cursor in [staleCursors] is answered the way an aged-out one is, which is the other
     * case a run has to survive.
     */
    private fun events(cursor: String): JsonObject {
        if (remembersWrites) {
            if (cursor in staleCursors) return refresh()
            val from = cursor.toLongOrNull() ?: return refresh()
            val after = recordedEvents.filter { (it["EventID"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L) > from }
            return buildJsonObject {
                put("EventID", "$lastEventId")
                put("Events", JsonArray(after))
                put("Refresh", 0)
                put("More", 0)
            }
        }
        val responses = fixtures.events["responses"]!!.jsonObject
        responses[cursor]?.let { return it.jsonObject }
        return refresh()
    }

    /**
     * One page of the log in the shape the newer endpoint answers it.
     *
     * What the server keeps is the older shape — the fixture was recorded from it, and a write records the body it was
     * told — so what goes out is that page with each event's link reduced to the id, the parent and the two flags. The
     * bodies are then a request the client makes for itself, which is the difference this shape is about.
     */
    private fun lightPage(body: JsonObject): JsonObject = buildJsonObject {
        put("Code", 1000)
        put("EventID", body["EventID"] ?: JsonPrimitive("0"))
        put("Refresh", JsonPrimitive(body["Refresh"]?.jsonPrimitive?.int == 1))
        put("More", JsonPrimitive(body["More"]?.jsonPrimitive?.int == 1))
        put("Events", JsonArray((body["Events"] as? JsonArray).orEmpty().map { event -> lightEvent(event.jsonObject) }))
    }

    private fun lightEvent(event: JsonObject): JsonObject {
        val link = event["Link"] as? JsonObject
        return buildJsonObject {
            put("EventID", event["EventID"] ?: JsonPrimitive("0"))
            put("EventType", event["EventType"] ?: JsonPrimitive(0))
            put(
                "Link",
                buildJsonObject {
                    put("LinkID", link?.get("LinkID") ?: JsonPrimitive(""))
                    link?.get("ParentLinkID")?.let { value -> put("ParentLinkID", value) }
                    put("IsShared", JsonPrimitive(false))
                    put("IsTrashed", JsonPrimitive(false))
                },
            )
        }
    }

    /** Proton's "your cursor is too old" answer: no events, and `Refresh: 1`. */
    private fun refresh(): JsonObject = buildJsonObject {
        put("EventID", "$lastEventId")
        put("Events", JsonArray(emptyList()))
        put("Refresh", 1)
        put("More", 0)
    }

    /**
     * Reports a remembered write the way the service's log does.
     *
     * The four types are `go-proton-api`'s `LinkEventType` values, and the body is a `LinkEvent`: the id the service
     * gave the event, the type, when it happened and the link. `Data.Name` is only on a rename, because that is the one
     * event whose meaning is a value the client sealed rather than a structural fact.
     */
    private fun recordEvent(type: Int, link: JsonObject, data: JsonObject? = null) {
        if (!remembersWrites) return
        val id = ++lastEventId
        val reported = if (unplaceableNextEvent) {
            unplaceableNextEvent = false
            JsonObject(link.toMutableMap().apply { this["LinkID"] = JsonPrimitive("unseen-link-$id") })
        } else {
            link
        }
        recordedEvents += buildJsonObject {
            put("EventID", "$id")
            put("EventType", type)
            put("CreateTime", 1_700_000_000)
            put("Link", reported)
            if (data != null) put("Data", data)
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

        /** `LinkType`/`Type` of a folder, as the recorded tree writes it. */
        const val FOLDER_TYPE: Int = 1

        /** `LinkType`/`Type` of a file, as the recorded tree writes it. */
        const val FILE_TYPE: Int = 2

        /** `go-proton-api`'s `LinkEventType` values, which are what the event log reports. */
        const val DELETED: Int = 0
        const val CREATED: Int = 1
        const val UPDATED: Int = 2
        const val METADATA_UPDATED: Int = 3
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
