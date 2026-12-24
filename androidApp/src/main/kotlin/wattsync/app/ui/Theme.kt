package wattsync.app.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The fixed palette of `DESIGN.md` §3.1, as the values the document states.
 *
 * It is kept as `Long` ARGB rather than as [Color] so the contrast test in the JVM suite can read the same numbers the
 * theme is built from: a test that restated the hexes would pass while the app drifted.
 */
object Palette {
    const val BG_LIGHT = 0xFFF8FAFC
    const val SURFACE_LIGHT = 0xFFEFF6FF
    const val CARD_LIGHT = 0xFFFFFFFF
    const val FG_LIGHT = 0xFF0F172A
    const val MUTED_LIGHT = 0xFF64748B
    const val LINE_LIGHT = 0xFFE2E8F0
    const val ACCENT = 0xFF2563EB
    const val ON_ACCENT = 0xFFFFFFFF
    const val ACCENT_TEXT_LIGHT = 0xFF1D4ED8
    const val CODE_BG_LIGHT = 0xFFEEF2F7

    const val BG_DARK = 0xFF0B1220
    const val SURFACE_DARK = 0xFF141D33
    const val CARD_DARK = 0xFF121B30
    const val FG_DARK = 0xFFE2E8F0
    const val MUTED_DARK = 0xFF94A3B8
    const val LINE_DARK = 0xFF223052
    const val ACCENT_TEXT_DARK = 0xFF60A5FA
    const val CODE_BG_DARK = 0xFF141D33

    const val WARN_FG_LIGHT = 0xFF92400E
    const val WARN_BG_LIGHT = 0xFFFEF3C7
    const val WARN_FG_DARK = 0xFFFCD34D
    const val WARN_BG_DARK = 0xFF3A2A0A
    const val DANGER_FG_LIGHT = 0xFFB91C1C
    const val DANGER_BG_LIGHT = 0xFFFEF2F2
    const val DANGER_FG_DARK = 0xFFFCA5A5
    const val DANGER_BG_DARK = 0xFF3A1212

    /** The band's four hard stops, left to right (§3.2). Never smoothed, tinted or rotated. */
    val BAND_STOPS = longArrayOf(0xFF1E3A8A, 0xFF2563EB, 0xFF38BDF8, 0xFFE0F2FE)
}

/**
 * The colours Material 3 has no role for.
 *
 * `accentText` is separate from `accent` because §3.1 does not let `accent` set text: it is 4.9:1 in light, which is
 * thin for small type, and 3.7:1 in dark, which fails. `codeBg` and the band are surfaces and a rule, not roles.
 */
@Immutable
data class WattsyncColors(
    val accentText: Color,
    val codeBg: Color,
    val band: List<Color>,
    val success: Color,
    val successContainer: Color,
    val warn: Color,
    val warnContainer: Color,
    val danger: Color,
    val dangerContainer: Color,
    val card: Color,
    val line: Color,
    val muted: Color,
    val onAccent: Color,
)

private val LightExtras = WattsyncColors(
    accentText = Color(Palette.ACCENT_TEXT_LIGHT),
    codeBg = Color(Palette.CODE_BG_LIGHT),
    band = Palette.BAND_STOPS.map { Color(it) },
    success = Color(Palette.ACCENT_TEXT_LIGHT),
    successContainer = Color(Palette.SURFACE_LIGHT),
    warn = Color(Palette.WARN_FG_LIGHT),
    warnContainer = Color(Palette.WARN_BG_LIGHT),
    danger = Color(Palette.DANGER_FG_LIGHT),
    dangerContainer = Color(Palette.DANGER_BG_LIGHT),
    card = Color(Palette.CARD_LIGHT),
    line = Color(Palette.LINE_LIGHT),
    muted = Color(Palette.MUTED_LIGHT),
    onAccent = Color(Palette.ON_ACCENT),
)

private val DarkExtras = WattsyncColors(
    accentText = Color(Palette.ACCENT_TEXT_DARK),
    codeBg = Color(Palette.CODE_BG_DARK),
    band = Palette.BAND_STOPS.map { Color(it) },
    success = Color(Palette.ACCENT_TEXT_DARK),
    successContainer = Color(Palette.SURFACE_DARK),
    warn = Color(Palette.WARN_FG_DARK),
    warnContainer = Color(Palette.WARN_BG_DARK),
    danger = Color(Palette.DANGER_FG_DARK),
    dangerContainer = Color(Palette.DANGER_BG_DARK),
    card = Color(Palette.CARD_DARK),
    line = Color(Palette.LINE_DARK),
    muted = Color(Palette.MUTED_DARK),
    onAccent = Color(Palette.ON_ACCENT),
)

private val LightColors = lightColorScheme(
    primary = Color(Palette.ACCENT),
    onPrimary = Color(Palette.ON_ACCENT),
    primaryContainer = Color(Palette.SURFACE_LIGHT),
    onPrimaryContainer = Color(Palette.ACCENT_TEXT_LIGHT),
    secondary = Color(Palette.ACCENT_TEXT_LIGHT),
    onSecondary = Color(Palette.ON_ACCENT),
    secondaryContainer = Color(Palette.SURFACE_LIGHT),
    onSecondaryContainer = Color(Palette.ACCENT_TEXT_LIGHT),
    tertiary = Color(Palette.WARN_FG_LIGHT),
    onTertiary = Color(Palette.ON_ACCENT),
    background = Color(Palette.BG_LIGHT),
    onBackground = Color(Palette.FG_LIGHT),
    surface = Color(Palette.CARD_LIGHT),
    onSurface = Color(Palette.FG_LIGHT),
    surfaceVariant = Color(Palette.SURFACE_LIGHT),
    onSurfaceVariant = Color(Palette.MUTED_LIGHT),
    error = Color(Palette.DANGER_FG_LIGHT),
    onError = Color(Palette.ON_ACCENT),
    errorContainer = Color(Palette.DANGER_BG_LIGHT),
    onErrorContainer = Color(Palette.DANGER_FG_LIGHT),
    outline = Color(Palette.LINE_LIGHT),
    outlineVariant = Color(Palette.LINE_LIGHT),
)

