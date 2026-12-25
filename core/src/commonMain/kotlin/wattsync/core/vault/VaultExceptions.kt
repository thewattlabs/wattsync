package wattsync.core.vault

import wattsync.core.spi.BackendException

/**
 * The masterkey did not unwrap with the passphrase that was offered. Told apart from
 * [StaleVaultPassphraseException] because the two need different answers: one is a typo, the other
 * is a vault whose passphrase changed somewhere else.
 */
class VaultUnlockException(message: String, cause: Throwable? = null) : BackendException(message, cause)

/**
 * The passphrase this app stored no longer opens the vault, even though the masterkey is intact.
 * Cryptomator rewrites `masterkey.cryptomator` when the passphrase is changed — in the desktop app,
 * for instance — which leaves the copy kept here disagreeing with the vault. Reported as its own
 * type so the app can ask for the passphrase again instead of failing a run dead.
 */
class StaleVaultPassphraseException(message: String, cause: Throwable? = null) : BackendException(message, cause)

/**
 * A directory node exists in the vault but the `d/` directory holding its children does not, so the
 * children cannot be read. Some client stopped between the two writes that create a directory.
 * Always fatal for the run: a directory that cannot be listed is unknown, never empty.
 */
class VaultContentDirectoryMissingException(message: String, cause: Throwable? = null) :
    BackendException(message, cause)
