package wattsync.core.proton.drive

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import wattsync.core.net.ConcurrencyLimiter
import wattsync.core.net.Failure
import wattsync.core.net.FailureClassifier
import wattsync.core.net.RetryPolicy
import wattsync.core.net.RetryableHttpFailure
import wattsync.core.net.parseRetryAfter
import wattsync.core.net.retrying
import wattsync.core.proton.PROTON_APP_VERSION_HEADER
import wattsync.core.proton.ProtonEndpoints
import wattsync.core.proton.ProtonIdentity
import wattsync.core.proton.ProtonSession
import wattsync.core.proton.ProtonSessionSource
import wattsync.core.paths.Paths

/**
 * Drive's REST surface over the app's own Ktor client.
 *
 * Three rules hold here and nowhere else. Every request carries the identity header and the session, because Proton
 * answers `5001` to a third-party client that forgot to say what it is and `401` to one whose token expired. Every wait
 * belongs to [retrying] with the shared [RetryPolicy]: nothing in this class loops, sleeps or parses `Retry-After` on its
 * own, so a rate limit is waited out the same way it is for every other backend in the tree. And every non-answer becomes
 * one of [ProtonDriveError], so a caller decides from a kind rather than from a status number.
 *
 * One rule is answered here rather than left to callers, because every caller would have to remember it: a `401` is
 * renewed once and the request is sent again, and a renewal that cannot happen (or a second refusal) is
 * [ProtonDriveError.InvalidSession]. That used to live in the SDK's host half, which #117 deleted.
 *
 * What is *not* here is as deliberate: no decryption (the keyring does that), no path bookkeeping (`ProtonPathResolver`
 * does that), no writes yet (they land with the gateway that needs them), and no state beyond the client it was given.
 */
