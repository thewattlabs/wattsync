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
