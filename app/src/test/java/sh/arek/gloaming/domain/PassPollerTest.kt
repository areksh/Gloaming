package sh.arek.gloaming.domain

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.data.AlertState
import sh.arek.gloaming.data.AlertStateStore
import sh.arek.gloaming.data.CloudCover
import sh.arek.gloaming.data.FileManifestStore
import sh.arek.gloaming.data.ManifestRepository
import sh.arek.gloaming.data.SatelliteCache
import sh.arek.gloaming.data.SatelliteRepository
import sh.arek.gloaming.data.SettingsStore
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.data.HourlyCover
import sh.arek.gloaming.data.WeatherSource
import sh.arek.gloaming.net.HttpFetcher
import sh.arek.gloaming.net.HttpResult
import sh.arek.gloaming.satellites.Elements
import sh.arek.gloaming.satellites.PassChannel
import sh.arek.gloaming.satellites.PassDescription
import sh.arek.gloaming.satellites.PassFinder
import sh.arek.gloaming.satellites.SatelliteElements
import sh.arek.gloaming.satellites.TrainFinder
import sh.arek.gloaming.satellites.SatellitePass

/**
 * The wake-by-wake behaviour: when the planner is asked, and what it does with
 * the answer.
 *
 * The decisions themselves belong to [PassPlannerTest]; what is only visible
 * here is the wiring - that a wake which is not a pass check costs nothing,
 * that a pass is announced once, and that what was announced is remembered
 * across wakes.
 */
class PassPollerTest {

    /** Wellington: this element set gives it a pre-dawn pass that catches the sun. */
    private val latitude = -41.29
    private val longitude = 174.78

    private val iss = SatelliteElements(
        name = "ISS (ZARYA)",
        catalogue = 25544,
        epoch = 21320.51955234,
        epochMillis = 1637065689322L,
        meanMotion = 15.48582035,
        eccentricity = 0.0004694,
        inclination = 51.6447,
        raan = 309.4881,
        argPerigee = 203.6966,
        meanAnomaly = 299.8876,
        bstar = 0.000031985,
        meanMotionDot = 0.00001288,
    )

    private val document = """
        {"schema":1,"updated":"2021-11-24T00:00:00Z","satellites":[
          {"name":"ISS (ZARYA)","catalogue":25544,"epoch":21320.51955234,
           "epoch_millis":1637065689322,"mean_motion":15.48582035,"eccentricity":0.0004694,
           "inclination":51.6447,"raan":309.4881,"arg_perigee":203.6966,"mean_anomaly":299.8876,
           "bstar":0.000031985,"mean_motion_dot":0.00001288,"magnitude":-1.8}]}
    """.trimIndent()

    /**
     * The same orbit as a launch still bunched together: two Starlinks a couple
     * of degrees of mean anomaly apart, which is half a minute of sky.
     */
    private val trainDocument = """
        {"schema":1,"updated":"2021-11-24T00:00:00Z",
         "trains":[{"launch":"2026-123","members":22,"lead":101000,"tail":101007}],
         "satellites":[
          {"name":"STARLINK-101000","catalogue":101000,"epoch":21320.51955234,
           "epoch_millis":1637065689322,"mean_motion":15.48582035,"eccentricity":0.0004694,
           "inclination":51.6447,"raan":309.4881,"arg_perigee":203.6966,"mean_anomaly":299.8876,
           "bstar":0.000031985,"mean_motion_dot":0.00001288,"magnitude":null},
          {"name":"STARLINK-101007","catalogue":101007,"epoch":21320.51955234,
           "epoch_millis":1637065689322,"mean_motion":15.48582035,"eccentricity":0.0004694,
           "inclination":51.6447,"raan":309.4881,"arg_perigee":203.6966,"mean_anomaly":297.8876,
           "bstar":0.000031985,"mean_motion_dot":0.00001288,"magnitude":null}]}
    """.trimIndent()

    private fun firstVisibleTrain(from: Long): SatellitePass = PassPlanner.visible(
        TrainFinder.passes(
            Elements.parse(trainDocument),
            latitude,
            longitude,
            from,
            from + PassPlanner.HORIZON_MILLIS,
        ),
    ) { true }.first()

    /** The first pass in the window that is worth announcing at all. */
    private fun firstVisiblePass(from: Long): SatellitePass = PassPlanner.visible(
        PassFinder.passes(iss, latitude, longitude, from, from + PassPlanner.HORIZON_MILLIS),
    ) { true }.first()

    private class Settings(var value: UserSettings) : SettingsStore {
        override fun read() = value
        override fun write(settings: UserSettings) { value = settings }
    }

    private class State(var value: AlertState = AlertState()) : AlertStateStore {
        override fun read() = value
        override fun update(change: (AlertState) -> AlertState): AlertState =
            change(value).also { value = it }
    }

    private class Cache(body: String?, private val age: Long) : SatelliteCache {
        var stored = body
        var writes = 0
        override fun read() = stored?.let { it to null }
        override fun write(body: String, etag: String?) { stored = body; writes++ }
        override fun writtenAt() = if (stored == null) null else System.currentTimeMillis() - age
    }

    private class Notifier : PassNotifier {
        val announced = mutableListOf<SatellitePass>()
        val channels: List<PassChannel> get() = announced.map { it.channel }
        override fun notifyPass(pass: SatellitePass, description: PassDescription) {
            announced += pass
        }
    }

    private class Follower : PassFollower {
        val asked = mutableListOf<SatellitePass>()
        override fun follow(pass: SatellitePass) { asked += pass }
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

