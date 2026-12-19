package wattsync.core.proton

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class MockProtonServer {
    val username = "user@example.com"
    val password = "correct horse battery staple"
    val accessToken = "test-access-token"
    val volumeId = "test-volume-id"
    val rootNodeId = "root-node-id"
    val crypto = JniProtonCrypto()
    var lastAuthorization: String? = null
        private set
    val requestLog = mutableListOf<String>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val nodes = mutableMapOf<String, MockNode>()
    private val nodeCounter = java.util.concurrent.atomic.AtomicInteger(1)

    // SRP test parameters — use a small test prime for fast computation
    private val srpModulus = "EEAF0AB9ADB38DD69C33F80AFA8FC5E86072618775FF3C0B9EA2306C0DF1052DD926DBD7D0F62F5D1781E0200A0C63C4B9CC5F63D9A8F9F9DC3C4E4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B"
    private val srpSalt = "test-salt-12345"
    private val srpGenerator = BigInteger.valueOf(2)
    private val srpN = BigInteger(srpModulus, 16)
    private val srpK: BigInteger
    private val srpVerifier: BigInteger
    private val srpServerPrivate: BigInteger
    private val srpServerPublic: BigInteger

    init {
        val nBytes = srpN.toUnsignedBytes()
        val gBytes = srpGenerator.toUnsignedBytes()
        val kInput = nBytes + ByteArray(nBytes.size - gBytes.size) + gBytes
        srpK = BigInteger(1, sha256(kInput))

        val upHash = sha256("$username:$password".encodeToByteArray())
        val xInput = srpSalt.encodeToByteArray() + upHash
        val x = BigInteger(1, sha256(xInput))
        srpVerifier = srpGenerator.modPow(x, srpN)

        srpServerPrivate = BigInteger(1, ByteArray(32).also { java.security.SecureRandom().nextBytes(it) })
        val gb = srpGenerator.modPow(srpServerPrivate, srpN)
        srpServerPublic = (srpK.multiply(srpVerifier).add(gb)).mod(srpN)
    }

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun BigInteger.toUnsignedBytes(): ByteArray {
        val bytes = this.toByteArray()
        return if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
    }

    private fun BigInteger.toPaddedBytes(length: Int): ByteArray {
        val bytes = this.toUnsignedBytes()
        return if (bytes.size >= length) bytes else ByteArray(length - bytes.size) + bytes
    }

    private data class MockNode(
        val nodeId: String,
        var parentNodeId: String?,
        var name: String,
        val isDirectory: Boolean,
        var content: ByteArray = ByteArray(0),
        var sessionKey: ByteArray? = null,
    )

    val apiBase: String get() = "http://127.0.0.1:${server.address.port}/api"
    val authBase: String get() = "http://127.0.0.1:${server.address.port}/auth"

    init {
        nodes[rootNodeId] = MockNode(rootNodeId, null, "root", true)
        server.createContext("/") { exchange -> handle(exchange) }
        server.start()
    }

    fun close() {
        server.stop(0)
    }

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val method = exchange.requestMethod
        requestLog.add("$method $path")
        lastAuthorization = exchange.requestHeaders.getFirst("Authorization")

        try {
            when {
                path == "/auth/auth/info" && method == "POST" -> handleAuthInfo(exchange)
                path == "/auth/auth" && method == "POST" -> handleAuth(exchange)
                path == "/api/volumes" && method == "GET" -> handleVolumes(exchange)
                path == "/api/volumes/$volumeId/nodes" && method == "GET" -> handleRootNode(exchange)
                path.matches(Regex("/api/volumes/[^/]+/nodes/[^/]+/children")) && method == "GET" ->
                    handleChildren(exchange, path)
                path == "/api/volumes/$volumeId/nodes" && method == "POST" -> handleCreateNode(exchange)
                path.matches(Regex("/api/volumes/[^/]+/nodes/[^/]+/upload")) && method == "POST" ->
                    handleUpload(exchange, path)
                path.matches(Regex("/api/volumes/[^/]+/nodes/[^/]+/download")) && method == "GET" ->
                    handleDownload(exchange, path)
                path.matches(Regex("/api/volumes/[^/]+/nodes/[^/]+")) && method == "DELETE" ->
                    handleDelete(exchange, path)
                path.matches(Regex("/api/volumes/[^/]+/nodes/[^/]+/move")) && method == "PUT" ->
                    handleMove(exchange, path)
                else -> respond(exchange, 404, "{\"error\":\"not found\"}")
            }
        } catch (e: Exception) {
            respond(exchange, 500, "{\"error\":\"${e.message}\"}")
        }
    }

    private fun handleAuthInfo(exchange: HttpExchange) {
        val body = buildJsonObject {
            put("Modulus", srpModulus)
            put("Salt", Base64.getEncoder().encodeToString(srpSalt.encodeToByteArray()))
            put("ServerEphemeral", Base64.getEncoder().encodeToString(srpServerPublic.toUnsignedBytes()))
        }
        respond(exchange, 200, body.toString())
    }

    private fun handleAuth(exchange: HttpExchange) {
        val requestBody = exchange.requestBody.readBytes().decodeToString()
        val json = Json { ignoreUnknownKeys = true }
        val obj = json.parseToJsonElement(requestBody).jsonObject
        val clientEphemeralB64 = obj["ClientEphemeral"]?.jsonPrimitive?.content ?: ""
        val clientProofB64 = obj["ClientProof"]?.jsonPrimitive?.content ?: ""
        val authUsername = obj["Username"]?.jsonPrimitive?.content ?: ""

        val valid = try {
            val clientPublic = BigInteger(1, Base64.getDecoder().decode(clientEphemeralB64))
            val receivedProof = Base64.getDecoder().decode(clientProofB64)
            verifyClientProof(authUsername, clientPublic, receivedProof)
        } catch (e: Exception) {
            false
        }

        if (!valid) {
            respond(exchange, 401, "{\"error\":\"invalid credentials\"}")
            return
        }

        val body = buildJsonObject {
            put("AccessToken", accessToken)
            put("RefreshToken", "test-refresh-token")
            put("UID", "test-uid")
            put("Scope", "full")
        }
        respond(exchange, 200, body.toString())
    }

    private fun verifyClientProof(authUsername: String, clientPublic: BigInteger, receivedProof: ByteArray): Boolean {
        val nLen = srpN.toUnsignedBytes().size
        val aBytes = clientPublic.toUnsignedBytes()
        val bBytes = srpServerPublic.toUnsignedBytes()

        val uInput = clientPublic.toPaddedBytes(nLen) + srpServerPublic.toPaddedBytes(nLen)
        val u = BigInteger(1, sha256(uInput))
        if (u.signum() == 0) return false

        val s = clientPublic.multiply(srpVerifier.modPow(u, srpN)).mod(srpN).modPow(srpServerPrivate, srpN)
        val sessionKey = sha256(s.toUnsignedBytes())

        val nHash = sha256(srpN.toUnsignedBytes())
        val gHash = sha256(srpGenerator.toUnsignedBytes())
        val xorHash = ByteArray(nHash.size) { (nHash[it].toInt() xor gHash[it].toInt()).toByte() }
        val usernameHash = sha256(authUsername.encodeToByteArray())
        val m1Input = xorHash + usernameHash + srpSalt.encodeToByteArray() + aBytes + bBytes + sessionKey
        val expectedProof = sha256(m1Input)

        return expectedProof.contentEquals(receivedProof)
    }

    private fun handleVolumes(exchange: HttpExchange) {
        val body = buildJsonObject {
            put("Volumes", kotlinx.serialization.json.JsonArray(
                listOf(buildJsonObject { put("VolumeID", volumeId) })
            ))
        }
        respond(exchange, 200, body.toString())
    }

    private fun handleRootNode(exchange: HttpExchange) {
        val body = buildJsonObject {
            put("NodeID", rootNodeId)
        }
        respond(exchange, 200, body.toString())
    }

    private fun handleChildren(exchange: HttpExchange, path: String) {
        val nodeId = path.split("/").let { it[it.size - 2] }
        val children = nodes.values.filter { it.parentNodeId == nodeId }
        val nodesJson = kotlinx.serialization.json.JsonArray(
            children.map { node ->
                buildJsonObject {
                    put("NodeID", node.nodeId)
                    put("ParentNodeID", node.parentNodeId ?: "")
                    put("Name", node.name)
                    put("Type", if (node.isDirectory) 1 else 0)
                    put("Size", node.content.size)
                    put("ModifiedAt", System.currentTimeMillis() / 1000)
                    put("Digest", "test-digest-${node.nodeId}")
                }
            }
        )
        val body = buildJsonObject {
            put("Nodes", nodesJson)
        }
        respond(exchange, 200, body.toString())
    }

    private fun handleCreateNode(exchange: HttpExchange) {
        val requestBody = exchange.requestBody.readBytes().decodeToString()
        val json = Json { ignoreUnknownKeys = true }
        val obj = json.parseToJsonElement(requestBody).jsonObject
        val parentId = obj["ParentNodeID"]?.jsonPrimitive?.content ?: rootNodeId
        val name = obj["Name"]?.jsonPrimitive?.content ?: "unnamed"
        val type = obj["Type"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
        val nodeId = "node-${nodeCounter.incrementAndGet()}"
        val decodedName = try {
            String(Base64.getDecoder().decode(name))
        } catch (e: Exception) {
            name
        }
        nodes[nodeId] = MockNode(nodeId, parentId, decodedName, type == 1)
        val body = buildJsonObject {
            put("NodeID", nodeId)
        }
        respond(exchange, 200, body.toString())
    }

    private fun handleUpload(exchange: HttpExchange, path: String) {
        val nodeId = path.split("/").let { it[it.size - 2] }
        val content = exchange.requestBody.readBytes()
        val node = nodes[nodeId]
        println("DEBUG mock upload: nodeId=$nodeId, content=${content.size}B, nodeFound=${node != null}")
        if (node != null) {
            node.content = content
        }
        respond(exchange, 200, "{}")
    }

    private fun handleDownload(exchange: HttpExchange, path: String) {
        val nodeId = path.split("/").let { it[it.size - 2] }
        val node = nodes[nodeId]
        println("DEBUG mock download: nodeId=$nodeId, nodeFound=${node != null}, contentSize=${node?.content?.size}")
        if (node != null) {
            exchange.sendResponseHeaders(200, node.content.size.toLong())
            exchange.responseBody.use { it.write(node.content) }
        } else {
            respond(exchange, 404, "{\"error\":\"not found\"}")
        }
    }

    private fun handleDelete(exchange: HttpExchange, path: String) {
        val nodeId = path.split("/").last()
        nodes.remove(nodeId)
        respond(exchange, 200, "{}")
    }

    private fun handleMove(exchange: HttpExchange, path: String) {
        val nodeId = path.split("/").let { it[it.size - 2] }
        val requestBody = exchange.requestBody.readBytes().decodeToString()
        val json = Json { ignoreUnknownKeys = true }
        val obj = json.parseToJsonElement(requestBody).jsonObject
        val newParentId: String? = obj["ParentNodeID"]?.jsonPrimitive?.content
        val newName: String? = obj["Name"]?.jsonPrimitive?.content
        val node = nodes[nodeId]
        if (node != null) {
            if (newParentId != null) {
                node.parentNodeId = newParentId
            }
            if (newName != null) {
                node.name = try {
                    String(Base64.getDecoder().decode(newName))
                } catch (e: Exception) {
                    newName
                }
            }
        }
        respond(exchange, 200, "{}")
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.encodeToByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
