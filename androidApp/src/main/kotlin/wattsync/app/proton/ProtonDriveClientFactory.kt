package wattsync.app.proton

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import me.proton.drive.sdk.ClientHost
import me.proton.drive.sdk.ProtonDriveClient
import me.proton.drive.sdk.ProtonDriveSdk
import me.proton.drive.sdk.PublicAddressResolver
import me.proton.drive.sdk.SdkLogger
import me.proton.drive.sdk.UserAddressResolver
import me.proton.drive.sdk.entity.ClientCreateRequest

/**
 * Assembles the four things `ClientHost` requires and hands them to the SDK.
 *
 * This is the whole of the host side of the contract: a transport (`ProtonSdkHttpClient`), where the session
 * comes from (`ProtonSessionSource`), and the account's own keys (`UserAddressResolver`) plus the public keys
 * of other people's addresses (`PublicAddressResolver`). Everything above an address key — share keys, node
 * keys, content-key packets, names — belongs to the SDK, which is why nothing here touches them.
 *
 * The session is read at creation time because the SDK is given a fixed `userId`; a later renewal changes the
 * headers, not the identity. `ClientCreateRequest.uid` is deliberately left unset: the uid travels in the
 * session headers this host attaches, and passing it twice would invite the two copies to disagree.
 *
 * The base URL is the one Proton's own clients default to (`https://drive-api.proton.me/`), not the mail host:
 * Drive's SDK talks to Drive's API.
 */
class ProtonDriveClientFactory(
    private val httpClient: HttpClient,
    private val sessions: ProtonSessionSource,
    private val userAddresses: UserAddressResolver,
    private val publicAddresses: PublicAddressResolver,
    private val sdkLogger: SdkLogger,
    private val baseUrl: String = DEFAULT_BASE_URL,
) {
    suspend fun create(scope: CoroutineScope): ProtonDriveClient {
        val session = sessions.current()
        val host = ClientHost(
            userId = session.userId,
            httpClient = ProtonSdkHttpClient(httpClient, sessions),
            userAddressResolver = userAddresses,
            publicAddressResolver = publicAddresses,
        )
        return ProtonDriveSdk.protonDriveClientCreate(
            coroutineScope = scope,
            host = host,
            request = ClientCreateRequest(
                baseUrl = baseUrl,
                loggerProvider = ProtonDriveSdk.loggerProvider(sdkLogger),
            ),
        )
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://drive-api.proton.me/"
    }
}