    private fun poller(
        settings: Settings,
        state: State,
        notifier: Notifier,
        cache: Cache,
        now: Long,
        follower: PassFollower = PassFollower {},
    ) = PassPoller(
        // Never reached: the cache is fresh and the cloud gate is off, so
        // nothing in these tests goes near the network.
        manifests = ManifestRepository(
            http = Offline,
            store = FileManifestStore(java.io.File("build/tmp/passpoller-test")),
            publicKey = ByteArray(32),
            manifestUrl = "https://sky.arek.sh/v1/index.json",
        ),
        satellites = SatelliteRepository(Offline, cache) { now },
        weather = NoWeather,
        settings = settings,
        state = state,
        notifier = notifier,
        follower = follower,
        now = { now },
        darkness = DarknessAt { _, _, _ -> true },
        localMinuteOfDay = { 2 * 60 },
    )

    /**
     * As [poller], but with the clock and the darkness gate under the test's
     * control: one to let a scan run past its budget, the other to put the next
     * visible pass beyond the near window.
     */
    private fun poller(
        settings: Settings,
        state: State,
        notifier: Notifier,
        cache: Cache,
        clock: () -> Long,
        isDark: (Double, Double, Long) -> Boolean = { _, _, _ -> true },
    ) = PassPoller(
        manifests = ManifestRepository(
            http = Offline,
            store = FileManifestStore(java.io.File("build/tmp/passpoller-test")),
            publicKey = ByteArray(32),
            manifestUrl = "https://sky.arek.sh/v1/index.json",
        ),
        satellites = SatelliteRepository(Offline, cache, clock),
        weather = NoWeather,
        settings = settings,
        state = state,
        notifier = notifier,
        now = clock,
        darkness = DarknessAt(isDark),
        localMinuteOfDay = { 2 * 60 },
    )

    /**
     * The scan is bounded so a wake cannot be killed part way through it.
     *
     * Found on real hardware: the catalogue sweep is 175 objects across a
     * twelve hour horizon at thirty second steps, which takes 7.4 seconds awake
     * and over 45 in Doze, where the CPU is throttled. It sits in a tight loop
     * with no suspension point, so the timeout around it never fired; the
     * broadcast was killed at sixty seconds, the `finally` went with it, and
     * nothing was recorded - twelve times in one night.
     */
    @Test
    fun `gives up a scan that runs past its budget rather than being killed`() = runTest {
        val from = 1637712000000L
        val pass = firstVisiblePass(from)
        val start = pass.peaksAt - 20 * 60_000L
        // Every reading of the clock jumps twenty seconds, so the budget is
        // gone by the first check however small the catalogue is. A real phone
        // gets there the slow way: 175 objects, throttled, over forty seconds.
        var ticks = 0L
        val creeping = { start + (ticks++) * 20_000L }
        val notifier = Notifier()

        val result = poller(settings(), State(), notifier, Cache(document, 600_000L), creeping).poll()

        assertEquals("a partial scan must not speak", 0, notifier.announced.size)
        assertTrue("gave no reason for the short answer", result.failure != null)
        assertTrue("did not come back soon after giving up", result.nextWakeAtMillis > start)
    }

    /**
     * The near window is scanned first and the rest only when nothing there
     * would be acted on. "Nothing there" has to mean nothing the *planner*
     * would choose, not merely no passes at all: a pass whose channel is still
     * rate-limited is skipped by chooseNext, and stopping at the near window
     * because such a pass exists would sleep straight past the real one.
     *
     * Here the sky is dark only after four hours, so every pass inside the near
     * window is invisible and the one that matters lies beyond it.
     */
    @Test
    fun `finds a pass beyond the near window when nothing near is worth choosing`() = runTest {
        // This element set gives three passes from here: +93m, +189m and +287m.
        // Dark only from +185m, so the one inside the near window is invisible
        // and the first that counts lies beyond it.
        val from = 1637712000000L - 4 * 60 * 60_000L
        val darkFrom = from + 185 * 60_000L
        val state = State()
        val notifier = Notifier()

        val result = poller(
            settings(), state, notifier, Cache(document, 600_000L), { from },
            isDark = { _, _, at -> at >= darkFrom },
        ).poll()

        assertTrue(
            "slept past the pass instead of seeing it: ${result.decision}",
            result.decision !is PassPlanner.Decision.Nothing,
        )
        assertTrue(
            "armed a dormant wake, which would sail past the pass",
            result.nextWakeAtMillis < from + PassPlanner.DORMANT_INTERVAL_MILLIS,
        )
    }

    // --- a phone too slow for the whole horizon ---

    /**
     * A clock that moves on [perReadingMillis] every time it is read.
     *
     * The sweep reads it once per object and once at the end of each window,
     * so this is what a throttled phone looks like from inside the check: the
     * same work, at a cost per step.
     */
    private class Charging(start: Long, private val perReadingMillis: Long) : () -> Long {
        var time = start
            private set

        override fun invoke(): Long = time.also { time += perReadingMillis }
    }

    /** A cache that says how often the elements were read, which is how often a sweep began. */
    private class CountingCache(body: String) : SatelliteCache {
        private val stored = body
        var reads = 0
            private set

        override fun read(): Pair<String, String?> { reads++; return stored to null }
        override fun write(body: String, etag: String?) = Unit
        override fun writtenAt(): Long? = null
    }

    /** As in the test above: one pass inside the near window, in daylight, and the one that counts after it. */
    private val beforeTheNearPass = 1637712000000L - 4 * 60 * 60_000L
    private val darkFrom = beforeTheNearPass + 185 * 60_000L
    private val darkLate = { _: Double, _: Double, at: Long -> at >= darkFrom }

