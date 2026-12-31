package sh.arek.gloaming.domain

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.astronomy.EventKind
import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.astronomy.Visibility
import sh.arek.gloaming.data.AlertState
import sh.arek.gloaming.data.QuietHours
import sh.arek.gloaming.data.CloudCover
import sh.arek.gloaming.data.UserSettings

/**
 * When to speak about something in the calendar.
 *
 * Everything here is pure: the same events, settings and state give the same
 * answer with no clock, no network and no Android.
 */
class EventPlannerTest {

    private val settings = UserSettings(latitude = 55.95, longitude = -3.19)

    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()

    private fun eclipse(
        from: String = "2027-08-02T08:11:11Z",
        at: String = "2027-08-02T09:00:23Z",
        until: String = "2027-08-02T09:51:31Z",
        visibility: Visibility = Visibility.Good,
    ) = SkyEvent(
        kind = EventKind.SolarEclipse,
        at = at(at),
        from = at(from),
        until = at(until),
        title = "Partial eclipse of the sun",
        detail = "27 per cent of the sun covered at maximum.",
        visibility = visibility,
    )

    private fun conjunction(
        at: String = "2026-11-16T01:50:43Z",
        visibility: Visibility = Visibility.Good,
    ) = SkyEvent(
        kind = EventKind.Conjunction,
        at = at(at),
        from = at(at),
        until = at(at),
        title = "Mars and Jupiter at their closest",
        detail = "1.2 degrees apart.",
        visibility = visibility,
    )

    private fun moonPhase(at: String = "2026-11-09T07:02:00Z") = SkyEvent(
        kind = EventKind.MoonPhase,
        at = at(at),
        from = at(at),
        until = at(at),
        title = "New moon",
        detail = "The darkest skies of the month.",
        visibility = Visibility.Good,
    )

    private fun decide(
        events: List<SkyEvent>,
        now: String,
        state: AlertState = AlertState(),
        user: UserSettings = settings,
        minuteOfDay: Int = 12 * 60,
        cloud: CloudCover? = null,
    ) = EventPlanner.decide(events, at(now), user, state, minuteOfDay, cloud)

    // --- what may interrupt at all ---

    /** Moon phases have no channel, so they can never reach a notification. */
    @Test
    fun `never announces a moon phase`() {
        val decision = decide(listOf(moonPhase()), "2026-11-09T06:00:00Z")

        assertEquals(EventPlanner.Decision.Nothing, decision)
    }

    /** Only what can actually be seen from here interrupts. */
    @Test
    fun `never announces an event that cannot be seen from here`() {
        val hidden = conjunction(visibility = Visibility.NotFromHere("below the horizon"))

        assertEquals(
            EventPlanner.Decision.Nothing,
            decide(listOf(hidden), "2026-11-16T00:50:00Z"),
        )
    }

    /** A marginal event is worth a line in the calendar and not worth waking for. */
    @Test
    fun `never announces a marginal event uninvited`() {
        val low = conjunction(visibility = Visibility.Marginal("only 7 degrees up"))

        assertEquals(
            EventPlanner.Decision.Nothing,
            decide(listOf(low), "2026-11-16T00:50:00Z"),
        )
    }

    /**
     * Unless it was asked for. A star is somebody saying "tell me anyway" about
     * the one thing the app was going to keep quiet about, and overruling that
     * would leave the control doing nothing on exactly the events somebody
     * would most want it for - a near-total eclipse low in a brightening sky.
     */
    @Test
    fun `announces a marginal event that has been starred`() {
        val low = conjunction(visibility = Visibility.Marginal("only 7 degrees up"))

        val decision = decide(
            listOf(low),
            "2026-11-16T01:00:00Z",
            user = settings.copy(starredEvents = setOf(EventPlanner.starKey(low))),
        )

        assertTrue(decision.toString(), decision is EventPlanner.Decision.Announce)
    }

    /**
     * A star still cannot lift something above the horizon. That is not a
     * judgement about whether it is worth the trouble - it is the ground.
     */
    @Test
    fun `a star cannot rescue what is below the horizon`() {
        val hidden = conjunction(visibility = Visibility.NotFromHere("below the horizon"))

        assertEquals(
            EventPlanner.Decision.Nothing,
            decide(
                listOf(hidden),
                "2026-11-16T00:50:00Z",
                user = settings.copy(starredEvents = setOf(EventPlanner.starKey(hidden))),
            ),
        )
    }

