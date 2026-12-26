package wattsync.app

import kotlin.test.Test
import kotlin.test.assertEquals
import wattsync.app.ui.StatusPhrase
import wattsync.app.ui.pairStatusPhrase
import wattsync.app.ui.runStatusPhrase
import wattsync.core.log.RunStatus

/**
 * The status language of `DESIGN.md` §4.3: one phrase per state, chosen in one place.
 *
 * The pill's colour and dot are read from the same value, so a state can never be colour alone — which is why the
 * phrase, not the colour, is what these tests pin.
 */
class StatusPhraseTest {

    @Test
    fun aRunInProgressOutranksTheLastResult() {
        assertEquals(
            StatusPhrase.RUNNING,
            pairStatusPhrase(running = true, enabled = true, hasSchedule = true, lastRun = RunStatus.SUCCESS),
        )
    }

    @Test
    fun aPausedPairSaysSoInsteadOfItsLastResult() {
        assertEquals(
            StatusPhrase.PAUSED,
            pairStatusPhrase(running = false, enabled = false, hasSchedule = true, lastRun = RunStatus.SUCCESS),
        )
    }

    @Test
    fun aPairWithNoScheduleIsNeverCalledPaused() {
        assertEquals(
            StatusPhrase.SUCCEEDED,
            pairStatusPhrase(running = false, enabled = false, hasSchedule = false, lastRun = RunStatus.SUCCESS),
        )
    }

    @Test
    fun aPairThatHasNeverRunSaysSoRatherThanSucceeding() {
        assertEquals(
            StatusPhrase.NEVER_RUN,
            pairStatusPhrase(running = false, enabled = true, hasSchedule = true, lastRun = null),
        )
    }

    @Test
    fun everyRunStatusHasItsOwnPhrase() {
        assertEquals(StatusPhrase.SUCCEEDED, runStatusPhrase(RunStatus.SUCCESS))
        assertEquals(StatusPhrase.PARTLY_SUCCEEDED, runStatusPhrase(RunStatus.PARTIAL))
        assertEquals(StatusPhrase.FAILED, runStatusPhrase(RunStatus.FAILED))
    }

    @Test
    fun aCheckInProgressSaysCheckingRatherThanRunning() {
        assertEquals(
            StatusPhrase.CHECKING,
            pairStatusPhrase(
                running = true,
                enabled = true,
                hasSchedule = true,
                lastRun = RunStatus.SUCCESS,
                verifying = true,
            ),
        )
    }

    @Test
    fun aCheckOutranksTheLastResultEvenOnAPausedPair() {
        assertEquals(
            StatusPhrase.CHECKING,
            pairStatusPhrase(
                running = false,
                enabled = false,
                hasSchedule = true,
                lastRun = RunStatus.PARTIAL,
                verifying = true,
            ),
            "a check can be started on a pair whose schedule is paused, and it is still happening",
        )
    }

    @Test
    fun aTransferInProgressStillSaysRunning() {
        assertEquals(
            StatusPhrase.RUNNING,
            pairStatusPhrase(running = true, enabled = true, hasSchedule = true, lastRun = null, verifying = false),
        )
    }

    @Test
    fun aFinishedRunNeverSaysChecking() {
        val runPhrases = RunStatus.entries.map { runStatusPhrase(it) }.toSet()
        assertEquals(false, StatusPhrase.CHECKING in runPhrases)
    }

    @Test
    fun thePausedAndNeverRunPhrasesAreNotARunResult() {
        val runPhrases = RunStatus.entries.map { runStatusPhrase(it) }.toSet()
        assertEquals(false, StatusPhrase.PAUSED in runPhrases)
        assertEquals(false, StatusPhrase.NEVER_RUN in runPhrases)
        assertEquals(false, StatusPhrase.RUNNING in runPhrases)
        assertEquals(false, StatusPhrase.CHECKING in runPhrases)
    }
}
