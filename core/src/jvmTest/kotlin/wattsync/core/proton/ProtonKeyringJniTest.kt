package wattsync.core.proton

import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * The keyring as the app reaches it: a whole tree unlocked through handles, with no key material crossing the boundary
 * in either direction.
 */
class ProtonKeyringJniTest {
    private val tree = vector("drive-tree")
    private val name = vector("name")
    private val contentKey = vector("content-key")
    private val xattr = vector("xattr")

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

    private fun ProtonKeyring.unlockAddress(vector: JsonObject): ProtonKeyHandle = unlock(
        vector.text("address", "lockedKey").encodeToByteArray(),
        vector.text("address", "passphrase").encodeToByteArray(),
    )

    /**
     * One folder of the recorded tree, by its position in it: the root first, the folder below it second.
     *
     * A move needs two folders and the tree is the one fixture with two, so the test unlocks them the way the tree says
     * to — with the passphrase each carries — rather than going through the parent chain the walk covers elsewhere.
     */
    private fun ProtonKeyring.unlockFolder(index: Int): ProtonKeyHandle {
        val node = tree.getValue("nodes").jsonArray[index].jsonObject
        return unlock(
            node.text("nodeKey").encodeToByteArray(),
            node.text("passphrase").encodeToByteArray(),
        )
    }

    @Test
    fun aTreeWalksThroughHandlesFromTheAddressKeyDown() {
        JniProtonKeyring().use { ring ->
            val address = ring.unlockAddress(tree)
            val share = ring.unlockChild(
                address,
                tree.text("share", "lockedKey").encodeToByteArray(),
                tree.text("share", "encryptedPassphrase").encodeToByteArray(),
                tree.text("share", "passphraseSignature").encodeToByteArray(),
                address,
            )
            assertEquals(tree.text("share", "fingerprintHex"), ring.fingerprint(share))

            val root = tree.getValue("nodes").jsonArray.first().jsonObject
            val node = ring.unlockChild(
                share,
                root.text("nodeKey").encodeToByteArray(),
                root.text("nodePassphrase").encodeToByteArray(),
                root.text("nodePassphraseSignature").encodeToByteArray(),
                address,
            )

            assertEquals(root.text("fingerprintHex"), ring.fingerprint(node))
            assertEquals(3, ring.handleCount)
            assertEquals(root.text("name"), ring.decryptName(share, root.text("nameEncrypted").encodeToByteArray(), address))
        }
    }

    @Test
    fun aNameDecryptsThroughItsParentsHandle() {
        JniProtonKeyring().use { ring ->
            val signer = ring.unlockAddress(name)
            val parent = ring.unlock(
                name.text("parent", "lockedKey").encodeToByteArray(),
                name.text("parent", "passphrase").encodeToByteArray(),
            )

            for (case in name.getValue("cases").jsonArray) {
                assertEquals(
                    case.jsonObject.text("plaintext"),
                    ring.decryptName(
                        parent,
                        case.jsonObject.text("encryptedName").encodeToByteArray(),
                        signer,
                    ),
                )
            }
        }
    }

    @Test
    fun aContentKeyAndItsAttributesComeBackThroughHandles() {
        JniProtonKeyring().use { ring ->
            val node = ring.unlock(
                contentKey.text("node", "lockedKey").encodeToByteArray(),
                contentKey.text("node", "passphrase").encodeToByteArray(),
            )
            val unwrapped = ring.unwrapContentKey(node, contentKey.text("contentKeyPacket"))

            assertEquals(contentKey.text("sessionKeyAlgorithm"), unwrapped.algorithm)
            assertEquals(
                contentKey.text("sessionKeyHex"),
                unwrapped.data.joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') },
            )
        }

        JniProtonKeyring().use { ring ->
            val signer = ring.unlockAddress(xattr)
            val node = ring.unlock(
                xattr.text("node", "lockedKey").encodeToByteArray(),
                xattr.text("node", "passphrase").encodeToByteArray(),
            )
            val attributes = ring.decryptXattr(
                node,
                xattr.text("matching", "encryptedXattr").encodeToByteArray(),
                signer,
            )

            assertEquals(xattr.getValue("matching").jsonObject.getValue("sizeBytes").jsonPrimitive.long, attributes.sizeBytes)
            assertEquals(xattr.text("matching", "modificationTime"), attributes.modificationTime)
        }
    }

