package sh.arek.gloaming.work

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.domain.EventPoller
import sh.arek.gloaming.domain.GateForecast
import sh.arek.gloaming.domain.PassPoller

/**
 * The poll runs inside a broadcast, and a broadcast that overruns is killed.
 *
 * Measured on a Pixel 8a: the process starts, the aurora poll is allowed 45
 * seconds on its own, the pass and calendar checks that follow it had no limit
 * at all, and the whole thing was killed at 61 seconds with nothing recorded.
 * These are the sums that stop that happening.
 */
class RefreshBudgetTest {

    @Test
    fun `a stage gets what it asked for when the budget is untouched`() {
        assertEquals(12_000L, Refresh.stageTimeout(remainingMillis = 40_000L, preferredMillis = 12_000L))
    }

    @Test
    fun `a stage gets only what is left when an earlier one ran long`() {
        assertEquals(3_000L, Refresh.stageTimeout(remainingMillis = 3_000L, preferredMillis = 12_000L))
    }

    @Test
    fun `a spent budget leaves a stage nothing rather than a negative timeout`() {
        assertEquals(0L, Refresh.stageTimeout(remainingMillis = -5_000L, preferredMillis = 12_000L))
    }

    /**
     * The point of the whole exercise: every stage's share has to fit inside
     * the broadcast limit together, or the last one is the one that never runs.
     */
    @Test
    fun `the three stages together fit inside the poll budget`() {
        val stages = Refresh.AURORA_MILLIS + Refresh.PASSES_MILLIS + Refresh.EVENTS_MILLIS
        assertTrue(
            "stages total ${stages}ms against a ${Refresh.POLL_BUDGET_MILLIS}ms budget",
            stages <= Refresh.POLL_BUDGET_MILLIS,
        )
    }

    /**
     * And the budget itself has to fit the limit, with room for the process
     * start that comes out of the same sixty seconds - six of them, measured
     * from `Start proc ... for broadcast` to the first line the poll logs.
     */
    @Test
    fun `the poll budget leaves headroom inside the broadcast limit`() {
        val broadcastLimit = 60_000L
        val processStart = 6_000L

        assertTrue(
            "budget ${Refresh.POLL_BUDGET_MILLIS}ms plus a ${processStart}ms start " +
                "against a ${broadcastLimit}ms limit",
            Refresh.POLL_BUDGET_MILLIS + processStart < broadcastLimit,
        )
    }

    /**
     * The event budget has to cover what the calendar actually costs, or it is
     * a number that only looks like a limit. Measured at 11.64s on a Pixel 8a,
     * where it ran straight through an eight second budget: the astronomy is a
     * tight loop and `withTimeout` has no suspension point to cancel at.
     */
    @Test
    fun `the event budget covers the measured cost of a calendar check`() {
        assertTrue(
            "events ${Refresh.EVENTS_MILLIS}ms against 11.64s measured",
            Refresh.EVENTS_MILLIS >= 11_640L,
        )
    }

    /**
     * The pass sweep and the calendar build are arithmetic no budget can cut
     * short, and the cloud forecast is asked for after them. Each stops short
     * of its stage's share by the forecast's allowance, so that one which uses
     * all of its time still leaves the forecast its turn inside the stage -
     * rather than the forecast's time coming out of the arithmetic's, which on
     * a slow Open-Meteo left neither finishing.
     */
    @Test
    fun `the sweep and the build leave the forecast its allowance inside their stages`() {
        val forecast = GateForecast.ALLOWANCE_MILLIS
        assertTrue(
            "sweep ${PassPoller.SCAN_BUDGET_MILLIS}ms + forecast ${forecast}ms " +
                "against a ${Refresh.PASSES_MILLIS}ms stage",
            PassPoller.SCAN_BUDGET_MILLIS + forecast <= Refresh.PASSES_MILLIS,
        )
        assertTrue(
            "build ${EventPoller.BUILD_BUDGET_MILLIS}ms + forecast ${forecast}ms " +
                "against a ${Refresh.EVENTS_MILLIS}ms stage",
            EventPoller.BUILD_BUDGET_MILLIS + forecast <= Refresh.EVENTS_MILLIS,
        )
    }

