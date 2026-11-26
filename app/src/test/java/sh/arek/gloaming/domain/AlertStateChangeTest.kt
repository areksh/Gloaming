package sh.arek.gloaming.domain

import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import sh.arek.gloaming.data.AlertState
import sh.arek.gloaming.data.Conditions

/**
 * What the writers that cannot be run here - the pass tracker, the receivers
 * behind the notification buttons, the boot receiver and the screen - do to the
 * alert state.
 *
 * Each is handed whatever the state is at the moment it writes, which is the
 * store's side of the bargain. Its own side is to change its own fields and no
 * others, so that an aurora alert, a pass announcement or a bookmark recorded a
 * moment earlier by somebody else is still there afterwards. Every test here
 * starts from a state with every field set and names exactly what may differ.
 */
class AlertStateChangeTest {

    private val alertAt = 1_817_197_223_000L

    /** Every field away from its default, as another writer might have left it. */
    private val busy = AlertState(
        lastAlertAt = 1_700_000_000_000,
        lastAlertProbability = 62,
        armed = false,
        lastPollAt = 1_700_000_100_000,
        lastProbability = 41,
        lastReadingAt = 1_700_000_090_000,
        lastError = "offline",
        lastFromAuroraWatch = true,
        lastPassPeakAt = 1_700_000_150_000,
        lastPassCatalogue = 25544,
        lastIssAlertAt = 1_700_000_160_000,
        lastBrightAlertAt = 1_700_000_170_000,
        lastTrainAlertAt = 1_700_000_180_000,
        nextPassCheckAt = 1_700_000_200_000,
        passCheckFingerprint = "0f1e2d3c4b5a69788796a5b4c3d2e1f0",
        announcedEvents = setOf("SolarEclipse|1700000000000|Tonight"),
        nextEventCheckAt = 1_700_000_300_000,
        eventCheckFingerprint = "f0e1d2c3b4a5968778695a4b3c2d1e0f",
        announcedComets = setOf("C/1995 O1 (Hale-Bopp)"),
        fadedComets = mapOf("C/2020 F3 (NEOWISE)" to 1_700_000_250_000),
        syncedEvents = setOf("SolarEclipse|1817197223000|42"),
        syncedDestination = sh.arek.gloaming.data.CalendarSync.OwnCalendar,
        pendingVerdict = """{"atMillis":$alertAt,"channel":"Aurora","probability":45}""",
        followingCatalogue = 20580,
        followingPeakAt = 1_700_000_400_000,
        followingRisesAt = 1_700_000_350_000,
    )

    /** The names of the fields that differ between two states. */
    private fun changed(before: AlertState, after: AlertState): Set<String> =
        AlertState::class.java.declaredFields
            .filterNot { it.isSynthetic || Modifier.isStatic(it.modifiers) }
            .onEach { it.isAccessible = true }
            .filter { it.get(before) != it.get(after) }
            .map { it.name }
            .toSet()

    private val following = setOf("followingCatalogue", "followingPeakAt", "followingRisesAt")

    /** The guard on the rest: a field left at its default could not be seen to change back. */
    @Test
    fun `the state these start from leaves no field at its default`() {
        val every = AlertState::class.java.declaredFields
            .filterNot { it.isSynthetic || Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()

        assertEquals(every, changed(AlertState(), busy))
    }

    @Test
    fun `asking for a pass to be followed sets the request and nothing else`() {
        val after = AlertStateChange.following(25544, 5L, 4L)(busy)

        assertEquals(following, changed(busy, after))
        assertEquals(25544, after.followingCatalogue)
        assertEquals(5L, after.followingPeakAt)
        assertEquals(4L, after.followingRisesAt)
    }

    @Test
    fun `a follow that is spent clears the request and nothing else`() {
        val after = AlertStateChange.notFollowing(busy)

        assertEquals(following, changed(busy, after))
        assertNull(after.followingCatalogue)
    }

    @Test
    fun `an answered question is cleared and nothing else`() {
        assertEquals(alertAt, Conditions.decode(busy.pendingVerdict)?.atMillis)

        val after = AlertStateChange.verdictGiven(alertAt)(busy)

        assertEquals(setOf("pendingVerdict"), changed(busy, after))
        assertNull(after.pendingVerdict)
    }

    /** An old notification's button must not answer for a newer alert. */
    @Test
    fun `an answer about another alert leaves the question that is waiting`() {
        val after = AlertStateChange.verdictGiven(alertAt - 86_400_000L)(busy)

        assertEquals(busy, after)
    }

    @Test
    fun `a calendar sync changes the record of rows and nothing else`() {
        val before = busy.syncedEvents
        val synced = CalendarSyncer.Synced(before + "LunarEclipse|1861855200000|7", busy.syncedDestination)
        val after = AlertStateChange.synced(before, synced)(busy)

        assertEquals(setOf("syncedEvents"), changed(busy, after))
    }

    /** Where the rows now are goes with them, or a later change of calendar cannot find the old ones. */
    @Test
    fun `a calendar sync records the calendar it wrote to`() {
        val other = sh.arek.gloaming.data.CalendarSync.entries.first { it != busy.syncedDestination }
        val after = AlertStateChange.synced(busy.syncedEvents, CalendarSyncer.Synced(busy.syncedEvents, other))(busy)

        assertEquals(other, after.syncedDestination)
        assertEquals(setOf("syncedDestination"), changed(busy, after))
    }

    /**
     * The screen and the calendar check both sync, and each talks to the
     * calendar provider between reading the record and writing it. A row the
     * other one recorded in that time has to survive: dropped from the record,
     * it is a calendar entry the app can never find again to take away.
     */
    @Test
    fun `a calendar sync keeps a row recorded by another sync meanwhile`() {
        val before = setOf("SolarEclipse|1817197223000|42", "Opposition|1820000000000|43")
        // This sync removed the opposition's row and wrote one for a comet.
        val after = setOf("SolarEclipse|1817197223000|42", "Comet|Comet 12P|44")
        // Meanwhile the other sync recorded a lunar eclipse.
        val meanwhile = busy.copy(syncedEvents = before + "LunarEclipse|1861855200000|7")

        val result = AlertStateChange.synced(before, CalendarSyncer.Synced(after, meanwhile.syncedDestination))(meanwhile)

        assertEquals(
            setOf(
                "SolarEclipse|1817197223000|42",
                "Comet|Comet 12P|44",
                "LunarEclipse|1861855200000|7",
            ),
            result.syncedEvents,
        )
    }
}
