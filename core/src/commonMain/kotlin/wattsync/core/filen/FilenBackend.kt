package wattsync.core.filen

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlin.math.abs
import kotlin.time.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.BackendInputStream
import wattsync.core.spi.BackendOutputStream
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException

private class FilenApi(
    private val client: HttpClient,
    gatewayUrl: String,
) {
    private val gateway = gatewayUrl.trimEnd('/')
    var apiKey: String? = null

    suspend fun request(
        path: String,
        body: JsonElement? = null,
        method: HttpMethod = HttpMethod.Post,
        authorized: Boolean = true,
    ): JsonElement {
        val response = client.request("$gateway/v3$path") {
            this.method = method
            header(HttpHeaders.Accept, "application/json")
            if (authorized) {
                header(HttpHeaders.Authorization, "Bearer ${apiKey ?: throw BackendException("Filen API key is missing")}")
            }
            if (body != null) {
                header(HttpHeaders.ContentType, "application/json")
                setBody(body.toString())
            }
        }
        return parseEnvelope(response, path)
    }
}

private class FilenSession(
    val api: FilenApi,
    val authVersion: Int,
    val metadataVersion: Int,
    val fileVersion: Int,
    val currentEncryptionKey: String,
    val decryptionKeys: List<String>,
    val hmacKey: ByteArray?,
    val baseFolderUuid: String,
)

private class FilenItem(
    val uuid: String,
    var parent: String,
    var name: String,
    val isDirectory: Boolean,
    val size: Long = 0,
    val modifiedAtEpochMillis: Long? = null,
    val etag: String? = null,
    val region: String = "",
    val bucket: String = "",
    val chunks: Int = 0,
    val version: Int = 2,
    val fileKey: String = "",
    val mime: String = "application/octet-stream",
    val metadata: JsonObject = JsonObject(emptyMap()),
) {
    fun entry(path: String): FileEntry = FileEntry(
        path,
        isDirectory,
        if (isDirectory) null else size,
        modifiedAtEpochMillis,
        etag,
    )
}

class FilenLoginRejectedException(message: String, cause: Throwable? = null) :
    BackendException(message, cause)

