package wattsync.core.proton.drive

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Proton's Drive bodies, as the service sends them.
 *
 * The field names are Proton's own, from `go-proton-api`'s `link_types.go`, `share_types.go`, `revision_types.go` and
 * `volume_types.go`, and they are the same names `crypto-core/tests/vectors/proton/drive/` records — so a renamed field
 * is a one-line change here with a failing test rather than a silently defaulted value. Every field has a default for
 * that reason: an absent field is visible as a default in a test, and a body that loses one does not fail to parse and
 * go unnoticed.
 */
/**
 * One link, in the shape this client works with.
 *
 * The legacy generation answers a link as one flat body and a change event still carries one, which is why the shape
 * stays: it is what [wattsync.core.proton.drive.ProtonDriveFeed] reads out of an event. The newer generation splits the
 * same node into what belongs to every link and what belongs to a file or a folder, and
 * [ProtonLinkDetailsDto.toLink] is the one place the two are joined.
 */
@Serializable
data class ProtonLinkDto(
    @SerialName("LinkID") val linkId: String = "",
    @SerialName("ParentLinkID") val parentLinkId: String = "",
    @SerialName("Type") val type: Int = 0,
    @SerialName("Name") val encryptedName: String = "",
    @SerialName("Hash") val nameHash: String = "",
    @SerialName("Size") val size: Long = 0,
    @SerialName("State") val state: Int = 0,
    @SerialName("MIMEType") val mimeType: String = "",
    @SerialName("CreateTime") val createTime: Long = 0,
    @SerialName("ModifyTime") val modifyTime: Long = 0,
    @SerialName("ExpirationTime") val expirationTime: Long = 0,
    @SerialName("NodeKey") val nodeKey: String = "",
    @SerialName("NodePassphrase") val nodePassphrase: String = "",
    @SerialName("NodePassphraseSignature") val nodePassphraseSignature: String = "",
    @SerialName("FileProperties") val fileProperties: ProtonFilePropertiesDto? = null,
    @SerialName("FolderProperties") val folderProperties: ProtonFolderPropertiesDto? = null,
) {
    /** Whether this link is a folder, by Proton's own `Type`. */
    val isDirectory: Boolean get() = type == FOLDER_TYPE

    companion object {
        const val FOLDER_TYPE: Int = 1
        const val FILE_TYPE: Int = 2
    }
}

@Serializable
data class ProtonFolderPropertiesDto(
    @SerialName("NodeHashKey") val nodeHashKey: String = "",
)

@Serializable
data class ProtonFilePropertiesDto(
    @SerialName("ContentKeyPacket") val contentKeyPacket: String = "",
    @SerialName("ContentKeyPacketSignature") val contentKeyPacketSignature: String? = null,
    @SerialName("ActiveRevision") val activeRevision: ProtonRevisionDto? = null,
)

@Serializable
data class ProtonRevisionDto(
    @SerialName("ID") val revisionId: String = "",
    @SerialName("CreateTime") val createTime: Long = 0,
    @SerialName("Size") val size: Long = 0,
    @SerialName("State") val state: Int = 0,
    @SerialName("ManifestSignature") val manifestSignature: String = "",
    @SerialName("SignatureEmail") val signatureEmail: String = "",
    @SerialName("Thumbnail") val thumbnail: Int = 0,
    @SerialName("ThumbnailHash") val thumbnailHash: String = "",
    @SerialName("XAttr") val encryptedXattr: String? = null,
    @SerialName("Blocks") val blocks: List<ProtonBlockDto> = emptyList(),
)

/**
 * One block of a revision.
 *
 * [bareUrl] is where the ciphertext comes from and [token] is the header that entitles this account to it; the digest in
 * [hash] is what the downloaded bytes are checked against.
 */
@Serializable
data class ProtonBlockDto(
    @SerialName("Index") val index: Int = 0,
    @SerialName("BareURL") val bareUrl: String = "",
    @SerialName("Token") val token: String = "",
    @SerialName("Hash") val hash: String = "",
    @SerialName("EncSignature") val encryptedSignature: String = "",
    @SerialName("SignatureEmail") val signatureEmail: String = "",
)

