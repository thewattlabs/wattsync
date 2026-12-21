package wattsync.core.proton

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * The `/auth` endpoints a login and a renewal use, plus the three authenticated Core API reads the key
 * hierarchy needs, answering whatever a test tells them to.
 *
 * Deliberately not a full SRP server: the client's arithmetic is measured against Proton's own
 * exchange in `ProtonSrpJniTest`, and a second implementation of the group here would only measure
 * the mock against itself. What this server is for is the wire: which fields the client sends, how
 * it reads the answer, and what it does when the answer is wrong.
 */
class MockProtonAuthServer {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    val requests = mutableMapOf<String, JsonObject>()

    var infoResponse: JsonObject? = null
    var authResponse: JsonObject? = null
    var refreshResponse: JsonObject? = null
    var authStatus: Int = 200

    /** Answers for the authenticated Core API reads, served only when a test sets them. */
    var userKeysResponse: JsonObject? = null
    var publicKeysResponse: JsonObject? = null
    var keySaltsResponse: JsonObject? = null
    var addressesResponse: JsonObject? = null
    var coreStatus: Int = 200

    /** Served as-is on the Core API paths when set, so a test can answer with something that is not JSON. */
    var coreRawBody: String? = null

    val headers = mutableMapOf<String, Map<String, String>>()
    val queries = mutableMapOf<String, String>()

    val authBaseUrl: String get() = "http://127.0.0.1:${server.address.port}/api"

    init {
        server.createContext("/") { exchange -> handle(exchange) }
        server.start()
    }

    fun close() {
        server.stop(0)
    }

    fun request(path: String): JsonObject =
        requests[path] ?: throw AssertionError("no request reached $path; saw ${requests.keys}")

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path.removePrefix("/api")
        val body = exchange.requestBody.readBytes().decodeToString()
        if (body.isNotBlank()) {
            requests[path] = Json.parseToJsonElement(body).jsonObject
        }
        headers[path] = exchange.requestHeaders.entries.associate { (name, values) ->
            name.lowercase() to values.joinToString(",")
        }
        exchange.requestURI.rawQuery?.let { queries[path] = it }

        val (status, response) = when (path) {
            "/auth/v4/info" -> 200 to infoResponse
            "/auth/v4" -> authStatus to authResponse
            "/auth/v4/refresh" -> 200 to refreshResponse
            "/core/v4/keys" ->
                if (exchange.requestURI.rawQuery?.contains("Email=") == true) {
                    coreStatus to publicKeysResponse
                } else {
                    coreStatus to userKeysResponse
                }
            "/core/v4/keys/salts" -> coreStatus to keySaltsResponse
            "/core/v4/addresses" -> coreStatus to addressesResponse
            else -> 404 to null
        }
        val raw = if (path.startsWith("/core/")) coreRawBody else null
        val bytes = (raw ?: response?.toString() ?: "{}").encodeToByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    companion object {
        fun authInfo(
            armour: String,
            salt: String,
            serverEphemeral: String,
            srpSession: String = "srp-session-1",
            version: Int = 4,
        ): JsonObject = buildJsonObject {
            put("Version", version)
            put("Modulus", armour)
            put("ServerEphemeral", serverEphemeral)
            put("Salt", salt)
            put("SRPSession", srpSession)
        }

        fun auth(
            serverProof: String,
            userId: String = "user-id-1",
            uid: String = "uid-1",
            accessToken: String = "access-token-1",
            refreshToken: String = "refresh-token-1",
            scope: String = "full",
        ): JsonObject = buildJsonObject {
            put("UserID", userId)
            put("UID", uid)
            put("AccessToken", accessToken)
            put("RefreshToken", refreshToken)
            put("ServerProof", serverProof)
            put("Scope", scope)
        }
    }
}
