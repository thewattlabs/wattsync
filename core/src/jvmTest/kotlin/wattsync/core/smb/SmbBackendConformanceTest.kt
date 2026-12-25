package wattsync.core.smb

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlinx.coroutines.runBlocking
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendConformance
import wattsync.core.test.FakeSmbGateway

/**
 * The SPI contract, measured against [SmbBackend] over an in-memory share.
 *
 * The fake is the point: everything that can be got wrong about paths — recursion, the confined root, staging and the
 * parked copy, absent versus unreadable — is decided in `SmbBackend`, so it is measured here without a socket. What the
 * fake cannot prove is the wire, which is `SmbjGateway`'s job and is covered by the opt-in run in
 * `SmbjGatewayConformanceTest`.
 */
class SmbBackendConformanceTest : BackendConformance() {

    private lateinit var gateway: FakeSmbGateway
    private lateinit var smb: SmbBackend

    override val backend: Backend get() = smb

    @BeforeTest
    fun setup() {
        gateway = FakeSmbGateway()
        smb = SmbBackend(config(), gateway)
    }

    @AfterTest
    fun tearDown() {
        runBlocking { smb.close() }
    }

    override suspend fun denyListing(path: String): Boolean {
        gateway.denied.add(path)
        return true
    }

    companion object {
        fun config(rootPath: String = "/share"): SmbConfig = SmbConfig(
            host = "fileserver.local",
            rootPath = rootPath,
            username = "wattsy",
            password = "not-a-real-password",
        )
    }
}