    /** With calendar alerts off, nothing in the calendar speaks. */
    @Test
    fun `says nothing when calendar alerts are switched off`() {
        val decision = decide(
            listOf(eclipse()),
            "2027-08-02T07:11:11Z",
            user = settings.copy(eventAlertsEnabled = false),
        )

        assertEquals(EventPlanner.Decision.Nothing, decision)
    }

    // --- the two leads ---

    /** An eclipse is worth planning around, so it gets days of notice. */
    @Test
    fun `gives an eclipse a heads up days ahead`() {
        val decision = decide(listOf(eclipse()), "2027-07-31T08:11:11Z")

        assertTrue(decision.toString(), decision is EventPlanner.Decision.Announce)
        assertEquals(
            EventPlanner.Phase.HeadsUp,
            (decision as EventPlanner.Decision.Announce).phase,
        )
    }

    /** And then again on the day, close enough to act on. */
    @Test
    fun `speaks again on the day`() {
        val told = AlertState(
            announcedEvents = setOf(EventPlanner.key(eclipse(), EventPlanner.Phase.HeadsUp)),
        )
        val decision = decide(listOf(eclipse()), "2027-08-02T07:30:00Z", state = told)

        assertEquals(
            EventPlanner.Phase.Tonight,
            (decision as EventPlanner.Decision.Announce).phase,
        )
    }

    /**
     * A conjunction is a look out of the window, not a trip. Two alerts for one
     * would be the surest way to have the channel muted.
     */
    @Test
    fun `gives a conjunction one alert and not two`() {
        val early = decide(listOf(conjunction()), "2026-11-14T01:50:00Z")

        assertEquals(EventPlanner.Decision.Nothing, early)

        val onTheNight = decide(listOf(conjunction()), "2026-11-16T01:00:00Z")
        assertEquals(
            EventPlanner.Phase.Tonight,
            (onTheNight as EventPlanner.Decision.Announce).phase,
        )
    }

    /**
     * Installed the day before an eclipse, a heads-up and an on-the-day alert
     * would arrive within hours of each other. Only the second is any use then.
     */
    @Test
    fun `skips the heads up when there is no longer time for it to be one`() {
        val decision = decide(listOf(eclipse()), "2027-08-02T06:00:00Z")

        assertEquals(EventPlanner.Decision.Nothing, decision)
    }

    /** Nothing is said twice. */
    @Test
    fun `does not repeat what it has already announced`() {
        val told = AlertState(
            announcedEvents = setOf(EventPlanner.key(eclipse(), EventPlanner.Phase.Tonight)),
        )
        val decision = decide(listOf(eclipse()), "2027-08-02T07:30:00Z", state = told)

        assertTrue(decision.toString(), decision is EventPlanner.Decision.AlreadyTold)
    }

    /** Once it is over there is nothing to say. */
    @Test
    fun `says nothing about an event that has finished`() {
        assertEquals(
            EventPlanner.Decision.Nothing,
            decide(listOf(eclipse()), "2027-08-02T10:30:00Z"),
        )
    }

    // --- the gates ---

    /**
     * The darkness gate is deliberately not applied here. A solar eclipse
     * happens in daylight by definition, and gating on the sun being down would
     * suppress every one of them. Whether a thing can be seen is already
     * settled by its own visibility verdict, computed per kind.
     */
    @Test
    fun `announces a solar eclipse in broad daylight`() {
        val decision = decide(listOf(eclipse()), "2027-08-02T07:30:00Z", minuteOfDay = 8 * 60)

        assertTrue(decision.toString(), decision is EventPlanner.Decision.Announce)
    }

    /** Cloud stops an on-the-day alert, because cloud stops the event being seen. */
    @Test
    fun `holds back an alert on the day when it is too cloudy`() {
        val decision = decide(
            listOf(eclipse()),
            "2027-08-02T07:30:00Z",
            cloud = CloudCover(total = 95, low = 90, mid = 40, high = 20),
        )

        assertTrue(decision.toString(), decision is EventPlanner.Decision.TooCloudy)
    }

    /**
     * Cloud does not stop a heads-up. A forecast two days out says nothing
     * useful about the sky, and the point of the notice is to let somebody
     * arrange to be somewhere.
     */
    @Test
    fun `gives the heads up regardless of tonight's cloud`() {
        val decision = decide(
            listOf(eclipse()),
            "2027-07-31T08:11:11Z",
            cloud = CloudCover(total = 95, low = 90, mid = 40, high = 20),
        )

        assertTrue(decision.toString(), decision is EventPlanner.Decision.Announce)
    }