@Serializable
data class ProtonShareDto(
    @SerialName("ShareID") val shareId: String = "",
    @SerialName("Type") val type: Int = 0,
    @SerialName("LinkID") val linkId: String = "",
    @SerialName("LinkType") val linkType: Int = 0,
    @SerialName("Locked") val locked: Boolean = false,
    @SerialName("VolumeID") val volumeId: String = "",
    @SerialName("Creator") val creator: String = "",
    @SerialName("PermissionsMask") val permissionsMask: Int = 0,
    @SerialName("Flags") val flags: Int = 0,
    @SerialName("BlockSize") val blockSize: Int = 0,
    @SerialName("Key") val key: String = "",
    @SerialName("Passphrase") val passphrase: String = "",
    @SerialName("PassphraseSignature") val passphraseSignature: String = "",
    @SerialName("AddressID") val addressId: String = "",
)

@Serializable
data class ProtonVolumeDto(
    @SerialName("VolumeID") val volumeId: String = "",
    @SerialName("ShareID") val shareId: String = "",
    @SerialName("LinkID") val linkId: String = "",
    @SerialName("State") val state: Int = 0,
)

/**
 * One page of a volume's event log.
 *
 * [refresh] is not an error: Proton answers `true` and no events when the cursor is too old to resume, which is how a
 * client learns it has to walk the tree again rather than believing it missed nothing. [more] says another page is
 * waiting at [eventId].
 */
@Serializable
data class ProtonEventsDto(
    @SerialName("EventID") val eventId: String = "",
    @SerialName("Events") val events: List<ProtonEventDto> = emptyList(),
    @SerialName("Refresh") val refresh: Boolean = false,
    @SerialName("More") val more: Boolean = false,
) {
    /** Whether Proton asked for a full resync instead of a page of events. */
    val needsRefresh: Boolean get() = refresh
}

/**
 * One event, in the "light" shape the newer event log answers: which link it happened to and whether that link is shared
 * or trashed, and nothing about the link itself.
 *
 * That is the whole trade of the newer log — a page of a large volume costs ids rather than bodies — and it moves one
 * decision to the reader: an event says a node was created, updated or renamed, and the body it is about has to be asked
 * for. [wattsync.core.proton.drive.ProtonDriveFeed] asks for all of a page's bodies in one request, and a body the
 * service will not answer means the event cannot be placed at a path.
 */
@Serializable
data class ProtonEventDto(
    @SerialName("EventID") val eventId: String = "",
    @SerialName("EventType") val eventType: Int = 0,
    @SerialName("Link") val link: ProtonEventLinkDto? = null,
)

/** The link an event names: enough to say which node, and not enough to say where under a name. */
@Serializable
data class ProtonEventLinkDto(
    @SerialName("LinkID") val linkId: String = "",
    @SerialName("ParentLinkID") val parentLinkId: String? = null,
    @SerialName("IsShared") val isShared: Boolean = false,
    @SerialName("IsTrashed") val isTrashed: Boolean = false,
)

/**
 * One page of a folder's children, as the newer generation answers it: **ids**, not bodies.
 *
 * [anchorId] is the last id of the page and is what the next request is addressed by, and [more] says whether there is
 * one. That is the whole reason a walk here is two calls: the ids of a page, then the bodies of that page.
 */
@Serializable
internal data class ProtonChildrenPageDto(
    @SerialName("LinkIDs") val linkIds: List<String> = emptyList(),
    @SerialName("AnchorID") val anchorId: String? = null,
    @SerialName("More") val more: Boolean = false,
)

/** One link as the newer generation returns it, split into the parts that belong to each kind of node. */
@Serializable
internal data class ProtonLinkDetailsDto(
    @SerialName("Link") val link: ProtonLinkHeaderDto = ProtonLinkHeaderDto(),
    @SerialName("File") val file: ProtonFileDetailsDto? = null,
    @SerialName("Folder") val folder: ProtonFolderDetailsDto? = null,
) {
    /**
     * The same node as [ProtonLinkDto], which is what the tree, the keyring and the feed all speak.
     *
     * `Size` used to be the link's own field and is now the active revision's encrypted size — a file's, not a
     * folder's, and absent when the file has no revision, which is a draft nobody else can see. The total is the
     * fallback rather than the first choice because it counts every revision the file ever had.
     */
    fun toLink(): ProtonLinkDto = ProtonLinkDto(
        linkId = link.linkId,
        parentLinkId = link.parentLinkId,
        type = link.type,
        encryptedName = link.encryptedName,
        nameHash = link.nameHash,
        size = file?.activeRevision?.encryptedSize ?: file?.totalEncryptedSize ?: 0,
        state = link.state,
        mimeType = file?.mediaType.orEmpty(),
        createTime = link.createTime,
        modifyTime = link.modifyTime,
        nodeKey = link.nodeKey,
        nodePassphrase = link.nodePassphrase,
        nodePassphraseSignature = link.nodePassphraseSignature,
        fileProperties = file?.let { details ->
            ProtonFilePropertiesDto(
                contentKeyPacket = details.contentKeyPacket,
                contentKeyPacketSignature = details.contentKeyPacketSignature,
                activeRevision = details.activeRevision?.let { revision ->
                    ProtonRevisionDto(revisionId = revision.revisionId)
                },
            )
        },
        folderProperties = folder?.let { details -> ProtonFolderPropertiesDto(nodeHashKey = details.nodeHashKey) },
    )
}

