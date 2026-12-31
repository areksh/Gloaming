package sh.arek.gloaming.domain

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.astronomy.Compass
import sh.arek.gloaming.astronomy.Darkness
import sh.arek.gloaming.aurora.Likelihood
import sh.arek.gloaming.aurora.OvalGrid
import sh.arek.gloaming.data.AlertState
import sh.arek.gloaming.data.AlertStateStore
import sh.arek.gloaming.data.CachedGrid
import sh.arek.gloaming.data.CachedManifest
import sh.arek.gloaming.data.CloudCover
import sh.arek.gloaming.data.ManifestRepository
import sh.arek.gloaming.data.ManifestStore
import sh.arek.gloaming.data.QuietHours
import sh.arek.gloaming.data.SettingsStore
import sh.arek.gloaming.data.SkyCache
import sh.arek.gloaming.data.SkyRepository
import sh.arek.gloaming.data.SkyStatus
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.data.HourlyCover
import sh.arek.gloaming.data.WeatherSource
import sh.arek.gloaming.net.HttpFetcher
import sh.arek.gloaming.net.HttpResult

class SkyPollerTest {

    private val statusUrl = "https://sky.arek.sh/v1/status.json"
    private val ovalUrl = "https://sky.arek.sh/v1/oval.bin"
    private val manifestUrl = "https://sky.arek.sh/v1/index.json"
    private val nowMillis = 10L * 24 * 3_600_000

    private fun hex(v: String) = v.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val publicKey = hex("225e9e2dbb74f7daedc7ff9d9f5bda8714068a2ad7ecf27a312838fc6bc6d93d")
    private val signature = hex(
        "ca47a38885037b3646291bfd9f6e6d14e89c1381ed966e07f42a6ec581aa6388" +
            "1343eed0721ef7c67e0987ff32ca90f0f7a6da3de03daf0554739e73d8cf6f0f",
    )
    private val manifestBody = (
        """{"schema":1,"min_supported_version":1,"message":null,""" +
            """"endpoints":{"status":"https://sky.arek.sh/v1/status.json",""" +
            """"oval":"https://sky.arek.sh/v1/oval.bin",""" +
            """"weather":"https://api.open-meteo.com/v1/forecast"}}"""
        ).toByteArray()

    /**
     * A manifest from before the forecast endpoint existed, with a real
     * signature over it - the repository verifies before it parses, so a
     * hand-edited body would be rejected rather than exercising the case.
     */
    private val weatherlessManifestBody = (
        """{"schema":1,"min_supported_version":1,"message":null,""" +
            """"endpoints":{"status":"https://sky.arek.sh/v1/status.json",""" +
            """"oval":"https://sky.arek.sh/v1/oval.bin"}}"""
        ).toByteArray()
    private val weatherlessSignature = hex(
        "15046cc85ad415622f73cbf5f67ceb7259a69ccf3c207a4092fdf21a6fba0a22" +
            "736fba01420bb504c6976255c6cbf27da1077cb69c51072a07fc9121326efa0a",
    )

