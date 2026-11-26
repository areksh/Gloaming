package sh.arek.gloaming.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import sh.arek.gloaming.data.LocationCadence
import sh.arek.gloaming.data.LocationMode
import sh.arek.gloaming.data.UserSettings

class LocationRefreshTest {

    private val hour = 60L * 60 * 1000
    private val now = 1_800_000_000_000L

    /** Detected, every six hours, last refreshed seven hours ago: due. */
    private val due = UserSettings(
        locationMode = LocationMode.Automatic,
        locationCadence = LocationCadence.Every(6),
        locationUpdatedAt = now - 7 * hour,
    )

    private fun skip(
        settings: UserSettings = due,
        unlocked: Boolean = true,
        backgroundPermission: Boolean = true,
    ): RefreshSkip? = LocationRefresh.skip(settings, unlocked, backgroundPermission, now)

    @Test
    fun `skips while typed in`() {
        assertEquals(RefreshSkip.NotAutomatic, skip(due.copy(locationMode = LocationMode.Manual)))
    }

    @Test
    fun `skips a cadence that only runs when the app opens`() {
        assertEquals(
            RefreshSkip.NotBackground,
            skip(due.copy(locationCadence = LocationCadence.OnOpen)),
        )
        // The cadence is named ahead of a missing grant: it is the reason the
        // user can act on, and the grant does not matter for it.
        assertEquals(
            RefreshSkip.NotBackground,
            skip(due.copy(locationCadence = LocationCadence.OnOpen), backgroundPermission = false),
        )
    }

    @Test
    fun `skips before first unlock`() {
        assertEquals(RefreshSkip.Locked, skip(unlocked = false))
    }

    @Test
    fun `skips without the background permission`() {
        assertEquals(RefreshSkip.NoPermission, skip(backgroundPermission = false))
    }

    @Test
    fun `runs when an interval is due`() {
        assertNull(skip())
    }

    @Test
    fun `runs when the position has never been refreshed`() {
        assertNull(skip(due.copy(locationUpdatedAt = null)))
    }

    @Test
    fun `skips an interval not yet due`() {
        assertEquals(RefreshSkip.NotDue, skip(due.copy(locationUpdatedAt = now - 5 * hour)))
    }

    @Test
    fun `next refresh is the interval after the last one`() {
        val settings = due.copy(locationUpdatedAt = now - 2 * hour)

        assertEquals(now + 4 * hour, LocationRefresh.nextAt(settings, now))
    }

    /**
     * Never refreshed means overdue, not "a whole interval from whenever this
     * was asked": the latter pushed a 48 hour cadence's first refresh two days
     * out, and again on every save that re-armed it.
     */
    @Test
    fun `a never-refreshed interval tries soon`() {
        val settings = due.copy(
            locationCadence = LocationCadence.Every(48),
            locationUpdatedAt = null,
        )

        assertEquals(now + 15 * 60_000L, LocationRefresh.nextAt(settings, now))
    }

    @Test
    fun `never sooner than a quarter of an hour`() {
        val settings = due.copy(
            locationCadence = LocationCadence.Every(1),
            locationUpdatedAt = now - 2 * hour,
        )

        assertEquals(now + 15 * 60_000L, LocationRefresh.nextAt(settings, now))
    }

    @Test
    fun `no alarm for cadences that do not run in the background`() {
        assertNull(LocationRefresh.nextAt(due.copy(locationCadence = LocationCadence.OnOpen), now))
    }

    @Test
    fun `no alarm while typed in`() {
        assertNull(LocationRefresh.nextAt(due.copy(locationMode = LocationMode.Manual), now))
    }

    // --- keeping the alarm alive ---

    /**
     * The receiver arms this before it does any work, and replaces it with the
     * real one when it finishes. A wake only fires for a position that is due,
     * and for a due position the rule already answers a quarter of an hour: so
     * a refresh that dies part way - the process killed, the broadcast timed
     * out - is tried again then, where it used to leave no alarm at all and
     * the screen saying "every six hours" until the next reboot.
     */
    @Test
    fun `the alarm armed before a refresh runs is a quarter of an hour out`() {
        assertNull("this position is not due, so the test is about nothing", skip(due))

        assertEquals(now + 15 * 60_000L, LocationRefresh.nextAt(due, now))
    }

