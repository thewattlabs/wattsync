package wattsync.core.vault

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlinx.coroutines.test.runTest
import wattsync.core.local.NioLocalBackend
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendConformance
import wattsync.core.spi.BackendException
import wattsync.core.spi.FileEntry

/**
 * A listing failure injected underneath the vault.
 *
 * The vault encrypts every path, so a test cannot name the inner path it wants to break. Arming this
 * decorator makes the *layer below* the vault fail, which is what the denied-listing case has to
 * exercise: the question is whether the vault turns that failure into an empty folder.
 */
private class ListFailureBackend(private val inner: Backend) : Backend by inner {
    var armed: Boolean = false

    override suspend fun list(path: String): List<FileEntry> =
        if (armed) throw BackendException("injected listing failure") else inner.list(path)
}

class VaultBackendConformanceTest : BackendConformance() {

    private lateinit var root: File
    private lateinit var inner: ListFailureBackend
    private lateinit var vaulted: VaultBackend

    override val backend: Backend get() = vaulted

    @BeforeTest
    fun setup() = runTest {
        root = Files.createTempDirectory("wattsync-vault-conformance").toFile()
        inner = ListFailureBackend(NioLocalBackend(root))
        val vault = VaultManager.create(inner, JniVaultCrypto(), "conformance-passphrase")
        vaulted = VaultBackend(inner, vault)
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    override suspend fun denyListing(path: String): Boolean {
        inner.armed = true
        return true
    }
}
