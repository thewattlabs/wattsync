package wattsync.core.proton.drive

import wattsync.core.spi.ByteSource
import wattsync.core.proton.ProtonContentCipher
import wattsync.core.proton.ProtonContentKey
import wattsync.core.proton.ProtonExtendedAttributes
import wattsync.core.proton.ProtonKeyring

/**
 * A revision's blocks, fetched, checked and decrypted.
 *
 * Proton splits a file into blocks of at most 4 MiB of *plaintext*, encrypts each one as an OpenPGP message under the
 * revision's content key, and records two independent facts about the result: a SHA-256 of each block's ciphertext in
 * the revision body, and the plaintext block layout in the revision's XAttr, which only the file's own key can read.
 * This class checks both and then decrypts, so a block that arrived cut short, a digest that does not match, a file
 * whose declared sizes do not add up, and a block that does not decrypt with the content key it was named with are each
 * refused rather than handed on as a file.
 *
 * Two rules about the numbers, both taken from Proton's own clients rather than from arithmetic that looks tidy:
 * `Revision.Size` and the XAttr's `BlockSizes` are **plaintext** sizes (`go-proton-api`'s `RevisionMetadata.Size`, and
 * the `RevisionAttrs` an upload declares), so a ciphertext block's length is *not* its `BlockSizes` entry and is never
 * compared with it. The encrypted length lives in the link's own `Size`, which this class does not fetch. What can be
 * compared is the file with itself: the block sizes must sum to the size the file declares, the revision must have
 * exactly as many blocks as the XAttr describes, and the plaintext that comes back must be the size it promised.
 *
 * What is not checked here is the revision's manifest signature — the signature over the concatenated block digests that
 * says who uploaded the file — because it needs the signer key and this class is handed blocks rather than a connection.
 * [DriveProtonDriveGateway] verifies it before it asks for a single block, so the digests this class checks each block
 * against are the ones a verified manifest pinned; a caller that uses this class directly is responsible for that check,
 * and the class it belongs to is where the signer lives.
 */
class ProtonDriveContent(
    private val transport: ProtonDriveTransport,
    private val keyring: ProtonKeyring,
    private val cipher: ProtonContentCipher,
) {

    /**
     * One revision's file, verified and decrypted, in block order.
     *
     * [contentKey] is the revision's own session key, unwrapped from the content-key packet with the node key; [expected]
     * is the revision's decrypted XAttr — the only description of the file that Proton could not have written on the
     * service's behalf. Every block is checked against the digest the *revision* declares, the layout is checked against
     * the XAttr, and only then is each block decrypted, so nothing is decrypted before it is known to be the block
     * Proton named.
     */
    suspend fun read(
        shareId: String,
        fileLinkId: String,
        revisionId: String,
        contentKey: ProtonContentKey,
        expected: ProtonExtendedAttributes,
    ): ProtonDecryptedContent =
        read(transport.revision(shareId, fileLinkId, revisionId), contentKey, expected)

    /**
     * The same read, over a revision the caller already fetched.
     *
     * A download has to look at the revision twice — once for its XAttr, which only the file's own key can read, and once
     * for its blocks — so the caller that fetched it hands it over rather than making this class ask again for a body it
     * was just given.
     */
    suspend fun read(
        revision: ProtonRevisionDto,
        contentKey: ProtonContentKey,
        expected: ProtonExtendedAttributes,
    ): ProtonDecryptedContent {
        val blocks = revision.blocks.sortedBy { it.index }
        requireLayout(blocks.map { it.index }, expected)

        val pieces = blocks.map { block ->
            val bytes = transport.block(block)
            if (!keyring.verifyBlock(block.hash, bytes)) {
                throw ProtonDriveError.CorruptBlock(
                    block.index,
                    "block ${block.index} of ${revision.revisionId} does not hash to the digest its revision declares: " +
                        "${bytes.size} bytes arrived and they are not what Proton sent",
                )
            }
            cipher.decryptBlock(contentKey, bytes)
        }

        val total = pieces.sumOf { it.size }
        if (total.toLong() != expected.sizeBytes) {
            throw ProtonDriveError.Malformed(
                "the revision decrypted to $total bytes and its XAttr declares ${expected.sizeBytes}",
            )
        }
        return ProtonDecryptedContent(pieces, expected)
    }

    /**
     * The same file, decrypted a block at a time rather than all at once.
     *
     * The layout check still runs before a single byte is fetched — a file whose own numbers disagree is refused rather
     * than streamed as a shorter one — but the blocks are fetched, verified and decrypted one at a time, so a caller that
     * copies the stream to another backend never holds the file. What that costs is the last check the whole-file read
     * makes: the running total cannot be compared with the XAttr's size until the stream ends, so a file that declares
     * the wrong size is refused at the end rather than at the start. That is what a stream means, and [close] says the
     * same thing to a caller that stops early.
     */
    suspend fun openStream(
        revision: ProtonRevisionDto,
        contentKey: ProtonContentKey,
        expected: ProtonExtendedAttributes,
    ): ProtonContentStream {
        val blocks = revision.blocks.sortedBy { it.index }
        requireLayout(blocks.map { it.index }, expected)
        return ProtonContentStream(transport, keyring, cipher, contentKey, blocks, expected)
    }

    /**
     * Whether the revision can describe the file the XAttr describes.
     *
     * Checked before a single block is fetched, because a file whose own numbers disagree will not be fixed by
     * downloading it: an empty or truncated answer would look like a shorter file rather than like a refusal.
     */
    private fun requireLayout(indices: List<Int>, expected: ProtonExtendedAttributes) {
        val declared = expected.blockSizes
        if (indices != indices.indices.toList()) {
            throw ProtonDriveError.Malformed(
                "the revision's blocks are not numbered 0..${indices.size - 1}: $indices",
            )
        }
        if (indices.size != declared.size) {
            throw ProtonDriveError.Malformed(
                "the file declares ${declared.size} blocks and the revision carries ${indices.size}",
            )
        }
        val total = declared.sum()
        if (total != expected.sizeBytes) {
            throw ProtonDriveError.Malformed(
                "the file declares ${expected.sizeBytes} bytes but its blocks add up to $total",
            )
        }
    }
}

