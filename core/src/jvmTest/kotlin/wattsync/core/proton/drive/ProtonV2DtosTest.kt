package wattsync.core.proton.drive

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The v2 request bodies, pinned as the field names the service reads.
 *
 * These are transcribed from the reference clients — `client/js/src/internal/upload/apiService.ts` and the C# client's
 * `RevisionWriter` — rather than from our own legacy DTOs, so a field that differs between the two generations is a
 * thing this test can see.
 */
class ProtonV2DtosTest {
    private val json = Json { encodeDefaults = false }

    private fun draftFile(clientUid: String? = "a-client", size: Long? = 4_194_304) =
        ProtonCreateFileDraftDto(
            parentLinkId = "parent",
            encryptedName = "-----BEGIN PGP MESSAGE-----name",
            nameHash = "hash",
            mimeType = "application/octet-stream",
            nodeKey = "-----BEGIN PGP MESSAGE-----key",
            nodePassphrase = "-----BEGIN PGP MESSAGE-----passphrase",
            nodePassphraseSignature = "-----BEGIN PGP SIGNATURE-----passphrase",
            contentKeyPacket = "cGFja2V0",
            clientUid = clientUid,
            intendedUploadSize = size,
        )

    @Test
    fun aDraftFileCarriesTheFieldsOfBothGenerations() {
        val encoded = json.parseToJsonElement(
            json.encodeToString(ProtonCreateFileDraftDto.serializer(), draftFile()),
        ).jsonObject

        assertEquals(
            setOf(
                "ParentLinkID",
                "Name",
                "Hash",
                "MIMEType",
                "NodeKey",
                "NodePassphrase",
                "NodePassphraseSignature",
                "ContentKeyPacket",
                "ClientUID",
                "IntendedUploadSize",
            ),
            encoded.keys,
        )
        assertEquals("a-client", encoded.getValue("ClientUID").jsonPrimitive.content)
        assertEquals("4194304", encoded.getValue("IntendedUploadSize").jsonPrimitive.content)
    }

    @Test
    fun aDraftFileWithoutADraftIdentitySaysNothingAboutEither() {
        val encoded = json.parseToJsonElement(
            json.encodeToString(ProtonCreateFileDraftDto.serializer(), draftFile(clientUid = null, size = null)),
        ).jsonObject

        assertEquals(
            setOf(
                "ParentLinkID",
                "Name",
                "Hash",
                "MIMEType",
                "NodeKey",
                "NodePassphrase",
                "NodePassphraseSignature",
                "ContentKeyPacket",
            ),
            encoded.keys,
            "a client that has no draft id, or no size it trusts, declares neither",
        )
    }

    @Test
    fun aDraftRevisionNamesTheRevisionItSucceeds() {
        val encoded = json.parseToJsonElement(
            json.encodeToString(
                ProtonCreateRevisionDraftDto.serializer(),
                ProtonCreateRevisionDraftDto(currentRevisionId = "current", clientUid = "a-client"),
            ),
        ).jsonObject

        assertEquals(setOf("CurrentRevisionID", "ClientUID"), encoded.keys)
        assertEquals("current", encoded.getValue("CurrentRevisionID").jsonPrimitive.content)
    }

    @Test
    fun aPlaceRequestCarriesABlocksSignatureAndTokenBesideItsIndex() {
        val encoded = json.parseToJsonElement(
            json.encodeToString(
                ProtonBlockPlaceRequestDto.serializer(),
                ProtonBlockPlaceRequestDto(
                    volumeId = "volume",
                    linkId = "link",
                    revisionId = "revision",
                    addressId = "address",
                    blocks = listOf(
                        ProtonBlockPlaceDto(
                            index = 1,
                            armoredSignature = "-----BEGIN PGP MESSAGE-----signature",
                            verifier = ProtonBlockVerifierDto("dG9rZW4="),
                        ),
                        ProtonBlockPlaceDto(index = 2),
                    ),
                ),
            ),
        ).jsonObject

        assertEquals(
            setOf("VolumeID", "LinkID", "RevisionID", "AddressID", "BlockList"),
            encoded.keys,
        )
        val blocks = encoded.getValue("BlockList").let { json.parseToJsonElement(it.toString()) }
            .let { element -> (element as kotlinx.serialization.json.JsonArray).map { it.jsonObject } }

        assertEquals(setOf("Index", "EncSignature", "Verifier"), blocks.first().keys)
        assertEquals(
            setOf("Token"),
            blocks.first().getValue("Verifier").jsonObject.keys,
            "a verifier is a token, not a key",
        )
        assertEquals(
            setOf("Index"),
            blocks.last().keys,
            "a block whose signature was not calculated declares only where it goes",
        )
    }

    @Test
    fun aCommitDeclaresWhetherTheChecksumWasVerified() {
        val encoded = json.parseToJsonElement(
            json.encodeToString(
                ProtonCommitDraftDto.serializer(),
                ProtonCommitDraftDto(
                    manifestSignature = "-----BEGIN PGP SIGNATURE-----manifest",
                    encryptedXattr = "-----BEGIN PGP MESSAGE-----xattr",
                    signatureAddress = "an-address",
                    checksumVerified = true,
                ),
            ),
        ).jsonObject

        assertEquals(
            setOf("ManifestSignature", "XAttr", "SignatureAddress", "ChecksumVerified"),
            encoded.keys,
        )
        assertEquals("true", encoded.getValue("ChecksumVerified").jsonPrimitive.content)
    }

    @Test
    fun aVerificationAnswerDecodesTheCodeAndTheDraftKeyPacket() {
        val answer = json.decodeFromString(
            ProtonVerificationDto.serializer(),
            """{"VerificationCode":"Y29kZQ==","ContentKeyPacket":"cGFja2V0"}""",
        )

        assertEquals("Y29kZQ==", answer.verificationCode)
        assertEquals("cGFja2V0", answer.contentKeyPacket)
    }
}
