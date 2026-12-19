package wattsync.core.hash

import java.security.MessageDigest

class MessageDigestHasher : Hasher {
    override fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(data)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
