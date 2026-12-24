package wattsync.app.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val WattsyncBlue = Color(0xFF0B3D91)
private val WattsyncBlueLight = Color(0xFFAFC6FF)

private val LightColors = lightColorScheme(
    primary = WattsyncBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD9E2FF),
    onPrimaryContainer = Color(0xFF001945),
    secondary = Color(0xFF565E71),
    tertiary = Color(0xFF6F5575),
)

private val DarkColors = darkColorScheme(
    primary = WattsyncBlueLight,
    onPrimary = Color(0xFF002A6E),
    primaryContainer = Color(0xFF00409B),
    onPrimaryContainer = Color(0xFFD9E2FF),
    secondary = Color(0xFFBEC6DC),
    tertiary = Color(0xFFDCBCE1),
)

/**
 * The app's Material 3 theme.
 *
 * It follows the system's light or dark setting, which the previous bare `MaterialTheme {}` did not, and it takes the
 * wallpaper's palette on Android 12 and later where the platform offers one. Neither choice is persisted: the system
 * setting is the user's, and an app that overrode it would be a second place to look for why the app is the wrong
 * colour.
 */
@Composable
fun WattsyncTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        darkTheme -> DarkColors
        else -> LightColors
    }
    MaterialTheme(colorScheme = colorScheme, content = content)
}