private val DarkColors = darkColorScheme(
    primary = Color(Palette.ACCENT),
    onPrimary = Color(Palette.ON_ACCENT),
    primaryContainer = Color(Palette.SURFACE_DARK),
    onPrimaryContainer = Color(Palette.ACCENT_TEXT_DARK),
    secondary = Color(Palette.ACCENT_TEXT_DARK),
    onSecondary = Color(Palette.BG_DARK),
    secondaryContainer = Color(Palette.SURFACE_DARK),
    onSecondaryContainer = Color(Palette.ACCENT_TEXT_DARK),
    tertiary = Color(Palette.WARN_FG_DARK),
    onTertiary = Color(Palette.BG_DARK),
    background = Color(Palette.BG_DARK),
    onBackground = Color(Palette.FG_DARK),
    surface = Color(Palette.CARD_DARK),
    onSurface = Color(Palette.FG_DARK),
    surfaceVariant = Color(Palette.SURFACE_DARK),
    onSurfaceVariant = Color(Palette.MUTED_DARK),
    error = Color(Palette.DANGER_FG_DARK),
    onError = Color(Palette.BG_DARK),
    errorContainer = Color(Palette.DANGER_BG_DARK),
    onErrorContainer = Color(Palette.DANGER_FG_DARK),
    outline = Color(Palette.LINE_DARK),
    outlineVariant = Color(Palette.LINE_DARK),
)

/**
 * The five steps of §3.3, and nothing else: a sixth size a screen invents is the defect the document names.
 *
 * Screens read these through `MaterialTheme.typography` slots (`titleLarge` for Title, `bodyMedium` for Body,
 * `labelMedium` for Meta, `labelSmall` for Mono, `headlineLarge` for Display) so no composable writes a raw `sp`.
 */
object WattsyncType {
    val display = TextStyle(
        fontSize = 32.sp,
        lineHeight = 40.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.5).sp,
    )
    val title = TextStyle(
        fontSize = 20.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
    )
    val body = TextStyle(
        fontSize = 15.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal,
    )
    val meta = TextStyle(
        fontSize = 13.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
    )
    val mono = TextStyle(
        fontSize = 12.5f.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal,
        fontFamily = FontFamily.Monospace,
    )
}

private val WattsyncTypography = Typography(
    displayLarge = WattsyncType.display,
    headlineLarge = WattsyncType.display,
    headlineMedium = WattsyncType.display,
    titleLarge = WattsyncType.title,
    titleMedium = WattsyncType.title,
    titleSmall = WattsyncType.title,
    bodyLarge = WattsyncType.body,
    bodyMedium = WattsyncType.body,
    bodySmall = WattsyncType.meta,
    labelLarge = WattsyncType.meta,
    labelMedium = WattsyncType.meta,
    labelSmall = WattsyncType.mono,
)

/** Three shapes plus a pill (§3.4): 12 for surfaces, 8 for buttons and inputs, 6 for mono chips. */
object WattsyncShapes {
    val card = RoundedCornerShape(12.dp)
    val control = RoundedCornerShape(8.dp)
    val chip = RoundedCornerShape(6.dp)
}

private val MaterialShapes = Shapes(
    extraSmall = WattsyncShapes.chip,
    small = WattsyncShapes.control,
    medium = WattsyncShapes.card,
    large = WattsyncShapes.card,
    extraLarge = WattsyncShapes.card,
)

/**
 * One duration and two curves (§3.5).
 *
 * Every transition in the app reads [durationMs]; a literal handed to an animation is the thing this replaces. With the
 * platform's animations switched off the duration collapses to zero, so a transition still lands on its final value
 * instead of leaving content half-way through.
 */
object Motion {
    const val DURATION_MS = 150
    const val SKELETON_MS = 1000
    val enter: Easing = CubicBezierEasing(0f, 0f, 0.2f, 1f)
    val exit: Easing = FastOutSlowInEasing
}

/** Whether the platform asks for reduced motion, read from the system animator scale. */
fun prefersReducedMotion(context: Context): Boolean {
    val scale = Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    )
    return scale == 0f
}

val LocalReduceMotion = staticCompositionLocalOf { false }

val LocalWattsyncColors = staticCompositionLocalOf { LightExtras }

/** The duration every transition uses, zero when the platform has animations off. */
@Composable
@ReadOnlyComposable
fun motionDurationMs(): Int = if (LocalReduceMotion.current) 0 else Motion.DURATION_MS

val MaterialTheme.wattsync: WattsyncColors
    @Composable
    @ReadOnlyComposable
    get() = LocalWattsyncColors.current

/**
 * The app's theme: `DESIGN.md` §3 and nothing else.
 *
 * Dynamic colour is off on purpose. The contrast pairs, the stepped band and the light/dark inversion are the identity,
 * and a palette sampled from a wallpaper would falsify the ratios §3.1 promises. The system's light or dark setting is
 * still followed, because that one is the user's.
 */
@Composable
fun WattsyncTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val extras = if (darkTheme) DarkExtras else LightExtras
    val context = LocalContext.current
    val reduceMotion = remember(context) { prefersReducedMotion(context) }
    CompositionLocalProvider(
        LocalWattsyncColors provides extras,
        LocalReduceMotion provides reduceMotion,
    ) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColors else LightColors,
            typography = WattsyncTypography,
            shapes = MaterialShapes,
            content = content,
        )
    }
}
