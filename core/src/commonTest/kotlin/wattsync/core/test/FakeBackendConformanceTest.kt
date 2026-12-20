package wattsync.core.test

import wattsync.core.spi.Backend
import wattsync.core.spi.BackendConformance

class FakeBackendConformanceTest : BackendConformance() {

    private val fake = FakeBackend()

    override val backend: Backend = fake

    override suspend fun denyListing(path: String): Boolean {
        fake.failListFor = path
        return true
    }
}