    /**
     * Measured on a Pixel 8a, the near three hours take about eleven seconds
     * in Doze and the far nine about thirty-four, against a sweep budget of
     * fourteen. A near sweep that finds nothing worth choosing used to go on
     * into a far sweep that could not finish, say "ran out of time", write no
     * bookmark and ask for fifteen minutes - where it did the same again, all
     * night and all day.
     *
     * Four seconds a reading: the near sweep here ends eight seconds into the
     * check, and three times what it took does not fit in the six left.
     */
    @Test
    fun `a near sweep with nothing in it is an answer for the next three hours`() = runTest {
        val settings = settings()
        val state = State()
        val cache = CountingCache(document)
        val clock = Charging(beforeTheNearPass, perReadingMillis = 4_000L)

        val result = PassPoller(
            manifests = ManifestRepository(
                http = Offline,
                store = FileManifestStore(java.io.File("build/tmp/passpoller-test")),
                publicKey = ByteArray(32),
                manifestUrl = "https://sky.arek.sh/v1/index.json",
            ),
            satellites = SatelliteRepository(Offline, cache, clock),
            weather = NoWeather,
            settings = settings,
            state = state,
            notifier = Notifier(),
            now = clock,
            darkness = DarknessAt(darkLate),
            localMinuteOfDay = { 2 * 60 },
        ).poll()

        val bookmark = beforeTheNearPass + PassPlanner.FRESHEN_BEFORE_MILLIS - PassPoller.SEAM_MARGIN_MILLIS
        assertEquals("${result.failure}", PassPlanner.Decision.Resting, result.decision)
        assertEquals(null, result.failure)
        assertEquals(bookmark, result.nextWakeAtMillis)
        assertEquals(bookmark, state.value.nextPassCheckAt)
        assertEquals(BookmarkFingerprint.passes(settings.value, salt = ""), state.value.passCheckFingerprint)

        // And the wakes before it are not checks: nothing is swept.
        val readsBefore = cache.reads
        val next = poller(settings, state, Notifier(), Cache(document, 600_000L), bookmark - 60_000L).poll()
        assertEquals(PassPlanner.Decision.Resting, next.decision)
        assertEquals(bookmark, next.nextWakeAtMillis)
        assertEquals(readsBefore, cache.reads)
    }

    /**
     * On a phone that is awake the whole horizon fits, and the far hours are
     * swept as they always were: the same answer as a clock that never moves.
     */
    @Test
    fun `a phone with the time for the whole horizon still sweeps it`() = runTest {
        val still = poller(
            settings(), State(), Notifier(), Cache(document, 600_000L), { beforeTheNearPass }, darkLate,
        ).poll()

        val woken = poller(
            settings(), State(), Notifier(), Cache(document, 600_000L),
            Charging(beforeTheNearPass, perReadingMillis = 500L), darkLate,
        ).poll()

        assertTrue(still.decision.toString(), still.decision is PassPlanner.Decision.TooSoon)
        assertEquals(still, woken)
    }

    /**
     * What the early bookmark is for: a pass that rises just after the near
     * window ends, found on the wake the bookmark asks for, still gets the
     * whole of its lead. The longest lead offered, and every alarm landing as
     * late as an inexact one is allowed to - twice what was asked.
     */
    @Test
    fun `a pass rising just past the near window still gets its whole lead`() = runTest {
        val settings = settings()
        settings.value = settings.value.copy(passAlertLeadMinutes = UserSettings.PASS_LEAD_CHOICES.max())
        val lead = settings.value.passAlertLeadMillis
        val state = State()
        val notifier = Notifier()
        val nearEnd = beforeTheNearPass + PassPlanner.FRESHEN_BEFORE_MILLIS
        val seamPass = PassPlanner.visible(
            PassFinder.passes(iss, latitude, longitude, nearEnd, nearEnd + PassPlanner.HORIZON_MILLIS),
        ) { it >= darkFrom }.first()
        assertTrue("the pass has to rise just after the window", seamPass.risesAt - nearEnd < 15 * 60_000L)

        var at = beforeTheNearPass
        var announcedAt: Long? = null
        repeat(10) {
            if (announcedAt != null) return@repeat
            val result = poller(
                settings, state, notifier, Cache(document, 600_000L),
                Charging(at, perReadingMillis = 4_000L), darkLate,
            ).poll()
            assertEquals(null, result.failure)
            if (result.decision is PassPlanner.Decision.Announce) announcedAt = at
            // As late as an inexact alarm may land.
            at += 2 * (result.nextWakeAtMillis - at)
        }

        val told = announcedAt
        assertTrue("never announced", told != null)
        assertEquals(seamPass.catalogue, notifier.announced.single().catalogue)
        assertTrue(
            "announced ${(seamPass.peaksAt - told!!) / 60_000}m before the peak against a lead of ${lead / 60_000}m",
            seamPass.peaksAt - told >= lead - 1_000L,
        )
    }

    // --- fresh elements at the alert wake ---

    /** The same station two degrees further back round its orbit: the pass half a minute later. */
    private val republished = document.replace("\"mean_anomaly\":299.8876", "\"mean_anomaly\":297.8876")

    /** Elements held since [writtenAt], by the check's own clock. */
    private class HeldSince(body: String, private var writtenAt: Long) : SatelliteCache {
        var stored = body
            private set

        override fun read() = stored to "held"
        override fun write(body: String, etag: String?) { stored = body; writtenAt = Long.MAX_VALUE }
        override fun writtenAt() = writtenAt
    }

    /** Serves [body] as the elements, newer than whatever is held. */
    private class Upstream(private val body: String) : HttpFetcher {
        override suspend fun get(url: String, etag: String?): HttpResult =
            HttpResult.Ok(body.toByteArray(), "fresh")
    }

    private fun freshening(
        cache: HeldSince,
        clock: () -> Long,
        state: State,
        notifier: Notifier,
        upstream: HttpFetcher = Upstream(republished),
    ) = PassPoller(
        manifests = SignedManifest.naming(mapOf("sats" to "https://sky.arek.sh/v1/sats.json")),
        satellites = SatelliteRepository(upstream, cache, clock),
        weather = NoWeather,
        settings = settings(),
        state = state,
        notifier = notifier,
        now = clock,
        darkness = DarknessAt { _, _, _ -> true },
        localMinuteOfDay = { 2 * 60 },
    )

