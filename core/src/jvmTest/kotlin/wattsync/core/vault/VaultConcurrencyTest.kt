package wattsync.core.vault

import kotlinx.coroutines.test.runTest
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.exists
import wattsync.core.test.FakeBackend
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Two clients on one vault, which the format allows and this app has to survive.
 *
 * The interesting window is a directory being created: it is two writes, and a second client can win
 * both. What the loser must never do is keep writing under the id it picked, because nobody would
 * ever point at those bytes again.
 */
class VaultConcurrencyTest {

    private val crypto = JniVaultCrypto()

    /** Lets another client act in the gap between "not there" and "create it". */
    private class RacingBackend(
        private val inner: FakeBackend,
        private val intrude: suspend (String) -> Unit,
    ) : Backend by inner {

        private var intrudedOnce = false

        override suspend fun createDirectory(path: String) {
            if (!intrudedOnce && path.endsWith(Vault.FILE_SUFFIX)) {
                intrudedOnce = true
                intrude(path)
            }
            inner.createDirectory(path)
        }
    }

    @Test
    fun aLostDirectoryCreationRaceAdoptsTheWinnerAndOrphansNothing() = runTest {
        val inner = FakeBackend(exposesFeed = false)
        VaultManager.create(inner, crypto, "passphrase")
        val vault = VaultManager.unlock(inner, crypto, "passphrase")
        var winnerDirId: String? = null
        val racing = RacingBackend(inner) { nodePath ->
            val id = vault.newDirId()
            winnerDirId = id
            inner.createDirectory(nodePath)
            inner.write(Paths.join(nodePath, Vault.DIR_FILE_NAME), id.encodeToByteArray())
            inner.createDirectory(vault.dirPath(id))
        }
        val backend = VaultBackend(racing, vault)

        backend.write("shared/note.txt", "mine".encodeToByteArray())

        val winner = winnerDirId!!
        val nodePath = Paths.join(vault.dirPath(""), vault.encryptName("", "shared") + Vault.FILE_SUFFIX)
        assertEquals(
            winner,
            inner.read(Paths.join(nodePath, Vault.DIR_FILE_NAME)).decodeToString(),
            "a client must not overwrite a dir.c9r another client already wrote",
        )
        val stored = inner.read(
            Paths.join(vault.dirPath(winner), vault.encryptName(winner, "note.txt") + Vault.FILE_SUFFIX),
        )
        assertContentEquals("mine".encodeToByteArray(), vault.decryptContent(stored))
        assertTrue(
            VaultDiagnostics.unreachableDataDirectories(inner, vault).isEmpty(),
            "losing the race must not leave a data directory nothing points at",
        )
    }

    @Test
    fun aVaultWithNoRacesReportsNoUnreachableData() = runTest {
        val inner = FakeBackend(exposesFeed = false)
        VaultManager.create(inner, crypto, "passphrase")
        val vault = VaultManager.unlock(inner, crypto, "passphrase")
        val backend = VaultBackend(inner, vault)
        backend.createDirectory("docs")
        backend.write("docs/report.txt", "secret".encodeToByteArray())
        backend.write("top.txt", "also secret".encodeToByteArray())

        assertEquals(emptyList(), VaultDiagnostics.unreachableDataDirectories(inner, vault))
    }

    @Test
    fun anUnreachableDataDirectoryIsReportedAndLeftInPlace() = runTest {
        val inner = FakeBackend(exposesFeed = false)
        VaultManager.create(inner, crypto, "passphrase")
        val vault = VaultManager.unlock(inner, crypto, "passphrase")
        VaultBackend(inner, vault).write("kept.txt", ("kept".encodeToByteArray()))
        val orphan = vault.dirPath(vault.newDirId())
        inner.createDirectory(orphan)

        val unreachable = VaultDiagnostics.unreachableDataDirectories(inner, vault)

        assertEquals(listOf(orphan), unreachable)
        assertTrue(inner.exists(orphan), "reporting unreachable data must never delete it")
    }
}
