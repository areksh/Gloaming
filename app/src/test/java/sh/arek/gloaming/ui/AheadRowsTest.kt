package sh.arek.gloaming.ui

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import sh.arek.gloaming.astronomy.EventKind
import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.astronomy.Visibility

/** What Ahead hands the shared row sheet, and how it counts the kinds shown. */
class AheadRowsTest {

    private lateinit var zone: TimeZone
    private lateinit var locale: Locale

    @Before
    fun pin() {
        zone = TimeZone.getDefault()
        locale = Locale.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        Locale.setDefault(Locale.UK)
    }

    @After
    fun unpin() {
        TimeZone.setDefault(zone)
        Locale.setDefault(locale)
    }

    private fun event(
        kind: EventKind = EventKind.LunarEclipse,
        atMillis: Long = Calendar.getInstance().run {
            clear()
            set(2027, Calendar.MARCH, 14, 19, 5, 0)
            timeInMillis
        },
    ) = SkyEvent(
        kind = kind,
        at = atMillis,
        from = atMillis - 3_600_000L,
        until = atMillis + 3_600_000L,
        title = "Total eclipse of the moon",
        detail = "In the Earth's deep shadow.",
        visibility = Visibility.Good,
    )

    /**
     * The list is read in whatever zone the phone is in when it is read. Its
     * formatters used to be made once, when the class loaded, so somebody who
     * flew to see an eclipse had a list still keeping the time at home, over
     * a sheet that had moved with them.
     */
    @Test
    fun `a row's day and times follow the phone's zone as it changes`() {
        val shown = event() // 19:05 UTC on Sunday 14 March, from 18:05 to 20:05

        assertEquals("19:05 to 20:05", aheadRowTimes(shown))
        assertEquals("Sun" to "14", aheadRowDay(shown))

        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))

        assertEquals("04:05 to 05:05", aheadRowTimes(shown))
        assertEquals("Mon" to "15", aheadRowDay(shown))
    }

    /**
     * A window of days is not a pair of clock times. Venus at its brightest
     * is worth looking for across a week, and the end of that week printed as
     * a time of day read "01:47 to 01:47": one moment given as a range, with
     * nothing to say the second was six days after the first.
     */
    @Test
    fun `a window of days has no end time to print`() {
        val moment = event()
        val days = 3 * 24 * 3_600_000L
        val week = moment.copy(from = moment.at - days, until = moment.at + days)

        assertEquals("19:05", aheadRowTimes(week))
    }

    @Test
    fun `a span that runs overnight still has its end`() {
        val moment = event()
        val night = moment.copy(from = moment.at - 2 * 3_600_000L, until = moment.at + 9 * 3_600_000L)

        assertEquals("19:05 to 04:05", aheadRowTimes(night))
    }

    @Test
    fun `a moon phase is an instant and has no end to print`() {
        assertEquals("19:05", aheadRowTimes(event(kind = EventKind.MoonPhase)))
    }

    @Test
    fun `the sheet row carries the event itself`() {
        val shown = event()

        val row = eventRow(shown)

        assertEquals(RowSubject.Event(shown), row.subject)
        assertEquals(shown.at, row.atMillis)
        assertEquals(shown.title, row.title)
    }

    @Test
    fun `the sheet row says the day as well as the time`() {
        assertEquals("Sun 14 March, 19:05", eventRow(event()).time)
    }

    @Test
    fun `the sheet row leaves the detail to the sheet`() {
        // The sheet prints an event's own detail; a copy here would say it twice.
        assertNull(eventRow(event()).detail)
        assertEquals(RowTone.Normal, eventRow(event()).tone)
    }

    @Test
    fun `counts every kind as shown when none is hidden`() {
        assertEquals(EventKind.entries.size, kindsShowing(emptySet()))
        assertEquals(14, kindsShowing(emptySet()))
    }

    @Test
    fun `counts the kinds left after some are hidden`() {
        assertEquals(9, kindsShowing(setOf("MoonPhase", "MoonQuarter", "Season", "Constellation", "Comet")))
    }

    @Test
    fun `ignores a hidden name that is no longer a kind`() {
        assertEquals(13, kindsShowing(setOf("MoonPhase", "Retired")))
    }
}
