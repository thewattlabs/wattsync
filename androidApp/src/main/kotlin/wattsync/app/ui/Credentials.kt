package wattsync.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import wattsync.app.RunCredentials

class CredentialState {
    val password = TextFieldState()
    val privateKey = TextFieldState()
    val privateKeyPassphrase = TextFieldState()
    val twoFactorCode = TextFieldState()
}

fun runCredentials(source: CredentialState, target: CredentialState) = RunCredentials(
    sourcePassword = source.password.text.toString().ifBlank { null },
    targetPassword = target.password.text.toString().ifBlank { null },
    sourcePrivateKey = source.privateKey.text.toString().ifBlank { null },
    targetPrivateKey = target.privateKey.text.toString().ifBlank { null },
    sourcePrivateKeyPassphrase = source.privateKeyPassphrase.text.toString().ifBlank { null },
    targetPrivateKeyPassphrase = target.privateKeyPassphrase.text.toString().ifBlank { null },
    sourceTwoFactorCode = source.twoFactorCode.text.toString().ifBlank { null },
    targetTwoFactorCode = target.twoFactorCode.text.toString().ifBlank { null },
)

/**
 * A secret, with its label above the field (§4.6) rather than floating inside it.
 *
 * The field never shows what was typed, and it takes the same "only after you have touched it" rule as every other
 * field: [error] is null until the caller has seen the field lose focus.
 */
@Composable
fun SecretField(
    state: TextFieldState,
    label: String,
    supporting: String? = null,
    error: String? = null,
    onFocusLost: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var everFocused by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FieldLabel(label)
        OutlinedSecureTextField(
            state = state,
            supportingText = null,
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focusState ->
                    if (focusState.isFocused) {
                        everFocused = true
                    } else if (everFocused) {
                        everFocused = false
                        onFocusLost()
                    }
                },
        )
        val message = error ?: supporting
        if (message != null) {
            if (error != null) {
                FieldError(message)
            } else {
                Text(
                    text = message,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.wattsync.muted,
                )
            }
        }
    }
}
