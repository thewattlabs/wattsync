package wattsync.core.log

import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DebugLogTest {

    private lateinit var dir: File
    private lateinit var file: File

    @BeforeTest
    fun setup() {
        dir = Files.createTempDirectory("wattsync-debug-log-test").toFile()
        file = File(dir, "debug/debug-log.jsonl")
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun writesAndReadsBack() = runTest {
        val log = FileDebugLog(file)

        log.info("Sync", "copied 3 files")
        log.error("Sync", "copy of a.txt failed", IllegalStateException("socket closed"))

        val entries = log.entries()
        assertEquals(2, entries.size)
        assertEquals(DebugLevel.INFO, entries[0].level)
        assertEquals("copied 3 files", entries[0].message)
        assertEquals("IllegalStateException: socket closed", entries[1].throwable)
    }

    @Test
    fun filtersByLevelAndKeepsTheNewest() = runTest {
        val log = FileDebugLog(file)
        log.debug("T", "one")
        log.info("T", "two")
        log.warn("T", "three")
        log.error("T", "four")

        assertEquals(listOf("three", "four"), log.entries(DebugLevel.WARN).map { it.message })
        assertEquals(listOf("three", "four"), log.entries(limit = 2).map { it.message })
    }

    @Test
    fun aCredentialNeverReachesTheFile() = runTest {
        val log = FileDebugLog(file)

        log.warn("Http", "request failed with password=hunter2 for https://dav.example.test")
        log.warn("Http", "header Authorization: Bearer abcdef1234567890")

        val text = file.readText()
        assertFalse(text.contains("hunter2"), text)
        assertFalse(text.contains("abcdef1234567890"), text)
        assertTrue(text.contains("password=[REDACTED]"), text)
        assertTrue(text.contains("Bearer [REDACTED]"), text)
    }

    @Test
    fun aTruncatedLineDoesNotHideTheRest() = runTest {
        val log = FileDebugLog(file)
        log.info("T", "before")
        file.appendText("{\"timestamp\":\"broken\"\n")
        log.info("T", "after")

        assertEquals(listOf("before", "after"), log.entries().map { it.message })
    }

    @Test
    fun rotatesAndKeepsAtMostTheConfiguredNumberOfFiles() = runTest {
        val log = FileDebugLog(file, maxBytesBeforeRotation = 200, maxRotatedFiles = 2)

        repeat(20) { index -> log.info("T", "entry $index ${"x".repeat(20)}") }

        assertTrue(File(dir, "debug/debug-log.jsonl.1").isFile, "no rotation happened")
        assertTrue(File(dir, "debug/debug-log.jsonl.2").isFile)
        assertFalse(File(dir, "debug/debug-log.jsonl.3").exists())
        assertTrue(log.entries().isNotEmpty(), "the current file must stay readable")
        assertTrue(file.length() < 400, "the current file grew far past the rotation point")
    }

    @Test
    fun clearRemovesTheFileAndItsRotations() = runTest {
        val log = FileDebugLog(file, maxBytesBeforeRotation = 100, maxRotatedFiles = 2)
        repeat(10) { index -> log.info("T", "entry $index ${"x".repeat(20)}") }
        assertTrue(file.exists())

        log.clear()

        assertFalse(file.exists())
        assertFalse(File(dir, "debug/debug-log.jsonl.1").exists())
        assertFalse(File(dir, "debug/debug-log.jsonl.2").exists())
        assertEquals(emptyList(), log.entries())
    }

    @Test
    fun inMemoryKeepsTheSameSemantics() = runTest {
        val log = InMemoryDebugLog()
        log.debug("T", "one")
        log.error("T", "two")

        assertEquals(listOf("two"), log.entries(DebugLevel.ERROR).map { it.message })
        assertEquals(listOf("two"), log.entries(limit = 1).map { it.message })

        log.clear()

        assertEquals(emptyList(), log.entries())
    }

    @Test
    fun noOpRecordsNothing() = runTest {
        NoOpDebugLog.info("T", "ignored")

        assertEquals(emptyList(), NoOpDebugLog.entries())
    }

    @Test
    fun redactionKeepsTheLabelAndDropsTheValue() {
        assertEquals("password=[REDACTED]", "password=hunter2".redactSecrets())
        assertEquals("login with token: [REDACTED]", "login with token: abc123".redactSecrets())
        assertEquals("token=[REDACTED] ok", "token=abc123 ok".redactSecrets())
        assertEquals(
            "Authorization: Bearer [REDACTED]",
            "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.e30.abc".redactSecrets(),
        )
        assertEquals("sent Bearer [REDACTED]", "sent Bearer abcdef123456789".redactSecrets())
        assertEquals("Basic [REDACTED]", "Basic dXNlcjpwYXNz".redactSecrets())
        assertEquals("api_key = [REDACTED]", "api_key = sk-live-1234".redactSecrets())
    }

    @Test
    fun theAppVersionHeaderSurvivesRedactionAndTheSessionHeadersDoNot() {
        val identity = "x-pm-appversion: external-drive-wattsync@0.1.0-stable+abc123f"

        assertEquals(identity, identity.redactSecrets())
        assertEquals(
            "x-pm-uid: uid-1 Authorization: Bearer [REDACTED]",
            "x-pm-uid: uid-1 Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.e30.abc".redactSecrets(),
        )
    }

    @Test
    fun redactionLeavesOrdinaryMessagesAlone() {
        val message = "scanned 12 source and 9 target files in /photos/2024"
        assertEquals(message, message.redactSecrets())
        assertFalse(message.redactSecrets().contains("REDACTED"))
    }
}
