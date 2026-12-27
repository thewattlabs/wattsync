package wattsync.core.filen

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlinx.coroutines.test.runTest
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendConformance

class FilenBackendConformanceTest : BackendConformance() {

    private lateinit var server: MockFilenServer
    private lateinit var client: HttpClient
    private lateinit var filen: FilenBackend

    override val backend: Backend get() = filen

    @BeforeTest
    fun setup() = runTest {
        server = MockFilenServer()
        client = HttpClient(CIO)
        filen = FilenBackend.connect(
            client,
            JniFilenCrypto(),
            MessageDigestHasher(),
            server.email,
            server.password,
            rootPath = "",
            endpoints = FilenEndpoints(
                gateway = listOf(server.url),
                ingest = listOf(server.url),
                egest = listOf(server.url),
            ),
            retry = FilenRetryPolicy.once,
        )
    }

    @AfterTest
    fun tearDown() {
        client.close()
        server.close()
    }

    override suspend fun denyListing(path: String): Boolean {
        server.denyNonRootFolderListing = true
        return true
    }
}
