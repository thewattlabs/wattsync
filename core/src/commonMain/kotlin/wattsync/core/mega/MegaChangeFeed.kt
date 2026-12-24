package wattsync.core.mega

import wattsync.core.paths.Paths
import wattsync.core.spi.BackendException
import wattsync.core.spi.ChangeFeed
import wattsync.core.spi.ChangePage

/**
 * A cursor MEGA will not accept for this connection, so the stored one has to be dropped.
 *
 * The engines answer it the way they answer Proton's: forget the cursor, scan once, keep a fresh one. It is thrown for a
 * cursor this client cannot read and for one issued for a different account — `sc` is an account-wide counter, so a
 * number from another account is not a number that means anything here.
 */
class MegaCursorInvalid(val cursor: String, message: String, cause: Throwable? = null) :
    BackendException(message, cause)

/**
 * MEGA's `sc` sequence number as a [ChangeFeed].
 *
 * This is the fast path and only the fast path. `sc` is the account-wide counter MEGA's own clients compare between
 * sessions: if it has not moved, nothing in the account's tree changed, and the answer is an empty page that says exactly
 * that — no walk, no listing, no per-file metadata. That single case is the whole win, and it is the case a scheduled
 * backup hits most of the time.
 *
 * What it does **not** save is `fetchNodes`, and the SDK says so itself: the number is *delivered by* the fetch — the command
 * parser asserts that the counter "must be received in response to the fetch command always" — so no earlier value exists
 * except the cached one from the previous session, which is the number this client already stores. Reading it early compares a
 * value with itself, which is a "nothing changed" a change could hide behind.
 *
 * If `sc` *has* moved — or if the gateway reports nothing this run can compare, which is why [MegaGateway.sequenceNumber] is
 * nullable — the page says only what it knows: that *something* changed, or that it cannot tell. It is
 * [ChangePage.complete] `false` with no changes, which makes the run scan once (`DeletionSafety` degrades an incomplete
 * page to a scan rather than reading it as a tree of deletions). MEGA's SDK reports change notifications as events on a
 * listener this adapter does not subscribe to, and `MegaEvent` at the pinned commit carries a type, a number, a handle and
 * a text — `EVENT_NODES_CURRENT` says only that all external changes have been received, never which nodes they touched. So
 * rather than invent a delta, the feed stops here, and `docs/plan.md` records that the fast path is the whole of what this
 * SDK exposes (#122).
 *
 * Three things this feed deliberately does **not** claim:
 *
 * - **Another account's in-share.** Not for the reason first written here: the action-packet stream does carry the `u`, `t`
 *   and `d` packets for nodes inside a mounted share — the SDK notes additions as shared nodes and merges new shares in the
 *   same switch — so those changes do advance `sc`. The restriction is ours anyway: in-share resolution is the least-tested
 *   part of this adapter, and a page answering "nothing changed" for somebody else's folder would hide exactly the change
 *   nothing here can verify. So [MegaBackend] offers a pair rooted inside a mount no feed at all and it scans, until a real
 *   account has exercised that path.
 * - **Anything outside the pair's root.** `sc` is account-wide, so a change anywhere makes the page incomplete. That is
 *   over-reporting, never under-reporting: a pair rooted at `backup` scans when a file changed in `photos` too.
 * - **That the account is the same one.** The cursor carries the configured account, and a cursor issued for another
 *   account is a [MegaCursorInvalid] rather than a comparison of two unrelated counters.
 */
class MegaChangeFeed(
    private val gateway: MegaGateway,
    private val accountId: String,
) : ChangeFeed {

    override suspend fun latestCursor(): String = encode(accountId, gateway.sequenceNumber())

    override suspend fun changes(cursor: String): ChangePage {
        val state = decode(cursor)
        if (state.account != accountId) {
            throw MegaCursorInvalid(
                cursor,
                "the stored change cursor belongs to another MEGA account; this connection has to scan instead",
            )
        }
        val now = gateway.sequenceNumber()
        val unchanged = now != null && state.sequence != null && now == state.sequence
        return ChangePage(encode(accountId, now), emptyList(), complete = unchanged)
    }

    private fun encode(account: String, sequence: Long?): String =
        "$PREFIX${Paths.percentEncodeSegment(account)}:${sequence ?: UNKNOWN}"

    private fun decode(cursor: String): State {
        if (!cursor.startsWith(PREFIX)) {
            throw MegaCursorInvalid(cursor, "the cursor was not issued by this backend")
        }
        val separator = cursor.lastIndexOf(':')
        if (separator < PREFIX.length) throw MegaCursorInvalid(cursor, "the cursor carries no sequence number")
        val raw = cursor.substring(separator + 1)
        val sequence = if (raw == UNKNOWN) {
            null
        } else {
            raw.toLongOrNull() ?: throw MegaCursorInvalid(cursor, "the cursor's sequence number is not a number")
        }
        val account = Paths.percentDecode(cursor.substring(PREFIX.length, separator))
        if (account.isEmpty()) throw MegaCursorInvalid(cursor, "the cursor names no account")
        return State(account, sequence)
    }

    private data class State(val account: String, val sequence: Long?)

    private companion object {
        const val PREFIX = "mega1:"

        /** What the cursor records when the gateway could not read `sc`; never equal to a number, so never "unchanged". */
        const val UNKNOWN = "none"
    }
}