    /** Mars at opposition on [at]: worth a look for three weeks either side. */
    private fun opposition(at: String) = SkyEvent(
        kind = EventKind.Opposition,
        at = at(at),
        from = at(at) - 21L * 24 * 3_600_000,
        until = at(at) + 21L * 24 * 3_600_000,
        title = "Mars at opposition",
        detail = "At its brightest for two years.",
        visibility = Visibility.Good,
    )

    /**
     * The earliest notice due is not the only one. An opposition's notice
     * stays due for the six weeks the planet is worth looking at, and under
     * cloud it is held back on every check of them - so taking only the
     * earliest meant a week of overcast silenced everything behind it,
     * including an eclipse's two days of warning, which cloud has no say over
     * and which is dropped for good twelve hours after it falls due.
     */
    @Test
    fun `a notice the cloud is holding does not stand in the way of one it is not`() {
        val events = listOf(opposition("2027-08-05T00:00:00Z"), eclipse())

        val decision = decide(
            events,
            // An hour after the eclipse's heads-up fell due, and a fortnight
            // after the opposition's notice did.
            "2027-07-31T08:11:11Z",
            cloud = CloudCover(total = 95, low = 90, mid = 40, high = 20),
        )

        assertEquals(
            EventPlanner.Decision.Announce(eclipse(), EventPlanner.Phase.HeadsUp),
            decision,
        )
    }

    /** With every notice due held by the same cloud, it says so about the first. */
    @Test
    fun `reports the cloud when it holds back everything due`() {
        val mars = opposition("2027-08-05T00:00:00Z")
        val events = listOf(mars, conjunction(at = "2027-07-31T09:00:00Z"))

        val decision = decide(
            events,
            "2027-07-31T08:11:11Z",
            cloud = CloudCover(total = 95, low = 90, mid = 40, high = 20),
        )

        assertEquals(EventPlanner.Decision.TooCloudy(mars), decision)
    }

    /** Under a clear sky the order is what it always was: the earliest due. */
    @Test
    fun `still says the earliest notice due when no cloud is in the way`() {
        val mars = opposition("2027-08-05T00:00:00Z")

        val decision = decide(listOf(eclipse(), mars), "2027-07-31T08:11:11Z")

        assertEquals(EventPlanner.Decision.Announce(mars, EventPlanner.Phase.Tonight), decision)
    }

    /**
     * Having said the one thing the cloud allowed, there is nothing to come
     * straight back for: what is left is still held, and the calendar is twelve
     * seconds of arithmetic to rebuild only to find that out.
     */
    @Test
    fun `does not come back at once for what the cloud still holds`() {
        val now = at("2027-07-31T08:11:11Z")
        val events = listOf(opposition("2027-08-05T00:00:00Z"), eclipse())
        val overcast = CloudCover(total = 95, low = 90, mid = 40, high = 20)
        val decision = EventPlanner.decide(events, now, settings, AlertState(), 12 * 60, overcast)
        val told = AlertState(
            announcedEvents = setOf(EventPlanner.key(eclipse(), EventPlanner.Phase.HeadsUp)),
        )

        val wake = EventPlanner.nextWake(decision, events, now, settings, told, overcast)

        assertTrue("came straight back for a notice still held", wake > now + 60 * 60_000L)
    }

    /** Quiet hours are honoured, the same as everywhere else. */
    @Test
    fun `stays quiet during quiet hours`() {
        val decision = decide(
            listOf(eclipse()),
            "2027-08-02T07:30:00Z",
            user = settings.copy(quietHours = QuietHours(23 * 60, 8 * 60)),
            minuteOfDay = 2 * 60,
        )

        assertTrue(decision.toString(), decision is EventPlanner.Decision.InQuietHours)
    }

    // --- coming back ---

    /**
     * The next wake is the next thing due, not a fixed cadence - and it is
     * asked for early, because an inexact alarm takes up to twice the interval
     * it was given and an eclipse notice that arrives after the eclipse is no
     * notice at all. See Delivery.
     */
    @Test
    fun `comes back in time for the next alert rather than exactly on it`() {
        val now = at("2027-07-31T04:00:00Z")
        val wake = EventPlanner.nextWake(EventPlanner.Decision.Nothing, listOf(eclipse()), now, settings, AlertState())

        val dueAt = at("2027-07-31T08:11:11Z")
        assertTrue("asked for the deadline itself", wake < dueAt)
        assertTrue("woke for no reason", wake > now)
        assertTrue(
            "the worst measured slack would still miss the notice",
            now + (wake - now) * 199 / 100 < dueAt,
        )
    }

