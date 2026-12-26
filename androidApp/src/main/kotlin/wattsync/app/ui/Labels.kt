package wattsync.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import wattsync.app.R
import wattsync.app.VerifyCadence
import wattsync.core.log.DebugLevel
import wattsync.core.log.RunStatus
import wattsync.core.log.TransferDirection
import wattsync.core.log.TransferResult
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.SyncMode
import wattsync.core.spi.BackendCoverageRegistry
import wattsync.core.spi.ChangeFeedCoverage

/**
 * What one [BackendType] can do about telling the engines what changed.
 *
 * It is read out of [BackendCoverageRegistry] rather than written down here, so a backend that gains or loses a feed
 * changes this line with it instead of leaving the form promising something the engine no longer has.
 */
data class ChangeFeedSupport(val feed: String?, val reason: String?) {
    val incremental: Boolean get() = feed != null
}

private val backendClassNames: Map<BackendType, String> = mapOf(
    BackendType.LOCAL to "wattsync.core.local.SafLocalBackend",
    BackendType.WEBDAV to "wattsync.core.webdav.WebDavBackend",
    BackendType.FILEN_IO to "wattsync.core.filen.FilenBackend",
    BackendType.SFTP to "wattsync.core.sftp.SftpBackend",
    BackendType.SMB to "wattsync.core.smb.SmbBackend",
    BackendType.MEGA_IO to "wattsync.core.mega.MegaBackend",
    BackendType.PROTON_DRIVE to "wattsync.core.proton.ProtonDriveBackend",
)

fun BackendType.changeFeedSupport(): ChangeFeedSupport {
    val className = backendClassNames.getValue(this)
    val entry = BackendCoverageRegistry.entries.firstOrNull { it.backend == className }
        ?: return ChangeFeedSupport(feed = null, reason = null)
    return when (val coverage = entry.changeFeed) {
        is ChangeFeedCoverage.Has -> ChangeFeedSupport(feed = coverage.feed, reason = null)
        is ChangeFeedCoverage.None -> ChangeFeedSupport(feed = null, reason = coverage.reason)
    }
}

@Composable
fun BackendType.label(): String = stringResource(
    when (this) {
        BackendType.LOCAL -> R.string.endpoint_type_local
        BackendType.WEBDAV -> R.string.endpoint_type_webdav
        BackendType.FILEN_IO -> R.string.endpoint_type_filen
        BackendType.SFTP -> R.string.endpoint_type_sftp
        BackendType.SMB -> R.string.endpoint_type_smb
        BackendType.MEGA_IO -> R.string.endpoint_type_mega
        BackendType.PROTON_DRIVE -> R.string.endpoint_type_proton
    },
)

@Composable
fun SyncMode.label(): String = stringResource(
    when (this) {
        SyncMode.BACKUP -> R.string.editor_mode_backup
        SyncMode.TWO_WAY -> R.string.editor_mode_two_way
    },
)

@Composable
fun SyncMode.help(): String = stringResource(
    when (this) {
        SyncMode.BACKUP -> R.string.editor_mode_backup_help
        SyncMode.TWO_WAY -> R.string.editor_mode_two_way_help
    },
)

@Composable
fun ConflictPolicy.label(): String = stringResource(
    when (this) {
        ConflictPolicy.NEWEST_WINS -> R.string.editor_conflict_newest_wins
        ConflictPolicy.SOURCE_WINS -> R.string.editor_conflict_source_wins
        ConflictPolicy.TARGET_WINS -> R.string.editor_conflict_target_wins
        ConflictPolicy.KEEP_BOTH -> R.string.editor_conflict_keep_both
        ConflictPolicy.MANUAL -> R.string.editor_conflict_manual
    },
)

@Composable
fun VerifyCadence.label(): String = stringResource(
    when (this) {
        VerifyCadence.OFF -> R.string.editor_verify_off
        VerifyCadence.WEEKLY -> R.string.editor_verify_weekly
        VerifyCadence.MONTHLY -> R.string.editor_verify_monthly
    },
)

@Composable
fun DeletionPolicy.label(): String = stringResource(
    when (this) {
        DeletionPolicy.PROPAGATE -> R.string.editor_delete_propagate
        DeletionPolicy.KEEP_ON_TARGET -> R.string.editor_delete_keep
        DeletionPolicy.VERSIONED -> R.string.editor_delete_versioned
    },
)

@Composable
fun DeletionPolicy.help(): String = stringResource(
    when (this) {
        DeletionPolicy.PROPAGATE -> R.string.editor_delete_propagate_help
        DeletionPolicy.KEEP_ON_TARGET -> R.string.editor_delete_keep_help
        DeletionPolicy.VERSIONED -> R.string.editor_delete_versioned_help
    },
)

@Composable
fun RunStatus.label(): String = stringResource(
    when (this) {
        RunStatus.SUCCESS -> R.string.status_success
        RunStatus.PARTIAL -> R.string.status_partial
        RunStatus.FAILED -> R.string.status_failed
    },
)

@Composable
fun TransferDirection.label(): String = stringResource(
    when (this) {
        TransferDirection.UPLOAD -> R.string.direction_upload
        TransferDirection.DOWNLOAD -> R.string.direction_download
        TransferDirection.DELETE -> R.string.direction_delete
        TransferDirection.SKIP -> R.string.direction_skip
        TransferDirection.CONFLICT -> R.string.direction_conflict
        TransferDirection.VERIFY -> R.string.direction_verify
    },
)

@Composable
fun TransferResult.label(): String = stringResource(
    when (this) {
        TransferResult.SUCCESS -> R.string.result_success
        TransferResult.FAILED -> R.string.result_failed
        TransferResult.PARTIAL -> R.string.result_partial
    },
)

@Composable
fun DebugLevel.label(): String = stringResource(
    when (this) {
        DebugLevel.DEBUG -> R.string.debug_level_debug
        DebugLevel.INFO -> R.string.debug_level_info
        DebugLevel.WARN -> R.string.debug_level_warn
        DebugLevel.ERROR -> R.string.debug_level_error
    },
)

@Composable
fun relativeTime(instant: Instant): String {
    val elapsed = Clock.System.now() - instant
    return when {
        elapsed < 1.minutes -> stringResource(R.string.time_just_now)
        elapsed < 1.hours -> {
            val minutes = elapsed.inWholeMinutes.toInt()
            pluralStringResource(R.plurals.minutes_ago, minutes, minutes)
        }
        elapsed < 1.days -> {
            val hours = elapsed.inWholeHours.toInt()
            pluralStringResource(R.plurals.hours_ago, hours, hours)
        }
        else -> {
            val days = elapsed.inWholeDays.toInt()
            pluralStringResource(R.plurals.days_ago, days, days)
        }
    }
}
