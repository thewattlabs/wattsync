package wattsync.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * The one thing a scheduled run can say to someone who was not looking at the app.
 *
 * Only failures and self-stops are announced. A success is silent on purpose: a nightly backup that notifies every
 * night is a notification people turn off, and the one that matters would go with it. This is the documented choice
 * `SPECS.md` refers to, not an omission.
 */
object RunNotifier {

    const val CHANNEL_ID = "runs"
    const val EXTRA_PAIR_ID = "pairId"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notif_channel_runs),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.notif_channel_runs_desc)
        }
        manager.createNotificationChannel(channel)
    }

    fun canNotify(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    fun notifyRunStopped(context: Context, pairId: String, pairName: String, reason: String) {
        post(context, pairId, R.string.notif_aborted_title, pairName, reason)
    }

    fun notifyRunFailed(context: Context, pairId: String, pairName: String, reason: String) {
        post(context, pairId, R.string.notif_failed_title, pairName, reason)
    }

    /**
     * A check that found files the target no longer holds intact.
     *
     * This is the one notification the app posts about a run that succeeded: a check did exactly what it was asked to
     * do, and what it found is the thing the user needs to know before they rely on the backup.
     */
    fun notifyVerifyFoundDamage(context: Context, pairId: String, pairName: String, differences: Int) {
        post(
            context,
            pairId,
            R.string.notif_damage_title,
            pairName,
            context.resources.getQuantityString(R.plurals.notif_damage_text, differences, differences),
        )
    }

    private fun post(context: Context, pairId: String, titleRes: Int, pairName: String, reason: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(EXTRA_PAIR_ID, pairId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            pairId.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_pairs)
            .setContentTitle(context.getString(titleRes, pairName))
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(pairId.hashCode(), notification) }
    }
}