class ProtonDriveTransport(
    private val http: HttpClient,
    private val identity: ProtonIdentity,
    private val sessions: ProtonSessionSource,
    internal val baseUrl: String = ProtonEndpoints.DRIVE_API,
    private val policy: RetryPolicy = RetryPolicy(),
    private val limiter: ConcurrencyLimiter = ConcurrencyLimiter(DEFAULT_CONCURRENCY),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    /**
     * Proton sends `null` where a DTO has a default — a root link's `ParentLinkID`, a folder's `FileProperties` — so a
     * null is read as "absent" rather than as a decode failure. A field that is *renamed* still fails, which is what
     * keeps a Proton change from passing silently.
     */
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    /** The API root without its trailing slash, so a path can be appended as it is written. */
    private val origin: String = baseUrl.trimEnd('/')

    /** The shares this account can see. */
    suspend fun shares(): List<ProtonShareDto> =
        get("/drive/shares", SharesEnvelope.serializer()).shares

    /**
     * One share.
     *
     * `Locked` travels in the body rather than as a status: a locked share is readable and its key is not, which is what
     * tells the caller it needs the address password before it can go on.
     */
    suspend fun share(shareId: String): ProtonShareDto =
        get("/drive/shares/${Paths.percentEncodeSegment(shareId)}", ShareEnvelope.serializer()).share

    /**
     * Every link in a folder, one page after another.
     *
     * Pages are requested in order and concatenated; a link that arrives twice (a folder that changed while it was being
     * paged over can repeat one) is kept once, by `LinkID`, because the path language cannot express two nodes of the same
     * name and a duplicate would read as one. Paging stops at the first page that is not full, and a page limit guards
     * against a service that never ends.
     */
    suspend fun links(
        shareId: String,
        folderId: String,
        pageSize: Int = DEFAULT_PAGE_SIZE,
    ): List<ProtonLinkDto> {
        require(pageSize >= 1) { "a page holds at least one link" }
        val links = mutableListOf<ProtonLinkDto>()
        val seen = mutableSetOf<String>()
        var page = 0
        while (true) {
            val body = get(
                "/drive/shares/${Paths.percentEncodeSegment(shareId)}" +
                    "/folders/${Paths.percentEncodeSegment(folderId)}/children" +
                    "?Page=$page&PageSize=$pageSize&ShowAll=1",
                LinksEnvelope.serializer(),
            )
            if (body.links.isEmpty()) return links
            for (link in body.links) {
                if (seen.add(link.linkId)) links += link
            }
            if (body.links.size < pageSize) return links
            page += 1
            if (page >= MAX_PAGES) {
                throw ProtonDriveError.Malformed(
                    "the folder $folderId answered $page full pages of links, which is not a tree that ends",
                )
            }
        }
    }

    /** One link. */
    suspend fun link(shareId: String, linkId: String): ProtonLinkDto = get(
        "/drive/shares/${Paths.percentEncodeSegment(shareId)}" +
            "/links/${Paths.percentEncodeSegment(linkId)}",
        LinkEnvelope.serializer(),
    ).link

    /** A file's revisions, newest first as Proton orders them. */
    suspend fun revisions(shareId: String, fileId: String): List<ProtonRevisionDto> = get(
        "/drive/shares/${Paths.percentEncodeSegment(shareId)}" +
            "/files/${Paths.percentEncodeSegment(fileId)}/revisions",
        RevisionsEnvelope.serializer(),
    ).revisions

    /** One revision, with the blocks that make it up. */
    suspend fun revision(shareId: String, fileId: String, revisionId: String): ProtonRevisionDto = get(
        "/drive/shares/${Paths.percentEncodeSegment(shareId)}" +
            "/files/${Paths.percentEncodeSegment(fileId)}/revisions" +
            "/${Paths.percentEncodeSegment(revisionId)}",
        RevisionEnvelope.serializer(),
    ).revision

    /**
     * A block's ciphertext.
     *
     * The URL comes from the revision and is either absolute or relative to the API's origin, and the token travels in
     * `pm-storage-token` — the header Proton's own client sends. The bytes are not decrypted or checked here: the digest
     * belongs to the reader that also has the content key.
     */
    suspend fun block(block: ProtonBlockDto): ByteArray = call(
        path = block.bareUrl,
        read = { response -> response.bodyAsBytes() },
    ) { session ->
        http.get(absolute(block.bareUrl)) {
            sessionHeaders(session)
            header(BLOCK_TOKEN_HEADER, block.token)
        }
    }

    /** The newest event id of a volume, which is where a feed starts when it has no cursor. */
    suspend fun latestEventId(volumeId: String): String = get(
        "/drive/volumes/${Paths.percentEncodeSegment(volumeId)}/events/latest",
        LatestEventEnvelope.serializer(),
    ).eventId

    /**
     * One page of a volume's events.
     *
     * A cursor Proton will not resume from is a [ProtonDriveError.CursorInvalid]: Proton does not answer a stale cursor
     * with a status, it answers `Refresh: 1` and no events, so refusing here is what makes "walk the tree again" a
     * decision a caller has to make instead of a page that looks empty.
     */
    suspend fun events(volumeId: String, cursor: String): ProtonEventsDto {
        val page = get(
            "/drive/volumes/${Paths.percentEncodeSegment(volumeId)}" +
                "/events/${Paths.percentEncodeSegment(cursor)}",
            ProtonEventsDto.serializer(),
        )
        if (page.needsRefresh) {
            throw ProtonDriveError.CursorInvalid(
                cursor,
                "the event cursor $cursor is too old to resume: Proton asked for a full refresh",
            )
        }
        return page
    }

    private suspend fun <T> get(path: String, serializer: KSerializer<T>): T = call(
        path = path,
        read = { response -> decode(response.bodyAsText(), serializer, path) },
    ) { session ->
        http.get("$origin$path") {
            sessionHeaders(session)
        }
    }

    /**
     * One request, through the shared retry policy, with every failure translated once.
     *
     * A status worth repeating is thrown as [RetryableHttpFailure] so the policy — and only the policy — decides how long
     * to wait; whatever is left when the attempts run out is turned into the typed refusal a caller acts on.
     */
    private suspend fun <T> call(
        path: String,
        replayable: Boolean = true,
        read: suspend (HttpResponse) -> T,
        request: suspend (ProtonSession) -> HttpResponse,
    ): T = try {
        retrying(
            policy = policy,
            limiter = limiter,
            sleep = sleep,
            classify = classifier,
            host = origin,
        ) {
            val session = sessions.current()
            val first = request(session)
            val response = if (replayable && first.status.value == UNAUTHORIZED) {
                afterRefusal(first, session, path, request)
            } else {
                first
            }
            if (response.status.value in 200..299) {
                read(response)
            } else {
                failWith(response, path)
            }
        }
    } catch (failure: RetryableHttpFailure) {
        throw ProtonDriveError.RateLimited(
            failure.retryAfter?.inWholeMilliseconds,
            "$path did not succeed after ${policy.attempts} attempts: HTTP ${failure.code}",
        )
    }

    /**
     * The answer to a `401`, sent once more with a renewed session — or not sent at all.
     *
     * This is the rule the host used to apply through the SDK, kept where the request is made rather than at the call
     * site, because every caller would otherwise have to remember it. Exactly one renewal and one replay: a second
     * `401` is Proton refusing the token it just issued, and repeating the exchange would spend the account's login
     * attempts on a problem a retry cannot fix. When renewing is no longer possible ([ProtonSessionSource.refresh]
     * answers `null`) the `401` stands as the answer, which is [ProtonDriveError.InvalidSession].
     *
     * The body of the refused answer is read here and thrown away, for the one reason Ktor cares about: a response that
     * is abandoned half-read holds its connection, and the replay would then wait for a connection to a host that will
     * not give it back. A caller whose request had a body passes `replayable = false` instead — the bytes are already
     * on their way out, and replaying half of an upload would store a truncated file.
     */
    private suspend fun afterRefusal(
        refused: HttpResponse,
        expired: ProtonSession,
        path: String,
        request: suspend (ProtonSession) -> HttpResponse,
    ): HttpResponse {
        val body = refused.bodyAsText()
        val renewed = sessions.refresh(expired)
            ?: throw failureFor(refused.status.value, errorCode(body), path)
        return request(renewed)
    }

    private suspend fun failWith(response: HttpResponse, path: String): Nothing {
        val status = response.status.value
        val code = errorCode(response.bodyAsText())
        val retryAfter = parseRetryAfter(response.headers[HttpHeaders.RetryAfter], nowMillis())
        if (status == TOO_MANY_REQUESTS || status in SERVER_ERRORS) {
            throw RetryableHttpFailure(status, retryAfter, "$path failed: HTTP $status")
        }
        throw failureFor(status, code, path)
    }

    private fun errorCode(body: String): Int? = try {
        json.parseToJsonElement(body).let { element ->
            (element as? JsonObject)?.get("Code")?.jsonPrimitive?.int
        }
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun <T> decode(text: String, serializer: KSerializer<T>, path: String): T = try {
        json.decodeFromString(serializer, text)
    } catch (e: IllegalArgumentException) {
        throw ProtonDriveError.Malformed("$path answered with something other than its JSON: ${e.message}", e)
    }

    private fun io.ktor.client.request.HttpRequestBuilder.sessionHeaders(session: ProtonSession) {
        header("x-pm-uid", session.uid)
        header(HttpHeaders.Authorization, "Bearer ${session.accessToken}")
        header(PROTON_APP_VERSION_HEADER, identity.appVersion())
    }

    /**
     * A block URL as an absolute one.
     *
     * Proton's own body carries an absolute URL today; a recorded fixture carries `/api/drive/blocks/...`, which is
     * origin-relative. Both are honoured, and neither is resolved against the API root — that would produce
     * `/api/api/drive/blocks/...`, which is what a client that assumes one shape does.
     */
    private fun absolute(url: String): String = if (url.startsWith("http")) {
        url
    } else {
        origin.substringBefore("/api") + url
    }

    companion object {
        /** How many requests one backend may have in flight, which is what Proton asks clients to cap. */
        const val DEFAULT_CONCURRENCY: Int = 4

        /** The page size the service accepts; paging is measured with a smaller one. */
        const val DEFAULT_PAGE_SIZE: Int = 100

        /** A folder that answers this many full pages is a service that never ends, not a tree. */
        const val MAX_PAGES: Int = 1000

        /** Proton's header for the token that entitles the account to a block. */
        const val BLOCK_TOKEN_HEADER: String = "pm-storage-token"

        private const val TOO_MANY_REQUESTS = 429
        private const val UNAUTHORIZED = 401

        private val SERVER_ERRORS = setOf(500, 502, 503, 504)

        /** Proton's own error codes, from `go-proton-api`'s `response.go`. */
        private const val HUMAN_VERIFICATION_REQUIRED = 9001
        private const val AUTH_REFRESH_TOKEN_INVALID = 10013
        private const val INVALID_VALUE = 2001
        private const val APP_VERSION_MISSING = 5001
        private const val APP_VERSION_BAD = 5003
        private const val NOT_FOUND = 404

        /**
         * What one answer means.
         *
         * Codes are consulted before the status where both say something, because `10013` on a `401` is Proton telling
         * this client the *token* is dead rather than that the request was unauthorized; an unknown code and an unknown
         * status are [ProtonDriveError.ServerFailure], since a guess would be worse than the number.
         */
        fun failureFor(status: Int, code: Int?, path: String): ProtonDriveError = when {
            code == HUMAN_VERIFICATION_REQUIRED -> ProtonDriveError.HumanVerification(
                null,
                "$path needs human verification: Proton answered $code",
            )
            code == AUTH_REFRESH_TOKEN_INVALID || status == 401 -> ProtonDriveError.InvalidSession(
                "$path was refused: the session is no longer accepted (HTTP $status, code ${code ?: "none"})",
            )
            status == NOT_FOUND -> ProtonDriveError.NotFound(path, "$path is not there: HTTP 404")
            code == INVALID_VALUE -> ProtonDriveError.Malformed("$path was refused as invalid: code $code")
            code == APP_VERSION_MISSING || code == APP_VERSION_BAD -> ProtonDriveError.Malformed(
                "$path was refused over this client's app version: code $code",
            )
            else -> ProtonDriveError.ServerFailure(status, "$path failed: HTTP $status (code ${code ?: "none"})")
        }

        /**
         * A typed refusal is final.
         *
         * `FailureClassifier.http` treats anything that is not a [RetryableHttpFailure] as a transport failure, which is
         * right for a socket that dropped and wrong for a `404`: repeating a request the service already answered wastes
         * the account's quota, so a [ProtonDriveError] is [Failure.Fatal].
         */
        val classifier: FailureClassifier = FailureClassifier { failure ->
            if (failure is ProtonDriveError) {
                Failure.Fatal(failure)
            } else {
                FailureClassifier.http.classify(failure)
            }
        }
    }
}