    /**
     * Capped even so. A notice a month away is no reason to sleep for a month:
     * the calendar is recomputed when the location changes, and a wake costs
     * almost nothing next to being silent through one.
     */
    @Test
    fun `does not sleep past the cap waiting for something far off`() {
        val now = at("2027-07-01T00:00:00Z")
        val wake = EventPlanner.nextWake(EventPlanner.Decision.Nothing, listOf(eclipse()), now, settings, AlertState())

        assertEquals(now + EventPlanner.DORMANT_INTERVAL_MILLIS, wake)
    }

    /** With nothing ahead it still comes back, rather than going silent forever. */
    @Test
    fun `comes back eventually with an empty calendar`() {
        val now = at("2027-01-01T00:00:00Z")
        val wake = EventPlanner.nextWake(EventPlanner.Decision.Nothing, emptyList(), now, settings, AlertState())

        assertEquals(now + EventPlanner.DORMANT_INTERVAL_MILLIS, wake)
    }

    /**
     * Two notices can fall due on one check, and a check says one thing. The
     * second was then behind the clock, so "the soonest notice still ahead" did
     * not count it and the wake fell half a day out - past the end of a
     * conjunction that lasts an evening.
     */
    @Test
    fun `comes back at once when a second notice is already due`() {
        val now = at("2026-11-16T01:20:00Z")
        val first = conjunction(at = "2026-11-16T01:50:00Z")
        val second = conjunction(at = "2026-11-16T01:50:01Z")
        val events = listOf(first, second)

        val decision = EventPlanner.decide(events, now, settings, AlertState(), 12 * 60, null)
        val announced = decision as EventPlanner.Decision.Announce
        val told = AlertState(
            announcedEvents = setOf(EventPlanner.key(announced.event, announced.phase)),
        )

        val wake = EventPlanner.nextWake(decision, events, now, settings, told)

        assertEquals("slept on with a notice already due", now, wake)
    }

    /**
     * The bound on that: the wake at once follows an announcement and nothing
     * else, and every announcement is recorded, so there is one fewer notice
     * due each time. With the last of them said, the sleep is the ordinary one.
     */
    @Test
    fun `sleeps as usual once everything due has been said`() {
        val now = at("2026-11-16T01:20:00Z")
        val first = conjunction(at = "2026-11-16T01:50:00Z")
        val second = conjunction(at = "2026-11-16T01:50:01Z")
        val events = listOf(first, second)
        val told = AlertState(
            announcedEvents = setOf(
                EventPlanner.key(first, EventPlanner.Phase.Tonight),
                EventPlanner.key(second, EventPlanner.Phase.Tonight),
            ),
        )

        val wake = EventPlanner.nextWake(
            EventPlanner.Decision.Announce(second, EventPlanner.Phase.Tonight),
            events,
            now,
            settings,
            told,
        )

        assertEquals(now + EventPlanner.DORMANT_INTERVAL_MILLIS, wake)
    }

    /**
     * A notice the cloud is holding back stays due for as long as its event
     * lasts. Coming straight back for it would wake the phone every minute
     * under an overcast sky, so only an announcement earns the wake at once.
     */
    @Test
    fun `does not come back at once for a notice the cloud is holding`() {
        val now = at("2026-11-16T01:20:00Z")
        val events = listOf(conjunction(at = "2026-11-16T01:50:00Z"))
        val overcast = CloudCover(total = 100, low = 100, mid = 0, high = 0)

        val decision = EventPlanner.decide(events, now, settings, AlertState(), 12 * 60, overcast)
        assertTrue(decision.toString(), decision is EventPlanner.Decision.TooCloudy)

        val wake = EventPlanner.nextWake(decision, events, now, settings, AlertState())

        assertEquals(now + EventPlanner.DORMANT_INTERVAL_MILLIS, wake)
    }

    // --- keeping the record small ---

    /** The announced-keys record cannot grow without bound. */
    @Test
    fun `forgets what is long over`() {
        val old = EventPlanner.key(eclipse(), EventPlanner.Phase.Tonight)
        val kept = EventPlanner.prune(setOf(old), at("2027-09-30T00:00:00Z"))

        assertTrue(kept.toString(), kept.isEmpty())
    }

    /** But not what has only just happened, or the alert would repeat. */
    @Test
    fun `remembers what has just been announced`() {
        val recent = EventPlanner.key(eclipse(), EventPlanner.Phase.Tonight)
        val kept = EventPlanner.prune(setOf(recent), at("2027-08-02T12:00:00Z"))

        assertEquals(setOf(recent), kept)
    }

