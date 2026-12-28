package wattsync.core.proton.drive

import wattsync.core.spi.ByteSink
import wattsync.core.proton.ProtonContentCipher
import wattsync.core.proton.ProtonContentDigest
import wattsync.core.proton.ProtonContentKey
import wattsync.core.proton.ProtonExtendedAttributes
import wattsync.core.proton.ProtonKeyHandle
import wattsync.core.proton.ProtonKeyring
import kotlin.io.encoding.Base64

/**
 * A revision's blocks, encrypted, uploaded and committed.
 *
 * The mirror of [ProtonDriveContent], and it has to be: a block is stored under the digest its upload declared, the
 * revision's manifest signature is over those digests, and the attributes say what the plaintext was — so the three
 * values a download checks are the three this writes. Everything Proton's own clients do between "here is a draft
 * revision" and "the file now reads like this" is here, in their order: encrypt, digest, ask where the blocks go, send
 * them, then commit with the manifest and the attributes.
 *
 * Four facts are taken from those clients rather than chosen:
 *
 * - A block is at most 4 MiB of *plaintext*, which `@protontech/drive-sdk` writes as `FILE_CHUNK_SIZE` and the Go client
 *   as `uploadBlockSize`. Neither reads the share's own `BlockSize` for this, so neither does this.
 * - A block's digest is the base64 SHA-256 of its *ciphertext*, and the file's is the hex SHA-1 of its plaintext — one
 *   digest over the whole file, fed block after block.
 * - An upload numbers its blocks from **1** (`index++` before encrypting in the SDK, `for index := 1;` in the Go
 *   client), and asks for their places in one request. A committed revision is numbered from 0 by the service, which is
 *   what [ProtonDriveContent] reads back, so the numbering here is the upload's and not a claim about the revision body.
 * - An empty file has no blocks: the SDK's `ceil(size / chunk)` is 0, no upload is requested, and the commit carries an
 *   empty block list with a size of 0.
 *
 * What it does not do is decide *where* a revision goes or whether one may be written at all: that is
 * [DriveProtonDriveGateway]'s, together with the rules about revisions and trash that #117 is about. This class is handed
 * a draft revision and the keys it is written with, and it either commits it or says why it could not.
 */
class ProtonDriveUpload(
    private val transport: ProtonDriveTransport,
    private val keyring: ProtonKeyring,
    private val cipher: ProtonContentCipher,
) {

    /**
     * Encrypt [plaintext] into the draft revision's blocks, upload them, and commit the revision.
     *
     * [modificationTime] is the file's own — the API's `ModifyTime` is the upload time, which is why the attributes carry
     * it — and [signatureAddress] is the address whose key signed the manifest and sealed the attributes, so a later
     * download can find that key by name. Nothing is recorded on this side: until [commitRevision] answers, the revision
     * is a draft and the file still reads as its previous version, which is the last of the three write rules.
     */
    suspend fun write(
        revision: ProtonUploadRevision,
        signer: ProtonKeyHandle,
        signatureAddress: String,
        plaintext: ByteArray,
        modificationTime: String,
    ): ProtonUploadedRevision {
        val blocks = blocksOf(plaintext)
        val encrypted = blocks.map { block -> cipher.encryptBlock(revision.contentKey, block) }
        val digests = encrypted.map { unit -> keyring.blockDigest(unit) }

        val attributes = ProtonExtendedAttributes(
            modificationTime = modificationTime,
            sizeBytes = plaintext.size.toLong(),
            blockSizes = blocks.map { block -> block.size.toLong() },
            digests = mapOf(SHA1 to keyring.contentDigest(plaintext)),
        )
        val xattr = keyring.encryptXattr(revision.nodeKey, signer, attributes).decodeToString()
        val manifest = keyring.signManifest(signer, digests).decodeToString()

        if (digests.isNotEmpty()) {
            val links = transport.requestBlockPlaces(
                ProtonBlockPlaceRequestDto(
                    volumeId = revision.volumeId,
                    linkId = revision.linkId,
                    revisionId = revision.revisionId,
                    addressId = revision.addressId,
                    blocks = blocks.mapIndexed { position, block ->
                        placeOf(
                            keyring = keyring,
                            revision = revision,
                            signer = signer,
                            number = position + FIRST_BLOCK_NUMBER,
                            plaintext = block,
                            encrypted = encrypted[position],
                        )
                    },
                ),
            ).associateBy { it.index }
            for ((position, unit) in encrypted.withIndex()) {
                val number = position + FIRST_BLOCK_NUMBER
                val link = links[number]
                    ?: throw ProtonDriveError.Malformed(
                        "the service answered ${links.size} places for the ${encrypted.size} blocks of revision " +
                            "${revision.revisionId} and none of them is block $number",
                    )
                transport.uploadBlock(link, unit)
            }
        }

        transport.commitDraftRevision(
            volumeId = revision.volumeId,
            fileId = revision.linkId,
            revisionId = revision.revisionId,
            request = ProtonCommitDraftDto(
                manifestSignature = manifest,
                encryptedXattr = xattr,
                signatureAddress = signatureAddress,
            ),
        )
        return ProtonUploadedRevision(digests, plaintext.size.toLong())
    }

    /**
     * The same commit as [write], for a file that arrives a buffer at a time.
     *
     * The sink encrypts and uploads each 4 MiB block as it fills, so nothing holds the file: what it does hold is the
     * digests the manifest will cover, the plaintext sizes the XAttr declares, and one running SHA-1 of the plaintext.
     * [onFinished] is called once, whether the write committed or was abandoned — it is where the caller releases the
     * node key it opened for this file. [onCommitted] is called only when the service has accepted the commit, with the
     * link and the size, which is where a caller records the file in its own tree: a commit that never happened must not
     * leave a name behind.
     */
    fun openSink(
        revision: ProtonUploadRevision,
        signer: ProtonKeyHandle,
        signatureAddress: String,
        modificationTime: String,
        onFinished: () -> Unit = {},
        onCommitted: suspend (String, Long) -> Unit = { _, _ -> },
    ): ByteSink = ProtonUploadSink(
        transport = transport,
        keyring = keyring,
        cipher = cipher,
        revision = revision,
        signer = signer,
        signatureAddress = signatureAddress,
        modificationTime = modificationTime,
        onFinished = onFinished,
        onCommitted = onCommitted,
    )

    /**
     * The plaintext, cut the way Proton cuts it.
     *
     * A copy per block rather than a slice of the caller's array, because a block is encrypted, digested and sent on its
     * own and an error partway through should not be able to change the file underneath the run. An empty file is no
     * blocks at all, not one empty one: that is what the SDK's own chunk count answers, and a revision with a single
     * zero-length block is a shape no client writes.
     */
    private fun blocksOf(plaintext: ByteArray): List<ByteArray> {
        if (plaintext.isEmpty()) return emptyList()
        val out = mutableListOf<ByteArray>()
        var at = 0
        while (at < plaintext.size) {
            val to = minOf(at + BLOCK_SIZE, plaintext.size)
            out += plaintext.copyOfRange(at, to)
            at = to
        }
        return out
    }

    companion object {
        /** The plaintext size of one block: 4 MiB, as `@protontech/drive-sdk`'s `FILE_CHUNK_SIZE` writes it. */
        const val BLOCK_SIZE: Int = 4 * 1024 * 1024

        /** The number an upload gives its first block, as both clients Proton ships do. */
        const val FIRST_BLOCK_NUMBER: Int = 1

        /** The one key Proton's attributes carry in `Digests`, whose value is the plaintext SHA-1. */
        const val SHA1: String = "SHA1"
    }
}

