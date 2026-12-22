package wattsync.core.proton

/**
 * Where the session a Proton request is made with comes from.
 *
 * It is an interface rather than a token because two things happen to a token that a caller cannot see: it expires, and
 * Proton refuses a renewal that is too old to be worth keeping. Both are decisions about a login, so they belong to
 * whoever owns the credentials, and every caller — an upload, a listing, a change feed — asks here instead of holding a
 * copy. That also means a test can answer with a session it made up and run without a server.
 *
 * The two calls are separated because they are asked at different times and cost different things: [current] is asked
 * once per request and must be cheap, while [refresh] is asked at most once after Proton rejected a request and may
 * reach the network twice before it answers.
 */
interface ProtonSessionSource {
    /** The session to send now. Throws [ProtonAuthException] when there is none and none can be had. */
    suspend fun current(): ProtonSession

    /**
     * The session to use after Proton refused [expired], or `null` when renewing is no longer possible.
     *
     * [expired] is not decoration: it is how a caller that lost a race says so. Two requests can be refused within
     * moments of each other, and Proton rotates a refresh token when it is used — so renewing twice with the same one
     * does not merely waste a round trip, it can spend the token and force a login. A source that already holds a
     * session newer than [expired] therefore answers with it and reaches for the network not at all.
     *
     * `null` is an answer, not a failure: it tells the caller to stop retrying and to let the next run sign in again,
     * rather than loop on a token Proton has already rejected.
     */
    suspend fun refresh(expired: ProtonSession): ProtonSession?
}
