package wattsync.core.proton.drive

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import kotlin.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Ignore
import kotlin.test.Test
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import wattsync.core.proton.JniProtonContentCipher
import wattsync.core.proton.JniProtonKeyring
import wattsync.core.proton.MockProtonDriveServer
import wattsync.core.proton.ProtonDriveBackend
import wattsync.core.proton.ProtonIdentity
import wattsync.core.proton.ProtonSession
import wattsync.core.proton.ProtonSessionSource
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendConformance

/**
 * The Drive backend measured against the contract, over the real gateway and a server that remembers.
 *
 * `ProtonDriveBackendConformanceTest` runs this suite against the in-memory fake, which answers every call the suite
 * makes because it was written to answer them. This runs it against [DriveProtonDriveGateway] — our transport, our
 * keyring, our crypto, the mock standing in only for Proton — so every path the contract asserts is a path through the
 * code that will talk to the account: a write becomes a create, a block upload and a commit, and the read that follows
 * decrypts what the write encrypted, checks the manifest the write signed and verifies each block against the digest
 * that manifest pinned.
 *
 * Two things about the server are the test's, not Proton's. It starts on an **empty share** — the recorded tree cut down
 * to its root — because the suite asserts what a `list("")` returns and a share with a tree already in it would answer
 * with paths the suite never wrote. And it has to remember: a contract test writes a file and reads it back, which a
 * mock that forgets cannot answer. Neither changes what is measured, because what it remembers is only ever what the
 * client sent it.
 *
 * What it cannot measure here is the change feed. The gateway records its own writes in the path index as it makes them,
 * so an event about a node this run just created has no place left to land: the feed is measured in `ProtonDriveFeedTest`
 * against the recorded event pages, and the four feed cases of the contract are skipped below with that reason rather
 * than reported as passed.
 */
class ProtonDriveGatewayConformanceTest : BackendConformance() {

    /** The address the fixture's keys belong to, so a write names the key that signed it. */
    private val address = "wattsync@example.com"

    private val identity = ProtonIdentity(semver = "0.1.0")

    private val cipher = JniProtonContentCipher()

    /** The instant every write in this suite claims, so the attributes it carries are comparable. */
    private val writtenAt = Instant.parse("2026-12-23T12:00:00Z")

    private lateinit var server: MockProtonDriveServer
    private lateinit var http: HttpClient
    private lateinit var ring: JniProtonKeyring
    private lateinit var gateway: DriveProtonDriveGateway

    private val session = ProtonSession(
        userId = "user-1",
        uid = "uid-1",
        accessToken = "access-1",
        refreshToken = "refresh-1",
        scope = "drive",
    )

    private val tree = Json.parseToJsonElement(
        File(
            System.getProperty("wattsync.projectRoot"),
            "crypto-core/tests/vectors/proton/drive-tree.json",
        ).readText(),
    ).jsonObject

    override val backend: Backend
        get() = ProtonDriveBackend(gateway)

    /**
     * The recorded fixtures on a share with nothing in it but its root.
     *
     * The root link stays because it is what a connection opens — its key unlocks the tree and its hash key is what a
     * name under it is hashed with — and nothing else does, so the paths this suite reads back are only the ones it
     * wrote.
     */
    private fun emptyShare(): MockProtonDriveServer.Fixtures {
        val recorded = MockProtonDriveServer.Fixtures.load()
        return MockProtonDriveServer.Fixtures(
            shares = recorded.shares,
            tree = recorded.tree.filter { it["LinkID"]?.jsonPrimitive?.content == ROOT_LINK },
            file = recorded.file,
            events = recorded.events,
        )
    }

    @BeforeTest
    fun connect() {
        server = MockProtonDriveServer(emptyShare())
        server.remembersWrites = true
        http = HttpClient(CIO)
        ring = JniProtonKeyring()
        gateway = DriveProtonDriveGateway(
            transport = ProtonDriveTransport(
                http = http,
                identity = identity,
                sessions = object : ProtonSessionSource {
                    override suspend fun current(): ProtonSession = session

                    override suspend fun refresh(expired: ProtonSession): ProtonSession? = session
                },
                baseUrl = server.baseUrl,
            ),
            keyring = ring,
            signer = ring.unlock(
                tree.getValue("address").jsonObject.getValue("lockedKey").jsonPrimitive.content
                    .encodeToByteArray(),
                tree.getValue("address").jsonObject.getValue("passphrase").jsonPrimitive.content
                    .encodeToByteArray(),
            ),
            shareId = "share-1",
            rootLinkId = ROOT_LINK,
            cipher = cipher,
            signatureAddress = address,
            now = { writtenAt },
        )
        runBlocking { gateway.connect() }
    }

    @AfterTest
    fun stop() {
        ring.close()
        http.close()
        server.close()
    }

    /**
     * A listing this account cannot be denied.
     *
     * The contract's denied-listing case needs a folder that exists and cannot be read, which on Proton is a sharing
     * decision (`PermissionsMask`) rather than something a server can be asked for: the recorded share is one this
     * connection owns, and every folder in it is one it created. Answering `false` says the state could not be produced
     * rather than that it was tried and the listing came back.
     */
    override suspend fun denyListing(path: String): Boolean = false

    @Ignore
    @Test
    override fun theCursorTheFeedIssuesIsOneItAcceptsBack() = runTest {
        throw AssertionError("this account's feed cannot answer a cursor about a write made against this server")
    }

    @Ignore
    @Test
    override fun aWriteAndAnUpdateAreReportedInTheFeed() = runTest {
        throw AssertionError("an event about this run's own write has no path to be placed at")
    }

    @Ignore
    @Test
    override fun aDeletionIsReportedAndThePathIsGoneAfterwards() = runTest {
        throw AssertionError("an event about this run's own trash has no path to be placed at")
    }

    @Ignore
    @Test
    override fun aMoveKeepsBothEndsTheEnginesNeedToTellARenameFromADeletion() = runTest {
        throw AssertionError("an event about this run's own move has no path to be placed at")
    }

    private companion object {
        const val ROOT_LINK: String = "root-link"
    }
}