    private fun grid(probability: Int, lat: Int = 56, lon: Int = 357): ByteArray {
        val cells = ByteArray(OvalGrid.BYTES)
        cells[(lat + 90) * OvalGrid.LONGITUDES + lon] = probability.toByte()
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(cells) }
        return out.toByteArray()
    }

    private val statusBody =
        """{"schema":1,"generated":"g","global_activity":"high","max_probability":80,"oval_etag":"e1"}"""

    private class Fetcher(
        val bodies: Map<String, ByteArray>,
        val failing: Set<String> = emptySet(),
        /** Told of every request, where a test wants to know what was asked for. */
        val requests: MutableList<String>? = null,
    ) : HttpFetcher {
        override suspend fun get(url: String, etag: String?): HttpResult {
            requests?.add(url)
            if (url in failing) throw java.io.IOException("offline")
            return HttpResult.Ok(bodies.getValue(url), "etag")
        }
    }

    private class Settings(var value: UserSettings) : SettingsStore {
        override fun read() = value
        override fun write(settings: UserSettings) { value = settings }
    }

    private class State(var value: AlertState = AlertState()) : AlertStateStore {
        override fun read() = value
        override fun update(change: (AlertState) -> AlertState): AlertState =
            change(value).also { value = it }
    }

    private class Notifier : AuroraNotifier {
        val notified = mutableListOf<Int>()
        val sources = mutableListOf<Likelihood.Source>()
        val clouds = mutableListOf<CloudCover?>()

        /** The bar each alert was judged against, which the verdict record needs. */
        val thresholds = mutableListOf<Int?>()

        /** When the clear spell each alert was told about ends, if it was told of one. */
        val clearUntils = mutableListOf<Long?>()

        /** Which way each alert said to look. */
        val towards = mutableListOf<Compass>()

        override fun notifyAurora(
            likelihood: Likelihood,
            status: SkyStatus,
            cloud: CloudCover?,
            threshold: Int?,
            clearUntil: Long?,
            towards: Compass,
        ) {
            this.towards += towards
            clearUntils += clearUntil
            notified += likelihood.probability
            sources += likelihood.source
            clouds += cloud
            thresholds += threshold
        }
    }

    /** Records what was asked, and answers with whatever it was given. */
    private class Weather(
        private val cover: CloudCover? = CloudCover(0, 0, 0, 0),
        private val fails: Boolean = false,
        private val known: CloudCover? = null,
        private val hours: List<HourlyCover> = emptyList(),
    ) : WeatherSource {
        val requested = mutableListOf<Triple<String, Double, Double>>()

        override suspend fun cloudCover(
            baseUrl: String,
            latitude: Double,
            longitude: Double,
        ): CloudCover? {
            requested += Triple(baseUrl, latitude, longitude)
            if (fails) throw java.io.IOException("offline")
            return cover
        }

        override fun lastKnown(latitude: Double, longitude: Double): CloudCover? = known

        override fun forecast(latitude: Double, longitude: Double) = hours
    }

    private class Manifests(var stored: CachedManifest?) : ManifestStore {
        override fun read() = stored
        override fun write(cached: CachedManifest) { stored = cached }
        override fun writtenAt(): Long? = null
    }

    /** Holds what it is given, and says it was written when it is told it was. */
    private class Cache(
        var status: Pair<String, String?>? = null,
        var g: CachedGrid? = null,
        var statusAt: Long? = null,
        var gridAt: Long? = null,
    ) : SkyCache {
        override fun readStatus() = status
        override fun writeStatus(body: String, etag: String?) { status = body to etag }
        override fun readGrid() = g
        override fun writeGrid(cached: CachedGrid) { g = cached }
        override fun statusWrittenAt() = statusAt
        override fun gridWrittenAt() = gridAt

        var currentAt: Long? = null
        override fun gridCurrentAt() = currentAt ?: gridAt
        override fun gridSeenCurrent(at: Long) { currentAt = at }
    }

    private fun poller(
        probability: Int,
        settings: Settings,
        state: State,
        notifier: Notifier,
        failing: Set<String> = emptySet(),
        weather: WeatherSource = Weather(),
        darkness: Darkness = Darkness.Now(endsAt = null),
        localMinuteOfDay: Int = 2 * 60,
        stormRunning: Boolean = false,
        manifestBody: ByteArray = this.manifestBody,
        signature: ByteArray = this.signature,
        statusBody: String = this.statusBody,
        gridCell: Pair<Int, Int> = 56 to 357,
        cache: Cache = Cache(),
        now: () -> Long = { nowMillis },
        // The repository's own clock, which on a phone is read after the
        // network has answered and so is never the instant the poll began at.
        arrival: () -> Long = { nowMillis },
        requests: MutableList<String>? = null,
        // How much of its share the poll has used, on a clock of its own.
        elapsed: () -> Long = { 0L },
    ): SkyPoller {
        val http = Fetcher(
            mapOf(
                manifestUrl to manifestBody,
                "$manifestUrl.sig" to signature,
                statusUrl to statusBody.toByteArray(),
                ovalUrl to grid(probability, gridCell.first, gridCell.second),
            ),
            failing,
            requests,
        )
        return SkyPoller(
            manifests = ManifestRepository(http, Manifests(null), publicKey, manifestUrl),
            sky = SkyRepository(http, cache, now = arrival),
            weather = weather,
            settings = settings,
            state = state,
            notifier = notifier,
            now = now,
            // The ephemeris and the device's time zone are boundaries, and both
            // are exercised for real elsewhere. Pinning them here keeps every
            // assertion about the decision rather than about the date the suite
            // happens to run on.
            darkness = { _, _, _ -> darkness },
            localMinuteOfDay = { localMinuteOfDay },
            stormRunning = { stormRunning },
            elapsed = elapsed,
        )
    }

    private fun settingsAt(threshold: Int = 30) = Settings(
        // Edinburgh: latitude 56 rounds from 55.95, longitude 357 from -3.19.
        UserSettings(latitude = 55.95, longitude = -3.19, threshold = threshold),
    )

    /**
     * Two checks over the same state - the live watch's poll every two
     * minutes, and the alarm's; or "check now" and a background check - each
     * read the state, decided and notified before either recorded what it had
     * done, so both announced the same display. The forecast fetch in the
     * middle of a poll is where they overlap.
     */
    @Test
    fun `two checks at once over the same state announce once`() = runTest {
        val notifier = Notifier()
        val state = State()
        val settings = settingsAt()
        val slow = SlowSky(takesMillis = 1_000L, cover = CloudCover(0, 0, 0, 0))
        val checks = sh.arek.gloaming.work.CheckLock()

        val first = launch { checks.taking { poller(70, settings, state, notifier, weather = slow).poll() } }
        val second = launch { checks.taking { poller(70, settings, state, notifier, weather = slow).poll() } }
        first.join()
        second.join()

        assertEquals(listOf(70), notifier.notified)
    }

    /**
     * The forecast is the last thing an alert waits for, on a second host,
     * and the aurora stage's share now ends a fetch under way. Asked for in
     * the ordinary way, a forecast still coming when the share ran out took
     * the poll with it: a display already decided on went unannounced and
     * unrecorded, on exactly the nights the connection was poor. It has two
     * seconds, as it has for a pass or a calendar notice, and without an
     * answer by then the alert goes out as it does with no forecast at all.
     */
    @Test
    fun `a forecast that does not come costs an aurora alert two seconds, not the alert`() = runTest {
        val notifier = Notifier()
        val state = State()
        val slow = SlowSky(takesMillis = 18_000L, cover = CloudCover(100, 100, 0, 0))

        val result = kotlinx.coroutines.withTimeoutOrNull(sh.arek.gloaming.work.Refresh.AURORA_MILLIS) {
            poller(70, settingsAt(), state, notifier, weather = slow).poll()
        }

        assertEquals(PollOutcome.Notified(70), result?.outcome)
        assertEquals(listOf(70), notifier.notified)
        assertEquals(70, state.value.lastAlertProbability)
        assertEquals(GateForecast.ALLOWANCE_MILLIS, testScheduler.currentTime)
    }

    /**
     * The same fallback a forecast that fails has always had. Slow is not
     * unknown where an overcast reading from the last three hours is held.
     */
    @Test
    fun `a forecast that does not come in time is answered by the one held`() = runTest {
        val notifier = Notifier()
        val slow = SlowSky(
            takesMillis = 18_000L,
            cover = CloudCover(0, 0, 0, 0),
            known = CloudCover(100, 100, 0, 0),
        )

        val result = poller(70, settingsAt(), State(), notifier, weather = slow).poll()

        assertEquals(PollOutcome.Quiet(70, AlertDecision.TooCloudy), result.outcome)
        assertEquals(emptyList<Int>(), notifier.notified)
    }

    /**
     * An aurora alert under full cloud is the one the gate is for, and its
     * forecast is the last thing the aurora part of a check does, with most
     * of that part's eleven seconds usually still in hand. Two seconds was
     * the pass and calendar checks' figure, where every second comes out of
     * arithmetic; here it only sent alerts the forecast would have held.
     */
    @Test
    fun `an aurora alert waits for its forecast for as long as its part of the check has`() = runTest {
        val notifier = Notifier()
        val slow = SlowSky(takesMillis = 6_000L, cover = CloudCover(100, 100, 0, 0))

        val result = poller(70, settingsAt(), State(), notifier, weather = slow)
            .poll(shareMillis = sh.arek.gloaming.work.Refresh.AURORA_MILLIS)

        assertEquals(PollOutcome.Quiet(70, AlertDecision.TooCloudy), result.outcome)
        assertEquals(emptyList<Int>(), notifier.notified)
        assertEquals(6_000L, testScheduler.currentTime)
    }

    /** And no longer: with nothing held either, the alert goes out before its part of the check is over. */
    @Test
    fun `a forecast that never comes holds an aurora alert only until its part of the check is ending`() = runTest {
        val notifier = Notifier()
        val slow = SlowSky(takesMillis = 60_000L, cover = CloudCover(100, 100, 0, 0))

        val result = kotlinx.coroutines.withTimeoutOrNull(sh.arek.gloaming.work.Refresh.AURORA_MILLIS) {
            poller(70, settingsAt(), State(), notifier, weather = slow)
                .poll(shareMillis = sh.arek.gloaming.work.Refresh.AURORA_MILLIS)
        }

        assertEquals(PollOutcome.Notified(70), result?.outcome)
        assertEquals(listOf(70), notifier.notified)
    }

    /**
     * The wait is the one part of a poll nothing can cut short, so its length
     * must not hang on the wall clock. Reckoned from readings of that clock,
     * one stepped back an hour while the poll ran made the wait an hour and
     * a little, or made a share already spent look untouched: the
     * forecast's own twenty-second limit was then all that ended it, and
     * the stages after it, given their full time by the same stepped clock,
     * took the check past the sixty seconds a broadcast has. What the poll
     * has used is counted on a clock that only goes forward.
     */
    @Test
    fun `the wall clock stepping back during the poll does not lengthen the wait for the forecast`() = runTest {
        val notifier = Notifier()
        val slow = SlowSky(takesMillis = 19_000L, cover = CloudCover(100, 100, 0, 0))
        val steppedBack = nowMillis - 3_600_000L
        var readings = 0
        var used = 0

        poller(
            70, settingsAt(), State(), notifier, weather = slow,
            now = { if (readings++ == 0) nowMillis else steppedBack },
            arrival = { steppedBack },
            // Six seconds of the eleven gone on the fetches before it.
            elapsed = { if (used++ == 0) 0L else 6_000L },
        ).poll(shareMillis = sh.arek.gloaming.work.Refresh.AURORA_MILLIS)

        assertEquals(listOf(70), notifier.notified)
        assertEquals(
            sh.arek.gloaming.work.Refresh.AURORA_MILLIS - SkyPoller.FORECAST_MARGIN_MILLIS - 6_000L,
            testScheduler.currentTime,
        )
    }

    /** And with its share already spent by the time it asks, the forecast still has the two seconds it has everywhere. */
    @Test
    fun `a forecast asked for after the share is spent is waited for two seconds`() = runTest {
        val notifier = Notifier()
        val slow = SlowSky(takesMillis = 19_000L, cover = CloudCover(100, 100, 0, 0))
        var used = 0

        poller(
            70, settingsAt(), State(), notifier, weather = slow,
            elapsed = { if (used++ == 0) 0L else 20_000L },
        ).poll(shareMillis = sh.arek.gloaming.work.Refresh.AURORA_MILLIS)

        assertEquals(listOf(70), notifier.notified)
        assertEquals(GateForecast.ALLOWANCE_MILLIS, testScheduler.currentTime)
    }

    /** Nor does a forward-only clock that somehow reads less than it did buy more than the share. */
    @Test
    fun `the wait for the forecast is never longer than the share`() = runTest {
        val notifier = Notifier()
        val slow = SlowSky(takesMillis = 19_000L, cover = CloudCover(100, 100, 0, 0))
        var used = 0

        poller(
            70, settingsAt(), State(), notifier, weather = slow,
            elapsed = { if (used++ == 0) 3_600_000L else 0L },
        ).poll(shareMillis = sh.arek.gloaming.work.Refresh.AURORA_MILLIS)

        assertEquals(
            sh.arek.gloaming.work.Refresh.AURORA_MILLIS - SkyPoller.FORECAST_MARGIN_MILLIS,
            testScheduler.currentTime,
        )
    }

    /**
     * The poll has the manifest in hand by the time it wants the forecast.
     * Asked for again inside the forecast's two seconds, a manifest that was
     * due and would not come - the fetch a moment earlier having just failed
     * and fallen back on the copy held - spent the two seconds failing a
     * second time, and the alert went out under whatever cloud there was.
     */
    @Test
    fun `the forecast is asked for where the poll's own manifest says, without asking for the manifest again`() = runTest {
        val requests = mutableListOf<String>()
        val notifier = Notifier()

        poller(70, settingsAt(), State(), notifier, requests = requests).poll()

        assertEquals(listOf(70), notifier.notified)
        assertEquals(1, requests.count { it == manifestUrl })
    }

    /**
     * The live watch polls every two minutes. Behind a check that holds the
     * lock it would only repeat that check's work once it got its turn, and a
     * queue of them could build up behind a slow one; so it does not wait.
     */
    @Test
    fun `a poll that will not wait is skipped while a check holds the lock`() = runTest {
        val checks = sh.arek.gloaming.work.CheckLock()
        var skipped: Int? = -1

        val holding = launch { checks.taking { kotlinx.coroutines.delay(1_000) } }
        kotlinx.coroutines.yield()
        skipped = checks.ifFree { 7 }
        holding.join()

        assertEquals(null, skipped)
        assertEquals(7, checks.ifFree { 7 })
    }

    /**
     * A refresh waits for its turn only as long as its budget, so that a poll
     * in a broadcast still ends inside the broadcast's limit; with the budget
     * spent waiting it goes on without the lock, and finds no time for any
     * stage.
     */
    @Test
    fun `a check waits for its turn only as long as its budget`() = runTest {
        val checks = sh.arek.gloaming.work.CheckLock()
        val holding = launch { checks.taking { kotlinx.coroutines.delay(10_000) } }
        kotlinx.coroutines.yield()

        val late = checks.within(3_000L) { held -> held }
        holding.join()
        val prompt = checks.within(3_000L) { held -> held }

        assertEquals(false, late)
        assertEquals(true, prompt)
        assertEquals("given back", 7, checks.ifFree { 7 })
    }

    /** A check that throws or is cancelled gives the lock back. */
    @Test
    fun `the lock is given back after a throw and after a cancellation`() = runTest {
        val checks = sh.arek.gloaming.work.CheckLock()

        runCatching { checks.taking { throw java.io.IOException("offline") } }
        val cancelled = launch { checks.taking { kotlinx.coroutines.delay(10_000) } }
        kotlinx.coroutines.yield()
        cancelled.cancel()
        cancelled.join()

        assertEquals(7, checks.ifFree { 7 })
    }

    @Test
    fun `notifies when the local probability crosses the threshold`() = runTest {
        val notifier = Notifier()
        val state = State()

        val result = poller(70, settingsAt(), state, notifier).poll()

        assertEquals(PollOutcome.Notified(70), result.outcome)
        assertEquals(listOf(70), notifier.notified)
    }

    @Test
    fun `tells the aurora alert which way to look, by hemisphere`() = runTest {
        val northern = Notifier()
        val southern = Notifier()

        poller(70, settingsAt(), State(), northern).poll()
        poller(
            70,
            Settings(UserSettings(latitude = -45.87, longitude = 170.5, threshold = 30)),
            State(),
            southern,
            gridCell = -46 to 171,
        ).poll()

        assertEquals(listOf(Compass.North), northern.towards)
        assertEquals(listOf(Compass.South), southern.towards)
    }

    @Test
    fun `hands the clear spell's end to the aurora alert`() = runTest {
        val notifier = Notifier()
        val hour = 3_600_000L
        // Clear from two hours before now to three hours after, cloudy beyond
        // that: the spell is underway, and it ends where the cloud returns.
        val hours = listOf(-2L, -1L, 0L, 1L, 2L, 3L).map { HourlyCover(nowMillis + it * hour, 0) } +
            HourlyCover(nowMillis + 4 * hour, 100)

        poller(
            70, settingsAt(), State(), notifier,
            weather = Weather(hours = hours),
            darkness = Darkness.Now(endsAt = nowMillis + 8 * hour),
        ).poll()

        assertEquals(listOf<Long?>(nowMillis + 4 * hour), notifier.clearUntils)
    }

    @Test
    fun `tells the aurora alert of no end for a spell that has not begun`() = runTest {
        val notifier = Notifier()
        val hour = 3_600_000L
        // Cloudy now, clear from two hours on.
        val hours = listOf(0L, 1L).map { HourlyCover(nowMillis + it * hour, 100) } +
            listOf(2L, 3L).map { HourlyCover(nowMillis + it * hour, 0) }

        poller(
            70, settingsAt(), State(), notifier,
            weather = Weather(hours = hours),
            darkness = Darkness.Now(endsAt = nowMillis + 8 * hour),
        ).poll()

        assertEquals(listOf<Long?>(null), notifier.clearUntils)
    }

    @Test
    fun `looks twelve hours ahead for a spell's end when the dark has none`() = runTest {
        val notifier = Notifier()
        val hour = 3_600_000L
        // Clear for twenty hours: only the twelve-hour fallback can cut it.
        val hours = (0L until 20L).map { HourlyCover(nowMillis + it * hour, 0) }

        poller(
            70, settingsAt(), State(), notifier,
            weather = Weather(hours = hours),
            darkness = Darkness.Now(endsAt = null),
        ).poll()

        assertEquals(listOf<Long?>(nowMillis + 12 * hour), notifier.clearUntils)
    }

    /**
     * The forecast runs out before the dark does. Where it stops is not where
     * the clear sky stops, and "while it stays clear until 00:00" for a sky
     * nobody has forecast past midnight is a claim the forecast never made.
     */
    @Test
    fun `tells the aurora alert of no end to a spell the forecast only runs out in`() = runTest {
        val notifier = Notifier()
        val hour = 3_600_000L
        // Clear for as far as the forecast goes, which is three hours; dark for ten.
        val hours = (0L until 3L).map { HourlyCover(nowMillis + it * hour, 0) }

        poller(
            70, settingsAt(), State(), notifier,
            weather = Weather(hours = hours),
            darkness = Darkness.Now(endsAt = nowMillis + 10 * hour),
        ).poll()

        assertEquals(listOf(70), notifier.notified)
        assertEquals(listOf<Long?>(null), notifier.clearUntils)
    }

    @Test
    fun `tells the aurora alert of no spell when the forecast holds none`() = runTest {
        val notifier = Notifier()

        poller(70, settingsAt(), State(), notifier).poll()

        assertEquals(listOf<Long?>(null), notifier.clearUntils)
    }

    @Test
    fun `stays quiet below the threshold and notifies nobody`() = runTest {
        val notifier = Notifier()

        val result = poller(5, settingsAt(), State(), notifier).poll()

        assertEquals(PollOutcome.Quiet(5, AlertDecision.BelowThreshold), result.outcome)
        assertTrue(notifier.notified.isEmpty())
    }

    @Test
    fun `disarms after alerting so the next poll stays quiet`() = runTest {
        val state = State()
        val notifier = Notifier()
        val settings = settingsAt()

        poller(70, settings, state, notifier).poll()
        assertFalse(state.value.armed)

        val second = poller(70, settings, state, notifier).poll().outcome

        assertEquals(PollOutcome.Quiet(70, AlertDecision.NotReArmed), second)
        assertEquals(1, notifier.notified.size)
    }

    /**
     * The poll reads the state when it starts and records what it found when
     * it ends, with every fetch in between - and the pass and calendar checks,
     * the live trackers and the notification buttons all write to the same
     * state meanwhile. Recording a changed copy of what was read at the start
     * put all of their fields back as they were: a pass forgotten as soon as
     * it was announced, and announced again.
     *
     * The clock stands in for the other writer here, because it is read after
     * the state is and before anything is recorded.
     */
    @Test
    fun `leaves alone what another writer changed while it was polling`() = runTest {
        val state = State()
        val elsewhere = {
            state.value = state.value.copy(lastPassPeakAt = 42L, nextPassCheckAt = 43L)
            nowMillis
        }

        poller(70, settingsAt(), state, Notifier(), now = elsewhere).poll()

        assertEquals(42L, state.value.lastPassPeakAt)
        assertEquals(43L, state.value.nextPassCheckAt)
        // And its own fields are still recorded.
        assertFalse(state.value.armed)
        assertEquals(nowMillis, state.value.lastAlertAt)
    }

    @Test
    fun `re-arms once activity falls away`() = runTest {
        val state = State(AlertState(armed = false))
        val settings = settingsAt()

        poller(5, settings, state, Notifier()).poll()

        assertTrue(state.value.armed)
    }

    @Test
    fun `records the probability and poll time for the UI`() = runTest {
        val state = State()

        poller(42, settingsAt(), state, Notifier()).poll()

        assertEquals(42, state.value.lastProbability)
        assertEquals(nowMillis, state.value.lastPollAt)
        assertNull(state.value.lastError)
    }

    /**
     * The ordinary poll on a real phone: the poll notes the time, then the
     * network takes a second or two, then the reading arrives. Its arrival is
     * therefore after the instant the poll began, and a reading that has just
     * arrived is the freshest there can be, not one from the future.
     *
     * Every other test here hands the poller and the repository one frozen
     * clock, under which the two instants are equal. That hid a comparison
     * the wrong way round, which on a phone threw out every fresh reading as
     * too old to go by, so that no aurora alert could be sent at all.
     */
    @Test
    fun `a reading that arrives after the poll began is fresh, and is alerted on`() = runTest {
        val notifier = Notifier()
        val state = State()
        var clock = nowMillis
        val ticking = { clock.also { clock += 1_500 } }

        val result = poller(70, settingsAt(), state, notifier, now = ticking, arrival = ticking).poll()

        assertEquals(PollOutcome.Notified(70), result.outcome)
        assertEquals(listOf(70), notifier.notified)
        assertNull(state.value.lastError)
    }

    /**
     * What the Worker publishes once NOAA has gone on serving the same aurora
     * map for an hour: a status that names no map at all. The phone still
     * holds the last one it was sent, and the status itself arrives fresh, so
     * the age of the reading says nothing is wrong. Only the status does.
     */
    private val noCurrentMap =
        """{"schema":1,"generated":"g","global_activity":"unknown","max_probability":null,"oval_etag":null}"""

    /**
     * A map that has stopped at its source during a storm would otherwise go
     * on alerting for as long as it stayed stopped. The server says it has no
     * current map; a held one is then not decided from, and the screen is
     * told why rather than shown a figure nobody stands behind.
     */
    @Test
    fun `decides nothing from a held map once the server says it has no current one`() = runTest {
        val notifier = Notifier()
        val takenAt = nowMillis - 20 * 60_000L
        val state = State(AlertState(lastPollAt = takenAt, lastReadingAt = takenAt, lastProbability = 55))

        val result = poller(
            70, settingsAt(), state, notifier,
            statusBody = noCurrentMap,
            cache = heldFor(5 * 60_000L),
            stormRunning = true,
        ).poll()

        assertEquals(PollOutcome.MapWithdrawn, result.outcome)
        assertEquals(emptyList<Int>(), notifier.notified)
        assertFalse("a watch must not run on a map that has stopped", result.storm)
        val error = state.value.lastError
        assertTrue("did not say why: $error", error != null && error.contains("aurora map"))
        // The last real reading stays, at the age it has.
        assertEquals(55, state.value.lastProbability)
        assertEquals(takenAt, state.value.readingAt)
        assertEquals(nowMillis, state.value.lastPollAt)
    }

    @Test
    fun `goes back to deciding when the server has a current map again`() = runTest {
        val notifier = Notifier()
        val state = State()
        poller(70, settingsAt(), state, notifier, statusBody = noCurrentMap).poll()

        val result = poller(70, settingsAt(), state, notifier).poll()

        assertEquals(PollOutcome.Notified(70), result.outcome)
        assertNull(state.value.lastError)
    }

    /**
     * A reading set aside as too old must not come to look new by being set
     * aside. State from before readings were dated has only the time of the
     * poll to go by, and moving that on while leaving the reading undated made
     * the old figure read as just taken.
     */
    @Test
    fun `a reading set aside as too old keeps the age it had`() = runTest {
        val takenAt = nowMillis - 5 * 3_600_000L
        val state = State(AlertState(lastPollAt = takenAt, lastProbability = 55))

        val result = poller(
            70, settingsAt(), state, Notifier(),
            failing = setOf(statusUrl, ovalUrl),
            // Held, with nothing to say when it arrived.
            cache = Cache(status = statusBody to "etag", g = CachedGrid("e1", grid(70))),
        ).poll()

        assertTrue(result.outcome.toString(), result.outcome is PollOutcome.TooOld)
        assertEquals(55, state.value.lastProbability)
        assertEquals(takenAt, state.value.readingAt)
        assertEquals(nowMillis, state.value.lastPollAt)
    }

    /**
     * A storm-level status and grid, held on the device since they last
     * arrived [ago] milliseconds before now.
     */
    private fun heldFor(ago: Long, probability: Int = 70) = Cache(
        status = statusBody to "etag",
        g = CachedGrid("e1", grid(probability)),
        statusAt = nowMillis - ago,
        gridAt = nowMillis - ago,
    )

    /**
     * A phone behind a captive portal, or with the CDN out of reach, still
     * holds the last status and grid it was sent. Those can be days old, and
     * deciding on them as if they had just arrived announced a storm that was
     * long over and left the screen saying the check had just succeeded.
     */
    @Test
    fun `does not alert on a reading two hours old when nothing newer can be had`() = runTest {
        val notifier = Notifier()
        val state = State()

        val result = poller(
            70, settingsAt(), state, notifier,
            failing = setOf(statusUrl, ovalUrl),
            cache = heldFor(2 * 3_600_000L),
        ).poll()

        assertTrue(result.outcome.toString(), result.outcome is PollOutcome.TooOld)
        assertEquals(emptyList<Int>(), notifier.notified)
        val error = state.value.lastError
        assertTrue("said nothing about the age: $error", error != null && error.contains("2 hours old"))
    }

    @Test
    fun `neither starts nor holds storm mode on a reading too old to go by`() = runTest {
        val weather = Weather(known = CloudCover(5, 0, 0, 5))

        val result = poller(
            StormMode.ENTER_PROBABILITY + 10, settingsAt(), State(), Notifier(),
            failing = setOf(statusUrl, ovalUrl),
            weather = weather,
            stormRunning = true,
            cache = heldFor(2 * 3_600_000L, StormMode.ENTER_PROBABILITY + 10),
        ).poll()

        assertFalse(result.storm)
    }

    /**
     * Under the limit a held reading is still the sky as it was a few
     * refreshes ago, and an aurora lasts longer than that. One missed fetch
     * must not cost an alert.
     */
    @Test
    fun `decides as usual on a held reading younger than the limit`() = runTest {
        val notifier = Notifier()
        val state = State()

        val result = poller(
            70, settingsAt(), state, notifier,
            failing = setOf(statusUrl, ovalUrl),
            cache = heldFor(10 * 60_000L),
        ).poll()

        assertEquals(PollOutcome.Notified(70), result.outcome)
        assertNull(state.value.lastError)
    }

    /** What the screen and the widget give as the reading's age. */
    @Test
    fun `records when the reading arrived, not when the poll ran`() = runTest {
        val state = State()

        poller(
            70, settingsAt(), state, Notifier(),
            failing = setOf(statusUrl, ovalUrl),
            cache = heldFor(10 * 60_000L),
        ).poll()

        assertEquals(nowMillis, state.value.lastPollAt)
        assertEquals(nowMillis - 10 * 60_000L, state.value.lastReadingAt)
    }

    @Test
    fun `a reading just fetched arrived now`() = runTest {
        val state = State()

        poller(42, settingsAt(), state, Notifier(), cache = heldFor(3 * 3_600_000L)).poll()

        assertEquals(nowMillis, state.value.lastReadingAt)
    }

    /**
     * A grid the status says has been replaced, and which could not be
     * fetched again, is as old as the copy held: the status being new does not
     * make the grid beneath it new.
     */
    @Test
    fun `a replaced grid that cannot be fetched again is as old as the copy held`() = runTest {
        val notifier = Notifier()
        val cache = Cache(
            g = CachedGrid("an older grid", grid(70)),
            gridAt = nowMillis - 2 * 3_600_000L,
        )

        val result = poller(70, settingsAt(), State(), notifier, failing = setOf(ovalUrl), cache = cache).poll()

        assertTrue(result.outcome.toString(), result.outcome is PollOutcome.TooOld)
        assertEquals(emptyList<Int>(), notifier.notified)
    }

    /**
     * The moment activity starts is the moment the map is replaced, and one
     * failed fetch of the new one then is ordinary. The map held was the
     * current one at the last check, a quarter of an hour ago: no older than
     * a held status of that age, which is decided on. Dated by its file it
     * was hours old, the phone was told its reading was stale and a watch
     * under way was ended.
     */
    @Test
    fun `one failed fetch of a new map leaves the reading as old as the last check, not as the file`() = runTest {
        val notifier = Notifier()
        val state = State()
        val cache = Cache()
        val before = nowMillis - 15 * 60_000L
        poller(20, settingsAt(), state, notifier, cache = cache, now = { before }, arrival = { before }).poll()
        // The file is from hours back: the map had not changed in that time.
        cache.gridAt = nowMillis - 5 * 3_600_000L

        val result = poller(
            20, settingsAt(), state, notifier,
            failing = setOf(ovalUrl), cache = cache, stormRunning = true,
        ).poll()

        assertTrue(result.outcome.toString(), result.outcome is PollOutcome.Quiet)
        assertNull(state.value.lastError)
        assertEquals(before, state.value.lastReadingAt)
    }

    /**
     * And when the new map has been out of reach for long enough that the
     * held one is too old to go by, the figure on the screen is still the one
     * taken at the last good check, and is dated there: not moved back to
     * when the file was written, which made a reading twenty minutes old on
     * the screen read as hours old.
     */
    @Test
    fun `a reading set aside as too old leaves the figure on the screen dated where it was taken`() = runTest {
        val state = State()
        val cache = Cache()
        val before = nowMillis - 45 * 60_000L
        poller(20, settingsAt(), state, Notifier(), cache = cache, now = { before }, arrival = { before }).poll()
        cache.gridAt = nowMillis - 5 * 3_600_000L
        cache.currentAt = null

        val result = poller(20, settingsAt(), state, Notifier(), failing = setOf(ovalUrl), cache = cache).poll()

        assertTrue(result.outcome.toString(), result.outcome is PollOutcome.TooOld)
        assertEquals(before, state.value.lastReadingAt)
    }

    /** With no map at all, what is wrong is that there is no map. */
    @Test
    fun `says there is no map, not that a reading is too old, when none is held and none can be had`() = runTest {
        val result = poller(20, settingsAt(), State(), Notifier(), failing = setOf(ovalUrl)).poll()

        assertEquals(PollOutcome.NoGrid, result.outcome)
    }

    /**
     * A phone that went offline holding a status that named no map knows
     * only what it was told then. Hours on, that is a reading too old to go
     * by like any other, and not a standing report that the map has stopped.
     */
    @Test
    fun `a held status naming no map is too old in its turn, not a map still withdrawn`() = runTest {
        val cache = Cache(
            status = noCurrentMap to "etag",
            g = CachedGrid("e1", grid(70)),
            statusAt = nowMillis - 3 * 3_600_000L,
            gridAt = nowMillis - 4 * 3_600_000L,
        )

        val result = poller(70, settingsAt(), State(), Notifier(), failing = setOf(statusUrl, ovalUrl), cache = cache).poll()

        assertEquals(180L, (result.outcome as PollOutcome.TooOld).ageMinutes)
    }

    // A background wake that crashes is worse than one that records a failure
    // and tries again later.
    @Test
    fun `records a failure rather than throwing when the network is down`() = runTest {
        val state = State()

        val result = poller(70, settingsAt(), state, Notifier(), failing = setOf(manifestUrl)).poll()

        assertTrue(result.outcome is PollOutcome.Failed)
        assertEquals(nowMillis, state.value.lastPollAt)
        assertTrue(state.value.lastError!!.isNotEmpty())
    }

    /**
     * The reason has to survive the wrapping. When the manifest cannot be had,
     * the repository raises "no usable cached copy exists" and carries what
     * actually went wrong as its cause - so the sentence shown on Tonight as
     * "Last check failed: ..." was the one part of it that says nothing.
     */
    @Test
    fun `records the fault underneath, not just the top of the failure`() = runTest {
        val state = State()

        val result = poller(70, settingsAt(), state, Notifier(), failing = setOf(manifestUrl)).poll()

        assertTrue(result.outcome is PollOutcome.Failed)
        val recorded = state.value.lastError!!
        assertTrue("did not say what was wrong: $recorded", recorded.contains("offline"))
    }

    @Test
    fun `does nothing without a location`() = runTest {
        val notifier = Notifier()

        val result = poller(70, Settings(UserSettings()), State(), notifier).poll()

        assertEquals(PollOutcome.NoLocation, result.outcome)
        assertTrue(notifier.notified.isEmpty())
    }

    @Test
    fun `does nothing when the user has turned alerts off`() = runTest {
        val notifier = Notifier()
        val settings = Settings(
            UserSettings(latitude = 55.95, longitude = -3.19, alertsEnabled = false),
        )

        val result = poller(90, settings, State(), notifier).poll()

        assertEquals(PollOutcome.AlertsDisabled, result.outcome)
        assertTrue(notifier.notified.isEmpty())
    }

    @Test
    fun `does not alert twice inside the minimum interval`() = runTest {
        val notifier = Notifier()
        val state = State(
            AlertState(
                lastAlertAt = nowMillis - 3_600_000,
                lastAlertProbability = 70,
                armed = true,
            ),
        )

        val result = poller(72, settingsAt(), state, notifier).poll()

        assertEquals(PollOutcome.Quiet(72, AlertDecision.RateLimited), result.outcome)
        assertTrue(notifier.notified.isEmpty())
    }

    @Test
    fun `stays quiet while the sun is up`() = runTest {
        val notifier = Notifier()

        val result = poller(90, settingsAt(), State(), notifier, darkness = Darkness.Later(startsAt = nowMillis + 3_600_000, endsAt = null)).poll()

        assertEquals(PollOutcome.Quiet(90, AlertDecision.TooLight), result.outcome)
        assertTrue(notifier.notified.isEmpty())
    }

    /**
     * The ordering is the point, not an optimisation. Every free gate runs
     * before the one that costs a radio wake, so a quiet poll - which is nearly
     * all of them - never touches the forecast at all.
     */
    @Test
    fun `does not fetch cloud cover for a poll that will not notify`() = runTest {
        val weather = Weather()

        poller(5, settingsAt(), State(), Notifier(), weather = weather).poll()

        assertEquals(emptyList<Triple<String, Double, Double>>(), weather.requested)
    }

    @Test
    fun `does not fetch cloud cover while the sun is up`() = runTest {
        val weather = Weather()

        poller(90, settingsAt(), State(), Notifier(), weather = weather, darkness = Darkness.Later(startsAt = nowMillis + 3_600_000, endsAt = null)).poll()

        assertEquals(emptyList<Triple<String, Double, Double>>(), weather.requested)
    }

    @Test
    fun `asks the forecast about the observer, at the endpoint the manifest gives`() = runTest {
        val weather = Weather()

        poller(70, settingsAt(), State(), Notifier(), weather = weather).poll()

        assertEquals(
            listOf(Triple("https://api.open-meteo.com/v1/forecast", 55.95, -3.19)),
            weather.requested,
        )
    }

    @Test
    fun `stays quiet under cloud thicker than the user tolerates`() = runTest {
        val notifier = Notifier()
        val weather = Weather(CloudCover(total = 100, low = 100, mid = 0, high = 0))

        val result = poller(70, settingsAt(), State(), notifier, weather = weather).poll()

        assertEquals(PollOutcome.Quiet(70, AlertDecision.TooCloudy), result.outcome)
        assertTrue(notifier.notified.isEmpty())
    }

    @Test
    fun `tells the notification what the cloud was`() = runTest {
        val notifier = Notifier()
        val cover = CloudCover(total = 20, low = 5, mid = 0, high = 15)

        poller(70, settingsAt(), State(), notifier, weather = Weather(cover)).poll()

        assertEquals(listOf(cover), notifier.clouds)
    }

    /**
     * If Open-Meteo cannot be reached the alert still goes out, saying cloud
     * cover is unknown. An app that goes silent whenever a third party is down
     * is indistinguishable from one that is broken.
     */
    @Test
    fun `notifies with cloud unknown when the forecast cannot be reached`() = runTest {
        val notifier = Notifier()

        val result = poller(
            70,
            settingsAt(),
            State(),
            notifier,
            weather = Weather(fails = true),
        ).poll()

        assertEquals(PollOutcome.Notified(70), result.outcome)
        assertEquals(listOf(null), notifier.clouds)
    }

    // The manifest advertises only endpoints that exist, so an older Worker
    // publishing no weather endpoint must degrade to unknown, not to silence.
    @Test
    fun `notifies with cloud unknown when the manifest advertises no forecast`() = runTest {
        val weather = Weather()
        val notifier = Notifier()

        val result = poller(
            70,
            settingsAt(),
            State(),
            notifier,
            weather = weather,
            manifestBody = weatherlessManifestBody,
            signature = weatherlessSignature,
        ).poll()

        assertEquals(PollOutcome.Notified(70), result.outcome)
        assertEquals(emptyList<Triple<String, Double, Double>>(), weather.requested)
        assertEquals(listOf(null), notifier.clouds)
    }

    @Test
    fun `does not consult the forecast when the user has switched the gate off`() = runTest {
        val weather = Weather(CloudCover(100, 100, 0, 0))
        val notifier = Notifier()
        val settings = Settings(
            UserSettings(latitude = 55.95, longitude = -3.19, cloudGateEnabled = false),
        )

        val result = poller(70, settings, State(), notifier, weather = weather).poll()

        assertEquals(PollOutcome.Notified(70), result.outcome)
        assertEquals(emptyList<Triple<String, Double, Double>>(), weather.requested)
    }

    @Test
    fun `stays quiet during the user's quiet hours`() = runTest {
        val notifier = Notifier()
        val settings = Settings(
            UserSettings(
                latitude = 55.95,
                longitude = -3.19,
                quietHours = QuietHours(23 * 60, 7 * 60),
            ),
        )

        val result = poller(
            70,
            settings,
            State(),
            notifier,
            localMinuteOfDay = 2 * 60,
        ).poll()

        assertEquals(PollOutcome.Quiet(70, AlertDecision.InQuietHours), result.outcome)
        assertTrue(notifier.notified.isEmpty())
    }

    @Test
    fun `comes back at the quiet rate on a dark, unremarkable night`() = runTest {
        val result = poller(5, settingsAt(), State(), Notifier()).poll()

        assertEquals(PollingPolicy.Reason.QUIET, result.next.reason)
        assertEquals(PollingPolicy.QUIET_MINUTES, result.next.delayMinutes)
    }

    @Test
    fun `sleeps until dusk rather than polling through the day`() = runTest {
        val result = poller(
            5,
            settingsAt(),
            State(),
            Notifier(),
            darkness = Darkness.Later(startsAt = nowMillis + 4 * 3_600_000, endsAt = null),
        ).poll()

        assertEquals(PollingPolicy.Reason.DAYLIGHT, result.next.reason)
        assertEquals(4 * 60, result.next.delayMinutes)
    }

    /**
     * Darkness needs no network, so a poll that reached nothing still knows
     * whether it is daylight. Without this the app would retry at the storm
     * rate all afternoon on a phone that happened to be offline at dawn.
     */
    @Test
    fun `still sleeps through the day when the poll failed entirely`() = runTest {
        val result = poller(
            70,
            settingsAt(),
            State(),
            Notifier(),
            failing = setOf(manifestUrl),
            darkness = Darkness.Later(startsAt = nowMillis + 6 * 3_600_000, endsAt = null),
        ).poll()

        assertTrue(result.outcome is PollOutcome.Failed)
        assertEquals(PollingPolicy.Reason.DAYLIGHT, result.next.reason)
    }

    @Test
    fun `goes dormant where it does not get dark at all`() = runTest {
        val result = poller(5, settingsAt(), State(), Notifier(), darkness = Darkness.None).poll()

        assertEquals(PollingPolicy.Reason.DORMANT, result.next.reason)
    }

    /**
     * The scheduler reads the cloud it already has rather than fetching one.
     * Spending a radio wake to decide how often to wake the radio would undo
     * the saving the whole policy exists for.
     */
    @Test
    fun `slows down for cloud it already knew about, without asking again`() = runTest {
        val weather = Weather(known = CloudCover(95, 95, 0, 0))

        val result = poller(5, settingsAt(), State(), Notifier(), weather = weather).poll()

        assertEquals(PollingPolicy.Reason.OVERCAST, result.next.reason)
        assertEquals(emptyList<Triple<String, Double, Double>>(), weather.requested)
    }

    /**
     * The UK quality bump, end to end. Edinburgh with a red AuroraWatch status
     * alerts on a grid reading that would otherwise be below the threshold.
     */
    @Test
    fun `lets a UK magnetometer reading raise a quiet grid`() = runTest {
        val notifier = Notifier()
        val red = """{"schema":1,"generated":"g","global_activity":"low",""" +
            """"max_probability":10,"oval_etag":"e1",""" +
            """"aurorawatch":{"status":"red","updated":"u","site_id":"AWN"}}"""

        val result = poller(10, settingsAt(), State(), notifier, statusBody = red).poll()

        assertEquals(PollOutcome.Notified(Likelihood.forLevel("red")!!), result.outcome)
        assertEquals(listOf(Likelihood.Source.AURORAWATCH), notifier.sources)
    }

    @Test
    fun `leaves a reading outside the UK to the global grid`() = runTest {
        val notifier = Notifier()
        val tromso = Settings(UserSettings(latitude = 69.65, longitude = 18.96))
        val red = """{"schema":1,"generated":"g","global_activity":"low",""" +
            """"max_probability":10,"oval_etag":"e1",""" +
            """"aurorawatch":{"status":"red","updated":"u","site_id":"AWN"}}"""

        // Tromso's own cell, so the assertion is that the grid was read and
        // AuroraWatch ignored - not merely that the grid was empty here.
        val result = poller(
            10,
            tromso,
            State(),
            notifier,
            statusBody = red,
            gridCell = 70 to 19,
        ).poll()

        assertEquals(PollOutcome.Quiet(10, AlertDecision.BelowThreshold), result.outcome)
    }

    /**
     * The notification is not enough on its own to discharge AuroraWatch's
     * attribution requirement. Most polls are quiet and post nothing, and the
     * number they produced still sits on the screen until the next one - so the
     * screen has to know where it came from.
     */
    @Test
    fun `records that a reading came from the UK layer`() = runTest {
        val state = State()
        val amber = """{"schema":1,"generated":"g","global_activity":"low",""" +
            """"max_probability":10,"oval_etag":"e1",""" +
            """"aurorawatch":{"status":"amber","updated":"u","site_id":"AWN"}}"""

        // Threshold above the amber reading, so this is the quiet path - the
        // one the notification does not cover.
        poller(10, settingsAt(threshold = 90), state, Notifier(), statusBody = amber).poll()

        assertTrue(state.value.lastFromAuroraWatch)
    }

    @Test
    fun `records a global grid reading as not from the UK layer`() = runTest {
        val state = State()

        poller(10, settingsAt(threshold = 90), state, Notifier()).poll()

        assertFalse(state.value.lastFromAuroraWatch)
    }

    /**
     * A failed poll keeps the last reading on the screen, so it has to keep the
     * credit that goes with it too. Clearing the flag alone would leave an
     * AuroraWatch number displayed with no attribution at all.
     */
    @Test
    fun `leaves the recorded source alone when the poll fails`() = runTest {
        val state = State(AlertState(lastProbability = 55, lastFromAuroraWatch = true))

        poller(10, settingsAt(), state, Notifier(), failing = setOf(statusUrl)).poll()

        assertTrue(state.value.lastFromAuroraWatch)
    }

    @Test
    fun `calls for storm mode when a big display is overhead on a clear night`() = runTest {
        val weather = Weather(known = CloudCover(5, 0, 0, 5))

        val result = poller(
            StormMode.ENTER_PROBABILITY + 10,
            settingsAt(),
            State(),
            Notifier(),
            weather = weather,
        ).poll()

        assertTrue(result.storm)
    }

    @Test
    fun `does not call for storm mode on an ordinary night`() = runTest {
        val weather = Weather(known = CloudCover(5, 0, 0, 5))

        val result = poller(20, settingsAt(), State(), Notifier(), weather = weather).poll()

        assertFalse(result.storm)
    }

    /**
     * Storm mode running is not the same as storm mode being right, and a poll
     * that reached nothing has learned neither. Ending an event because the
     * network flickered would drop the tracker mid-display.
     */
    @Test
    fun `leaves storm mode alone when the poll reached nothing`() = runTest {
        val result = poller(
            90,
            settingsAt(),
            State(),
            Notifier(),
            failing = setOf(manifestUrl),
            stormRunning = true,
        ).poll()

        assertTrue(result.outcome is PollOutcome.Failed)
        assertTrue(result.storm)
    }

    @Test
    fun `ends storm mode once the display has faded`() = runTest {
        val weather = Weather(known = CloudCover(5, 0, 0, 5))

        val result = poller(
            StormMode.LEAVE_PROBABILITY - 1,
            settingsAt(),
            State(),
            Notifier(),
            weather = weather,
            stormRunning = true,
        ).poll()

        assertFalse(result.storm)
    }

    /**
     * Somebody who has switched the cloud gate off has said cloud is not to
     * decide anything for them, and with it off no forecast is ever fetched in
     * the background. Storm mode went on requiring a recent one all the same,
     * so for them it could never start on its own - whatever was overhead.
     */
    @Test
    fun `calls for storm mode on an unknown sky when the cloud gate is off`() = runTest {
        val settings = settingsAt()
        settings.value = settings.value.copy(cloudGateEnabled = false)

        val result = poller(
            StormMode.ENTER_PROBABILITY + 10,
            settings,
            State(),
            Notifier(),
            weather = Weather(known = null),
        ).poll()

        assertTrue(result.storm)
    }

    /** Off means off: a reading the screen happened to fetch does not count either. */
    @Test
    fun `calls for storm mode under known cloud when the cloud gate is off`() = runTest {
        val settings = settingsAt()
        settings.value = settings.value.copy(cloudGateEnabled = false)

        val result = poller(
            StormMode.ENTER_PROBABILITY + 10,
            settings,
            State(),
            Notifier(),
            weather = Weather(known = CloudCover(100, 100, 0, 0)),
        ).poll()

        assertTrue(result.storm)
    }

    /** With the gate on, nothing about this has changed: no reading, no start. */
    @Test
    fun `still waits for a forecast before storm mode when the cloud gate is on`() = runTest {
        val result = poller(
            StormMode.ENTER_PROBABILITY + 10,
            settingsAt(),
            State(),
            Notifier(),
            weather = Weather(known = null),
        ).poll()

        assertFalse(result.storm)
    }

    @Test
    fun `falls back to the flat interval when there is nowhere to compute a schedule for`() =
        runTest {
            val settings = Settings(UserSettings(pollIntervalMinutes = 15))

            val result = poller(70, settings, State(), Notifier()).poll()

            assertEquals(PollOutcome.NoLocation, result.outcome)
            assertEquals(15, result.next.delayMinutes)
        }

    /**
     * A night of readings set aside as too old was a journal that could not
     * say whether the phone had no network or the server had nothing newer.
     */
    @Test
    fun `a reading too old to go by says why no newer one was had`() = runTest {
        val offline = poller(
            70, settingsAt(), State(), Notifier(),
            failing = setOf(statusUrl, ovalUrl),
            cache = heldFor(2 * 3_600_000L),
        ).poll()

        assertTrue(offline.outcome.toString(), offline.outcome.toString().contains("offline"))
    }
}
