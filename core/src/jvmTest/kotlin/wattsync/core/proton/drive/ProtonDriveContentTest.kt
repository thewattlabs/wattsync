package wattsync.core.proton.drive

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import wattsync.core.proton.JniProtonContentCipher
import wattsync.core.proton.JniProtonKeyring
import wattsync.core.proton.MockProtonDriveServer
import wattsync.core.proton.ProtonContentKey
import wattsync.core.proton.ProtonExtendedAttributes
import wattsync.core.proton.ProtonIdentity
import wattsync.core.proton.ProtonKeyException
import wattsync.core.proton.ProtonSession
import wattsync.core.proton.ProtonSessionSource

/**
 * A download from the recorded server: the blocks are checked against both of the revision's own descriptions, decrypted
 * with the revision's content key, and refused wherever any of those disagree.
 *
 * The blocks are real ciphertext — `content-block.json` holds one produced by Proton's own `gopenpgp` in each packet
 * generation — because the point of this class is that a block which does not decrypt is an error rather than a file.
 */
class ProtonDriveContentTest {

    private lateinit var server: MockProtonDriveServer
    private lateinit var http: HttpClient
    private lateinit var ring: JniProtonKeyring

    private val identity = ProtonIdentity(semver = "0.1.0")
    private val cipher = JniProtonContentCipher()

    private val xattr = vector("xattr.json")
    private val block = vector("content-block.json")

    private fun vector(name: String) = Json.parseToJsonElement(
        File(System.getProperty("wattsync.projectRoot"), "crypto-core/tests/vectors/proton/$name")
            .readText(),
    ).jsonObject

    private fun text(value: JsonObject, vararg path: String): String {
        var node: JsonObject = value
        for (step in path.dropLast(1)) {
            node = node.getValue(step).jsonObject
        }
        return node.getValue(path.last()).jsonPrimitive.content
    }

    private fun Base64Decoded(name: String): ByteArray =
        Base64.getDecoder().decode(block.getValue(name).jsonPrimitive.content)

    /** What the recorded block decrypts to. */
    private fun plaintext(): ByteArray = Base64Decoded("plaintextBase64")

    /** The revision's content key, as the content-key packet of a real file would name it. */
    private fun contentKey(): ProtonContentKey = ProtonContentKey(
        algorithm = block.getValue("sessionKeyAlgorithm").jsonPrimitive.content,
        data = hex(block.getValue("sessionKeyHex").jsonPrimitive.content),
    )

    private fun hex(value: String): ByteArray = ByteArray(value.length / 2) { index ->
        value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }

    /** The block Proton's older clients write. */
    private fun blockV1(): ByteArray = Base64Decoded("encryptedBase64")

    /** The same plaintext in the AEAD packet generation the current Drive SDK asks for. */
    private fun blockV2(): ByteArray = Base64Decoded("aeadEncryptedBase64")

    @BeforeTest
    fun start() {
        server = MockProtonDriveServer()
        http = HttpClient(CIO)
        ring = JniProtonKeyring()
    }

    @AfterTest
    fun stop() {
        ring.close()
        http.close()
        server.close()
    }

    private fun transport(baseUrl: String = server.baseUrl) = ProtonDriveTransport(
        http = http,
        identity = identity,
        sessions = object : ProtonSessionSource {
            override suspend fun current(): ProtonSession = session

            override suspend fun refresh(expired: ProtonSession): ProtonSession? = session
        },
        baseUrl = baseUrl,
    )

    private val session = ProtonSession(
        userId = "user-1",
        uid = "uid-1",
        accessToken = "access-1",
        refreshToken = "refresh-1",
        scope = "drive",
    )

    /** The revision's XAttr as the file's own key unlocks it — the only description Proton could not have written. */
    private fun attributes(): ProtonExtendedAttributes {
        val signer = ring.unlock(
            text(xattr, "address", "lockedKey").encodeToByteArray(),
            text(xattr, "address", "passphrase").encodeToByteArray(),
        )
        val node = ring.unlock(
            text(xattr, "node", "lockedKey").encodeToByteArray(),
            text(xattr, "node", "passphrase").encodeToByteArray(),
        )
        return ring.decryptXattr(node, text(xattr, "matching", "encryptedXattr").encodeToByteArray(), signer)
    }