    @Test
    fun aClosedHandleIsRefusedRatherThanNamingAnotherKey() {
        JniProtonKeyring().use { ring ->
            val signer = ring.unlockAddress(name)
            val parent = ring.unlock(
                name.text("parent", "lockedKey").encodeToByteArray(),
                name.text("parent", "passphrase").encodeToByteArray(),
            )
            assertTrue(ring.close(signer), "closing a known handle answers true")
            assertFalse(ring.close(signer), "closing it again has nothing to wipe")
            assertEquals(1, ring.handleCount)

            val failure = assertFailsWith<ProtonKeyException> {
                ring.decryptName(
                    parent,
                    name.getValue("cases").jsonArray.first().jsonObject.text("encryptedName").encodeToByteArray(),
                    signer,
                )
            }
            assertTrue(
                failure.message.orEmpty().contains("no key is held under handle"),
                "the refusal must name the handle: ${failure.message}",
            )

            val fresh = ring.unlockAddress(name)
            assertNotEquals(signer.value, fresh.value, "a handle must never name a second key")
        }
    }

    @Test
    fun aKeyringThatWasClosedRefusesEveryCall() {
        val ring = JniProtonKeyring()
        ring.unlockAddress(name)
        ring.close()

        assertFailsWith<ProtonKeyException> {
            ring.unlock(
                name.text("parent", "lockedKey").encodeToByteArray(),
                name.text("parent", "passphrase").encodeToByteArray(),
            )
        }
        ring.close()
    }

    @Test
    fun aBlockDigestIsAnsweredByTheLibraryAndNeedsNoKey() {
        val file = Json.parseToJsonElement(
            File(
                System.getProperty("wattsync.projectRoot"),
                "crypto-core/tests/vectors/proton/drive/file.json",
            ).readText(),
        ).jsonObject
        val block = file.getValue("Revision").jsonObject.getValue("Blocks").jsonArray.first().jsonObject
        val bytes = Base64.getDecoder().decode(
            file.getValue("BlockContent").jsonObject.getValue("0").jsonPrimitive.content,
        )

        JniProtonKeyring().use { ring ->
            assertTrue(
                ring.verifyBlock(block.getValue("Hash").jsonPrimitive.content, bytes),
                "the recorded block must match the digest its revision declares",
            )
            assertFalse(
                ring.verifyBlock(block.getValue("Hash").jsonPrimitive.content, bytes.reversedArray()),
                "a block that arrived differently must not verify",
            )
            assertFalse(
                ring.verifyBlock("not base64 at all!", bytes),
                "a digest that is not base64 is a refusal, not an exception to catch",
            )
        }
    }

    @Test
    fun aRevisionsManifestVerifiesOverTheDigestsItDeclares() {
        val file = vector("drive/file")
        val revision = file.getValue("Revision").jsonObject
        val digests = revision.getValue("Blocks").jsonArray.map { block ->
            block.jsonObject.getValue("Hash").jsonPrimitive.content
        }

        JniProtonKeyring().use { ring ->
            val signer = ring.unlockAddress(tree)
            val shareKey = ring.unlockChild(
                signer,
                tree.text("share", "lockedKey").encodeToByteArray(),
                tree.text("share", "encryptedPassphrase").encodeToByteArray(),
                tree.text("share", "passphraseSignature").encodeToByteArray(),
                signer,
            )

            ring.verifyManifest(
                signer,
                digests,
                revision.text("ManifestSignature").encodeToByteArray(),
            )
            assertEquals(2, ring.handleCount, "verifying a manifest needs the address key and nothing else")

            assertFailsWith<ProtonKeyException> {
                ring.verifyManifest(
                    shareKey,
                    digests,
                    revision.text("ManifestSignature").encodeToByteArray(),
                )
            }

            assertFailsWith<ProtonKeyException> {
                ring.verifyManifest(
                    signer,
                    digests + digests,
                    revision.text("ManifestSignature").encodeToByteArray(),
                )
            }

            assertFailsWith<ProtonKeyException> {
                ring.verifyManifest(signer, listOf("not base64 at all!"), revision.text("ManifestSignature").encodeToByteArray())
            }
        }
    }

