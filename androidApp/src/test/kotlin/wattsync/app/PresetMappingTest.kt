package wattsync.app

import kotlin.test.Test
import kotlin.test.assertEquals
import wattsync.core.model.BackendType
import wattsync.core.model.SftpAuthMode

class PresetMappingTest {

    private val sftp = StoredEndpoint(
        type = BackendType.SFTP,
        location = "sftp.example.test",
        rootPath = "/data",
        username = "user",
        port = 2222,
        hostKeyFingerprint = "0123456789abcdef".repeat(4),
        authMode = SftpAuthMode.PRIVATE_KEY,
    )

    @Test
    fun anEndpointSurvivesTheRoundTripThroughAPreset() {
        val restored = sftp.toPreset("id", "Server", 1_700_000_000_000).toEndpoint()

        assertEquals(sftp, restored)
    }

    @Test
    fun anSmbDomainSurvivesTheRoundTripThroughAPreset() {
        val smb = StoredEndpoint(
            type = BackendType.SMB,
            location = "fileserver.local",
            rootPath = "/photos/2024",
            username = "wattsy",
            domain = "WORKGROUP",
            port = 445,
        )

        val restored = smb.toPreset("id", "Files", 1_700_000_000_000).toEndpoint()

        assertEquals(smb, restored)
        assertEquals("WORKGROUP", restored.domain)
    }

    @Test
    fun thePresetKeepsItsOwnIdentity() {
        val preset = sftp.toPreset("preset-1", "Home server", 1_700_000_000_000)

        assertEquals("preset-1", preset.id)
        assertEquals("Home server", preset.name)
        assertEquals(1_700_000_000_000, preset.createdAtEpochMillis)
    }

    @Test
    fun everyBackendTypeRoundTrips() {
        BackendType.entries.forEach { type ->
            val endpoint = defaultEndpoint(type)
            assertEquals(endpoint, endpoint.toPreset("id", "any", 0).toEndpoint())
        }
    }

    @Test
    fun applyingAPresetReplacesTheWholeConfiguration() {
        val fresh = StoredEndpoint()
        val applied = sftp.toPreset("id", "Server", 0).toEndpoint()

        assertEquals(BackendType.LOCAL, fresh.type)
        assertEquals(sftp, applied)
    }
}