    /** One block describing [size] plaintext bytes, which is what an XAttr says about a file. */
    private fun describing(vararg sizes: Long): ProtonExtendedAttributes = ProtonExtendedAttributes(
        modificationTime = attributes().modificationTime,
        sizeBytes = sizes.sum(),
        blockSizes = sizes.toList(),
        digests = attributes().digests,
    )

    @Test
    fun theRecordingDecryptsToTheBytesItsBlockPromisesAndNothingElseIsFetched() = runTest {
        val one = serverServing(listOf(blockV1()))
        try {
            val read = ProtonDriveContent(transport(one.baseUrl), ring, cipher)
                .read("share-1", "report-link", "revision-1", contentKey(), describing(plaintext().size.toLong()))

            assertEquals(listOf(plaintext().size.toLong()), read.blockSizes)
            assertEquals(plaintext().size.toLong(), read.sizeBytes)
            assertEquals(plaintext().toList(), read.plaintext.toList())
            assertEquals(listOf(plaintext().toList()), read.blocks.map { it.toList() })
            assertEquals(
                listOf("/drive/shares/share-1/files/report-link/revisions/revision-1", "/drive/blocks/block-0"),
                one.requests.map { it.path },
                "the revision first, then its block — and nothing else",
            )
        } finally {
            one.close()
        }
    }

    @Test
    fun aBlockInTheAeadPacketGenerationDecryptsToTheSameBytes() = runTest {
        val one = serverServing(listOf(blockV2()))
        try {
            val read = ProtonDriveContent(transport(one.baseUrl), ring, cipher)
                .read("share-1", "report-link", "revision-1", contentKey(), describing(plaintext().size.toLong()))

            assertEquals(plaintext().toList(), read.plaintext.toList())
        } finally {
            one.close()
        }
    }

    @Test
    fun twoBlocksAreDecryptedInIndexOrderAndJoined() = runTest {
        val two = serverServing(listOf(blockV1(), blockV2()))
        try {
            val expected = describing(plaintext().size.toLong(), plaintext().size.toLong())

            val read = ProtonDriveContent(transport(two.baseUrl), ring, cipher)
                .read("share-1", "report-link", "revision-1", contentKey(), expected)

            assertEquals(2, read.blocks.size)
            assertEquals(plaintext().toList(), read.blocks[0].toList())
            assertEquals(plaintext().toList(), read.blocks[1].toList())
            assertEquals((plaintext() + plaintext()).toList(), read.plaintext.toList())
        } finally {
            two.close()
        }
    }

    @Test
    fun aBlockThatDoesNotHashToItsDigestIsRefusedRatherThanDecrypted() = runTest {
        server.corruptBlock = true

        val failure = assertFailsWith<ProtonDriveError.CorruptBlock> {
            ProtonDriveContent(transport(), ring, cipher)
                .read("share-1", "report-link", "revision-1", contentKey(), describing(plaintext().size.toLong()))
        }

        assertEquals(0, failure.index)
        assertTrue("digest" in failure.message.orEmpty(), "the refusal says what was checked: ${failure.message}")
    }

    @Test
    fun aBlockAnotherContentKeyEncryptedIsRefusedRatherThanReturnedAsGarbage() = runTest {
        val one = serverServing(listOf(blockV1()))
        try {
            val wrong = ProtonContentKey(algorithm = "aes256", data = ByteArray(32) { 0x5A })

            val failure = assertFailsWith<ProtonKeyException> {
                ProtonDriveContent(transport(one.baseUrl), ring, cipher)
                    .read("share-1", "report-link", "revision-1", wrong, describing(plaintext().size.toLong()))
            }

            assertTrue(
                "content key" in failure.message.orEmpty(),
                "the refusal names what did not match: ${failure.message}",
            )
        } finally {
            one.close()
        }
    }

    @Test
    fun aFileWhoseSizesDoNotAddUpIsRefusedBeforeABlockIsFetched() = runTest {
        val expected = ProtonExtendedAttributes(
            modificationTime = attributes().modificationTime,
            sizeBytes = 12,
            blockSizes = listOf(11),
            digests = attributes().digests,
        )

        assertFailsWith<ProtonDriveError.Malformed> {
            ProtonDriveContent(transport(), ring, cipher)
                .read("share-1", "report-link", "revision-1", contentKey(), expected)
        }

        assertTrue(
            server.requests.none { it.path.startsWith("/drive/blocks") },
            "a file that disagrees with itself is not downloaded to find out: ${server.requests.map { it.path }}",
        )
    }