    private fun peakFrom(elements: String, from: Long): Long = PassPlanner.visible(
        PassFinder.passes(Elements.parse(elements).satellites.single(), latitude, longitude, from, from + PassPlanner.HORIZON_MILLIS),
    ) { true }.first().peaksAt

    /**
     * At the alert wake the elements are usually more than an hour old, so
     * fresh ones are fetched, and when they differ the pass was swept again
     * with them - under the deadline the first sweep had already spent most
     * of. On a phone in Doze that is two near sweeps against fourteen
     * seconds: the check ran out of time, the retry came after the peak, and
     * the pass was never announced. Found by review: elements ten minutes old
     * announced; two and a half hours old, with new ones upstream, did not.
     *
     * Four seconds a reading makes one near sweep eight.
     */
    @Test
    fun `fresh elements at the alert wake do not cost the alert on a slow phone`() = runTest {
        val start = firstVisiblePass(1637712000000L).peaksAt - 20 * 60_000L
        val cache = HeldSince(document, writtenAt = start - 150 * 60_000L)
        val notifier = Notifier()

        val result = freshening(cache, Charging(start, perReadingMillis = 4_000L), State(), notifier).poll()

        assertTrue("${result.decision}: ${result.failure}", result.decision is PassPlanner.Decision.Announce)
        assertEquals(1, notifier.announced.size)
        // From the elements that found it, and the fresh ones kept for the
        // next check: fetched apart from this one, they land when they come.
        assertTrue(kotlin.math.abs(notifier.announced.single().peaksAt - peakFrom(document, start)) < 1_000L)
        testScheduler.advanceUntilIdle()
        assertEquals(republished, cache.stored)
    }

    /**
     * A fetch now ends when its stage does, and the elements are fetched
     * between the sweep that found the pass and the alert. Waited for in the
     * ordinary way, a fetch still hanging when the pass stage ran out took the
     * whole check with it - the alert the sweep had found included - where a
     * fetch nothing could interrupt used to come back and let it go out late.
     * Waited for only until the sweep's deadline, it costs the alert nothing.
     */
    @Test
    fun `fresh elements that never come do not cost the alert`() = runTest {
        val start = firstVisiblePass(1637712000000L).peaksAt - 20 * 60_000L
        val cache = HeldSince(document, writtenAt = start - 150 * 60_000L)
        val notifier = Notifier()
        val hanging = object : HttpFetcher {
            override suspend fun get(url: String, etag: String?): HttpResult = kotlinx.coroutines.awaitCancellation()
        }
        val poller = freshening(cache, { start + testScheduler.currentTime }, State(), notifier, hanging)

        val result = kotlinx.coroutines.withTimeoutOrNull(sh.arek.gloaming.work.Refresh.PASSES_MILLIS) { poller.poll() }

        assertTrue("${result?.decision}", result?.decision is PassPlanner.Decision.Announce)
        assertEquals(1, notifier.announced.size)
    }

    /** Where there is the time for it, the pass is still worked out again from the fresh elements. */
    @Test
    fun `fresh elements are still swept when there is the time`() = runTest {
        val start = firstVisiblePass(1637712000000L).peaksAt - 20 * 60_000L
        val cache = HeldSince(document, writtenAt = start - 150 * 60_000L)
        val notifier = Notifier()
        val freshPeak = peakFrom(republished, start)
        assertTrue("the fresh elements have to move the pass", kotlin.math.abs(freshPeak - peakFrom(document, start)) > 10_000L)

        val result = freshening(cache, Charging(start, perReadingMillis = 100L), State(), notifier).poll()

        assertTrue("${result.decision}: ${result.failure}", result.decision is PassPlanner.Decision.Announce)
        assertTrue(kotlin.math.abs(notifier.announced.single().peaksAt - freshPeak) < 1_000L)
    }

    /**
     * Elements a day old are fetched again whatever is coming, which is
     * known before anything is swept: so they are asked for at once, apart
     * from the check, and the answer collected when the held ones have been
     * swept. Where there is the time, the fresh ones are then swept in their
     * place.
     */
    @Test
    fun `elements too old to keep are asked for at once and swept when there is the time`() = runTest {
        val start = firstVisiblePass(1637712000000L).peaksAt - 20 * 60_000L
        val cache = HeldSince(document, writtenAt = start - PassPlanner.STALE_AFTER_MILLIS - 60 * 60_000L)
        val notifier = Notifier()

        val result = freshening(cache, Charging(start, perReadingMillis = 100L), State(), notifier).poll()

        assertTrue("${result.decision}: ${result.failure}", result.decision is PassPlanner.Decision.Announce)
        assertTrue(kotlin.math.abs(notifier.announced.single().peaksAt - peakFrom(republished, start)) < 1_000L)
    }

    /**
     * And where there is not - one near sweep is most of the budget on an
     * idle phone - the pass is announced from the elements held, and the
     * fresh ones are in the cache for the next check. The held ones are
     * swept first, with the whole of the sweep's time: the fetch is not
     * waited for in front of them. It was, for two seconds, which left an
     * idle phone three quarters of a second to spare on its near hours; and
     * a phone holds elements a day old for as long as the list goes without
     * being republished, which has been days.
     */
    @Test
    fun `elements too old to keep are swept with the whole budget while new ones are fetched`() = runTest {
        val start = firstVisiblePass(1637712000000L).peaksAt - 20 * 60_000L
        val cache = HeldSince(document, writtenAt = start - PassPlanner.STALE_AFTER_MILLIS - 60 * 60_000L)
        val notifier = Notifier()
        // A throttled phone, on which the time a fetch is waited for passes
        // too: twelve of the fourteen seconds for the near hours.
        val charging = Charging(start, perReadingMillis = 4_000L)
        val clock = { charging() + testScheduler.currentTime }

        val result = freshening(
            cache, clock, State(), notifier,
            upstream = SlowUpstream(republished, takesMillis = 10_000L),
        ).poll()

        assertTrue("${result.decision}: ${result.failure}", result.decision is PassPlanner.Decision.Announce)
        assertTrue(kotlin.math.abs(notifier.announced.single().peaksAt - peakFrom(document, start)) < 1_000L)
        testScheduler.advanceUntilIdle()
        assertEquals(republished, cache.stored)
    }

