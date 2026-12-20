package wattsync.core.local

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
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
        root.walkTopDown().forEach { file ->
            file.setReadable(true)
            file.setWritable(true)
            file.setExecutable(true)
        }
        root.deleteRecursively()
    }

    override suspend fun denyListing(path: String): Boolean {
        val target = File(root, path)
        val permissions = Files.getFileAttributeView(target.toPath(), PosixFileAttributeView::class.java)
            ?: return false
        if (System.getProperty("user.name") == "root") return false
        permissions.setPermissions(PosixFilePermissions.fromString("---------"))
        return true
    }
}