/**
 * Where a draft revision is, and the two keys it is written with.
 *
 * A value rather than seven parameters, and the two keys say why: the content key encrypts the blocks and the node key
 * seals the attributes, and a caller that mixed up which was which would write a revision nothing could read.
 * [volumeId] and [addressId] are the share's, carried here because a block request is addressed by the volume and charged
 * to the address rather than by the share.
 */
class ProtonUploadRevision(
    val shareId: String,
    val volumeId: String,
    val addressId: String,
    val linkId: String,
    val revisionId: String,
    val contentKey: ProtonContentKey,
    val nodeKey: ProtonKeyHandle,
    /** The revision's content key packet, base64 as the link carries it, which is what a verifier token is derived from. */
    val contentKeyPacket: String,
    /** Whether the draft created the node as well, so an abandoned write deletes the name it made and not just the draft. */
    val isNew: Boolean,
)

/**
 * What a committed revision says its blocks are.
 *
 * The digests are the ones the manifest covers, in upload order, so a caller that wants to check what it just wrote — or
 * to log it — has the same values the service was given rather than a re-computation.
 */
class ProtonUploadedRevision(
    val blockDigests: List<String>,
    val sizeBytes: Long,
)

/**
 * A file being written into a draft revision, one block at a time.
 *
 * The rules are [ProtonDriveUpload.write]'s, applied per block instead of to a copy of the whole file: a block is at most
 * 4 MiB of plaintext, its digest is the base64 SHA-256 of its ciphertext, blocks are numbered from 1, and an empty file is
 * no blocks at all — so an empty stream commits a revision with no block list and a size of 0.
 *
 * An abandoned write deletes what it opened: the draft revision, and for a create the node it made. Nothing is
 * committed either way, so the file reads as it did, but a draft the service still holds is a name a later upload has to
 * take over and blocks nothing refers to.
 */
