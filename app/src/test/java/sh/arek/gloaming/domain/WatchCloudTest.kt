package sh.arek.gloaming.domain

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.astronomy.Darkness
import sh.arek.gloaming.data.CloudCover
import sh.arek.gloaming.data.HourlyCover
import sh.arek.gloaming.data.SettingsStore
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.data.WeatherSource

/**
 * The cloud reading a running watch is judged against.
 *
 * Storm mode ends when the sky closes in, and says so where Android asks what
 * the service is for. It could not: the only reading it ever saw was the one an
 * alert had fetched before the watch began, nothing fetched another while it
 * ran, and once that one was three hours old it counted as no reading at all -
 * which a running watch is told to ride out. A watch started under a clear sky
 * ran to its cap under any cloud that followed.
 */
class WatchCloudTest {

    private val hour = 3_600_000L
    private val clear = CloudCover(total = 5, low = 0, mid = 0, high = 5)
    private val overcast = CloudCover(total = 100, low = 100, mid = 0, high = 0)
    private val dark = Darkness.Now(endsAt = null)

    private class Settings(var value: UserSettings) : SettingsStore {
        override fun read() = value
        override fun write(settings: UserSettings) { value = settings }
    }

    /**
     * A forecast source with the cache's one property that matters here: what
     * a fetch brings back is what is known afterwards.
     */
    private class Sky(private var known: CloudCover?, var overhead: CloudCover?) : WeatherSource {
        val asked = mutableListOf<Triple<String, Double, Double>>()

        override suspend fun cloudCover(baseUrl: String, latitude: Double, longitude: Double): CloudCover? {
            asked += Triple(baseUrl, latitude, longitude)
            known = overhead ?: throw java.io.IOException("offline")
            return known
        }

        override fun lastKnown(latitude: Double, longitude: Double): CloudCover? = known

        override fun forecast(latitude: Double, longitude: Double) = emptyList<HourlyCover>()
    }

    private val located = UserSettings(latitude = 55.95, longitude = -3.19)

    /**
     * The watch's poll and its forecast share one bound, the aurora stage's,
     * so a forecast waited for as long as it took left the poll what
     * remained - nothing, on a slow night - and the live figure went stale
     * under a watch still running. Two seconds, and the reading lands when
     * it lands.
     */
    @Test
    fun `a slow forecast is waited for two seconds and still arrives`() = runTest {
        val slow = object : WeatherSource {
            var known: CloudCover? = null
            override suspend fun cloudCover(baseUrl: String, latitude: Double, longitude: Double): CloudCover? {
                kotlinx.coroutines.delay(9_000L)
                known = overcast
                return known
            }
            override fun lastKnown(latitude: Double, longitude: Double): CloudCover? = known
            override fun forecast(latitude: Double, longitude: Double) = emptyList<HourlyCover>()
        }

        WatchCloud(SignedManifest.repository(), slow, Settings(located), { 0L }).refresh()

        assertEquals(GateForecast.ALLOWANCE_MILLIS, testScheduler.currentTime)
        assertEquals(null, slow.known)
        testScheduler.advanceUntilIdle()
        assertEquals(overcast, slow.known)
    }

    private fun watchCloud(sky: Sky, settings: UserSettings = located, now: () -> Long = { 0L }) =
        WatchCloud(SignedManifest.repository(), sky, Settings(settings), now)

    @Test
    fun `a running watch ends once the sky has closed in since it began`() = runTest {
        val sky = Sky(known = clear, overhead = overcast)
        assertTrue(
            "the watch would not have been running in the first place",
            StormMode.shouldRun(running = true, probability = 70, darkness = dark, cloud = sky.lastKnown(55.95, -3.19)),
        )

        watchCloud(sky).refresh()

        assertEquals(
            listOf(Triple("https://api.open-meteo.com/v1/forecast", 55.95, -3.19)),
            sky.asked,
        )
        assertFalse(
            "watched on under cloud it had not looked at",
            StormMode.shouldRun(running = true, probability = 70, darkness = dark, cloud = sky.lastKnown(55.95, -3.19)),
        )
    }

    /**
     * At most one question an hour, counted here as well as by the cache
     * underneath. The cache answers from what it holds for an hour after a
     * fetch that worked; a fetch that failed leaves nothing to answer from, and
     * a watch polls every two minutes.
     */
    @Test
    fun `asks at most once an hour however often the watch polls`() = runTest {
        val sky = Sky(known = clear, overhead = null)
        var now = 0L
        val cloud = watchCloud(sky, now = { now })

        repeat(30) {
            cloud.refresh()
            now += StormMode.POLL_MINUTES * 60_000L
        }
        assertEquals("asked again inside the hour, after a fetch that failed", 1, sky.asked.size)

        now = hour
        cloud.refresh()
        assertEquals(2, sky.asked.size)
    }

    /** With the gate off, cloud decides nothing for this user and nothing is asked. */
    @Test
    fun `asks nothing while the cloud gate is off`() = runTest {
        val sky = Sky(known = null, overhead = overcast)

        watchCloud(sky, located.copy(cloudGateEnabled = false)).refresh()

        assertTrue(sky.asked.isEmpty())
    }

    @Test
    fun `asks nothing with no position to ask about`() = runTest {
        val sky = Sky(known = null, overhead = overcast)

        watchCloud(sky, UserSettings()).refresh()

        assertTrue(sky.asked.isEmpty())
    }

    /** A forecast that cannot be reached must not cost the watch its poll. */
    @Test
    fun `a fetch that fails is not a failure of the watch`() = runTest {
        val sky = Sky(known = clear, overhead = null)

        watchCloud(sky).refresh()

        assertEquals(clear, sky.lastKnown(55.95, -3.19))
    }
}
