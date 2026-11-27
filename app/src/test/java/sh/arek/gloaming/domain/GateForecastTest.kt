package sh.arek.gloaming.domain

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import sh.arek.gloaming.data.CloudCover
import sh.arek.gloaming.data.UserSettings

/**
 * What the gate goes by when the forecast it asked for does not come: the
 * reading already held where the forecast was only late, and nothing where
 * the manifest names no forecast at all.
 */
class GateForecastTest {

    private val user = UserSettings(latitude = 55.95, longitude = -3.19, cloudGateEnabled = true)
    private val overcast = CloudCover(total = 100, low = 100, mid = 0, high = 0)
    private val clear = CloudCover(total = 0, low = 0, mid = 0, high = 0)
    private val endpoint = "https://api.open-meteo.com/v1/forecast"

    private fun late(known: CloudCover?) = SlowSky(takesMillis = 18_000L, cover = clear, known = known)

    @Test
    fun `a forecast that is late is answered by the one held, by either way of asking`() = runTest {
        assertEquals(
            overcast,
            GateForecast.cloudCover(SignedManifest.repository(), late(overcast), user, 55.95, -3.19),
        )
        assertEquals(overcast, GateForecast.cloudCover(endpoint, late(overcast), user, 55.95, -3.19))
    }

    @Test
    fun `a forecast that is late with none held is unknown`() = runTest {
        assertNull(GateForecast.cloudCover(SignedManifest.repository(), late(null), user, 55.95, -3.19))
        assertNull(GateForecast.cloudCover(endpoint, late(null), user, 55.95, -3.19))
    }

    /**
     * A manifest that names no forecast has withdrawn it: the source moved,
     * or was switched off. A reading held from before is then not one to go
     * on holding notices back with for three hours, and both ways of asking
     * must agree about that.
     */
    @Test
    fun `where the manifest names no forecast the cloud is unknown, whatever is held`() = runTest {
        val nowhere = SignedManifest.naming(emptyMap())
        val sky = late(overcast)

        assertNull(GateForecast.cloudCover(nowhere, sky, user, 55.95, -3.19))
        assertNull(GateForecast.cloudCover(null, sky, user, 55.95, -3.19))
        assertEquals(0, sky.asked)
    }

    @Test
    fun `with the gate off nothing is asked and nothing held is read`() = runTest {
        val off = user.copy(cloudGateEnabled = false)
        val sky = late(overcast)

        assertNull(GateForecast.cloudCover(SignedManifest.repository(), sky, off, 55.95, -3.19))
        assertNull(GateForecast.cloudCover(endpoint, sky, off, 55.95, -3.19))
        assertEquals(0, sky.asked)
    }
}
