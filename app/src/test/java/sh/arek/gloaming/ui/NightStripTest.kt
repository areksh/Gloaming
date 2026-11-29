package sh.arek.gloaming.ui

import java.time.Instant
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import sh.arek.gloaming.PinnedClock
import sh.arek.gloaming.astronomy.EventKind
import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.astronomy.Visibility
import sh.arek.gloaming.satellites.PassChannel
import sh.arek.gloaming.satellites.SatellitePass

/** The one horizontal strip that draws the whole night. */
class NightStripTest {

    @get:Rule
    val clock = PinnedClock("Europe/London")

    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()

    private val hour = 3_600_000L
    private val min = 60_000L
    private val sunset = at("2026-12-14T15:39:00Z")
    private val sunrise = at("2026-12-15T08:37:00Z")

    private fun timeline(
        start: Long = sunset,
        end: Long = sunrise,
        now: Long? = null,
        rows: List<TimelineRow> = emptyList(),
        cloud: List<CloudSpan> = emptyList(),
        chart: UpChart? = null,
    ) = Timeline(
        startMillis = start,
        endMillis = end,
        rows = rows,
        cloud = cloud,
        nowMillis = now,
        chart = chart,
    )

    private fun pass(name: String, peak: Long) = SatellitePass(
        25544, name, PassChannel.Iss, peak - 240_000, 315.0, peak, 70.0, 180.0,
        peak + 240_000, 135.0, 450.0, true, null, null,
    )

    private fun passRow(name: String, peak: Long, pick: PickTag?) = TimelineRow(
        peak, clock(peak), passTitle(pass(name, peak)), passEnds(pass(name, peak)), RowTone.Normal,
        RowSubject.Pass(pass(name, peak)), pick,
    )

    @Test
    fun `whole night when not zoomed or not under way`() {
        val t = timeline(now = null)
        assertEquals(StripWindow(sunset, sunrise, zoomed = false), NightStrips.window(t, zoom = true))
        assertEquals(
            StripWindow(sunset, sunrise, zoomed = false),
            NightStrips.window(t.copy(nowMillis = sunset + 3 * hour), zoom = false),
        )
    }

    @Test
    fun `zooms to half an hour behind and two and a half ahead`() {
        val now = sunset + 3 * hour
        assertEquals(
            StripWindow(now - 30 * min, now + 150 * min, zoomed = true),
            NightStrips.window(timeline(now = now), zoom = true),
        )
    }

    @Test
    fun `zoom slides rather than running past either end`() {
        assertEquals(
            StripWindow(sunset, sunset + 3 * hour, zoomed = true),
            NightStrips.window(timeline(now = sunset + 10 * min), zoom = true),
        )
        assertEquals(
            StripWindow(sunrise - 3 * hour, sunrise, zoomed = true),
            NightStrips.window(timeline(now = sunrise - 20 * min), zoom = true),
        )
    }

    @Test
    fun `a night shorter than three hours is drawn whole`() {
        val t = timeline(start = sunset, end = sunset + 2 * hour, now = sunset + hour)
        assertEquals(StripWindow(sunset, sunset + 2 * hour, zoomed = true), NightStrips.window(t, zoom = true))
    }

    @Test
    fun `hour ticks every hour, every third named`() {
        val ticks = NightStrips.hourTicks(at("2026-12-14T15:39:00Z"), at("2026-12-14T21:10:00Z"), TimeZone.getTimeZone("Europe/London"))
        assertEquals(listOf(16, 17, 18, 19, 20, 21), ticks.map { it.hour })
        assertEquals(listOf(18, 21), ticks.filter { it.named }.map { it.hour })
    }

    @Test
    fun `hour ticks on the night the clocks go back`() {
        val ticks = NightStrips.hourTicks(at("2026-10-24T22:30:00Z"), at("2026-10-25T03:30:00Z"), TimeZone.getTimeZone("Europe/London"))
        assertEquals(listOf(0, 1, 1, 2, 3), ticks.map { it.hour })
        assertEquals(listOf(hour, hour, hour, hour), ticks.zipWithNext { a, b -> b.atMillis - a.atMillis })
    }