class FilenBackend private constructor(
    private val client: HttpClient,
    private val crypto: FilenCrypto,
    private val session: FilenSession,
    ingestUrl: String,
    egestUrl: String,
) : Backend {
    private val ingest = ingestUrl.trimEnd('/')
    private val egest = egestUrl.trimEnd('/')
    private var rootUuid = session.baseFolderUuid

    override suspend fun list(path: String): List<FileEntry> {
        val normalized = Paths.normalize(path)
        val root = requireItem(normalized)
        if (!root.isDirectory) throw BackendException("not a directory: $path")
        val out = mutableListOf<FileEntry>()
        collect(root, "", out, mutableSetOf())
        return out
    }

    private suspend fun collect(
        directory: FilenItem,
        prefix: String,
        out: MutableList<FileEntry>,
        visited: MutableSet<String>,
    ) {
        if (!visited.add(directory.uuid)) {
            throw BackendException("Filen directory cycle detected at ${directory.uuid}")
        }
        for (child in readDirectory(directory.uuid)) {
            val path = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
            out.add(child.entry(path))
            if (child.isDirectory) collect(child, path, out, visited)
        }
    }

    override suspend fun metadata(path: String): FileMetadata {
        val item = requireItem(Paths.normalize(path))
        return FileMetadata(
            if (item.isDirectory) 0 else item.size,
            item.modifiedAtEpochMillis,
            item.etag,
            item.isDirectory,
        )
    }

    override suspend fun read(path: String): ByteArray {
        val item = requireReadableFile(path)
        if (item.size == 0L) return ByteArray(0)
        val out = ByteArray(item.size.toIntExact())
        var offset = 0
        for (index in 0 until item.chunks) {
            val decrypted = downloadChunk(item, index)
            if (offset + decrypted.size > out.size) {
                throw BackendException("Filen chunks exceed the decrypted file size")
            }
            decrypted.copyInto(out, offset)
            offset += decrypted.size
        }
        if (offset != out.size) {
            throw BackendException("Filen decrypted size $offset does not match metadata size ${out.size}")
        }
        return out
    }

    override suspend fun openInputStream(path: String): BackendInputStream =
        ChunkedFilenInputStream(requireReadableFile(path))

    private suspend fun requireReadableFile(path: String): FilenItem {
        val item = requireItem(Paths.normalize(path))
        if (item.isDirectory) throw BackendException("not a file: $path")
        if (item.version != 2 && item.version != 3) {
            throw BackendException("unsupported Filen file encryption version ${item.version}")
        }
        if (item.size > 0) {
            val expectedChunks = (item.size - 1) / CHUNK_SIZE + 1
            if (item.chunks.toLong() != expectedChunks) {
                throw BackendException(
                    "Filen chunk count ${item.chunks} does not match file size ${item.size}",
                )
            }
        }
        return item
    }

    private suspend fun downloadChunk(item: FilenItem, index: Int): ByteArray {
        val url = listOf(item.region, item.bucket, item.uuid, index.toString())
            .joinToString("/", prefix = "$egest/") { Paths.percentEncodeSegment(it) }
        val response = client.request(url) {
            method = HttpMethod.Get
            header(HttpHeaders.Authorization, "Bearer ${session.api.apiKey}")
        }
        if (response.status.value !in 200..299) {
            throw BackendException("Filen download chunk $index failed: HTTP ${response.status.value}")
        }
        return try {
            crypto.decryptData(response.body(), item.fileKey, item.version)
        } catch (e: Exception) {
            throw BackendException("Could not decrypt Filen file chunk $index", e)
        }
    }

    override suspend fun write(path: String, content: ByteArray) {
        val upload = startUpload(Paths.normalize(path), content.size.toLong())
        upload.write(content, 0, content.size)
        upload.finish()
    }

    override suspend fun openOutputStream(path: String, sizeBytes: Long?): BackendOutputStream {
        if (sizeBytes == null) {
            return super<Backend>.openOutputStream(path, sizeBytes)
        }
        val upload = startUpload(Paths.normalize(path), sizeBytes)
        return object : BackendOutputStream {
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                upload.write(buffer, offset, length)
            }

            override suspend fun close() {
                upload.finish()
            }
        }
    }

    private suspend fun startUpload(normalized: String, sizeBytes: Long): FilenUpload {
        if (normalized.isEmpty()) throw BackendException("cannot write the backend root")
        val parent = ensureDirectory(Paths.parent(normalized))
        val name = validatedName(Paths.name(normalized))
        val existing = findInDirectory(parent.uuid, name)
        if (existing?.isDirectory == true) {
            throw BackendException("a directory already exists at $normalized")
        }
        val fileKey = if (session.fileVersion == 3) {
            crypto.randomHex(32)
        } else {
            crypto.randomString(32)
        }
        return FilenUpload(
            parentUuid = parent.uuid,
            name = name,
            uuid = crypto.newUuid(),
            fileKey = fileKey,
            uploadKey = crypto.randomString(32),
            sizeBytes = sizeBytes,
            startedAt = Clock.System.now().toEpochMilliseconds(),
        )
    }

    /**
     * Uploads and hashes a file while the caller produces it, so a large upload costs one 1 MiB
     * chunk buffer plus the digests instead of a copy of the whole file.
     */
    private inner class FilenUpload(
        private val parentUuid: String,
        private val name: String,
        private val uuid: String,
        private val fileKey: String,
        private val uploadKey: String,
        private val sizeBytes: Long,
        private val startedAt: Long,
    ) : BackendOutputStream {
        private val hasher = crypto.newDataHasher()
        private val pending = ByteArray(CHUNK_SIZE)
        private var pendingSize = 0
        private var index = 0
        private var bucket = ""
        private var region = ""
        private var finished = false

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            var consumed = 0
            while (consumed < length) {
                val take = minOf(length - consumed, pending.size - pendingSize)
                buffer.copyInto(pending, pendingSize, offset + consumed, offset + consumed + take)
                pendingSize += take
                consumed += take
                hasher.update(pending.copyOfRange(pendingSize - take, pendingSize))
                if (pendingSize == pending.size) {
                    pushChunk(pending.copyOf(pendingSize))
                    pendingSize = 0
                }
            }
        }

        private suspend fun pushChunk(plaintext: ByteArray) {
            val encrypted = crypto.encryptData(plaintext, fileKey, session.fileVersion)
            val response = try {
                client.request("$ingest/v3/upload") {
                    method = HttpMethod.Post
                    header(HttpHeaders.Authorization, "Bearer ${session.api.apiKey}")
                    parameter("uuid", uuid)
                    parameter("index", index)
                    parameter("parent", parentUuid)
                    parameter("uploadKey", uploadKey)
                    parameter("hash", crypto.sha512Hex(encrypted))
                    setBody(encrypted)
                }
            } catch (e: Exception) {
                throw BackendException("Filen upload chunk $index failed", e)
            }
            val data = parseEnvelope(response, "/upload").jsonObject
            val chunkBucket = data.requiredString("bucket")
            val chunkRegion = data.requiredString("region")
            if (index == 0) {
                bucket = chunkBucket
                region = chunkRegion
            } else if (bucket != chunkBucket || region != chunkRegion) {
                throw BackendException("Filen changed bucket or region during an upload")
            }
            index++
        }

        override suspend fun close() {
            finish()
        }

        suspend fun finish() {
            if (finished) return
            finished = true
            if (pendingSize > 0) {
                pushChunk(pending.copyOf(pendingSize))
                pendingSize = 0
            }
            val (sha512, blake3) = hasher.finish()
            val mime = mimeType(name)
            val metadata = buildJsonObject {
                put("name", name)
                put("size", sizeBytes)
                put("mime", mime)
                put("key", fileKey)
                put("lastModified", startedAt)
                put("creation", startedAt)
                put("hash", sha512)
                put("blake3", blake3)
            }
            val encryptedMetadata = encryptCurrent(metadata.toString())
            val request = buildJsonObject {
                put("uuid", uuid)
                put("name", crypto.encryptMetadata(name, fileKey, session.metadataVersion))
                put("nameHashed", hashName(name))
                put("size", crypto.encryptMetadata(sizeBytes.toString(), fileKey, session.metadataVersion))
                put("parent", parentUuid)
                put("mime", crypto.encryptMetadata(mime, fileKey, session.metadataVersion))
                put("metadata", encryptedMetadata)
                put("version", session.fileVersion)
            }
            if (sizeBytes == 0L) {
                session.api.request("/upload/empty", request)
            } else {
                session.api.request(
                    "/upload/done",
                    JsonObject(
                        request + mapOf(
                            "chunks" to JsonPrimitive((sizeBytes + CHUNK_SIZE - 1) / CHUNK_SIZE),
                            "rm" to JsonPrimitive(crypto.randomString(32)),
                            "uploadKey" to JsonPrimitive(uploadKey),
                        ),
                    ),
                )
            }
        }
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot delete the backend root")
        val item = findItem(normalized) ?: return
        if (item.isDirectory && !recursive && readDirectory(item.uuid).isNotEmpty()) {
            throw BackendException("directory is not empty: $path")
        }
        trash(item)
    }

    /**
     * Deletions are recoverable: items go to the filen trash, never permanent delete, so a bug
     * in the sync engines cannot destroy data on the remote side.
     */
    private suspend fun trash(item: FilenItem) {
        val endpoint = if (item.isDirectory) "/dir/trash" else "/file/trash"
        session.api.request(endpoint, buildJsonObject { put("uuid", item.uuid) })
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val source = Paths.normalize(sourcePath)
        val target = Paths.normalize(targetPath)
        if (source.isEmpty() || target.isEmpty()) {
            throw BackendException("cannot move the backend root")
        }
        if (source == target) return
        val item = requireItem(source)
        val targetParent = ensureDirectory(Paths.parent(target))
        val targetName = validatedName(Paths.name(target))
        val existing = findInDirectory(targetParent.uuid, targetName)
        val parkedItem = existing?.takeIf { it.uuid != item.uuid }
        parkedItem?.let { rename(it, "$targetName$PARKED_SUFFIX") }
        if (item.parent != targetParent.uuid) {
            val endpoint = if (item.isDirectory) "/dir/move" else "/file/move"
            session.api.request(
                endpoint,
                buildJsonObject {
                    put("uuid", item.uuid)
                    put("to", targetParent.uuid)
                },
            )
            item.parent = targetParent.uuid
        }
        if (item.name != targetName) {
            rename(item, targetName)
        }
        if (parkedItem != null) {
            try {
                trash(parkedItem)
            } catch (e: Exception) {
                // The replacement is already in place; a parked item can be trashed later.
            }
        }
    }

    override suspend fun createDirectory(path: String) {
        ensureDirectory(Paths.normalize(path))
    }

    private suspend fun rename(item: FilenItem, newName: String) {
        val updatedMetadata = JsonObject(item.metadata + ("name" to JsonPrimitive(newName)))
        val nameHashed = hashName(newName)
        if (item.isDirectory) {
            session.api.request(
                "/dir/metadata",
                buildJsonObject {
                    put("uuid", item.uuid)
                    put("nameHashed", nameHashed)
                    put("name", encryptCurrent(updatedMetadata.toString()))
                },
            )
        } else {
            if (item.version != 2 && item.version != 3) {
                throw BackendException("unsupported Filen file encryption version ${item.version}")
            }
            session.api.request(
                "/file/metadata",
                buildJsonObject {
                    put("uuid", item.uuid)
                    put("name", crypto.encryptMetadata(newName, item.fileKey, session.metadataVersion))
                    put("nameHashed", nameHashed)
                    put("metadata", encryptCurrent(updatedMetadata.toString()))
                },
            )
        }
        item.name = newName
    }

    private suspend fun ensureDirectory(path: String): FilenItem {
        val normalized = Paths.normalize(path)
        var current = rootItem()
        if (normalized.isEmpty()) return current
        for (segment in normalized.split('/')) {
            val name = validatedName(segment)
            val existing = findInDirectory(current.uuid, name)
            current = when {
                existing == null -> createDirectoryItem(current.uuid, name)
                existing.isDirectory -> existing
                else -> throw BackendException("not a directory: $name")
            }
        }
        return current
    }

    private suspend fun createDirectoryItem(parentUuid: String, name: String): FilenItem {
        val uuid = crypto.newUuid()
        val now = Clock.System.now().toEpochMilliseconds()
        val metadata = buildJsonObject {
            put("name", name)
            put("creation", now)
        }
        val response = session.api.request(
            "/dir/create",
            buildJsonObject {
                put("uuid", uuid)
                put("name", encryptCurrent(metadata.toString()))
                put("nameHashed", hashName(name))
                put("parent", parentUuid)
            },
        ).jsonObject
        return FilenItem(
            response["uuid"]?.jsonPrimitive?.content?.ifEmpty { null } ?: uuid,
            parentUuid,
            name,
            isDirectory = true,
            modifiedAtEpochMillis = now,
            etag = uuid,
            metadata = metadata,
        )
    }

    private suspend fun requireItem(path: String): FilenItem =
        findItem(path) ?: throw NotFoundException("not found: $path")

    private suspend fun findItem(path: String): FilenItem? {
        val normalized = Paths.normalize(path)
        var current = rootItem()
        if (normalized.isEmpty()) return current
        val segments = normalized.split('/')
        for ((index, segment) in segments.withIndex()) {
            val match = findInDirectory(current.uuid, segment) ?: return null
            if (index == segments.lastIndex) return match
            if (!match.isDirectory) return null
            current = match
        }
        return null
    }

    private suspend fun findInDirectory(uuid: String, name: String): FilenItem? {
        val children = readDirectory(uuid)
        return children.firstOrNull { it.name == name }
            ?: children.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    private fun rootItem(): FilenItem = FilenItem(
        rootUuid,
        "",
        "",
        isDirectory = true,
        etag = rootUuid,
    )

    private suspend fun readDirectory(uuid: String): List<FilenItem> {
        val data = session.api.request(
            "/dir/content",
            buildJsonObject { put("uuid", uuid) },
        ).jsonObject
        val out = mutableListOf<FilenItem>()
        for (element in data["uploads"]?.jsonArray.orEmpty()) {
            val upload = element.jsonObject
            val metadata = decryptObject(upload.requiredString("metadata"))
            val name = validatedName(metadata.requiredString("name"))
            val version = upload["version"]?.jsonPrimitive?.content?.toIntOrNull()
                ?: throw BackendException("unsupported Filen file encryption version ${upload["version"]}")
            val modified = timestampToMillis(
                metadata.long("lastModified") ?: upload.long("timestamp"),
            )
            val hash = metadata["blake3"]?.jsonPrimitive?.content
                ?: metadata["hash"]?.jsonPrimitive?.content
            out.add(
                FilenItem(
                    uuid = upload.requiredString("uuid"),
                    parent = upload.requiredString("parent"),
                    name = name,
                    isDirectory = false,
                    size = metadata.long("size") ?: upload.long("size") ?: 0,
                    modifiedAtEpochMillis = modified,
                    etag = hash ?: upload.requiredString("uuid"),
                    region = upload["region"]?.jsonPrimitive?.content.orEmpty(),
                    bucket = upload["bucket"]?.jsonPrimitive?.content.orEmpty(),
                    chunks = upload["chunks"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
                    version = version,
                    fileKey = metadata.requiredString("key"),
                    mime = metadata["mime"]?.jsonPrimitive?.content
                        ?: "application/octet-stream",
                    metadata = metadata,
                ),
            )
        }
        for (element in data["folders"]?.jsonArray.orEmpty()) {
            val folder = element.jsonObject
            val encrypted = folder.requiredString("name")
            val metadata = if (encrypted == "default") {
                buildJsonObject { put("name", "Default") }
            } else {
                decryptObject(encrypted)
            }
            val name = validatedName(metadata.requiredString("name"))
            val modified = timestampToMillis(
                metadata.long("creation") ?: folder.long("timestamp"),
            )
            out.add(
                FilenItem(
                    uuid = folder.requiredString("uuid"),
                    parent = folder.requiredString("parent"),
                    name = name,
                    isDirectory = true,
                    modifiedAtEpochMillis = modified,
                    etag = folder.requiredString("uuid"),
                    metadata = metadata,
                ),
            )
        }
        return out
    }

    private fun decryptObject(encrypted: String): JsonObject {
        val plaintext = decrypt(encrypted)
        return try {
            Json.parseToJsonElement(plaintext).jsonObject
        } catch (e: Exception) {
            throw BackendException("Filen metadata is not a JSON object", e)
        }
    }

    private fun decrypt(encrypted: String): String {
        if (encrypted.startsWith("U2FsdGVk")) {
            throw BackendException("legacy Filen metadata version 1 is not supported")
        }
        var lastError: Exception? = null
        for (key in session.decryptionKeys) {
            try {
                return crypto.decryptMetadata(encrypted, key)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw BackendException("Could not decrypt Filen metadata with any account key", lastError)
    }

    private fun encryptCurrent(plaintext: String): String =
        crypto.encryptMetadata(plaintext, session.currentEncryptionKey, session.metadataVersion)

    private fun hashName(name: String): String =
        crypto.hashName(name, session.authVersion, session.hmacKey)

    private fun timestampToMillis(timestamp: Long?): Long? {
        if (timestamp == null || timestamp <= 0) return null
        val now = Clock.System.now().toEpochMilliseconds()
        return if (abs(now - timestamp) < abs(now - timestamp * 1000)) {
            timestamp
        } else {
            timestamp * 1000
        }
    }

    private fun validatedName(name: String): String {
        if (name.isBlank() || name == "." || name == ".." || name.contains('/') ||
            name.any { it.isISOControl() }
        ) {
            throw BackendException("invalid Filen item name")
        }
        return name
    }

    private fun Long.toIntExact(): Int {
        if (this < 0 || this > Int.MAX_VALUE) {
            throw BackendException("file is too large for the current in-memory backend SPI: $this bytes")
        }
        return toInt()
    }

    private inner class ChunkedFilenInputStream(private val item: FilenItem) : BackendInputStream {
        private var plaintext = ByteArray(0)
        private var position = 0
        private var index = 0
        private var delivered = 0L
        private var exhausted = item.size == 0L

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            while (position >= plaintext.size) {
                if (exhausted || index >= item.chunks) {
                    if (!exhausted && delivered != item.size) {
                        throw BackendException(
                            "Filen delivered $delivered bytes, metadata says ${item.size}",
                        )
                    }
                    exhausted = true
                    return -1
                }
                plaintext = downloadChunk(item, index)
                position = 0
                index++
                delivered += plaintext.size
            }
            val count = minOf(length, plaintext.size - position)
            plaintext.copyInto(buffer, offset, position, position + count)
            position += count
            return count
        }

        override suspend fun close() = Unit
    }

    private fun mimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "txt" -> "text/plain"
        "json" -> "application/json"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "pdf" -> "application/pdf"
        "zip" -> "application/zip"
        "mp3" -> "audio/mpeg"
        "mp4" -> "video/mp4"
        else -> "application/octet-stream"
    }

    companion object {
        private const val CHUNK_SIZE = 1024 * 1024
        private const val PARKED_SUFFIX = ".wattsync-parked"

        suspend fun connect(
            client: HttpClient,
            crypto: FilenCrypto,
            email: String,
            password: String,
            twoFactorCode: String? = null,
            rootPath: String = "",
            gatewayUrl: String = "https://gateway.filen.io",
            ingestUrl: String = "https://ingest.filen.io",
            egestUrl: String = "https://egest.filen.io",
        ): FilenBackend {
            if (email.isBlank() || password.isEmpty()) {
                throw BackendException("Filen email and password are required")
            }
            val api = FilenApi(client, gatewayUrl)
            val info = api.request(
                "/auth/info",
                buildJsonObject { put("email", email) },
                authorized = false,
            ).jsonObject
            val authVersion = info.requiredString("authVersion").toIntOrNull()
                ?: throw BackendException("Filen returned an invalid auth version")
            if (authVersion != 2 && authVersion != 3) {
                throw BackendException("unsupported Filen auth version $authVersion")
            }
            val salt = info.requiredString("salt")
            val derived = try {
                crypto.deriveAuth(password, salt, authVersion)
            } catch (e: Exception) {
                throw BackendException("Could not derive Filen authentication keys", e)
            }
            val loginBody = buildJsonObject {
                put("email", email)
                put("password", derived.derivedPassword)
                if (!twoFactorCode.isNullOrBlank()) {
                    put("twoFactorCode", twoFactorCode)
                }
                put("authVersion", authVersion)
            }
            val login = try {
                api.request("/login", loginBody, authorized = false).jsonObject
            } catch (e: BackendException) {
                if (!twoFactorCode.isNullOrBlank()) throw e
                throw FilenLoginRejectedException(
                    "filen.io rejected the login for $email. Check the password; if the account uses " +
                        "two-factor authentication, enter the current code for this run. " +
                        "The server said: ${e.message}",
                    e,
                )
            }
            api.apiKey = login.requiredString("apiKey")

            var currentKey = derived.encryptionKey
            var decryptionKeys = listOf(currentKey)
            var hmacKey: ByteArray? = null
            if (authVersion == 2) {
                val encryptedCurrent = crypto.encryptMetadata(currentKey, currentKey, 2)
                val response = api.request(
                    "/user/masterKeys",
                    buildJsonObject { put("masterKeys", encryptedCurrent) },
                ).jsonObject
                val decrypted = decryptWithKey(response.requiredString("keys"), currentKey, crypto)
                decryptionKeys = (listOf(currentKey) + decrypted.split('|'))
                    .filter { it.isNotEmpty() }
                    .distinct()
            } else {
                val encryptedDek = api.request("/user/dek", method = HttpMethod.Get)
                    .jsonObject.requiredString("dek")
                val dek = decryptWithKey(encryptedDek, currentKey, crypto)
                currentKey = dek
                decryptionKeys = listOf(dek)
                val keyPair = api.request("/user/keyPair/info", method = HttpMethod.Get).jsonObject
                val privateKey = decryptWithKey(keyPair.requiredString("privateKey"), dek, crypto)
                hmacKey = try {
                    crypto.deriveHmacKey(privateKey)
                } catch (e: Exception) {
                    throw BackendException("Could not derive the Filen name-hash key", e)
                }
            }
            val baseFolder = api.request("/user/baseFolder", method = HttpMethod.Get)
                .jsonObject.requiredString("uuid")
            val session = FilenSession(
                api,
                authVersion,
                metadataVersion = authVersion,
                fileVersion = authVersion,
                currentEncryptionKey = currentKey,
                decryptionKeys = decryptionKeys,
                hmacKey = hmacKey,
                baseFolderUuid = baseFolder,
            )
            val backend = FilenBackend(client, crypto, session, ingestUrl, egestUrl)
            val normalizedRoot = Paths.normalize(rootPath)
            if (normalizedRoot.isNotEmpty()) {
                val root = backend.findItem(normalizedRoot)
                    ?: throw BackendException("Filen root path not found: $rootPath")
                if (!root.isDirectory) {
                    throw BackendException("Filen root path is not a directory: $rootPath")
                }
                backend.rootUuid = root.uuid
            }
            return backend
        }

        private fun decryptWithKey(encrypted: String, key: String, crypto: FilenCrypto): String = try {
            crypto.decryptMetadata(encrypted, key)
        } catch (e: Exception) {
            throw BackendException("Could not decrypt Filen account keys", e)
        }

    }
}

private suspend fun parseEnvelope(response: HttpResponse, path: String): JsonElement {
    val status = response.status.value
    val text = response.body<String>()
    if (status !in 200..299) {
        throw BackendException("Filen API $path failed: HTTP $status")
    }
    val root = try {
        Json.parseToJsonElement(text).jsonObject
    } catch (e: Exception) {
        throw BackendException("Filen API $path returned invalid JSON", e)
    }
    if (root["status"]?.jsonPrimitive?.content != "true") {
        val message = root["message"]?.jsonPrimitive?.content?.ifBlank { null }
            ?: "unknown error"
        val code = root["code"]?.jsonPrimitive?.content?.ifBlank { null }
        throw BackendException(
            "Filen API $path failed: $message${if (code != null) " ($code)" else ""}",
        )
    }
    return root["data"] ?: JsonNull
}

private fun JsonObject.requiredString(name: String): String =
    this[name]?.jsonPrimitive?.content?.ifEmpty { null }
        ?: throw BackendException("Filen response is missing $name")

private fun JsonObject.long(name: String): Long? =
    this[name]?.jsonPrimitive?.longOrNull ?: this[name]?.jsonPrimitive?.content?.toLongOrNull()
