package wattsync.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import wattsync.app.R

/** The status pill of §4.3: always a word, the dot and the tint only ever a second channel. */
@Composable
fun StatusPill(phrase: StatusPhrase, modifier: Modifier = Modifier) {
    val extras = MaterialTheme.wattsync
    val foreground = when (phrase) {
        StatusPhrase.SUCCEEDED, StatusPhrase.RUNNING, StatusPhrase.CHECKING -> extras.success
        StatusPhrase.PARTLY_SUCCEEDED -> extras.warn
        StatusPhrase.FAILED -> extras.danger
        StatusPhrase.PAUSED, StatusPhrase.NEVER_RUN -> extras.muted
    }
    val background = when (phrase) {
        StatusPhrase.SUCCEEDED, StatusPhrase.RUNNING, StatusPhrase.CHECKING -> extras.successContainer
        StatusPhrase.PARTLY_SUCCEEDED -> extras.warnContainer
        StatusPhrase.FAILED -> extras.dangerContainer
        StatusPhrase.PAUSED, StatusPhrase.NEVER_RUN -> MaterialTheme.colorScheme.surfaceVariant
    }
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(background)
            .padding(horizontal = 10.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(foreground))
        Spacer(Modifier.width(6.dp))
        Text(
            text = stringResource(phrase.labelRes()),
            style = MaterialTheme.typography.labelMedium,
            color = foreground,
        )
    }
}

/**
 * A row (§4.2): 56 dp minimum, a hairline under it, on `bg`.
 *
 * It grows with the font scale instead of clipping, which is why it is a minimum and not a height.
 */
@Composable
fun RowSurface(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    divider: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val interaction = if (onClick == null) Modifier else Modifier.clickable(onClick = onClick)
    Column(modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(interaction)
                .defaultMinSize(minHeight = 56.dp)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) { content() }
            if (trailing != null) {
                Box(Modifier.padding(start = 8.dp)) { trailing() }
            }
        }
        if (divider) {
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.wattsync.line)
        }
    }
}

/** A tinted group behind related cards, a selected row or a summary (§3.1 `surface`). */
@Composable
fun SurfaceBlock(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(WattsyncShapes.card)
            .background(MaterialTheme.colorScheme.surfaceVariant),
        content = content,
    )
}

/** A card (§4.2): `card` on `bg`, a 1 dp `line` border, no shadow at rest. */
@Composable
fun CardSurface(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val interaction = if (onClick == null) Modifier else Modifier.clickable(onClick = onClick)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(WattsyncShapes.card)
            .background(MaterialTheme.wattsync.card)
            .border(1.dp, MaterialTheme.wattsync.line, WattsyncShapes.card)
            .then(interaction)
            .padding(16.dp),
        content = content,
    )
}

/**
 * `Show details` / `Hide details`, one label per state (§4.4).
 *
 * The state is remembered by the composition, never persisted: a disclosure that survives a restart is a second place
 * for a setting to live.
 */
@Composable
fun Disclosure(
    key: Any? = Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable(key) { mutableStateOf(false) }
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(durationMillis = motionDurationMs(), easing = Motion.enter),
    )
    val label = if (expanded) R.string.disclosure_hide else R.string.disclosure_show
    val description = stringResource(label)
    Column(modifier.fillMaxWidth()) {
        TextButton(
            onClick = { expanded = !expanded },
            modifier = Modifier
                .defaultMinSize(minHeight = 48.dp)
                .semantics { contentDescription = description },
        ) {
            Text(text = description, style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.width(4.dp))
            Icon(
                painter = painterResource(R.drawable.ic_chevron_up),
                contentDescription = null,
                modifier = Modifier.size(16.dp).rotate(rotation),
                tint = MaterialTheme.wattsync.accentText,
            )
        }
        if (expanded) {
            content()
        }
    }
}

/** A machine value a person might copy: digests, remote paths, the version (§3.3, §3.5). */
@Composable
fun MonoChip(
    value: String,
    modifier: Modifier = Modifier,
    label: String? = null,
) {
    val context = LocalContext.current
    val copied = stringResource(R.string.msg_copied)
    Column(modifier) {
        if (label != null) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.wattsync.muted,
            )
        }
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .defaultMinSize(minHeight = 32.dp)
                .clip(WattsyncShapes.chip)
                .background(MaterialTheme.wattsync.codeBg)
                .clickable {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(ClipData.newPlainText(value, value))
                    Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                }
                .padding(horizontal = 8.dp, vertical = 6.dp),
        )
    }
}

/**
 * The band as a running indicator (§3.2): a 2 dp rule along a card's top edge that advances only when a real count
 * does. The four hard stops are the point, so it is drawn as four rectangles and never as a gradient.
 */