    /**
     * A file cut short as it was written is fresh by its date and holds
     * nothing that can be read. Taken at its date, the check found no
     * elements, called the sky empty and slept six hours, and did so again
     * until the file was a day old. Elements that cannot be read are
     * elements not held, whatever the file's date.
     */
    @Test
    fun `elements that cannot be read are fetched again however new the file is`() = runTest {
        val start = firstVisiblePass(1637712000000L).peaksAt - 20 * 60_000L
        val cache = HeldSince("{\"satellites\":[{\"name\":\"ISS", writtenAt = start - 10 * 60_000L)
        val notifier = Notifier()

        val result = freshening(
            cache, Charging(start, perReadingMillis = 100L), State(), notifier,
            upstream = Upstream(document),
        ).poll()

        assertTrue("${result.decision}: ${result.failure}", result.decision is PassPlanner.Decision.Announce)
    }

    /**
     * A copy that cannot be read is not one to ask the server about: "not
     * modified" is true of the file it sent and no use to a phone that
     * cannot read what it kept. Asked with the ETag, the unreadable copy
     * stayed for as long as the list went unrepublished.
     */
    @Test
    fun `elements that cannot be read are asked for outright, not on the strength of their ETag`() = runTest {
        val start = firstVisiblePass(1637712000000L).peaksAt - 20 * 60_000L
        val cache = HeldSince("{\"satellites\":[{\"name\":\"ISS", writtenAt = start - 10 * 60_000L)
        val unchanged = object : HttpFetcher {
            override suspend fun get(url: String, etag: String?): HttpResult =
                if (etag != null) HttpResult.NotModified else HttpResult.Ok(document.toByteArray(), "fresh")
        }

        val result = freshening(
            cache, Charging(start, perReadingMillis = 100L), State(), Notifier(), upstream = unchanged,
        ).poll()

        assertTrue("${result.decision}: ${result.failure}", result.decision is PassPlanner.Decision.Announce)
    }

    /**
     * With none held and none to be had the check rests as it does on an
     * empty sky. That is not what it knows - it has not looked - but the
     * phone this happens to is one that cannot reach the elements at all: a
     * new install with no network, one a firewall refuses, or any phone on a
     * day the manifest names no elements. Coming back every quarter of an
     * hour, as a check that failed does, woke such a phone ninety-six times
     * a day for as long as that lasted, to no purpose. The aurora poll and
     * the next opening of the app fetch them when they can be had.
     */
    @Test
    fun `no elements held and none to be had rests, and does not come back every quarter of an hour`() = runTest {
        val start = firstVisiblePass(1637712000000L).peaksAt - 20 * 60_000L
        val cache = HeldSince("not elements", writtenAt = start - 10 * 60_000L)
        val offline = object : HttpFetcher {
            override suspend fun get(url: String, etag: String?): HttpResult = throw java.io.IOException("offline")
        }

        val result = freshening(cache, { start }, State(), Notifier(), upstream = offline).poll()

        assertEquals(PassPlanner.Decision.Nothing, result.decision)
        assertEquals(start + PassPlanner.DORMANT_INTERVAL_MILLIS, result.nextWakeAtMillis)
    }

    /** Serves [body] as the elements after [takesMillis] of the test's own time. */
    private class SlowUpstream(private val body: String, private val takesMillis: Long) : HttpFetcher {
        override suspend fun get(url: String, etag: String?): HttpResult {
            kotlinx.coroutines.delay(takesMillis)
            return HttpResult.Ok(body.toByteArray(), "fresh")
        }
    }

    /**
     * The same distinction the calendar draws. A pass check that threw does not
     * know the sky is empty; it knows it failed to look. Six hours of silence
     * on a transient fault would take the whole evening's passes with it.
     */
    @Test
    fun `a failed pass check comes back soon rather than sleeping the dormant interval`() = runTest {
        val from = 1637712000000L
        val exploding = object : SatelliteCache {
            override fun read(): Pair<String, String?>? = throw IllegalStateException("cache exploded")
            override fun write(body: String, etag: String?) = Unit
            override fun writtenAt(): Long? = null
        }
        val poller = PassPoller(
            manifests = ManifestRepository(
                http = Offline,
                store = FileManifestStore(java.io.File("build/tmp/passpoller-test")),
                publicKey = ByteArray(32),
                manifestUrl = "https://sky.arek.sh/v1/index.json",
            ),
            satellites = SatelliteRepository(Offline, exploding) { from },
            weather = NoWeather,
            settings = settings(),
            state = State(),
            notifier = Notifier(),
            now = { from },
            darkness = DarknessAt { _, _, _ -> true },
            localMinuteOfDay = { 2 * 60 },
        )

        val result = poller.poll()

        assertTrue("swallowed the reason", result.failure != null)
        assertTrue(
            "slept the dormant interval on a failure",
            result.nextWakeAtMillis < from + PassPlanner.DORMANT_INTERVAL_MILLIS / 4,
        )
        assertTrue("asked for a wake in the past", result.nextWakeAtMillis > from)
    }