class ProtonUploadSink internal constructor(
    private val transport: ProtonDriveTransport,
    private val keyring: ProtonKeyring,
    private val cipher: ProtonContentCipher,
    private val revision: ProtonUploadRevision,
    private val signer: ProtonKeyHandle,
    private val signatureAddress: String,
    private val modificationTime: String,
    private val onFinished: () -> Unit,
    private val onCommitted: suspend (String, Long) -> Unit,
) : ByteSink {
    private val block = ByteArray(ProtonDriveUpload.BLOCK_SIZE)
    private var filled = 0
    private val digest: ProtonContentDigest = keyring.contentDigestStream()
    private val digests = mutableListOf<String>()
    private val sizes = mutableListOf<Long>()
    private var total = 0L
    private var finished = false

    override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
        require(!finished) { "the sink for revision ${revision.revisionId} is closed" }
        require(offset >= 0 && length >= 0 && offset + length <= buffer.size) {
            "a write of $length bytes at $offset does not fit a buffer of ${buffer.size}"
        }
        var from = offset
        var remaining = length
        while (remaining > 0) {
            val take = minOf(remaining, block.size - filled)
            buffer.copyInto(block, filled, from, from + take)
            filled += take
            from += take
            remaining -= take
            if (filled == block.size) sendBlock()
        }
    }

    /** A block is sent the moment it is full, so there is nothing to flush but the partial one [close] sends. */
    override suspend fun flush() = Unit

    override suspend fun close() {
        if (finished) return
        try {
            if (filled > 0) sendBlock()
            commit()
        } finally {
            finish()
        }
    }

    /**
     * Abandon the write.
     *
     * Nothing is committed, so the file still reads as it did: on a create there is no active revision to read, and on a
     * revise the previous revision is still the active one. What this adds is the deletion the reference clients make —
     * the draft revision goes, and for a create the node with it — so the service holds neither a draft a later upload
     * would have to take over nor blocks nothing refers to. [finish] runs either way, because the node key is the
     * caller's to release whether or not the service took the delete.
     */
    override suspend fun abort() {
        if (finished) return
        try {
            transport.deleteDraftRevision(revision.volumeId, revision.linkId, revision.revisionId)
            if (revision.isNew) transport.deleteDraftNode(revision.volumeId, revision.linkId)
        } finally {
            finish()
        }
    }

    private suspend fun sendBlock() {
        val plaintext = block.copyOf(filled)
        filled = 0
        val number = digests.size + ProtonDriveUpload.FIRST_BLOCK_NUMBER
        val encrypted = cipher.encryptBlock(revision.contentKey, plaintext)
        digests += keyring.blockDigest(encrypted)
        sizes += plaintext.size.toLong()
        total += plaintext.size.toLong()
        digest.update(plaintext, 0, plaintext.size)

        val places = transport.requestBlockPlaces(
            ProtonBlockPlaceRequestDto(
                volumeId = revision.volumeId,
                linkId = revision.linkId,
                revisionId = revision.revisionId,
                addressId = revision.addressId,
                blocks = listOf(
                    placeOf(
                        keyring = keyring,
                        revision = revision,
                        signer = signer,
                        number = number,
                        plaintext = plaintext,
                        encrypted = encrypted,
                    ),
                ),
            ),
        )
        val place = places.firstOrNull { it.index == number }
            ?: throw ProtonDriveError.Malformed(
                "the service answered ${places.size} places for the ${number}th block of revision " +
                    "${revision.revisionId} and none of them is block $number",
            )
        transport.uploadBlock(place, encrypted)
    }

    private suspend fun commit() {
        val attributes = ProtonExtendedAttributes(
            modificationTime = modificationTime,
            sizeBytes = total,
            blockSizes = sizes,
            digests = mapOf(ProtonDriveUpload.SHA1 to digest.finishHex()),
        )
        val xattr = keyring.encryptXattr(revision.nodeKey, signer, attributes).decodeToString()
        val manifest = keyring.signManifest(signer, digests).decodeToString()
        transport.commitDraftRevision(
            volumeId = revision.volumeId,
            fileId = revision.linkId,
            revisionId = revision.revisionId,
            request = ProtonCommitDraftDto(
                manifestSignature = manifest,
                encryptedXattr = xattr,
                signatureAddress = signatureAddress,
            ),
        )
        onCommitted(revision.linkId, total)
    }

    private fun finish() {
        finished = true
        runCatching { digest.close() }
        onFinished()
    }
}

/**
 * The place one block of [revision] asks for, with the two fields a v2 place request carries beside its index.
 *
 * `EncSignature` is a detached signature over the block's *plaintext*, sealed to the file key and armored, and
 * `Verifier.Token` is the content key's own code XORed with the head of that block's ciphertext — the pair the reference
 * clients send for every block they encrypt. Proton marks both deprecated and still accepts neither or both, so a
 * service that checks them sees the values this client's keys produced, and a service that ignores them keeps working.
 */
private fun placeOf(
    keyring: ProtonKeyring,
    revision: ProtonUploadRevision,
    signer: ProtonKeyHandle,
    number: Int,
    plaintext: ByteArray,
    encrypted: ByteArray,
): ProtonBlockPlaceDto = ProtonBlockPlaceDto(
    index = number,
    armoredSignature = keyring.blockSignature(signer, revision.nodeKey, plaintext).decodeToString(),
    verifier = ProtonBlockVerifierDto(
        token = Base64.Default.encode(keyring.verificationToken(revision.contentKeyPacket, encrypted)),
    ),
)
