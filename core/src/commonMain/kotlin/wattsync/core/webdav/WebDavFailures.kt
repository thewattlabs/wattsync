package wattsync.core.webdav

import wattsync.core.net.Failure
import wattsync.core.net.FailureClassifier
import wattsync.core.spi.BackendException

/**
 * What a failed WebDAV request means to the retry policy, per operation.
 *
 * The split is the one SFTP and SMB needed, for the same reason: a request whose answer never came back says nothing
 * about whether the server applied it, so the methods that cannot survive arriving twice have to say so themselves.
 *
 * - [repeatable] is for `list`, `metadata`, `read`, `write`, `delete` and `createDirectory`. `PROPFIND` and `GET` read,
 *   `PUT` replaces, and the two that create a state answer the same thing the second time because [WebDavBackend]
 *   already reads their "it is already like that" statuses as success: a repeated `DELETE` answers `404` (deleting an
 *   absent path is a no-op in the SPI) and a repeated `MKCOL` answers `405`. `createDirectory`'s multi-segment loop is
 *   repeatable for the same reason — a failure part-way through leaves the earlier segments created and repeating the
 *   loop lands on them as `405`s.
 * - [beforeRequest] is for `move` alone. A rename the server applied and never confirmed is already at its
 *   destination: the retry looks for a source that is no longer there, answers `404`, and the run fails with "not
 *   found" for a move that succeeded — which is what `SPECS.md` §9 forbids.
 */
object WebDavFailures {

    /** For an operation a second attempt cannot damage. */
    val repeatable: FailureClassifier = FailureClassifier.http

    /**
     * For `move`: a repeat can invent a different outcome, so only a failure that provably happened before the request
     * left this machine is repeated.
     *
     * A status the server answered is still repeated, because an answer is not a silence: a `503` on a `MOVE` says the
     * rename did not happen, while a dropped socket says nothing either way. Everything that is neither is
     * [Failure.Fatal], and [WebDavBackend] reports it as a [WebDavOutcomeUnknown] instead of asking again.
     */
    val beforeRequest: FailureClassifier = FailureClassifier { failure ->
        when (val classified = FailureClassifier.http.classify(failure)) {
            is Failure.Status -> classified
            is Failure.Transport -> if (neverLeftThisMachine(failure)) classified else Failure.Fatal(failure)
            is Failure.Fatal -> classified
        }
    }
}

/**
 * Whether [failure] is one that happened before the request could leave this machine: a connection that was refused or
 * never resolved, a connect timeout, or a TLS handshake that failed.
 *
 * It is the whole of the safety argument for repeating a `MOVE`, and it is `expect`/`actual` because the answer lives
 * in the platform's own exception types, which `commonMain` cannot name. Everything it does not recognise — a dropped
 * socket, a read or a request timeout — may have been applied, so [WebDavFailures.beforeRequest] reports it rather
 * than repeating it.
 */
internal expect fun neverLeftThisMachine(failure: Throwable): Boolean

/**
 * A request that went out and whose answer never came back, on an operation that may not be repeated: `MOVE`.
 *
 * It exists so a caller can tell this from [wattsync.core.spi.NotFoundException]. The rename happened, the source is at
 * the target, and an error that read "not found" would contradict what is on disk.
 */
class WebDavOutcomeUnknown(message: String, cause: Throwable? = null) : BackendException(message, cause)
