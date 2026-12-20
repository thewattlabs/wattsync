package wattsync.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout

/**
 * The app's single HTTP client.
 *
 * Every backend that speaks HTTP takes this one: the run path and the browser used to build their
 * own, which meant two socket pools, two timeout configurations that had to be kept identical by
 * hand, and a browser client owned by a `ViewModel` that nothing closed when the screen went away.
 *
 * Redirects stay off so a DAV or filen server cannot move a request somewhere else, and the long
 * request timeout is for uploads of large files, not for a stalled connection (which the socket
 * timeout catches).
 */
internal fun newHttpClient(): HttpClient = HttpClient(OkHttp) {
    followRedirects = false
    expectSuccess = false
    install(HttpTimeout) {
        connectTimeoutMillis = 30_000
        socketTimeoutMillis = 120_000
        requestTimeoutMillis = 30 * 60_000
    }
}
