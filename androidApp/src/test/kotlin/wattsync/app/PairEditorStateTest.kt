package wattsync.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import wattsync.core.model.BackendType
import wattsync.core.model.ConflictPolicy
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.SyncMode

class PairEditorStateTest {

    private fun storedPair(
        id: String = "pair-1",
        enabled: Boolean = true,
        schedule: wattsync.core.model.Schedule? = wattsync.core.model.Schedule(intervalMinutes = 30),
    ) = StoredPair(
        id = id,
        name = "Photos",
        sourceTreeUri = "content://tree/photos",
        targetUrl = "https://dav.example.test/root",
        username = "user",
        deletionPolicy = DeletionPolicy.PROPAGATE,
        mode = SyncMode.TWO_WAY,
        conflictPolicy = ConflictPolicy.NEWEST_WINS,
        schedule = schedule,
        enabled = enabled,
        sourceEndpoint = StoredEndpoint(type = BackendType.LOCAL, location = "content://tree/photos"),
        targetEndpoint = StoredEndpoint(
            type = BackendType.WEBDAV,
            location = "https://dav.example.test/root",
            username = "user",
        ),
    )

    @Test
    fun editingAPairKeepsItsIdentity() {
        val state = PairEditorState.from(storedPair(id = "keep-me"))
        assertEquals("keep-me", state.id)
        assertEquals("keep-me", state.toRequest().id)
    }

    @Test
    fun aNewPairHasNoIdentitySoTheModelHasToMintOne() {
        val state = PairEditorState.from(null)
        assertNull(state.id)
        assertNull(state.toRequest().id)
    }

    @Test
    fun everyFieldOfThePairSurvivesAnEditRoundTrip() {
        val pair = storedPair()
        val request = PairEditorState.from(pair).toRequest()
        assertEquals(pair.name, request.name)
        assertEquals(pair.sourceConfig(), request.source)
        assertEquals(pair.targetConfig(), request.target)
        assertEquals(pair.mode, request.mode)
        assertEquals(pair.conflictPolicy, request.conflictPolicy)
        assertEquals(pair.deletionPolicy, request.deletionPolicy)
        assertEquals(pair.allowMassDeletion, request.allowMassDeletion)
        assertEquals(pair.enabled, request.enabled)
        assertEquals(30L, request.schedule?.intervalMinutes)
    }

    @Test
    fun turningTheScheduleOffDropsItRatherThanStoringAPausedSchedule() {
        val state = PairEditorState.from(storedPair())
        state.scheduleEnabled = false
        assertNull(state.toRequest().schedule)
    }

    @Test
    fun pausingKeepsTheScheduleSoResumingDoesNotNeedItAgain() {
        val state = PairEditorState.from(storedPair(enabled = false))
        assertFalse(state.enabled)
        assertEquals(30L, state.toRequest().schedule?.intervalMinutes)
        assertFalse(state.toRequest().enabled)
    }

    @Test
    fun aBackendThatAsksForACodeCannotBeScheduled() {
        val state = PairEditorState.from(storedPair())
        state.target = StoredEndpoint(type = BackendType.MEGA_IO, location = "mega.nz", username = "user@example.test")
        state.scheduleEnabled = true
        assertTrue(state.scheduleBlockedByTwoFactor)
        state.scheduleEnabled = false
        assertFalse(state.scheduleBlockedByTwoFactor)
    }

    @Test
    fun aPairWithoutAnInteractiveBackendCanBeScheduled() {
        val state = PairEditorState.from(storedPair())
        state.scheduleEnabled = true
        assertFalse(state.scheduleBlockedByTwoFactor)
    }

    @Test
    fun theEditorStoresTheCheckCadenceOnTheSchedule() {
        val state = PairEditorState.from(storedPair())
        state.scheduleEnabled = true
        state.verifyCadence = VerifyCadence.WEEKLY
        assertEquals(7L, state.toRequest().schedule?.verifyIntervalDays)

        state.verifyCadence = VerifyCadence.MONTHLY
        assertEquals(30L, state.toRequest().schedule?.verifyIntervalDays)

        state.verifyCadence = VerifyCadence.OFF
        assertNull(state.toRequest().schedule?.verifyIntervalDays)
    }

    @Test
    fun aStoredCheckCadenceComesBackAsTheCadenceItWas() {
        val weekly = storedPair().copy(schedule = wattsync.core.model.Schedule(intervalMinutes = 30, verifyIntervalDays = 7L))
        val monthly = storedPair().copy(schedule = wattsync.core.model.Schedule(intervalMinutes = 30, verifyIntervalDays = 30L))

        assertEquals(VerifyCadence.WEEKLY, PairEditorState.from(weekly).verifyCadence)
        assertEquals(VerifyCadence.MONTHLY, PairEditorState.from(monthly).verifyCadence)
        assertEquals(VerifyCadence.OFF, PairEditorState.from(storedPair()).verifyCadence)
    }

    @Test
    fun theIntervalFallsBackToTheFloorRatherThanCrashing() {
        val state = PairEditorState.from(storedPair())
        state.scheduleEnabled = true
        state.intervalText = ""
        assertEquals(MIN_INTERVAL_MINUTES, state.toRequest().schedule?.intervalMinutes)
    }
}
