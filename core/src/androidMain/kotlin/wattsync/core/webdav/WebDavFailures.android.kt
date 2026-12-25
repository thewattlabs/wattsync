package wattsync.core.webdav

internal actual fun neverLeftThisMachine(failure: Throwable): Boolean = WebDavTransport.neverLeftThisMachine(failure)
