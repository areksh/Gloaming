package sh.arek.gloaming.work

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.domain.PollOutcome
import sh.arek.gloaming.domain.PollPlan
import sh.arek.gloaming.domain.PollResult
import sh.arek.gloaming.domain.PollingPolicy

/**
 * The delay the scheduler actually asks for.
 *
 * Jitter exists to stop every install waking on the same boundary and arriving
 * at the CDN together. It must not double as a delay: the system already adds a
 * batching window of its own to an inexact alarm, and a jitter that only ever
 * pushes the wake later stacks on top of that. Spread around the requested time
 * de-aligns installs just as well and leaves the average where it was asked to
 * be.
 */
class PollAlarmTest {

    private val minute = 60_000L

    @Test
    fun `spreads either side of the requested interval rather than only later`() {
        val delays = (0 until 400).map { PollAlarm.delayMillis(30, Random(it)) }

        assertTrue("nothing landed early: the spread is one-sided", delays.any { it < 30 * minute })
        assertTrue("nothing landed late", delays.any { it > 30 * minute })
    }

    /** The spread is a de-aliasing measure, not a rescheduling one. */
    @Test
    fun `stays within an eighth of the interval`() {
        val spread = 30 * minute / 8

        for (seed in 0 until 400) {
            val delay = PollAlarm.delayMillis(30, Random(seed))
            assertTrue(
                "$delay is further than $spread from the requested interval",
                delay in (30 * minute - spread)..(30 * minute + spread),
            )
        }
    }

    /**
     * Storm mode aside, the shortest interval the policy asks for is five
     * minutes; a caller asking for less, or for nothing, must still produce a
     * wake in the future rather than one in the past.
     */
    @Test
    fun `never asks for a wake that has already passed`() {
        for (interval in listOf(0, -5, 1)) {
            for (seed in 0 until 50) {
                val delay = PollAlarm.delayMillis(interval, Random(seed))
                assertTrue("interval $interval produced $delay", delay > 0)
            }
        }
    }

    /** Same seed, same answer: the spread is random, not arbitrary. */
    /**
     * The provisional alarm is a safety net for a poll that died, not the
     * cadence. PollReceiver arms it before doing any work, and it is the one
     * left standing when a broadcast is killed part way through - so whatever
     * it asks for is what a *failing* phone retries at.
     *
     * Armed at the poll interval, as it used to be, a two minute setting turned
     * a killed poll into a retry every two minutes, each one repeating the work
     * that had just been killed. Measured on a Pixel 8a: eighteen polls in an
     * hour, none of which finished a pass check, at 95% CPU throughout.
     */
    @Test
    fun `the provisional wake damps a retry instead of repeating a short interval`() {
        assertEquals(15, PollAlarm.provisionalMinutes(2))
        assertEquals(15, PollAlarm.provisionalMinutes(1))
    }

    /** A phone that already polls slowly keeps its own spacing; the floor is a floor. */
    @Test
    fun `a longer interval keeps its own spacing`() {
        assertEquals(30, PollAlarm.provisionalMinutes(30))
        assertEquals(720, PollAlarm.provisionalMinutes(720))
    }

    @Test
    fun `is deterministic for a given source of randomness`() {
        assertEquals(PollAlarm.delayMillis(15, Random(7)), PollAlarm.delayMillis(15, Random(7)))
    }

    // --- whether there should be a wake at all ---

    private val located = UserSettings(latitude = 55.95, longitude = -3.19)

    private fun outcome(minutes: Int) = RefreshOutcome(
        aurora = PollResult(
            outcome = PollOutcome.AlertsDisabled,
            next = PollPlan(delayMinutes = minutes, reason = PollingPolicy.Reason.QUIET),
        ),
        passWakeMinutes = null,
        eventWakeMinutes = null,
    )

    /**
     * The one rule, and it is the pollers' own: with alerts off the aurora poll
     * answers "alerts disabled" and the pass and calendar checks go dormant,
     * whatever their own switches say, so a wake could only find that out and
     * go back to sleep.
     */
    @Test
    fun `a wake is wanted exactly while alerts are on`() {
        assertTrue(PollAlarm.wanted(located))
        assertFalse(PollAlarm.wanted(located.copy(alertsEnabled = false)))
        assertFalse(
            "the pass and calendar switches do not keep the checks alive on their own",
            PollAlarm.wanted(
                located.copy(alertsEnabled = false, passAlertsEnabled = true, eventAlertsEnabled = true),
            ),
        )
    }

