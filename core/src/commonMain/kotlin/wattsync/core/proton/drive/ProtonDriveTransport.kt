package wattsync.core.proton.drive

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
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
 * The writes keep one rule the reads do not need: a request that carries a body is never replayed. The `401` rule above
 * renews the session and sends the request again, which is right for a listing and wrong for an upload — the bytes are
 * already on their way, and a replay would store a block twice or commit a revision to a session Proton has just
 * refused. So a body-bearing request whose answer is `401` is refused as [ProtonDriveError.InvalidSession] rather than
 * repeated, and only the reads are [replayable].
 *
 * What is *not* here is as deliberate: no decryption (the keyring does that), no key or name construction (an upload
 * arrives with every value already built), no path bookkeeping (`ProtonPathResolver` does that), no decision about *when*
 * a write happens (`DriveProtonDriveGateway` and its rules own that), and no state beyond the client it was given.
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

    /**
     * The writer's JSON, beside the reader's above.
     *
     * A request writes every field it has, because Proton distinguishes an absent key from an explicit `null` in the
     * places an upload names its signer and its content-key signature: a body whose fields an encoder default dropped
     * would be a body this client did not mean to send.
     */
    private val outgoing = Json {
        encodeDefaults = true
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
     * The ids of a folder's children, one anchor after another.
     *
     * The newer generation lists a folder as ids and nothing else, which is why a walk is two calls here: this one, then
     * [linkDetails] for the bodies of a page. The anchor is the last id of the page it came with, so a page is asked for
     * from where the last one ended rather than by number — a folder that changes while it is being walked cannot make a
     * node arrive twice or be skipped by a shift in the numbering. An id that arrives twice is kept once anyway, because
     * the path language cannot express two nodes of the same name and a duplicate would read as one, and a page limit
     * guards against a service that never ends.
     */
    suspend fun children(volumeId: String, folderId: String): List<String> {
        val ids = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        var anchor = ""
        var pages = 0
        while (true) {
            val suffix = "/folders/${Paths.percentEncodeSegment(folderId)}/children" +
                if (anchor.isEmpty()) "" else "?AnchorID=${Paths.percentEncodeSegment(anchor)}"
            val page = get(volumePath(volumeId, suffix), ProtonChildrenPageDto.serializer())
            for (id in page.linkIds) {
                if (seen.add(id)) ids += id
            }
            val next = page.anchorId
            if (!page.more || next.isNullOrEmpty() || next == anchor) return ids
            anchor = next
            pages += 1
            if (pages >= MAX_PAGES) {
                throw ProtonDriveError.Malformed(
                    "the folder $folderId answered $pages pages of child ids, which is not a tree that ends",
                )
            }
        }
    }

    /**
     * Every link in a folder, bodies and all.
     *
     * The two calls a walk is made of: the ids above, then this one in batches of [batchSize], because a folder of ten
     * thousand children is one request for ten thousand bodies if the client asks that way. A body that the service does
     * not answer for — a node deleted between the listing and the fetch — is absent from the result rather than invented,
     * and the tree simply has one less node in it.
     */
    suspend fun links(
        volumeId: String,
        folderId: String,
        batchSize: Int = DEFAULT_LINK_BATCH,
    ): List<ProtonLinkDto> {
        require(batchSize >= 1) { "a batch holds at least one link" }
        return children(volumeId, folderId).chunked(batchSize).flatMap { batch -> linkDetails(volumeId, batch) }
    }

    /** The bodies of the links [linkIds] names, in the order the service answered them. */
    suspend fun linkDetails(volumeId: String, linkIds: List<String>): List<ProtonLinkDto> {
        if (linkIds.isEmpty()) return emptyList()
        val path = volumePath(volumeId, "/links")
        val answer = decode(
            write(path, HttpMethod.Post, ProtonLinkIdsDto(linkIds), ProtonLinkIdsDto.serializer()),
            LinkDetailsEnvelope.serializer(),
            path,
        )
        return answer.links.map { details -> details.toLink() }
    }

    /** One link, through the same call a listing uses: one id asked for, one body back. */
    suspend fun link(volumeId: String, linkId: String): ProtonLinkDto =
        linkDetails(volumeId, listOf(linkId)).firstOrNull()
            ?: throw ProtonDriveError.NotFound(
                linkId,
                "the link $linkId is not in volume $volumeId",
            )

    /**
     * One revision, with the blocks that make it up.
     *
     * Addressed by volume rather than by share, which is the newer generation and the one the reference client uses for
     * every revision. Its `PageSize` and `FromBlockIndex` parameters are left unset on purpose: with neither, the
     * service answers the whole block list, which is what this client's reader and its manifest check both walk.
     */
    suspend fun revision(volumeId: String, fileId: String, revisionId: String): ProtonRevisionDto = get(
        volumeFilePath(volumeId, fileId, "/revisions/${Paths.percentEncodeSegment(revisionId)}"),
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
            "/drive/v2/volumes/${Paths.percentEncodeSegment(volumeId)}" +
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

    /**
     * Create a folder, with the hash key its own children's names are indexed by.
     *
     * `NodeHashKey` is the one value a folder needs that a file does not: names in it hash under a secret its key
     * carries, so creating a folder is what makes the names below it comparable. The newer generation's folder endpoint
     * takes the same body as the legacy one, so only the address changes here.
     */
    suspend fun createFolder(volumeId: String, request: ProtonCreateFolderDto): String {
        val path = volumePath(volumeId, "/folders")
        val answer = write(path, HttpMethod.Post, request, ProtonCreateFolderDto.serializer())
        return decode(answer, CreatedFolderEnvelope.serializer(), path).folder.linkId
    }

    /**
     * Create a draft file under the v2 generation, which addresses a volume rather than a share.
     *
     * The answer names the draft revision the block places and the commit are addressed with; the two optional fields
     * are what this generation adds, not what a draft is.
     */
    suspend fun createFileDraft(volumeId: String, request: ProtonCreateFileDraftDto): ProtonCreatedFileDto {
        val path = volumePath(volumeId, "/files")
        val answer = write(path, HttpMethod.Post, request, ProtonCreateFileDraftDto.serializer())
        return decode(answer, CreatedFileEnvelope.serializer(), path).file
    }

    /** Open a draft revision on an existing file under the v2 generation. */
    suspend fun createRevisionDraft(
        volumeId: String,
        fileId: String,
        request: ProtonCreateRevisionDraftDto,
    ): String {
        val path = volumeFilePath(volumeId, fileId, "/revisions")
        val answer = write(path, HttpMethod.Post, request, ProtonCreateRevisionDraftDto.serializer())
        return decode(answer, RevisionEnvelope.serializer(), path).revision.revisionId
    }

    /**
     * Ask a draft revision how its blocks are verified.
     *
     * The answer is the draft's own content key packet and the code that packet decides: an upload that verified its
     * blocks against a packet it remembered from the listing would be checking itself rather than the service.
     */
    suspend fun verificationData(
        volumeId: String,
        fileId: String,
        revisionId: String,
    ): ProtonVerificationDto {
        val path = "/drive/v2/volumes/${Paths.percentEncodeSegment(volumeId)}" +
            "/links/${Paths.percentEncodeSegment(fileId)}" +
            "/revisions/${Paths.percentEncodeSegment(revisionId)}/verification"
        return get(path, ProtonVerificationDto.serializer())
    }

    /** Commit a draft revision under the v2 generation, which makes it the file's active one. */
    suspend fun commitDraftRevision(
        volumeId: String,
        fileId: String,
        revisionId: String,
        request: ProtonCommitDraftDto,
    ) {
        val path = volumeFilePath(volumeId, fileId, "/revisions/${Paths.percentEncodeSegment(revisionId)}")
        write(path, HttpMethod.Put, request, ProtonCommitDraftDto.serializer())
    }

    /**
     * Ask for block places with the v2 body.
     *
     * One link per block as before; the difference is that a block may now carry the armored signature and the
     * verification token beside its index, which is what lets a draft's blocks be verified without the whole file being
     * present when the places are asked for.
     */
    suspend fun requestBlockPlaces(request: ProtonBlockPlaceRequestDto): List<ProtonBlockUploadLinkDto> {
        val path = BLOCK_UPLOAD_REQUEST_PATH
        return decode(
            write(path, HttpMethod.Post, request, ProtonBlockPlaceRequestDto.serializer()),
            BlockUploadEnvelope.serializer(),
            path,
        ).links
    }

    /**
     * Store one block's ciphertext where [link] says.
     *
     * The body is `multipart/form-data` with a single `Block` field named `blob`, which is the shape Proton's own
     * clients send and the storage host accepts. Nothing checks the bytes against a digest here: the digest is declared
     * when the block's place is requested and covered by the manifest that [commitDraftRevision] commits, so the check
     * belongs to whoever reads the file back.
     */
    suspend fun uploadBlock(link: ProtonBlockUploadLinkDto, ciphertext: ByteArray) {
        call(
            path = link.bareUrl,
            replayable = false,
            read = { response -> response.bodyAsText() },
        ) { session ->
            http.request(absolute(link.bareUrl)) {
                method = HttpMethod.Post
                sessionHeaders(session)
                header(BLOCK_TOKEN_HEADER, link.token)
                setBody(
                    MultiPartFormDataContent(
                        formData {
                            append(
                                "Block",
                                ciphertext,
                                Headers.build {
                                    append(HttpHeaders.ContentType, ContentType.Application.OctetStream.toString())
                                    append(HttpHeaders.ContentDisposition, "filename=\"blob\"")
                                },
                            )
                        },
                    ),
                )
            }
        }
    }

    /**
     * Move a link into another folder, under the name its new parent will read.
     *
     * The name and the passphrase the node's key is locked with are encrypted to the folder the node is entering, so both
     * arrive here already re-encrypted: a transport that made either would be a second place a node's identity is decided.
     * [ProtonMoveLinkDto.originalHash] is what the service compares the node's current name hash against, which is how a
     * move is refused rather than applied to a node somebody renamed in between.
     */
    suspend fun moveLink(volumeId: String, linkId: String, request: ProtonMoveLinkDto) {
        write(
            volumeLinkPath(volumeId, linkId, "/move"),
            HttpMethod.Put,
            request,
            ProtonMoveLinkDto.serializer(),
        )
    }

    /**
     * Move links to the trash, which is what Proton's removal is.
     *
     * One request answers per link rather than per request, so the answer is handed back as it came: a link the service
     * did not move is one it names with a code of its own, and only [isOkCode] says whether that was a success. A folder
     * travels as a unit — the API trashes a subtree in one go — which is why the caller does not walk what it removes.
     */
    suspend fun trash(volumeId: String, linkIds: List<String>): List<ProtonPerLinkResponseDto> {
        val path = "/drive/v2/volumes/${Paths.percentEncodeSegment(volumeId)}/trash_multiple"
        val answered = decode(
            write(path, HttpMethod.Post, ProtonLinkIdsDto(linkIds), ProtonLinkIdsDto.serializer()),
            PerLinkResponsesEnvelope.serializer(),
            path,
        ).responses
        return answered
    }

    /**
     * Delete a draft revision this client opened and did not commit.
     *
     * Proton's removal of an unfinished upload is this rather than a rollback: the revision was never the file's active
     * one, so deleting it leaves the file reading as it did and frees the blocks it held. The reference clients do the
     * same when an upload fails, which is why an abandoned stream leaves nothing behind for a later repair path.
     */
    suspend fun deleteDraftRevision(volumeId: String, fileId: String, revisionId: String) {
        send(
            volumeFilePath(volumeId, fileId, "/revisions/${Paths.percentEncodeSegment(revisionId)}"),
            HttpMethod.Delete,
        )
    }

    /**
     * Delete the node a draft created.
     *
     * A create has a link from its first request, so a write abandoned before it committed would otherwise leave a name
     * the tree never lists and no client can remove. The reference client deletes the draft node for the same reason.
     */
    suspend fun deleteDraftNode(volumeId: String, fileId: String) {
        send(volumeFilePath(volumeId, fileId, ""), HttpMethod.Delete)
    }

    /** A share-scoped path, which is the root every read and write below hangs from. */
    private fun volumePath(volumeId: String, suffix: String): String =
        "/drive/v2/volumes/${Paths.percentEncodeSegment(volumeId)}$suffix"

    private fun volumeFilePath(volumeId: String, fileId: String, suffix: String): String =
        volumePath(volumeId, "/files/${Paths.percentEncodeSegment(fileId)}$suffix")

    private fun volumeLinkPath(volumeId: String, linkId: String, suffix: String): String =
        volumePath(volumeId, "/links/${Paths.percentEncodeSegment(linkId)}$suffix")

    /**
     * One body-bearing request, answered as the text the service sent.
     *
     * The body is written with [outgoing] rather than the reader's JSON, and the request is not [replayable]: see the
     * class documentation for why a write is never sent twice.
     */
    private suspend fun <B> write(
        path: String,
        method: HttpMethod,
        body: B,
        bodySerializer: KSerializer<B>,
    ): String = call(
        path = path,
        replayable = false,
        read = { response -> response.bodyAsText() },
    ) { session ->
        http.request("$origin$path") {
            this.method = method
            sessionHeaders(session)
            contentType(ContentType.Application.Json)
            setBody(outgoing.encodeToString(bodySerializer, body))
        }
    }

    /** A bodyless request, answered as the text the service sent: a delete carries nothing and is never replayed. */
    private suspend fun send(path: String, method: HttpMethod): String = call(
        path = path,
        replayable = false,
        read = { response -> response.bodyAsText() },
    ) { session ->
        http.request("$origin$path") {
            this.method = method
            sessionHeaders(session)
        }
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

        /** How many link bodies one listing asks for at a time; a test measures the batching with a smaller one. */
        const val DEFAULT_LINK_BATCH: Int = 100

        /** A folder that answers this many full pages is a service that never ends, not a tree. */
        const val MAX_PAGES: Int = 1000

        /** Proton's header for the token that entitles the account to a block. */
        const val BLOCK_TOKEN_HEADER: String = "pm-storage-token"

        /** Where a draft revision asks for places to put its blocks; unversioned in Proton's own API. */
        private const val BLOCK_UPLOAD_REQUEST_PATH: String = "/drive/blocks"

        private const val TOO_MANY_REQUESTS = 429
        private const val UNAUTHORIZED = 401

        private val SERVER_ERRORS = setOf(500, 502, 503, 504)

        /** The codes Proton answers a request that went through, from the SDK's own `isCodeOk`. */
        private val OK_CODES = setOf(1000, 1001, 1002)

        /**
         * Whether a per-link code says the link was dealt with.
         *
         * `1000` is a single success, `1001` the answer to a request that named several, and `1002` one the service is
         * still working on — `@protontech/drive-sdk`'s `isCodeOk` accepts all three, and anything else is a refusal that
         * names the link.
         */
        fun isOkCode(code: Int): Boolean = code in OK_CODES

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
