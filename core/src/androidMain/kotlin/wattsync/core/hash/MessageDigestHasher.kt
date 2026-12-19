package wattsync.core.hash

import java.security.MessageDigest

class MessageDigestHasher : Hasher {
    override fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(data)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    override fun newIncrementalSha256(): IncrementalHasher = MessageDigestIncrementalHasher()
}

private class MessageDigestIncrementalHasher : IncrementalHasher {
    private val digest = MessageDigest.getInstance("SHA-256")

    override fun update(data: ByteArray, offset: Int, length: Int) {
        digest.update(data, offset, length)
    }

    override fun hex(): String =
        digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