    /**
     * The wake chain has to be something the switch can stop. A check from the
     * screen - pull to refresh, a saved position, the end of setup - used to
     * arm the next wake whatever the settings, and each wake armed the one
     * after it on the way out, so with alerts off one pull to refresh started
     * a chain of wakes that each found alerts disabled, until the next reboot.
     * And a poll in flight when the switch went off put back, in its `finally`,
     * the alarm the switch had just cancelled.
     */
    @Test
    fun `a check with alerts off leaves no wake behind`() {
        val off = located.copy(alertsEnabled = false)

        assertNull(PollAlarm.afterCheck(off, outcome(30)))
        assertNull("not even at the flat interval", PollAlarm.afterCheck(off, null))
    }

    @Test
    fun `a check with alerts on arms what the check asked for`() {
        assertEquals(30, PollAlarm.afterCheck(located, outcome(30)))
    }

    /** A check that got nowhere still leaves a schedule behind. */
    @Test
    fun `a check that returned nothing arms the flat interval`() {
        assertEquals(20, PollAlarm.afterCheck(located.copy(pollIntervalMinutes = 20), null))
    }

    // --- opening the app ---

    private val now = 1_800_000_000_000L

    /** Armed [minutesAgo] ago, asking for [asked] minutes, in this boot. */
    private fun armed(minutesAgo: Int, asked: Int) = WakeRecord(
        atMillis = now - minutesAgo * minute,
        askedMinutes = asked,
        complete = true,
        bootInstantMillis = now - 86_400_000L,
    )

    /**
     * Opening the app makes sure a wake exists, and that is all it is for.
     * Arming one regardless replaced whatever was pending with the flat
     * interval - and what was pending might be a wake asked for two minutes
     * from now, to announce a pass half an hour before its peak. Every open,
     * and every rotation, moved that to a quarter of an hour out or later.
     */
    @Test
    fun `opening the app leaves a pending wake alone`() {
        assertFalse(PollAlarm.armOnOpen(located, pending = true, armed(minutesAgo = 3, asked = 5), now))
    }

    /** First run, a force stop, a chain that was lost: the repair this is here for. */
    @Test
    fun `opening the app arms a wake when none is pending`() {
        assertTrue(PollAlarm.armOnOpen(located, pending = false, armed(minutesAgo = 3, asked = 5), now))
        assertTrue(PollAlarm.armOnOpen(located, pending = false, lastArmed = null, nowMillis = now))
    }

    @Test
    fun `opening the app arms nothing with alerts off, pending or not`() {
        val off = located.copy(alertsEnabled = false)

        assertFalse(PollAlarm.armOnOpen(off, pending = false, lastArmed = null, nowMillis = now))
        assertFalse(PollAlarm.armOnOpen(off, pending = true, armed(minutesAgo = 3, asked = 5), now))
    }

    /**
     * An alarm the system is sitting on is still listed as pending and looks
     * healthy; app standby has deferred one of this app's by a year. Arming on
     * every open used to dislodge it, by accident, and that part is kept on
     * purpose: a pending wake that is long past when it was asked for - by the
     * measure `WakeAudit` already uses for a late one - is replaced.
     */
    @Test
    fun `opening the app replaces a pending wake that is long overdue`() {
        assertTrue(PollAlarm.armOnOpen(located, pending = true, armed(minutesAgo = 200, asked = 30), now))
    }

    /** Late inside the band an inexact alarm ordinarily lands in is not overdue. */
    @Test
    fun `opening the app leaves a pending wake that is merely running late`() {
        assertFalse(PollAlarm.armOnOpen(located, pending = true, armed(minutesAgo = 55, asked = 30), now))
        // A one minute request delivered in three is twice over and unremarkable.
        assertFalse(PollAlarm.armOnOpen(located, pending = true, armed(minutesAgo = 3, asked = 1), now))
    }
}
