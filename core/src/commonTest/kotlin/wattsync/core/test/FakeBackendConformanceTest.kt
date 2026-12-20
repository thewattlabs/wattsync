package wattsync.core.test

import wattsync.core.spi.Backend
import wattsync.core.spi.BackendConformance

class FakeBackendConformanceTest : BackendConformance() {
    override val backend: Backend = FakeBackend()
}
