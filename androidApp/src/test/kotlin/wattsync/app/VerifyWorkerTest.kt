package wattsync.app

import kotlinx.coroutines.runBlocking
import wattsync.core.spi.ValidationException
import wattsync.core.sync.IntegrityDepth
import wattsync.core.sync.RunAlreadyInProgressException
import wattsync.core.sync.VerifyRunSummary
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a scheduled check does with each outcome.
 *
 * The decisions are the feature: a check whose finding is swallowed, or one that retries a pair nobody can open until
 * the battery is flat, both look like a working schedule from the outside.
 */
class VerifyWorkerTest {

    private class Step(
        private val summary: VerifyRunSummary? = null,
        private val failure: Exception? = null,
    ) : VerifyStep {
        val damage = mutableListOf<Int>()
        val stopped = mutableListOf<String>()
        val failed = mutableListOf<String>()
        var ran = 0
            private set

        override suspend fun run(): VerifyRunSummary {
            ran++
            failure?.let { throw it }
            return summary ?: VerifyRunSummary(IntegrityDepth.WITNESS)
        }

        override fun notifyDamage(differences: Int) {
            damage.add(differences)
        }

        override fun notifyStopped(reason: String) {
            stopped.add(reason)
        }

        override fun notifyFailed(reason: String) {
            failed.add(reason)
        }
    }

    private fun summary(mismatched: Int = 0, missing: Int = 0) =
        VerifyRunSummary(IntegrityDepth.SAMPLE, mismatched = mismatched, missing = missing)

    @Test
    fun aCleanPassIsSilent() {
        val step = Step(summary())

        assertEquals(VerifyAttempt.DONE, runBlocking { VerifyWorker.attempt(step, 0) })
        assertEquals(1, step.ran)
        assertEquals(emptyList(), step.damage, "a check that found nothing says nothing")
        assertEquals(emptyList(), step.stopped)
        assertEquals(emptyList(), step.failed)
    }

    @Test
    fun damageIsAnnouncedOnceAndThePeriodIsSpent() {
        val step = Step(summary(mismatched = 2, missing = 1))

        assertEquals(VerifyAttempt.DONE, runBlocking { VerifyWorker.attempt(step, 0) })
        assertEquals(listOf(3), step.damage)
        assertEquals(emptyList(), step.failed, "a finding is not a failure to retry")
    }

    @Test
    fun aBusyPairReportsSuccessForThisPeriod() {
        val step = Step(failure = RunAlreadyInProgressException("pair-1"))

        assertEquals(VerifyAttempt.DONE, runBlocking { VerifyWorker.attempt(step, 0) })
        assertEquals(emptyList(), step.damage)
        assertEquals(emptyList(), step.stopped)
        assertEquals(emptyList(), step.failed)
    }

    @Test
    fun aMissingCredentialStopsWithOneMessage() {
        val step = Step(failure = MissingCredentialException("WebDAV password is missing for the target side"))

        assertEquals(VerifyAttempt.FAILED, runBlocking { VerifyWorker.attempt(step, 0) })
        assertEquals(listOf("WebDAV password is missing for the target side"), step.stopped)
        assertEquals(emptyList(), step.failed)
    }

    @Test
    fun aRefusedPairStopsWithOneMessage() {
        val step = Step(failure = ValidationException("the target is a Cryptomator vault"))

        assertEquals(VerifyAttempt.FAILED, runBlocking { VerifyWorker.attempt(step, 0) })
        assertEquals(1, step.stopped.size)
    }

    @Test
    fun aTransientFailureIsRetriedUntilTheAttemptsAreSpent() {
        val step = Step(failure = IllegalStateException("connection reset"))

        assertEquals(VerifyAttempt.RETRY, runBlocking { VerifyWorker.attempt(step, 0) })
        assertEquals(VerifyAttempt.RETRY, runBlocking { VerifyWorker.attempt(step, VerifyWorker.MAX_RETRIES - 1) })
        assertEquals(emptyList(), step.failed)

        assertEquals(VerifyAttempt.FAILED, runBlocking { VerifyWorker.attempt(step, VerifyWorker.MAX_RETRIES) })
        assertEquals(listOf("connection reset"), step.failed, "the last attempt is announced rather than lost")
    }
}
