package wattsync.app.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.R
import wattsync.app.formatBytes
import wattsync.app.formatDuration
import wattsync.app.formatTimestamp
import wattsync.app.isCheck
import wattsync.app.middleEllipsize
import wattsync.app.runCountText
import wattsync.core.log.RunRecord
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferLogEntry
import wattsync.core.log.TransferResult

/** The two segments of the one history surface (§4.1, §5). */
enum class ActivitySegment(@StringRes val label: Int) {
    RUNS(R.string.activity_segment_runs),
    FILES(R.string.activity_segment_files),
}

/**
 * Activity: runs and file history, as two segments of one screen.
 *
 * Three stat tiles that looked identical became one strip where only the failure count carries colour, and the transfer
 * log stopped being a card carrying four lines of wrapped hex: a log entry is one line, expanded in place when someone
 * wants the digests.
 */
@Composable
fun ActivityScreen(
    appViewModel: AppViewModel,
    segment: ActivitySegment,
    onSegmentChange: (ActivitySegment) -> Unit,
    pairFilter: String?,
    modifier: Modifier = Modifier,
) {
    val runsState = rememberLazyListState()
    val filesState = rememberLazyListState()
    val records = appViewModel.runRecords.filter { pairFilter == null || it.syncPairId == pairFilter }
    val entries = appViewModel.logEntriesFor(pairFilter)

    Column(modifier.fillMaxSize()) {
        StatStrip(appViewModel)
        OptionGrid(
            options = ActivitySegment.entries,
            selected = segment,
            onSelect = onSegmentChange,
            label = { stringResource(it.label) },
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            columns = 2,
        )
        when (segment) {
            ActivitySegment.RUNS -> RunsSegment(records, runsState)
            ActivitySegment.FILES -> FilesSegment(entries, filesState)
        }
    }
}

/**
 * The strip of §5: the numbers a person asked for, and colour only where something went wrong.
 *
 * It replaces three cards that were identical in weight, where `0 Failed` was laid out exactly like `1 Succeeded`.
 */
@Composable
private fun StatStrip(appViewModel: AppViewModel) {
    val extras = MaterialTheme.wattsync
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        StatCell(
            value = appViewModel.totalRuns.value.toString(),
            label = stringResource(R.string.activity_strip_runs, AppViewModel.DASHBOARD_RUN_LIMIT),
        )
        StatCell(
            value = formatBytes(appViewModel.totalBytesTransferred.value),
            label = stringResource(R.string.activity_strip_bytes),
        )
        StatCell(
            value = appViewModel.failedRuns.value.toString(),
            label = stringResource(R.string.dash_failed),
            colour = if (appViewModel.failedRuns.value > 0) extras.danger else null,
        )
    }
}

@Composable
private fun StatCell(value: String, label: String, colour: Color? = null) {
    Column {
        Text(
            text = value,
            style = MaterialTheme.typography.headlineLarge,
            color = colour ?: MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.wattsync.muted,
        )
    }
}