    /**
     * An opposition is on the calendar for three weeks after its date, so the
     * record of having announced it has to outlast that.
     *
     * The calendar keeps an entry while any part of it is still ahead rather
     * than only while its moment is, which is what lets an eclipse under way
     * stay on the screen. It also means the longest entries - an opposition,
     * a greatest brilliancy - are still there weeks after their date, and a
     * record forgotten sooner than that would announce one of them a second
     * time in the same season.
     */
    @Test
    fun `remembers an announcement for as long as the entry can last`() {
        val opposition = SkyEvent(
            kind = EventKind.Opposition,
            at = at("2026-01-10T08:29:31Z"),
            from = at("2025-12-20T08:29:31Z"),
            until = at("2026-01-31T08:29:31Z"),
            title = "Jupiter at its best for the year",
            detail = "Opposite the sun, so it is up all night.",
            visibility = Visibility.Good,
        )
        val key = EventPlanner.key(opposition, EventPlanner.Phase.Tonight)

        val kept = EventPlanner.prune(setOf(key), at("2026-01-30T20:00:00Z"))

        assertEquals(setOf(key), kept)
    }

    /** A key that cannot be read is dropped rather than kept forever. */
    @Test
    fun `drops a key it cannot parse`() {
        assertTrue(EventPlanner.prune(setOf("nonsense"), at("2027-08-02T12:00:00Z")).isEmpty())
    }

    /** The key names the event and the phase, so the two alerts are distinct. */
    @Test
    fun `keys the two phases apart`() {
        assertTrue(
            EventPlanner.key(eclipse(), EventPlanner.Phase.HeadsUp) !=
                EventPlanner.key(eclipse(), EventPlanner.Phase.Tonight),
        )
    }

    /** Nothing due means nothing due, not the first thing in the list. */
    @Test
    fun `finds nothing due when nothing is`() {
        assertNull(EventPlanner.due(listOf(eclipse()), at("2027-01-01T00:00:00Z"), settings, AlertState()))
    }

    // --- starring ---

    /** On by default, so the calendar is useful before anybody has curated it. */
    @Test
    fun `announces everything visible by default`() {
        val decision = decide(listOf(conjunction()), "2026-11-16T01:00:00Z")

        assertTrue(decision.toString(), decision is EventPlanner.Decision.Announce)
    }

    /** Turned off, an unstarred event is a line in the calendar and nothing more. */
    @Test
    fun `says nothing about an unstarred event when only starred ones may interrupt`() {
        val decision = decide(
            listOf(conjunction()),
            "2026-11-16T01:00:00Z",
            user = settings.copy(notifyAboutEveryEvent = false),
        )

        assertEquals(EventPlanner.Decision.Nothing, decision)
    }

    /** And a starred one still speaks. */
    @Test
    fun `announces a starred event when only starred ones may interrupt`() {
        val event = conjunction()
        val decision = decide(
            listOf(event),
            "2026-11-16T01:00:00Z",
            user = settings.copy(
                notifyAboutEveryEvent = false,
                starredEvents = setOf(EventPlanner.starKey(event)),
            ),
        )

        assertTrue(decision.toString(), decision is EventPlanner.Decision.Announce)
    }

    /** A star cannot rescue something that cannot be seen from here. */
    @Test
    fun `a star does not override the visibility verdict`() {
        val hidden = conjunction(visibility = Visibility.NotFromHere("below the horizon"))
        val decision = decide(
            listOf(hidden),
            "2026-11-16T01:00:00Z",
            user = settings.copy(starredEvents = setOf(EventPlanner.starKey(hidden))),
        )

        assertEquals(EventPlanner.Decision.Nothing, decision)
    }

    /**
     * Noctilucent conditions never reach the calendar, so there is nothing to
     * put a star on. Making them obey the filter would silence them for good
     * the moment somebody turned it on, for a reason they could never see.
     */
    @Test
    fun `still announces what could never have been starred`() {
        val nlc = SkyEvent(
            kind = EventKind.Noctilucent,
            at = at("2027-06-21T21:30:00Z"),
            from = at("2027-06-21T21:30:00Z"),
            until = at("2027-06-21T23:30:00Z"),
            title = "Good conditions for noctilucent clouds",
            detail = "Look low in the north.",
            visibility = Visibility.Good,
        )

        val decision = decide(
            listOf(nlc),
            "2027-06-21T21:00:00Z",
            user = settings.copy(notifyAboutEveryEvent = false),
        )

        assertTrue(decision.toString(), decision is EventPlanner.Decision.Announce)
    }

