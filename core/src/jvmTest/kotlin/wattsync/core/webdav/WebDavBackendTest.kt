package wattsync.core.webdav

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.test.runTest
import wattsync.core.spi.BackendException
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebDavBackendTest {

    private lateinit var server: MockWebDavServer
    private lateinit var client: HttpClient
    private lateinit var backend: WebDavBackend

    @BeforeTest
    fun setup() {
        server = MockWebDavServer()
        client = HttpClient(CIO)
        backend = WebDavBackend(
            client,
            "http://127.0.0.1:${server.port}/dav",
            allowInsecureConnection = true,
        )
    }

    @AfterTest
    fun tearDown() {
        client.close()
        server.close()
    }

    @Test
    fun writeReadListMetadataRoundtrip() = runTest {
        backend.write("sub/hello.txt", "world".encodeToByteArray())
        assertContentEquals("world".encodeToByteArray(), backend.read("sub/hello.txt"))
        val entries = backend.list("")
        val file = entries.first { it.path == "sub/hello.txt" }
        assertFalse(file.isDirectory)
        assertEquals(5L, file.sizeBytes)
        assertTrue(file.etag != null)
        assertTrue(entries.any { it.path == "sub" && it.isDirectory })
        val meta = backend.metadata("sub/hello.txt")
        assertEquals(5L, meta.sizeBytes)
    }

    @Test
    fun listHandlesSpacesAndSpecialCharactersInNames() = runTest {
        backend.write("my dir/Äpfel & Co.txt", "content".encodeToByteArray())
        val entries = backend.list("")
        assertTrue(entries.any { it.path == "my dir/Äpfel & Co.txt" })
        assertContentEquals("content".encodeToByteArray(), backend.read("my dir/Äpfel & Co.txt"))
    }

    @Test
    fun moveOverwritesExistingFile() = runTest {
        backend.write("a.txt", "one".encodeToByteArray())
        backend.write("b.txt", "two".encodeToByteArray())
        backend.move("a.txt", "b.txt")
        assertContentEquals("one".encodeToByteArray(), backend.read("b.txt"))
        assertFailsWith<BackendException> { backend.read("a.txt") }
    }

    @Test
    fun deleteRemovesFile() = runTest {
        backend.write("a.txt", byteArrayOf(1))
        backend.delete("a.txt", recursive = false)
        assertTrue(backend.list("").none { it.path == "a.txt" })
        assertFailsWith<BackendException> { backend.read("a.txt") }
    }

    @Test
    fun deleteOfMissingFileIsTolerated() = runTest {
        backend.delete("missing.txt", recursive = false)
    }

    @Test
    fun createDirectoryIsIdempotent() = runTest {
        backend.createDirectory("x/y")
        backend.createDirectory("x/y")
        assertTrue(backend.list("").any { it.path == "x/y" && it.isDirectory })
    }

    @Test
    fun basicAuthHeaderIsSent() = runTest {
        val authed = WebDavBackend(
            client,
            "http://127.0.0.1:${server.port}/dav",
            allowInsecureConnection = true,
            username = "user",
            password = "pass",
        )
        authed.write("a.txt", byteArrayOf(1))
        val expected = "Basic " + Base64.getEncoder().encodeToString("user:pass".encodeToByteArray())
        assertEquals(expected, server.lastAuthorization)
    }

    @Test
    fun noAuthHeaderWhenNoCredentials() = runTest {
        backend.write("a.txt", byteArrayOf(1))
        assertEquals(null, server.lastAuthorization)
    }

    @Test
    fun missingFileRaisesBackendException() = runTest {
        assertFailsWith<BackendException> { backend.read("nope.txt") }
        assertFailsWith<BackendException> { backend.metadata("nope.txt") }
    }

    @Test
    fun davParserHandlesMultiplePropstatAndNamespaces() {
        val xml = """<?xml version="1.0"?>
            <D:multistatus xmlns:D="DAV:" xmlns="DAV:">
              <D:response>
                <D:href>/dav/sub/file.txt</D:href>
                <D:propstat>
                  <D:prop><D:displayname>file.txt</D:displayname></D:prop>
                  <D:status>HTTP/1.1 404 Not Found</D:status>
                </D:propstat>
                <D:propstat>
                  <D:prop>
                    <D:getcontentlength>42</D:getcontentlength>
                    <D:getetag>"abc"</D:getetag>
                    <D:resourcetype/>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
              <response>
                <href>/dav/sub</href>
                <propstat><prop><resourcetype><collection/></resourcetype></prop></propstat>
              </response>
            </D:multistatus>"""
        val entries = DavParser.parseMultistatus(xml)
        assertEquals(2, entries.size)
        val file = entries.first { it.href == "/dav/sub/file.txt" }
        assertEquals(42L, file.contentLength)
        assertEquals("\"abc\"", file.etag)
        assertFalse(file.isCollection)
        assertTrue(entries.first { it.href == "/dav/sub" }.isCollection)
    }
}
