package wattsync.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import wattsync.app.ui.WattsyncApp
import wattsync.app.ui.WattsyncTheme

/**
 * The notification that says a run stopped itself opens the pair it is about.
 *
 * The route is a process-level value because the notification arrives through an `Intent`, which the activity reads
 * before composition exists; the shell then consumes it once and clears it, so a rotation does not re-open a tab the
 * user has since left.
 */
object NotificationRoute {
    val pairId = mutableStateOf<String?>(null)
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        NotificationRoute.pairId.value = intent?.getStringExtra(RunNotifier.EXTRA_PAIR_ID)
        setContent {
            WattsyncTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    WattsyncApp()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        NotificationRoute.pairId.value = intent.getStringExtra(RunNotifier.EXTRA_PAIR_ID)
    }
}
