package wattsync.core.sftp

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlinx.coroutines.runBlocking
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendConformance

class SftpBackendConformanceTest : BackendConformance() {

    private lateinit var server: TestSftpServer
    private lateinit var sftp: SftpBackend

    override val backend: Backend get() = sftp

    @BeforeTest
    fun setup() {
        server = TestSftpServer()
        sftp = server.backend()
    }

    @AfterTest
    fun tearDown() {
        runBlocking { sftp.close() }
        restorePermissions(server.root)
        server.close()
    }

    override suspend fun denyListing(path: String): Boolean {
        if (System.getProperty("user.name") == "root") return false
        val target = File(server.root, path)
        val permissions = Files.getFileAttributeView(target.toPath(), PosixFileAttributeView::class.java)
            ?: return false
        permissions.setPermissions(PosixFilePermissions.fromString("---------"))
        return true
    }

    private fun restorePermissions(directory: File) {
        directory.walkTopDown().forEach { file ->
            file.setReadable(true)
            file.setWritable(true)
            file.setExecutable(true)
        }
    }
}
