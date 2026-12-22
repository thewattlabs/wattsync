package wattsync.core.proton

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.coroutines.test.runTest
import wattsync.core.proton.drive.ProtonDriveError
import wattsync.core.proton.drive.ProtonDriveTransport

/**
 * What a session must never say out loud.
 *
 * A token reaches a log line through the cheapest route there is: something is interpolated into a message, or an object
 * with a generated `toString` is printed. The two values that must not travel that way are the ones whose only safe
 * destination is a request header, so they are checked here rather than trusted to stay put.
 */
class ProtonSessionSecrecyTest {

    private lateinit var server: MockProtonDriveServer
    private lateinit var http: HttpClient

    private val accessToken = "access-token-that-must-not-be-logged"
    private val refreshToken = "refresh-token-that-must-not-be-logged"
    private val password = "password-that-must-not-be-logged"
    private val twoFactorCode = "654321"

    private val session = ProtonSession(
        userId = "user-1",
        uid = "uid-1",
        accessToken = accessToken,
        refreshToken = refreshToken,
        scope = "drive",
    )

    @BeforeTest
    fun start() {
        server = MockProtonDriveServer()
        http = HttpClient(CIO)
    }

    @AfterTest
    fun stop() {
        http.close()
        server.close()
    }

    @Test
    fun aSessionRendersNeitherToken() {
        val rendered = session.toString()

        assertFalse(rendered.contains(accessToken), rendered)
        assertFalse(rendered.contains(refreshToken), rendered)
        assertFalse(rendered.contains("Bearer"), rendered)
        assertFalse(rendered.contains("Authorization", ignoreCase = true), rendered)
    }

    @Test
    fun credentialsRenderNeitherPasswordNorSecondFactor() {
        val rendered = ProtonLogin("user@example.com", password, twoFactorCode).toString()

        assertFalse(rendered.contains(password), rendered)
        assertFalse(rendered.contains(twoFactorCode), rendered)
    }

    @Test
    fun aRefusedRequestSaysNothingAboutTheTokenItSent() = runTest {
        server.expireSessionTimes = 2
        val transport = ProtonDriveTransport(
            http = http,
            identity = ProtonIdentity(semver = "0.1.0"),
            sessions = object : ProtonSessionSource {
                override suspend fun current(): ProtonSession = session

                override suspend fun refresh(expired: ProtonSession): ProtonSession? = session
            },
            baseUrl = server.baseUrl,
            sleep = { },
        )

        val failure = assertFailsWith<ProtonDriveError> { transport.shares() }
        val rendered = "${failure.message} ${failure.toString()} ${failure.cause}"

        assertFalse(rendered.contains(accessToken), rendered)
        assertFalse(rendered.contains(refreshToken), rendered)
        assertFalse(rendered.contains("Bearer"), rendered)
        assertFalse(rendered.contains("Authorization", ignoreCase = true), rendered)
    }
}
