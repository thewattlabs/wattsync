package wattsync.core.proton

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal class ContentKeyJson(val algorithm: String, val data: String)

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
 * Only these two cross as JSON: a content key carries its algorithm beside bytes that are base64, and extended
 * attributes carry Proton's own field names. Everything else on that boundary is text or numbers.
 */
internal object ProtonKeyJson {
    private val format = Json { ignoreUnknownKeys = true }

    @OptIn(ExperimentalEncodingApi::class)
    fun contentKey(json: String): ProtonContentKey {
        val decoded = decode<ContentKeyJson>(json, "the content key")
        return ProtonContentKey(decoded.algorithm, Base64.decode(decoded.data))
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

    private inline fun <reified T> decode(json: String, what: String): T = try {
        format.decodeFromString<T>(json)
    } catch (e: IllegalArgumentException) {
        throw ProtonKeyException("$what is not the JSON it should be: ${e.message}", e)
    }
}
