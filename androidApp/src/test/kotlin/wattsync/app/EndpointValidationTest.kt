package wattsync.app

import wattsync.core.model.BackendType
import wattsync.core.model.SftpAuthMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EndpointValidationTest {
    private val fingerprint = "0123456789abcdef".repeat(4)

    private fun webdav(location: String = "https://dav.example.test/root") =
        StoredEndpoint(type = BackendType.WEBDAV, location = location, username = "user")

    private fun filen(username: String? = "user@example.test") =
        StoredEndpoint(type = BackendType.FILEN_IO, location = "filen.io", username = username)

    private fun mega(username: String? = "user@example.test") =
        StoredEndpoint(type = BackendType.MEGA_IO, location = "", username = username)

    private fun sftp(
        host: String = "sftp.example.test",
        username: String? = "user",
        hostKeyFingerprint: String? = fingerprint,
        authMode: SftpAuthMode = SftpAuthMode.PASSWORD,
    ) = StoredEndpoint(
        type = BackendType.SFTP,
        location = host,
        rootPath = "/",
        username = username,
        hostKeyFingerprint = hostKeyFingerprint,
        authMode = authMode,
    )

    @Test
    fun localEndpointRequiresAPickedFolder() {
        assertEquals("Pick a local folder.", endpointError(StoredEndpoint()))
        assertNull(endpointError(StoredEndpoint(location = "content://tree/abc")))
    }

    @Test
    fun webdavRequiresHttps() {
        assertNull(endpointError(webdav()))
        assertEquals(
            "WebDAV credentials and files must not travel over plain HTTP; use an https:// URL.",
            endpointError(webdav("http://dav.example.test/root")),
        )
        assertEquals("Enter a valid WebDAV HTTPS URL.", endpointError(webdav("dav.example.test")))
        assertEquals("Enter a valid WebDAV HTTPS URL.", endpointError(webdav("")))
    }

    @Test
    fun rootPathMustNotContainParentSegments() {
        val cases = listOf(
            webdav().copy(rootPath = "../etc"),
            filen().copy(rootPath = "/safe/../../etc"),
            sftp().copy(rootPath = "a/.."),
            filen().copy(rootPath = "..\\windows"),
            mega().copy(rootPath = "../escape"),
        )
        cases.forEach { assertEquals("Root path must not contain '..'.", endpointError(it)) }
        assertNull(endpointError(filen().copy(rootPath = "/safe/.../name")))
    }

    @Test
    fun filenRequiresAnAccountEmail() {
        assertNull(endpointError(filen()))
        assertEquals("Enter the filen.io account email.", endpointError(filen(username = null)))
        assertEquals("Enter the filen.io account email.", endpointError(filen(username = "  ")))
    }

    @Test
    fun megaRequiresAnAccountEmail() {
        assertNull(endpointError(mega()))
        assertEquals("Enter the MEGA account email.", endpointError(mega(username = null)))
        assertEquals("Enter the MEGA account email.", endpointError(mega(username = "  ")))
    }

    @Test
    fun sftpRequiresHostUserAndA64CharacterHexFingerprint() {
        assertNull(endpointError(sftp()))
        assertNull(endpointError(sftp(hostKeyFingerprint = fingerprint.uppercase())))
        assertNull(endpointError(sftp(hostKeyFingerprint = fingerprint.chunked(2).joinToString(":"))))
        assertEquals("Enter the SFTP host.", endpointError(sftp(host = "")))
        assertEquals("Enter the SFTP username.", endpointError(sftp(username = null)))
        assertEquals(
            "Enter the 64-character SHA-256 host key fingerprint.",
            endpointError(sftp(hostKeyFingerprint = null)),
        )
        assertEquals(
            "Enter the 64-character SHA-256 host key fingerprint.",
            endpointError(sftp(hostKeyFingerprint = "abcd")),
        )
        assertEquals(
            "Enter the 64-character SHA-256 host key fingerprint.",
            endpointError(sftp(hostKeyFingerprint = "z".repeat(64))),
        )
    }

    @Test
    fun credentialsAreOnlyRequiredWhenTheEndpointNeedsThem() {
        assertFalse(StoredEndpoint(type = BackendType.LOCAL).requiresCredentialInput())
        assertFalse(StoredEndpoint(type = BackendType.WEBDAV).requiresCredentialInput())
        assertTrue(webdav().requiresCredentialInput())
        assertTrue(filen().requiresCredentialInput())
        assertTrue(sftp().requiresCredentialInput())
        assertTrue(mega().requiresCredentialInput())
    }

    @Test
    fun anonymousEndpointsNeverReportMissingCredentials() {
        listOf(
            StoredEndpoint(type = BackendType.LOCAL),
            StoredEndpoint(type = BackendType.WEBDAV, location = "https://dav.example.test"),
        ).forEach {
            assertNull(credentialsError(it, "", "", required = true, side = "Source"))
        }
    }

    @Test
    fun filenRequiresAPasswordOnceCredentialsAreSaved() {
        assertEquals(
            "Source filen.io password is required.",
            credentialsError(filen(), "", "", required = true, side = "Source"),
        )
        assertNull(credentialsError(filen(), "secret", "", required = true, side = "Source"))
        assertNull(credentialsError(filen(), "", "", required = false, side = "Source"))
    }

    @Test
    fun megaRequiresAPasswordOnceCredentialsAreSaved() {
        assertEquals(
            "Target MEGA password is required.",
            credentialsError(mega(), "", "", required = true, side = "Target"),
        )
        assertNull(credentialsError(mega(), "secret", "", required = true, side = "Target"))
        assertNull(credentialsError(mega(), "", "", required = false, side = "Target"))
    }

    @Test
    fun sftpRequiresTheFieldMatchingItsAuthMode() {
        assertEquals(
            "Target SFTP password is required.",
            credentialsError(sftp(), "", "", required = true, side = "Target"),
        )
        assertNull(credentialsError(sftp(), "secret", "", required = true, side = "Target"))
        assertNull(
            credentialsError(
                sftp(authMode = SftpAuthMode.PRIVATE_KEY),
                "",
                "-----BEGIN KEY-----",
                required = true,
                side = "Target",
            ),
        )
        assertEquals(
            "Target SFTP private key is required.",
            credentialsError(
                sftp(authMode = SftpAuthMode.PRIVATE_KEY),
                "secret",
                "",
                required = true,
                side = "Target",
            ),
        )
    }

    @Test
    fun defaultEndpointPrefillsOnlyWhatTheBackendNeeds() {
        assertEquals("https://", defaultEndpoint(BackendType.WEBDAV).location)
        assertEquals("", defaultEndpoint(BackendType.WEBDAV).rootPath)
        assertEquals("filen.io", defaultEndpoint(BackendType.FILEN_IO).location)
        assertEquals("/", defaultEndpoint(BackendType.FILEN_IO).rootPath)
        assertEquals("", defaultEndpoint(BackendType.SFTP).location)
        assertEquals("/", defaultEndpoint(BackendType.SFTP).rootPath)
        assertEquals(22, defaultEndpoint(BackendType.SFTP).port)
        assertEquals("", defaultEndpoint(BackendType.LOCAL).location)
        BackendType.entries.forEach { assertEquals(it, defaultEndpoint(it).type) }
    }

    @Test
    fun everyBackendHasADistinctDisplayLabel() {
        val labels = BackendType.entries.map { it.label() }
        assertEquals(BackendType.entries.size, labels.toSet().size)
        assertEquals("filen.io", BackendType.FILEN_IO.label())
        assertEquals("SFTP", BackendType.SFTP.label())
        assertEquals("MEGA", BackendType.MEGA_IO.label())
        assertEquals("Proton Drive", BackendType.PROTON_DRIVE.label())
    }
}
