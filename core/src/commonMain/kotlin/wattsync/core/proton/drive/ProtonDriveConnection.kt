package wattsync.core.proton.drive

import kotlin.time.Clock
import kotlin.time.Instant
import wattsync.core.proton.ProtonContentCipher
import wattsync.core.proton.ProtonDriveBackend
import wattsync.core.proton.ProtonKeyException
import wattsync.core.proton.ProtonKeyHandle
import wattsync.core.proton.ProtonKeyring

/**
 * The share that is the account's own drive, out of the ones `/drive/shares` lists.
 *
 * Proton lists three kinds of share and only one of them is "My files": type `1` is the main share,
 * `2` something shared with the account and `3` a device backup, which is `go-proton-api`'s
 * `ShareTypeMain`/`Standard`/`Device`. So the choice is a type rather than a name, and the folder
 * check is what keeps a share that points at a single file from being mounted as a tree.
 *
 * Two refusals rather than a guess. No main share means this account's drive is not reachable with
 * what the service answered — a device-only or share-only account, which a pair cannot be pointed
 * at. A locked main share is refused too, and by the connection rather than here: its key is a
 * secret and nothing at this layer can open one.
 *
 * `Flags & 1` is `PrimaryShare`, Proton's own marker for the share a client should prefer, so it
 * decides between several mains — which is a shape the service does not produce today and that this
 * would otherwise answer with whichever came first.
 */
fun mainShareOf(shares: List<ProtonShareDto>): ProtonShareDto {
    val main = shares.filter { it.type == SHARE_TYPE_MAIN && it.linkType == LINK_TYPE_FOLDER }
    if (main.isEmpty()) {
        throw ProtonDriveError.NotFound(
            "shares",
            "the account lists ${shares.size} share(s) and none of them is its main drive " +
                "(types ${shares.map { it.type }.distinct().sorted()}), so there is no tree to sync",
        )
    }
    return main.firstOrNull { it.flags and PRIMARY_SHARE_FLAG != 0 } ?: main.first()
}

/** `ShareTypeMain`, from `go-proton-api`'s `share_types.go`. */
const val SHARE_TYPE_MAIN: Int = 1

/** `LinkTypeFolder`: the share's root link is a folder, which is the only shape a tree can hang from. */
const val LINK_TYPE_FOLDER: Int = 1

/** `PrimaryShare`, the flag Proton sets on the share a client should prefer. */
const val PRIMARY_SHARE_FLAG: Int = 1

/**
 * One account's drive, connected: the share it is, the gateway over it and the backend that speaks paths.
 *
 * Everything here is already tested on its own — the transport, the keyring, the hierarchy, the path
 * rules, the block crypto — and this holds the one thing none of them can: the order they go in. The
 * share is discovered from the session, then the gateway is assembled over it and connected, and a
 * connection that fails leaves nothing half-open because [DriveProtonDriveGateway.connect] is
 * responsible for that.
 */
class ProtonDriveConnection(
    val share: ProtonShareDto,
    val gateway: DriveProtonDriveGateway,
    val backend: ProtonDriveBackend,
) {

    /** The volume this connection is on, which is what the change feed's cursor belongs to. */
    val volumeId: String get() = share.volumeId

    suspend fun close() = gateway.close()
}

/**
 * Connects to the account's main share through [this] transport.
 *
 * [signer] is the address key handle the connection signs and verifies with, and [signatureAddress]
 * is the address it belongs to: both are the caller's, because unlocking an address key needs an
 * account key and a password, and neither belongs in the layer that speaks HTTP. [rootPath] scopes
 * the pair to a folder inside the drive, which is the same rule the other backends follow and the
 * reason a pair pointed at `/backup` does not sync the whole account. Nothing else is asked of the
 * caller, which is the point — an app that has a session and an unlocked address key has a backend.
 */
suspend fun ProtonDriveTransport.openDrive(
    keyring: ProtonKeyring,
    cipher: ProtonContentCipher,
    signer: ProtonKeyHandle,
    signatureAddress: String,
    rootPath: String = "",
    linkBatchSize: Int = ProtonDriveTransport.DEFAULT_LINK_BATCH,
    now: () -> Instant = { Clock.System.now() },
): ProtonDriveConnection {
    val share = mainShareOf(shares())
    if (share.locked) {
        throw ProtonKeyException(
            "the main share ${share.shareId} is locked, so its key cannot be opened and the drive cannot be read",
        )
    }
    val gateway = DriveProtonDriveGateway(
        transport = this,
        keyring = keyring,
        signer = signer,
        shareId = share.shareId,
        rootLinkId = share.linkId,
        cipher = cipher,
        signatureAddress = signatureAddress,
        linkBatchSize = linkBatchSize,
        now = now,
    )
    gateway.connect()
    return ProtonDriveConnection(share, gateway, ProtonDriveBackend(gateway, rootPath))
}
