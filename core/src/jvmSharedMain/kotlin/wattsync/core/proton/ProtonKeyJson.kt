package wattsync.core.proton

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal class ContentKeyJson(val algorithm: String, val data: String)

@Serializable
internal class NewNodeJson(
    val name: String,
    val nodeKey: String,
    val nodePassphrase: String,
    val nodePassphraseSignature: String,
    val hashKey: String? = null,
    val contentKey: ContentKeyJson? = null,
    val contentKeyPacket: String? = null,
    val contentKeyPacketSignature: String? = null,
)

@Serializable
internal class MoveTargetJson(val name: String, val nodePassphrase: String)

@Serializable
internal class ExtendedAttributesJson(
    @SerialName("Common") val common: ExtendedAttributesCommonJson,
)

@Serializable
internal class ExtendedAttributesCommonJson(
    @SerialName("ModificationTime") val modificationTime: String,
    @SerialName("Size") val size: Long,
    @SerialName("BlockSizes") val blockSizes: List<Long>,
    @SerialName("Digests") val digests: Map<String, String>,
)

/**
 * The two values the native library answers as JSON, turned back into what they describe.
 *
 * Only three cross as JSON: a content key carries its algorithm beside bytes that are base64, extended attributes carry
 * Proton's own field names, and a new node's identity is four armors that belong together. Everything else on that
 * boundary is text or numbers.
 */
internal object ProtonKeyJson {
    private val format = Json { ignoreUnknownKeys = true }

    @OptIn(ExperimentalEncodingApi::class)
    fun contentKey(json: String): ProtonContentKey {
        val decoded = decode<ContentKeyJson>(json, "the content key")
        return ProtonContentKey(decoded.algorithm, Base64.decode(decoded.data))
    }

    fun newNode(json: String): ProtonNewNode {
        val decoded = decode<NewNodeJson>(json, "the identity of a new node")
        return ProtonNewNode(
            decoded.name,
            decoded.nodeKey,
            decoded.nodePassphrase,
            decoded.nodePassphraseSignature,
        )
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun newFolder(json: String): ProtonNewFolder {
        val decoded = decode<NewNodeJson>(json, "the identity of a new folder")
        return ProtonNewFolder(
            newNode(decoded),
            decoded.hashKey ?: throw ProtonKeyException("the new folder carries no hash key"),
        )
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun newFile(json: String): ProtonNewFile {
        val decoded = decode<NewNodeJson>(json, "the identity of a new file")
        val contentKey = decoded.contentKey
            ?: throw ProtonKeyException("the new file carries no content key")
        return ProtonNewFile(
            newNode(decoded),
            ProtonContentKey(contentKey.algorithm, Base64.decode(contentKey.data)),
            decoded.contentKeyPacket ?: throw ProtonKeyException("the new file carries no content-key packet"),
            decoded.contentKeyPacketSignature
                ?: throw ProtonKeyException("the new file carries no content-key signature"),
        )
    }

    private fun newNode(decoded: NewNodeJson): ProtonNewNode = ProtonNewNode(
        decoded.name,
        decoded.nodeKey,
        decoded.nodePassphrase,
        decoded.nodePassphraseSignature,
    )

    fun moveTarget(json: String): ProtonMoveTarget {
        val decoded = decode<MoveTargetJson>(json, "the values a move sends")
        return ProtonMoveTarget(decoded.name, decoded.nodePassphrase)
    }

    fun attributes(json: String): ProtonExtendedAttributes {
        val envelope = decode<ExtendedAttributesJson>(json, "the extended attributes")
        return ProtonExtendedAttributes(
            envelope.common.modificationTime,
            envelope.common.size,
            envelope.common.blockSizes,
            envelope.common.digests,
        )
    }

    /**
     * The envelope those same field names make, which is what the writer seals.
     *
     * Encoding through the same classes the reader decodes keeps one description of Proton's envelope: a field renamed for
     * one direction is renamed for both, and a body this cannot write is one it could not read either.
     */
    fun attributesJson(attributes: ProtonExtendedAttributes): String = format.encodeToString(
        ExtendedAttributesJson(
            ExtendedAttributesCommonJson(
                modificationTime = attributes.modificationTime,
                size = attributes.sizeBytes,
                blockSizes = attributes.blockSizes,
                digests = attributes.digests,
            ),
        ),
    )

    private inline fun <reified T> decode(json: String, what: String): T = try {
        format.decodeFromString<T>(json)
    } catch (e: IllegalArgumentException) {
        throw ProtonKeyException("$what is not the JSON it should be: ${e.message}", e)
    }
}