    private fun settings() = Settings(
        UserSettings(
            latitude = latitude,
            longitude = longitude,
            cloudGateEnabled = false,
            passAlertsEnabled = true,
        ),
    )

    @Test
    fun `announces the next pass once it is close`() = runTest {
        val from = 1637712000000L // 2021-11-24T00:00:00Z
        val pass = firstVisiblePass(from)
        val now = pass.peaksAt - 20 * 60_000L
        val notifier = Notifier()
        val state = State()

        val result = poller(settings(), state, notifier, Cache(document, 600_000L), now).poll()

        assertTrue(result.decision is PassPlanner.Decision.Announce)
        assertEquals(1, notifier.announced.size)
        assertEquals(PassChannel.Iss, notifier.channels.single())
        // Not the identical instant: the poller searches from its own wake
        // time, so the peak it lands on differs by a few milliseconds.
        assertTrue(
            kotlin.math.abs(state.value.lastPassPeakAt!! - pass.peaksAt) < 1000L,
        )
        assertEquals(25544, state.value.lastPassCatalogue)
    }

    /** A pass is one event. The second wake inside its window says nothing. */
    @Test
    fun `does not announce the same pass twice`() = runTest {
        val from = 1637712000000L
        val pass = firstVisiblePass(from)
        val now = pass.peaksAt - 20 * 60_000L
        val notifier = Notifier()
        val state = State()
        val cache = Cache(document, 600_000L)

        poller(settings(), state, notifier, cache, now).poll()
        // The planner asks to be left alone until the pass is over; a wake that
        // arrives anyway must not repeat itself.
        state.value = state.value.copy(nextPassCheckAt = null)
        val second = poller(settings(), state, notifier, cache, now + 60_000L).poll()

        // The interval now stops it before the already-told guard needs to,
        // which is the stronger protection of the two: one alert per pass, and
        // no more than one per channel per interval whatever happens.
        assertTrue(second.decision !is PassPlanner.Decision.Announce)
        assertEquals(1, notifier.announced.size)
    }

    /**
     * The point of keeping its own next moment: an aurora poll every five
     * minutes must not drag a night of orbital arithmetic along with it.
     */
    @Test
    fun `does nothing at all before the moment it asked for`() = runTest {
        val from = 1637712000000L
        val now = from + 60_000L
        val notifier = Notifier()
        val settings = settings()
        val state = State(
            AlertState(
                nextPassCheckAt = now + 3_600_000L,
                passCheckFingerprint = BookmarkFingerprint.passes(settings.value, salt = ""),
            ),
        )

        val result = poller(settings, state, notifier, Cache(document, 600_000L), now).poll()

        assertEquals(PassPlanner.Decision.Resting, result.decision)
        assertEquals(now + 3_600_000L, result.nextWakeAtMillis)
        assertTrue(notifier.announced.isEmpty())
    }

    /**
     * The moment it asked for was worked out from one set of answers - where
     * the observer is, how high a pass has to climb, how much notice they want
     * - and is only a reason to do nothing while those answers stand. Lowering
     * the bar at dusk used to change nothing until the old bookmark ran out,
     * up to six hours later, with the pass it would now have announced gone.
     */
    @Test
    fun `a moment asked for under other settings does not hold a check back`() = runTest {
        val from = 1637712000000L
        val pass = firstVisiblePass(from)
        val now = pass.peaksAt - 20 * 60_000L
        val notifier = Notifier()
        val settings = settings()
        val state = State()
        val cache = Cache(document, 600_000L)

        // An earlier check under a longer lead leaves its bookmark behind.
        settings.value = settings.value.copy(passAlertLeadMinutes = 10)
        val earlier = poller(settings, state, notifier, cache, now).poll()
        assertTrue(earlier.decision.toString(), earlier.decision is PassPlanner.Decision.TooSoon)
        assertTrue(state.value.nextPassCheckAt!! > now + 60_000L)

        settings.value = settings.value.copy(passAlertLeadMinutes = 30)
        val result = poller(settings, state, notifier, cache, now + 60_000L).poll()

        assertTrue(
            "rested on a bookmark made for other settings: ${result.decision}",
            result.decision is PassPlanner.Decision.Announce,
        )
    }

    /** And with nothing changed, the bookmark the last check left still holds. */
    @Test
    fun `a moment asked for under the same settings still holds`() = runTest {
        val from = 1637712000000L
        val pass = firstVisiblePass(from)
        val now = pass.peaksAt - 20 * 60_000L
        val settings = settings()
        settings.value = settings.value.copy(passAlertLeadMinutes = 10)
        val state = State()
        val cache = Cache(document, 600_000L)

        val earlier = poller(settings, state, Notifier(), cache, now).poll()
        val result = poller(settings, state, Notifier(), cache, now + 60_000L).poll()

        assertEquals(PassPlanner.Decision.Resting, result.decision)
        assertEquals(earlier.nextWakeAtMillis, result.nextWakeAtMillis)
    }

    /**
     * The sweep takes seven seconds awake and far longer throttled, between
     * this poller reading the state and recording what it did. An aurora poll
     * from the live watch lands inside that every two minutes, and what it
     * recorded - the alert it sent, the latch it switched off - must still be
     * there afterwards. It was not: the whole state went back as it was read,
     * and the same aurora alert went out again on the next poll.
     *
     * The darkness check stands in for the other writer, because it is asked
     * during the sweep.
     */
    @Test
    fun `leaves alone what another writer changed during the sweep`() = runTest {
        val from = 1637712000000L
        val pass = firstVisiblePass(from)
        val now = pass.peaksAt - 20 * 60_000L
        val notifier = Notifier()
        val state = State()
        val elsewhere = { _: Double, _: Double, _: Long ->
            state.value = state.value.copy(
                armed = false,
                lastAlertAt = 42L,
                announcedEvents = setOf("SolarEclipse|1817197223000|Tonight"),
                nextEventCheckAt = 43L,
                pendingVerdict = "{}",
            )
            true
        }

        poller(settings(), state, notifier, Cache(document, 600_000L), { now }, elsewhere).poll()

        assertFalse(state.value.armed)
        assertEquals(42L, state.value.lastAlertAt)
        assertEquals(setOf("SolarEclipse|1817197223000|Tonight"), state.value.announcedEvents)
        assertEquals(43L, state.value.nextEventCheckAt)
        assertEquals("{}", state.value.pendingVerdict)
        // And its own are still recorded.
        assertEquals(1, notifier.announced.size)
        assertEquals(25544, state.value.lastPassCatalogue)
        assertEquals(now, state.value.lastIssAlertAt)
    }