/** What every link carries, whichever kind of node it is. */
@Serializable
internal data class ProtonLinkHeaderDto(
    @SerialName("LinkID") val linkId: String = "",
    @SerialName("ParentLinkID") val parentLinkId: String = "",
    @SerialName("Type") val type: Int = 0,
    @SerialName("State") val state: Int = 0,
    @SerialName("CreateTime") val createTime: Long = 0,
    @SerialName("ModifyTime") val modifyTime: Long = 0,
    @SerialName("Name") val encryptedName: String = "",
    @SerialName("NameHash") val nameHash: String = "",
    @SerialName("NodeKey") val nodeKey: String = "",
    @SerialName("NodePassphrase") val nodePassphrase: String = "",
    @SerialName("NodePassphraseSignature") val nodePassphraseSignature: String = "",
)

/** What a file carries: the packet its blocks are unlocked with, and the revision that is its current one. */
@Serializable
internal data class ProtonFileDetailsDto(
    @SerialName("ActiveRevision") val activeRevision: ProtonActiveRevisionDto? = null,
    @SerialName("TotalEncryptedSize") val totalEncryptedSize: Long = 0,
    @SerialName("ContentKeyPacket") val contentKeyPacket: String = "",
    @SerialName("ContentKeyPacketSignature") val contentKeyPacketSignature: String? = null,
    @SerialName("MediaType") val mediaType: String? = null,
)

/** The current revision as a link names it — an id and a size, not the revision's blocks. */
@Serializable
internal data class ProtonActiveRevisionDto(
    @SerialName("RevisionID") val revisionId: String = "",
    @SerialName("EncryptedSize") val encryptedSize: Long = 0,
)

/** What a folder carries: the key its own children's names hash under. */
@Serializable
internal data class ProtonFolderDetailsDto(@SerialName("NodeHashKey") val nodeHashKey: String = "")

@Serializable
internal data class LinkDetailsEnvelope(
    @SerialName("Links") val links: List<ProtonLinkDetailsDto> = emptyList(),
)

@Serializable
internal data class SharesEnvelope(@SerialName("Shares") val shares: List<ProtonShareDto> = emptyList())

@Serializable
internal data class ShareEnvelope(@SerialName("Share") val share: ProtonShareDto = ProtonShareDto())

@Serializable
internal data class RevisionEnvelope(
    @SerialName("Revision") val revision: ProtonRevisionDto = ProtonRevisionDto(),
)

@Serializable
internal data class LatestEventEnvelope(@SerialName("EventID") val eventId: String = "")

/**
 * The bodies this client sends.
 *
 * They invert the rule the types above follow, and for the same reason: a response is read, so every field has a
 * default and a body that lost one is visible instead of fatal, while a request is *written*, so a field with no
 * default is one the compiler refuses to leave out. Nothing here can quietly ask the service to store a link with no
 * name, no passphrase or no manifest.
 *
 * The shapes are the API's own, from the OpenAPI document the reference client `ProtonDriveApps/sdk` ships (MIT,
 * `client/js/src/internal/apiService/driveTypes.ts`): `CreateFolderDto`, `CreateDraftFileRequestDto`,
 * `CreateDraftRevisionRequestDto`, `RequestBlockUploadRequestDto` and `CommitRevisionDto`. The one legacy body left is
 * the move, whose `MoveLinkRequestDto` both generations take unchanged.
 */