@Composable
private fun RunsSegment(records: List<RunRecord>, state: LazyListState) {
    if (records.isEmpty()) {
        EmptyState(
            title = stringResource(R.string.activity_runs_empty_title),
            body = stringResource(R.string.activity_runs_empty_body),
        )
        return
    }
    var open by remember { mutableStateOf<RunRecord?>(null) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = state,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
    ) {
        items(records, key = { it.id }) { record ->
            RowSurface(onClick = { open = record }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(runStatusPhrase(record.status))
                    Text(
                        text = record.syncPairName,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                    )
                    Text(
                        text = relativeTime(record.startedAt),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.wattsync.muted,
                        maxLines = 1,
                    )
                }
                Text(
                    text = runCounts(record),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.wattsync.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    open?.let { record ->
        DetailSheet(title = record.syncPairName, onDismiss = { open = null }) {
            FactRow(stringResource(R.string.activity_run_started), formatTimestamp(record.startedAt))
            FactRow(stringResource(R.string.activity_run_finished), formatTimestamp(record.finishedAt))
            FactRow(stringResource(R.string.activity_run_duration), formatDuration(record.durationMillis))
            if (record.isCheck) {
                FactRow(stringResource(R.string.activity_run_checked), record.checkedFiles.toString())
                FactRow(stringResource(R.string.activity_run_differ), record.mismatchedFiles.toString())
                if (record.unknownFiles > 0) {
                    FactRow(stringResource(R.string.activity_run_unknown), record.unknownFiles.toString())
                }
            } else {
                FactRow(stringResource(R.string.activity_run_scanned), record.scannedFiles.toString())
                FactRow(stringResource(R.string.activity_run_counts_label), runCounts(record))
                if (record.conflictFiles > 0) {
                    FactRow(
                        stringResource(R.string.activity_run_conflicts),
                        record.conflictFiles.toString(),
                    )
                }
                FactRow(
                    stringResource(R.string.dash_run_bytes),
                    stringResource(
                        R.string.activity_run_bytes,
                        formatBytes(record.downloadedBytes),
                        formatBytes(record.uploadedBytes),
                    ),
                )
            }
            record.errorMessage?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.wattsync.danger,
                )
            }
        }
    }
}

/** A run's counts in the words its kind uses, which is the one place that decides it (`CountText.kt`). */
@Composable
private fun runCounts(record: RunRecord): String {
    val counts = runCountText(record)
    return stringResource(counts.resId, *counts.args.toTypedArray())
}

@Composable
private fun FilesSegment(entries: List<TransferLogEntry>, state: LazyListState) {
    if (entries.isEmpty()) {
        EmptyState(
            title = stringResource(R.string.log_empty_title),
            body = stringResource(R.string.log_empty_body),
        )
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = state,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
    ) {
        items(entries, key = { "${it.id}-${it.timestamp.toEpochMilliseconds()}" }) { entry ->
            LogEntryRow(entry)
        }
    }
}

/**
 * One log entry: time, direction glyph, the path with its middle dropped, the size, and a dot.
 *
 * The error and the digests appear in place only when someone opens the row, because a digest is a value to copy, not a
 * paragraph to read past.
 */
@Composable
private fun LogEntryRow(entry: TransferLogEntry) {
    var expanded by remember(entry.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .defaultMinSize(minHeight = 48.dp)
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = relativeTime(entry.timestamp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.wattsync.muted,
                maxLines = 1,
            )
            Icon(
                painter = painterResource(glyphOf(entry.direction)),
                contentDescription = entry.direction.label(),
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.wattsync.muted,
            )
            Text(
                text = middleEllipsize(entry.relativePath),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = formatBytes(entry.sizeBytes),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.wattsync.muted,
                maxLines = 1,
            )
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        if (entry.result == TransferResult.SUCCESS) {
                            MaterialTheme.wattsync.success
                        } else {
                            MaterialTheme.wattsync.danger
                        },
                    ),
            )
        }
        if (expanded) {
            Column(Modifier.padding(start = 8.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = entry.result.label(),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (entry.result == TransferResult.SUCCESS) {
                        MaterialTheme.wattsync.success
                    } else {
                        MaterialTheme.wattsync.danger
                    },
                )
                entry.errorMessage?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.wattsync.danger,
                    )
                }
                entry.plaintextSha256?.let { digest ->
                    MonoChip(value = digest, label = stringResource(R.string.log_digest_plaintext_short))
                }
                entry.expectedSha256?.let { digest ->
                    MonoChip(value = digest, label = stringResource(R.string.log_digest_expected_short))
                }
                entry.ciphertextSha256?.let { digest ->
                    MonoChip(value = digest, label = stringResource(R.string.log_digest_ciphertext_short))
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.wattsync.line)
    }
}

private fun glyphOf(direction: TransferDirection): Int = when (direction) {
    TransferDirection.UPLOAD -> R.drawable.ic_arrow_up
    TransferDirection.DOWNLOAD -> R.drawable.ic_arrow_down
    TransferDirection.DELETE -> R.drawable.ic_trash
    TransferDirection.SKIP -> R.drawable.ic_dash
    TransferDirection.CONFLICT -> R.drawable.ic_warning
    TransferDirection.VERIFY -> R.drawable.ic_shield
}

/**
 * The pair filter of §5, in the top bar rather than in a row of chips.
 *
 * `All pairs` is the default, and the control names the filter it is applying so a screen reader hears the current
 * choice rather than a bare icon.
 */
@Composable
fun ActivityFilterAction(appViewModel: AppViewModel, selected: String?, onSelect: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val current = selected?.let { id -> appViewModel.pairs.firstOrNull { it.id == id }?.name }
    Box {
        TextButton(onClick = { open = true }, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) {
            Text(
                text = current ?: stringResource(R.string.log_filter_all),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.log_filter_all)) },
                onClick = {
                    open = false
                    onSelect(null)
                },
            )
            appViewModel.pairs.forEach { pair ->
                DropdownMenuItem(
                    text = { Text(pair.name) },
                    onClick = {
                        open = false
                        onSelect(pair.id)
                    },
                )
            }
        }
    }
}
