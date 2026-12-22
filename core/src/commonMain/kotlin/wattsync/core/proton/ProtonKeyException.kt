package wattsync.core.proton

import wattsync.core.spi.BackendException

/** Why a Proton key could not be unlocked. */
class ProtonKeyException(message: String, cause: Throwable? = null) : BackendException(message, cause)