    @Test
    fun aRevisionWithADifferentBlockCountIsRefused() = runTest {
        val expected = ProtonExtendedAttributes(
            modificationTime = attributes().modificationTime,
            sizeBytes = 16,
            blockSizes = listOf(11, 5),
            digests = attributes().digests,
        )

        val failure = assertFailsWith<ProtonDriveError.Malformed> {
            ProtonDriveContent(transport(), ring, cipher)
                .read("share-1", "report-link", "revision-1", contentKey(), expected)
        }

        assertTrue("2 blocks" in failure.message.orEmpty(), "the refusal names both counts: ${failure.message}")
    }

    @Test
    fun plaintextThatIsShorterThanTheXAttrPromisesIsRefusedRatherThanTrimmed() = runTest {
        val one = serverServing(listOf(blockV1()))
        try {
            val failure = assertFailsWith<ProtonDriveError.Malformed> {
                ProtonDriveContent(transport(one.baseUrl), ring, cipher)
                    .read(
                        "share-1",
                        "report-link",
                        "revision-1",
                        contentKey(),
                        describing(plaintext().size.toLong() + 1),
                    )
            }

            assertTrue(
                "declares" in failure.message.orEmpty(),
                "the refusal says what was promised: ${failure.message}",
            )
        } finally {
            one.close()
        }
    }

    @Test
    fun anEmptyFileIsNoBlocksRatherThanARefusal() = runTest {
        val empty = serverServing(emptyList())
        try {
            val expected = ProtonExtendedAttributes(
                modificationTime = attributes().modificationTime,
                sizeBytes = 0,
                blockSizes = emptyList(),
                digests = emptyMap(),
            )

            val read = ProtonDriveContent(transport(empty.baseUrl), ring, cipher)
                .read("share-1", "report-link", "revision-1", contentKey(), expected)

            assertTrue(read.blocks.isEmpty())
            assertEquals(0, read.plaintext.size)
            assertTrue(
                empty.requests.none { it.path.startsWith("/drive/blocks") },
                "an empty file has no block to fetch: ${empty.requests.map { it.path }}",
            )
        } finally {
            empty.close()
        }
    }

    /**
     * The recorded server again, serving a revision made of [blocks].
     *
     * Each block keeps the recorded block's own shape — a `BareURL`, a token, an encrypted signature — and gets a digest
     * computed over the bytes it will serve, which is what the client checks before it decrypts anything.
     */
    private fun serverServing(blocks: List<ByteArray>): MockProtonDriveServer {
        val loaded = MockProtonDriveServer.Fixtures.load()
        val revision = loaded.file.getValue("Revision").jsonObject
        val template = revision.getValue("Blocks").jsonArray.first().jsonObject
        val encoded = blocks.map { Base64.getEncoder().encodeToString(it) }
        val served = blocks.mapIndexed { index, bytes -> linkOf(template, index, bytes) }
        val file = JsonObject(
            loaded.file.toMutableMap().also { fields ->
                fields["Revision"] = JsonObject(
                    revision.toMutableMap().also { it["Blocks"] = JsonArray(served) },
                )
                fields["BlockContent"] = JsonObject(
                    encoded.mapIndexed { index, value -> index.toString() to JsonPrimitive(value) }.toMap(),
                )
            },
        )
        return MockProtonDriveServer(
            MockProtonDriveServer.Fixtures(loaded.shares, loaded.tree, file, loaded.events),
        )
    }

    private fun linkOf(template: JsonObject, index: Int, bytes: ByteArray): JsonObject = JsonObject(
        template.toMutableMap().also { fields ->
            fields["Index"] = JsonPrimitive(index)
            fields["BareURL"] = JsonPrimitive("/api/drive/blocks/block-$index")
            fields["Token"] = JsonPrimitive("block-token-$index")
            fields["Hash"] = JsonPrimitive(
                Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)),
            )
        },
    )
}
