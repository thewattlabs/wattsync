package wattsync.core.proton.drive

import wattsync.core.proton.ProtonContentCipher
import wattsync.core.proton.ProtonContentKey
import wattsync.core.proton.ProtonExtendedAttributes
import wattsync.core.proton.ProtonKeyHandle
import wattsync.core.proton.ProtonKeyring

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
            val links = transport.requestBlockUpload(
                ProtonRequestUploadDto(
                    volumeId = revision.volumeId,
                    linkId = revision.linkId,
                    revisionId = revision.revisionId,
                    addressId = revision.addressId,
                    blocks = digests.mapIndexed { position, digest ->
                        ProtonBlockInputDto(index = position + FIRST_BLOCK_NUMBER, digest = digest)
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

        transport.commitRevision(
            shareId = revision.shareId,
            fileId = revision.linkId,
            revisionId = revision.revisionId,
            request = ProtonCommitRevisionDto(
                manifestSignature = manifest,
                signatureAddress = signatureAddress,
                encryptedXattr = xattr,
            ),
        )
        return ProtonUploadedRevision(digests, plaintext.size.toLong())
    }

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
