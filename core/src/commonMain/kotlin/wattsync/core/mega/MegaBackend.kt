package wattsync.core.mega

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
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
import wattsync.core.spi.ValidationException

private const val DEFAULT_API_BASE = "https://g.api.mega.co.nz"
private const val ATTRIBUTE_KEY_LEN = 16

class MegaBackend private constructor(
    private val client: HttpClient,
    private val crypto: MegaCrypto,
    private val sessionId: String,
    private val masterKey: ByteArray,
    private val rootPath: String,
    private val apiBase: String,
) : Backend {

    private val json = Json { ignoreUnknownKeys = true }
    private val nodeCache = mutableMapOf<String, MegaNode>()
    private var pathToHandle = mutableMapOf<String, String>()
    private var handleToPath = mutableMapOf<String, String>()
    private var nodesFetched = false

    private data class MegaNode(
        val handle: String,
        val parentHandle: String?,
        val name: String,
        val isFolder: Boolean,
        val size: Long,
        val nodeKey: ByteArray?,
        val modifiedAt: Long?,
    )

    override suspend fun list(path: String): List<FileEntry> {
        ensureNodesFetched()
        val parentHandle = resolveHandle(path)
        return nodeCache.values
            .filter { it.parentHandle == parentHandle }
            .map { node ->
                val nodePath = if (path.isEmpty()) node.name else "$path/${node.name}"
                remember(nodePath, node.handle)
                FileEntry(
                    path = nodePath,
                    isDirectory = node.isFolder,
                    sizeBytes = if (node.isFolder) null else node.size,
                    modifiedAtEpochMillis = node.modifiedAt,
                    etag = null,
                )
            }
    }

    override suspend fun metadata(path: String): FileMetadata {
        ensureNodesFetched()
        val handle = resolveHandle(path)
        val node = nodeCache[handle]
            ?: throw NotFoundException("Node not found: $path")
        return FileMetadata(
            sizeBytes = node.size,
            modifiedAtEpochMillis = node.modifiedAt,
            etag = null,
            isDirectory = node.isFolder,
        )
    }

    override suspend fun read(path: String): ByteArray {
        ensureNodesFetched()
        val handle = resolveHandle(path)
        val node = nodeCache[handle]
            ?: throw NotFoundException("Node not found: $path")
        if (node.isFolder) {
            throw BackendException("Cannot read a directory: $path")
        }
        val nodeKey = node.nodeKey
            ?: throw BackendException("No node key for: $path")
        val url = requestDownloadUrl(handle)
        val response = client.request(url) {
            method = HttpMethod.Get
        }
        if (!response.status.isSuccess()) {
            throw BackendException("Download failed: ${response.status}")
        }
        val encrypted = response.body<ByteArray>()
        return crypto.aesCtrDecrypt(nodeKey, encrypted)
    }

    override suspend fun write(path: String, content: ByteArray) {
        ensureNodesFetched()
        val parentPath = Paths.parent(path)
        val name = Paths.name(path)
        val parentHandle = resolveHandle(parentPath)
        val nodeKey = crypto.generateNodeKey()
        val encrypted = crypto.aesCtrEncrypt(nodeKey, content)
        val uploadUrl = requestUploadUrl(encrypted.size.toLong())
        val uploadResponse = client.request(uploadUrl) {
            method = HttpMethod.Post
            header(HttpHeaders.ContentType, "application/octet-stream")
            setBody(encrypted)
        }
        if (!uploadResponse.status.isSuccess()) {
            throw BackendException("Upload failed: ${uploadResponse.status}")
        }
        val fileHandle = uploadResponse.body<String>().trim()
        val encryptedKey = crypto.aesEcbEncrypt(masterKey, nodeKey)
        val attributes = buildJsonObject { put("n", name) }.toString()
        val encryptedAttrs = crypto.encryptAttributes(
            attributeKey(nodeKey),
            attributes.encodeToByteArray(),
        )
        completeUpload(
            fileHandle,
            parentHandle,
            encryptedKey,
            encryptedAttrs,
            encrypted.size.toLong(),
        )
        val nodePath = if (parentPath.isEmpty()) name else "$parentPath/$name"
        remember(nodePath, fileHandle)
        nodeCache[fileHandle] = MegaNode(
            handle = fileHandle,
            parentHandle = parentHandle,
            name = name,
            isFolder = false,
            size = content.size.toLong(),
            nodeKey = nodeKey,
            modifiedAt = null,
        )
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        ensureNodesFetched()
        val handle = resolveHandle(path)
        val node = nodeCache[handle]
            ?: throw NotFoundException("Node not found: $path")
        if (node.isFolder && !recursive && hasChildren(handle)) {
            throw ValidationException("Refusing to delete a non-empty folder without recursive: $path")
        }
        apiRequest(buildJsonObject {
            put("a", "d")
            put("n", handle)
        })
        nodeCache.remove(handle)
        forget(handle)
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        ensureNodesFetched()
        val handle = resolveHandle(sourcePath)
        val targetParentPath = Paths.parent(targetPath)
        val targetName = Paths.name(targetPath)
        val targetParentHandle = resolveHandle(targetParentPath)
        val node = nodeCache[handle]
            ?: throw NotFoundException("Node not found: $sourcePath")
        val nodeKey = node.nodeKey ?: throw BackendException("No node key for: $sourcePath")
        val attributes = buildJsonObject { put("n", targetName) }.toString()
        val encryptedAttrs = crypto.encryptAttributes(
            attributeKey(nodeKey),
            attributes.encodeToByteArray(),
        )
        apiRequest(buildJsonObject {
            put("a", "m")
            put("n", handle)
            put("t", targetParentHandle)
            put("at", crypto.base64EncodeUrlsafe(encryptedAttrs))
        })
        val newPath = if (targetParentPath.isEmpty()) targetName else "$targetParentPath/$targetName"
        forget(handle)
        remember(newPath, handle)
        nodeCache[handle] = node.copy(
            parentHandle = targetParentHandle,
            name = targetName,
        )
    }

    override suspend fun createDirectory(path: String) {
        ensureNodesFetched()
        val parentPath = Paths.parent(path)
        val name = Paths.name(path)
        val parentHandle = resolveHandle(parentPath)
        val nodeKey = crypto.generateNodeKey()
        val encryptedKey = crypto.aesEcbEncrypt(masterKey, nodeKey)
        val attributes = buildJsonObject { put("n", name) }.toString()
        val encryptedAttrs = crypto.encryptAttributes(
            attributeKey(nodeKey),
            attributes.encodeToByteArray(),
        )
        val response = apiRequest(buildJsonObject {
            put("a", "p")
            put("t", parentHandle)
            put("n", buildJsonObject {
                put("k", crypto.base64EncodeUrlsafe(encryptedKey))
                put("at", crypto.base64EncodeUrlsafe(encryptedAttrs))
            })
        })
        val handle = response.jsonObject["f"]?.jsonArray?.firstOrNull()
            ?.jsonObject?.get("h")?.jsonPrimitive?.content
            ?: throw BackendException("CreateDirectory failed: no handle returned")
        val nodePath = if (parentPath.isEmpty()) name else "$parentPath/$name"
        remember(nodePath, handle)
        nodeCache[handle] = MegaNode(
            handle = handle,
            parentHandle = parentHandle,
            name = name,
            isFolder = true,
            size = 0,
            nodeKey = nodeKey,
            modifiedAt = null,
        )
    }

    /** Every path this backend answers is relative to the configured root, never to the account. */
    private fun scoped(path: String): String = Paths.normalize(Paths.join(rootPath, path))

    private fun resolveHandle(path: String): String =
        pathToHandle[scoped(path)] ?: throw NotFoundException("Path not found: $path")

    private fun remember(path: String, handle: String) {
        pathToHandle[scoped(path)] = handle
        handleToPath[handle] = path
    }

    private fun forget(handle: String) {
        val path = handleToPath.remove(handle) ?: return
        pathToHandle.remove(scoped(path))
    }

    private fun hasChildren(handle: String): Boolean =
        nodeCache.values.any { it.parentHandle == handle }

    /** Mega encrypts attributes with the first half of the node key, which is AES-128 regardless. */
    private fun attributeKey(nodeKey: ByteArray): ByteArray {
        if (nodeKey.size < ATTRIBUTE_KEY_LEN) {
            throw BackendException("Mega node key is too short to encrypt attributes")
        }
        return nodeKey.copyOf(ATTRIBUTE_KEY_LEN)
    }

    /**
     * The whole node tree is fetched once, and only a complete listing is accepted: a response
     * without `f` used to degrade into an empty tree, which makes every target file look deleted
     * to the engines. The flag is set last so a failed fetch is retried rather than remembered.
     */
    private suspend fun ensureNodesFetched() {
        if (nodesFetched) return
        val response = apiRequest(buildJsonObject {
            put("a", "f")
            put("c", 1)
        })
        val files = response.jsonObject["f"]?.jsonArray
            ?: throw BackendException("Mega node listing failed: the response carries no file list")

        val fetched = mutableMapOf<String, MegaNode>()
        for (file in files) {
            val obj = file.jsonObject
            val handle = obj["h"]?.jsonPrimitive?.content ?: continue
            val parentHandle = obj["p"]?.jsonPrimitive?.content
            val encryptedKey = obj["k"]?.jsonPrimitive?.content
            val encryptedAttrs = obj["at"]?.jsonPrimitive?.content
            val size = obj["s"]?.jsonPrimitive?.longOrNull ?: 0
            val modifiedAt = obj["ts"]?.jsonPrimitive?.longOrNull?.let { it * 1000 }
            val isFolder = obj["t"]?.jsonPrimitive?.content == "1"
            val nodeKey = encryptedKey?.let { key ->
                unwrapNodeKey(key) ?: throw BackendException(
                    "Mega node $handle carries a key this client cannot unwrap; shared nodes need RSA key exchange",
                )
            }
            // A node whose attributes cannot be read keeps its handle as a stable name, so a run
            // never invents a new path for it on every attempt.
            val name = nodeKey
                ?.let { key -> decryptName(key, encryptedAttrs) }
                ?: handle
            fetched[handle] = MegaNode(
                handle = handle,
                parentHandle = parentHandle,
                name = name,
                isFolder = isFolder,
                size = size,
                nodeKey = nodeKey,
                modifiedAt = modifiedAt,
            )
        }

        val root = fetched.values.firstOrNull { it.parentHandle == null }
            ?: throw BackendException("Mega node listing failed: no root node in the response")
        nodeCache.putAll(fetched)
        remember("", root.handle)
        nodesFetched = true
    }

    private fun unwrapNodeKey(encryptedKey: String): ByteArray? = try {
        val keyBase64 = encryptedKey.substringAfter(':')
        crypto.unwrapNodeKey(crypto.base64DecodeUrlsafe(keyBase64), masterKey)
    } catch (e: Exception) {
        null
    }

    private fun decryptName(nodeKey: ByteArray, encryptedAttrs: String?): String? {
        if (encryptedAttrs == null) return null
        return try {
            val decrypted = crypto.decryptAttributes(
                attributeKey(nodeKey),
                crypto.base64DecodeUrlsafe(encryptedAttrs),
            )
            json.parseToJsonElement(decrypted.decodeToString())
                .jsonObject["n"]?.jsonPrimitive?.content
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun requestDownloadUrl(handle: String): String {
        val response = apiRequest(buildJsonObject {
            put("a", "g")
            put("g", 1)
            put("n", handle)
        })
        return response.jsonObject["g"]?.jsonPrimitive?.content
            ?: throw BackendException("No download URL returned")
    }

    private suspend fun requestUploadUrl(size: Long): String {
        val response = apiRequest(buildJsonObject {
            put("a", "u")
            put("s", size)
        })
        return response.jsonObject["p"]?.jsonPrimitive?.content
            ?: throw BackendException("No upload URL returned")
    }

    private suspend fun completeUpload(
        fileHandle: String,
        parentHandle: String,
        encryptedKey: ByteArray,
        encryptedAttrs: ByteArray,
        size: Long,
    ) {
        apiRequest(buildJsonObject {
            put("a", "p")
            put("t", parentHandle)
            put("n", buildJsonObject {
                put("h", fileHandle)
                put("k", crypto.base64EncodeUrlsafe(encryptedKey))
                put("at", crypto.base64EncodeUrlsafe(encryptedAttrs))
                put("s", size)
            })
        })
    }

    private suspend fun apiRequest(body: JsonElement): JsonElement {
        val response = client.request("$apiBase/cs?id=${sessionId.encodeURLParameter()}") {
            method = HttpMethod.Post
            header(HttpHeaders.ContentType, "application/json")
            setBody("[${body}]")
        }
        if (!response.status.isSuccess()) {
            throw BackendException("Mega API error: ${response.status}")
        }
        val text = response.body<String>()
        val array = json.parseToJsonElement(text).jsonArray
        if (array.isEmpty()) {
            throw BackendException("Empty API response")
        }
        val first = array[0]
        if (first is kotlinx.serialization.json.JsonPrimitive && first.content.toIntOrNull() != null) {
            throw BackendException("Mega API error code: ${first.content}")
        }
        return first
    }

    companion object {
        suspend fun connect(
            client: HttpClient,
            crypto: MegaCrypto,
            email: String,
            password: String,
            rootPath: String = "/",
            apiBase: String = DEFAULT_API_BASE,
        ): MegaBackend {
            val masterKey = crypto.deriveMasterKey(email, password)
            val loginHash = crypto.deriveLoginHash(masterKey, email)
            val login = buildJsonObject {
                put("a", "us")
                put("user", email)
                put("uh", loginHash)
            }
            val response = client.request("$apiBase/cs") {
                method = HttpMethod.Post
                header(HttpHeaders.ContentType, "application/json")
                setBody("[$login]")
            }
            if (!response.status.isSuccess()) {
                throw BackendException("Mega login failed: ${response.status}")
            }
            val text = response.body<String>()
            val json = Json { ignoreUnknownKeys = true }
            val array = json.parseToJsonElement(text).jsonArray
            val result = array[0].jsonObject
            val errorCode = result["e"]?.jsonPrimitive?.content?.toIntOrNull()
            if (errorCode != null && errorCode != 0) {
                throw BackendException("Mega login error: $errorCode")
            }
            val sessionId = result["k"]?.jsonPrimitive?.content
                ?: throw BackendException("No session ID returned")
            return MegaBackend(client, crypto, sessionId, masterKey, rootPath, apiBase)
        }
    }
}
