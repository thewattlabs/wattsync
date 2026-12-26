package wattsync.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.ManifestSummary
import wattsync.app.formatBytes
import wattsync.app.R
import wattsync.app.StoredPair
import wattsync.app.requiresCredentialInput
import wattsync.core.model.BackendType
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
    wattsync.core.model.SyncMode.BACKUP -> listOf(pair.targetConfig().toSide(pair.targetVault))
    wattsync.core.model.SyncMode.TWO_WAY ->
        listOf(pair.sourceConfig().toSide(pair.sourceVault), pair.targetConfig().toSide(pair.targetVault))
}

private fun wattsync.app.StoredEndpoint.toSide(vault: Boolean) = VerifiedSide(type, vault)

private data class VerifiedSide(val type: BackendType, val isVault: Boolean)

private val WITNESS_TYPES = setOf(BackendType.FILEN_IO, BackendType.WEBDAV)
private val SAMPLE_TYPES = setOf(BackendType.WEBDAV, BackendType.SFTP)

private const val SAMPLE_BYTES = 4096L

/**
 * The depth sheet (§5): what the check will look at, what it will read, and the one button that starts it.
 *
 * It is the confirmation as well as the choice — a verify is not destructive, so there is nothing else to confirm,
 * and the bytes on each row are the whole point of asking.
 */
@Composable
fun VerifySheet(
    appViewModel: AppViewModel,
    pair: StoredPair,
    credentials: wattsync.app.RunCredentials,
    credentialsEntered: Boolean,
    onDismiss: () -> Unit,
) {
    val summary by produceState(ManifestSummary(0, 0), pair.id) {
        value = appViewModel.loadDigestSummary(pair.id)
    }
    val options = remember(pair.id, summary) { verifyOptions(pair, summary.files, summary.bytes) }
    var chosen by remember(pair.id) {
        mutableStateOf(pair.verifyDepth ?: preselectedDepth(options))
    }
    val needsCredentials = pair.sourceConfig().requiresCredentialInput() ||
        pair.targetConfig().requiresCredentialInput()

    ConfirmSheet(
        title = stringResource(R.string.verify_title, pair.name),
        body = stringResource(R.string.verify_body),
        confirmLabel = stringResource(R.string.verify_start),
        confirmEnabled = credentialsEntered || !needsCredentials,
        onConfirm = {
            appViewModel.rememberVerifyDepth(pair, chosen)
            appViewModel.verifyPair(pair, chosen, credentials, saveCredentials = false)
            onDismiss()
        },
        onDismiss = onDismiss,
    ) {
        if (needsCredentials && !credentialsEntered) {
            Text(
                text = stringResource(R.string.verify_needs_credentials),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.wattsync.danger,
            )
        }
        options.forEach { option ->
            DepthRow(
                option = option,
                selected = option.depth == chosen,
                onSelect = { chosen = option.depth },
            )
        }
    }
}

@Composable
private fun DepthRow(option: VerifyOption, selected: Boolean, onSelect: () -> Unit) {
    val enabled = option.unavailableReason == null
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected && enabled, enabled = enabled, onClick = onSelect)
            .padding(vertical = 10.dp)
            .testTag("verify_depth_${option.depth.name.lowercase()}"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(
                modifier = Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            !enabled -> MaterialTheme.wattsync.line
                            selected -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.wattsync.line
                        },
                    ),
            ) {}
            Text(
                text = stringResource(option.depth.labelRes()),
                style = MaterialTheme.typography.titleSmall,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.wattsync.muted,
            )
        }
        Text(
            text = stringResource(option.depth.helpRes()),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.wattsync.muted,
        )
        val footnote = option.unavailableReason?.let { stringResource(it) }
            ?: stringResource(
                if (option.estimatedBytes == 0L) R.string.verify_estimate_none else R.string.verify_estimate_bytes,
                formatBytes(option.estimatedBytes),
            )
        Text(
            text = footnote,
            style = MaterialTheme.typography.labelMedium,
            color = if (option.unavailableReason != null) MaterialTheme.wattsync.danger else MaterialTheme.wattsync.muted,
        )
    }
}

private fun IntegrityDepth.labelRes(): Int = when (this) {
    IntegrityDepth.STRUCTURE -> R.string.verify_depth_structure
    IntegrityDepth.WITNESS -> R.string.verify_depth_witness
    IntegrityDepth.SAMPLE -> R.string.verify_depth_sample
    IntegrityDepth.FULL -> R.string.verify_depth_full
}

private fun IntegrityDepth.helpRes(): Int = when (this) {
    IntegrityDepth.STRUCTURE -> R.string.verify_depth_structure_help
    IntegrityDepth.WITNESS -> R.string.verify_depth_witness_help
    IntegrityDepth.SAMPLE -> R.string.verify_depth_sample_help
    IntegrityDepth.FULL -> R.string.verify_depth_full_help
}
