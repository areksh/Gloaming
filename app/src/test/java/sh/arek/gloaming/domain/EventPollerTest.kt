package sh.arek.gloaming.domain

import java.time.Instant
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.astronomy.EventKind
import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.astronomy.Visibility
import sh.arek.gloaming.data.AlertState
import sh.arek.gloaming.data.AlertStateStore
import sh.arek.gloaming.data.CalendarSync
import sh.arek.gloaming.data.CloudCover
import sh.arek.gloaming.data.CometCache
import sh.arek.gloaming.data.CometRepository
import sh.arek.gloaming.data.FileManifestStore
import sh.arek.gloaming.data.ManifestRepository
import sh.arek.gloaming.data.SettingsStore
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.data.HourlyCover
import sh.arek.gloaming.data.WeatherSource
import sh.arek.gloaming.net.HttpFetcher
import sh.arek.gloaming.net.HttpResult

/**
 * The wake-by-wake behaviour of the sky calendar.
 *
 * The decisions belong to [EventPlannerTest]; what is only visible here is the
 * wiring - that a wake which is not a calendar check costs nothing, that an
 * event is announced once and remembered across wakes, and that the record of
 * what has been said does not grow forever.
 */
class EventPollerTest {

    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()

    private val eclipse = SkyEvent(
        kind = EventKind.SolarEclipse,
        at = at("2027-08-02T09:00:23Z"),
        from = at("2027-08-02T08:11:11Z"),
        until = at("2027-08-02T09:51:31Z"),
        title = "Partial eclipse of the sun",
        detail = "27 per cent of the sun covered at maximum.",
        visibility = Visibility.Good,
    )

    private class Settings(var value: UserSettings) : SettingsStore {
        override fun read() = value
        override fun write(settings: UserSettings) { value = settings }
    }

    private class State(var value: AlertState = AlertState()) : AlertStateStore {
        override fun read() = value
        override fun update(change: (AlertState) -> AlertState): AlertState =
            change(value).also { value = it }
    }

    private class Notifier : EventNotifier {
        val told = mutableListOf<Pair<SkyEvent, EventPlanner.Phase>>()
        val faded = mutableListOf<String>()
        override fun notifyEvent(event: SkyEvent, phase: EventPlanner.Phase) {
            told += event to phase
        }
        override fun notifyCometFaded(name: String) { faded += name }
    }

    /** No comet document at all, which is what most years look like anyway. */
    private object EmptyComets : CometCache {
        override fun read(): Pair<String, String?>? = null
        override fun write(body: String, etag: String?) = Unit
        override fun writtenAt(): Long? = null
    }

    private object Offline : HttpFetcher {
        override suspend fun get(url: String, etag: String?): HttpResult =
            throw java.io.IOException("no network in this test")
    }

    private object NoWeather : WeatherSource {
        override suspend fun cloudCover(base: String, lat: Double, lon: Double): CloudCover? = null
        override fun lastKnown(latitude: Double, longitude: Double): CloudCover? = null
        override fun forecast(latitude: Double, longitude: Double) = emptyList<HourlyCover>()
    }

    private val located = UserSettings(latitude = 55.95, longitude = -3.19)

    private fun poller(
        settings: Settings,
        state: State,
        notifier: Notifier,
        now: Long,
        events: List<SkyEvent> = listOf(eclipse),
        calls: MutableList<Long> = mutableListOf(),
        cometBody: String? = null,
        duringBuild: () -> Unit = {},
    ) = EventPoller(
        calendar = { _, _, from, _ -> calls += from; duringBuild(); events },
        comets = CometRepository(
            Offline,
            object : CometCache {
                override fun read() = cometBody?.let { it to null }
                override fun write(body: String, etag: String?) = Unit
                override fun writtenAt(): Long? = null
            },
        ),
        // Never reached: the cloud gate is off in these settings, so nothing
        // here goes near the network.
        manifests = ManifestRepository(
            http = Offline,
            store = FileManifestStore(java.io.File("build/tmp/eventpoller-test")),
            publicKey = ByteArray(32),
            manifestUrl = "https://sky.arek.sh/v1/index.json",
        ),
        weather = NoWeather,
        settings = settings,
        state = state,
        notifier = notifier,
        now = { now },
        localMinuteOfDay = { 12 * 60 },
    )

    @Test
    fun `announces an event once and remembers it`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val state = State()
        val notifier = Notifier()
        val now = at("2027-07-31T08:11:11Z")

        val first = poller(settings, state, notifier, now).poll()

        assertTrue(first.decision.toString(), first.decision is EventPlanner.Decision.Announce)
        assertEquals(1, notifier.told.size)
        assertTrue(state.value.announcedEvents.isNotEmpty())