    /** The star key names the event and not the phase, or one star would be two. */
    @Test
    fun `keys a star to the event rather than to a notice about it`() {
        val event = eclipse()

        assertTrue(
            EventPlanner.key(event, EventPlanner.Phase.HeadsUp)
                .startsWith(EventPlanner.starKey(event)),
        )
        assertTrue(
            EventPlanner.key(event, EventPlanner.Phase.Tonight)
                .startsWith(EventPlanner.starKey(event)),
        )
    }

    /** A star on something long past is a preference about nothing. */
    @Test
    fun `forgets stars on events long gone`() {
        val old = EventPlanner.starKey(eclipse())

        assertTrue(EventPlanner.pruneStars(setOf(old), at("2027-09-30T00:00:00Z")).isEmpty())
        assertEquals(
            setOf(old),
            EventPlanner.pruneStars(setOf(old), at("2027-08-02T12:00:00Z")),
        )
    }

    // --- comets, whose moment moves ---

    private fun cometEvent(at: Long, title: String = "Comet C/1995 O1 (Hale-Bopp)") = SkyEvent(
        kind = EventKind.Comet,
        at = at,
        from = at - 30L * 24 * 60 * 60 * 1000,
        until = at + 30L * 24 * 60 * 60 * 1000,
        title = title,
        detail = "Magnitude 1.0, from 20 observers within the last few days.",
        visibility = Visibility.Good,
    )

    /**
     * What was said about a comet is remembered while the comet is followed and
     * let go with it, so that one which fades and comes back is new again.
     * Nothing else in the record is touched, and nor is a comet still followed.
     */
    @Test
    fun `lets go of what was said about a comet no longer followed`() {
        val followed = cometEvent(1_700_000_000_000, title = "Comet 12P/Pons-Brooks")
        val faded = cometEvent(1_700_000_000_000)
        val eclipseKey = EventPlanner.key(eclipse(), EventPlanner.Phase.HeadsUp)
        val keys = setOf(
            EventPlanner.key(followed, EventPlanner.Phase.HeadsUp),
            EventPlanner.key(faded, EventPlanner.Phase.HeadsUp),
            EventPlanner.key(faded, EventPlanner.Phase.Tonight),
            eclipseKey,
        )

        val kept = EventPlanner.releaseComets(keys, followed = listOf(followed))

        assertEquals(
            setOf(EventPlanner.key(followed, EventPlanner.Phase.HeadsUp), eclipseKey),
            kept,
        )
    }

    /**
     * Every other event has a moment fixed by orbital mechanics; a comet's is
     * invented by the calendar - the best night from now - and so moves every
     * time the calendar is recomputed. Keyed on time, a star would be lost
     * within a day of being set.
     */
    @Test
    fun `keys a comet by its name so a star survives recomputation`() {
        val tonight = cometEvent(1_700_000_000_000)
        val tomorrow = cometEvent(1_700_086_400_000)

        assertEquals(EventPlanner.starKey(tonight), EventPlanner.starKey(tomorrow))
    }

    @Test
    fun `still tells two different comets apart`() {
        val one = cometEvent(1_700_000_000_000, "Comet C/1995 O1 (Hale-Bopp)")
        val two = cometEvent(1_700_000_000_000, "Comet 220P/McNaught")

        assertTrue(EventPlanner.starKey(one) != EventPlanner.starKey(two))
    }

    /**
     * The other half of the same problem, and the worse one. A comet's key
     * carries a name where every other key carries a time, so the age check
     * finds nothing to parse - and dropping it would mean the comet was
     * announced afresh on every single wake.
     */
    @Test
    fun `keeps a comet in the announced record rather than forgetting it every wake`() {
        val key = EventPlanner.key(cometEvent(1_700_000_000_000), EventPlanner.Phase.Tonight)

        val kept = EventPlanner.prune(setOf(key), 1_700_000_000_000 + 400L * 24 * 60 * 60 * 1000)

        assertEquals(setOf(key), kept)
    }

    /** A starred comet survives the same pruning, for the same reason. */
    @Test
    fun `keeps a starred comet`() {
        val key = EventPlanner.starKey(cometEvent(1_700_000_000_000))

        assertEquals(setOf(key), EventPlanner.pruneStars(setOf(key), 1_900_000_000_000))
    }

    /** And a comet can still be starred, which is the point of all of it. */
    @Test
    fun `lets a comet be starred`() {
        assertTrue(EventPlanner.canBeStarred(cometEvent(1_700_000_000_000)))
    }

