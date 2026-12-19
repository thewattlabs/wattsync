package wattsync.core.mega

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class MockMegaServer {
    val email = "user@example.com"
    val password = "correct horse battery staple"
    val sessionId = "test-session-id"
    val crypto = JniMegaCrypto()
    val requestLog = mutableListOf<String>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val nodes = mutableMapOf<String, MockNode>()
    private val handleCounter = AtomicInteger(1)
    private val masterKey: ByteArray
    private val rootHandle = "root-handle"

    private data class MockNode(
        val handle: String,
        var parentHandle: String?,
        var name: String,
        val isFolder: Boolean,
        var content: ByteArray = ByteArray(0),
        var nodeKey: ByteArray? = null,
    )

    val apiBase: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        masterKey = crypto.deriveMasterKey(email, password)
        nodes[rootHandle] = MockNode(rootHandle, null, "root", true, nodeKey = crypto.generateRandomKey())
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

        try {
            when {
                path == "/cs" && method == "POST" -> handleApi(exchange)
                path.startsWith("/upload/") && method == "POST" -> handleUpload(exchange, path)
                path.startsWith("/download/") && method == "GET" -> handleDownload(exchange, path)
                else -> respond(exchange, 404, "[]")
            }
        } catch (e: Exception) {
            respond(exchange, 500, "[-1]")
        }
    }

    private fun handleApi(exchange: HttpExchange) {
        val body = exchange.requestBody.readBytes().decodeToString()
        val json = Json { ignoreUnknownKeys = true }
        val array = json.parseToJsonElement(body).jsonArray
        if (array.isEmpty()) {
            respond(exchange, 400, "[-1]")
            return
        }
        val request = array[0].jsonObject
        val action = request["a"]?.jsonPrimitive?.content ?: ""

        val response = when (action) {
            "us" -> handleLogin(request)
            "f" -> handleListFiles()
            "u" -> handleRequestUpload(request)
            "g" -> handleRequestDownload(request)
            "p" -> handleCreateNode(request)
            "d" -> handleDelete(request)
            "m" -> handleMove(request)
            else -> buildJsonObject { put("e", -1) }
        }
        respond(exchange, 200, "[$response]")
    }

    private fun handleLogin(request: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonElement {
        val user = request["user"]?.jsonPrimitive?.content ?: ""
        val uh = request["uh"]?.jsonPrimitive?.content ?: ""
        if (user != email) {
            return buildJsonObject { put("e", -9) }
        }
        val expectedHash = crypto.deriveLoginHash(masterKey, email)
        if (uh != expectedHash) {
            return buildJsonObject { put("e", -9) }
        }
        return buildJsonObject {
            put("k", sessionId)
        }
    }

    private fun handleListFiles(): kotlinx.serialization.json.JsonElement {
        val files = nodes.values.map { node ->
            buildJsonObject {
                put("h", node.handle)
                node.parentHandle?.let { put("p", it) }
                put("t", if (node.isFolder) 1 else 0)
                put("s", node.content.size)
                put("ts", System.currentTimeMillis() / 1000)
                node.nodeKey?.let { key ->
                    val encryptedKey = crypto.aesEcbEncrypt(masterKey, key)
                    put("k", "test:" + crypto.base64EncodeUrlsafe(encryptedKey))
                }
                if (node.nodeKey != null) {
                    val attrs = buildJsonObject { put("n", node.name) }.toString()
                    val encryptedAttrs = crypto.encryptAttributes(
                        node.nodeKey!!.copyOfRange(0, 16),
                        attrs.encodeToByteArray(),
                    )
                    put("at", crypto.base64EncodeUrlsafe(encryptedAttrs))
                }
            }
        }
        return buildJsonObject {
            put("f", kotlinx.serialization.json.JsonArray(files))
        }
    }

    private fun handleRequestUpload(request: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonElement {
        return buildJsonObject {
            put("p", "$apiBase/upload/temp-${handleCounter.incrementAndGet()}")
        }
    }

    private fun handleRequestDownload(request: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonElement {
        val handle = request["n"]?.jsonPrimitive?.content ?: ""
        return buildJsonObject {
            put("g", "$apiBase/download/$handle")
        }
    }

    private fun handleCreateNode(request: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonElement {
        val parentHandle = request["t"]?.jsonPrimitive?.content ?: rootHandle
        val nodeObj = request["n"]?.jsonObject
        val handle = nodeObj?.get("h")?.jsonPrimitive?.content
            ?: "handle-${handleCounter.incrementAndGet()}"
        val encryptedKey = nodeObj?.get("k")?.jsonPrimitive?.content
        val encryptedAttrs = nodeObj?.get("at")?.jsonPrimitive?.content
        val size = nodeObj?.get("s")?.jsonPrimitive?.content?.toLongOrNull() ?: 0

        var nodeKey: ByteArray? = null
        var name = handle
        if (encryptedKey != null) {
            try {
                val keyBytes = crypto.base64DecodeUrlsafe(encryptedKey)
                nodeKey = crypto.aesEcbDecrypt(masterKey, keyBytes)
            } catch (e: Exception) {
                // ignore
            }
        }
        if (encryptedAttrs != null && nodeKey != null) {
            try {
                val attrBytes = crypto.base64DecodeUrlsafe(encryptedAttrs)
                val decrypted = crypto.decryptAttributes(nodeKey.copyOfRange(0, 16), attrBytes)
                val attrsJson = Json.parseToJsonElement(decrypted.decodeToString()).jsonObject
                name = attrsJson["n"]?.jsonPrimitive?.content ?: handle
            } catch (e: Exception) {
                // ignore
            }
        }

        val isFolder = size == 0L && nodeObj?.get("h") == null
        val content = if (isFolder) ByteArray(0) else pendingUploads.remove(handle) ?: ByteArray(0)
        nodes[handle] = MockNode(handle, parentHandle, name, isFolder, content, nodeKey)

        return buildJsonObject {
            put("f", kotlinx.serialization.json.JsonArray(
                listOf(buildJsonObject { put("h", handle) })
            ))
        }
    }

    private fun handleDelete(request: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonElement {
        val handle = request["n"]?.jsonPrimitive?.content ?: ""
        nodes.remove(handle)
        return buildJsonObject { put("r", 0) }
    }

    private fun handleMove(request: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonElement {
        val handle = request["n"]?.jsonPrimitive?.content ?: ""
        val newParent = request["t"]?.jsonPrimitive?.content
        val encryptedAttrs = request["at"]?.jsonPrimitive?.content
        val node = nodes[handle]
        if (node != null) {
            if (newParent != null) {
                node.parentHandle = newParent
            }
            if (encryptedAttrs != null && node.nodeKey != null) {
                try {
                    val attrBytes = crypto.base64DecodeUrlsafe(encryptedAttrs)
                    val decrypted = crypto.decryptAttributes(node.nodeKey!!.copyOfRange(0, 16), attrBytes)
                    val attrsJson = Json.parseToJsonElement(decrypted.decodeToString()).jsonObject
                    node.name = attrsJson["n"]?.jsonPrimitive?.content ?: node.name
                } catch (e: Exception) {
                    // ignore
                }
            }
        }
        return buildJsonObject { put("r", 0) }
    }

    private fun handleUpload(exchange: HttpExchange, path: String) {
        val content = exchange.requestBody.readBytes()
        val tempId = path.substringAfterLast('/')
        // Store temporarily — will be associated with a handle on completeUpload
        pendingUploads[tempId] = content
        respond(exchange, 200, tempId)
    }

    private fun handleDownload(exchange: HttpExchange, path: String) {
        val handle = path.substringAfterLast('/')
        val node = nodes[handle]
        if (node != null && !node.isFolder) {
            exchange.sendResponseHeaders(200, node.content.size.toLong())
            exchange.responseBody.use { it.write(node.content) }
        } else {
            respond(exchange, 404, "not found")
        }
    }

    private val pendingUploads = mutableMapOf<String, ByteArray>()

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.encodeToByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
