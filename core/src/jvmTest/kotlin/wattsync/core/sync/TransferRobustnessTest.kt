package wattsync.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import wattsync.core.hash.DigestKind
import wattsync.core.hash.DigestSink
import wattsync.core.hash.Hasher
import wattsync.core.hash.MessageDigestHasher
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.ProviderDigestKind
import wattsync.core.spi.Streaming
import wattsync.core.test.FakeBackend

/**
 * The three promises a streamed copy makes besides moving the bytes: it stops when it is told to, it reports the failure
 * that happened rather than the one the cleanup produced, and it does not hash a file twice for a digest that will be
 * thrown away.
 *
 * All three are about what a copy *does not* do, so each is measured by counting: reads, suppressed exceptions, digest
 * sinks. A timing would not tell any of them apart from luck.
 */
class TransferRobustnessTest {

    private val hasher = MessageDigestHasher()

    /** A source that fills its buffer without touching a disk, and suspends once per read the way a transport does. */
    private class EndlessSource(private val chunk: Int = 1024) : ByteSource {
        var reads: Int = 0
        var closed: Boolean = false

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            reads += 1
            yield()
            val take = minOf(length, chunk)
            for (index in 0 until take) buffer[offset + index] = (index % 251).toByte()
            return take
        }

        override suspend fun close() {
            closed = true
        }
    }

    private class FailingSource(private val message: String) : ByteSource {
        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            throw BackendException(message)

        override suspend fun close(): Unit = throw BackendException("the source could not be closed")
    }

    private class RecordingSink : ByteSink {
        var aborted: Boolean = false

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) = Unit

        override suspend fun flush() = Unit

        override suspend fun close() = Unit

        override suspend fun abort() {
            aborted = true
            throw BackendException("the cleanup failed")
        }
    }

    private fun backendOver(source: () -> ByteSource, sink: () -> ByteSink = { RecordingSink() }): Backend {
        val inner = FakeBackend(exposesFeed = false).apply { files["f.bin"] = "seed".encodeToByteArray() }
        return object : Backend by inner {
            override val streaming: Streaming = object : Streaming {
                override suspend fun openSource(path: String): ByteSource = source()
                override suspend fun openSink(path: String): ByteSink = sink()
            }
        }
    }

    @Test
    fun aCopyStopsWithinABufferWhenItsJobIsCancelled() = runTest {
        val source = EndlessSource()
        val sink = RecordingSink()
        val sourceBackend = backendOver({ source })
        val targetBackend = backendOver({ error("unused") }, { sink })

        val job = launch { copyInto(sourceBackend, targetBackend, "f.bin", ".wattsync-tmp-f.bin", hasher) }
        while (source.reads < 5) yield()
        job.cancel()
        job.join()

        assertTrue(source.closed, "the source is closed when the copy is abandoned")
        assertTrue(sink.aborted, "and the staged sink is aborted, so nothing half-written is left to be moved")
        assertTrue(
            source.reads <= 6,
            "the copy stopped at the buffer it was cancelled in, not at the end of the file: ${source.reads} reads",
        )
    }

    @Test
    fun aCleanupThatFailsDoesNotReplaceTheFailureItCleansUpAfter() = runTest {
        val sourceBackend = backendOver({ FailingSource("the source failed") })
        val targetBackend = backendOver({ error("unused") }, { RecordingSink() })

        val failure = assertFailsWith<BackendException> {
            copyInto(sourceBackend, targetBackend, "f.bin", ".wattsync-tmp-f.bin", hasher)
        }

        assertEquals("the source failed", failure.message, "the row says what went wrong, not what went wrong after it")
        val suppressed = failure.suppressedExceptions.mapNotNull { it.message }
        assertTrue(
            suppressed.contains("the cleanup failed"),
            "and the two cleanup failures are attached rather than substituted: $suppressed",
        )
        assertTrue(
            suppressed.contains("the source could not be closed"),
            "including the source's own close: $suppressed",
        )
    }

    /** A hasher that records which digests a pass asked for, which is how "no second pass" is measured. */
    private class CountingHasher(private val inner: Hasher = MessageDigestHasher()) : Hasher by inner {
        val kinds: MutableList<DigestKind> = mutableListOf()

        override fun incremental(kind: DigestKind): DigestSink {
            kinds += kind
            return inner.incremental(kind)
        }
    }

    private fun copyWith(witnessKind: ProviderDigestKind?): List<DigestKind> {
        val counting = CountingHasher()
        val source = backendOver({ object : ByteSource {
            private var served = false
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (served) return 0
                served = true
                for (index in 0 until 64) buffer[offset + index] = index.toByte()
                return 64
            }
            override suspend fun close() = Unit
        } })
        val target = backendOver({ error("unused") }, { RecordingSink() })
        kotlinx.coroutines.runBlocking {
            copyInto(source, target, "f.bin", ".wattsync-tmp-f.bin", counting, witnessKind)
        }
        return counting.kinds
    }

    @Test
    fun aWitnessThisAppCannotComputeCostsNoSecondPass() {
        val plain = copyWith(null)
        val token = copyWith(ProviderDigestKind.PROVIDER_ETAG)

        assertEquals(plain, token, "a token is compared with itself, so computing it over the bytes would be wasted")

        val blake3 = copyWith(ProviderDigestKind.BLAKE3)
        assertEquals(plain.size + 1, blake3.size, "a digest that is compared against the provider's is computed once")
        assertEquals(1, blake3.count { it == DigestKind.BLAKE3 })
        assertEquals(0, plain.count { it == DigestKind.BLAKE3 })
    }
}
