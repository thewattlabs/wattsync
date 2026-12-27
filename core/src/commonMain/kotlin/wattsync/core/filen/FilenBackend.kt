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
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import wattsync.core.hash.DigestKind
import wattsync.core.hash.DigestSink
import wattsync.core.hash.Hasher
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.ContentWitness
import wattsync.core.spi.ProviderDigest
import wattsync.core.spi.ProviderDigestKind
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.Streaming

private val RETRYABLE_STATUSES = setOf(408, 429, 500, 502, 503, 504)

private class FilenApi(
    private val client: HttpClient,
    endpoints: FilenEndpoints,
    private val retry: FilenRetryPolicy,
) {
    private val gatewayHosts = FilenHostRotation(endpoints.gateway)
    private val ingestHosts = FilenHostRotation(endpoints.ingest)
    private val egestHosts = FilenHostRotation(endpoints.egest)
    var apiKey: String? = null

    suspend fun gateway(
        path: String,
        body: JsonElement? = null,
        method: HttpMethod = HttpMethod.Post,
        authorized: Boolean = true,
    ): JsonElement {
        val response = sendWithFailover(gatewayHosts) { host ->
            client.request("$host/v3$path") {
                this.method = method
                header(HttpHeaders.Accept, "application/json")
                if (authorized) {
                    header(HttpHeaders.Authorization, bearer())
                }
                if (body != null) {
                    header(HttpHeaders.ContentType, "application/json")
                    setBody(body.toString())
                }
            }
        }
        return parseEnvelope(response, path)
    }

    suspend fun uploadChunk(
        uuid: String,
        index: Int,
        parent: String,
        uploadKey: String,
        hash: String,
        content: ByteArray,
    ): JsonObject {
        val response = sendWithFailover(ingestHosts) { host ->
            client.request("$host/v3/upload") {
                method = HttpMethod.Post
                header(HttpHeaders.Authorization, bearer())
                parameter("uuid", uuid)
                parameter("index", index)
                parameter("parent", parent)
                parameter("uploadKey", uploadKey)
                parameter("hash", hash)
                setBody(content)
            }
        }
        return parseEnvelope(response, "/upload").jsonObject
    }

    suspend fun downloadChunk(region: String, bucket: String, uuid: String, index: Int): ByteArray {
        val response = sendWithFailover(egestHosts) { host ->
            val url = listOf(region, bucket, uuid, index.toString())
                .joinToString("/", prefix = "$host/") { Paths.percentEncodeSegment(it) }
            client.request(url) {
                method = HttpMethod.Get
                header(HttpHeaders.Authorization, bearer())
            }
        }
        if (response.status.value !in 200..299) {
            throw BackendException("Filen download chunk $index failed: HTTP ${response.status.value}")
        }
        return response.body()
    }

    private fun bearer(): String = "Bearer ${apiKey ?: throw BackendException("Filen API key is missing")}"

    private suspend fun sendWithFailover(
        hosts: FilenHostRotation,
        send: suspend (String) -> HttpResponse,
    ): HttpResponse {
        var lastResponse: HttpResponse? = null
        var transportFailure: Exception? = null
        for (host in hosts.ordered()) {
            for (attempt in 1..retry.attempts) {
                val response = try {
                    send(host)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    transportFailure = e
                    if (attempt < retry.attempts) delay(retry.delayMillis(attempt))
                    continue
                }
                hosts.prefer(host)
                if (response.status.value !in RETRYABLE_STATUSES) return response
                lastResponse = response
                if (attempt < retry.attempts) delay(retry.delayMillis(attempt))
            }
        }
        lastResponse?.let { return it }
        throw BackendException(
            "No filen host answered (${hosts.ordered().joinToString()})",
            transportFailure,
        )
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

class FilenBackend private constructor(
    private val crypto: FilenCrypto,
    private val session: FilenSession,
    private val retry: FilenRetryPolicy,
    private val hasher: Hasher,
) : Backend {
    private var rootUuid = session.baseFolderUuid

    /**
     * Whether a folder's items reach filen's share and public-link mirrors, keyed by uuid.
     *
     * A run writes into the same handful of folders over and over, and the probe costs two
     * requests, so it is asked once per folder.
     */
    private val connectedFolders = mutableMapOf<String, Boolean>()

    /**
     * filen publishes a digest of the plaintext in the file's own metadata, which is the strongest witness in
     * the tree: this app writes both a BLAKE3 and a SHA-512 into that metadata on upload, and filen's own
     * clients do the same, so a listing already carries the answer and a verify pass costs no content bytes.
     *
     * Which of the two a path answers with depends on the client that uploaded it, so the kind comes back with the
     * value: a 64-character hex digest is the BLAKE3 and a 128-character one is the SHA-512. Anything else — a
     * folder's uuid, an entry with no digest at all — is `null`, because "this provider has nothing for this path"
     * is a different answer from "it declares a digest".
     */
    override val contentWitness: ContentWitness = FilenContentWitness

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
        val item = requireStreamableFile(path)
        if (item.size == 0L) return ByteArray(0)
        val outputSize = item.size.toIntExact()
        val out = ByteArray(outputSize)
        var offset = 0
        for (index in 0 until item.chunks) {
            val decrypted = decryptChunk(item, index)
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

    /**
     * The file at [path], one decrypted chunk at a time.
     *
     * filen stores a file as 1 MiB chunks with a per-chunk key derivation, so the unit of streaming is the chunk the
     * server already serves: a source pulls chunk `n` when the caller reaches it, decrypts it, and serves the bytes out
     * of that one buffer. Nothing above one chunk plus the caller's buffer is ever held, which is the whole difference
     * from [read] — the bytes and the validation are the same.
     *
     * A chunk that fails to arrive or to decrypt is reported rather than retried inside the source: the engines retry
     * files, and a repeated chunk request would be the transport's retry, which this layer does not have. Closing a
     * source is free — nothing is held open between reads.
     */
    override val streaming: Streaming = object : Streaming {

        override suspend fun openSource(path: String): ByteSource = openChunkedSource(path)

        override suspend fun openSink(path: String): ByteSink = openChunkedSink(path)
    }

    private suspend fun openChunkedSource(path: String): ByteSource {
        val item = requireStreamableFile(path)
        return object : ByteSource {
            private var chunk: ByteArray = ByteArray(0)
            private var position = 0
            private var index = 0
            private var served = 0L

            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length <= 0) return 0
                while (position >= chunk.size) {
                    if (index >= item.chunks) return 0
                    chunk = decryptChunk(item, index)
                    position = 0
                    index++
                }
                val remaining = item.size - served
                if (remaining <= 0) return 0
                val take = minOf(length, chunk.size - position, remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                chunk.copyInto(buffer, offset, position, position + take)
                position += take
                served += take
                return take
            }

            override suspend fun close() = Unit
        }
    }

    /**
     * A file written one encrypted chunk at a time.
     *
     * Each 1 MiB of plaintext is encrypted and sent as it arrives, so the sink holds one chunk and the caller's buffer
     * and never the file. The plaintext digests filen publishes in its metadata — SHA-512 and BLAKE3 — are computed by
     * the stream as it passes and are finished once, before the file is announced.
     *
     * **A failed stream leaves nothing visible and nothing repairable.** `/upload/done` is what creates the file, so a
     * sink that fails before it (a refused chunk, a cancelled run) leaves the chunks already sent unreferenced on the
     * server and no item in the tree — the same state a failed [write] leaves today, and the reason the next run uploads
     * the file again from its first chunk. Nothing is parked and nothing needs repair: an unreferenced chunk costs
     * storage until filen's own garbage collection, and the tree never lists a half file.
     *
     * The drive-write lease is held from open to close, because a streamed upload is one long write as far as filen's
     * other clients are concerned — the reason [write] takes it for the call, taken here for the sink's lifetime.
     */
    private suspend fun openChunkedSink(path: String): ByteSink {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot write the backend root")
        val parent = ensureDirectory(Paths.parent(normalized))
        requireSyncable(parent.uuid, "the folder \"${label(parent)}\"")
        val name = validatedName(Paths.name(normalized))
        val existing = findInDirectory(parent.uuid, name)
        if (existing?.isDirectory == true) {
            throw BackendException("a directory already exists at $normalized")
        }
        requireNoUndiscoveredFile(parent.uuid, name, existing)

        val lease = acquireDriveLease()
        val uuid = crypto.newUuid()
        val fileVersion = session.fileVersion
        val fileKey = if (fileVersion == 3) crypto.randomHex(32) else crypto.randomAlphanumeric(32)
        val uploadKey = crypto.randomString(32)
        val created = Clock.System.now().toEpochMilliseconds()
        val mime = mimeType(name)
        val sha512 = hasher.incremental(DigestKind.SHA512)
        val blake3 = hasher.incremental(DigestKind.BLAKE3)
        val chunk = ByteArray(CHUNK_SIZE)
        var buffered = 0
        var total = 0L
        var chunks = 0
        var region: String? = null
        var bucket: String? = null
        var finished = false

        suspend fun sendChunk(content: ByteArray) {
            val encrypted = crypto.encryptData(content, fileKey, fileVersion)
            var lastFailure: Exception? = null
            for (pass in 1..UPLOAD_PASSES) {
                try {
                    val answer = session.api.uploadChunk(
                        uuid,
                        chunks,
                        parent.uuid,
                        uploadKey,
                        crypto.sha512Hex(encrypted),
                        encrypted,
                    )
                    val chunkRegion = answer.requiredString("region")
                    val chunkBucket = answer.requiredString("bucket")
                    if (region == null) {
                        region = chunkRegion
                        bucket = chunkBucket
                    } else if (region != chunkRegion || bucket != chunkBucket) {
                        throw BackendException("Filen changed bucket or region during an upload")
                    }
                    chunks++
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastFailure = e
                }
            }
            throw BackendException(
                "Filen upload of $uuid failed at chunk $chunks after $UPLOAD_PASSES passes; " +
                    "the chunks sent so far stay on the server and the file is not created",
                lastFailure,
            )
        }

        suspend fun announce(sha512Hex: String, blake3Hex: String) {
            val metadata = buildJsonObject {
                put("name", name)
                put("size", total)
                put("mime", mime)
                put("key", fileKey)
                put("lastModified", created)
                put("creation", created)
                put("hash", sha512Hex)
                put("blake3", blake3Hex)
            }
            val request = buildJsonObject {
                put("uuid", uuid)
                put("name", crypto.encryptMetadata(name, fileKey, session.metadataVersion))
                put("nameHashed", hashName(name))
                put("size", crypto.encryptMetadata(total.toString(), fileKey, session.metadataVersion))
                put("parent", parent.uuid)
                put("mime", crypto.encryptMetadata(mime, fileKey, session.metadataVersion))
                put("metadata", encryptCurrent(metadata.toString()))
                put("version", fileVersion)
            }
            if (total == 0L) {
                session.api.gateway("/upload/empty", request)
            } else {
                session.api.gateway(
                    "/upload/done",
                    JsonObject(
                        request + mapOf(
                            "chunks" to JsonPrimitive(chunks),
                            "rm" to JsonPrimitive(crypto.randomString(32)),
                            "uploadKey" to JsonPrimitive(uploadKey),
                        ),
                    ),
                )
            }
            existing?.let { trash(it) }
        }

        return object : ByteSink {
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                if (finished) throw BackendException("the stream to $normalized is already finished")
                var from = offset
                var remaining = length
                while (remaining > 0) {
                    val take = minOf(remaining, CHUNK_SIZE - buffered)
                    buffer.copyInto(chunk, buffered, from, from + take)
                    sha512.update(buffer, from, take)
                    blake3.update(buffer, from, take)
                    buffered += take
                    from += take
                    remaining -= take
                    total += take
                    if (buffered == CHUNK_SIZE) {
                        sendChunk(chunk)
                        buffered = 0
                    }
                }
            }

            override suspend fun flush() = Unit

            override suspend fun close() {
                if (finished) return
                finished = true
                try {
                    if (buffered > 0) sendChunk(chunk.copyOf(buffered))
                    announce(sha512.finishHex(), blake3.finishHex())
                } finally {
                    finishQuietly(sha512)
                    finishQuietly(blake3)
                    lease.release()
                }
            }

            override suspend fun abort() {
                if (finished) return
                finished = true
                finishQuietly(sha512)
                finishQuietly(blake3)
                lease.release()
            }
        }
    }

    /**
     * The file at [path] as a whole, validated before a single chunk is asked for.
     *
     * The refusals are [read]'s, made once: a folder is not a file, an encryption version this build cannot decrypt is
     * refused, and a chunk count that disagrees with the size means the tree and the metadata disagree — which is
     * reported rather than streamed, because a source that served the bytes anyway would be inventing the file.
     */
    private suspend fun requireStreamableFile(path: String): FilenItem {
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

    /**
     * Closes a digest sink that may already have been finished.
     *
     * [Hasher.incremental] hands back a sink holding a handle in `crypto-core`, and only [DigestSink.finishHex] closes
     * it — so both the path that announces the file and the path that abandons it finish both sinks. Finishing twice is
     * safe because the answer is cached; the second call here is what happens when the announcement failed halfway.
     */
    private fun finishQuietly(sink: DigestSink) {
        try {
            sink.finishHex()
        } catch (_: Exception) {
            // Nothing to do: the upload is already failing, or already announced, and the handle is what this was for.
        }
    }

    private suspend fun decryptChunk(item: FilenItem, index: Int): ByteArray {
        val encrypted = session.api.downloadChunk(item.region, item.bucket, item.uuid, index)
        return try {
            crypto.decryptData(encrypted, item.fileKey, item.version)
        } catch (e: Exception) {
            throw BackendException("Could not decrypt Filen file chunk $index", e)
        }
    }

    override suspend fun write(path: String, content: ByteArray) {
        withDriveLock { writeLocked(path, content) }
    }

    private suspend fun writeLocked(path: String, content: ByteArray) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot write the backend root")
        val parent = ensureDirectory(Paths.parent(normalized))
        requireSyncable(parent.uuid, "the folder \"${label(parent)}\"")
        val name = validatedName(Paths.name(normalized))
        val existing = findInDirectory(parent.uuid, name)
        if (existing?.isDirectory == true) {
            throw BackendException("a directory already exists at $normalized")
        }
        requireNoUndiscoveredFile(parent.uuid, name, existing)

        val uuid = crypto.newUuid()
        val fileVersion = session.fileVersion
        val fileKey = if (fileVersion == 3) crypto.randomHex(32) else crypto.randomAlphanumeric(32)
        val uploadKey = crypto.randomString(32)
        val now = Clock.System.now().toEpochMilliseconds()
        val mime = mimeType(name)

        if (content.isNotEmpty()) {
            uploadContent(uuid, parent.uuid, uploadKey, fileKey, fileVersion, content)
        }

        val metadata = buildJsonObject {
            put("name", name)
            put("size", content.size)
            put("mime", mime)
            put("key", fileKey)
            put("lastModified", now)
            put("creation", now)
            put("hash", crypto.sha512Hex(content))
            put("blake3", crypto.blake3Hex(content))
        }
        val request = buildJsonObject {
            put("uuid", uuid)
            put("name", crypto.encryptMetadata(name, fileKey, session.metadataVersion))
            put("nameHashed", hashName(name))
            put("size", crypto.encryptMetadata(content.size.toString(), fileKey, session.metadataVersion))
            put("parent", parent.uuid)
            put("mime", crypto.encryptMetadata(mime, fileKey, session.metadataVersion))
            put("metadata", encryptCurrent(metadata.toString()))
            put("version", fileVersion)
        }
        if (content.isEmpty()) {
            session.api.gateway("/upload/empty", request)
        } else {
            session.api.gateway(
                "/upload/done",
                JsonObject(
                    request + mapOf(
                        "chunks" to JsonPrimitive((content.size.toLong() + CHUNK_SIZE - 1) / CHUNK_SIZE),
                        "rm" to JsonPrimitive(crypto.randomString(32)),
                        "uploadKey" to JsonPrimitive(uploadKey),
                    ),
                ),
            )
        }
        existing?.let { trash(it) }
    }

    /**
     * Sends every chunk of [content] and reports the storage the server acknowledged.
     *
     * A chunk that fails is sent again in a second pass rather than abandoning the upload: the
     * server keeps the last write of each index, so re-sending only the unacknowledged ones is
     * cheap, and `upload/done` is not sent at all when any chunk stayed unacknowledged.
     */
    private suspend fun uploadContent(
        uuid: String,
        parentUuid: String,
        uploadKey: String,
        fileKey: String,
        fileVersion: Int,
        content: ByteArray,
    ) {
        val total = ((content.size.toLong() + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt()
        var region: String? = null
        var bucket: String? = null
        var pending = (0 until total).toList()
        for (pass in 1..UPLOAD_PASSES) {
            val failed = mutableListOf<Int>()
            for (index in pending) {
                val from = index * CHUNK_SIZE
                val to = minOf(content.size, from + CHUNK_SIZE)
                val encrypted = crypto.encryptData(content.copyOfRange(from, to), fileKey, fileVersion)
                val answer = try {
                    session.api.uploadChunk(
                        uuid,
                        index,
                        parentUuid,
                        uploadKey,
                        crypto.sha512Hex(encrypted),
                        encrypted,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (pass < UPLOAD_PASSES) {
                        failed.add(index)
                        continue
                    }
                    throw BackendException(
                        "Filen upload of $uuid failed at chunk $index after $pass passes; " +
                            "the chunks sent so far stay on the server and the file is not created",
                        e,
                    )
                }
                val chunkRegion = answer.requiredString("region")
                val chunkBucket = answer.requiredString("bucket")
                if (region == null) {
                    region = chunkRegion
                    bucket = chunkBucket
                } else if (region != chunkRegion || bucket != chunkBucket) {
                    throw BackendException("Filen changed bucket or region during an upload")
                }
            }
            if (failed.isEmpty()) return
            pending = failed
        }
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot delete the backend root")
        val item = findItem(normalized) ?: return
        if (item.isDirectory && !recursive && readDirectory(item.uuid).isNotEmpty()) {
            throw BackendException("directory is not empty: $path")
        }
        withDriveLock {
            if (item.parent.isNotEmpty()) {
                requireSyncable(item.parent, "the folder that holds $normalized")
            }
            if (item.isDirectory) {
                requireSyncable(item.uuid, "the folder $normalized")
            }
            trash(item)
        }
    }

    /**
     * Deletions are recoverable: items go to the filen trash, never permanent delete, so a bug
     * in the sync engines cannot destroy data on the remote side.
     */
    private suspend fun trash(item: FilenItem) {
        val endpoint = if (item.isDirectory) "/dir/trash" else "/file/trash"
        session.api.gateway(endpoint, buildJsonObject { put("uuid", item.uuid) })
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        withDriveLock { moveLocked(sourcePath, targetPath) }
    }

    private suspend fun moveLocked(sourcePath: String, targetPath: String) {
        val source = Paths.normalize(sourcePath)
        val target = Paths.normalize(targetPath)
        if (source.isEmpty() || target.isEmpty()) {
            throw BackendException("cannot move the backend root")
        }
        if (source == target) return
        val item = requireItem(source)
        if (item.parent.isNotEmpty()) {
            requireSyncable(item.parent, "the folder that holds $source")
        }
        if (item.isDirectory) {
            requireSyncable(item.uuid, "the folder $source")
        }
        val targetParent = ensureDirectory(Paths.parent(target))
        requireSyncable(targetParent.uuid, "the folder \"${label(targetParent)}\"")
        val targetName = validatedName(Paths.name(target))
        val existing = findInDirectory(targetParent.uuid, targetName)
        val parkedItem = existing?.takeIf { it.uuid != item.uuid }
        parkedItem?.let { rename(it, "$targetName$PARKED_SUFFIX") }
        if (item.parent != targetParent.uuid) {
            val endpoint = if (item.isDirectory) "/dir/move" else "/file/move"
            session.api.gateway(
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
                trashParked(parkedItem)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The replacement is in place; a parked copy is filtered from listings and can be
                // trashed later, so failing the completed move over it would only lose the result.
            }
        }
    }

    override suspend fun createDirectory(path: String) {
        val normalized = Paths.normalize(path)
        if (findItem(normalized) != null) return
        withDriveLock { ensureDirectory(normalized) }
    }

    private suspend fun rename(item: FilenItem, newName: String) {
        val updatedMetadata = JsonObject(item.metadata + ("name" to JsonPrimitive(newName)))
        val nameHashed = hashName(newName)
        if (item.isDirectory) {
            session.api.gateway(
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
            session.api.gateway(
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
        requireSyncable(parentUuid, "the folder that would hold \"$name\"")
        val nameHashed = hashName(name)
        val known = directoryExists(parentUuid, nameHashed)
        if (known != null) {
            return readDirectory(parentUuid).firstOrNull { it.uuid == known }
                ?: throw BackendException(
                    "Filen reports a folder named \"$name\" that its parent listing does not contain",
                )
        }
        val uuid = crypto.newUuid()
        val now = Clock.System.now().toEpochMilliseconds()
        val metadata = buildJsonObject {
            put("name", name)
            put("creation", now)
        }
        val response = session.api.gateway(
            "/dir/create",
            buildJsonObject {
                put("uuid", uuid)
                put("name", encryptCurrent(metadata.toString()))
                put("nameHashed", nameHashed)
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

    private suspend fun directoryExists(parentUuid: String, nameHashed: String): String? {
        val answer = session.api.gateway(
            "/dir/exists",
            buildJsonObject {
                put("parent", parentUuid)
                put("nameHashed", nameHashed)
            },
        ).jsonObject
        if (answer.boolean("exists") != true) return null
        return answer.stringOrNull("uuid")
            ?: throw BackendException("Filen reported an existing folder without its uuid")
    }

    private suspend fun requireNoUndiscoveredFile(
        parentUuid: String,
        name: String,
        resolved: FilenItem?,
    ) {
        val answer = session.api.gateway(
            "/file/exists",
            buildJsonObject {
                put("parent", parentUuid)
                put("nameHashed", hashName(name))
            },
        ).jsonObject
        if (answer.boolean("exists") != true) return
        val uuid = answer.stringOrNull("uuid")
            ?: throw BackendException("Filen reported an existing file without its uuid")
        if (uuid == resolved?.uuid) return
        throw BackendException(
            "a Filen file named \"$name\" exists but was not in the listing this run is working from; " +
                "run the pair again so the sync sees it",
        )
    }

    /**
     * Refuses to change a folder that reaches filen's shares or public links.
     *
     * filen keeps a share's item list and a link's tree as separate, per-recipient encrypted
     * copies, and its own clients rewrite those copies whenever an item is added, renamed or
     * moved. wattsync does not, so an item it wrote there would be missing from what everyone the
     * folder is shared with can see — a listing that looks fine locally and is wrong remotely.
     * Refusing is the only outcome that cannot be silently wrong.
     */
    private suspend fun requireSyncable(uuid: String, label: String) {
        if (!isConnected(uuid)) return
        throw BackendException(
            "Filen $label is shared or public-linked, and wattsync cannot keep a share's item list " +
                "in sync; move the sync root out of the share or unshare it first",
        )
    }

    private suspend fun isConnected(uuid: String): Boolean {
        connectedFolders[uuid]?.let { return it }
        val shared = session.api.gateway(
            "/item/shared",
            buildJsonObject { put("uuid", uuid) },
        ).jsonObject.boolean("sharing") == true
        val connected = shared || session.api.gateway(
            "/item/linked",
            buildJsonObject { put("uuid", uuid) },
        ).jsonObject.boolean("link") == true
        connectedFolders[uuid] = connected
        return connected
    }

    /**
     * Holds filen's drive lock for the duration of [block].
     *
     * Every current filen client takes `/v3/user/lock` with the `drive-write` resource before it
     * changes a folder, so a run that skipped it could interleave with the user's own app and
     * overwrite its rename or upload. The lease lasts 60 seconds and is refreshed while held; a
     * release that fails costs the account's other devices the rest of the lease and nothing else.
     */
    private suspend fun <T> withDriveLock(block: suspend () -> T): T {
        val lease = acquireDriveLease()
        try {
            return block()
        } finally {
            lease.release()
        }
    }

    /**
     * A held drive-write lease, refreshed until it is released.
     *
     * [release] is idempotent and never fails the work that already succeeded: the lease expires on its own, so a lost
     * release delays the account's other clients rather than leaving it locked. It lives apart from [withDriveLock]
     * because a streamed upload is not one call — the sink holds the lease from open to close, and a scope around the
     * call would release it while the stream is still going.
     */
    private class DriveLease(private val refresher: Job, private val releaseRequest: suspend () -> Unit) {

        suspend fun release() {
            refresher.cancel()
            try {
                releaseRequest()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The lease expires on its own; nothing is left to do about it here.
            }
        }
    }

    private suspend fun acquireDriveLease(): DriveLease {
        val uuid = crypto.newUuid()
        acquireDriveLock(uuid)
        val scope = CoroutineScope(SupervisorJob())
        val refresher = scope.launch {
            while (true) {
                delay(LOCK_REFRESH_MILLIS)
                val refreshed = try {
                    lockRequest(uuid, "refresh")
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Keep the keep-alive going: a transport failure says nothing about the lease,
                    // and the request layer has already retried it.
                    true
                }
                if (!refreshed) return@launch
            }
        }
        return DriveLease(refresher) {
            scope.cancel()
            lockRequest(uuid, "release")
        }
    }

    private suspend fun acquireDriveLock(uuid: String) {
        for (poll in 0 until retry.lockPolls) {
            if (lockRequest(uuid, "acquire")) return
            if (poll < retry.lockPolls - 1) delay(retry.delayMillis(poll + 1))
        }
        throw BackendException(
            "Another Filen client has been holding the account's write lock; " +
                "finish or close that app's sync and run this pair again",
        )
    }

    private suspend fun lockRequest(uuid: String, type: String): Boolean {
        val answer = session.api.gateway(
            "/user/lock",
            buildJsonObject {
                put("uuid", uuid)
                put("type", type)
                put("resource", DRIVE_LOCK_RESOURCE)
            },
        ).jsonObject
        return when (type) {
            "acquire" -> answer.boolean("acquired") == true
            "refresh" -> answer.boolean("refreshed") == true
            else -> answer.boolean("released") == true
        }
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
        val data = session.api.gateway(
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
                buildJsonObject {
                    put("name", "Default")
                    folder.long("timestamp")?.let { put("creation", it) }
                }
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

    private object FilenContentWitness : ContentWitness {

        override val kind: ProviderDigestKind = ProviderDigestKind.BLAKE3

        override val contentDerived: Boolean = true

        override suspend fun digest(entry: FileEntry): ProviderDigest? {
            val value = entry.etag?.takeIf { it.isNotBlank() } ?: return null
            val kind = when {
                value.length == BLAKE3_HEX_LENGTH && value.isHex() -> ProviderDigestKind.BLAKE3
                value.length == SHA512_HEX_LENGTH && value.isHex() -> ProviderDigestKind.SHA512
                else -> return null
            }
            return ProviderDigest(kind, value)
        }

        private fun String.isHex(): Boolean = all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    private fun hashName(name: String): String =
        crypto.hashName(name, session.authVersion, session.hmacKey)

    private fun label(item: FilenItem): String = item.name.ifEmpty { "the account root" }

    private suspend fun trashParked(parked: FilenItem) {
        val endpoint = if (parked.isDirectory) "/dir/trash" else "/file/trash"
        session.api.gateway(endpoint, buildJsonObject { put("uuid", parked.uuid) })
    }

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

    private fun mimeType(name: String): String =
        MIME_TYPES[name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

    companion object {

        private const val BLAKE3_HEX_LENGTH = 64
        private const val SHA512_HEX_LENGTH = 128

        private const val CHUNK_SIZE = 1024 * 1024
        private const val PARKED_SUFFIX = ".wattsync-parked"
        private const val UPLOAD_PASSES = 2
        private const val DRIVE_LOCK_RESOURCE = "drive-write"
        private const val LOCK_REFRESH_MILLIS = 20_000L

        private val MIME_TYPES = mapOf(
            "txt" to "text/plain",
            "md" to "text/markdown",
            "csv" to "text/csv",
            "html" to "text/html",
            "css" to "text/css",
            "js" to "text/javascript",
            "json" to "application/json",
            "xml" to "application/xml",
            "pdf" to "application/pdf",
            "zip" to "application/zip",
            "gz" to "application/gzip",
            "tar" to "application/x-tar",
            "7z" to "application/x-7z-compressed",
            "rar" to "application/vnd.rar",
            "doc" to "application/msword",
            "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "xls" to "application/vnd.ms-excel",
            "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "ppt" to "application/vnd.ms-powerpoint",
            "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "odt" to "application/vnd.oasis.opendocument.text",
            "ods" to "application/vnd.oasis.opendocument.spreadsheet",
            "epub" to "application/epub+zip",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "png" to "image/png",
            "gif" to "image/gif",
            "webp" to "image/webp",
            "bmp" to "image/bmp",
            "svg" to "image/svg+xml",
            "heic" to "image/heic",
            "tif" to "image/tiff",
            "tiff" to "image/tiff",
            "mp3" to "audio/mpeg",
            "m4a" to "audio/mp4",
            "flac" to "audio/flac",
            "ogg" to "audio/ogg",
            "wav" to "audio/wav",
            "opus" to "audio/opus",
            "mp4" to "video/mp4",
            "m4v" to "video/x-m4v",
            "mkv" to "video/x-matroska",
            "webm" to "video/webm",
            "mov" to "video/quicktime",
            "avi" to "video/x-msvideo",
            "apk" to "application/vnd.android.package-archive",
        )

        suspend fun connect(
            client: HttpClient,
            crypto: FilenCrypto,
            hasher: Hasher,
            email: String,
            password: String,
            twoFactorCode: String = "XXXXXX",
            rootPath: String = "",
            endpoints: FilenEndpoints = FilenEndpoints(),
            retry: FilenRetryPolicy = FilenRetryPolicy(),
        ): FilenBackend {
            if (email.isBlank() || password.isEmpty()) {
                throw BackendException("Filen email and password are required")
            }
            val api = FilenApi(client, endpoints, retry)
            val info = api.gateway(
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
            val login = api.gateway(
                "/login",
                buildJsonObject {
                    put("email", email)
                    put("password", derived.derivedPassword)
                    put("twoFactorCode", twoFactorCode.ifBlank { "XXXXXX" })
                    put("authVersion", authVersion)
                },
                authorized = false,
            ).jsonObject
            api.apiKey = login.requiredString("apiKey")

            var currentKey = derived.encryptionKey
            var decryptionKeys = listOf(currentKey)
            var hmacKey: ByteArray? = null
            if (authVersion == 2) {
                val encryptedCurrent = crypto.encryptMetadata(currentKey, currentKey, 2)
                val response = api.gateway(
                    "/user/masterKeys",
                    buildJsonObject { put("masterKeys", encryptedCurrent) },
                ).jsonObject
                val decrypted = decryptWithKey(response.requiredString("keys"), currentKey, crypto)
                decryptionKeys = (listOf(currentKey) + decrypted.split('|'))
                    .filter { it.isNotEmpty() }
                    .distinct()
            } else {
                val encryptedDek = api.gateway("/user/dek", method = HttpMethod.Get)
                    .jsonObject.requiredString("dek")
                val dek = decryptWithKey(encryptedDek, currentKey, crypto)
                currentKey = dek
                decryptionKeys = listOf(dek)
                val keyPair = api.gateway("/user/keyPair/info", method = HttpMethod.Get).jsonObject
                val privateKey = decryptWithKey(keyPair.requiredString("privateKey"), dek, crypto)
                hmacKey = try {
                    crypto.deriveHmacKey(privateKey)
                } catch (e: Exception) {
                    throw BackendException("Could not derive the Filen name-hash key", e)
                }
            }
            val baseFolder = api.gateway("/user/baseFolder", method = HttpMethod.Get)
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
            val backend = FilenBackend(crypto, session, retry, hasher)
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
        val detail = try {
            val failure = Json.parseToJsonElement(text).jsonObject
            listOfNotNull(failure.stringOrNull("message"), failure.stringOrNull("code"))
                .joinToString(" ")
        } catch (e: Exception) {
            throw BackendException("Filen API $path failed: HTTP $status", e)
        }
        throw BackendException(
            "Filen API $path failed: HTTP $status${if (detail.isEmpty()) "" else ": $detail"}",
        )
    }
    val root = try {
        Json.parseToJsonElement(text).jsonObject
    } catch (e: Exception) {
        throw BackendException("Filen API $path returned invalid JSON", e)
    }
    if (root["status"]?.jsonPrimitive?.content != "true") {
        val message = root.stringOrNull("message")
        val code = root.stringOrNull("code")
        throw BackendException(
            "Filen API $path failed: ${message ?: "unknown error"}${if (code != null) " ($code)" else ""}",
        )
    }
    return root["data"] ?: JsonNull
}

private fun JsonObject.requiredString(name: String): String =
    this[name]?.jsonPrimitive?.content?.ifEmpty { null }
        ?: throw BackendException("Filen response is missing $name")

private fun JsonObject.stringOrNull(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull?.ifEmpty { null }

private fun JsonObject.boolean(name: String): Boolean? =
    this[name]?.jsonPrimitive?.booleanOrNull
        ?: this[name]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()

private fun JsonObject.long(name: String): Long? =
    this[name]?.jsonPrimitive?.longOrNull ?: this[name]?.jsonPrimitive?.content?.toLongOrNull()
