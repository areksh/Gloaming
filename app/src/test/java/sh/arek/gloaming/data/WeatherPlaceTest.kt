package sh.arek.gloaming.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.net.HttpFetcher
import sh.arek.gloaming.net.HttpResult

/**
 * Where the cloud reading is fetched and kept, depending on where it lives.
 *
 * With before-unlock alerting on, the cache is in device-encrypted storage, and
 * the settings mirror beside it holds the whole degree. The pollers fetched at
 * that, but the screen fetched at the precise position - so opening the app
 * put a position good to a kilometre where a phone not unlocked since boot
 * will hand it over, and the cache key flipped between the two, asking
 * Open-Meteo again each time.
 */
class WeatherPlaceTest {

    private val endpoint = "https://api.open-meteo.com/v1/forecast"

    private val body = """
        {"current":{"cloud_cover":40,"cloud_cover_low":10,"cloud_cover_mid":10,"cloud_cover_high":20},
         "hourly":{"time":[1800000000],"cloud_cover":[40]}}
    """.trimIndent()

    private class Fetcher(private val body: String) : HttpFetcher {
        val requested = mutableListOf<String>()

        override suspend fun get(url: String, etag: String?): HttpResult {
            requested += url
            return HttpResult.Ok(body.toByteArray(), null)
        }
    }

    private class Cache(var cached: CachedCloud? = null) : WeatherCache {
        override fun read() = cached
        override fun write(cached: CachedCloud) {
            this.cached = cached
        }
    }

    private val user = UserSettings(latitude = 55.9512, longitude = -3.1934, alertsBeforeUnlock = true)

    @Test
    fun `with the cache beside the mirror, the screen fetches and keeps the mirror's whole degree`() = runTest {
        val http = Fetcher(body)
        val cache = Cache()
        val weather = BootAware.weatherFor(OpenMeteoWeather(http, cache, now = { 0L }), BootAware.mirrorOf(user))

        weather.cloudCover(endpoint, user.latitude!!, user.longitude!!)

        assertTrue(http.requested.single(), http.requested.single().contains("latitude=56.0&longitude=-3.0"))
        assertEquals(56.0, cache.cached!!.latitude, 0.0)
        assertEquals(-3.0, cache.cached!!.longitude, 0.0)
    }

    /** What the poller fetched at, the screen reads back at the precise position. */
    @Test
    fun `a reading kept at the whole degree is read back at the precise position`() = runTest {
        val cache = Cache()
        val weather = BootAware.weatherFor(OpenMeteoWeather(Fetcher(body), cache, now = { 0L }), BootAware.mirrorOf(user))

        weather.cloudCover(endpoint, 56.0, -3.0)

        assertNotNull(weather.lastKnown(user.latitude!!, user.longitude!!))
        assertEquals(1, weather.forecast(user.latitude!!, user.longitude!!).size)
    }

    /** The user asked for the precise position before unlock, for passes; the mirror holds it. */
    @Test
    fun `with the precise position mirrored, it is kept as the poller keeps it`() = runTest {
        val http = Fetcher(body)
        val precise = user.copy(preciseLocationBeforeUnlock = true)
        val weather = BootAware.weatherFor(OpenMeteoWeather(http, Cache(), now = { 0L }), BootAware.mirrorOf(precise))

        weather.cloudCover(endpoint, precise.latitude!!, precise.longitude!!)

        assertTrue(http.requested.single(), http.requested.single().contains("latitude=55.95&longitude=-3.19"))
    }

    @Test
    fun `in credential storage nothing changes`() = runTest {
        val http = Fetcher(body)
        val weather = BootAware.weatherFor(OpenMeteoWeather(http, Cache(), now = { 0L }), mirror = null)

        weather.cloudCover(endpoint, user.latitude!!, user.longitude!!)

        assertTrue(http.requested.single(), http.requested.single().contains("latitude=55.95&longitude=-3.19"))
    }
}