    @Test
    fun `hour ticks fall on the local hour where the zone is half an hour off`() {
        val kolkata = TimeZone.getTimeZone("Asia/Kolkata")
        val ticks = NightStrips.hourTicks(at("2026-12-14T12:10:00Z"), at("2026-12-14T15:40:00Z"), kolkata)
        assertEquals(listOf(18, 19, 20, 21), ticks.map { it.hour })
        assertEquals(listOf(at("2026-12-14T12:30:00Z"), at("2026-12-14T13:30:00Z"), at("2026-12-14T14:30:00Z"), at("2026-12-14T15:30:00Z")), ticks.map { it.atMillis })
    }

    @Test
    fun `ticks are the picked passes and events, with short labels`() {
        val issAt = sunset + 3 * hour
        val showerAt = sunset + 6 * hour
        val shower = SkyEvent(
            EventKind.MeteorShower, showerAt, showerAt - hour, showerAt + hour,
            "Geminids at their best", "Up to 120 an hour", Visibility.Good,
        )
        val rows = listOf(
            passRow("ISS (ZARYA)", issAt, PickTag.Go),
            passRow("CSS (TIANHE)", issAt + hour, null),
            TimelineRow(showerAt, clock(showerAt), shower.title, null, RowTone.Strong, RowSubject.Event(shower), PickTag.Also),
            TimelineRow(
                issAt + 2 * hour, clock(issAt + 2 * hour), "Saturn, 30 degrees high", "In the south",
                RowTone.Strong, RowSubject.Moon, PickTag.Go,
            ),
        )
        assertEquals(
            listOf(StripTick(issAt, "go out · ISS", PickTag.Go), StripTick(showerAt, "Geminids at their best", PickTag.Also)),
            NightStrips.ticks(timeline(rows = rows)),
        )
    }

    /** The go-out mark is the Go pick's own tick, named so, not a bracket of its own. */
    @Test
    fun `the go tick says go out`() {
        val issAt = sunset + 3 * hour
        val ticks = NightStrips.ticks(timeline(rows = listOf(passRow("ISS (ZARYA)", issAt, PickTag.Go))))
        assertEquals(listOf(StripTick(issAt, "go out · ISS", PickTag.Go)), ticks)
    }

    @Test
    fun `an also tick keeps its plain label`() {
        val issAt = sunset + 3 * hour
        val ticks = NightStrips.ticks(timeline(rows = listOf(passRow("ISS (ZARYA)", issAt, PickTag.Also))))
        assertEquals(listOf(StripTick(issAt, "ISS", PickTag.Also)), ticks)
    }

    /** A go pick that is a planet has a bar and no tick, and the trip out must still be marked. */
    @Test
    fun `a planet trip without a tick still says go out`() {
        val t = sunset + 2 * hour
        assertEquals(listOf(StripTick(t, "go out", PickTag.Go)), NightStrips.withGoOut(emptyList(), listOf(t + hour, t)))
    }

    @Test
    fun `a trip with a go tick adds nothing`() {
        val ticks = listOf(StripTick(sunset + hour, "go out · ISS", PickTag.Go))
        assertEquals(ticks, NightStrips.withGoOut(ticks, listOf(sunset + hour)))
    }

    @Test
    fun `the go out mark joins the ticks in time order`() {
        val also = StripTick(sunset + 3 * hour, "ISS", PickTag.Also)
        assertEquals(
            listOf(StripTick(sunset + hour, "go out", PickTag.Go), also),
            NightStrips.withGoOut(listOf(also), listOf(sunset + hour)),
        )
    }

    /**
     * Zoomed, a trip moment in view whose Go pass tick is not - a planet
     * picked beside it - still says go out; one wholly out of view does not.
     */
    @Test
    fun `the zoomed strip marks a trip moment in view whose go tick is not`() {
        val passAt = sunset + 2 * hour
        val planetAt = sunset + 4 * hour
        val t = timeline(now = planetAt, rows = listOf(passRow("ISS (ZARYA)", passAt, PickTag.Go)))
            .copy(trip = listOf(passAt, planetAt))
        val window = NightStrips.window(t, zoom = true)

        assertEquals(listOf(StripTick(planetAt, "go out", PickTag.Go)), NightStrips.stripTicks(t, window))
    }

