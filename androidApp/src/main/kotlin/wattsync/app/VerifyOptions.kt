package wattsync.app

import wattsync.core.model.BackendType
import wattsync.core.model.SyncMode
import wattsync.core.sync.IntegrityDepth

/**
 * One depth offered by the sheet, with what it will cost and why it may not be offered.
 *
 * [unavailableReason] is a string resource id, because the reason a depth is missing is a sentence for a person —
 * "this provider declares no digest" — and never a silent absence.
 */
data class VerifyOption(
    val depth: IntegrityDepth,
    val estimatedBytes: Long,
    val unavailableReason: Int? = null,
)

/**
 * The depths this pair can actually honour, in cost order.
 *
 * A level is offered only when the side being checked can answer it: `WITNESS` needs a backend that declares a
 * digest, `SAMPLE` one that can read a range, and a Cryptomator vault side can offer neither because the only digest
 * and the only ranges it could produce are over ciphertext. `FULL` is always available, which is the depth that
 * makes the feature honest on SFTP and SMB.
 */
fun verifyOptions(pair: StoredPair, fileCount: Int, totalBytes: Long): List<VerifyOption> {
    val sides = verifiedSides(pair)
    val witnessAvailable = sides.isNotEmpty() && sides.all { it.isVault.not() && it.type in WITNESS_TYPES }
    val sampleAvailable = sides.isNotEmpty() && sides.all { it.isVault.not() && it.type in SAMPLE_TYPES }
    return listOf(
        VerifyOption(IntegrityDepth.STRUCTURE, estimatedBytes = 0),
        VerifyOption(
            depth = IntegrityDepth.WITNESS,
            estimatedBytes = 0,
            unavailableReason = if (witnessAvailable) {
                null
            } else if (sides.any { it.isVault }) {
                R.string.verify_depth_unavailable_vault
            } else {
                R.string.verify_depth_unavailable_no_witness
            },
        ),
        VerifyOption(
            depth = IntegrityDepth.SAMPLE,
            estimatedBytes = minOf(totalBytes, fileCount.toLong() * SAMPLE_BYTES * 2),
            unavailableReason = if (sampleAvailable) {
                null
            } else if (sides.any { it.isVault }) {
                R.string.verify_depth_unavailable_vault
            } else {
                R.string.verify_depth_unavailable_no_range
            },
        ),
        VerifyOption(IntegrityDepth.FULL, estimatedBytes = totalBytes),
    )
}

/**
 * The depth to offer first: the cheapest one that can actually tell damaged content from intact content.
 *
 * `STRUCTURE` compares a size and a timestamp, so presenting it as the default would make the first check of a pair
 * a green light over corruption it cannot see.
 */
fun preselectedDepth(options: List<VerifyOption>): IntegrityDepth {
    val available = options.filter { it.unavailableReason == null }.map { it.depth }.toSet()
    return when {
        IntegrityDepth.WITNESS in available -> IntegrityDepth.WITNESS
        IntegrityDepth.STRUCTURE in available -> IntegrityDepth.STRUCTURE
        else -> IntegrityDepth.FULL
    }
}

/** The sides a verify pass looks at, which follows the pair's mode exactly as `VerifyEngine` does. */
private fun verifiedSides(pair: StoredPair): List<VerifiedSide> = when (pair.mode) {
    SyncMode.BACKUP -> listOf(pair.targetConfig().toSide(pair.targetVault))
    SyncMode.TWO_WAY ->
        listOf(pair.sourceConfig().toSide(pair.sourceVault), pair.targetConfig().toSide(pair.targetVault))
}

private fun StoredEndpoint.toSide(vault: Boolean) = VerifiedSide(type, vault)

private data class VerifiedSide(val type: BackendType, val isVault: Boolean)

private val WITNESS_TYPES = setOf(
    BackendType.FILEN_IO,
    BackendType.WEBDAV,
    BackendType.MEGA_IO,
    BackendType.PROTON_DRIVE,
)
private val SAMPLE_TYPES = setOf(BackendType.WEBDAV, BackendType.SFTP, BackendType.SMB)

private const val SAMPLE_BYTES = 4096L