/**
 * One revision's decrypted file, block by block.
 *
 * The blocks are kept apart as well as joined: Proton quantifies a block's *plaintext* in the XAttr, so a caller that
 * wants to write the file out in the same shape — an upload, or a byte-range fetch — needs the boundaries that arrived
 * rather than only the concatenation.
 */
class ProtonDecryptedContent internal constructor(
    val blocks: List<ByteArray>,
    expected: ProtonExtendedAttributes,
) {
    /** What the file says its plaintext blocks are, in order, from the decrypted XAttr. */
    val blockSizes: List<Long> = expected.blockSizes

    /** The plaintext size the file declares, which [plaintext] is checked against. */
    val sizeBytes: Long = expected.sizeBytes

    /** The file itself, block after block. */
    val plaintext: ByteArray = ByteArray(blocks.sumOf { it.size }).also { joined ->
        var at = 0
        for (block in blocks) {
            block.copyInto(joined, at)
            at += block.size
        }
    }
}

/**
 * One revision's file as a [ByteSource]: a block fetched, checked and decrypted only when its bytes are asked for.
 *
 * The digest check is the same one the whole-file read makes and is made at the same point — before the block is
 * decrypted — so a stream cannot hand on a block Proton did not write. The size check is the one that moves: it runs when
 * the last block has been served, because until then the total is not known.
 */
class ProtonContentStream internal constructor(
    private val transport: ProtonDriveTransport,
    private val keyring: ProtonKeyring,
    private val cipher: ProtonContentCipher,
    private val contentKey: ProtonContentKey,
    private val blocks: List<ProtonBlockDto>,
    private val expected: ProtonExtendedAttributes,
) : ByteSource {
    private var next = 0
    private var block: ByteArray = ByteArray(0)
    private var offset = 0
    private var delivered = 0L
    private var done = false

    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        require(offset >= 0 && length >= 0 && offset + length <= buffer.size) {
            "a read of $length bytes at $offset does not fit a buffer of ${buffer.size}"
        }
        if (done || length == 0) return 0

        if (this.offset >= block.size && !fetch()) return 0

        val count = minOf(length, block.size - this.offset)
        block.copyInto(buffer, offset, this.offset, this.offset + count)
        this.offset += count
        delivered += count
        return count
    }

    /** The next block, or `false` when the revision has no more and the total agrees with the XAttr. */
    private suspend fun fetch(): Boolean {
        if (next >= blocks.size) {
            if (delivered != expected.sizeBytes) {
                throw ProtonDriveError.Malformed(
                    "the stream decrypted to $delivered bytes and its XAttr declares ${expected.sizeBytes}",
                )
            }
            done = true
            return false
        }

        val entry = blocks[next]
        next += 1
        val bytes = transport.block(entry)
        if (!keyring.verifyBlock(entry.hash, bytes)) {
            throw ProtonDriveError.CorruptBlock(
                entry.index,
                "block ${entry.index} does not hash to the digest its revision declares: ${bytes.size} bytes " +
                    "arrived and they are not what Proton sent",
            )
        }
        block = cipher.decryptBlock(contentKey, bytes)
        offset = 0
        return true
    }

    /**
     * Stop reading.
     *
     * Nothing is buffered beyond the block in hand, so closing only drops it — and a stream that was closed before its
     * last block makes no claim about the file's size, which is the same answer the whole-file read would have given
     * before it had every block.
     */
    override suspend fun close() {
        done = true
        block = ByteArray(0)
        offset = 0
    }
}