    /**
     * A notice that fell due inside quiet hours was simply lost: its moment is
     * in the past by the next wake, so it dropped out of the soonest-due
     * calculation entirely, and the wake fell twelve dormant hours later - long
     * after an eclipse that was still going on when the silence lifted.
     *
     * Quiet hours are a request not to be woken, not a request never to be
     * told about something that is still happening at breakfast.
     */
    @Test
    fun `comes back when quiet hours end for a notice they held back`() {
        // Quiet until 08:00 and it is 07:30. The eclipse notice fell due at
        // 07:11 and the eclipse itself runs until 09:51, so it is still on.
        val quiet = settings.copy(quietHours = QuietHours(23 * 60, 8 * 60))
        val now = at("2027-08-02T07:30:00Z")
        val decision = decide(
            listOf(eclipse()),
            "2027-08-02T07:30:00Z",
            user = quiet,
            minuteOfDay = 7 * 60 + 30,
        )
        assertTrue(decision.toString(), decision is EventPlanner.Decision.InQuietHours)

        val wake = EventPlanner.nextWake(decision, listOf(eclipse()), now, quiet, AlertState())

        // In time for 08:00 rather than exactly on it, so the wake lands while
        // the eclipse is still going rather than up to twice as far out.
        val lifts = at("2027-08-02T08:00:00Z")
        assertTrue("asked for 08:00 itself", wake < lifts)
        assertTrue("woke before there was anything to reconsider", wake > now)
        assertTrue(
            "the worst measured slack would still miss the lift",
            now + (wake - now) * 199 / 100 < lifts,
        )
    }

    /**
     * And it does not sleep past something else that falls due first. The end
     * of the silence is a floor on how long to wait, not a replacement for the
     * calendar.
     */
    @Test
    fun `still prefers a notice due before quiet hours end`() {
        val quiet = settings.copy(quietHours = QuietHours(23 * 60, 8 * 60))
        val now = at("2027-08-02T07:30:00Z")
        val held = eclipse()
        // A second eclipse whose own notice falls due at 07:45, inside the
        // silence but before it lifts.
        val sooner = eclipse(
            from = "2027-08-02T08:45:00Z",
            at = "2027-08-02T09:30:00Z",
            until = "2027-08-02T10:00:00Z",
        )
        val decision = decide(
            listOf(held, sooner),
            "2027-08-02T07:30:00Z",
            user = quiet,
            minuteOfDay = 7 * 60 + 30,
        )
        assertTrue(decision.toString(), decision is EventPlanner.Decision.InQuietHours)

        val wake = EventPlanner.nextWake(decision, listOf(held, sooner), now, quiet, AlertState())

        // Still the 07:45 notice rather than the 08:00 lift, and in time for it.
        val due = at("2027-08-02T07:45:00Z")
        val lifts = at("2027-08-02T08:00:00Z")
        assertTrue("slept past the notice due first", wake < due)
        assertTrue("took the lift instead of the notice", wake < Delivery.askAt(lifts, now))
        assertTrue(
            "the worst measured slack would still miss the notice",
            now + (wake - now) * 199 / 100 < due,
        )
    }

    private fun shower(at: String, title: String = "Geminids at their best") = SkyEvent(
        kind = EventKind.MeteorShower,
        at = at(at),
        from = at(at) - 6 * 3_600_000L,
        until = at(at) + 6 * 3_600_000L,
        title = title,
        detail = "Up to 150 an hour.",
        visibility = Visibility.Good,
    )

    /**
     * A shower is keyed by the moment of its best night, and that moment moved
     * when the peaks were corrected by nine hours: for the Geminids of 2026
     * from Edinburgh, from the night of the 13th to the night of the 14th. A
     * star put on it before then names a moment no event is at any more, so
     * the shower somebody asked to be told about was the one they were not.
     */
    @Test
    fun `a star on a shower follows it to the night its peak moved to`() {
        val old = "MeteorShower|${at("2026-12-14T02:15:00Z")}"
        val moved = shower("2026-12-15T02:15:02Z")

        val stars = EventPlanner.rekeyStars(setOf(old, "Conjunction|5"), listOf(conjunction(), moved))

        assertEquals(setOf(EventPlanner.starKey(moved), "Conjunction|5"), stars)
        assertTrue(EventPlanner.isStarred(moved, UserSettings(starredEvents = stars)))
    }

    @Test
    fun `a star that matches its event is left exactly as it is`() {
        val here = shower("2026-12-15T02:15:02Z")
        val stars = setOf(EventPlanner.starKey(here), "MeteorShower|${at("2026-08-13T01:00:00Z")}")

        // The other star is on a shower months away, which is no business of this one.
        assertEquals(stars, EventPlanner.rekeyStars(stars, listOf(here)))
    }