    @Test
    fun `the zoomed strip adds no mark for a trip out of view`() {
        val tripAt = sunset + 9 * hour
        val t = timeline(now = sunset + hour).copy(trip = listOf(tripAt))
        val window = NightStrips.window(t, zoom = true)

        assertEquals(emptyList<StripTick>(), NightStrips.stripTicks(t, window))
    }

    /** The Go label is placed first, so it is the one that always gets its room. */
    @Test
    fun `the go label wins a crowded spot`() {
        val spans = listOf(LabelSpan(100f, 80f, go = false), LabelSpan(105f, 80f, go = true))
        assertEquals(listOf(17f, 108f), NightStrips.placeLabels(spans, stripWidth = 400f, pad = 3f))
    }

    @Test
    fun `a label is placed left where the right runs off the strip`() {
        val spans = listOf(LabelSpan(380f, 80f, go = false))
        assertEquals(listOf(297f), NightStrips.placeLabels(spans, stripWidth = 400f, pad = 3f))
    }

    /**
     * A Go label wider than half the strip fits neither side of a tick in the
     * middle; with the bracket gone it is the only "go out" there is, so it
     * sits centred on its tick, kept on the strip, rather than vanish.
     */
    @Test
    fun `a go label too wide for either side is centred on its tick`() {
        val spans = listOf(LabelSpan(164f, 233f, go = true))
        assertEquals(listOf(47.5f), NightStrips.placeLabels(spans, stripWidth = 328f, pad = 3f))
    }

    @Test
    fun `a centred go label is kept on the strip`() {
        val spans = listOf(LabelSpan(100f, 233f, go = true))
        assertEquals(listOf(0f), NightStrips.placeLabels(spans, stripWidth = 328f, pad = 3f))
    }

    @Test
    fun `a label with no room either side is dropped`() {
        val spans = listOf(LabelSpan(200f, 80f, go = true), LabelSpan(240f, 80f, go = false))
        assertEquals(listOf(203f, null), NightStrips.placeLabels(spans, stripWidth = 290f, pad = 3f))
    }

    @Test
    fun `short labels`() {
        assertEquals("ISS", shortLabel(passRow("ISS (ZARYA)", sunset, PickTag.Go)))
        assertEquals("Starlink train G6-77", shortLabel(passRow("Starlink train G6-77", sunset, PickTag.Go)))
        val planet = TimelineRow(sunset, clock(sunset), "Saturn, 30 degrees high", null, RowTone.Strong, RowSubject.Moon, PickTag.Go)
        assertEquals("Saturn", shortLabel(planet))
    }

    @Test
    fun `hidden where the cover is over the tolerance`() {
        val cloud = listOf(CloudSpan(sunset, sunset + hour, 30), CloudSpan(sunset + hour, sunset + 2 * hour, 80))
        assertFalse(NightStrips.hidden(cloud, sunset + 10 * min, tolerance = 50))
        assertTrue(NightStrips.hidden(cloud, sunset + hour + 10 * min, tolerance = 50))
        assertFalse(NightStrips.hidden(cloud, sunset + hour + 10 * min, tolerance = 80))
        assertFalse(NightStrips.hidden(cloud, sunset + 5 * hour, tolerance = 50))
    }

    @Test
    fun `summary says the night, the cloud and who is up, with no chart too`() {
        val words = NightStrips.summary(timeline(cloud = listOf(CloudSpan(sunset + 2 * hour, sunrise, 90))))
        assertEquals("Tonight from sunset at 15:39 to sunrise at 08:37. Mostly cloudy from 17:39.", words)
    }

    @Test
    fun `summary says now`() {
        val words = NightStrips.summary(timeline(now = sunset + 3 * hour))
        assertEquals("Tonight from sunset at 15:39 to sunrise at 08:37. Now 18:39.", words)
    }
}
