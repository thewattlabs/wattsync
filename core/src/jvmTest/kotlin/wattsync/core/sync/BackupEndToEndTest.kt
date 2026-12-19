package wattsync.core.sync

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Clock
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.local.NioLocalBackend
import wattsync.core.log.InMemoryTransferLogStore
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferResult
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.EndpointRef
import wattsync.core.model.PassphraseHandling
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.webdav.MockWebDavServer
import wattsync.core.webdav.WebDavBackend
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BackupEndToEndTest {

    @Test
    fun localToWebDavBackupIsIncremental() = runTest {
        val server = MockWebDavServer()
        val client = HttpClient(CIO)
        try {
            val webdav = WebDavBackend(client, "http://127.0.0.1:${server.port}/dav")
            val root = Files.createTempDirectory("wattsync-e2e").toFile()
            try {
                val local = NioLocalBackend(root)
                val logStore = InMemoryTransferLogStore()
                val engine = BackupEngine(MessageDigestHasher(), logStore)
                val pair = SyncPair(
                    id = "e2e-pair",
                    name = "e2e",
                    source = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
                    target = EndpointRef(BackendType.WEBDAV, "webdav", "", SideEncryption.PLAIN),
                    mode = SyncMode.BACKUP,
                    conflictPolicy = ConflictPolicy.SOURCE_WINS,
                    deletionPolicy = DeletionPolicy.KEEP_ON_TARGET,
                    passphraseHandling = PassphraseHandling.PROMPT_BEFORE_RUN,
                    schedule = null,
                    createdAt = Clock.System.now(),
                )

                File(root, "a.txt").writeText("hello")
                File(root, "sub").mkdirs()
                File(root, "sub/b.txt").writeText("world")

                val run1 = engine.run(pair, local, webdav)
                assertEquals(2, run1.uploadedFiles)
                assertEquals(0, run1.skippedFiles)
                assertTrue(webdav.read("a.txt").decodeToString() == "hello")
                assertTrue(webdav.read("sub/b.txt").decodeToString() == "world")

                val run2 = engine.run(pair, local, webdav)
                assertEquals(0, run2.uploadedFiles)
                assertEquals(2, run2.skippedFiles)

                File(root, "a.txt").writeText("changed content")
                File(root, "c.txt").writeText("brand new")
                val run3 = engine.run(pair, local, webdav)
                assertEquals(2, run3.uploadedFiles)
                assertEquals(1, run3.skippedFiles)
                assertTrue(webdav.read("a.txt").decodeToString() == "changed content")
                assertTrue(webdav.read("c.txt").decodeToString() == "brand new")

                val run4 = engine.run(pair, local, webdav)
                assertEquals(0, run4.uploadedFiles)
                assertEquals(3, run4.skippedFiles)

                val uploads = logStore.entriesForPair("e2e-pair")
                    .filter { it.direction == TransferDirection.UPLOAD && it.result == TransferResult.SUCCESS }
                assertEquals(4, uploads.size)
                assertTrue(uploads.all { it.plaintextSha256 != null && it.plaintextSha256!!.length == 64 })
            } finally {
                root.deleteRecursively()
            }
        } finally {
            client.close()
            server.close()
        }
    }
}
