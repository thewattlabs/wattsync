package wattsync.core.hash

interface IncrementalHasher {
    fun update(data: ByteArray, offset: Int = 0, length: Int = data.size)

    fun hex(): String
}

interface Hasher {
    fun sha256Hex(data: ByteArray): String

    fun newIncrementalSha256(): IncrementalHasher
}
