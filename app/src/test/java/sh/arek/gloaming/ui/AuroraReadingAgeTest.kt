package sh.arek.gloaming.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.data.AlertState
import sh.arek.gloaming.data.UserSettings

/**
 * The age Tonight gives the aurora reading.
 *
 * A phone that cannot reach the CDN goes on polling, so the last poll can be a
 * minute old while the reading it held on to is hours old. The reading's age
 * is when it arrived, and saying "checked a minute ago" beside it would be
 * the screen vouching for a number nobody has refreshed.
 */
class AuroraReadingAgeTest {

    private val now = 1_800_000_000_000L
    private val minute = 60_000L

    private fun state(alertState: AlertState) = MainUiState(
        settings = UserSettings(latitude = 55.95, longitude = -3.19, threshold = 30),
        alertState = alertState,
        latitudeInput = "",
        longitudeInput = "",
        quietFromInput = "23:00",
        quietUntilInput = "07:00",
        batteryExempt = true,
        notificationsAllowed = true,
        nowMillis = now,
    )

    @Test
    fun `a reading held since long before the last poll is said to be that old`() {
        val reading = auroraReading(
            state(AlertState(lastProbability = 20, lastPollAt = now - minute, lastReadingAt = now - 240 * minute)),
        )!!

        assertTrue(reading.words, reading.words.contains("too old to go by"))
        assertTrue(reading.words, reading.words.contains("4 hours ago"))
        assertFalse(reading.prominent)
    }

    @Test
    fun `a state from before the arrival was kept goes by the poll`() {
        val reading = auroraReading(state(AlertState(lastProbability = 20, lastPollAt = now - 5 * minute)))!!

        assertTrue(reading.words, reading.words.contains("5 minutes ago"))
    }
}
