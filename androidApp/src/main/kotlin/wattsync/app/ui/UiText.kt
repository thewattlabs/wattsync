package wattsync.app.ui

import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource

/**
 * A piece of user-facing text that has not been resolved yet.
 *
 * A view model cannot call `stringResource`, and it should not hold English: what it produces is a message *identity*
 * plus its arguments, which this app resolves at the point of display in the device's locale. Anything a backend or the
 * engine produced stays [Raw] — that text is a diagnostic, not a sentence the app owns.
 */
sealed interface UiText {

    data class Res(@StringRes val id: Int, val args: List<Any> = emptyList()) : UiText

    data class Count(@PluralsRes val id: Int, val count: Int, val args: List<Any> = emptyList()) : UiText

    data class Raw(val text: String) : UiText
}

fun text(@StringRes id: Int, vararg args: Any): UiText = UiText.Res(id, args.toList())

fun raw(value: String): UiText = UiText.Raw(value)

/**
 * The same text outside composition.
 *
 * A snackbar is shown from a coroutine, not from a composable body, so it cannot call `stringResource`; it still
 * resolves through the same resources, which is what keeps one wording for both paths.
 */
fun UiText.resolve(context: Context): String = when (this) {
    is UiText.Res -> context.getString(id, *args.toTypedArray())
    is UiText.Count -> context.resources.getQuantityString(id, count, *args.toTypedArray())
    is UiText.Raw -> text
}

@Composable
fun UiText.asString(): String = when (this) {
    is UiText.Res -> stringResource(id, *args.toTypedArray())
    is UiText.Count -> pluralStringResource(id, count, *args.toTypedArray())
    is UiText.Raw -> text
}

enum class UiAction {
    OPEN_LOG,
    OPEN_DEBUG_LOG,
    OPEN_PAIRS,
}

/**
 * One message for the snackbar.
 *
 * [action] is an identifier rather than a callback so the message survives being queued while the app is in the
 * background, and so navigation stays where navigation lives — in the composable that owns the screens.
 */
data class UiMessage(
    val text: UiText,
    val action: UiAction? = null,
    val actionLabel: UiText? = null,
)
