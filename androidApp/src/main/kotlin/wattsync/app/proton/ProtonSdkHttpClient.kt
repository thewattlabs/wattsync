package wattsync.app.proton

import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.utils.io.jvm.javaio.toOutputStream
import java.io.IOException
import java.io.InputStream
import me.proton.drive.sdk.SdkHttpClient
import me.proton.drive.sdk.SdkHttpClientException
import me.proton.drive.sdk.SdkHttpRequest
import me.proton.drive.sdk.SdkHttpResponse
import wattsync.core.proton.PROTON_APP_VERSION_HEADER
import wattsync.core.proton.ProtonIdentity
import wattsync.core.proton.ProtonSession as ProtonAuthSession

/**
 * The session values Proton expects on every request the SDK makes.
 *
 * The SDK does not own a session: it asks the host for an HTTP client and never refreshes anything
 * itself, so the headers that carry the session and the storage token are ours to attach and ours to
 * renew. [userId] travels separately because `ClientHost` requires it outside the headers.
 */
class ProtonSession(
    val userId: String,
    val headers: Map<String, String>,
) {
    companion object {
        /**
         * The session in the shape the SDK is given it: the uid as `x-pm-uid`, the access token as a bearer,
         * and this build's identity as `x-pm-appversion` — all of which Proton requires on every request.
         * Nothing else is invented here; the identity is passed in rather than defaulted, because Proton's
         * rule is that the header identifies the application honestly and a default would be a guess.
         */
        fun of(session: ProtonAuthSession, identity: ProtonIdentity): ProtonSession = ProtonSession(
            userId = session.userId,
            headers = mapOf(
                "x-pm-uid" to session.uid,
                "Authorization" to "Bearer ${session.accessToken}",
                PROTON_APP_VERSION_HEADER to identity.appVersion(),
            ),
        )
    }
}

/**
 * Where the session comes from.
 *
 * [current] is asked once per request, so a renewal that happened elsewhere is picked up without the
 * SDK knowing. [refresh] is asked at most once per rejected request, and returns `null` when renewing
 * is not possible — an expired refresh token, a revoked session, a build with no credentials — which
 * ends the retry instead of looping.
 */
interface ProtonSessionSource {
    suspend fun current(): ProtonSession

    suspend fun refresh(): ProtonSession?
}

/**
 * The same session, as Proton's Core API needs it.
 *
 * The Drive SDK's session carries only what its own requests need — a uid and the headers to send — while a
 * Core API call is ours to make and needs the token itself. The two are separate interfaces on purpose: the
 * bridge to the SDK has no reason to be able to read a token it cannot use, and a call this host makes on
 * its own behalf should say so.
 */
interface ProtonCoreSessionSource {
    suspend fun coreSession(): ProtonAuthSession
}

/** Sends one request. Separate from the policy so the policy can be tested without a server. */
internal fun interface ProtonTransport {
    suspend fun send(request: SdkHttpRequest, headers: Map<String, String>): SdkHttpResponse
}

/**
 * The retry rule, which is the only part of this file worth testing without a network.
 *
 * A 401 means the session the SDK was given has expired, so the request is replayed once with a
 * refreshed session. Only a request without a body is replayed: an upload's `InputStream` cannot be
 * rewound to a known position, and replaying a half-read one would send a truncated file that the
 * service would happily store. Those return the 401 to the SDK instead, which is what its own
 * documentation promises the host may do.
 */
internal class ProtonRequestPolicy(
    private val sessions: ProtonSessionSource,
    private val transport: ProtonTransport,
) {
    suspend fun execute(request: SdkHttpRequest): SdkHttpResponse {
        val first = transport.send(request, sessions.current().headers)
        if (first.statusCode != UNAUTHORIZED || request.body != null) return first
        val refreshed = sessions.refresh() ?: return first
        first.body?.close()
        return transport.send(request, refreshed.headers)
    }

    private companion object {
        const val UNAUTHORIZED = 401
    }
}

/**
 * The host half of `me.proton.drive.sdk.SdkHttpClient`, over the app's single [HttpClient].
 *
 * The SDK hands absolute URLs, including storage transfers, and expects any status back — it retries
 * 429 and 5xx itself, so this must not. Bodies are streamed in both directions: an upload streams the
 * SDK's `InputStream` straight into the request, and a download hands back a stream the SDK closes
 * when it is done, which is why nothing here closes either of them.
 *
 * Redirects stay off, as they are for every other backend in this app: a storage URL that redirects
 * will surface as the status it answered rather than being followed somewhere else.
 */
class ProtonSdkHttpClient(
    client: HttpClient,
    sessions: ProtonSessionSource,
) : SdkHttpClient {

    private val policy = ProtonRequestPolicy(sessions, KtorProtonTransport(client))

    override suspend fun execute(request: SdkHttpRequest): SdkHttpResponse =
        try {
            policy.execute(request)
        } catch (failure: SdkHttpClientException) {
            throw failure
        } catch (failure: IOException) {
            throw SdkHttpClientException.Connection(failure)
        }
}

/**
 * Ktor as the wire, and the only place this file maps a transport failure to the exception the SDK
 * distinguishes. A timeout is reported as [SdkHttpClientException.Timeout] rather than as a generic
 * failure because the SDK treats the two differently when deciding what to tell the caller.
 */
private class KtorProtonTransport(private val client: HttpClient) : ProtonTransport {

    override suspend fun send(request: SdkHttpRequest, headers: Map<String, String>): SdkHttpResponse =
        try {
            val response = client.request(request.url) {
                method = HttpMethod.parse(request.method)
                mergedHeaders(request.headers, headers).forEach { (name, value) -> header(name, value) }
                request.body?.let { body -> setBody(body.asContent(request.contentLength)) }
            }
            SdkHttpResponse(
                statusCode = response.status.value,
                headers = response.headers.entries().associate { entry -> entry.key to entry.value },
                body = response.bodyAsChannel().toInputStream(),
            )
        } catch (failure: HttpRequestTimeoutException) {
            throw SdkHttpClientException.Timeout(failure)
        } catch (failure: ConnectTimeoutException) {
            throw SdkHttpClientException.Timeout(failure)
        } catch (failure: SocketTimeoutException) {
            throw SdkHttpClientException.Timeout(failure)
        } catch (failure: IOException) {
            throw SdkHttpClientException.Connection(failure)
        }
}

/**
 * The SDK's own headers for this request, with the host's session and identity on top.
 *
 * One map, so a header that both sides set is sent once rather than twice: the SDK carries the session it
 * was given at creation, and that copy is exactly the one that goes stale, because the SDK never refreshes
 * anything itself. Applying ours last is what makes a renewal visible, and it is why the identity this
 * build presents always wins over any the SDK would have sent.
 */
private fun mergedHeaders(
    requestHeaders: Map<String, String>,
    hostHeaders: Map<String, String>,
): Map<String, String> = requestHeaders + hostHeaders

/**
 * Streams an upload without buffering it, and without closing it: the SDK owns the stream and closes
 * it once `execute` returns.
 */
private fun InputStream.asContent(contentLength: Long): OutgoingContent.WriteChannelContent =
    object : OutgoingContent.WriteChannelContent() {
        override val contentLength: Long? = contentLength.takeIf { it >= 0 }

        override suspend fun writeTo(channel: ByteWriteChannel) {
            val target = channel.toOutputStream()
            copyTo(target)
            target.flush()
        }
    }
