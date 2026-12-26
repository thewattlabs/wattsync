package wattsync.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import wattsync.app.AppViewModel
import wattsync.app.R
import wattsync.app.StoredPair
import wattsync.core.log.RunKind

/**
 * Sync: the pairs, and the way into one (§5, §4.1).
 *
 * A card is 92 dp of state — name and pill, where it syncs, when it last did — and nothing else. The actions that used
 * to sit on it, four buttons deep and flush against the next card, moved to the pair's own screen; tapping the card is
 * the way in.
 */
@Composable
fun PairsScreen(
    appViewModel: AppViewModel,
    onOpenPair: (StoredPair) -> Unit,
    onCreate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (appViewModel.pairs.isEmpty()) {
        EmptyState(
            title = stringResource(R.string.pairs_empty_title),
            body = stringResource(R.string.pairs_empty_body),
            actionLabel = stringResource(R.string.action_create_pair),
            onAction = onCreate,
            modifier = modifier.fillMaxSize().padding(top = 32.dp),
        )
        return
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(appViewModel.pairs, key = { it.id }) { pair ->
            val running = appViewModel.runningPairId.value == pair.id
            val verifying = appViewModel.progress.value?.takeIf { it.pairId == pair.id }?.mode == RunKind.VERIFY
            PairCard(
                pair = pair,
                running = running,
                verifying = verifying,
                lastRun = appViewModel.lastRunFor(pair.id),
                onClick = { onOpenPair(pair) },
            )
        }
    }
}

@Composable
private fun PairCard(
    pair: StoredPair,
    running: Boolean,
    verifying: Boolean,
    lastRun: wattsync.core.log.RunRecord?,
    onClick: () -> Unit,
) {
    CardSurface(onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = pair.name,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            StatusPill(pairStatus(pair, running, lastRun, verifying = verifying))
        }
        Text(
            text = pairWhereLine(pair),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.wattsync.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = pairWhenLine(pair, lastRun),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.wattsync.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
