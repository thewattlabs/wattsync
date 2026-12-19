package wattsync.core.webdav

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.test.runTest
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.ValidationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebDavHardeningTest {

    private val client = HttpClient(CIO)

    @Test
    fun credentialsOverPlainHttpAreRefused() {
        assertFailsWith<ValidationException> {
            WebDavBackend(client, "http://example.com/dav", username = "user", password = "secret")
        }
    }

    @Test
    fun plainHttpWithoutCredentialsIsStillPossible() {
        WebDavBackend(client, "http://example.com/dav")
    }

    @Test
    fun insecureConnectionCanBeEnabledExplicitly() {
        WebDavBackend(
            client,
            "http://example.com/dav",
            username = "user",
            password = "secret",
            allowInsecureConnection = true,
        )
    }

    @Test
    fun malformedDavBodyDoesNotLeakExternalEntities() {
        val xxe = """<?xml version="1.0"?>
            <!DOCTYPE d [<!ENTITY xxe SYSTEM "file:///etc/hostname">]>
            <D:multistatus xmlns:D="DAV:">
              <D:response><D:href>/dav/&xxe;</D:href></D:response>
            </D:multistatus>""".trimIndent()
        val entries = try {
            DavParser.parseMultistatus(xxe)
        } catch (e: Exception) {
            emptyList()
        }
        assertTrue(
            entries.none { it.href.contains("/etc/hostname") },
            "external entities must never be resolved: ${entries.map { it.href }}",
        )
    }

    @Test
    fun malformedDavBodyIsRejectedInsteadOfHung() {
        val bomb = """<?xml version="1.0"?>
            <!DOCTYPE lolz [
              <!ENTITY lol "lol">
              <!ENTITY lol2 "&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;">
              <!ENTITY lol3 "&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;">
            ]>
            <D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/&lol3;</D:href></D:response></D:multistatus>""".trimIndent()
        val started = System.currentTimeMillis()
        try {
            DavParser.parseMultistatus(bomb)
        } catch (e: Exception) {
        }
        assertTrue(System.currentTimeMillis() - started < 5_000, "entity expansion must not be able to stall parsing")
    }

    @Test
    fun rfc1123AndIsoDatesAreParsed() {
        val rfc1123 = DavEntry("/dav/a.txt", false, null, 1, "Mon, 01 Jan 2024 00:00:00 GMT")
        assertEquals(1704067200000L, rfc1123.modifiedAtEpochMillis)

        val iso = DavEntry("/dav/a.txt", false, null, 1, "2024-01-01T00:00:00Z")
        assertEquals(1704067200000L, iso.modifiedAtEpochMillis)

        val nonsense = DavEntry("/dav/a.txt", false, null, 1, "not a date")
        assertEquals(null, nonsense.modifiedAtEpochMillis)
    }

    @Test
    fun lastModifiedFromPropfindReachesFileEntries() = runTest {
        val server = MockWebDavServer()
        try {
            val backend = WebDavBackend(
                HttpClient(CIO),
                "http://127.0.0.1:${server.port}/dav",
                allowInsecureConnection = true,
            )
            backend.write("timestamped.txt", "x".encodeToByteArray())
            val entry = backend.list("").first { it.path == "timestamped.txt" }
            assertEquals(
                1704067200000L,
                entry.modifiedAtEpochMillis,
                "getlastmodified must be surfaced so change detection and newest-wins work",
            )
            assertFalse(backend.list("").isEmpty())
        } finally {
            server.close()
        }
    }

    @Test
    fun missingRemoteFileRaisesNotFound() = runTest {
        val server = MockWebDavServer()
        try {
            val backend = WebDavBackend(
                HttpClient(CIO),
                "http://127.0.0.1:${server.port}/dav",
                allowInsecureConnection = true,
            )
            assertFailsWith<NotFoundException> { backend.metadata("does-not-exist.txt") }
        } finally {
            server.close()
        }
    }
}