    // --- a check that is cut off ---

    private val overcast = CloudCover(total = 100, low = 100, mid = 0, high = 0)

    /** A poller with the cloud gate on and a forecast it has to fetch. */
    private fun gatedPoller(
        state: State,
        notifier: Notifier,
        weather: WeatherSource,
        now: Long,
        duringSweep: () -> Unit = {},
    ) = gatedPoller(state, notifier, weather, { now }, duringSweep)

    private fun gatedPoller(
        state: State,
        notifier: Notifier,
        weather: WeatherSource,
        clock: () -> Long,
        duringSweep: () -> Unit = {},
    ) = PassPoller(
        manifests = SignedManifest.repository(),
        satellites = SatelliteRepository(Offline, Cache(document, 600_000L), clock),
        weather = weather,
        settings = Settings(
            UserSettings(
                latitude = latitude,
                longitude = longitude,
                cloudGateEnabled = true,
                cloudTolerance = 50,
            ),
        ),
        state = state,
        notifier = notifier,
        now = clock,
        darkness = DarknessAt { _, _, _ -> duringSweep(); true },
        localMinuteOfDay = { 2 * 60 },
    )

    /**
     * Open-Meteo slow or hanging is a night like any other, and it used to cost
     * every pass alert. The forecast was fetched before the sweep, so the
     * eighteen seconds it took came out of the sweep's own allowance, the
     * sweep gave up, and the check said "ran out of time" - on every wake
     * until the forecast came back.
     *
     * Asked for after the sweep, and given only its own few seconds, a slow
     * forecast is an unknown one, and unknown announces.
     */
    @Test
    fun `a forecast that takes eighteen seconds does not cost the alert the sweep earned`() = runTest {
        val from = 1637712000000L
        val start = firstVisiblePass(from).peaksAt - 20 * 60_000L
        val notifier = Notifier()
        val weather = SlowSky(takesMillis = 18_000L, cover = overcast)

        val result = gatedPoller(
            State(), notifier, weather, clock = { start + testScheduler.currentTime },
        ).poll()

        assertTrue(
            "${result.decision}: ${result.failure}",
            result.decision is PassPlanner.Decision.Announce,
        )
        assertEquals(1, notifier.announced.size)
    }

    /**
     * A forecast that fails falls back on the reading held, if it is from the
     * last three hours: losing the gate to a bad moment lets through exactly
     * the notice it is there to hold. One that is only slow did not, and was
     * unknown - which announces - with an overcast reading an hour and a half
     * old sitting in the cache.
     */
    @Test
    fun `a forecast that does not come in time is answered by the one held`() = runTest {
        val from = 1637712000000L
        val start = firstVisiblePass(from).peaksAt - 20 * 60_000L
        val notifier = Notifier()
        val weather = SlowSky(takesMillis = 18_000L, cover = CloudCover(0, 0, 0, 0), known = overcast)

        val result = gatedPoller(
            State(), notifier, weather, clock = { start + testScheduler.currentTime },
        ).poll()

        assertTrue("${result.decision}", result.decision is PassPlanner.Decision.TooCloudy)
        assertEquals(0, notifier.announced.size)
    }

    /**
     * The forecast is a request to a third party carrying the position, and it
     * is only worth making when a pass is close enough to speak about. Asked
     * on every check, it was eight to fourteen requests a day instead of one
     * to three, in daylight too.
     */
    @Test
    fun `asks for no forecast when no pass is close enough to speak about`() = runTest {
        val from = 1637712000000L
        val now = firstVisiblePass(from).peaksAt - 3 * 60 * 60_000L
        val notifier = Notifier()
        val weather = FetchedSky(overcast)

        gatedPoller(State(), notifier, weather, now).poll()

        assertTrue(notifier.announced.isEmpty())
        assertEquals("forecasts asked for", 0, weather.asked)
    }

    /**
     * The check runs under a budget, and the sweep is arithmetic the budget
     * cannot interrupt. On a slow phone it runs past it, and everything after
     * the sweep then happens in a cancelled coroutine, where a fetch fails at
     * once. Fetched there, the forecast could not be had on exactly those
     * nights, "no forecast" means announce, and the cloud gate was skipped
     * without a word.
     *
     * The sweep stops short of the budget to leave the forecast its time, and
     * when it overruns all the same the forecast is still waited for, for that
     * time and no longer, so the gate holds.
     */
    @Test
    fun `a sweep that outlasts the budget still has the cloud to judge by`() {
        val from = 1637712000000L
        val now = firstVisiblePass(from).peaksAt - 20 * 60_000L
        val notifier = Notifier()
        val weather = FetchedSky(overcast)
        val budget = CheckBudget()

        val result = budget.run {
            gatedPoller(State(), notifier, weather, now, duringSweep = budget::outlast).poll()
        }

        assertEquals(
            "TooCloudy after 1 forecast fetched",
            "${result?.decision?.javaClass?.simpleName} after ${weather.asked} forecast fetched",
        )
        assertTrue(notifier.announced.isEmpty())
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
        val from = 1637712000000L
        val now = firstVisiblePass(from).peaksAt - 20 * 60_000L
        val notifier = Notifier()
        val state = State()
        val weather = SlowSky(takesMillis = 1_000L, cover = CloudCover(total = 100, low = 100, mid = 0, high = 0))

        val check = launch { gatedPoller(state, notifier, weather, now).poll() }
        kotlinx.coroutines.delay(500)
        check.cancel()
        check.join()

        assertEquals("forecasts asked for", 1, weather.asked)
        assertTrue("decided nothing", state.value.nextPassCheckAt != null)
        assertTrue(notifier.announced.toString(), notifier.announced.isEmpty())
    }

