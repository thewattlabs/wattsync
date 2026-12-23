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
 * [refresh] is not an error: Proton answers `1` and no events when the cursor is too old to resume, which is how a
 * client learns it has to walk the tree again rather than believing it missed nothing. [more] says another page is
 * waiting at [eventId].
 */
@Serializable
data class ProtonEventsDto(
    @SerialName("EventID") val eventId: String = "",
    @SerialName("Events") val events: List<ProtonEventDto> = emptyList(),
    @SerialName("Refresh") val refresh: Int = 0,
    @SerialName("More") val more: Int = 0,
) {
    /** Whether Proton asked for a full resync instead of a page of events. */
    val needsRefresh: Boolean get() = refresh != 0
}

@Serializable
data class ProtonEventDto(
    @SerialName("EventID") val eventId: String = "",
    @SerialName("EventType") val eventType: Int = 0,
    @SerialName("CreateTime") val createTime: Long = 0,
    @SerialName("Link") val link: ProtonLinkDto? = null,
    @SerialName("Data") val data: kotlinx.serialization.json.JsonObject? = null,
)

@Serializable
internal data class LinksEnvelope(@SerialName("Links") val links: List<ProtonLinkDto> = emptyList())

@Serializable
internal data class LinkEnvelope(@SerialName("Link") val link: ProtonLinkDto = ProtonLinkDto())

@Serializable
internal data class SharesEnvelope(@SerialName("Shares") val shares: List<ProtonShareDto> = emptyList())

@Serializable
internal data class ShareEnvelope(@SerialName("Share") val share: ProtonShareDto = ProtonShareDto())

@Serializable
internal data class RevisionsEnvelope(
    @SerialName("Revisions") val revisions: List<ProtonRevisionDto> = emptyList(),
)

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
 * The shapes are the API's own, from the OpenAPI document `@protontech/drive-sdk` 0.25.0 ships (MIT,
 * `src/internal/apiService/driveTypes.ts`): `CreateFileDto`, `CreateFolderDto`, `CreateRevisionRequestDto`,
 * `CommitRevisionDto`, `RequestUploadInput` and `RequestUploadResponse`. `go-proton-api`'s v1 counterparts agree on
 * every field that is sent here.
 */
@Serializable
data class ProtonCreateFileDto(
    @SerialName("ParentLinkID") val parentLinkId: String,
    @SerialName("Name") val encryptedName: String,
    @SerialName("Hash") val nameHash: String,
    @SerialName("MIMEType") val mimeType: String,
    @SerialName("ContentKeyPacket") val contentKeyPacket: String,
    @SerialName("ContentKeyPacketSignature") val contentKeyPacketSignature: String?,
    @SerialName("NodeKey") val nodeKey: String,
    @SerialName("NodePassphrase") val nodePassphrase: String,
    @SerialName("NodePassphraseSignature") val nodePassphraseSignature: String,
    @SerialName("SignatureAddress") val signatureAddress: String?,
)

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
 * A draft revision on a link that already exists.
 *
 * [currentRevisionId] is the revision the new one supersedes, which is what makes an update atomic: the service answers
 * `409` rather than letting two clients build on the same revision. `ClientUID` and `IntendedUploadSize` are left out
 * on purpose — the first is for a client resuming its own draft across restarts, which this one does not do, and the
 * second is a quota pre-check that would be a second place to keep a size.
 */
@Serializable
data class ProtonCreateRevisionDto(
    @SerialName("CurrentRevisionID") val currentRevisionId: String,
)

/**
 * One block of a draft revision, as an upload asks to store it.
 *
 * `Index` and the ciphertext's declared digest are what the service matches the upload against, so both are ours to
 * state rather than the service's to calculate. `EncSignature`, `Size` and `Verifier` are in the API's own words
 * deprecated — "once clients do not validate the block signature, it should also not be calculated and uploaded
 * anymore" — so nothing is invented for them: a block's integrity is the digest its manifest covers.
 */
@Serializable
data class ProtonBlockInputDto(
    @SerialName("Index") val index: Int,
    @SerialName("Hash") val digest: String,
)

/**
 * A draft revision asking where its blocks may go.
 *
 * The volume rather than the share, because the request's own document deprecates `ShareID` in favour of `VolumeID` and a
 * client that kept sending the older field would be one the service has to keep answering for. [addressId] names the
 * address whose quota the upload is charged to, and [blocks] is what each place is asked for one of.
 */
@Serializable
data class ProtonRequestUploadDto(
    @SerialName("VolumeID") val volumeId: String,
    @SerialName("LinkID") val linkId: String,
    @SerialName("RevisionID") val revisionId: String,
    @SerialName("AddressID") val addressId: String?,
    @SerialName("BlockList") val blocks: List<ProtonBlockInputDto>,
)

/**
 * What a draft revision is committed with.
 *
 * Three fields carry the whole claim about the file: the manifest signature says who uploaded these digests, the
 * XAttr says how many bytes and in what blocks, and `SignatureAddress` names the key that made both. `BlockList` and
 * `State` are in the document's own words ignored by the API — a revision is committed by this call — and
 * `ChecksumVerified` is omitted because the checksum in the XAttr is one this client asserts, not one it re-read.
 */
@Serializable
data class ProtonCommitRevisionDto(
    @SerialName("ManifestSignature") val manifestSignature: String,
    @SerialName("SignatureAddress") val signatureAddress: String?,
    @SerialName("XAttr") val encryptedXattr: String,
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
