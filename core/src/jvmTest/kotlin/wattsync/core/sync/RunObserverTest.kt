package wattsync.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlin.time.Clock
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.log.InMemoryTransferLogStore
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.EndpointRef
import wattsync.core.model.SideEncryption
import wattsync.core.model.SyncMode
import wattsync.core.model.SyncPair
import wattsync.core.state.InMemoryDigestManifestStore
import wattsync.core.test.FakeBackend

/**
 * The file in flight, which is the one thing a screen can show during a copy that takes minutes.
 *
 * The assertion that matters is not the path: it is *when* the path arrives. A run that reported a file after moving it
 * would leave the screen naming the previous one for the whole wait, which is the situation this exists to fix.
 */
class RunObserverTest {

    private val hasher = MessageDigestHasher()

    private fun pair(mode: SyncMode) = SyncPair(
        id = "pair-observer",
        name = "observer",
        source = EndpointRef(BackendType.LOCAL, "local", "", SideEncryption.PLAIN),
        target = EndpointRef(BackendType.WEBDAV, "webdav", "", SideEncryption.PLAIN),
        mode = mode,
        conflictPolicy = ConflictPolicy.SOURCE_WINS,
        deletionPolicy = DeletionPolicy.KEEP_ON_TARGET,
        schedule = null,
        createdAt = Clock.System.now(),
    )

    private class Recording(private val target: FakeBackend) : RunObserver {
        val started = mutableListOf<Pair<String, Long?>>()
        val targetPathsAtStart = mutableListOf<Set<String>>()

        override fun onFileStarted(path: String, sizeBytes: Long?) {
            started.add(path to sizeBytes)
            targetPathsAtStart.add(target.files.keys.toSet())
        }
    }

    @Test
    fun aBackupNamesEachFileBeforeItsBytesMove() = runTest {
        val source = FakeBackend(exposesFeed = false)
        val target = FakeBackend()
        source.files["a.txt"] = "hello".encodeToByteArray()
        source.files["sub/b.txt"] = "world!!".encodeToByteArray()
        val observer = Recording(target)

        val summary = BackupEngine(hasher, InMemoryTransferLogStore(), observer = observer)
            .run(pair(SyncMode.BACKUP), source, target)

        assertEquals(2, summary.uploadedFiles)
        assertEquals(setOf("a.txt", "sub/b.txt"), observer.started.map { it.first }.toSet())
        assertEquals(5L, observer.started.first { it.first == "a.txt" }.second, "the listing already knew the size")
        assertEquals(7L, observer.started.first { it.first == "sub/b.txt" }.second)
        observer.started.forEachIndexed { index, pair ->
            assertTrue(
                pair.first !in observer.targetPathsAtStart[index],
                "the report for ${pair.first} arrived before its own bytes were written",
            )
        }
    }

    @Test
    fun aCheckNamesEachFileItExaminesEvenAtADepthThatReadsNothing() = runTest {
        val backend = FakeBackend()
        backend.files["a.txt"] = "hello".encodeToByteArray()
        val observer = Recording(backend)

        val summary = VerifyEngine(
            hasher,
            InMemoryDigestManifestStore(),
            InMemoryTransferLogStore(),
            observer = observer,
        ).run(pair(SyncMode.BACKUP), backend, backend, IntegrityDepth.STRUCTURE)

        assertEquals(1, summary.examined)
        assertEquals(0L, summary.bytesRead, "STRUCTURE reads no content")
        assertEquals(listOf<Pair<String, Long?>>("a.txt" to 5L), observer.started.toList())
    }

    @Test
    fun aRunWithNoObserverIsUnchanged() = runTest {
        val source = FakeBackend(exposesFeed = false)
        val target = FakeBackend()
        source.files["a.txt"] = "hello".encodeToByteArray()

        val summary = BackupEngine(hasher, InMemoryTransferLogStore())
            .run(pair(SyncMode.BACKUP), source, target)

        assertEquals(1, summary.uploadedFiles)
        assertEquals("hello", target.files["a.txt"]?.decodeToString().orEmpty())
    }

    @Test
    fun theNoneObserverIsSafeToCall() {
        RunObserver.None.onFileStarted("a.txt", 5L)
        RunObserver.None.onFileStarted("a.txt", null)
    }
}