@Serializable
data class ProtonCreateFolderDto(
    @SerialName("ParentLinkID") val parentLinkId: String,
    @SerialName("Name") val encryptedName: String,
    @SerialName("Hash") val nameHash: String,
    @SerialName("NodeKey") val nodeKey: String,
    @SerialName("NodeHashKey") val nodeHashKey: String,
    @SerialName("NodePassphrase") val nodePassphrase: String,
    @SerialName("NodePassphraseSignature") val nodePassphraseSignature: String,
    @SerialName("SignatureAddress") val signatureAddress: String?,
)

/**
 * A draft file, as the v2 generation of the API takes it.
 *
 * The same values the legacy `POST /drive/shares/{shareID}/files` carries, plus two the newer generation adds: the
 * `ClientUID` by which the service tells this client's own stale draft from another client's, and the intended upload
 * size, which is what lets the service refuse a file that cannot fit the quota before a byte is transferred. Neither is
 * required — the reference client sends the size only when it knows it, and the id only when it has one — so both are
 * optional rather than invented.
 */
@Serializable
data class ProtonCreateFileDraftDto(
    @SerialName("ParentLinkID") val parentLinkId: String,
    @SerialName("Name") val encryptedName: String,
    @SerialName("Hash") val nameHash: String,
    @SerialName("MIMEType") val mimeType: String,
    @SerialName("NodeKey") val nodeKey: String,
    @SerialName("NodePassphrase") val nodePassphrase: String,
    @SerialName("NodePassphraseSignature") val nodePassphraseSignature: String,
    @SerialName("ContentKeyPacket") val contentKeyPacket: String,
    @SerialName("ContentKeyPacketSignature") val contentKeyPacketSignature: String? = null,
    @SerialName("SignatureAddress") val signatureAddress: String? = null,
    @SerialName("ClientUID") val clientUid: String? = null,
    @SerialName("IntendedUploadSize") val intendedUploadSize: Long? = null,
)

/**
 * A draft revision over a file that already exists, as the v2 generation takes it.
 *
 * `CurrentRevisionID` is what makes the revision a successor rather than a second file, and the two optional fields are
 * the draft's identity and its declared size for the same reasons as [ProtonCreateFileDraftDto].
 */
@Serializable
data class ProtonCreateRevisionDraftDto(
    @SerialName("CurrentRevisionID") val currentRevisionId: String,
    @SerialName("ClientUID") val clientUid: String? = null,
    @SerialName("IntendedUploadSize") val intendedUploadSize: Long? = null,
)

/**
 * What a draft revision answers when an upload asks how its blocks are verified.
 *
 * `VerificationCode` is the tail of the content key packet, which is what a block's place token is XORed with, and
 * `ContentKeyPacket` is the draft's own packet — the key the blocks being uploaded are encrypted under, asserted by the
 * service rather than taken from the listing.
 */
@Serializable
data class ProtonVerificationDto(
    @SerialName("VerificationCode") val verificationCode: String = "",
    @SerialName("ContentKeyPacket") val contentKeyPacket: String = "",
)

/**
 * What commits a draft revision, as the v2 generation takes it.
 *
 * The same three values the legacy commit carries, plus `ChecksumVerified`: whether this client checked the plaintext
 * against a digest it already had. Nothing else about the file travels here — the size and the block layout are inside
 * the sealed `XAttr`, and the digests are inside the manifest the signature covers.
 */
@Serializable
data class ProtonCommitDraftDto(
    @SerialName("ManifestSignature") val manifestSignature: String,
    @SerialName("XAttr") val encryptedXattr: String,
    @SerialName("SignatureAddress") val signatureAddress: String? = null,
    @SerialName("ChecksumVerified") val checksumVerified: Boolean = false,
)

/**
 * One block, as a v2 place request declares it.
 *
 * `EncSignature` is the armored signature from `ProtonKeyring.blockSignature` and `Verifier` is the token from
 * `ProtonKeyring.verificationToken`. The API marks both deprecated — "once clients do not validate the block signature,
 * it should also not be calculated and uploaded anymore" — so they are optional here: the block's integrity is the
 * digest its revision's manifest covers, and a caller that can produce them says so.
 */
@Serializable
data class ProtonBlockPlaceDto(
    @SerialName("Index") val index: Int,
    @SerialName("EncSignature") val armoredSignature: String? = null,
    @SerialName("Verifier") val verifier: ProtonBlockVerifierDto? = null,
)

/** The verifier a v2 place request carries beside a block: a token, not a key. */
@Serializable
data class ProtonBlockVerifierDto(@SerialName("Token") val token: String)

