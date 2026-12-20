package wattsync.core.local

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendConformance

class NioLocalBackendConformanceTest : BackendConformance() {

    private lateinit var root: File
    private lateinit var local: NioLocalBackend

    override val backend: Backend get() = local

    @BeforeTest
    fun setup() {
        root = Files.createTempDirectory("wattsync-nio-conformance").toFile()
        local = NioLocalBackend(root)
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }
}
