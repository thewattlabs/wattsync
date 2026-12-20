package wattsync.core.webdav

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendConformance

class WebDavBackendConformanceTest : BackendConformance() {

    private lateinit var server: MockWebDavServer
    private lateinit var client: HttpClient
    private lateinit var dav: WebDavBackend

    override val backend: Backend get() = dav

    @BeforeTest
    fun setup() {
        server = MockWebDavServer()
        client = HttpClient(CIO)
        dav = WebDavBackend(
            client,
            "http://127.0.0.1:${server.port}/dav",
            allowInsecureConnection = true,
        )
    }

    @AfterTest
    fun tearDown() {
        client.close()
        server.close()
    }

    override suspend fun denyListing(path: String): Boolean {
        server.deniedPaths.add("/dav/$path")
        return true
    }
}
