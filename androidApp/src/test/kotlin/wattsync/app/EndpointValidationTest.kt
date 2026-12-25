package wattsync.app

import wattsync.app.ui.UiText
import wattsync.app.ui.changeFeedSupport
import wattsync.app.ui.text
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

    private fun smb(
        host: String = "fileserver.local",
        share: String = "/photos/2024",
        username: String? = "wattsy",
        domain: String? = "WORKGROUP",
    ) = StoredEndpoint(
        type = BackendType.SMB,
        location = host,
        rootPath = share,
        username = username,
        domain = domain,
        port = 445,
    )

    @Test
    fun localEndpointRequiresAPickedFolder() {
        assertEquals(R.string.endpoint_pick_folder, endpointError(StoredEndpoint()))
        assertNull(endpointError(StoredEndpoint(location = "content://tree/abc")))
    }

    @Test
    fun webdavRequiresHttps() {
        assertNull(endpointError(webdav()))
        assertEquals(R.string.endpoint_webdav_url_error, endpointError(webdav("http://dav.example.test/root")))
        assertEquals(R.string.endpoint_webdav_url_error, endpointError(webdav("dav.example.test")))
        assertEquals(R.string.endpoint_webdav_url_error, endpointError(webdav("")))
        assertEquals(R.string.endpoint_webdav_url_error, endpointError(webdav("https://")))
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
        cases.forEach { assertEquals(R.string.endpoint_root_error, endpointError(it)) }
        assertNull(endpointError(filen().copy(rootPath = "/safe/.../name")))
    }

    @Test
    fun filenRequiresAnAccountEmail() {
        assertNull(endpointError(filen()))
        assertEquals(R.string.endpoint_filen_email_error, endpointError(filen(username = null)))
        assertEquals(R.string.endpoint_filen_email_error, endpointError(filen(username = "  ")))
    }

    @Test
    fun megaRequiresAnAccountEmail() {
        assertNull(endpointError(mega()))
        assertEquals(R.string.endpoint_mega_email_error, endpointError(mega(username = null)))
        assertEquals(R.string.endpoint_mega_email_error, endpointError(mega(username = "  ")))
    }

    @Test
    fun sftpRequiresHostUserAndA64CharacterHexFingerprint() {
        assertNull(endpointError(sftp()))
        assertNull(endpointError(sftp(hostKeyFingerprint = fingerprint.uppercase())))
        assertNull(endpointError(sftp(hostKeyFingerprint = fingerprint.chunked(2).joinToString(":"))))
        assertEquals(R.string.endpoint_sftp_host_error, endpointError(sftp(host = "")))
        assertEquals(R.string.endpoint_sftp_username_error, endpointError(sftp(username = null)))
        assertEquals(
            R.string.endpoint_sftp_fingerprint_error,
            endpointError(sftp(hostKeyFingerprint = null)),
        )
        assertEquals(
            R.string.endpoint_sftp_fingerprint_error,
            endpointError(sftp(hostKeyFingerprint = "abcd")),
        )
        assertEquals(
            R.string.endpoint_sftp_fingerprint_error,
            endpointError(sftp(hostKeyFingerprint = "z".repeat(64))),
        )
    }

    @Test
    fun smbRequiresAServerAShareAndAUsername() {
        assertNull(endpointError(smb()))
        assertEquals(R.string.endpoint_smb_host_error, endpointError(smb(host = "")))
        assertEquals(R.string.endpoint_smb_share_error, endpointError(smb(share = "")))
        assertEquals(R.string.endpoint_smb_username_error, endpointError(smb(username = null)))
        assertEquals(R.string.endpoint_smb_username_error, endpointError(smb(username = "  ")))
        assertEquals(R.string.endpoint_port_error, endpointError(smb().copy(port = 0)))
        assertEquals(R.string.endpoint_root_error, endpointError(smb(share = "/photos/../../etc")))
    }

    @Test
    fun sftpPortMustBeInRange() {
        assertNull(portError("22"))
        assertNull(portError("1"))
        assertNull(portError("65535"))
        assertEquals(R.string.endpoint_port_error, portError("0"))
        assertEquals(R.string.endpoint_port_error, portError("65536"))
        assertEquals(R.string.endpoint_port_error, portError(""))
        assertEquals(R.string.endpoint_port_error, portError("ssh"))
        assertEquals(R.string.endpoint_port_error, endpointError(sftp().copy(port = 70000)))
    }

    @Test
    fun intervalMustBeAWholeNumberOfMinutesAtLeastFifteen() {
        assertNull(intervalError("15"))
        assertNull(intervalError("60"))
        assertNull(intervalError(" 90 "))
        assertEquals(R.string.editor_interval_error, intervalError("14"))
        assertEquals(R.string.editor_interval_error, intervalError("0"))
        assertEquals(R.string.editor_interval_error, intervalError(""))
        assertEquals(R.string.editor_interval_error, intervalError("abc"))
        assertEquals(R.string.editor_interval_error, intervalError("1.5"))
    }

    @Test
    fun credentialsAreOnlyRequiredWhenTheEndpointNeedsThem() {
        assertFalse(StoredEndpoint(type = BackendType.LOCAL).requiresCredentialInput())
        assertFalse(StoredEndpoint(type = BackendType.WEBDAV).requiresCredentialInput())
        assertTrue(webdav().requiresCredentialInput())
        assertTrue(filen().requiresCredentialInput())
        assertTrue(sftp().requiresCredentialInput())
        assertTrue(smb().requiresCredentialInput())
        assertTrue(mega().requiresCredentialInput())
    }

    @Test
    fun onlyTheBackendsThatAskForACodeNeedAPersonPresent() {
        assertFalse(StoredEndpoint(type = BackendType.LOCAL).requiresInteractiveCode())
        assertFalse(webdav().requiresInteractiveCode())
        assertFalse(sftp().requiresInteractiveCode())
        assertFalse(smb().requiresInteractiveCode())
        assertTrue(filen().requiresInteractiveCode())
        assertTrue(mega().requiresInteractiveCode())
        assertTrue(
            StoredEndpoint(type = BackendType.PROTON_DRIVE, username = "user@example.test").requiresInteractiveCode(),
        )
    }

    @Test
    fun anonymousEndpointsNeverReportMissingCredentials() {
        listOf(
            StoredEndpoint(type = BackendType.LOCAL),
            StoredEndpoint(type = BackendType.WEBDAV, location = "https://dav.example.test"),
        ).forEach {
            assertNull(credentialsError(it, "", "", required = true, sideName = "Source"))
        }
    }

    @Test
    fun filenRequiresAPasswordOnceCredentialsAreSaved() {
        assertEquals(
            text(R.string.cred_password_required, "Source"),
            credentialsError(filen(), "", "", required = true, sideName = "Source"),
        )
        assertNull(credentialsError(filen(), "secret", "", required = true, sideName = "Source"))
        assertNull(credentialsError(filen(), "", "", required = false, sideName = "Source"))
    }

    @Test
    fun megaRequiresAPasswordOnceCredentialsAreSaved() {
        assertEquals(
            text(R.string.cred_password_required, "Target"),
            credentialsError(mega(), "", "", required = true, sideName = "Target"),
        )
        assertNull(credentialsError(mega(), "secret", "", required = true, sideName = "Target"))
        assertNull(credentialsError(mega(), "", "", required = false, sideName = "Target"))
    }

    @Test
    fun smbRequiresAPasswordAndNeverACode() {
        assertEquals(
            text(R.string.cred_password_required, "Source"),
            credentialsError(smb(), "", "", required = true, sideName = "Source"),
        )
        assertNull(credentialsError(smb(), "secret", "", required = true, sideName = "Source"))
        assertNull(credentialsError(smb(), "", "", required = false, sideName = "Source"))
    }

    @Test
    fun sftpRequiresTheFieldMatchingItsAuthMode() {
        assertEquals(
            text(R.string.cred_password_required, "Target"),
            credentialsError(sftp(), "", "", required = true, sideName = "Target"),
        )
        assertNull(credentialsError(sftp(), "secret", "", required = true, sideName = "Target"))
        assertNull(
            credentialsError(
                sftp(authMode = SftpAuthMode.PRIVATE_KEY),
                "",
                "-----BEGIN KEY-----",
                required = true,
                sideName = "Target",
            ),
        )
        assertEquals(
            text(R.string.cred_private_key_required, "Target"),
            credentialsError(
                sftp(authMode = SftpAuthMode.PRIVATE_KEY),
                "secret",
                "",
                required = true,
                sideName = "Target",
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
        // An SMB location starts with the share, so there is nothing to prefill and the 445 is the standard port.
        assertEquals("", defaultEndpoint(BackendType.SMB).location)
        assertEquals("", defaultEndpoint(BackendType.SMB).rootPath)
        assertEquals(445, defaultEndpoint(BackendType.SMB).port)
        assertEquals("", defaultEndpoint(BackendType.LOCAL).location)
        BackendType.entries.forEach { assertEquals(it, defaultEndpoint(it).type) }
    }

    @Test
    fun everyBackendAnswersWhetherItHasAChangeFeed() {
        val support = BackendType.entries.associateWith { it.changeFeedSupport() }
        assertEquals(BackendType.entries.size, support.size)
        assertTrue(support.getValue(BackendType.WEBDAV).incremental)
        assertTrue(support.getValue(BackendType.MEGA_IO).incremental)
        assertTrue(support.getValue(BackendType.PROTON_DRIVE).incremental)
        assertFalse(support.getValue(BackendType.LOCAL).incremental)
        assertFalse(support.getValue(BackendType.SFTP).incremental)
        assertFalse(support.getValue(BackendType.SMB).incremental)
        assertFalse(support.getValue(BackendType.FILEN_IO).incremental)
        support.values.filterNot { it.incremental }.forEach { feedless ->
            assertTrue(feedless.reason?.isNotBlank() == true, "a feedless backend has to say why")
        }
    }

    @Test
    fun credentialErrorsCarryTheirSide() {
        val error = credentialsError(mega(), "", "", required = true, sideName = "Source")
        assertEquals(UiText.Res(R.string.cred_password_required, listOf("Source")), error)
    }
}
