package wattsync.core.proton.drive

import wattsync.core.spi.BackendException

/**
 * What a Drive request can fail with, in the terms the caller acts on.
 *
 * The kinds are the decisions, not the statuses: [RateLimited] carries the wait Proton named, [InvalidSession] is the
 * one a session source has to renew for, [CursorInvalid] is Proton saying "your cursor is too old, walk the tree again",
 * and [Malformed] is a body this client could not read. A status that means none of those is a [ServerFailure], because
 * inventing a meaning for it would be worse than reporting it.
 *
 * [RateLimited] is only ever raised after the shared retry policy's attempts are exhausted: the waiting itself is
 * `HttpPolicy.retrying`'s job, and this type says what was left when it gave up.
 */
sealed class ProtonDriveError(message: String, cause: Throwable? = null) : BackendException(message, cause) {

    /** Proton answered `429` (or a transient status) until the policy's attempts ran out. */
    class RateLimited(val retryAfterMillis: Long?, message: String) : ProtonDriveError(message)

    /** The session is not accepted: the token expired, or Proton refused it. */
    class InvalidSession(message: String) : ProtonDriveError(message)

    /** Proton wants a human check (captcha, email code) before it answers. */
    class HumanVerification(val token: String?, message: String) : ProtonDriveError(message)

    /**
     * The account has no room for a write.
     *
     * Nothing raises this yet: neither `go-proton-api` nor the recorded fixtures declare the code Proton uses for a full
     * account, and a guessed code would map somebody's successful upload onto a phantom refusal. It arrives with the
     * write path (#117) once a fixture records the answer.
     */
    class InsufficientQuota(message: String) : ProtonDriveError(message)

    /** The link or folder named is not there. */
    class NotFound(val path: String, message: String) : ProtonDriveError(message)

    /**
     * The share is locked: its key cannot be unlocked without the address password.
     *
     * This is a property of the share (`Locked` in its own body), not a status the service answers, so it is raised by
     * whoever reads the share rather than by the transport.
     */
    class Locked(val shareId: String, message: String) : ProtonDriveError(message)

    /** Proton answered something this client cannot read: a body that is not the JSON it should be, or a code it refuses. */
    class Malformed(message: String, cause: Throwable? = null) : ProtonDriveError(message, cause)

    /**
     * A block arrived and does not hash to the digest its revision declared.
     *
     * Distinct from [Malformed] on purpose: a mismatch means the bytes are not the ones Proton meant to send — a cut
     * transfer, a proxy, a service having a bad day — and the answer is to try that block again rather than to treat the
     * body as unreadable. [index] is the block's own index, which is what a retry or a report needs.
     */
    class CorruptBlock(val index: Int, message: String) : ProtonDriveError(message)

    /**
     * A revision's block digests are not covered by the manifest signature that travels with it.
     *
     * This is the refusal that stands in front of every download: the manifest is what says who uploaded the file, and
     * the digests it covers are the ones each block is then checked against. A revision with no signature, one signed by
     * a key this connection cannot check, and one whose digests the signature does not cover are the same answer to a
     * caller — the file is not known to be the file Proton says it is — so nothing is fetched on the strength of any of
     * them. [revisionId] is what a report or a retry needs.
     */
    class ManifestUnverified(val revisionId: String, message: String) : ProtonDriveError(message)

    /**
     * The service answered a request that named several links, and refused this one.
     *
     * `trash_multiple` is a `200` with one answer per link, so "the request went through" and "this node was removed" are
     * two different statements: a code of `2501` says the link was not there, and a code this client does not know says
     * even less. Nothing is recorded on the strength of either, which is why this is its own kind rather than a
     * [Malformed] body — the answer was readable, and it said no.
     */
    class LinkRefused(val linkId: String, val code: Int, message: String) : ProtonDriveError(message)

    /** The event cursor is too old to resume from, so the tree has to be walked again. */
    class CursorInvalid(val cursor: String, message: String) : ProtonDriveError(message)

    /** The service answered, repeatedly, a status that is not about this request. */
    class ServerFailure(val status: Int, message: String) : ProtonDriveError(message)

    /**
     * This client cannot do this yet, and says so instead of pretending.
     *
     * The read path is complete; the write path needs block encryption and Proton's revision/trash rules, so a caller
     * that asked for a write gets an operation name rather than a call that appeared to work and changed nothing.
     */
    class Unsupported(val operation: String, message: String) : ProtonDriveError(message)
}