    /** Guessing between two is how a star ends up on the shower nobody chose. */
    @Test
    fun `a star with two showers in reach is not moved to either`() {
        val old = "MeteorShower|${at("2026-07-30T02:00:00Z")}"
        val one = shower("2026-07-30T22:00:00Z", "Southern Delta Aquariids at their best")
        val other = shower("2026-07-31T01:00:00Z", "Alpha Capricornids at their best")

        assertEquals(setOf(old), EventPlanner.rekeyStars(setOf(old), listOf(one, other)))
    }

    @Test
    fun `a star is not moved onto a shower that already has one, or one out of reach`() {
        val old = "MeteorShower|${at("2026-12-14T02:15:00Z")}"
        val moved = shower("2026-12-15T02:15:02Z")
        val far = shower("2026-12-17T02:15:00Z")

        val both = setOf(old, EventPlanner.starKey(moved))
        assertEquals(both, EventPlanner.rekeyStars(both, listOf(moved)))
        assertEquals(setOf(old), EventPlanner.rekeyStars(setOf(old), listOf(far)))
    }

    /** A day is the reach of a corrected shower peak, and of nothing else. */
    @Test
    fun `only a shower's star is moved as far as another night`() {
        val eclipseStar = "SolarEclipse|${at("2027-08-01T09:00:00Z")}"

        assertEquals(setOf(eclipseStar), EventPlanner.rekeyStars(setOf(eclipseStar), listOf(eclipse())))
        assertEquals(setOf("nonsense", "MeteorShower|soon"), EventPlanner.rekeyStars(setOf("nonsense", "MeteorShower|soon"), listOf(shower("2026-12-15T02:15:02Z"))))
    }

    private fun pairing(at: String, title: String) = conjunction().copy(at = at(at), title = title)

    /** The best moment is counted from dusk, so it moves with the observer. */
    @Test
    fun `a star follows any kind of event whose moment moved with the observer`() {
        val starred = pairing("2027-02-08T18:20:00Z", "The moon close to Venus")
        val here = pairing("2027-02-08T18:20:24Z", "The moon close to Venus")

        val stars = EventPlanner.rekeyStars(setOf(EventPlanner.starKey(starred)), listOf(here))

        assertEquals(setOf(EventPlanner.starKey(here)), stars)
    }

    @Test
    fun `with two on one night a star follows the one that moved a little`() {
        val starred = pairing("2027-02-08T18:20:00Z", "The moon close to Venus")
        val here = pairing("2027-02-08T18:20:24Z", "The moon close to Venus")
        val other = pairing("2027-02-08T18:40:24Z", "The moon close to Mars")

        val stars = EventPlanner.rekeyStars(setOf(EventPlanner.starKey(starred)), listOf(other, here))

        assertEquals(setOf(EventPlanner.starKey(here)), stars)
    }

    /** The moon passes one planet tonight and another tomorrow: they are two events. */
    @Test
    fun `a star on last night's conjunction does not pass to tonight's`() {
        val old = EventPlanner.starKey(pairing("2027-02-08T18:20:00Z", "The moon close to Venus"))
        val tonight = pairing("2027-02-09T18:20:00Z", "The moon close to Mars")

        assertEquals(setOf(old), EventPlanner.rekeyStars(setOf(old), listOf(tonight)))
    }

    /** A long journey can bring one event close to where the other was. */
    @Test
    fun `a star is not moved to the other event of a night after a longer journey`() {
        val starred = EventPlanner.starKey(pairing("2027-02-08T18:30:00Z", "The moon close to Mars"))
        val first = pairing("2027-02-08T18:27:00Z", "The moon close to Venus")
        val second = pairing("2027-02-08T18:37:00Z", "The moon close to Mars")

        assertEquals(setOf(starred), EventPlanner.rekeyStars(setOf(starred), listOf(first, second)))
    }

    /** Left behind, the older of two stars on one event would put the star back on by itself. */
    @Test
    fun `taking a star off takes off every star on that event and no other`() {
        val here = pairing("2027-02-08T18:20:24Z", "The moon close to Venus")
        val earlier = EventPlanner.starKey(pairing("2027-02-08T18:20:00Z", "The moon close to Venus"))
        val other = pairing("2027-03-08T18:20:00Z", "The moon close to Venus")

        val left = EventPlanner.unstar(
            setOf(earlier, EventPlanner.starKey(here), EventPlanner.starKey(other)),
            here,
            listOf(here, other),
        )

        assertEquals(setOf(EventPlanner.starKey(other)), left)
    }
}
