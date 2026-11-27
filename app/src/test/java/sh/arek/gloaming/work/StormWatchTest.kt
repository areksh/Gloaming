package sh.arek.gloaming.work

import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.domain.AlertDecision
import sh.arek.gloaming.domain.PollOutcome
import sh.arek.gloaming.domain.PollPlan
import sh.arek.gloaming.domain.PollResult
import sh.arek.gloaming.domain.PollingPolicy
import sh.arek.gloaming.domain.StormMode

/**
 * The live watch's loop: when it ends, and what it leaves on the screen when
 * somebody ends it.
 */
class StormWatchTest {

    private val every = StormMode.POLL_MINUTES * 60_000L
    private val hour = 60 * 60_000L

    private fun reading(probability: Int, storm: Boolean) = PollResult(
        outcome = PollOutcome.Quiet(probability, AlertDecision.RateLimited),
        next = PollPlan(delayMinutes = 5, reason = PollingPolicy.Reason.QUIET),
        storm = storm,
    )

    /**
     * Stopping the watch destroys the service, and the system takes its
     * notification down with it. A poll that was in flight at that moment
     * still came back with a reading, and the loop put it on the notification
     * - posting it again, after the service that owned it had gone, as an
     * ordinary ongoing notification that "Stop watching" could no longer
     * remove.
     *
     * The poll here stops the watch as it returns, which is the same thing
     * seen from inside: by the time there is a reading, nobody is watching.
     */
    @Test
    fun `a watch stopped while its poll was in flight shows nothing more`() = runTest {
        val shown = mutableListOf<PollResult>()
        var watch: Job? = null
        var ended: StormWatch.Ended? = null

        watch = launch {
            ended = StormWatch.run(
                capMillis = 3 * hour,
                now = { testScheduler.currentTime },
                poll = { watch?.cancel(); reading(70, storm = true) },
                manual = { false },
                show = { shown += it },
            )
        }
        advanceTimeBy(every)
        runCurrent()

        assertTrue("put a reading on a notification that had been taken down", shown.isEmpty())
        assertNull("went on to end the watch a second time", ended)
        assertTrue(watch.isCancelled)
    }

    @Test
    fun `shows each reading while the display goes on`() = runTest {
        val shown = mutableListOf<PollResult>()

        val watch = launch {
            StormWatch.run(
                capMillis = 3 * hour,
                now = { testScheduler.currentTime },
                poll = { reading(70, storm = true) },
                manual = { false },
                show = { shown += it },
            )
        }
        advanceTimeBy(3 * every)
        runCurrent()

        assertEquals(3, shown.size)
        watch.cancel()
    }

    @Test
    fun `ends when a poll finds the display over`() = runTest {
        val shown = mutableListOf<PollResult>()

        val ended = StormWatch.run(
            capMillis = 3 * hour,
            now = { testScheduler.currentTime },
            poll = { reading(20, storm = false) },
            manual = { false },
            show = { shown += it },
        )

        assertEquals(StormWatch.Ended.DisplayOver, ended)
        assertEquals("the last reading is still worth showing", 1, shown.size)
    }

    /** A watch the user asked for is theirs to end, whatever the sky says. */
    @Test
    fun `a watch the user started outlasts a quiet poll and ends at its cap`() = runTest {
        var polls = 0

        val ended = StormWatch.run(
            capMillis = hour,
            now = { testScheduler.currentTime },
            poll = { polls++; reading(20, storm = false) },
            manual = { true },
            show = {},
        )

        assertEquals(StormWatch.Ended.TimeLimit, ended)
        assertTrue("stopped at the first quiet poll", polls > 1)
    }

    /** A poll that failed says nothing about the sky, so it ends nothing. */
    @Test
    fun `a failed poll neither shows anything nor ends the watch`() = runTest {
        val shown = mutableListOf<PollResult>()
        var polls = 0

        val watch = launch {
            StormWatch.run(
                capMillis = 3 * hour,
                now = { testScheduler.currentTime },
                poll = { polls++; null },
                manual = { false },
                show = { shown += it },
            )
        }
        advanceTimeBy(3 * every)
        runCurrent()

        assertEquals(3, polls)
        assertTrue(shown.isEmpty())
        assertTrue(watch.isActive)
        watch.cancel()
    }

    // --- a poll that throws ---

    /**
     * The forecast the watch asks for before each poll was outside anything
     * that caught, and the watch runs in a scope with nothing to catch it
     * either: a forecast that threw - the settings unreadable, say - ended
     * the process. It costs only the forecast now, and the poll goes ahead.
     */
    @Test
    fun `a forecast that throws costs the watch only the forecast`() = runTest {
        val failures = mutableListOf<String>()

        val result = StormWatch.pollOnce(
            refreshCloud = { throw IllegalStateException("settings unreadable") },
            poll = { reading(70, storm = true) },
            onFailure = { what, _ -> failures += what },
        )

        assertEquals(reading(70, storm = true), result)
        assertEquals(listOf("storm forecast failed"), failures)
    }

    @Test
    fun `a poll that throws comes back as no reading`() = runTest {
        val result = StormWatch.pollOnce(
            refreshCloud = null,
            poll = { throw IllegalStateException("could not build the poller") },
            onFailure = { _, _ -> },
        )

        assertNull(result)
    }

    /**
     * The watch polls holding the one lock every check takes, and its fetches
     * used to run as long as the network kept them waiting - so the alarm's
     * check could wait out its whole budget behind one and skip everything.
     * A poll now gets no longer than a check's own aurora stage would.
     */
    @Test
    fun `a poll that hangs gives the lock back within the aurora stage's share`() = runTest {
        val lock = CheckLock()
        val failures = mutableListOf<String>()

        val result = lock.ifFree {
            StormWatch.pollOnce(
                refreshCloud = null,
                poll = { kotlinx.coroutines.delay(10 * 60_000L); reading(70, storm = true) },
                onFailure = { what, _ -> failures += what },
            )
        }

        assertNull(result)
        assertEquals(Refresh.AURORA_MILLIS, testScheduler.currentTime)
        assertEquals(listOf("storm poll timed out"), failures)
        assertEquals("the lock was not given back", 1, lock.ifFree { 1 })
    }
}
