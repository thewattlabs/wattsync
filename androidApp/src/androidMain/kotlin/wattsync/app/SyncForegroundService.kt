package wattsync.app

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * Keeps a manual run alive and visible while the user is in another app.
 *
 * The run itself stays in the caller, because a manual run can use credentials the user typed and
 * did not store; passing them through an Intent would put secrets into the platform's Intent
 * handling. The service only holds the foreground slot, the wake lock and the notification.
 */
class SyncForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            WAKELOCK_TAG,
        ).apply {
            setReferenceCounted(false)
            acquire(MAX_WAKE_LOCK_MILLIS)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Syncing…"
        startForeground(NOTIFICATION_ID, notification(title))
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        Log.w(TAG, "the system ended the dataSync foreground service after its daily time limit")
        releaseWakeLock()
        stopSelf()
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(title: String): Notification = SyncNotifications.build(this, title)

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    companion object {
        const val EXTRA_TITLE = "title"
        private const val NOTIFICATION_ID = 1
        private const val TAG = "wattsync"
        private const val WAKELOCK_TAG = "wattsync:sync"
        private const val MAX_WAKE_LOCK_MILLIS = 2 * 60 * 60 * 1000L

        fun start(context: Context, title: String) {
            val intent = Intent(context, SyncForegroundService::class.java).apply {
                putExtra(EXTRA_TITLE, title)
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SyncForegroundService::class.java))
        }
    }
}
