package wattsync.app.ui

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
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

@Composable
fun SecretField(state: TextFieldState, label: String, supporting: String? = null) {
    OutlinedSecureTextField(
        state = state,
        label = { Text(label) },
        supportingText = supporting?.let { { Text(it, style = MaterialTheme.typography.bodySmall) } },
        modifier = Modifier.fillMaxWidth(),
    )
}
