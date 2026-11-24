package sh.arek.gloaming.domain

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import sh.arek.gloaming.PinnedClock
import java.util.TimeZone

/**
 * The one place the clock becomes "what time is it for this person".
 *
 * Quiet hours hang on it: every poller asks it for the minute of the day and
 * compares that with the hours the user asked to be left alone. Every poller
 * test hands in a constant instead, so until this test the function itself
 * could have read UTC, and the suite would have stayed green while alerts
 * arrived at three in the morning everywhere but Greenwich.
 */
class LocalMinuteOfDayTest {

    @get:Rule
    val clock = PinnedClock("UTC")

    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()

    private fun minuteIn(zone: String, iso: String): Int {
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        return deviceLocalMinuteOfDay(at(iso))
    }

    @Test
    fun `is the minute on the phone's clock, not Greenwich's`() {
        assertEquals(22 * 60 + 15, minuteIn("UTC", "2026-11-23T22:15:00Z"))
        assertEquals(14 * 60 + 15, minuteIn("America/Los_Angeles", "2026-11-23T22:15:00Z"))
        assertEquals(11 * 60 + 15, minuteIn("Pacific/Auckland", "2026-11-23T22:15:00Z"))
    }

    @Test
    fun `follows a zone that is not a whole number of hours off`() {
        assertEquals(3 * 60 + 45, minuteIn("Asia/Kolkata", "2026-11-23T22:15:00Z"))
        assertEquals(4 * 60, minuteIn("Asia/Kathmandu", "2026-11-23T22:15:00Z"))
    }

    @Test
    fun `follows summer time`() {
        assertEquals(22 * 60 + 15, minuteIn("Europe/London", "2026-01-15T22:15:00Z"))
        assertEquals(23 * 60 + 15, minuteIn("Europe/London", "2026-07-15T22:15:00Z"))
    }

    /** The hour that happens twice reads the same on the clock both times, as the user's quiet hours mean it. */
    @Test
    fun `reads the clock on the night it goes back`() {
        assertEquals(1 * 60 + 30, minuteIn("Europe/London", "2026-10-25T00:30:00Z"))
        assertEquals(1 * 60 + 30, minuteIn("Europe/London", "2026-10-25T01:30:00Z"))
    }

    @Test
    fun `starts again at midnight`() {
        assertEquals(0, minuteIn("Europe/London", "2026-11-24T00:00:00Z"))
        assertEquals(23 * 60 + 59, minuteIn("Europe/London", "2026-11-23T23:59:59Z"))
    }
}
