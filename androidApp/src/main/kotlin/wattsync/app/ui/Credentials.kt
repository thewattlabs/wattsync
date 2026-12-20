package wattsync.app.ui

import androidx.compose.foundation.text.input.TextFieldState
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
