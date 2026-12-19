package wattsync.core.spi

import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class InputStreamBackendInputStream(private val inner: InputStream) : BackendInputStream {
    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        withContext(Dispatchers.IO) { inner.read(buffer, offset, length) }

    override suspend fun close() {
        withContext(Dispatchers.IO) { inner.close() }
    }
}

class OutputStreamBackendOutputStream(private val inner: OutputStream) : BackendOutputStream {
    override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
        withContext(Dispatchers.IO) { inner.write(buffer, offset, length) }
    }

    override suspend fun close() {
        withContext(Dispatchers.IO) {
            inner.flush()
            inner.close()
        }
    }
}
