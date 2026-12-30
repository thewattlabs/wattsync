package wattsync.core.smb

import wattsync.core.spi.BackendException

/**
 * Writes all of [length] bytes from [buffer] into a file that answers how much it accepted at a time.
 *
 * An SMB2 WRITE is one request, and the answer to it is how many bytes the server took — not how many were offered. A
 * caller that moved on by the offered count would leave the rest of the buffer unsent and the file short, which for a
 * streamed copy means a staged file that does not match the digest the run recorded for it. This loops until every byte
 * is on the server, and refuses to spin: an answer of zero bytes is a failure, not progress.
 *
 * It is a function of its own so the rule can be tested without a share: [write] is any sink that can answer partially.
 * Returns the position the next write belongs at.
 */
internal suspend fun writeFully(
    path: String,
    buffer: ByteArray,
    offset: Int,
    length: Int,
    from: Long,
    write: suspend (position: Long, offset: Int, length: Int) -> Int,
): Long {
    require(offset >= 0 && length >= 0 && offset + length <= buffer.size) {
        "a write of $length bytes at $offset does not fit a buffer of ${buffer.size}"
    }
    var position = from
    var at = offset
    var left = length
    while (left > 0) {
        val written = write(position, at, left)
        if (written <= 0) {
            throw BackendException(
                "the share accepted $written bytes of the $left it was offered at $position in $path, so the file " +
                    "cannot be completed",
            )
        }
        position += written
        at += written
        left -= written
    }
    return position
}
