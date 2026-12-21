package wattsync.core.proton

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Proton's `/auth` endpoints, as far as a login and a renewal need them.
 *
 * The request and response shapes are the ones Proton's own Go client sends and reads
 * (`go-proton-api`, `manager_auth.go` / `manager_auth_types.go`): `/auth/v4/info` answers with the
 * clear-signed modulus, the salt, the server ephemeral and an `SRPSession`; `/auth/v4` takes the
 * client's ephemeral and proof back with that session id; `/auth/v4/refresh` trades a refresh token
 * for a new pair. The SRP arithmetic itself is behind [ProtonSrp], so this class only carries values
 * around and never sees the password after handing it over.
 *
 * The server's proof is checked before a session is returned: without that check the exchange would
 * authenticate the client to an impostor without the impostor proving anything.
 */
@OptIn(ExperimentalEncodingApi::class)
class ProtonAuthClient(
    private val http: HttpClient,
    private val srp: ProtonSrp,
    private val identity: ProtonIdentity,
    internal val baseUrl: String = ProtonEndpoints.MAIL,
) : ProtonAuthenticator {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    override suspend fun login(
        username: String,
        password: String,
        twoFactorCode: String?,
    ): ProtonSession {
        val info = post("/auth/v4/info", json.encodeToString(InfoRequest.serializer(), InfoRequest(username)))
        val authInfo = decode(info, AuthInfoResponse.serializer(), "/auth/v4/info")
        if (authInfo.version < 3) {
            throw ProtonAuthException(
                "auth version ${authInfo.version} derives the password from the username, which this client does not implement",
                ProtonAuthFailure.UNSUPPORTED_AUTH_VERSION,
            )
        }

        val proofs = srp.login(
            password.encodeToByteArray(),
            decodeBase64(authInfo.salt, "salt"),
            authInfo.modulus.encodeToByteArray(),
            decodeBase64(authInfo.serverEphemeral, "server ephemeral"),
        )

        val auth = post(
            "/auth/v4",
            json.encodeToString(
                AuthRequest.serializer(),
                AuthRequest(
                    username = username,
                    clientEphemeral = Base64.Default.encode(proofs.clientEphemeral),
                    clientProof = Base64.Default.encode(proofs.clientProof),
                    srpSession = authInfo.srpSession,
                    twoFactorCode = twoFactorCode,
                ),
            ),
        )
        val response = decode(auth, AuthResponse.serializer(), "/auth/v4")

        val serverProof = decodeBase64(response.serverProof, "server proof")
        if (!srp.serverProofMatches(proofs.expectedServerProof, serverProof)) {
            throw ProtonAuthException(
                "the server could not prove it knows the password",
                ProtonAuthFailure.INVALID_SERVER_PROOF,
            )
        }
        return response.toSession()
    }

    override suspend fun refresh(session: ProtonSession): ProtonSession {
        val body = RefreshRequest(
            uid = session.uid,
            refreshToken = session.refreshToken,
            state = Base64.Default.encode(Random.Default.nextBytes(STATE_LEN)),
        )
        val response = decode(
            post("/auth/v4/refresh", json.encodeToString(RefreshRequest.serializer(), body)),
            AuthResponse.serializer(),
            "/auth/v4/refresh",
        )
        return response.toSession()
    }

    private suspend fun post(path: String, body: String): String {
        val response = http.post("$baseUrl$path") {
            contentType(ContentType.Application.Json)
            header(PROTON_APP_VERSION_HEADER, identity.appVersion())
            setBody(body)
        }
        val text = response.bodyAsText()
        if (response.status.value !in 200..299) {
            throw ProtonAuthException(
                "$path failed: HTTP ${response.status.value} ${errorMessage(text)}".trim(),
                ProtonAuthFailure.REJECTED,
            )
        }
        return text
    }

    private fun <T> decode(text: String, serializer: KSerializer<T>, path: String): T =
        try {
            json.decodeFromString(serializer, text)
        } catch (e: IllegalArgumentException) {
            throw ProtonAuthException(
                "$path answered with something other than JSON: ${e.message}",
                ProtonAuthFailure.MALFORMED_RESPONSE,
                e,
            )
        }

    private fun errorMessage(text: String): String =
        try {
            val error = json.decodeFromString(ErrorResponse.serializer(), text)
            listOfNotNull(error.code?.let { "code $it" }, error.error).joinToString(", ")
        } catch (e: IllegalArgumentException) {
            text.take(MAX_ERROR_BODY)
        }

    private fun decodeBase64(value: String, what: String): ByteArray =
        try {
            Base64.Default.decode(value)
        } catch (e: IllegalArgumentException) {
            throw ProtonAuthException(
                "the $what is not base64: ${e.message}",
                ProtonAuthFailure.MALFORMED_RESPONSE,
                e,
            )
        }

    private fun AuthResponse.toSession(): ProtonSession {
        val missing = buildList {
            if (userId.isNullOrEmpty()) add("UserID")
            if (uid.isNullOrEmpty()) add("UID")
            if (accessToken.isNullOrEmpty()) add("AccessToken")
            if (refreshToken.isNullOrEmpty()) add("RefreshToken")
        }
        if (missing.isNotEmpty()) {
            throw ProtonAuthException(
                "the answer carried no session: missing ${missing.joinToString(", ")}",
                ProtonAuthFailure.MALFORMED_RESPONSE,
            )
        }
        return ProtonSession(
            userId = userId.orEmpty(),
            uid = uid.orEmpty(),
            accessToken = accessToken.orEmpty(),
            refreshToken = refreshToken.orEmpty(),
            scope = scope.orEmpty(),
        )
    }

    @Serializable
    private class InfoRequest(
        @SerialName("Username") val username: String,
    )

    @Serializable
    private class AuthInfoResponse(
        @SerialName("Version") val version: Int = 0,
        @SerialName("Modulus") val modulus: String = "",
        @SerialName("ServerEphemeral") val serverEphemeral: String = "",
        @SerialName("Salt") val salt: String = "",
        @SerialName("SRPSession") val srpSession: String = "",
    )

    @Serializable
    private class AuthRequest(
        @SerialName("Username") val username: String,
        @SerialName("ClientEphemeral") val clientEphemeral: String,
        @SerialName("ClientProof") val clientProof: String,
        @SerialName("SRPSession") val srpSession: String,
        @SerialName("TwoFactorCode") val twoFactorCode: String? = null,
    )

    @Serializable
    private class AuthResponse(
        @SerialName("UserID") val userId: String? = null,
        @SerialName("UID") val uid: String? = null,
        @SerialName("AccessToken") val accessToken: String? = null,
        @SerialName("RefreshToken") val refreshToken: String? = null,
        @SerialName("ServerProof") val serverProof: String = "",
        @SerialName("Scope") val scope: String? = null,
    )

    @Serializable
    private class RefreshRequest(
        @SerialName("UID") val uid: String,
        @SerialName("RefreshToken") val refreshToken: String,
        @SerialName("ResponseType") val responseType: String = "token",
        @SerialName("GrantType") val grantType: String = "refresh_token",
        @SerialName("RedirectURI") val redirectUri: String = "https://protonmail.ch",
        @SerialName("State") val state: String,
    )

    @Serializable
    private class ErrorResponse(
        @SerialName("Code") val code: Int? = null,
        @SerialName("Error") val error: String? = null,
    )

    companion object {
        private const val STATE_LEN = 32
        private const val MAX_ERROR_BODY = 200
    }
}