@Composable
fun BandProgress(count: Int, modifier: Modifier = Modifier, fraction: Float? = null) {
    val stops = MaterialTheme.wattsync.band
    val phase by animateFloatAsState(
        targetValue = (count % stops.size).toFloat(),
        animationSpec = tween(durationMillis = motionDurationMs(), easing = Motion.enter),
    )
    val shown = fraction?.coerceIn(0f, 1f) ?: (phase / stops.size)
    BandRule(thickness = 2.dp, highlight = shown, modifier = modifier)
}

/** The band as brand (§3.2): the About screen's 4 dp rule, and nowhere else. */
@Composable
fun BandRule(thickness: Dp, modifier: Modifier = Modifier, highlight: Float? = null) {
    val stops = MaterialTheme.wattsync.band
    val label = stringResource(R.string.cd_band)
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(thickness)
            .semantics { contentDescription = label },
    ) {
        if (stops.isEmpty()) return@Canvas
        val step = size.width / stops.size
        stops.forEachIndexed { index, colour ->
            drawRect(
                color = colour,
                topLeft = Offset(index * step, 0f),
                size = Size(step, size.height),
            )
        }
        if (highlight != null) {
            drawRect(
                color = Color.White.copy(alpha = 0.55f),
                topLeft = Offset(highlight * size.width, 0f),
                size = Size(step * 0.25f, size.height),
            )
        }
    }
}

/** An empty state (§4.7): one sentence, one action, centred, no card and no illustration. */
@Composable
fun EmptyState(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text = title, style = MaterialTheme.typography.titleLarge)
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.wattsync.muted,
        )
        if (actionLabel != null && onAction != null) {
            PrimaryButton(text = actionLabel, onClick = onAction)
        }
    }
}

/** A warning that is part of the surface it sits on, not three lines of red prose (§4.7, §5). */
@Composable
fun WarningBanner(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(WattsyncShapes.card)
            .background(MaterialTheme.wattsync.warnContainer)
            .border(1.dp, MaterialTheme.wattsync.line, WattsyncShapes.card)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.wattsync.warn,
        )
    }
}

@Composable
fun FieldLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.wattsync.muted,
        modifier = modifier,
    )
}

@Composable
fun FieldError(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.wattsync.danger,
        modifier = modifier,
    )
}

/** A section header (§3.3 Title): the only heading a form section prints. */
@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleLarge,
        modifier = modifier,
    )
}

/** The one filled button a surface is allowed (§2.4). */
@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = WattsyncShapes.control,
    ) {
        Text(text = text)
    }
}

/** Skeleton rows cover a first load once; afterwards a refresh leaves the content in place (§4.7). */
@Composable
fun SkeletonRows(rows: Int, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        repeat(rows) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.wattsync.line),
            )
        }
    }
}

/**
 * The confirmation of a destructive action (§4.5).
 *
 * Its first sentence names the pair and its second says what is lost, in the words `SPECS.md` §15 uses for the pair
 * lifecycle. No "Are you sure?", and the destructive verb is the button, not the title.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConfirmSheet(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmEnabled: Boolean = true,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleLarge)
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.wattsync.muted,
            )
            content?.invoke(this)
            PrimaryButton(
                text = confirmLabel,
                onClick = onConfirm,
                enabled = confirmEnabled,
                modifier = Modifier.fillMaxWidth(),
            )
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text(text = stringResource(R.string.action_cancel))
            }
        }
    }
}

/**
 * A read-only sheet, for a run's counts or a file's details.
 *
 * Sheets slide up (§3.5) and are the only thing besides dialogs that carries the shadow (§3.4).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailSheet(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleLarge)
            content()
        }
    }
}

/** A status dot, which is only ever a second channel beside the word (§4.3, §7). */
@Composable
fun StatusDot(phrase: StatusPhrase, modifier: Modifier = Modifier) {
    val extras = MaterialTheme.wattsync
    val colour = when (phrase) {
        StatusPhrase.SUCCEEDED, StatusPhrase.RUNNING, StatusPhrase.CHECKING -> extras.success
        StatusPhrase.PARTLY_SUCCEEDED -> extras.warn
        StatusPhrase.FAILED -> extras.danger
        StatusPhrase.PAUSED, StatusPhrase.NEVER_RUN -> extras.muted
    }
    Box(modifier.size(8.dp).clip(CircleShape).background(colour))
}

/** One label and one value, the shape a sheet's facts take. */
@Composable
fun FactRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.wattsync.muted,
            modifier = Modifier.weight(1f),
        )
        Text(text = value, style = MaterialTheme.typography.bodyMedium)
    }
}
