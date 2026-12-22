package wattsync.core.proton

import java.io.File
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * The key hierarchy below an address key as the app reaches it: through the native library, against vectors Proton's
 * own `gopenpgp` produced for `driveKeys.ts`'s shapes.
 */
class ProtonNodeKeysJniTest {
    private val keys = JniProtonNodeKeys()

    private val nameVector = vector("name")
    private val xattrVector = vector("xattr")
    private val contentKeyVector = vector("content-key")
    private val treeVector = vector("drive-tree")

    private fun vector(name: String) = Json.parseToJsonElement(
        File(
            System.getProperty("wattsync.projectRoot"),
            "crypto-core/tests/vectors/proton/$name.json",
        ).readText(),
    ).jsonObject

    private fun JsonObject.text(vararg path: String): String {
        var node: JsonObject = this
        for (step in path.dropLast(1)) {
            node = node.getValue(step).jsonObject
        }
        return node.getValue(path.last()).jsonPrimitive.content
    }

    private fun signerOf(vector: JsonObject): ByteArray =
        keys.publicKeyArmor(
            vector.text("address", "lockedKey").encodeToByteArray(),
            vector.text("address", "passphrase").encodeToByteArray(),
        )

    private fun parentLockedOf(vector: JsonObject): ByteArray =
        vector.text("parent", "lockedKey").encodeToByteArray()

    private fun parentPassphraseOf(vector: JsonObject): ByteArray =
        vector.text("parent", "passphrase").encodeToByteArray()

    @Test
    fun aNodeKeyUnlocksThroughThePassphraseTheLevelAboveItSigns() {
        val signer = signerOf(treeVector)

        val share = keys.unlockChildKey(
            treeVector.text("share", "lockedKey").encodeToByteArray(),
            treeVector.text("share", "encryptedPassphrase").encodeToByteArray(),
            treeVector.text("share", "passphraseSignature").encodeToByteArray(),
            treeVector.text("address", "lockedKey").encodeToByteArray(),
            treeVector.text("address", "passphrase").encodeToByteArray(),
            signer,
        )
        assertEquals(treeVector.text("share", "fingerprintHex"), share)

        val root = treeVector.getValue("nodes").jsonArray.first().jsonObject
        val node = keys.unlockChildKey(
            root.text("nodeKey").encodeToByteArray(),
            root.text("nodePassphrase").encodeToByteArray(),
            root.text("nodePassphraseSignature").encodeToByteArray(),
            treeVector.text("share", "lockedKey").encodeToByteArray(),
            treeVector.text("share", "passphrase").encodeToByteArray(),
            signer,
        )

        assertEquals(root.text("fingerprintHex"), node)
    }

    @Test
    fun aNameDecryptsToThePlaintextTheReferenceReports() {
        val parentLocked = parentLockedOf(nameVector)
        val parentPassphrase = parentPassphraseOf(nameVector)
        val signer = signerOf(nameVector)

        for (case in nameVector.getValue("cases").jsonArray) {
            assertEquals(
                case.jsonObject.text("plaintext"),
                keys.decryptName(
                    case.jsonObject.text("encryptedName").encodeToByteArray(),
                    parentLocked,
                    parentPassphrase,
                    signer,
                ),
            )
        }
    }

    @Test
    fun aNameSignedByAnotherKeyIsRefused() {
        val parentLocked = parentLockedOf(nameVector)
        val parentPassphrase = parentPassphraseOf(nameVector)
        val case = nameVector.getValue("cases").jsonArray.first().jsonObject

        assertFailsWith<ProtonKeyException> {
            keys.decryptName(
                case.text("encryptedName").encodeToByteArray(),
                parentLocked,
                parentPassphrase,
                signerOf(xattrVector),
            )
        }
    }

    @Test
    fun aLookupHashMatchesTheIndexTheReferenceReports() {
        val hashKey = Base64.decode(nameVector.text("hashKeyBase64"))

        for (case in nameVector.getValue("cases").jsonArray) {
            assertEquals(
                case.jsonObject.text("lookupHashHex"),
                keys.lookupHash(case.jsonObject.text("plaintext"), hashKey),
            )
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun aContentKeyUnwrapsToTheSessionKeyAndCipherTheReferenceReports() {
        val contentKey = keys.unwrapContentKey(
            contentKeyVector.text("contentKeyPacket"),
            contentKeyVector.text("node", "lockedKey").encodeToByteArray(),
            contentKeyVector.text("node", "passphrase").encodeToByteArray(),
        )

        assertEquals(contentKeyVector.text("sessionKeyAlgorithm"), contentKey.algorithm)
        assertEquals(
            contentKeyVector.text("sessionKeyHex"),
            contentKey.data.joinToString("") { byte -> hex(byte) },
        )
    }

    @Test
    fun aContentKeyPacketIsRefusedForANodeKeyItWasNotEncryptedTo() {
        assertFailsWith<ProtonKeyException> {
            keys.unwrapContentKey(
                contentKeyVector.text("contentKeyPacket"),
                nameVector.text("parent", "lockedKey").encodeToByteArray(),
                nameVector.text("parent", "passphrase").encodeToByteArray(),
            )
        }
    }

    @Test
    fun extendedAttributesDecryptToTheSizesAndDigestsTheyCarry() {
        val attributes = attributesOf("matching")
        val expected = xattrVector.getValue("matching").jsonObject

        assertEquals(expected.text("modificationTime"), attributes.modificationTime)
        assertEquals(expected.getValue("sizeBytes").jsonPrimitive.long, attributes.sizeBytes)
        assertEquals(
            expected.getValue("blockSizes").jsonArray.map { it.jsonPrimitive.long },
            attributes.blockSizes,
        )
        assertEquals(
            expected.getValue("digests").jsonObject.mapValues { it.value.jsonPrimitive.content },
            attributes.digests,
        )
    }

    @Test
    fun attributesThatDisagreeWithTheBlocksAreStillRead() {
        val attributes = attributesOf("mismatching")

        assertEquals(12, attributes.sizeBytes)
        assertNotEquals(
            attributesOf("matching").digests.getValue("SHA1"),
            attributes.digests.getValue("SHA1"),
            "the fixture's mismatching case must actually differ",
        )
    }

    @Test
    fun attributesSignedByAnotherKeyAreRefused() {
        assertFailsWith<ProtonKeyException> {
            keys.decryptXattr(
                xattrVector.text("matching", "encryptedXattr").encodeToByteArray(),
                xattrVector.text("node", "lockedKey").encodeToByteArray(),
                xattrVector.text("node", "passphrase").encodeToByteArray(),
                signerOf(nameVector),
            )
        }
    }

    private fun attributesOf(which: String): ProtonExtendedAttributes = keys.decryptXattr(
        xattrVector.text(which, "encryptedXattr").encodeToByteArray(),
        xattrVector.text("node", "lockedKey").encodeToByteArray(),
        xattrVector.text("node", "passphrase").encodeToByteArray(),
        signerOf(xattrVector),
    )

    private fun hex(byte: Byte): String = (byte.toInt() and 0xff).toString(16).padStart(2, '0')
}
