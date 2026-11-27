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

    /**
     * Before the first unlock, with before-unlock alerting off, nothing the
     * poll needs can be read, so the wake is skipped - and the end of it read
     * the settings to arm the next one, which throws while locked. The record
     * was left incomplete, so every such wake reported the one before as
     * killed at sixty seconds, and the provisional fifteen minutes stood.
     */
    @Test
    fun `a wake skipped while locked arms the next without reading the settings`() {
        val minutes = PollAlarm.afterWake(
            skippedLocked = true,
            settings = { throw IllegalStateException("credential-encrypted storage is locked") },
            outcome = null,
        )

        assertEquals(PollAlarm.LOCKED_WAKE_MINUTES, minutes)
    }

    /** And a wake that polled arms what the check says, from the settings as they are now. */
    @Test
    fun `a wake that polled arms as after any check`() {
        assertEquals(30, PollAlarm.afterWake(skippedLocked = false, settings = { located }, outcome = outcome(30)))
        assertNull(
            PollAlarm.afterWake(
                skippedLocked = false,
                settings = { located.copy(alertsEnabled = false) },
                outcome = outcome(30),
            ),
        )
    }

    // --- opening the app ---

    /** Elapsed realtime now, and the boot it belongs to. */
    private val elapsed = 5 * 86_400_000L
    private val boot = 1_800_000_000_000L - elapsed

    /** A wake armed asking for [asked] minutes, set for [dueInMillis] from now, in this boot. */
    private fun armed(asked: Int, dueInMillis: Long, bootInstant: Long = boot) = WakeRecord(
        atMillis = boot + elapsed - 60_000L,
        askedMinutes = asked,
        complete = true,
        bootInstantMillis = bootInstant,
        targetElapsedMillis = elapsed + dueInMillis,
    )

    private fun onOpen(settings: UserSettings, record: WakeRecord?) =
        PollAlarm.onOpen(settings, record, nowElapsedMillis = elapsed, bootInstantMillis = boot)

    /**
     * Opening the app makes sure a wake exists, and must not move one that
     * does. Arming the flat interval on every open replaced a wake asked for
     * two minutes from now, to announce a pass half an hour before its peak,
     * with one a quarter of an hour out or later. Armed again for its own
     * moment, it stays where it was.
     */
    @Test
    fun `opening the app with a wake due in two minutes keeps it at two minutes`() {
        assertEquals(
            PollAlarm.OnOpen.At(elapsed + 2 * minute),
            onOpen(located, armed(asked = 5, dueInMillis = 2 * minute)),
        )
    }

    /**
     * A force stop takes the alarm and, on Android 14 and below, leaves its
     * PendingIntent behind - so asking whether a wake was pending answered
     * yes, nothing was armed, and the schedule stayed dead until an open long
     * after the wake it missed. Nothing is asked any more: the record is
     * there, the alarm is not, and the answer is to arm. All a JVM test can
     * show is that the function says "arm at T"; that the alarm then exists is
     * AlarmManager's part, which only a phone can show.
     */
    @Test
    fun `opening the app after a force stop arms the wake that was lost`() {
        val record = armed(asked = 15, dueInMillis = 9 * minute)

        assertEquals(PollAlarm.OnOpen.At(record.targetElapsedMillis!!), onOpen(located, record))
    }

    /**
     * A wake whose moment has gone is overdue: the system is sitting on it -
     * app standby has deferred one of this app's by a year - or it was taken
     * by a force stop long ago. Either way it is armed for as soon as a wake
     * may be.
     */
    @Test
    fun `opening the app with a wake overdue arms it for half a minute from now`() {
        assertEquals(
            PollAlarm.OnOpen.At(elapsed + 30_000L),
            onOpen(located, armed(asked = 30, dueInMillis = -200 * minute)),
        )
    }

    /** First run, or a record from before targets were kept: as opening the app always did. */
    @Test
    fun `opening the app with no record arms the interval as before`() {
        assertEquals(PollAlarm.OnOpen.Fresh(located.pollIntervalMinutes), onOpen(located, null))
        assertEquals(
            PollAlarm.OnOpen.Fresh(located.pollIntervalMinutes),
            onOpen(located, armed(asked = 5, dueInMillis = 2 * minute).copy(targetElapsedMillis = null)),
        )
    }

    /**
     * Elapsed realtime starts again at zero on a reboot, so a target from the
     * last boot means nothing - read in this one it could be days ahead, and
     * arming for it would leave the schedule asleep for days.
     */
    @Test
    fun `opening the app ignores a record from another boot`() {
        val earlier = armed(asked = 5, dueInMillis = 3 * 86_400_000L, bootInstant = boot - 4 * 86_400_000L)

        assertEquals(PollAlarm.OnOpen.Fresh(located.pollIntervalMinutes), onOpen(located, earlier))
    }

    /** And one whose target is further off than its own request could have put it. */
    @Test
    fun `opening the app ignores a target its own request could not have set`() {
        assertEquals(
            PollAlarm.OnOpen.Fresh(located.pollIntervalMinutes),
            onOpen(located, armed(asked = 5, dueInMillis = 60 * minute)),
        )
    }

    @Test
    fun `opening the app arms nothing with alerts off`() {
        val off = located.copy(alertsEnabled = false)

        assertEquals(PollAlarm.OnOpen.Nothing, onOpen(off, null))
        assertEquals(PollAlarm.OnOpen.Nothing, onOpen(off, armed(asked = 5, dueInMillis = 2 * minute)))
    }
}