/** A v2 place request: where one draft revision's blocks may be put. */
@Serializable
data class ProtonBlockPlaceRequestDto(
    @SerialName("VolumeID") val volumeId: String,
    @SerialName("LinkID") val linkId: String,
    @SerialName("RevisionID") val revisionId: String,
    @SerialName("AddressID") val addressId: String?,
    @SerialName("BlockList") val blocks: List<ProtonBlockPlaceDto>,
)

/** A request that names links, which is what Proton's own `LinkIDsRequestDto` is. */
@Serializable
data class ProtonLinkIdsDto(@SerialName("LinkIDs") val linkIds: List<String>)

/**
 * One link's answer, out of a request that names several.
 *
 * The per-link code is the answer, not the HTTP status: `trash_multiple` is a `1001` with a `Responses` array, and a link
 * the service did not touch is one it names with a code of its own. Both clients Proton ships read it that way, which is
 * why nothing here treats the request as having succeeded because it was answered.
 */
@Serializable
data class ProtonPerLinkResponseDto(
    @SerialName("LinkID") val linkId: String = "",
    @SerialName("Response") val response: ProtonResponseDto = ProtonResponseDto(),
)

/** Proton's `ProtonSuccess` or `ProtonError`, which differ only in whether [error] is there. */
@Serializable
data class ProtonResponseDto(
    @SerialName("Code") val code: Int = 0,
    @SerialName("Error") val error: String = "",
)

/**
 * A move, field for field: the API's own `MoveLinkRequestDto`.
 *
 * `Name` and `NodePassphrase` are "reusing same session key as previously" in the document's words — a node's name and the
 * passphrase that opens it are the two values a move re-encrypts, and both go to the folder the node is entering.
 * `OriginalHash` is the name hash the node has *now*, which is the document's own guard against a move racing a rename.
 *
 * Three fields are deliberately not sent. `SignatureAddress` is deprecated in favour of `NameSignatureEmail`, which names
 * the same key. `NodePassphraseSignature` and `SignatureEmail` are "required when moving an anonymous Link" and only then:
 * the signature is over the passphrase *plaintext*, so re-encrypting the passphrase leaves the one the link already
 * carries valid, and a node this tree created always has one. `ContentHash` is a photo's, and `NewShareID` is the
 * document's own deprecated "determined on the backend automatically".
 */
@Serializable
data class ProtonMoveLinkDto(
    @SerialName("ParentLinkID") val parentLinkId: String,
    @SerialName("Name") val encryptedName: String,
    @SerialName("NodePassphrase") val nodePassphrase: String,
    @SerialName("Hash") val nameHash: String,
    @SerialName("OriginalHash") val originalHash: String,
    @SerialName("NameSignatureEmail") val nameSignatureEmail: String?,
)

/** A file the service has just created, with the draft revision to upload into. */
@Serializable
data class ProtonCreatedFileDto(
    @SerialName("ID") val linkId: String = "",
    @SerialName("RevisionID") val revisionId: String = "",
)

/** A folder the service has just created. */
@Serializable
data class ProtonCreatedFolderDto(@SerialName("ID") val linkId: String = "")

/**
 * One place to put a block.
 *
 * [bareUrl] is the storage host's own URL — absolute, unlike a revision's — and [token] is the `pm-storage-token` that
 * entitles this account to it. [index] is the block the service answered for, which is how an upload that asked for
 * several places keeps them apart.
 */
@Serializable
data class ProtonBlockUploadLinkDto(
    @SerialName("Index") val index: Int = 0,
    @SerialName("BareURL") val bareUrl: String = "",
    @SerialName("Token") val token: String = "",
)

@Serializable
internal data class PerLinkResponsesEnvelope(
    @SerialName("Responses") val responses: List<ProtonPerLinkResponseDto> = emptyList(),
)

@Serializable
internal data class CreatedFileEnvelope(@SerialName("File") val file: ProtonCreatedFileDto = ProtonCreatedFileDto())

@Serializable
internal data class CreatedFolderEnvelope(
    @SerialName("Folder") val folder: ProtonCreatedFolderDto = ProtonCreatedFolderDto(),
)

@Serializable
internal data class BlockUploadEnvelope(
    @SerialName("UploadLinks") val links: List<ProtonBlockUploadLinkDto> = emptyList(),
)
