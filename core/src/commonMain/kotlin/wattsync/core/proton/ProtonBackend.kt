package wattsync.core.proton

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.isSuccess
import kotlin.time.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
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
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException

private const val DEFAULT_API_BASE = "https://drive-api.proton.me"
private const val DEFAULT_AUTH_BASE = "https://account.proton.me/api"

@Serializable
private data class ProtonAuthInfo(
    @SerialName("Modulus") val modulus: String? = null,
    @SerialName("ServerEphemeral") val serverEphemeral: String? = null,
    @SerialName("Salt") val salt: String? = null,
)

@Serializable
private data class ProtonAuthResponse(
    @SerialName("AccessToken") val accessToken: String? = null,
    @SerialName("RefreshToken") val refreshToken: String? = null,
    @SerialName("UID") val uid: String? = null,
    @SerialName("Scope") val scope: String? = null,
)

@Serializable
private data class ProtonNode(
    @SerialName("NodeID") val nodeId: String,
    @SerialName("ParentNodeID") val parentNodeId: String? = null,
    @SerialName("Name") val name: String? = null,
    @SerialName("Type") val type: Int = 0,
    @SerialName("Size") val size: Long? = null,
    @SerialName("ModifiedAt") val modifiedAt: Long? = null,
    @SerialName("Digest") val digest: String? = null,
)

@Serializable
private data class ProtonNodeList(
    @SerialName("Nodes") val nodes: List<ProtonNode> = emptyList(),
)

