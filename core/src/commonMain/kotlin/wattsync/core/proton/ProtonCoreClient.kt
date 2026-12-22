package wattsync.core.proton

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import wattsync.core.paths.Paths

/**
 * One account key, as `/core/v4/keys` returns it.
 *
 * The private key arrives locked with `srp::key_password`, which needs this key's own salt from
 * `/core/v4/keys/salts`. The two are kept apart here and joined only in [ProtonAccountKeys], because a
 * key without its salt cannot be unlocked and a salt without its key unlocks nothing.
 */
class ProtonUserKey(
    val keyId: String,
    val armoredPrivateKey: ByteArray,
    val primary: Boolean,
    val active: Boolean,
)

/** One `(ID, KeySalt)` pair from `/core/v4/keys/salts`, base64 already decoded. */
class ProtonKeySalt(
    val keyId: String,
    val salt: ByteArray,
)

/**
 * One key of an address, as `/core/v4/addresses` returns it.
 *
 * The private key is locked; [token] is the OpenPGP message carrying its passphrase, encrypted to the
 * account key, and [signature] is the account key's detached signature over that passphrase.
 */
class ProtonAddressKey(
    val keyId: String,
    val active: Boolean,
    val privateKey: ByteArray,
    val token: ByteArray,
    val signature: ByteArray,
    val primary: Boolean = false,
    val flags: Int = 0,
) {
    /**
     * Proton's key-state bitmap, as `/core/v4/addresses` returns it: bit 0 means the key is not
     * compromised, so signatures from it can be trusted; bit 1 means it is still in use, so material can
     * be encrypted to it. Both names come from `go-proton-api`'s `KeyStateTrusted` / `KeyStateActive`,
     * which is where the mapping was read.
     */
    val allowedForVerification: Boolean get() = flags and TRUSTED_FLAG != 0

    val allowedForEncryption: Boolean get() = flags and ACTIVE_FLAG != 0

    private companion object {
        const val TRUSTED_FLAG = 1
        const val ACTIVE_FLAG = 2
    }
}

/**
 * One address with its keys, as `/core/v4/addresses` returns it.
 *
 * [keys] are the address's locked keys, which is exactly what [ProtonAccountKeys] unlocks through the
 * keyring, and [order] is Proton's own ordering: the lowest-order address is the default one to use when a
 * caller wants "the" address.
 */
class ProtonAddress(
    val addressId: String,
    val email: String,
    val order: Int,
    val keys: List<ProtonAddressKey>,
    val status: ProtonAddressStatus = ProtonAddressStatus.ENABLED,
)

/**
 * Where an address stands, in Proton's own numbering (`0`, `1`, `2`).
 *
 * An unrecognised value maps to [DISABLED] rather than the other way round: the Drive SDK uses a key of an
 * address it believes is enabled, and a status this client does not understand is not a promise that it is.
 */
enum class ProtonAddressStatus {
    DISABLED,
    ENABLED,
    DELETING,
    ;

    companion object {
        fun of(raw: Int): ProtonAddressStatus = when (raw) {
            1 -> ENABLED
            2 -> DELETING
            else -> DISABLED
        }
    }
}

/**
 * What Proton says an address is: one of its own users, or somebody else.
 *
 * The Core API answers `1` for an internal recipient and `2` for an external one. An answer this client
 * does not recognise is [UNKNOWN] rather than internal, because the difference decides whether somebody
 * else's public keys are ours to fetch at all.
 */
enum class ProtonRecipientType {
    INTERNAL,
    EXTERNAL,
    UNKNOWN,
    ;

    companion object {
        fun of(raw: Int): ProtonRecipientType = when (raw) {
            1 -> INTERNAL
            2 -> EXTERNAL
            else -> UNKNOWN
        }
    }
}

/**
 * An address's public keys, as `/core/v4/keys?Email=` returns them.
 *
 * Only the public half is here: these are the keys anyone may encrypt to, and nothing about them needs
 * unlocking. Proton decides which of an address's keys are usable to encrypt to and returns that set, so
 * nothing here filters by flag.
 */
class ProtonPublicKeys(
    val recipientType: ProtonRecipientType,
    val keys: List<ByteArray>,
)

/**
 * The one Core API read a public address needs, as an interface so the rules around it can be measured
 * without a server.
 */
fun interface ProtonPublicKeysSource {
    suspend fun publicKeys(session: ProtonSession, email: String): ProtonPublicKeys
}

/**
 * The authenticated half of Proton's Core API that the key hierarchy reads: account keys, their salts,
 * addresses, and the public keys of another address.
 *
 * Only reads live here. The Drive SDK owns everything above an address key — share keys, node keys,
 * content-key packets, names and their hashes — so this client stops where the SDK's
 * `UserAddressResolver` takes over, and answers exactly what that resolver is declared to want: an
 * address, and its decrypted private keys.
 *
 * Every request carries the session — the uid as `x-pm-uid`, the access token as a bearer — and the
 * [identity] as `x-pm-appversion`, which is required rather than optional: a request without it is one
 * Proton cannot trace to a build, and the header is not something a call site should be able to forget.
 */
