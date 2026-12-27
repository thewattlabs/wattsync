package wattsync.core.filen

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.KeyPairGenerator
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class MockFilenServer(
    val authVersion: Int = 2,
    previousMasterKey: String? = null,
) {
    val email = "user@example.com"
    val password = "correct horse battery staple"
    val apiKey = "test-api-key"
    val crypto = JniFilenCrypto()
    var lastAuthorization: String? = null
        private set

    /**
     * Answers 403 to every folder listing below the root.
     *
     * This is how the conformance suite produces a path that exists but cannot be read: the root
     * listing keeps working, so the rest of the contract can still be asserted around it.
     */
    var denyNonRootFolderListing: Boolean = false

    /** Reports no children, so a test can reach the code that asks the server directly. */
    var hideItemsFromListings: Boolean = false
    val requestLog = mutableListOf<String>()
    val lockOperations = mutableListOf<String>()
    val uploadedChunkIndices = mutableListOf<Int>()
    val downloadedChunkIndices = mutableListOf<Int>()
    var refuseLock: Boolean = false

    private val sharedUuids = mutableSetOf<String>()
    private val linkedUuids = mutableSetOf<String>()
    private val requestFailures = mutableMapOf<String, Int>()
    private var chunkFailures = 0

    /**
     * Answers 503 to every chunk upload at or after this index.
     *
     * A failure at a chosen chunk is what a mid-file failure looks like: everything before it is accepted, so a test
     * can assert what the server is left holding rather than only that the upload failed.
     */
    var failChunkUploadsFrom: Int? = null
    private var heldLock: String? = null
    private var raceFolderName: String? = null

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val items = mutableMapOf<String, MockItem>()
    private val pending = mutableMapOf<String, PendingUpload>()
    private val salt = if (authVersion == 3) {
        "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
    } else {
        "test-salt"
    }
    private val derived = if (authVersion == 1) null else crypto.deriveAuth(password, salt, authVersion)
    private val currentKey = if (authVersion == 3) crypto.randomHex(32) else derived?.encryptionKey.orEmpty()
    private val masterKeys = listOfNotNull(derived?.encryptionKey, previousMasterKey).joinToString("|")
    private val encryptedDek = if (authVersion == 3) {
        crypto.encryptMetadata(currentKey, derived?.encryptionKey.orEmpty(), 3)
    } else {
        ""
    }
    private val keyPair = if (authVersion == 3) {
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    } else {
        null
    }
    private val privateKey = keyPair?.let { Base64.getEncoder().encodeToString(it.private.encoded) }
    private val publicKey = keyPair?.let { Base64.getEncoder().encodeToString(it.public.encoded) }
    private val encryptedPrivateKey = privateKey?.let { crypto.encryptMetadata(it, currentKey, 3) }

    val url: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/") { exchange -> handle(exchange) }
        server.start()
    }

    fun close() {
        server.stop(0)
    }

    fun reencryptOnlyFileMetadata(oldKey: String) {
        val item = items.values.first { !it.directory }
        val plaintext = crypto.decryptMetadata(item.metadata, currentKey)
        item.metadata = crypto.encryptMetadata(plaintext, oldKey, 2)
    }

    fun corruptOnlyFileChunk() {
        val item = items.values.first { !it.directory && it.chunks.isNotEmpty() }
        val chunk = item.chunks.getValue(0)
        chunk[chunk.lastIndex] = (chunk.last().toInt() xor 1).toByte()
    }

    fun setOnlyFileVersion(version: Int) {
        items.values.first { !it.directory }.version = version
    }

    fun uuidOf(path: String): String {
        var parent = ROOT_UUID
        var uuid = ROOT_UUID
        for (segment in path.trim('/').split('/')) {
            val match = items.values.firstOrNull { it.parent == parent && nameOf(it) == segment }
                ?: throw IllegalStateException("no item at $path")
            uuid = match.uuid
            parent = match.uuid
        }
        return uuid
    }

    fun markShared(path: String) {
        sharedUuids.add(uuidOf(path))
    }

    fun markLinked(path: String) {
        linkedUuids.add(uuidOf(path))
    }

    /** Answers [times] requests to [path] with a 503 before it behaves again. */
    fun failRequests(path: String, times: Int) {
        requestFailures[path] = times
    }

    /** Answers [times] chunk uploads with a 503 before it behaves again. */
    fun failChunkUploads(times: Int) {
        chunkFailures = times
    }

    /**
     * Creates a folder named [name] the moment the backend asks whether it exists, as another
     * filen client racing the same create would.
     */
    fun winTheRaceToCreate(name: String) {
        raceFolderName = name
    }

    /** Creates a folder the backend has not seen, as another filen client would. */
    fun createFolderBehindTheBackend(parentPath: String, name: String) {
        val parent = if (parentPath.isEmpty() || parentPath == ROOT_UUID) ROOT_UUID else uuidOf(parentPath)
        items["behind-${items.size}"] = MockItem(
            "behind-${items.size}",
            parent,
            directory = true,
            metadata = crypto.encryptMetadata("""{"name":"$name"}""", currentKey, authVersion),
            nameHashed = hashed(name),
            version = 2,
        )
    }

    private fun hashed(name: String): String =
        if (authVersion == 3) {
            crypto.hashName(name, 3, crypto.deriveHmacKey(privateKey!!))
        } else {
            crypto.hashName(name, authVersion, null)
        }

    private fun namesByUuid(): Map<String, String> = items.values.associate { item ->
        item.uuid to Json.parseToJsonElement(crypto.decryptMetadata(item.metadata, currentKey))
            .jsonObject.getValue("name").jsonPrimitive.content
    }

    private fun nameOf(item: MockItem): String =
        namesByUuid().getValue(item.uuid)

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val method = exchange.requestMethod
        lastAuthorization = exchange.requestHeaders.getFirst("Authorization")
        requestLog.add("$method $path")
        try {
            val body = exchange.requestBody.readBytes()
            val remaining = requestFailures[path] ?: 0
            if (remaining > 0) {
                requestFailures[path] = remaining - 1
                respond(
                    emptyMap(),
                    exchange,
                    success = false,
                    message = "injected failure",
                    code = "injected",
                    httpStatus = 503,
                )
                return
            }
            if (path != "/v3/auth/info" && path != "/v3/login" &&
                lastAuthorization != "Bearer $apiKey"
            ) {
                respond(emptyMap(), exchange, httpStatus = 401)
                return
            }
            when {
                path == "/v3/auth/info" -> respond(
                    buildJsonObject {
                        put("authVersion", authVersion)
                        put("salt", salt)
                    },
                    exchange,
                )
                path == "/v3/login" -> login(body, exchange)
                path == "/v3/user/masterKeys" -> masterKeys(body, exchange)
                path == "/v3/user/dek" -> respond(
                    buildJsonObject { put("dek", encryptedDek) },
                    exchange,
                )
                path == "/v3/user/keyPair/info" -> respond(
                    buildJsonObject {
                        put("privateKey", encryptedPrivateKey)
                        put("publicKey", publicKey)
                    },
                    exchange,
                )
                path == "/v3/user/baseFolder" -> respond(
                    buildJsonObject { put("uuid", ROOT_UUID) },
                    exchange,
                )
                path == "/v3/dir/content" -> directoryContent(body, exchange)
                path == "/v3/dir/create" -> createDirectory(body, exchange)
                path == "/v3/upload" -> upload(body, exchange)
                path == "/v3/upload/done" -> completeUpload(body, exchange, empty = false)
                path == "/v3/upload/empty" -> completeUpload(body, exchange, empty = true)
                path == "/v3/file/delete/permanent" || path == "/v3/file/trash" -> delete(body, exchange, directory = false)
                path == "/v3/dir/delete/permanent" || path == "/v3/dir/trash" -> delete(body, exchange, directory = true)
                path == "/v3/file/move" -> move(body, exchange, directory = false)
                path == "/v3/dir/move" -> move(body, exchange, directory = true)
                path == "/v3/file/metadata" -> updateMetadata(body, exchange, directory = false)
                path == "/v3/dir/metadata" -> updateMetadata(body, exchange, directory = true)
                path == "/v3/file/exists" -> exists(body, exchange, directory = false)
                path == "/v3/dir/exists" -> exists(body, exchange, directory = true)
                path == "/v3/user/lock" -> lock(body, exchange)
                path == "/v3/item/shared" -> shareState(body, exchange)
                path == "/v3/item/linked" -> linkState(body, exchange)
                !path.startsWith("/v3/") -> download(path, exchange)
                else -> respond(emptyMap(), exchange, httpStatus = 404)
            }
        } catch (e: Exception) {
            respond(
                emptyMap(),
                exchange,
                success = false,
                message = e.message ?: "mock server error",
                code = "mock_error",
                httpStatus = 500,
            )
        } finally {
            exchange.close()
        }
    }

    private fun login(body: ByteArray, exchange: HttpExchange) {
        val request = parse(body)
        val valid = request.string("email") == email &&
            request.string("password") == derived?.derivedPassword &&
            request.string("authVersion").toInt() == authVersion
        if (!valid) {
            respond(emptyMap(), exchange, success = false, message = "invalid login", code = "invalid_login")
            return
        }
        respond(buildJsonObject { put("apiKey", apiKey) }, exchange)
    }

    private fun masterKeys(body: ByteArray, exchange: HttpExchange) {
        val request = parse(body)
        val supplied = crypto.decryptMetadata(request.string("masterKeys"), derived?.encryptionKey.orEmpty())
        if (supplied != derived?.encryptionKey) {
            respond(emptyMap(), exchange, success = false, message = "wrong master key", code = "wrong_key")
            return
        }
        respond(
            buildJsonObject {
                put("keys", crypto.encryptMetadata(masterKeys, derived?.encryptionKey.orEmpty(), 2))
            },
            exchange,
        )
    }

    private fun directoryContent(body: ByteArray, exchange: HttpExchange) {
        val uuid = parse(body).string("uuid")
        if (denyNonRootFolderListing && uuid != ROOT_UUID) {
            respond(emptyMap(), exchange, httpStatus = 403)
            return
        }
        val children = items.values.filter { it.parent == uuid && !hideItemsFromListings }
        val uploads = children.filter { !it.directory }.map { fileJson(it) }
        val folders = children.filter { it.directory }.map { folderJson(it) }
        respond(
            buildJsonObject {
                putJsonArray("uploads", uploads)
                putJsonArray("folders", folders)
            },
            exchange,
        )
    }

    private fun createDirectory(body: ByteArray, exchange: HttpExchange) {
        val request = parse(body)
        val uuid = request.string("uuid")
        val parent = request.string("parent")
        val nameHashed = request.string("nameHashed")
        val existing = items.values.firstOrNull {
            it.directory && it.parent == parent && it.nameHashed == nameHashed
        }
        if (existing != null) {
            respond(buildJsonObject { put("uuid", existing.uuid) }, exchange)
            return
        }
        items[uuid] = MockItem(
            uuid,
            parent,
            directory = true,
            metadata = request.string("name"),
            nameHashed = nameHashed,
            version = 2,
        )
        respond(buildJsonObject { put("uuid", uuid) }, exchange)
    }

    private fun upload(body: ByteArray, exchange: HttpExchange) {
        if (chunkFailures > 0) {
            chunkFailures -= 1
            respond(
                emptyMap(),
                exchange,
                success = false,
                message = "injected chunk failure",
                code = "injected",
                httpStatus = 503,
            )
            return
        }
        val query = query(exchange)
        failChunkUploadsFrom?.let { first ->
            if (query.getValue("index").toInt() >= first) {
                respond(
                    emptyMap(),
                    exchange,
                    success = false,
                    message = "injected chunk failure",
                    code = "injected",
                    httpStatus = 503,
                )
                return
            }
        }
        if (query.getValue("hash") != crypto.sha512Hex(body)) {
            respond(emptyMap(), exchange, success = false, message = "hash mismatch", code = "hash_mismatch")
            return
        }
        val uuid = query.getValue("uuid")
        val upload = pending.getOrPut(uuid) {
            PendingUpload(query.getValue("parent"), query.getValue("uploadKey"))
        }
        if (upload.uploadKey != query.getValue("uploadKey")) {
            respond(emptyMap(), exchange, success = false, message = "upload key mismatch", code = "upload_key")
            return
        }
        val index = query.getValue("index").toInt()
        upload.chunks[index] = body
        uploadedChunkIndices.add(index)
        respond(
            buildJsonObject {
                put("bucket", "bucket")
                put("region", "region")
            },
            exchange,
        )
    }

    private fun completeUpload(body: ByteArray, exchange: HttpExchange, empty: Boolean) {
        val request = parse(body)
        val uuid = request.string("uuid")
        val chunks = if (empty) {
            mutableMapOf()
        } else {
            val upload = pending.remove(uuid)
                ?: throw IllegalStateException("missing pending upload")
            if (upload.uploadKey != request.string("uploadKey")) {
                throw IllegalStateException("upload key mismatch")
            }
            if (upload.chunks.size != request.string("chunks").toInt()) {
                throw IllegalStateException("chunk count mismatch")
            }
            upload.chunks
        }
        // filen stores a file per uuid: an upload naming an existing uuid edits that file, and a
        // fresh uuid adds a file even when the folder already holds the same name. Nothing here
        // may deduplicate by name, or the tests would pass over a server that does not.
        items[uuid] = MockItem(
            uuid,
            request.string("parent"),
            directory = false,
            metadata = request.string("metadata"),
            nameHashed = request.string("nameHashed"),
            version = request.string("version").toInt(),
            chunks = chunks,
            timestamp = items[uuid]?.timestamp ?: System.currentTimeMillis(),
        )
        respond(
            buildJsonObject {
                put("chunks", chunks.size)
                put("size", 0)
            },
            exchange,
        )
    }

    private fun exists(body: ByteArray, exchange: HttpExchange, directory: Boolean) {
        val request = parse(body)
        val parent = request.string("parent")
        val nameHashed = request.string("nameHashed")
        raceFolderName?.let { racing ->
            if (directory && hashed(racing) == nameHashed) {
                raceFolderName = null
                createFolderBehindTheBackend(parent, racing)
            }
        }
        val match = items.values.firstOrNull {
            it.parent == parent && it.directory == directory && it.nameHashed == nameHashed
        }
        respond(
            buildJsonObject {
                put("exists", match != null)
                if (match != null) put("uuid", match.uuid)
            },
            exchange,
        )
    }

    private fun lock(body: ByteArray, exchange: HttpExchange) {
        val request = parse(body)
        val type = request.string("type")
        val uuid = request.string("uuid")
        lockOperations.add(type)
        val acquired = type == "acquire" && !refuseLock && (heldLock == null || heldLock == uuid)
        if (acquired) heldLock = uuid
        val refreshed = type == "refresh" && heldLock == uuid
        val released = type == "release" && heldLock == uuid
        if (released) heldLock = null
        respond(
            buildJsonObject {
                put("acquired", acquired)
                put("refreshed", refreshed)
                put("released", released)
                put("resource", request.string("resource"))
            },
            exchange,
        )
    }

    private fun shareState(body: ByteArray, exchange: HttpExchange) {
        val uuid = parse(body).string("uuid")
        respond(
            buildJsonObject {
                put("sharing", sharedUuids.contains(uuid))
                put("users", JsonArray(emptyList()))
            },
            exchange,
        )
    }

    private fun linkState(body: ByteArray, exchange: HttpExchange) {
        val uuid = parse(body).string("uuid")
        respond(
            buildJsonObject {
                put("link", linkedUuids.contains(uuid))
                put("links", JsonArray(emptyList()))
            },
            exchange,
        )
    }

    private fun delete(body: ByteArray, exchange: HttpExchange, directory: Boolean) {
        val uuid = parse(body).string("uuid")
        val item = items[uuid] ?: throw IllegalStateException("missing item")
        if (item.directory != directory) throw IllegalStateException("item type mismatch")
        deleteRecursively(uuid)
        respond(emptyMap(), exchange)
    }

    private fun deleteRecursively(uuid: String) {
        items.remove(uuid)
        items.values.filter { it.parent == uuid }.toList().forEach { deleteRecursively(it.uuid) }
    }

    private fun move(body: ByteArray, exchange: HttpExchange, directory: Boolean) {
        val request = parse(body)
        val item = items.getValue(request.string("uuid"))
        if (item.directory != directory) throw IllegalStateException("item type mismatch")
        item.parent = request.string("to")
        respond(emptyMap(), exchange)
    }

    private fun updateMetadata(body: ByteArray, exchange: HttpExchange, directory: Boolean) {
        val request = parse(body)
        val item = items.getValue(request.string("uuid"))
        if (item.directory != directory) throw IllegalStateException("item type mismatch")
        item.metadata = request.string(if (directory) "name" else "metadata")
        item.nameHashed = request.string("nameHashed")
        respond(emptyMap(), exchange)
    }

    private fun download(path: String, exchange: HttpExchange) {
        val parts = path.trim('/').split('/')
        if (parts.size != 4) {
            respond(emptyMap(), exchange, httpStatus = 404)
            return
        }
        val item = items[parts[2]]
        val chunk = item?.chunks?.get(parts[3].toInt())
        if (item == null || chunk == null || item.region != parts[0] || item.bucket != parts[1]) {
            respond(emptyMap(), exchange, httpStatus = 404)
            return
        }
        downloadedChunkIndices.add(parts[3].toInt())
        exchange.sendResponseHeaders(200, chunk.size.toLong())
        exchange.responseBody.use { it.write(chunk) }
    }

    private fun fileJson(item: MockItem): JsonObject = buildJsonObject {
        put("uuid", item.uuid)
        put("metadata", item.metadata)
        put("rm", "rm")
        put("timestamp", item.timestamp)
        put("chunks", item.chunks.size)
        put("size", 0)
        put("bucket", item.bucket)
        put("region", item.region)
        put("parent", item.parent)
        put("version", item.version)
        put("favorited", 0)
    }

    private fun folderJson(item: MockItem): JsonObject = buildJsonObject {
        put("uuid", item.uuid)
        put("name", item.metadata)
        put("parent", item.parent)
        put("color", "")
        put("timestamp", item.timestamp)
        put("favorited", 0)
    }

    private fun parse(body: ByteArray): JsonObject =
        Json.parseToJsonElement(body.decodeToString()).jsonObject

    private fun query(exchange: HttpExchange): Map<String, String> =
        exchange.requestURI.rawQuery.split('&').associate { part ->
            val key = part.substringBefore('=')
            val value = part.substringAfter('=', "")
            URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(value, "UTF-8")
        }

    private fun respond(
        data: JsonElement,
        exchange: HttpExchange,
        success: Boolean = true,
        message: String = "OK",
        code: String = "OK",
        httpStatus: Int = 200,
    ) {
        val response = buildJsonObject {
            put("status", success)
            put("message", message)
            put("code", code)
            put("data", data)
        }
        val bytes = response.toString().encodeToByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(httpStatus, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun respond(
        data: Map<String, String>,
        exchange: HttpExchange,
        success: Boolean = true,
        message: String = "OK",
        code: String = "OK",
        httpStatus: Int = 200,
    ) = respond(JsonObject(data.mapValues { JsonPrimitive(it.value) }), exchange, success, message, code, httpStatus)

    private fun JsonObject.string(name: String): String = getValue(name).jsonPrimitive.content

    private fun JsonObjectBuilder.putJsonArray(name: String, values: List<JsonElement>) {
        put(name, JsonArray(values))
    }

    private class MockItem(
        val uuid: String,
        var parent: String,
        val directory: Boolean,
        var metadata: String,
        var nameHashed: String,
        var version: Int,
        val chunks: MutableMap<Int, ByteArray> = mutableMapOf(),
        val region: String = "region",
        val bucket: String = "bucket",
        val timestamp: Long = System.currentTimeMillis(),
    )

    private class PendingUpload(
        val parent: String,
        val uploadKey: String,
    ) {
        val chunks = mutableMapOf<Int, ByteArray>()
    }

    companion object {
        private const val ROOT_UUID = "root-uuid"
    }
}
