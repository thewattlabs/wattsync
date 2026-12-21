package wattsync.core.proton

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ProtonAuthClientTest {
    private val server = MockProtonAuthServer()
    private val IDENTITY = identity()
    private val http = HttpClient(CIO)

    @AfterTest
    fun tearDown() {
        server.close()
        http.close()
    }

    private val vector = Json.parseToJsonElement(
        File(
            System.getProperty("wattsync.projectRoot"),
            "crypto-core/tests/vectors/proton-srp.json",
        ).readText(),
    ).jsonObject

    private fun field(name: String): String = vector.getValue(name).jsonPrimitive.content

    private fun base64(name: String): ByteArray = Base64.getDecoder().decode(field(name))

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun decoded(body: JsonObject, name: String): ByteArray =
        Base64.getDecoder().decode(body.getValue(name).jsonPrimitive.content)

    private fun identity() = ProtonIdentity(semver = "1.2.3", buildSuffix = "abc123f")

    @Test
    fun everyAuthRequestCarriesTheIdentityInProtonsGrammar() {
        val srp = FakeProtonSrp()
        server.infoResponse = MockProtonAuthServer.authInfo(
            armour = field("signedModulus"),
            salt = field("salt"),
            serverEphemeral = field("serverEphemeral"),
        )
        server.authResponse = MockProtonAuthServer.auth(serverProof = encode(srp.expectedServerProof))
        server.refreshResponse = MockProtonAuthServer.auth(serverProof = "")

        val session = runBlocking {
            ProtonAuthClient(http, srp, IDENTITY, server.authBaseUrl).login("user@example.com", "abc123")
        }
        runBlocking { ProtonAuthClient(http, srp, IDENTITY, server.authBaseUrl).refresh(session) }

        val expected = "external-drive-wattsync@1.2.3-stable+abc123f"
        for (path in listOf("/auth/v4/info", "/auth/v4", "/auth/v4/refresh")) {
            assertEquals(expected, server.headers.getValue(path)["x-pm-appversion"], "no identity on $path")
        }
    }

    @Test
    fun loginSendsTheFieldsProtonExpectsAndReturnsTheSession() {
        val srp = FakeProtonSrp()
        server.infoResponse = MockProtonAuthServer.authInfo(
            armour = field("signedModulus"),
            salt = field("salt"),
            serverEphemeral = field("serverEphemeral"),
        )
        server.authResponse = MockProtonAuthServer.auth(serverProof = encode(srp.expectedServerProof))

        val session = runBlocking {
            ProtonAuthClient(http, srp, IDENTITY, server.authBaseUrl).login("user@example.com", "abc123")
        }

        assertEquals("user-id-1", session.userId)
        assertEquals("uid-1", session.uid)
        assertEquals("access-token-1", session.accessToken)
        assertEquals("refresh-token-1", session.refreshToken)
        assertEquals("full", session.scope)

        assertEquals("user@example.com", server.request("/auth/v4/info")["Username"]?.jsonPrimitive?.content)
        assertContentEquals(base64("salt"), srp.lastSalt)
        assertContentEquals(field("signedModulus").encodeToByteArray(), srp.lastSignedModulus)
        assertContentEquals(base64("serverEphemeral"), srp.lastServerEphemeral)

        val auth = server.request("/auth/v4")
        assertEquals("user@example.com", auth["Username"]?.jsonPrimitive?.content)
        assertEquals("srp-session-1", auth["SRPSession"]?.jsonPrimitive?.content)
        assertEquals(encode(srp.clientEphemeral), auth["ClientEphemeral"]?.jsonPrimitive?.content)
        assertEquals(encode(srp.clientProof), auth["ClientProof"]?.jsonPrimitive?.content)
        assertFalse(
            auth.containsKey("TwoFactorCode"),
            "a login without a second factor must not send the field",
        )
    }

    @Test
    fun aSecondFactorTravelsWithTheAuthRequest() {
        val srp = FakeProtonSrp()
        server.infoResponse = MockProtonAuthServer.authInfo(
            armour = field("signedModulus"),
            salt = field("salt"),
            serverEphemeral = field("serverEphemeral"),
        )
        server.authResponse = MockProtonAuthServer.auth(serverProof = encode(srp.expectedServerProof))

        runBlocking {
            ProtonAuthClient(http, srp, IDENTITY, server.authBaseUrl).login("user@example.com", "abc123", "123456")
        }

        assertEquals(
            "123456",
            server.request("/auth/v4")["TwoFactorCode"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun aServerThatCannotProveItselfGetsNoSession() {
        val srp = FakeProtonSrp()
        server.infoResponse = MockProtonAuthServer.authInfo(
            armour = field("signedModulus"),
            salt = field("salt"),
            serverEphemeral = field("serverEphemeral"),
        )
        val impostorProof = srp.expectedServerProof.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        server.authResponse = MockProtonAuthServer.auth(serverProof = encode(impostorProof))

        val failure = assertFailsWith<ProtonAuthException> {
            runBlocking {
                ProtonAuthClient(http, srp, IDENTITY, server.authBaseUrl).login("user@example.com", "abc123")
            }
        }

        assertEquals(ProtonAuthFailure.INVALID_SERVER_PROOF, failure.failure)
    }

    @Test
    fun refreshTradesTheTokenPairAndKeepsTheNewOne() {
        val srp = FakeProtonSrp()
        server.refreshResponse = MockProtonAuthServer.auth(
            serverProof = "",
            accessToken = "access-token-2",
            refreshToken = "refresh-token-2",
        )
        val session = ProtonSession("user-id-1", "uid-1", "access-token-1", "refresh-token-1", "full")

        val refreshed = runBlocking {
            ProtonAuthClient(http, srp, IDENTITY, server.authBaseUrl).refresh(session)
        }

        assertEquals("access-token-2", refreshed.accessToken)
        assertEquals("refresh-token-2", refreshed.refreshToken)
        assertEquals("uid-1", refreshed.uid)

        val body = server.request("/auth/v4/refresh")
        assertEquals("uid-1", body["UID"]?.jsonPrimitive?.content)
        assertEquals("refresh-token-1", body["RefreshToken"]?.jsonPrimitive?.content)
        assertEquals("token", body["ResponseType"]?.jsonPrimitive?.content)
        assertEquals("refresh_token", body["GrantType"]?.jsonPrimitive?.content)
        assertEquals("https://protonmail.ch", body["RedirectURI"]?.jsonPrimitive?.content)
        assertTrue(
            body["State"]?.jsonPrimitive?.content.orEmpty().isNotEmpty(),
            "the refresh grant carries a state value",
        )
    }

    @Test
    fun anHttpFailureCarriesTheServersOwnWords() {
        val srp = FakeProtonSrp()
        server.infoResponse = MockProtonAuthServer.authInfo(
            armour = field("signedModulus"),
            salt = field("salt"),
            serverEphemeral = field("serverEphemeral"),
        )
        server.authStatus = 422
        server.authResponse = Json.parseToJsonElement(
            """{"Code":8002,"Error":"Invalid login credentials"}""",
        ).jsonObject

        val failure = assertFailsWith<ProtonAuthException> {
            runBlocking {
                ProtonAuthClient(http, srp, IDENTITY, server.authBaseUrl).login("user@example.com", "wrong")
            }
        }

        assertEquals(ProtonAuthFailure.REJECTED, failure.failure)
        assertTrue(
            failure.message.orEmpty().contains("Invalid login credentials"),
            "the server's message must survive: ${failure.message}",
        )
        assertTrue(
            failure.message.orEmpty().contains("8002"),
            "the server's code must survive: ${failure.message}",
        )
    }

    @Test
    fun anAuthVersionThisClientCannotDeriveIsRefused() {
        val srp = FakeProtonSrp()
        server.infoResponse = MockProtonAuthServer.authInfo(
            armour = field("signedModulus"),
            salt = field("salt"),
            serverEphemeral = field("serverEphemeral"),
            version = 1,
        )

        val failure = assertFailsWith<ProtonAuthException> {
            runBlocking {
                ProtonAuthClient(http, srp, IDENTITY, server.authBaseUrl).login("user@example.com", "abc123")
            }
        }

        assertEquals(ProtonAuthFailure.UNSUPPORTED_AUTH_VERSION, failure.failure)
        assertFalse(
            server.requests.containsKey("/auth/v4"),
            "a version this client cannot derive must not send a proof",
        )
    }

    @Test
    fun aSessionAnswerWithoutTokensIsRefused() {
        val srp = FakeProtonSrp()
        server.infoResponse = MockProtonAuthServer.authInfo(
            armour = field("signedModulus"),
            salt = field("salt"),
            serverEphemeral = field("serverEphemeral"),
        )
        server.authResponse = Json.parseToJsonElement(
            """{"UserID":"user-id-1","ServerProof":"${encode(srp.expectedServerProof)}"}""",
        ).jsonObject

        val failure = assertFailsWith<ProtonAuthException> {
            runBlocking {
                ProtonAuthClient(http, srp, IDENTITY, server.authBaseUrl).login("user@example.com", "abc123")
            }
        }

        assertEquals(ProtonAuthFailure.MALFORMED_RESPONSE, failure.failure)
        assertTrue(
            failure.message.orEmpty().contains("UID"),
            "the message names what was missing: ${failure.message}",
        )
    }

    @Test
    fun theRealSrpReachesTheReferenceGroupAndRefusesAForeignProof() {
        server.infoResponse = MockProtonAuthServer.authInfo(
            armour = field("signedModulus"),
            salt = field("salt"),
            serverEphemeral = field("serverEphemeral"),
        )
        val foreignProof = ByteArray(256) { (it + 1).toByte() }
        server.authResponse = MockProtonAuthServer.auth(serverProof = encode(foreignProof))

        val failure = assertFailsWith<ProtonAuthException> {
            runBlocking {
                ProtonAuthClient(http, JniProtonSrp(), IDENTITY, server.authBaseUrl)
                    .login("user@example.com", "abc123")
            }
        }

        assertEquals(ProtonAuthFailure.INVALID_SERVER_PROOF, failure.failure)

        val auth = server.request("/auth/v4")
        assertEquals(
            256,
            decoded(auth, "ClientEphemeral").size,
            "a real login sends a full-width ephemeral",
        )
        assertEquals(256, decoded(auth, "ClientProof").size)
    }

    private class FakeProtonSrp : ProtonSrp {
        val clientEphemeral = ByteArray(256) { (it + 1).toByte() }
        val clientProof = ByteArray(256) { (it + 2).toByte() }
        val expectedServerProof = ByteArray(256) { (it + 3).toByte() }

        var lastSalt: ByteArray? = null
            private set
        var lastSignedModulus: ByteArray? = null
            private set
        var lastServerEphemeral: ByteArray? = null
            private set

        override fun login(
            password: ByteArray,
            salt: ByteArray,
            signedModulus: ByteArray,
            serverEphemeral: ByteArray,
        ): ProtonSrpProofs {
            lastSalt = salt
            lastSignedModulus = signedModulus
            lastServerEphemeral = serverEphemeral
            return ProtonSrpProofs(clientEphemeral, clientProof, expectedServerProof)
        }

        override fun serverProofMatches(expected: ByteArray, received: ByteArray): Boolean =
            expected.contentEquals(received)
    }
}
