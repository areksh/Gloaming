package sh.arek.gloaming.work

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.domain.PollOutcome
import sh.arek.gloaming.domain.PollPlan
import sh.arek.gloaming.domain.PollResult
import sh.arek.gloaming.domain.PollingPolicy

/**
 * How one stage of a refresh ends, which is four different things that used to
 * be two.
 *
 * A stage either answered or "failed", and everything that was not an answer
 * was a failure: a stage cut off by its own budget, and all three stages of a
 * check whose screen had been rotated away. The journal is the one record of a
 * night that produced nothing, and "pass check failed" is the wrong thing for
 * it to say about a phone that was merely slow.
 */
class RefreshStageTest {

    @Test
    fun `a stage that finishes in time hands back its answer`() = runTest {
        assertEquals(StageResult.Done(7), Refresh.stage(1_000L) { delay(10); 7 })
    }

    /** Cut off at a suspension point, which is where a budget can cut. */
    @Test
    fun `a stage still waiting when its budget runs out has timed out`() = runTest {
        var finished = false

        val result = Refresh.stage(1_000L) { delay(5_000); finished = true; 7 }

        assertEquals(StageResult.TimedOut, result)
        assertFalse(finished)
    }

    /**
     * Arithmetic has no suspension point, so the budget cannot cut it short:
     * the stage runs to its end and has an answer. That answer was reached and
     * acted on - a notification may have gone out, a bookmark was written - so
     * calling the stage timed out would have the journal contradict the phone.
     *
     * On a real dispatcher, because the timer has to fire while the stage's
     * own thread is busy.
     */
    @Test
    fun `a stage that computes past its budget and finishes is done`() {
        val result = runBlocking(Dispatchers.Default) {
            Refresh.stage(20L) { Thread.sleep(150); 7 }
        }

        assertEquals(StageResult.Done(7), result)
    }

    @Test
    fun `a stage that throws has failed, and says with what`() = runTest {
        val result = Refresh.stage<Int>(1_000L) { throw IOException("no route to host") }

        assertTrue(result.toString(), result is StageResult.Failed)
        assertEquals("no route to host", (result as StageResult.Failed).error.message)
    }

    /** `withTimeout(0)` would throw at once and read as a failure of the stage. */
    @Test
    fun `a stage with no budget left is skipped without being started`() = runTest {
        var started = false

        val result = Refresh.stage(0L) { started = true; 7 }

        assertEquals(StageResult.Skipped, result)
        assertFalse(started)
    }

    /**
     * A check the screen asked for is cancelled when the screen goes - a
     * rotation is enough. That is not the stage's budget and not a failure, and
     * it must not be answered here as either: the cancellation goes on up, the
     * stages after it do not run, and nothing is written to the journal about
     * three checks "failing".
     */
    @Test
    fun `a stage cancelled from outside is neither timed out nor failed`() = runTest {
        var result: StageResult<Int>? = null
        var after = false

        val check = launch {
            result = Refresh.stage(60_000L) { delay(30_000); 7 }
            after = true
        }
        testScheduler.advanceTimeBy(1_000)
        check.cancelAndJoin()

        assertNull(result)
        assertFalse(after)
    }

    /** A cancellation raised by the work itself, with nobody cancelled, is a failure of the work. */
    @Test
    fun `a stage whose work reports a cancellation of its own has failed`() = runTest {
        val result = Refresh.stage<Int>(1_000L) { throw CancellationException("a child gave up") }

        assertTrue(result.toString(), result is StageResult.Failed)
    }

    // --- the wake after a stage that did not answer ---

    private fun aurora(minutes: Int) = PollResult(
        outcome = PollOutcome.NoGrid,
        next = PollPlan(delayMinutes = minutes, reason = PollingPolicy.Reason.DAYLIGHT),
    )

    @Test
    fun `a stage that answered asks for the wake it worked out`() {
        assertEquals(40, Refresh.wakeMinutes(StageResult.Done(40), retryMinutes = 15))
    }

    /**
     * A check that ran out of time has not learned that nothing is coming; it
     * has failed to find out. Left to ask for nothing, the next wake belonged
     * to whoever else spoke - the aurora schedule sleeping nine hours through
     * daylight, say - and the pass that check was about to find went by.
     */
    @Test
    fun `a stage cut off by its budget asks to be woken at the retry interval`() {
        assertEquals(15, Refresh.wakeMinutes(StageResult.TimedOut, retryMinutes = 15))

        val outcome = RefreshOutcome(
            aurora = aurora(540),
            passWakeMinutes = Refresh.wakeMinutes(StageResult.TimedOut, retryMinutes = 15),
            eventWakeMinutes = 720,
        )
        assertEquals(15, outcome.nextWakeMinutes(fallbackMinutes = 15))
    }

    /** The same for a stage that never got its turn, which is the same shortage of time. */
    @Test
    fun `a stage skipped for want of budget asks to be woken at the retry interval`() {
        assertEquals(15, Refresh.wakeMinutes(StageResult.Skipped, retryMinutes = 15))
    }

    /**
     * A stage that failed outright has not learned that nothing is coming
     * either. It used to ask for nothing, on the reasoning that the pollers
     * catch their own failures - but a cancellation a library throws while
     * the check is still running reaches here as a failure, and then the next
     * wake belonged to the aurora schedule alone, which can be a whole day.
     */
    @Test
    fun `a stage that failed outright asks to be woken at the retry interval`() {
        assertEquals(15, Refresh.wakeMinutes(StageResult.Failed(IOException("x")), retryMinutes = 15))
    }
}