    /**
     * Opening the app arms the refresh again for the moment it was last armed
     * for. Pending, it is unchanged; taken by a force stop - whose leftover
     * PendingIntent used to read as pending, so nothing was armed - it is
     * back. The test can only show "arm at T"; that the alarm then exists is
     * AlarmManager's part.
     */
    @Test
    fun `opening the app arms the refresh for the moment it was armed for`() {
        val armedFor = now + 2 * hour

        assertEquals(armedFor, LocationRefresh.onOpenAt(due, recordedAt = armedFor, now = now))
    }

    /**
     * Not for a quarter of an hour from now, which is what an overdue position
     * asks for afresh: arming that on every open let somebody who opens the
     * app often keep pushing the refresh off.
     */
    @Test
    fun `opening the app again does not push a refresh further off`() {
        val armedFor = now + 5 * 60_000L

        assertEquals(armedFor, LocationRefresh.onOpenAt(due, recordedAt = armedFor, now = now))
    }

    /** Its moment gone and nothing delivered: as soon as a wake may be. */
    @Test
    fun `opening the app with the refresh overdue arms it for half a minute from now`() {
        assertEquals(now + 30_000L, LocationRefresh.onOpenAt(due, recordedAt = now - hour, now = now))
    }

    /** No record - a first run, or an install from before one was kept: as before. */
    @Test
    fun `opening the app with no record arms the refresh as it always did`() {
        assertEquals(LocationRefresh.nextAt(due, now), LocationRefresh.onOpenAt(due, recordedAt = null, now = now))
    }

    @Test
    fun `opening the app arms nothing for a cadence the background does not answer`() {
        val onOpen = due.copy(locationCadence = LocationCadence.OnOpen)
        val typed = due.copy(locationMode = LocationMode.Manual)

        assertNull(LocationRefresh.onOpenAt(onOpen, recordedAt = now + hour, now = now))
        assertNull(LocationRefresh.onOpenAt(typed, recordedAt = null, now = now))
    }

    // --- a save from a screen that has not seen the latest fix ---

    /** What the screen held when it last read the settings: a fix from yesterday. */
    private val screen = due.copy(
        latitude = 55.95,
        longitude = -3.19,
        locationUpdatedAt = now - 24 * hour,
        threshold = 40,
    )

    /** What is stored now: the background refresh found the phone somewhere else since. */
    private val stored = screen.copy(
        latitude = 57.48,
        longitude = -4.22,
        locationUpdatedAt = now - hour,
        threshold = 30,
    )

    @Test
    fun `a newer stored fix wins over the screen's older one`() {
        val saved = LocationRefresh.keepNewerFix(screen, stored)

        assertEquals(57.48, saved.latitude!!, 0.0)
        assertEquals(-4.22, saved.longitude!!, 0.0)
        assertEquals(now - hour, saved.locationUpdatedAt)
        // Everything else is what the screen is saving.
        assertEquals(40, saved.threshold)
    }

    @Test
    fun `a stored fix counts as newer than none at all`() {
        val saved = LocationRefresh.keepNewerFix(screen.copy(locationUpdatedAt = null), stored)

        assertEquals(57.48, saved.latitude!!, 0.0)
        assertEquals(now - hour, saved.locationUpdatedAt)
    }

    @Test
    fun `the screen's fix stands when it is as new or newer`() {
        val asOld = stored.copy(locationUpdatedAt = now - 24 * hour)
        val undated = stored.copy(locationUpdatedAt = null)

        assertEquals(screen, LocationRefresh.keepNewerFix(screen, asOld))
        assertEquals(screen, LocationRefresh.keepNewerFix(screen, undated))
    }

    /** A typed position is the user's answer, however recent the detected one. */
    @Test
    fun `a typed position is never replaced`() {
        val typed = screen.copy(locationMode = LocationMode.Manual, latitude = 51.5, longitude = -0.12)

        assertEquals(typed, LocationRefresh.keepNewerFix(typed, stored))
    }
}
