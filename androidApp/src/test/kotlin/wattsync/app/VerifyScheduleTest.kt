package wattsync.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import wattsync.core.model.BackendType
import wattsync.core.model.DeletionPolicy
import wattsync.core.model.Schedule

class VerifyScheduleTest {

    private fun pair(
        schedule: Schedule? = Schedule(intervalMinutes = 60, verifyIntervalDays = 7L),
        enabled: Boolean = true,
    ) = StoredPair(
        id = "pair-1",
        name = "Pair",
        sourceTreeUri = "content://tree/source",
        targetUrl = "https://dav.example.test/root",
        username = "user",
        deletionPolicy = DeletionPolicy.KEEP_ON_TARGET,
        schedule = schedule,
        enabled = enabled,
        sourceEndpoint = StoredEndpoint(type = BackendType.LOCAL, location = "content://tree/source"),
        targetEndpoint = StoredEndpoint(type = BackendType.WEBDAV, location = "https://dav.example.test/root"),
    )

    @Test
    fun aPairWithoutAScheduleChecksNothing() {
        assertNull(PairScheduler.verifyPlan(pair(schedule = null)))
    }

    @Test
    fun offIsTheDefaultAndEnqueuesNothing() {
        assertNull(PairScheduler.verifyPlan(pair(Schedule(intervalMinutes = 60))))
    }

    @Test
    fun aPausedPairChecksNothing() {
        assertNull(
            PairScheduler.verifyPlan(pair(enabled = false)),
            "a paused pair keeps its schedule so it can resume, and a check is work the user turned off",
        )
    }

    @Test
    fun theCheckInheritsThePairsConstraints() {
        val plan = PairScheduler.verifyPlan(
            pair(Schedule(intervalMinutes = 60, requireUnmeteredNetwork = false, requireCharging = true, verifyIntervalDays = 7L)),
        )

        assertEquals(7L, plan?.intervalDays)
        assertEquals(false, plan?.requireUnmeteredNetwork)
        assertEquals(true, plan?.requireCharging)
    }

    @Test
    fun aPeriodShorterThanADayIsRaisedToADay() {
        assertEquals(MIN_VERIFY_INTERVAL_DAYS, PairScheduler.verifyPlan(pair(Schedule(60, verifyIntervalDays = 0L)))?.intervalDays)
    }

    @Test
    fun cancellingAPairRemovesBothWorkers() {
        val names = PairScheduler.namesFor("pair-1")

        assertEquals(2, names.size)
        assertEquals(2, names.toSet().size, "the transfer and the check are separate unique work")
        assertTrue(names.any { it == PairScheduler.verifyWorkName("pair-1") })
        assertTrue(names.any { it == PairScheduler.workName("pair-1") })
    }

    @Test
    fun theEditorOffersThreeCadencesAndRoundTripsThem() {
        assertEquals(null, VerifyCadence.OFF.days)
        assertEquals(7L, VerifyCadence.WEEKLY.days)
        assertEquals(30L, VerifyCadence.MONTHLY.days)

        assertEquals(VerifyCadence.OFF, VerifyCadence.of(null))
        assertEquals(VerifyCadence.WEEKLY, VerifyCadence.of(7))
        assertEquals(VerifyCadence.MONTHLY, VerifyCadence.of(30))
        assertEquals(VerifyCadence.WEEKLY, VerifyCadence.of(1))
    }
}
