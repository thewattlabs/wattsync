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
import wattsync.app.R
import wattsync.app.StoredPair
import wattsync.app.VerifyOption
import wattsync.app.formatBytes
import wattsync.app.preselectedDepth
import wattsync.app.requiresCredentialInput
import wattsync.app.verifyOptions
import wattsync.core.sync.IntegrityDepth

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
            appViewModel.verifyPair(pair, chosen, credentials, saveCredentials = false, notifyOnDamage = true)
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