        // The same wake again, with the recorded state carried over.
        state.value = state.value.copy(nextEventCheckAt = null)
        poller(settings, state, notifier, now).poll()

        assertEquals("announced twice", 1, notifier.told.size)
    }

    /**
     * Somebody who asked to be told only of what they starred, and starred a
     * shower before its peak was corrected by nine hours, has a star on the
     * night before the one the shower is now on. The check must still find it
     * theirs: nothing has to have opened the app in between for the star to
     * have been put right.
     */
    @Test
    fun `announces a starred shower whose best night has moved since it was starred`() = runTest {
        val shower = SkyEvent(
            kind = EventKind.MeteorShower,
            at = at("2026-12-15T02:15:02Z"),
            from = at("2026-12-14T17:00:00Z"),
            until = at("2026-12-15T07:00:00Z"),
            title = "Geminids at their best",
            detail = "Up to 150 an hour.",
            visibility = Visibility.Good,
        )
        val starredBefore = "MeteorShower|${at("2026-12-14T02:15:00Z")}"
        val settings = Settings(
            located.copy(
                cloudGateEnabled = false,
                notifyAboutEveryEvent = false,
                starredEvents = setOf(starredBefore),
            ),
        )
        val notifier = Notifier()

        poller(settings, State(), notifier, at("2026-12-14T18:00:00Z"), events = listOf(shower)).poll()

        assertEquals(listOf(shower), notifier.told.map { it.first })
        // The poller reads the settings and does not write them: the star as
        // stored is put right by the screen, when it is next opened.
        assertEquals(setOf(starredBefore), settings.value.starredEvents)
    }

    /** A calendar provider that fails whatever it is asked, as one that hangs and is killed does. */
    private object BrokenCalendar : CalendarWriter {
        override fun write(event: SkyEvent, destination: CalendarSync, rowId: String?): String? =
            throw IllegalStateException("the calendar provider went away")
        override fun remove(rowId: String) = throw IllegalStateException("the calendar provider went away")
        override fun discardOwnCalendar() = throw IllegalStateException("the calendar provider went away")
        override fun isPermitted(): Boolean = throw IllegalStateException("the calendar provider went away")
        override fun destinationName(destination: CalendarSync): String? = null
    }

    /**
     * The notice goes out, then the calendar is synced - round trips to a
     * provider that can hang - and only then was anything written down. A
     * check killed or failing in between had said it and not recorded it,
     * and the next check said it again.
     */
    @Test
    fun `a notice is on record before the calendar is synced`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val state = State()
        val notifier = Notifier()
        val now = at("2027-07-31T08:11:11Z")
        val poller = { at: Long ->
            EventPoller(
                calendar = { _, _, _, _ -> listOf(eclipse) },
                comets = CometRepository(Offline, EmptyComets),
                manifests = SignedManifest.repository(),
                weather = NoWeather,
                settings = settings,
                state = state,
                notifier = notifier,
                calendarWriter = BrokenCalendar,
                now = { at },
                localMinuteOfDay = { 12 * 60 },
            )
        }

        poller(now).poll()
        assertEquals(1, notifier.told.size)
        assertTrue("the notice was not recorded", state.value.announcedEvents.isNotEmpty())

        poller(now + EventPoller.RETRY_AFTER_NO_ANSWER_MILLIS).poll()
        assertEquals("said again", 1, notifier.told.size)
    }

    /** A wake that is not this poller's costs nothing at all - not even the calendar. */
    @Test
    fun `rests without recomputing the calendar when its moment has not come`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val now = at("2027-07-01T00:00:00Z")
        val state = State(
            AlertState(
                nextEventCheckAt = now + 3_600_000,
                eventCheckFingerprint = BookmarkFingerprint.events(settings.value, salt = ""),
            ),
        )
        val calls = mutableListOf<Long>()

        val result = poller(settings, state, Notifier(), now, calls = calls).poll()

        assertEquals(EventPlanner.Decision.Resting, result.decision)
        assertTrue(calls.toString(), calls.isEmpty())
    }

    /**
     * The moment asked for is only a reason to rest while the answers it was
     * worked out from still stand. Starring tonight's eclipse, moving, or
     * asking for more notice used to change nothing until the old bookmark ran
     * out, up to twelve hours later.
     */
    @Test
    fun `a moment asked for under other settings does not hold a check back`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false, eventAlertsEnabled = true))
        val state = State()
        val notifier = Notifier()
        // Twenty minutes before the eclipse's hour of notice falls due.
        val now = at("2027-08-02T06:51:11Z")

        // An earlier check, with an hour's notice asked for, leaves a bookmark.
        val earlier = poller(settings, state, notifier, now).poll()
        assertTrue(earlier.decision.toString(), earlier.decision !is EventPlanner.Decision.Announce)
        assertTrue(state.value.nextEventCheckAt!! > now + 60_000L)

        // Two hours' notice makes it due already.
        settings.value = settings.value.copy(eventAlertLeadMinutes = 120)
        val result = poller(settings, state, notifier, now + 60_000L).poll()

        assertTrue(
            "rested on a bookmark made for other settings: ${result.decision}",
            result.decision is EventPlanner.Decision.Announce,
        )
    }

    /** And with nothing changed, the bookmark the last check left still holds. */
    @Test
    fun `a moment asked for under the same settings still holds`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val state = State()
        val now = at("2027-08-02T06:51:11Z")
        val calls = mutableListOf<Long>()

        val earlier = poller(settings, state, Notifier(), now).poll()
        val result = poller(settings, state, Notifier(), now + 60_000L, calls = calls).poll()

        assertEquals(EventPlanner.Decision.Resting, result.decision)
        assertEquals(earlier.nextWakeAtMillis, result.nextWakeAtMillis)
        assertTrue(calls.toString(), calls.isEmpty())
    }

    /** Without a location there is nothing the calendar could be about. */
    @Test
    fun `stays dormant without a location`() = runTest {
        val state = State()
        val calls = mutableListOf<Long>()

        val result = poller(Settings(UserSettings()), state, Notifier(), at("2027-08-02T08:00:00Z"), calls = calls).poll()

        assertEquals(EventPlanner.Decision.Nothing, result.decision)
        assertTrue(calls.isEmpty())
    }

    /** Switched off, the calendar never speaks however good the event. */
    @Test
    fun `stays dormant when calendar alerts are off`() = runTest {
        val settings = Settings(located.copy(eventAlertsEnabled = false))
        val notifier = Notifier()

        val result = poller(settings, State(), notifier, at("2027-08-02T08:00:00Z")).poll()

        assertEquals(EventPlanner.Decision.Nothing, result.decision)
        assertTrue(notifier.told.isEmpty())
    }

    /**
     * The main switch stops calendar alerts too, whatever the calendar switch
     * says. `PollAlarm.wanted` arms no wake at all with alerts off on the
     * strength of this, so if the calendar switch ever comes to stand on its
     * own, that rule has to change in the same commit.
     */
    @Test
    fun `stays dormant with alerts off even though calendar alerts are on`() = runTest {
        val settings = Settings(located.copy(alertsEnabled = false, eventAlertsEnabled = true))
        val notifier = Notifier()
        val calls = mutableListOf<Long>()

        val result = poller(settings, State(), notifier, at("2027-08-02T08:00:00Z"), calls = calls).poll()

        assertEquals(EventPlanner.Decision.Nothing, result.decision)
        assertTrue(notifier.told.isEmpty())
        assertTrue(calls.isEmpty())
    }

    /** A calendar that throws must not end the schedule. */
    @Test
    fun `records a failure and still asks to come back`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val now = at("2027-08-02T08:00:00Z")
        val poller = EventPoller(
            calendar = { _, _, _, _ -> throw IllegalStateException("ephemeris exploded") },
            comets = CometRepository(Offline, EmptyComets),
            manifests = ManifestRepository(
                http = Offline,
                store = FileManifestStore(java.io.File("build/tmp/eventpoller-test")),
                publicKey = ByteArray(32),
                manifestUrl = "https://sky.arek.sh/v1/index.json",
            ),
            weather = NoWeather,
            settings = settings,
            state = State(),
            notifier = Notifier(),
            now = { now },
            localMinuteOfDay = { 12 * 60 },
        )

        val result = poller.poll()

        assertEquals("ephemeris exploded", result.failure)
        assertTrue(result.nextWakeAtMillis > now)
        // And soon, not the dormant half day. A throw is not the same answer as
        // an empty calendar, even though both come back as Decision.Nothing:
        // one knows there is nothing coming and the other failed to find out.
        // Sleeping twelve hours on a failure hides every notice in between.
        assertTrue(
            "slept the dormant interval on a failure",
            result.nextWakeAtMillis < now + EventPlanner.DORMANT_INTERVAL_MILLIS / 4,
        )
    }

    // --- a check that is cut off ---

    /** A poller with the cloud gate on and a forecast it has to fetch. */
    private fun gatedPoller(
        state: State,
        notifier: Notifier,
        weather: WeatherSource,
        now: Long,
        duringBuild: () -> Unit = {},
    ) = EventPoller(
        calendar = { _, _, _, _ -> duringBuild(); listOf(eclipse) },
        comets = CometRepository(Offline, EmptyComets),
        manifests = SignedManifest.repository(),
        weather = weather,
        settings = Settings(located.copy(cloudGateEnabled = true, cloudTolerance = 50)),
        state = state,
        notifier = notifier,
        now = { now },
        localMinuteOfDay = { 12 * 60 },
    )

    /**
     * Open-Meteo slow or hanging used to cost every calendar notice. The
     * forecast was fetched before the build, so the eighteen seconds it took
     * came out of the build's allowance, and a year of calendar - twelve
     * seconds of arithmetic on a woken Pixel 8a - could no longer finish in
     * what was left. The build stopped itself and the check failed, on every
     * wake until the forecast came back.
     *
     * Here the build costs its twelve seconds on a clock it shares with the
     * forecast's, and stops itself as the real one does when told to.
     */
    @Test
    fun `a forecast that takes eighteen seconds does not cost the notice the build earned`() = runTest {
        val notifier = Notifier()
        val weather = SlowSky(takesMillis = 18_000L, cover = CloudCover(total = 100, low = 100, mid = 0, high = 0))
        val start = at("2027-08-02T07:41:11Z")
        var computing = 0L
        val poller = EventPoller(
            calendar = { _, _, _, shouldStop ->
                computing += 12_000L
                if (shouldStop()) throw IllegalStateException("the build ran out of time")
                listOf(eclipse)
            },
            comets = CometRepository(Offline, EmptyComets),
            manifests = SignedManifest.repository(),
            weather = weather,
            settings = Settings(located.copy(cloudGateEnabled = true, cloudTolerance = 50)),
            state = State(),
            notifier = notifier,
            now = { start + testScheduler.currentTime + computing },
            localMinuteOfDay = { 12 * 60 },
        )

        val result = poller.poll()

        assertTrue(
            "${result.decision}: ${result.failure}",
            result.decision is EventPlanner.Decision.Announce,
        )
        assertEquals(1, notifier.told.size)
    }

    /**
     * The comets are fetched before the calendar is built, and the build's
     * deadline used to be counted from before that fetch. A year of calendar
     * takes twelve and a half seconds in Doze against fourteen, so a comet
     * round trip of more than a second and a half stopped the build, and the
     * check failed and came back every fifteen minutes for as long as the
     * network stayed slow.
     *
     * Here the comet document takes five seconds to come and the build twelve,
     * on one clock.
     */
    @Test
    fun `a comet fetch that takes five seconds does not stop a build that needs twelve`() = runTest {
        val start = at("2027-07-31T08:11:11Z")
        var computing = 0L
        val slowComets = object : HttpFetcher {
            override suspend fun get(url: String, etag: String?): HttpResult {
                kotlinx.coroutines.delay(5_000L)
                return HttpResult.NotModified
            }
        }
        val notifier = Notifier()
        val poller = EventPoller(
            calendar = { _, _, _, shouldStop ->
                computing += 12_000L
                if (shouldStop()) throw IllegalStateException("the build ran out of time")
                listOf(eclipse)
            },
            comets = CometRepository(slowComets, EmptyComets),
            manifests = SignedManifest.naming(mapOf("comets" to "https://sky.arek.sh/v1/comets.json")),
            weather = NoWeather,
            settings = Settings(located.copy(cloudGateEnabled = false)),
            state = State(),
            notifier = notifier,
            now = { start + testScheduler.currentTime + computing },
            localMinuteOfDay = { 12 * 60 },
        )

        val result = poller.poll()

        assertEquals(null, result.failure)
        assertTrue(result.decision.toString(), result.decision is EventPlanner.Decision.Announce)
        assertEquals(1, notifier.told.size)
    }

    /**
     * And nothing due tonight asks for no forecast at all: it is a request to
     * a third party carrying the position, worth making only for a notice it
     * could hold back.
     */
    @Test
    fun `asks for no forecast when nothing is due tonight`() = runTest {
        val notifier = Notifier()
        val weather = FetchedSky(CloudCover(total = 100, low = 100, mid = 0, high = 0))

        // Midwinter, months before the eclipse, and too dark for noctilucent cloud.
        gatedPoller(State(), notifier, weather, at("2027-01-15T12:00:00Z")).poll()

        assertTrue(notifier.told.toString(), notifier.told.isEmpty())
        assertEquals("forecasts asked for", 0, weather.asked)
    }

    /**
     * The check runs under a budget and a year of calendar takes twelve
     * seconds to build, with nothing in it the budget can interrupt. When the
     * build runs past it, everything after happens in a cancelled coroutine,
     * where a fetch fails at once. Fetched there, the forecast could not be
     * had on a slow night, "no forecast" means announce, and the cloud gate
     * was skipped without a word.
     *
     * The build stops short of the budget to leave the forecast its time, and
     * when it overruns all the same the forecast is still waited for, for that
     * time and no longer - so the notice still goes out or is held on that
     * wake, rather than the whole check being thrown away each time the phone
     * is slow.
     */
    @Test
    fun `a build that outlasts the budget still has the cloud to judge by`() {
        val notifier = Notifier()
        val weather = FetchedSky(CloudCover(total = 100, low = 100, mid = 0, high = 0))
        val budget = CheckBudget()
        // Half an hour into the eclipse's hour of notice.
        val now = at("2027-08-02T07:41:11Z")

        val result = budget.run {
            gatedPoller(State(), notifier, weather, now, duringBuild = budget::outlast).poll()
        }

        assertEquals(
            "TooCloudy after 1 forecast fetched",
            "${result?.decision?.javaClass?.simpleName} after ${weather.asked} forecast fetched",
        )
        assertTrue(notifier.told.isEmpty())
    }

    /** And under a clear sky the same slow build still ends in the notice. */
    @Test
    fun `a build that outlasts the budget still announces under a clear sky`() {
        val notifier = Notifier()
        val state = State()
        val weather = FetchedSky(CloudCover(total = 5, low = 0, mid = 0, high = 5))
        val budget = CheckBudget()
        val now = at("2027-08-02T07:41:11Z")

        val result = budget.run {
            gatedPoller(state, notifier, weather, now, duringBuild = budget::outlast).poll()
        }

        assertTrue(result?.decision.toString(), result?.decision is EventPlanner.Decision.Announce)
        assertEquals(1, notifier.told.size)
        assertTrue(state.value.announcedEvents.isNotEmpty())
    }

    /**
     * A check that is cancelled while it waits for the forecast is a check
     * whose arithmetic ran past its budget, or whose screen went away. Read as
     * a failure, the cancelled fetch became "no forecast" - which announces -
     * and the check went on to speak without the gate. The forecast is waited
     * for regardless, for its own allowance, and the gate holds.
     */
    @Test
    fun `a check cancelled while it waits for the forecast still judges by it`() = runTest {
        val notifier = Notifier()
        val state = State()
        val weather = SlowSky(takesMillis = 1_000L, cover = CloudCover(total = 100, low = 100, mid = 0, high = 0))

        val check = launch { gatedPoller(state, notifier, weather, at("2027-08-02T07:41:11Z")).poll() }
        kotlinx.coroutines.delay(500)
        check.cancel()
        check.join()

        assertEquals("forecasts asked for", 1, weather.asked)
        assertTrue("decided nothing", state.value.nextEventCheckAt != null)
        assertTrue(notifier.told.toString(), notifier.told.isEmpty())
    }

    /**
     * A year of calendar takes twelve seconds to build, between this poller
     * reading the state and recording what it did. Whatever else wrote to the
     * state in that time - an aurora alert going out from the live watch, a
     * pass announced, a follow asked for from a notification - must still be
     * there afterwards, and was not: the whole state went back as it was read.
     */
    @Test
    fun `leaves alone what another writer changed while the calendar was built`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val state = State()
        val notifier = Notifier()
        val now = at("2027-07-31T08:11:11Z")
        val elsewhere = {
            state.value = state.value.copy(
                armed = false,
                lastAlertAt = 42L,
                lastPassPeakAt = 43L,
                followingCatalogue = 25544,
                syncedEvents = setOf("LunarEclipse|1861855200000|7"),
            )
        }

        poller(settings, state, notifier, now, duringBuild = elsewhere).poll()

        assertFalse(state.value.armed)
        assertEquals(42L, state.value.lastAlertAt)
        assertEquals(43L, state.value.lastPassPeakAt)
        assertEquals(25544, state.value.followingCatalogue)
        assertEquals(setOf("LunarEclipse|1861855200000|7"), state.value.syncedEvents)
        // And its own are still recorded.
        assertEquals(1, notifier.told.size)
        assertTrue(state.value.announcedEvents.isNotEmpty())
        assertTrue(state.value.nextEventCheckAt != null)
    }

    /** What was announced long ago is forgotten, so the record stays small. */
    @Test
    fun `forgets old announcements`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val state = State(
            AlertState(announcedEvents = setOf("SolarEclipse|1000000000000|Tonight")),
        )

        poller(settings, state, Notifier(), at("2027-07-31T08:11:11Z")).poll()

        assertTrue(
            state.value.announcedEvents.toString(),
            state.value.announcedEvents.none { it.contains("1000000000000") },
        )
    }

    /**
     * Two notices due on one check, start to finish: one on this wake, a wake
     * at once for the other, and then the ordinary sleep. The bookmark written
     * after the first is the wake itself, so the second check is not Resting.
     */
    @Test
    fun `says two notices due together on two wakes a moment apart`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val state = State()
        val notifier = Notifier()
        val now = at("2026-11-16T01:20:00Z")
        val pair = listOf("2026-11-16T01:50:00Z", "2026-11-16T01:50:01Z").map {
            SkyEvent(
                kind = EventKind.Conjunction,
                at = at(it),
                from = at(it),
                until = at(it),
                title = "Mars and Jupiter at their closest",
                detail = "1.2 degrees apart.",
                visibility = Visibility.Good,
            )
        }

        val first = poller(settings, state, notifier, now, events = pair).poll()
        assertEquals(1, notifier.told.size)
        assertEquals("did not come straight back for the second", now, first.nextWakeAtMillis)

        val second = poller(settings, state, notifier, now + 60_000L, events = pair).poll()
        assertEquals(pair, notifier.told.map { it.first })
        assertTrue(
            "came straight back with nothing left to say",
            second.nextWakeAtMillis > now + 60 * 60_000L,
        )
    }

    // --- comets ---

    /**
     * A comet document with one comet bright enough to be worth announcing:
     * Hale-Bopp's real elements, with the absolute magnitude that made it the
     * spectacle it actually was.
     */
    private fun cometBody(magnitudeH: Double = -1.0, name: String = "C/1995 O1 (Hale-Bopp)") =
        """
        {"schema":1,"updated":1,"comets":[
          {"key":"J95O010","name":"$name","q":0.9141695106942098,"e":0.9951306139219294,
           "i":89.43017886941958,"node":282.470593486876,"peri":130.5872422543277,
           "perihelion_jd_tt":2450539.633093244,"magnitude_h":$magnitudeH,"slope":4.0,
           "observed":null}]}
        """.trimIndent()

    /** A document that is there, and has no comet worth anything in it. */
    private val noComets = """{"schema":1,"updated":1,"comets":[]}"""

    /** A comet in the document reaches the planner exactly like anything else. */
    @Test
    fun `puts a comet from the document into the calendar it plans over`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val now = at("1997-03-20T20:00:00Z")

        val result = poller(
            settings, State(), Notifier(), now,
            events = emptyList(),
            cometBody = cometBody(),
        ).poll()

        // Nothing is announced - an unmeasured comet is marginal, and marginal
        // only interrupts when starred - but the schedule proves it was seen.
        assertTrue(result.decision.toString(), result.decision !is EventPlanner.Decision.Announce)
        assertTrue(result.nextWakeAtMillis > now)
    }

    /**
     * The closing half of a story the app started.
     *
     * A comet the app has spoken about leaves the list either by fading below
     * the threshold or by dropping out of the published document, and both mean
     * the same thing to somebody who was told to go and look.
     */
    @Test
    fun `says goodbye once when an announced comet stops being worth it`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val state = State(AlertState(announcedComets = setOf("C/1995 O1 (Hale-Bopp)")))
        val notifier = Notifier()
        val now = at("1997-03-20T20:00:00Z")

        poller(settings, state, notifier, now, events = emptyList(), cometBody = noComets).poll()

        assertEquals(listOf("C/1995 O1 (Hale-Bopp)"), notifier.faded)
        assertTrue(state.value.announcedComets.isEmpty())

        // And not again on the next wake, because the name went with the notice.
        val second = Notifier()
        poller(settings, state, second, now + 1, events = emptyList(), cometBody = noComets).poll()
        assertTrue(second.faded.isEmpty())
    }

    /** A comet still in the list is not eulogised. */
    @Test
    fun `keeps quiet about a comet that is still up`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val state = State(AlertState(announcedComets = setOf("C/1995 O1 (Hale-Bopp)")))
        val notifier = Notifier()

        poller(
            settings, state, notifier, at("1997-03-20T20:00:00Z"),
            events = emptyList(),
            cometBody = cometBody(),
        ).poll()

        assertTrue(notifier.faded.isEmpty())
        assertEquals(setOf("C/1995 O1 (Hale-Bopp)"), state.value.announcedComets)
    }

    private val haleBopp = "C/1995 O1 (Hale-Bopp)"
    private val haleBoppKeys = EventPlanner.Phase.entries.map { "Comet|Comet $haleBopp|$it" }.toSet()

    /** Starred, so that an unmeasured comet - marginal - is one the app speaks about. */
    private val watchingHaleBopp = located.copy(
        cloudGateEnabled = false,
        starredEvents = setOf("Comet|Comet $haleBopp"),
    )

    /**
     * The fade notice says "this is the last you will hear of it unless it
     * brightens again", and the second half was not true. What had been said
     * about a comet was remembered for ever, so one that came back - a fade is
     * no more than its last measurement growing old, and the next measurement
     * undoes it - was passed over as already told, permanently.
     *
     * This is the state a phone is left in by that: the comet's notices on
     * record, and the comet itself no longer followed because its goodbye has
     * been said.
     */
    @Test
    fun `announces a comet again once it comes back from having faded`() = runTest {
        val settings = Settings(watchingHaleBopp)
        val state = State(AlertState(announcedEvents = haleBoppKeys))
        val notifier = Notifier()

        val result = poller(
            settings, state, notifier, at("1997-03-20T20:00:00Z"),
            events = emptyList(),
            cometBody = cometBody(),
        ).poll()

        assertTrue(result.decision.toString(), result.decision is EventPlanner.Decision.Announce)
        assertEquals(1, notifier.told.size)
        assertEquals(setOf(haleBopp), state.value.announcedComets)
    }

    /** The other half of the same thing: while it is followed, once is enough. */
    @Test
    fun `does not announce a comet again while it is still being followed`() = runTest {
        val settings = Settings(watchingHaleBopp)
        val state = State(
            AlertState(announcedEvents = haleBoppKeys, announcedComets = setOf(haleBopp)),
        )
        val notifier = Notifier()

        val result = poller(
            settings, state, notifier, at("1997-03-20T20:00:00Z"),
            events = emptyList(),
            cometBody = cometBody(),
        ).poll()

        assertTrue(result.decision.toString(), result.decision !is EventPlanner.Decision.Announce)
        assertTrue(notifier.told.isEmpty())
        assertEquals(haleBoppKeys, state.value.announcedEvents)
    }

    /** Saying goodbye is what lets go of the record, there and then. */
    @Test
    fun `forgets what it said about a comet as it says the comet has faded`() = runTest {
        val settings = Settings(watchingHaleBopp)
        val eclipseKey = "SolarEclipse|${eclipse.at}|HeadsUp"
        val state = State(
            AlertState(
                announcedEvents = haleBoppKeys + eclipseKey,
                announcedComets = setOf(haleBopp),
            ),
        )
        val notifier = Notifier()

        // Two days before the eclipse, so its own record is recent enough to keep.
        poller(
            settings, state, notifier, at("2027-07-31T09:00:00Z"),
            events = emptyList(),
            cometBody = noComets,
        ).poll()

        assertEquals(listOf(haleBopp), notifier.faded)
        assertEquals(setOf(eclipseKey), state.value.announcedEvents)
    }

    /**
     * A comet that was never announced is never eulogised either. Otherwise
     * every install would be told of the passing of comets it had never heard
     * of, which is worse than saying nothing.
     */
    @Test
    fun `says nothing about a comet it never mentioned`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val notifier = Notifier()

        poller(settings, State(), notifier, at("1997-03-20T20:00:00Z"), events = emptyList()).poll()

        assertTrue(notifier.faded.isEmpty())
    }

    // --- a comet at the edge ---

    /** The same comet with a measurement: [magnitude] seen at [seenAt]. */
    private fun measuredCometBody(magnitudeH: Double, magnitude: Double, seenAt: Long) =
        cometBody(magnitudeH).replace(
            "\"observed\":null",
            "\"observed\":{\"magnitude\":$magnitude,\"atMillis\":$seenAt,\"reports\":5," +
                "\"observers\":5,\"windowDays\":3}",
        )

    /**
     * The absolute magnitude at which Hale-Bopp stops being listed for these
     * settings at [now]: brighter is in the calendar, fainter is not.
     */
    private fun edgeOf(settings: UserSettings, now: Long): Double {
        fun listed(h: Double) = sh.arek.gloaming.comets.Comets.byComet(
            sh.arek.gloaming.comets.CometFile.parse(cometBody(h)),
            settings.latitude!!, settings.longitude!!, settings, now,
        ).isNotEmpty()
        var bright = -5.0
        var faint = 25.0
        check(listed(bright) && !listed(faint))
        repeat(40) {
            val middle = (bright + faint) / 2
            if (listed(middle)) bright = middle else faint = middle
        }
        return bright
    }

    /**
     * Whether a comet is listed is a hard edge, and a comet's brightness
     * wanders across it - an estimate a little bright one day, a little faint
     * the next. Each crossing used to be news: a goodbye on the way out, a
     * fresh announcement on the way back, up to twice a day. One comet that
     * did this for a week sent a dozen notices.
     *
     * Back within days of its goodbye and no clearer of the threshold than it
     * was, a comet is not announced again.
     */
    @Test
    fun `a comet wandering either side of the threshold for a week is announced once`() = runTest {
        val settings = Settings(watchingHaleBopp)
        val state = State()
        val notifier = Notifier()
        val first = at("1997-03-20T20:00:00Z")
        val edge = edgeOf(settings.value, first)

        for (day in 0 until 7) {
            val now = first + day * 86_400_000L
            val h = if (day % 2 == 0) edge - 0.3 else edge + 0.3
            state.value = state.value.copy(nextEventCheckAt = null)
            poller(settings, state, notifier, now, events = emptyList(), cometBody = cometBody(h)).poll()
        }

        assertEquals("announcements", 1, notifier.told.size)
        assertTrue("fade notices: ${notifier.faded}", notifier.faded.size <= 1)
    }

    /**
     * A refresh that failed with nothing cached leaves no document at all,
     * which is not news about any comet. It used to read as every comet
     * followed having faded at once.
     */
    @Test
    fun `a failed comet refresh says nothing and lets nothing go`() = runTest {
        val settings = Settings(watchingHaleBopp)
        val held = AlertState(announcedEvents = haleBoppKeys, announcedComets = setOf(haleBopp))
        val state = State(held)
        val notifier = Notifier()

        poller(settings, state, notifier, at("1997-03-20T20:00:00Z"), events = emptyList()).poll()

        assertTrue(notifier.faded.toString(), notifier.faded.isEmpty())
        assertTrue(notifier.told.toString(), notifier.told.isEmpty())
        assertEquals(setOf(haleBopp), state.value.announcedComets)
        assertEquals(haleBoppKeys, state.value.announcedEvents)
    }

    /**
     * A comet listed on the strength of a measurement drops out once that
     * measurement is old enough to set aside, with nothing seen to have
     * changed. That is not a fade, and it is not said to be one.
     */
    @Test
    fun `a comet whose measurement went stale is not said to have faded`() = runTest {
        val settings = Settings(watchingHaleBopp)
        val first = at("1997-03-20T20:00:00Z")
        val later = first + settings.value.cometObservationStaleMillis + 86_400_000L
        // Too faint by the formula to be listed at all; listed by what was seen.
        val body = measuredCometBody(magnitudeH = 20.0, magnitude = 0.0, seenAt = first - 86_400_000L)
        val state = State()
        val notifier = Notifier()

        poller(settings, state, notifier, first, events = emptyList(), cometBody = body).poll()
        assertEquals("not announced while measured, so the test is about nothing", 1, notifier.told.size)

        state.value = state.value.copy(nextEventCheckAt = null)
        poller(settings, state, notifier, later, events = emptyList(), cometBody = body).poll()

        assertTrue(notifier.faded.toString(), notifier.faded.isEmpty())
        assertEquals(setOf(haleBopp), state.value.announcedComets)
    }

    private fun geminids(at: String) = SkyEvent(
        kind = EventKind.MeteorShower,
        at = at(at),
        from = at("2026-12-14T17:00:00Z"),
        until = at("2026-12-15T07:00:00Z"),
        title = "Geminids at their best",
        detail = "Up to 150 an hour.",
        visibility = Visibility.Good,
    )

    /**
     * The best moment of a shower is worked out from dusk where the phone is,
     * so it is a few seconds different after a few kilometres. A phone carried
     * about gave the Geminids' heads-up four times over.
     */
    @Test
    fun `does not announce an event again because the phone has moved`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val state = State()
        val notifier = Notifier()
        val now = at("2026-12-14T18:00:00Z")

        for (best in listOf("2026-12-15T02:08:10Z", "2026-12-15T02:10:02Z", "2026-12-15T02:10:26Z")) {
            state.value = state.value.copy(nextEventCheckAt = null)
            poller(settings, state, notifier, now, events = listOf(geminids(best))).poll()
        }

        assertEquals(1, notifier.told.size)
    }

    @Test
    fun `still announces the next night's event of the same kind`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false))
        val notifier = Notifier()
        val lastNight = geminids("2026-12-14T02:10:00Z")
        val state = State(
            AlertState(announcedEvents = setOf(EventPlanner.key(lastNight, EventPlanner.Phase.Tonight))),
        )

        poller(
            settings, state, notifier, at("2026-12-14T18:00:00Z"),
            events = listOf(geminids("2026-12-15T02:10:00Z")),
        ).poll()

        assertEquals(1, notifier.told.size)
    }

    /** Once the window is open its moment is the time of the check, which is hours on by morning. */
    @Test
    fun `noctilucent conditions are announced once a night, however late they are looked at again`() = runTest {
        val settings = Settings(located.copy(cloudGateEnabled = false, notifyAboutEveryEvent = true))
        fun conditions(at: String) = geminids(at).copy(
            kind = EventKind.Noctilucent,
            from = at(at),
            until = at(at) + 3_600_000L,
            title = "Good conditions for noctilucent clouds",
        )
        val state = State()
        val notifier = Notifier()

        // December, so that the poller adds none of its own.
        for (checked in listOf("2026-12-14T21:30:00Z", "2026-12-15T02:30:00Z", "2026-12-15T21:29:00Z")) {
            state.value = state.value.copy(nextEventCheckAt = null)
            poller(settings, state, notifier, at(checked), events = listOf(conditions(checked))).poll()
        }

        assertEquals(
            listOf(at("2026-12-14T21:30:00Z"), at("2026-12-15T21:29:00Z")),
            notifier.told.map { it.first.at },
        )
    }
}