    @Test
    fun attributesThisTreeSealsAreAttributesThisTreeReads() {
        JniProtonKeyring().use { ring ->
            val address = ring.unlockAddress(xattr)
            val node = ring.unlock(
                xattr.text("node", "lockedKey").encodeToByteArray(),
                xattr.text("node", "passphrase").encodeToByteArray(),
            )
            val written = ProtonExtendedAttributes(
                modificationTime = "2026-01-02T03:04:05.000Z",
                sizeBytes = 11,
                blockSizes = listOf(11),
                digests = mapOf("SHA1" to "2aae6c35c94fcfb415dbe95f408b9ce91ee846ed"),
            )

            val armor = ring.encryptXattr(node, address, written)
            assertTrue(
                armor.decodeToString().startsWith("-----BEGIN PGP MESSAGE-----"),
                "a revision carries an armored message, not a detached signature beside it",
            )

            val read = ring.decryptXattr(node, armor, address)
            assertEquals(written.modificationTime, read.modificationTime)
            assertEquals(written.sizeBytes, read.sizeBytes)
            assertEquals(written.blockSizes, read.blockSizes)
            assertEquals(written.digests, read.digests)

            val another = ring.unlockAddress(vector("name"))
            assertFailsWith<ProtonKeyException> {
                ring.decryptXattr(node, armor, another)
            }
        }
    }

    @Test
    fun aManifestThisTreeSignsIsOneItVerifies() {
        val file = vector("drive/file")
        val revision = file.getValue("Revision").jsonObject
        val digests = revision.getValue("Blocks").jsonArray.map { block ->
            block.jsonObject.getValue("Hash").jsonPrimitive.content
        }

        JniProtonKeyring().use { ring ->
            val signer = ring.unlockAddress(tree)

            val signature = ring.signManifest(signer, digests)
            val armor = signature.decodeToString()

            assertTrue(
                armor.startsWith("-----BEGIN PGP SIGNATURE-----"),
                "a revision carries armor, and that is what a commit body holds: $armor",
            )
            ring.verifyManifest(signer, digests, signature)

            assertFailsWith<ProtonKeyException> {
                ring.verifyManifest(signer, digests.dropLast(1), signature)
            }

            val shareKey = ring.unlockChild(
                signer,
                tree.text("share", "lockedKey").encodeToByteArray(),
                tree.text("share", "encryptedPassphrase").encodeToByteArray(),
                tree.text("share", "passphraseSignature").encodeToByteArray(),
                signer,
            )
            assertFailsWith<ProtonKeyException> {
                ring.verifyManifest(shareKey, digests, signature)
            }
            assertEquals(
                2,
                ring.handleCount,
                "the same two keys as before: signing unlocks nothing new",
            )
        }
    }

    @Test
    fun aNodeCreatedThroughHandlesIsOneTheFolderItWasCreatedInUnlocks() {
        JniProtonKeyring().use { ring ->
            val signer = ring.unlockAddress(name)
            val folder = ring.unlock(
                name.text("parent", "lockedKey").encodeToByteArray(),
                name.text("parent", "passphrase").encodeToByteArray(),
            )

            val node = ring.newNode(folder, signer, "wattsync-report.txt")

            assertTrue(
                node.encryptedName.startsWith("-----BEGIN PGP MESSAGE-----"),
                "a name is a message encrypted to the folder: ${node.encryptedName}",
            )
            assertTrue(
                node.nodeKey.startsWith("-----BEGIN PGP PRIVATE KEY BLOCK-----"),
                "a node key is armor the service stores: ${node.nodeKey}",
            )
            assertEquals(
                2,
                ring.handleCount,
                "creating a node adds nothing to the ring: its key is sent, not held",
            )

            ring.unlockChild(
                folder,
                node.nodeKey.encodeToByteArray(),
                node.nodePassphrase.encodeToByteArray(),
                node.nodePassphraseSignature.encodeToByteArray(),
                signer,
            )

            assertEquals(
                "wattsync-report.txt",
                ring.decryptName(folder, node.encryptedName.encodeToByteArray(), signer),
                "the name the upload sent is the name the download reads back",
            )
        }
    }

