package wattsync.app

import kotlinx.serialization.json.Json
import wattsync.core.model.BackendType
import wattsync.core.model.Schedule
import wattsync.core.model.SftpAuthMode
import wattsync.core.model.DeletionPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StoredPairTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun legacyPairFallsBackToLocalWebDav() {
        val legacy = """
            {
              "id": "pair-1",
              "name": "Legacy",
              "sourceTreeUri": "content://tree/legacy",
              "targetUrl": "https://dav.example.test/root",
              "username": "user",
              "deletionPolicy": "KEEP_ON_TARGET",
              "mode": "BACKUP",
              "conflictPolicy": "SOURCE_WINS",
              "sourceVault": false,
              "targetVault": false,
              "vaultMode": "EXISTING"
            }
        """.trimIndent()

        val pair = json.decodeFromString(StoredPair.serializer(), legacy)

        assertNull(pair.sourceEndpoint)
        assertNull(pair.targetEndpoint)
        assertEquals(BackendType.LOCAL, pair.sourceConfig().type)
        assertEquals("content://tree/legacy", pair.sourceConfig().location)
        assertEquals(BackendType.WEBDAV, pair.targetConfig().type)
        assertEquals("https://dav.example.test/root", pair.targetConfig().location)
        assertEquals("user", pair.targetConfig().username)
    }

    @Test
    fun newEndpointsSurviveSerializationRoundtrip() {
        val pair = StoredPair(
            id = "pair-2",
            name = "Remote",
            sourceTreeUri = "filen.io",
            targetUrl = "sftp.example.test",
            username = "target-user",
            deletionPolicy = DeletionPolicy.PROPAGATE,
            sourceEndpoint = StoredEndpoint(
                type = BackendType.FILEN_IO,
                location = "filen.io",
                rootPath = "/backups",
                username = "source@example.test",
            ),
            targetEndpoint = StoredEndpoint(
                type = BackendType.SFTP,
                location = "sftp.example.test",
                rootPath = "/srv/backups",
                username = "target-user",
                port = 2222,
                hostKeyFingerprint = "ab".repeat(32),
                authMode = SftpAuthMode.PRIVATE_KEY,
            ),
        )

        val decoded = json.decodeFromString(
            StoredPair.serializer(),
            json.encodeToString(StoredPair.serializer(), pair),
        )

        assertEquals(pair, decoded)
        assertEquals(SftpAuthMode.PRIVATE_KEY, decoded.targetConfig().authMode)
        assertEquals(2222, decoded.targetConfig().port)
    }

    @Test
    fun anSmbEndpointKeepsItsShareAndDomainThroughStorage() {
        val endpoint = StoredEndpoint(
            type = BackendType.SMB,
            location = "fileserver.local",
            rootPath = "/photos/2024",
            username = "wattsy",
            domain = "WORKGROUP",
            port = 445,
        )
        val pair = StoredPair(
            id = "pair-3",
            name = "Files",
            sourceTreeUri = "content://tree/phone",
            targetUrl = "",
            username = null,
            deletionPolicy = DeletionPolicy.PROPAGATE,
            targetEndpoint = endpoint,
        )

        val decoded = json.decodeFromString(
            StoredPair.serializer(),
            json.encodeToString(StoredPair.serializer(), pair),
        )

        assertEquals(endpoint, decoded.targetConfig())
        assertEquals("WORKGROUP", decoded.targetConfig().domain)
        assertEquals(445, decoded.targetConfig().port)
    }

    @Test
    fun aScheduleStoredBeforeIntegrityChecksLoadsAsOff() {
        val stored = """
            {
              "id": "pair-4",
              "name": "Nightly",
              "sourceTreeUri": "content://tree/phone",
              "targetUrl": "https://dav.example.test/root",
              "username": "user",
              "deletionPolicy": "KEEP_ON_TARGET",
              "schedule": {
                "intervalMinutes": 1440,
                "requireUnmeteredNetwork": true,
                "requireCharging": false
              }
            }
        """.trimIndent()

        val pair = json.decodeFromString(StoredPair.serializer(), stored)

        assertEquals(1440L, pair.schedule?.intervalMinutes)
        assertNull(pair.schedule?.verifyIntervalDays, "a check is off until it is asked for")
        assertEquals(VerifyCadence.OFF, VerifyCadence.of(pair.schedule?.verifyIntervalDays))
        assertNull(PairScheduler.verifyPlan(pair))
    }

    @Test
    fun aCheckPeriodSurvivesSerializationRoundtrip() {
        val pair = StoredPair(
            id = "pair-5",
            name = "Weekly check",
            sourceTreeUri = "content://tree/phone",
            targetUrl = "https://dav.example.test/root",
            username = "user",
            deletionPolicy = DeletionPolicy.KEEP_ON_TARGET,
            schedule = Schedule(intervalMinutes = 1440, verifyIntervalDays = 7L),
        )

        val decoded = json.decodeFromString(
            StoredPair.serializer(),
            json.encodeToString(StoredPair.serializer(), pair),
        )

        assertEquals(7L, decoded.schedule?.verifyIntervalDays)
        assertEquals(7L, PairScheduler.verifyPlan(decoded)?.intervalDays)
    }

    @Test
    fun credentialKeysAreScopedByPairSideAndKind() {
        val sourcePassword = credentialSecretKey("pair", PairRunner.SOURCE_SIDE, CredentialKind.PASSWORD)
        val targetPassword = credentialSecretKey("pair", PairRunner.TARGET_SIDE, CredentialKind.PASSWORD)
        val sourceKey = credentialSecretKey("pair", PairRunner.SOURCE_SIDE, CredentialKind.PRIVATE_KEY)

        assertEquals("credential:pair:source:PASSWORD", sourcePassword)
        assertEquals("credential:pair:target:PASSWORD", targetPassword)
        assertEquals("credential:pair:source:PRIVATE_KEY", sourceKey)
    }
}