    /**
     * The comet document is fetched before the calendar is built, under an
     * allowance of its own, and the build's deadline counts from after it:
     * counted inside the build's, a slow round trip stopped a build that needs
     * twelve and a half of its fourteen seconds in Doze. So the calendar stage
     * has to hold all three.
     */
    @Test
    fun `the calendar stage holds the comets, the build and the forecast`() {
        val inStage = EventPoller.COMET_ALLOWANCE_MILLIS + EventPoller.BUILD_BUDGET_MILLIS +
            GateForecast.ALLOWANCE_MILLIS
        assertTrue(
            "comets ${EventPoller.COMET_ALLOWANCE_MILLIS}ms + build ${EventPoller.BUILD_BUDGET_MILLIS}ms + " +
                "forecast ${GateForecast.ALLOWANCE_MILLIS}ms against a ${Refresh.EVENTS_MILLIS}ms stage",
            inStage <= Refresh.EVENTS_MILLIS,
        )
    }

    /**
     * And the sweep is still given what the near hours cost on a phone left
     * idle, which is the phone a pass alert usually comes from. The whole
     * twelve-hour horizon measures over 45 seconds in Doze, where the CPU is
     * throttled, and the near three hours - the sweep that finds a pass about
     * to be announced - a quarter of that. A budget under it runs out on every
     * wake of the night, and no pass is announced at all.
     */
    @Test
    fun `the sweep budget covers the measured cost of the near hours in Doze`() {
        val wholeHorizonInDoze = 45_000L
        val nearHours = wholeHorizonInDoze / 4
        assertTrue(
            "sweep ${PassPoller.SCAN_BUDGET_MILLIS}ms against ${nearHours}ms for the near hours in Doze",
            PassPoller.SCAN_BUDGET_MILLIS >= nearHours + 2_000L,
        )
    }

    /**
     * An aurora alert may wait for its forecast for as long as the aurora
     * stage has - but only time the later stages would not miss. A check
     * that began late, behind another, has less than the three shares left,
     * and a ten-second wait for cloud would then come out of the sweep's and
     * the build's time, which they cannot do without.
     */
    @Test
    fun `the forecast's longer wait is only ever time the later stages can spare`() {
        assertEquals(
            Refresh.AURORA_MILLIS,
            Refresh.forecastShare(remainingMillis = Refresh.POLL_BUDGET_MILLIS, shareMillis = Refresh.AURORA_MILLIS),
        )
        // Twenty seconds spent waiting for the lock: twenty-five left, and the
        // two later stages want thirty-four of them.
        assertEquals(0L, Refresh.forecastShare(remainingMillis = 25_000L, shareMillis = Refresh.AURORA_MILLIS))
        // Five spent: forty left, six of them to spare.
        assertEquals(6_000L, Refresh.forecastShare(remainingMillis = 40_000L, shareMillis = Refresh.AURORA_MILLIS))
    }

    /** And the build is still given what a year of calendar measures. */
    @Test
    fun `the build budget covers the measured cost of a calendar`() {
        assertTrue(
            "build ${EventPoller.BUILD_BUDGET_MILLIS}ms against 12.5s measured in Doze",
            EventPoller.BUILD_BUDGET_MILLIS >= 12_500L,
        )
    }

    /**
     * A slow aurora fetch must not be able to eat the pass check's turn. Missing
     * a satellite pass is worse than carrying a reading a few minutes old.
     */
    @Test
    fun `the aurora stage cannot spend the whole budget`() {
        assertTrue(
            "aurora ${Refresh.AURORA_MILLIS}ms of a ${Refresh.POLL_BUDGET_MILLIS}ms budget",
            Refresh.AURORA_MILLIS < Refresh.POLL_BUDGET_MILLIS,
        )
    }
}
