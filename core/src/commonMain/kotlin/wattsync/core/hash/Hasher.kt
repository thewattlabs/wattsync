package wattsync.core.hash

interface Hasher {
    fun sha256Hex(data: ByteArray): String
}