    @Test
    fun aMoveThroughHandlesReEncryptsTheNameAndPassphraseWithoutHandingEitherOut() {
        JniProtonKeyring().use { ring ->
            val address = ring.unlockAddress(name)
            val root = ring.unlockFolder(0)
            val photos = ring.unlockFolder(1)
            val created = ring.newNode(photos, address, "moving.txt")

            val moved = ring.moveNode(
                oldParent = photos,
                newParent = root,
                signer = address,
                encryptedPassphrase = created.nodePassphrase.encodeToByteArray(),
                passphraseSignature = created.nodePassphraseSignature.encodeToByteArray(),
                name = "renamed.txt",
            )

            assertEquals(
                "renamed.txt",
                ring.decryptName(root, moved.encryptedName.encodeToByteArray(), address),
                "the folder the node moved into reads the name it was given",
            )
            assertFailsWith<ProtonKeyException> {
                ring.decryptName(photos, moved.encryptedName.encodeToByteArray(), address)
            }
            val node = ring.unlockChild(
                root,
                created.nodeKey.encodeToByteArray(),
                moved.nodePassphrase.encodeToByteArray(),
                created.nodePassphraseSignature.encodeToByteArray(),
                address,
            )
            assertTrue(
                ring.fingerprint(node).isNotEmpty(),
                "the node opens through the folder it moved into, with the signature the link already carries",
            )
            assertEquals(
                4,
                ring.handleCount,
                "a move unlocks nothing new: the passphrase it had to open never reaches this side",
            )
        }
    }

    @Test
    fun aFileCreatedThroughHandlesCarriesTheContentKeyItsBlocksAreEncryptedWith() {
        JniProtonKeyring().use { ring ->
            val signer = ring.unlockAddress(name)
            val folder = ring.unlock(
                name.text("parent", "lockedKey").encodeToByteArray(),
                name.text("parent", "passphrase").encodeToByteArray(),
            )

            val file = ring.newFile(folder, signer, "wattsync-report.txt")

            assertEquals(
                "aes256",
                file.contentKey.algorithm,
                "the blocks of a revision are encrypted in the generation every client reads",
            )
            assertEquals(
                32,
                file.contentKey.data.size,
                "an AES-256 content key is 32 bytes",
            )
            assertTrue(
                file.contentKeyPacketSignature.startsWith("-----BEGIN PGP SIGNATURE-----"),
                "a content-key signature travels as armor: ${file.contentKeyPacketSignature}",
            )

            val node = ring.unlockChild(
                folder,
                file.identity.nodeKey.encodeToByteArray(),
                file.identity.nodePassphrase.encodeToByteArray(),
                file.identity.nodePassphraseSignature.encodeToByteArray(),
                signer,
            )
            val unwrapped = ring.unwrapContentKey(node, file.contentKeyPacket)

            assertEquals(
                file.contentKey.algorithm,
                unwrapped.algorithm,
                "a download that unwraps the packet must find the same cipher",
            )
            assertEquals(
                file.contentKey.data.toList(),
                unwrapped.data.toList(),
                "a download that unwraps the packet must find the key the blocks were encrypted with",
            )
        }
    }

    @Test
    fun aFolderCreatedThroughHandlesCarriesItsOwnHashKey() {
        JniProtonKeyring().use { ring ->
            val signer = ring.unlockAddress(name)
            val folder = ring.unlock(
                name.text("parent", "lockedKey").encodeToByteArray(),
                name.text("parent", "passphrase").encodeToByteArray(),
            )

            val created = ring.newFolder(folder, signer, "a-subfolder")

            assertTrue(
                created.hashKey.startsWith("-----BEGIN PGP MESSAGE-----"),
                "a folder's hash key travels as a message its own key encrypts: ${created.hashKey}",
            )
            assertNotEquals(
                created.identity.encryptedName,
                created.hashKey,
                "the name and the hash key are two different messages",
            )
            assertEquals(2, ring.handleCount, "creating a folder adds nothing to the ring")
        }
    }

    @Test
    fun noKeyringCallAnswersPrivateKeyMaterial() {
        val bytes = ProtonKeyring::class.java.methods
            .filter { it.returnType == ByteArray::class.java }
            .map { it.name }
            .toSet()

        assertEquals(
            setOf("publicKeyArmor", "signManifest", "encryptXattr", "blockSignature", "verificationToken"),
            bytes,
            "a keyring answers five kinds of bytes and none of them is a key: the public half of one it holds, a " +
                "signature it made with one (a revision's manifest, and a block's), a message it sealed to one, and " +
                "the token a block place carries, which is XORed out of a content key packet rather than out of a key " +
                "the ring holds. Every other call names a handle",
        )
    }
}