class ProtonCoreClient(
    private val http: HttpClient,
    private val identity: ProtonIdentity,
    internal val baseUrl: String = ProtonEndpoints.MAIL,
) : ProtonPublicKeysSource {
    private val json = Json {
        ignoreUnknownKeys = true
    }

    suspend fun userKeys(session: ProtonSession): List<ProtonUserKey> {
        val response = decode(get(KEYS, session), UserKeysResponse.serializer(), KEYS)
        return response.keys.map { key ->
            ProtonUserKey(
                keyId = key.id,
                armoredPrivateKey = key.privateKey.encodeToByteArray(),
                primary = key.primary != 0,
                active = key.active != 0,
            )
        }
    }

    suspend fun keySalts(session: ProtonSession): List<ProtonKeySalt> {
        val response = decode(get(KEY_SALTS, session), KeySaltsResponse.serializer(), KEY_SALTS)
        return response.keySalts.mapNotNull { salt ->
            salt.keySalt?.let { ProtonKeySalt(salt.id, decodeBase64(it, KEY_SALTS)) }
        }
    }

    suspend fun addresses(session: ProtonSession): List<ProtonAddress> {
        val response = decode(get(ADDRESSES, session), AddressesResponse.serializer(), ADDRESSES)
        return response.addresses.map { address ->
            ProtonAddress(
                addressId = address.id,
                email = address.email,
                order = address.order,
                status = ProtonAddressStatus.of(address.status),
                keys = address.keys.map { key ->
                    ProtonAddressKey(
                        keyId = key.id,
                        active = key.active != 0,
                        privateKey = key.privateKey.encodeToByteArray(),
                        token = key.token.encodeToByteArray(),
                        signature = key.signature.encodeToByteArray(),
                        primary = key.primary != 0,
                        flags = key.flags,
                    )
                },
            )
        }
    }

    /**
     * Another address's public keys.
     *
     * The same path answers the account's own keys when no address is named, so the address travels as a
     * query parameter — percent-encoded, because an address is not a path segment and must not be read as
     * one.
     */
    override suspend fun publicKeys(session: ProtonSession, email: String): ProtonPublicKeys {
        val path = "$KEYS?Email=${Paths.percentEncodeSegment(email)}"
        val response = decode(get(path, session), PublicKeysResponse.serializer(), KEYS)
        return ProtonPublicKeys(
            recipientType = ProtonRecipientType.of(response.recipientType),
            keys = response.keys.map { key -> key.publicKey.encodeToByteArray() },
        )
    }

    private suspend fun get(path: String, session: ProtonSession): String {
        val response = http.get("$baseUrl$path") {
            header("x-pm-uid", session.uid)
            header("Authorization", "Bearer ${session.accessToken}")
            header(PROTON_APP_VERSION_HEADER, identity.appVersion())
        }
        val text = response.bodyAsText()
        if (response.status.value !in 200..299) {
            throw ProtonAuthException(
                "$path failed: HTTP ${response.status.value}",
                ProtonAuthFailure.REJECTED,
            )
        }
        return text
    }

    private fun <T> decode(text: String, serializer: KSerializer<T>, path: String): T =
        try {
            json.decodeFromString(serializer, text)
        } catch (e: IllegalArgumentException) {
            throw ProtonAuthException(
                "$path answered with something other than JSON: ${e.message}",
                ProtonAuthFailure.MALFORMED_RESPONSE,
                e,
            )
        }

    @OptIn(ExperimentalEncodingApi::class)
    private fun decodeBase64(value: String, what: String): ByteArray =
        try {
            Base64.Default.decode(value)
        } catch (e: IllegalArgumentException) {
            throw ProtonAuthException(
                "$what carried a value that is not base64: ${e.message}",
                ProtonAuthFailure.MALFORMED_RESPONSE,
                e,
            )
        }

    @Serializable
    private class UserKeysResponse(@SerialName("Keys") val keys: List<UserKeyJson> = emptyList())

    @Serializable
    private class UserKeyJson(
        @SerialName("ID") val id: String,
        @SerialName("PrivateKey") val privateKey: String,
        @SerialName("Primary") val primary: Int = 0,
        @SerialName("Active") val active: Int = 0,
    )

    @Serializable
    private class KeySaltsResponse(
        @SerialName("KeySalts") val keySalts: List<KeySaltJson> = emptyList(),
    )

    @Serializable
    private class KeySaltJson(
        @SerialName("ID") val id: String,
        @SerialName("KeySalt") val keySalt: String? = null,
    )

    @Serializable
    private class AddressesResponse(
        @SerialName("Addresses") val addresses: List<AddressJson> = emptyList(),
    )

    @Serializable
    private class AddressJson(
        @SerialName("ID") val id: String,
        @SerialName("Email") val email: String = "",
        @SerialName("Order") val order: Int = 0,
        @SerialName("Status") val status: Int = 0,
        @SerialName("Keys") val keys: List<AddressKeyJson> = emptyList(),
    )

    @Serializable
    private class PublicKeysResponse(
        @SerialName("Keys") val keys: List<PublicKeyJson> = emptyList(),
        @SerialName("RecipientType") val recipientType: Int = 0,
    )

    @Serializable
    private class PublicKeyJson(
        @SerialName("Flags") val flags: Int = 0,
        @SerialName("PublicKey") val publicKey: String = "",
    )

    @Serializable
    private class AddressKeyJson(
        @SerialName("ID") val id: String,
        @SerialName("PrivateKey") val privateKey: String = "",
        @SerialName("Token") val token: String = "",
        @SerialName("Signature") val signature: String = "",
        @SerialName("Primary") val primary: Int = 0,
        @SerialName("Active") val active: Int = 0,
        @SerialName("Flags") val flags: Int = 0,
    )

    companion object {
        private const val KEYS = "/core/v4/keys"
        private const val KEY_SALTS = "/core/v4/keys/salts"
        private const val ADDRESSES = "/core/v4/addresses"
    }
}