    @Test
    fun `says nothing when the user has turned pass alerts off`() = runTest {
        val from = 1637712000000L
        val pass = firstVisiblePass(from)
        val now = pass.peaksAt - 20 * 60_000L
        val settings = settings().also { it.value = it.value.copy(passAlertsEnabled = false) }
        val notifier = Notifier()

        val result = poller(settings, State(), notifier, Cache(document, 600_000L), now).poll()

        assertEquals(PassPlanner.Decision.Nothing, result.decision)
        assertTrue(notifier.announced.isEmpty())
    }

    /**
     * The main switch stops pass alerts too, whatever the pass switch says.
     * `PollAlarm.wanted` arms no wake at all with alerts off on the strength
     * of this, so if the pass switch ever comes to stand on its own, that rule
     * has to change in the same commit.
     */
    @Test
    fun `says nothing with alerts off even though pass alerts are on`() = runTest {
        val from = 1637712000000L
        val now = firstVisiblePass(from).peaksAt - 20 * 60_000L
        val settings = settings().also {
            it.value = it.value.copy(alertsEnabled = false, passAlertsEnabled = true)
        }
        val notifier = Notifier()

        val result = poller(settings, State(), notifier, Cache(document, 600_000L), now).poll()

        assertEquals(PassPlanner.Decision.Nothing, result.decision)
        assertTrue(notifier.announced.isEmpty())
    }

    /** No elements, no network, no crash: it comes back later. */
    @Test
    fun `survives having nothing to predict from`() = runTest {
        val now = 1637712000000L
        val notifier = Notifier()

        val result = poller(settings(), State(), notifier, Cache(null, 0L), now).poll()

        assertEquals(PassPlanner.Decision.Nothing, result.decision)
        assertTrue(result.nextWakeAtMillis > now)
    }

    /**
     * The live tracker is opt-in, and the opting-in is a setting the user has
     * to have found and turned on. An announcement on its own asks for nothing.
     */
    @Test
    fun `does not follow a pass live unless the user asked for that`() = runTest {
        val from = 1637712000000L
        val pass = firstVisiblePass(from)
        val now = pass.peaksAt - 20 * 60_000L
        val follower = Follower()
        val state = State()

        poller(settings(), state, Notifier(), Cache(document, 600_000L), now, follower).poll()

        assertTrue(follower.asked.isEmpty())
        assertEquals(null, state.value.followingCatalogue)
    }

    @Test
    fun `asks for a station pass to be followed once the user has said so`() = runTest {
        val from = 1637712000000L
        val pass = firstVisiblePass(from)
        val now = pass.peaksAt - 20 * 60_000L
        val follower = Follower()
        val state = State()
        val settings = settings()
        settings.value = settings.value.copy(followStationPassesAutomatically = true)

        poller(settings, state, Notifier(), Cache(document, 600_000L), now, follower).poll()

        assertEquals(1, follower.asked.size)
        assertEquals(PassChannel.ISS_CATALOGUE, follower.asked.single().catalogue)
        // Recorded as well as scheduled, so a reboot between now and the pass
        // does not lose a request the user has already acted on.
        assertEquals(PassChannel.ISS_CATALOGUE, state.value.followingCatalogue)
        assertEquals(follower.asked.single().peaksAt, state.value.followingPeakAt)
        // The rise as well: the peak says which pass it is, the rise says when
        // the tracker has to start, and putting it back needs both.
        assertEquals(follower.asked.single().risesAt, state.value.followingRisesAt)
    }

    /**
     * A train arrives as one thing to look at, on a channel of its own, and it
     * says how many. The count is the whole of what a train adds over a single
     * satellite crossing the same piece of sky.
     */
    @Test
    fun `announces a train on its own channel and says how many`() = runTest {
        val from = 1637712000000L
        val train = firstVisibleTrain(from)
        val now = train.peaksAt - 20 * 60_000L
        val notifier = Notifier()
        val state = State()

        poller(settings(), state, notifier, Cache(trainDocument, 600_000L), now).poll()

        assertEquals(1, notifier.announced.size)
        assertEquals(PassChannel.Trains, notifier.channels.single())
        assertEquals(22, notifier.announced.single().members)
        assertEquals(now, state.value.lastTrainAlertAt)
        assertEquals(null, state.value.lastBrightAlertAt)
    }

    /**
     * The two ends of a train are published so the train can be worked out, but
     * they are also two ordinary Starlinks. Without dropping them from the
     * ordinary sweep the same launch would be announced twice - once as a
     * train, and again a few minutes later as an unremarkable bright satellite.
     */
    @Test
    fun `never announces the ends of a train as bright satellites too`() = runTest {
        val from = 1637712000000L
        val train = firstVisibleTrain(from)
        val notifier = Notifier()
        val state = State()

        for (minutesBefore in listOf(25L, 20L, 10L, 0L, -10L)) {
            poller(
                settings(),
                state,
                notifier,
                Cache(trainDocument, 600_000L),
                train.peaksAt - minutesBefore * 60_000L,
            ).poll()
        }

        assertTrue(notifier.announced.isNotEmpty())
        assertTrue(notifier.channels.none { it == PassChannel.Bright })
    }
}