class ProtonBackend private constructor(
    private val client: HttpClient,
    private val crypto: ProtonCrypto,
    private val accessToken: String,
    private val volumeId: String,
    private val rootNodeId: String,
    private val rootPath: String,
    private val sessionKeys: MutableMap<String, ByteArray>,
    private val apiBase: String,
) : Backend {

    private val json = Json { ignoreUnknownKeys = true }
    private val nodeCache = mutableMapOf<String, ProtonNode>()
    private var pathToNodeId = mutableMapOf<String, String>("" to rootNodeId)

    override suspend fun list(path: String): List<FileEntry> {
        val nodeId = resolveNodeId(path)
        val response = apiRequest("/volumes/$volumeId/nodes/$nodeId/children", HttpMethod.Get)
        val nodes = json.decodeFromString<ProtonNodeList>(response.toString()).nodes
        return nodes.map { node ->
            nodeCache[node.nodeId] = node
            val nodePath = if (path.isEmpty()) node.name ?: node.nodeId else "$path/${node.name ?: node.nodeId}"
            pathToNodeId[nodePath] = node.nodeId
            FileEntry(
                path = nodePath,
                isDirectory = node.type == 1,
                sizeBytes = node.size,
                modifiedAtEpochMillis = node.modifiedAt?.let { it * 1000 },
                etag = node.digest,
            )
        }
    }

    override suspend fun metadata(path: String): FileMetadata {
        val nodeId = resolveNodeId(path)
        val node = nodeCache[nodeId]
            ?: throw NotFoundException("Node not found: $path")
        return FileMetadata(
            sizeBytes = node.size ?: 0,
            modifiedAtEpochMillis = node.modifiedAt?.let { it * 1000 },
            etag = node.digest,
            isDirectory = node.type == 1,
        )
    }

    override suspend fun read(path: String): ByteArray {
        val nodeId = resolveNodeId(path)
        println("DEBUG read: path=$path resolved nodeId=$nodeId")
        val node = nodeCache[nodeId]
            ?: throw NotFoundException("Node not found: $path")
        if (node.type == 1) {
            throw BackendException("Cannot read a directory: $path")
        }
        val response = client.request("$apiBase/volumes/$volumeId/nodes/$nodeId/download") {
            method = HttpMethod.Get
            header(HttpHeaders.Authorization, "Bearer $accessToken")
            header("x-pm-appversion", "external-drive-wattsync@0.1.0")
        }
        if (!response.status.isSuccess()) {
            throw BackendException("Download failed: ${response.status}")
        }
        val encrypted = response.body<ByteArray>()
        println("DEBUG read: path=$path downloaded ${encrypted.size}B")
        val sessionKey = sessionKeys[nodeId]
            ?: throw BackendException("No session key for node: $path")
        println("DEBUG read: path=$path sessionKey=${sessionKey.size}B, decrypting...")
        val decrypted = crypto.decryptContent(sessionKey, encrypted)
        println("DEBUG read: path=$path decrypted=${decrypted.size}B")
        return decrypted
    }

    override suspend fun write(path: String, content: ByteArray) {
        val parentPath = Paths.parent(path)
        val name = Paths.name(path)
        val parentNodeId = resolveNodeId(parentPath)
        val sessionKey = crypto.generateSessionKey()
        val encrypted = crypto.encryptContent(sessionKey, content)
        println("DEBUG write: path=$path nodeId pending, sessionKey=${sessionKey.size}B, content=${content.size}B, encrypted=${encrypted.size}B")
        val body = buildJsonObject {
            put("ParentNodeID", parentNodeId)
            put("Name", crypto.base64Encode(name.encodeToByteArray()))
            put("Size", encrypted.size)
            put("Type", 0)
        }
        val response = apiRequest("/volumes/$volumeId/nodes", HttpMethod.Post, body)
        val nodeId = response.jsonObject["NodeID"]?.jsonPrimitive?.content
            ?: throw BackendException("Upload failed: no node ID returned")
        println("DEBUG write: path=$path got nodeId=$nodeId")
        val uploadResponse = client.request("$apiBase/volumes/$volumeId/nodes/$nodeId/upload") {
            method = HttpMethod.Post
            header(HttpHeaders.Authorization, "Bearer $accessToken")
            header("x-pm-appversion", "external-drive-wattsync@0.1.0")
            header(HttpHeaders.ContentType, "application/octet-stream")
            setBody(encrypted)
        }
        if (!uploadResponse.status.isSuccess()) {
            throw BackendException("Upload failed: ${uploadResponse.status}")
        }
        sessionKeys[nodeId] = sessionKey
        pathToNodeId[path] = nodeId
        nodeCache[nodeId] = ProtonNode(
            nodeId = nodeId,
            parentNodeId = parentNodeId,
            name = name,
            type = 0,
            size = encrypted.size.toLong(),
        )
        println("DEBUG write: path=$path stored sessionKeys[$nodeId], pathToNodeId[$path]=$nodeId")
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val nodeId = resolveNodeId(path)
        apiRequest("/volumes/$volumeId/nodes/$nodeId", HttpMethod.Delete)
        pathToNodeId.entries.removeAll { it.value == nodeId }
        sessionKeys.remove(nodeId)
        nodeCache.remove(nodeId)
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val nodeId = resolveNodeId(sourcePath)
        val targetParentPath = Paths.parent(targetPath)
        val targetName = Paths.name(targetPath)
        val targetParentNodeId = resolveNodeId(targetParentPath)
        val body = buildJsonObject {
            put("ParentNodeID", targetParentNodeId)
            put("Name", crypto.base64Encode(targetName.encodeToByteArray()))
        }
        apiRequest("/volumes/$volumeId/nodes/$nodeId/move", HttpMethod.Put, body)
        pathToNodeId.entries.removeAll { it.value == nodeId }
        pathToNodeId[targetPath] = nodeId
    }

    override suspend fun createDirectory(path: String) {
        val parentPath = Paths.parent(path)
        val name = Paths.name(path)
        val parentNodeId = resolveNodeId(parentPath)
        val body = buildJsonObject {
            put("ParentNodeID", parentNodeId)
            put("Name", crypto.base64Encode(name.encodeToByteArray()))
            put("Type", 1)
        }
        val response = apiRequest("/volumes/$volumeId/nodes", HttpMethod.Post, body)
        val nodeId = response.jsonObject["NodeID"]?.jsonPrimitive?.content
            ?: throw BackendException("CreateDirectory failed: no node ID returned")
        pathToNodeId[path] = nodeId
        nodeCache[nodeId] = ProtonNode(
            nodeId = nodeId,
            parentNodeId = parentNodeId,
            name = name,
            type = 1,
            size = 0,
        )
    }

    private fun resolveNodeId(path: String): String {
        val normalized = Paths.normalize(path)
        return pathToNodeId[normalized]
            ?: throw NotFoundException("Path not found: $path")
    }

    private suspend fun apiRequest(
        path: String,
        method: HttpMethod,
        body: JsonElement? = null,
    ): JsonElement {
        val response = client.request("$apiBase$path") {
            this.method = method
            header(HttpHeaders.Authorization, "Bearer $accessToken")
            header("x-pm-appversion", "external-drive-wattsync@0.1.0")
            header(HttpHeaders.Accept, "application/json")
            if (body != null) {
                header(HttpHeaders.ContentType, "application/json")
                setBody(body.toString())
            }
        }
        if (!response.status.isSuccess()) {
            throw BackendException("Proton API error: ${response.status} for $path")
        }
        val text = response.body<String>()
        return if (text.isBlank()) buildJsonObject {} else json.parseToJsonElement(text)
    }

    companion object {
        suspend fun connect(
            client: HttpClient,
            crypto: ProtonCrypto,
            username: String,
            password: String,
            rootPath: String = "/",
            apiBase: String = DEFAULT_API_BASE,
            authBase: String = DEFAULT_AUTH_BASE,
        ): ProtonBackend {
            val authResponse = authenticate(client, crypto, username, password, authBase)
            val accessToken = authResponse.accessToken
                ?: throw BackendException("Authentication failed: no access token")
            val volumeId = fetchVolumeId(client, accessToken, apiBase)
            val rootNodeId = fetchRootNodeId(client, accessToken, volumeId, apiBase)
            return ProtonBackend(
                client,
                crypto,
                accessToken,
                volumeId,
                rootNodeId,
                rootPath,
                mutableMapOf(),
                apiBase,
            )
        }

        private suspend fun authenticate(
            client: HttpClient,
            crypto: ProtonCrypto,
            username: String,
            password: String,
            authBase: String,
        ): ProtonAuthResponse {
            val json = Json { ignoreUnknownKeys = true }
            // Step 1: Get SRP parameters from server
            val infoResponse = client.request("$authBase/auth/info") {
                method = HttpMethod.Post
                header(HttpHeaders.ContentType, "application/json")
                header("x-pm-appversion", "external-drive-wattsync@0.1.0")
                setBody(buildJsonObject { put("Username", username) }.toString())
            }
            if (!infoResponse.status.isSuccess()) {
                throw BackendException("Auth info failed: ${infoResponse.status}")
            }
            val authInfo = json.decodeFromString<ProtonAuthInfo>(infoResponse.body())
            val modulus = authInfo.modulus
                ?: throw BackendException("Auth info missing SRP modulus")
            val salt = authInfo.salt?.let { crypto.base64Decode(it) }
                ?: throw BackendException("Auth info missing salt")
            val serverEphemeral = authInfo.serverEphemeral?.let { crypto.base64Decode(it) }
                ?: throw BackendException("Auth info missing server ephemeral")

            // Step 2: Compute SRP session (client proof + session key)
            val srpResult = crypto.srpComputeSession(
                modulusHex = modulus,
                generator = 2,
                username = username,
                password = password,
                salt = salt,
                serverPublicKey = serverEphemeral,
            )

            // Step 3: Send client proof to server
            val authResponse = client.request("$authBase/auth") {
                method = HttpMethod.Post
                header(HttpHeaders.ContentType, "application/json")
                header("x-pm-appversion", "external-drive-wattsync@0.1.0")
                setBody(buildJsonObject {
                    put("Username", username)
                    put("ClientEphemeral", crypto.base64Encode(srpResult.clientPublicKey))
                    put("ClientProof", crypto.base64Encode(srpResult.clientProof))
                }.toString())
            }
            if (!authResponse.status.isSuccess()) {
                throw BackendException("Authentication failed: ${authResponse.status}")
            }
            return json.decodeFromString<ProtonAuthResponse>(authResponse.body())
        }

        private suspend fun fetchVolumeId(client: HttpClient, accessToken: String, apiBase: String): String {
            val json = Json { ignoreUnknownKeys = true }
            val response = client.request("$apiBase/volumes") {
                method = HttpMethod.Get
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                header("x-pm-appversion", "external-drive-wattsync@0.1.0")
            }
            if (!response.status.isSuccess()) {
                throw BackendException("Failed to fetch volumes: ${response.status}")
            }
            val body = json.parseToJsonElement(response.body<String>())
            val volumes = body.jsonObject["Volumes"]?.jsonArray
                ?: throw BackendException("No volumes found")
            return volumes.firstOrNull()?.jsonObject?.get("VolumeID")?.jsonPrimitive?.content
                ?: throw BackendException("No volume ID found")
        }

        private suspend fun fetchRootNodeId(
            client: HttpClient,
            accessToken: String,
            volumeId: String,
            apiBase: String,
        ): String {
            val json = Json { ignoreUnknownKeys = true }
            val response = client.request("$apiBase/volumes/$volumeId/nodes") {
                method = HttpMethod.Get
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                header("x-pm-appversion", "external-drive-wattsync@0.1.0")
                parameter("ParentNodeID", "")
            }
            if (!response.status.isSuccess()) {
                throw BackendException("Failed to fetch root node: ${response.status}")
            }
            val body = json.parseToJsonElement(response.body<String>())
            return body.jsonObject["NodeID"]?.jsonPrimitive?.content
                ?: throw BackendException("No root node ID found")
        }
    }
}
