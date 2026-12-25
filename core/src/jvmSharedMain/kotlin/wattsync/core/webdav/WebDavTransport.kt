package wattsync.core.webdav

import io.ktor.client.network.sockets.ConnectTimeoutException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/**
 * The platform half of [WebDavFailures.beforeRequest]: the failures that prove the request never went out.
 *
 * The list is deliberately short, because each entry is a claim about what the far end cannot have seen. A refused or
 * unresolvable connection, a host with no route to it, a connect that timed out and a TLS handshake that failed all
 * happen before a byte of the request is written, on a connection this client has just opened. Nothing else is on it:
 * a dropped socket, a read timeout and `HttpRequestTimeoutException` are all shapes a failure takes *after* the
 * request went out, where the server may have applied it — `java.net.SocketTimeoutException` is not listed for the
 * same reason, because both engines raise it for a read that gave up as well as for a connect that did.
 *
 * Both JVM platforms read the same exception types, so the two `actual`s hand the question here rather than repeating
 * the list twice.
 */
internal object WebDavTransport {

    /** Whether [failure], or anything that caused it, happened before the request could leave this machine. */
    fun neverLeftThisMachine(failure: Throwable): Boolean {
        var current: Throwable? = failure
        while (current != null) {
            when (current) {
                is ConnectException,
                is UnknownHostException,
                is NoRouteToHostException,
                is SSLHandshakeException,
                is ConnectTimeoutException,
                -> return true
            }
            val cause = current.cause
            current = if (cause === current) null else cause
        }
        return false
    }
}
