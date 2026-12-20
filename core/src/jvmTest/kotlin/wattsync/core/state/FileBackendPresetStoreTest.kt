package wattsync.core.state

import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import wattsync.core.model.BackendPreset
import wattsync.core.model.BackendType
import wattsync.core.model.SftpAuthMode

class FileBackendPresetStoreTest {

    private lateinit var dir: File
    private lateinit var store: FileBackendPresetStore

    @BeforeTest
    fun setup() {
        dir = Files.createTempDirectory("wattsync-presets-test").toFile()
        store = FileBackendPresetStore(File(dir, "nested/backend-presets.json"))
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun preset(
        id: String,
        name: String = id,
        authMode: SftpAuthMode = SftpAuthMode.PASSWORD,
    ) = BackendPreset(
        id = id,
        name = name,
        type = BackendType.SFTP,
        location = "sftp.example.test",
        rootPath = "/data",
        username = "user",
        port = 2222,
        hostKeyFingerprint = "0123456789abcdef".repeat(4),
        authMode = authMode,
        createdAtEpochMillis = 1_700_000_000_000,
    )

    @Test
    fun putAndReadBackEveryField() = runTest {
        store.put(preset("preset-1", name = "Server", authMode = SftpAuthMode.PRIVATE_KEY))

        val reloaded = FileBackendPresetStore(File(dir, "nested/backend-presets.json")).all()

        assertEquals(1, reloaded.size)
        val stored = reloaded.single()
        assertEquals("Server", stored.name)
        assertEquals(BackendType.SFTP, stored.type)
        assertEquals("sftp.example.test", stored.location)
        assertEquals("/data", stored.rootPath)
        assertEquals("user", stored.username)
        assertEquals(2222, stored.port)
        assertEquals("0123456789abcdef".repeat(4), stored.hostKeyFingerprint)
        assertEquals(SftpAuthMode.PRIVATE_KEY, stored.authMode)
        assertEquals(1_700_000_000_000, stored.createdAtEpochMillis)
    }

    @Test
    fun putReplacesThePresetWithTheSameId() = runTest {
        store.put(preset("preset-1", name = "old"))
        store.put(preset("preset-1", name = "new"))

        assertEquals(listOf("new"), store.all().map { it.name })
    }

    @Test
    fun removeLeavesTheOtherPresetsAlone() = runTest {
        store.put(preset("preset-1", name = "one"))
        store.put(preset("preset-2", name = "two"))

        store.remove("preset-1")

        assertEquals(listOf("two"), store.all().map { it.name })
        assertEquals(
            listOf("two"),
            FileBackendPresetStore(File(dir, "nested/backend-presets.json")).all().map { it.name },
        )
    }

    @Test
    fun presetsAreListedByName() = runTest {
        store.put(preset("c", name = "charlie"))
        store.put(preset("a", name = "alpha"))
        store.put(preset("b", name = "Bravo"))

        assertEquals(listOf("alpha", "Bravo", "charlie"), store.all().map { it.name })
    }

    @Test
    fun aCorruptFileYieldsNoPresetsInsteadOfFailing() = runTest {
        val file = File(dir, "nested/backend-presets.json")
        file.parentFile?.mkdirs()
        file.writeText("{not json")

        assertEquals(emptyList(), store.all())
    }

    @Test
    fun aPresetFromAnOlderFileWithoutNewFieldsStillLoads() = runTest {
        val file = File(dir, "nested/backend-presets.json")
        file.parentFile?.mkdirs()
        file.writeText(
            """{"presets":[{"id":"p1","name":"legacy","type":"WEBDAV",""" +
                """"location":"https://dav.example.test","createdAtEpochMillis":1}]}""",
        )

        val loaded = store.all().single()

        assertEquals("legacy", loaded.name)
        assertEquals(SftpAuthMode.PASSWORD, loaded.authMode)
        assertEquals(22, loaded.port)
    }

    @Test
    fun savingLeavesNoTemporaryFileBehind() = runTest {
        store.put(preset("preset-1"))
        store.remove("preset-1")

        val leftovers = dir.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.toList()

        assertTrue(leftovers.isEmpty(), "temporary files left behind: $leftovers")
    }

    @Test
    fun inMemoryStoreHasTheSameSemantics() = runTest {
        val memory = InMemoryBackendPresetStore()
        memory.put(preset("preset-1", name = "one"))
        memory.put(preset("preset-2", name = "two"))
        memory.put(preset("preset-1", name = "one again"))

        assertEquals(listOf("one again", "two"), memory.all().map { it.name })

        memory.remove("preset-1")

        assertEquals(listOf("two"), memory.all().map { it.name })
    }
}
