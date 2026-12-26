package wattsync.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import wattsync.app.R
import wattsync.app.StoredEndpoint
import wattsync.app.StoredPair
import wattsync.app.folderDisplayName
import wattsync.core.log.RunRecord
import wattsync.core.model.BackendType

/**
 * Where one side of a pair lives, in the words a person uses for it.
 *
 * A local folder is the display name `DocumentFile` reports, never the `content://` tree URI the storage layer stores:
 * that URI is the single most unreadable thing the old card printed, and it took four lines to do it.
 */
@Composable
fun endpointPlace(endpoint: StoredEndpoint): String {
    val context = LocalContext.current
    return when (endpoint.type) {
        BackendType.LOCAL -> stringResource(
            R.string.pairs_card_local,
            folderDisplayName(context, endpoint.location),
        )
        else -> {
            val host = endpoint.location
                .substringAfter("//", endpoint.location)
                .substringBefore('/')
            val place = host.ifBlank { endpoint.username.orEmpty() }.ifBlank { endpoint.location }
            stringResource(R.string.pairs_card_remote, endpoint.type.label(), place)
        }
    }
}

/** `This device · Documents → WebDAV`, the one line that says where a pair syncs (§5). */
@Composable
fun pairWhereLine(pair: StoredPair): String = stringResource(
    R.string.pairs_card_where,
    endpointPlace(pair.sourceConfig()),
    pair.targetConfig().type.label(),
)

/** `Every 60 min · 12 min ago`, the other line a pair card holds (§5). */
@Composable
fun pairWhenLine(pair: StoredPair, lastRun: RunRecord?): String {
    val schedule = pair.schedule?.let { schedule ->
        stringResource(R.string.pairs_schedule_short, schedule.intervalMinutes)
    } ?: stringResource(R.string.pairs_manual_short)
    val last = lastRun?.let { relativeTime(it.startedAt) } ?: stringResource(R.string.status_never_run)
    return stringResource(R.string.pairs_card_when, schedule, last)
}

/**
 * The pill's phrase for a pair, from what the app knows about it.
 *
 * [verifying] is the one thing the pair cannot answer about itself — it is the app's current run, not the pair's
 * state — so it is passed in from the progress the screen already holds, and both screens pass it from the same value.
 */
fun pairStatus(
    pair: StoredPair,
    running: Boolean,
    lastRun: RunRecord?,
    verifying: Boolean = false,
): StatusPhrase = pairStatusPhrase(
    running = running,
    enabled = pair.enabled,
    hasSchedule = pair.schedule != null,
    lastRun = lastRun?.status,
    verifying = verifying,
)
