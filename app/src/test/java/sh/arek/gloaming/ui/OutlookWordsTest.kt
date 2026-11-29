package sh.arek.gloaming.ui

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import sh.arek.gloaming.PinnedClock
import sh.arek.gloaming.astronomy.Compass
import sh.arek.gloaming.astronomy.EventKind
import sh.arek.gloaming.astronomy.PlanetTonight
import sh.arek.gloaming.astronomy.SkyBody
import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.astronomy.Visibility
import sh.arek.gloaming.data.HourlyCover
import sh.arek.gloaming.domain.ClearSpell
import sh.arek.gloaming.domain.DarknessShortfall
import sh.arek.gloaming.domain.Excluded
import sh.arek.gloaming.domain.Gate
import sh.arek.gloaming.domain.Outlook
import sh.arek.gloaming.domain.OutlookReport
import sh.arek.gloaming.domain.Outlooks
import sh.arek.gloaming.domain.Pick
import sh.arek.gloaming.domain.PickKind
import sh.arek.gloaming.satellites.PassChannel
import sh.arek.gloaming.satellites.SatellitePass

/**
 * The sentence is the product, so the copy is pinned word for word. The
 * outlooks are built by hand: the decision has its own tests, and these are
 * about what is said of each one.
 */
class OutlookWordsTest {

    @get:Rule
    val clock = PinnedClock("Europe/London")

    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()

    private val now = at("2026-12-13T19:00:00Z")

    private fun report(
        outlook: Outlook,
        excluded: List<Excluded> = emptyList(),
        aurora: Int? = null,
        threshold: Int = 40,
        poleward: Compass = Compass.North,
    ) = OutlookReport(outlook, excluded, aurora, threshold, poleward)

    private fun planet(body: SkyBody, peakAt: Long, altitude: Double = 60.0, azimuth: Double = 180.0) =
        PlanetTonight(body, altitude, peakAt, azimuth, 0.5, null, null)

    private fun planetPick(body: SkyBody, time: String, altitude: Double = 60.0) =
        Pick(PickKind.Planet, body.label, at(time), planet = planet(body, at(time), altitude))

    private fun passPick(name: String, time: String) = Pick(
        PickKind.Pass,
        name,
        at(time),
        pass = SatellitePass(
            25544, name, PassChannel.Iss, at(time) - 240_000, 225.0, at(time), 60.0, 180.0,
            at(time) + 240_000, 45.0, 450.0, true, null, null,
        ),
    )

    private fun eventPick(kind: EventKind, title: String, time: String) = Pick(
        PickKind.Event,
        title,
        at(time),
        event = SkyEvent(kind, at(time), at(time), at(time), title, "", Visibility.Good),
    )

    private fun goOut(
        picks: List<Pick>,
        from: String? = null,
        until: String? = null,
        conditional: Boolean = false,
        underway: Boolean = false,
        allNight: Boolean = false,
        earlier: ClearSpell? = null,
        also: List<Pick> = emptyList(),
        openEnded: Boolean = false,
    ) = Outlook.GoOut(
        picks, from?.let(::at), until?.let(::at), conditional, underway, allNight, earlier, also, openEnded,
    )

    /** A forecast fetched yesterday stops at midnight: nothing is said of the clear sky ending there. */
    @Test
    fun `a clear run the forecast stops in is given no end`() {
        val saturn = listOf(planetPick(SkyBody.Saturn, "2026-12-13T21:00:00Z"))
        fun headline(underway: Boolean, earlier: ClearSpell? = null) = OutlookWords.headline(
            report(
                goOut(
                    saturn, from = "2026-12-13T20:00:00Z", until = "2026-12-14T00:00:00Z",
                    underway = underway, earlier = earlier, openEnded = true,
                ),
            ),
        )
        val earlier = ClearSpell(now, at("2026-12-13T19:30:00Z"), underway = true, allNight = false)

        assertEquals(
            listOf(
                "Clear as far as the forecast goes. Go out at 21:00 for Saturn.",
                "Cloudy until 20:00, then clear as far as the forecast goes. Go out at 21:00 for Saturn.",
                "Clear until 19:30, and again from 20:00, as far as the forecast goes. Go out at 21:00 for Saturn.",
            ),
            listOf(headline(underway = true), headline(underway = false), headline(underway = false, earlier)),
        )
    }

    // ---- headline and follow

    @Test
    fun `no location says nothing`() {
        val r = report(Outlook.NoLocation)

        assertNull(OutlookWords.headline(r))
        assertNull(OutlookWords.follow(r, now))
    }

    @Test
    fun `a clear spell later in the night names when it starts and how long it lasts`() {
        val r = report(
            goOut(
                listOf(planetPick(SkyBody.Saturn, "2026-12-13T23:50:00Z"), passPick("Tiangong", "2026-12-14T00:10:00Z")),
                from = "2026-12-13T23:40:00Z",
                until = "2026-12-14T02:40:00Z",
            ),
            aurora = 12,
        )

        assertEquals(
            "Cloudy until 23:40, then three clear hours. Go out at midnight for Saturn and Tiangong.",
            OutlookWords.headline(r),
        )
        assertNull(OutlookWords.follow(r, now))
    }

    /**
     * The pick's clear run is not the night's first. "Cloudy until 04:00" here
     * sat over a timeline that opened with "Clear until 22:00".
     */
    @Test
    fun `a later spell after one under way says both rather than cloudy until`() {
        val r = report(
            goOut(
                listOf(passPick("H-2A R/B", "2026-12-14T05:41:00Z")),
                from = "2026-12-14T04:00:00Z",
                until = "2026-12-14T06:00:00Z",
                earlier = ClearSpell(now, at("2026-12-13T22:00:00Z"), underway = true, allNight = false),
            ),
        )

        assertEquals(
            "Clear until 22:00, and again from 04:00 to 06:00. Go out at 05:41 for H-2A rocket body.",
            OutlookWords.headline(r),
        )
    }

    @Test
    fun `a later spell after one still to come names both`() {
        val r = report(
            goOut(
                listOf(planetPick(SkyBody.Saturn, "2026-12-14T02:00:00Z")),
                from = "2026-12-14T01:00:00Z",
                until = "2026-12-14T03:00:00Z",
                earlier = ClearSpell(
                    at("2026-12-13T20:00:00Z"),
                    at("2026-12-13T21:00:00Z"),
                    underway = false,
                    allNight = false,
                ),
            ),
        )

        assertEquals(
            "Clear from 20:00 to 21:00, and again from 01:00 to 03:00. Go out at 02:00 for Saturn.",
            OutlookWords.headline(r),
        )
    }

    /** A pass is over in four minutes: the run it is in starting at midnight is not when to go out. */
    @Test
    fun `a pass later in a clear run is given its own time, not the run's start`() {
        val r = report(
            goOut(
                listOf(passPick("ISS (ZARYA)", "2026-12-14T03:10:00Z")),
                from = "2026-12-14T00:00:00Z",
                until = "2026-12-14T05:00:00Z",
            ),
        )

        assertEquals(
            "Cloudy until 00:00, then five clear hours. Go out at 03:10 for ISS (ZARYA).",
            OutlookWords.headline(r),
        )
    }

    /**
     * The picks are in time order, so a pass need not be the first named. Its
     * own time is said all the same: the start of the clear run, or a planet's
     * time ten minutes before it, is not when to look for a four-minute pass.
     */
    @Test
    fun `a pass named after a planet in a later clear run is given its own time`() {
        val r = report(
            goOut(
                listOf(planetPick(SkyBody.Jupiter, "2026-12-14T02:00:00Z"), passPick("ISS (ZARYA)", "2026-12-14T02:10:00Z")),
                from = "2026-12-14T00:00:00Z",
                until = "2026-12-14T04:00:00Z",
            ),
        )

        assertEquals(
            "Cloudy until 00:00, then four clear hours. Go out at 02:00 for Jupiter, and at 02:10 for ISS (ZARYA).",
            OutlookWords.headline(r),
        )
    }

    @Test
    fun `a dated event later in a clear run is given its own time`() {
        val r = report(
            goOut(
                listOf(eventPick(EventKind.Occultation, "The moon passes in front of Saturn", "2026-12-13T23:15:00Z")),
                from = "2026-12-13T22:00:00Z",
                until = "2026-12-14T02:00:00Z",
            ),
        )

        assertEquals(
            "Cloudy until 22:00, then four clear hours. Go out at 23:15 for the moon passing in front of Saturn.",
            OutlookWords.headline(r),
        )
    }

    /**
     * A shower is there for hours, so it is gone out for from the time it
     * was picked for - which is where its row is, not the clear run's start.
     */
    @Test
    fun `a shower later in a clear run is gone out for from its own time`() {
        val r = report(
            goOut(
                listOf(eventPick(EventKind.MeteorShower, "Geminids at their best", "2026-12-14T01:00:00Z")),
                from = "2026-12-13T22:00:00Z",
                until = "2026-12-14T02:00:00Z",
            ),
        )

        assertEquals(
            "Cloudy until 22:00, then four clear hours. Go out from 01:00 for the Geminids.",
            OutlookWords.headline(r),
        )
    }

    @Test
    fun `a one hour spell is an hour and an early spell starts from its time, the planet at its own`() {
        val r = report(
            goOut(
                listOf(planetPick(SkyBody.Jupiter, "2026-12-13T21:30:00Z")),
                from = "2026-12-13T21:15:00Z",
                until = "2026-12-13T22:15:00Z",
            ),
        )

        assertEquals(
            "Cloudy until 21:15, then an hour of clear sky. Go out at 21:30 for Jupiter.",
            OutlookWords.headline(r),
        )
    }

    @Test
    fun `a spell under way says when it ends`() {
        val r = report(
            goOut(
                listOf(planetPick(SkyBody.Saturn, "2026-12-13T20:00:00Z")),
                from = "2026-12-13T19:00:00Z",
                until = "2026-12-14T01:30:00Z",
                underway = true,
            ),
        )

        assertEquals("Clear until 01:30. Go out at 20:00 for Saturn.", OutlookWords.headline(r))
    }

    @Test
    fun `a night clear throughout says so`() {
        val r = report(
            goOut(
                listOf(planetPick(SkyBody.Saturn, "2026-12-13T20:00:00Z")),
                from = "2026-12-13T19:00:00Z",
                until = "2026-12-14T07:50:00Z",
                underway = true,
                allNight = true,
            ),
        )

        assertEquals("Clear all night. Go out at 20:00 for Saturn.", OutlookWords.headline(r))
    }

    @Test
    fun `without a forecast the sentence is conditional`() {
        val r = report(goOut(listOf(planetPick(SkyBody.Saturn, "2026-12-13T22:20:00Z")), conditional = true))

        assertEquals("If it is clear, go out at 22:20 for Saturn.", OutlookWords.headline(r))
    }

    @Test
    fun `a pick outside the clear hours leaves the clear hours out`() {
        val r = report(goOut(listOf(eventPick(EventKind.SolarEclipse, "Partial eclipse of the sun", "2026-12-14T08:10:00Z"))))

        assertEquals("Go out at 08:10 for the partial eclipse of the sun.", OutlookWords.headline(r))
    }

    @Test
    fun `an occultation reads as the moon passing`() {
        val r = report(
            goOut(
                listOf(eventPick(EventKind.Occultation, "The moon passes in front of Saturn", "2026-12-13T21:00:00Z")),
                conditional = true,
            ),
        )

        assertEquals(
            "If it is clear, go out at 21:00 for the moon passing in front of Saturn.",
            OutlookWords.headline(r),
        )
    }

    @Test
    fun `a shower is named as the shower, and gone out for from its time`() {
        val r = report(
            goOut(
                listOf(eventPick(EventKind.MeteorShower, "Geminids at their best", "2026-12-14T01:00:00Z")),
                conditional = true,
            ),
        )

        assertEquals("If it is clear, go out from 01:00 for the Geminids.", OutlookWords.headline(r))
    }

    @Test
    fun `a moon that hides a shower is the headline and the planet is the follow`() {
        val jupiter = planetPick(SkyBody.Jupiter, "2026-12-13T22:00:00Z", altitude = 62.0)
        val r = report(
            goOut(
                listOf(jupiter),
                from = "2026-12-13T19:00:00Z",
                until = "2026-12-14T07:50:00Z",
                underway = true,
                allNight = true,
            ),
            excluded = listOf(Excluded("Leonids at their best", at("2026-12-14T01:00:00Z"), Gate.Moon, "92")),
        )

        assertEquals(
            "Clear all night, but the moon will hide most of the Leonids: it is 92% lit and up.",
            OutlookWords.headline(r),
        )
        assertEquals(
            "Jupiter is still worth a look, high in the south around 22:00.",
            OutlookWords.follow(r, now),
        )
    }

    @Test
    fun `a planet judged away from its peak gets no direction`() {
        val clamped = Pick(
            PickKind.Planet, "Jupiter", at("2026-12-13T22:00:00Z"),
            planet = planet(SkyBody.Jupiter, at("2026-12-13T14:00:00Z")),
        )
        val r = report(
            goOut(listOf(clamped), conditional = true),
            excluded = listOf(Excluded("Leonids at their best", at("2026-12-14T01:00:00Z"), Gate.Moon, "92")),
        )

        assertEquals("Jupiter is still worth a look.", OutlookWords.follow(r, now))
    }

    @Test
    fun `an aurora held back by the moon is not blamed on a shower`() {
        val r = report(
            goOut(listOf(planetPick(SkyBody.Saturn, "2026-12-13T20:00:00Z")), conditional = true),
            excluded = listOf(Excluded(Outlooks.AURORA_SUBJECT, null, Gate.Moon, "92")),
        )

        assertEquals("If it is clear, go out at 20:00 for Saturn.", OutlookWords.headline(r))
    }

    @Test
    fun `aurora now names the probability and how long it stays clear`() {
        val r = report(Outlook.AuroraNow(65, at("2026-12-14T01:30:00Z"), conditional = false))

        assertEquals(
            "Aurora likely now: 65% here. Look north, low down, while it stays clear until 01:30.",
            OutlookWords.headline(r),
        )
        assertEquals(
            "It can fade within the hour. Watch tonight keeps checking every 2 minutes.",
            OutlookWords.follow(r, now),
        )
    }

    @Test
    fun `aurora now without a forecast is conditional`() {
        val r = report(Outlook.AuroraNow(65, null, conditional = true))

        assertEquals(
            "If it is clear, aurora is likely now: 65% here. Look north, low down.",
            OutlookWords.headline(r),
        )
    }

    /** Below the equator the aurora is the aurora australis, low in the south. */
    @Test
    fun `aurora now sends an observer below the equator south`() {
        val clear = report(
            Outlook.AuroraNow(65, at("2026-12-14T01:30:00Z"), conditional = false),
            poleward = Compass.South,
        )
        val conditional = report(Outlook.AuroraNow(65, null, conditional = true), poleward = Compass.South)

        assertEquals(
            "Aurora likely now: 65% here. Look south, low down, while it stays clear until 01:30.",
            OutlookWords.headline(clear),
        )
        assertEquals(
            "If it is clear, aurora is likely now: 65% here. Look south, low down.",
            OutlookWords.headline(conditional),
        )
    }

    @Test
    fun `noctilucent clouds are looked for towards the nearer pole`() {
        assertEquals(
            "Noctilucent clouds are possible low in the north tonight.",
            OutlookWords.follow(report(Outlook.NoNight(noctilucent = true)), now),
        )
        assertEquals(
            "Noctilucent clouds are possible low in the south tonight.",
            OutlookWords.follow(report(Outlook.NoNight(noctilucent = true), poleward = Compass.South), now),
        )
    }

    @Test
    fun `overcast names what the cloud cost and when it clears`() {
        val missed = eventPick(EventKind.MeteorShower, "Geminids at their best", "2026-12-14T01:00:00Z")
        val r = report(
            Outlook.Overcast(
                ClearSpell(at("2026-12-14T21:00:00Z"), at("2026-12-15T02:00:00Z"), underway = false, allNight = false),
                missed,
            ),
        )

        assertEquals("Overcast all night. Nothing worth going out for.", OutlookWords.headline(r))
        // The clear spell is the card's to say, so the line under says only what the cloud costs.
        assertEquals("The Geminids peak tonight.", OutlookWords.follow(r, now))
        assertEquals("Tomorrow from 21:00 until 02:00", OutlookWords.nextClear(r.outlook as Outlook.Overcast, now))
    }

    /**
     * The forecast runs two days from midnight GMT, so for tomorrow night it
     * stops at midnight: a spell still clear then has no end the forecast knows.
     */
    @Test
    fun `a next clear spell that runs past the end of the forecast is given no end`() {
        val forecast = (0 until 48).map {
            HourlyCover(at("2026-12-13T00:00:00Z") + it * 3_600_000L, if (it >= 45) 10 else 90)
        }
        val spell = ClearSpell.first(
            forecast, 50, at("2026-12-14T16:20:00Z"), at("2026-12-15T07:50:00Z"), at("2026-12-14T16:20:00Z"),
        )

        assertEquals("Tomorrow from 21:00", OutlookWords.nextClear(Outlook.Overcast(spell, null), now))
    }

    @Test
    fun `overcast does not claim a peak that was judged at some other moment`() {
        val shower = eventPick(EventKind.MeteorShower, "Geminids at their best", "2026-12-14T01:00:00Z")
        val moved = shower.copy(atMillis = at("2026-12-14T03:00:00Z"))
        val r = report(Outlook.Overcast(null, moved))

        assertEquals("Cloud will hide the Geminids tonight.", OutlookWords.follow(r, now))
    }

    @Test
    fun `overcast names a distant clear spell by its day`() {
        val r = report(
            Outlook.Overcast(
                ClearSpell(at("2026-12-16T21:00:00Z"), at("2026-12-17T02:00:00Z"), underway = false, allNight = false),
                null,
            ),
        )

        assertNull(OutlookWords.follow(r, now))
        assertEquals("Wednesday from 21:00 until 02:00", OutlookWords.nextClear(r.outlook as Outlook.Overcast, now))
    }

    @Test
    fun `next clear spell after midnight is named by its day, and none to name`() {
        // The next clear spell is the night after the one under way, so at one
        // in the morning under "Overcast all night" it is not "tonight".
        val small = at("2026-12-14T01:00:00Z")
        val next = Outlook.Overcast(
            ClearSpell(at("2026-12-14T21:00:00Z"), at("2026-12-15T01:00:00Z"), underway = false, allNight = false),
            null,
        )
        assertEquals("Monday from 21:00 until 01:00", OutlookWords.nextClear(next, small))
        assertNull(OutlookWords.nextClear(Outlook.Overcast(null, null), now))
        assertEquals("The forecast has no clear spell yet.", OutlookWords.follow(report(Outlook.Overcast(null, null)), now))
    }

    @Test
    fun `overcast with no spell in the forecast says so`() {
        val r = report(Outlook.Overcast(null, null))

        assertEquals("The forecast has no clear spell yet.", OutlookWords.follow(r, now))
    }

    @Test
    fun `a quiet night suggests something to learn`() {
        val r = report(Outlook.Quiet(at("2026-12-13T18:45:00Z"), "the Plough", conditional = false))

        assertEquals(
            "Clear and dark from 18:45, with nothing special on. A good night to learn the Plough.",
            OutlookWords.headline(r),
        )
        assertNull(OutlookWords.follow(r, now))
    }

    @Test
    fun `a quiet night without a forecast does not claim it is clear`() {
        val r = report(Outlook.Quiet(at("2026-12-13T18:45:00Z"), null, conditional = true))

        assertEquals("Dark from 18:45, with nothing special on.", OutlookWords.headline(r))
    }

    @Test
    fun `a quiet night with the moon hiding a shower says so`() {
        val r = report(
            Outlook.Quiet(at("2026-12-13T18:45:00Z"), null, conditional = false),
            excluded = listOf(Excluded("Leonids at their best", at("2026-12-14T01:00:00Z"), Gate.Moon, "92")),
            aurora = 12,
        )

        assertEquals(
            "Clear and dark from 18:45, but the moon will hide most of the Leonids: it is 92% lit and up.",
            OutlookWords.headline(r),
        )
        assertNull(OutlookWords.follow(r, now))
    }

    @Test
    fun `no night says only the moon and bright planets will show`() {
        val r = report(Outlook.NoNight(noctilucent = false))

        assertEquals(
            "It does not get properly dark tonight. Only the moon and the brightest planets will show.",
            OutlookWords.headline(r),
        )
        assertNull(OutlookWords.follow(r, now))
    }

    @Test
    fun `no night with noctilucent cloud possible mentions it`() {
        val r = report(Outlook.NoNight(noctilucent = true))

        assertEquals(
            "Noctilucent clouds are possible low in the north tonight.",
            OutlookWords.follow(r, now),
        )
    }

    @Test
    fun `without a forecast it will not guess`() {
        val r = report(Outlook.CannotTell(forecastHeld = false, elementsStale = false))

        assertEquals(
            "Gloaming cannot say what tonight holds: it has no recent forecast.",
            OutlookWords.headline(r),
        )
        assertEquals("Check now to fetch one.", OutlookWords.follow(r, now))
    }

    @Test
    fun `old satellite data alone says that, and advises fresh data`() {
        val r = report(Outlook.CannotTell(forecastHeld = true, elementsStale = true))

        assertEquals(
            "Gloaming cannot say when satellites pass: its satellite data is too old to trust.",
            OutlookWords.headline(r),
        )
        assertEquals("Check now to fetch fresh data.", OutlookWords.follow(r, now))
    }

    @Test
    fun `no forecast and old satellite data says both and advises fetching both`() {
        val r = report(Outlook.CannotTell(forecastHeld = false, elementsStale = true))

        assertEquals(
            "Gloaming cannot say what tonight holds: it has no recent forecast, " +
                "and its satellite data is too old to trust.",
            OutlookWords.headline(r),
        )
        assertEquals("Check now to fetch both.", OutlookWords.follow(r, now))
    }

    @Test
    fun `nothing missing still cannot tell, without blaming anything`() {
        val r = report(Outlook.CannotTell(forecastHeld = true, elementsStale = false))

        assertEquals("Gloaming cannot say what tonight holds.", OutlookWords.headline(r))
        assertEquals("Check now to refresh.", OutlookWords.follow(r, now))
    }

    @Test
    fun `two picks far apart in time each get their own`() {
        val r = report(
            goOut(
                listOf(planetPick(SkyBody.Saturn, "2026-12-13T23:00:00Z"), passPick("Tiangong", "2026-12-14T00:52:00Z")),
                conditional = true,
            ),
        )

        assertEquals(
            "If it is clear, go out at 23:00 for Saturn, and at 00:52 for Tiangong.",
            OutlookWords.headline(r),
        )
    }

    /** A planet is up for hours, so going out a few minutes before its time loses nothing. */
    @Test
    fun `a planet within a quarter of an hour shares the first time`() {
        val r = report(
            goOut(
                listOf(passPick("Tiangong", "2026-12-13T22:00:00Z"), planetPick(SkyBody.Saturn, "2026-12-13T22:15:00Z")),
                conditional = true,
            ),
        )

        assertEquals("If it is clear, go out at 22:00 for Tiangong and Saturn.", OutlookWords.headline(r))
    }

    /** A pass is over in four minutes, so it keeps its own time even a quarter of an hour on. */
    @Test
    fun `a pass within a quarter of an hour keeps its own time`() {
        val r = report(
            goOut(
                listOf(planetPick(SkyBody.Saturn, "2026-12-13T22:00:00Z"), passPick("Tiangong", "2026-12-13T22:15:00Z")),
                conditional = true,
            ),
        )

        assertEquals("If it is clear, go out at 22:00 for Saturn, and at 22:15 for Tiangong.", OutlookWords.headline(r))
    }

    @Test
    fun `a name with its own and is not run into the next`() {
        val r = report(
            goOut(
                listOf(
                    eventPick(EventKind.Conjunction, "Venus and Jupiter at their closest", "2026-12-13T22:00:00Z"),
                    planetPick(SkyBody.Saturn, "2026-12-13T22:05:00Z"),
                ),
                conditional = true,
            ),
        )

        assertEquals(
            "If it is clear, go out at 22:00 for Venus and Jupiter at their closest, and Saturn.",
            OutlookWords.headline(r),
        )
    }

    @Test
    fun `a moon conjunction reads as a noun phrase everywhere`() {
        val moonVenus = eventPick(EventKind.Conjunction, "The moon passes Venus", "2026-12-13T22:00:00Z")

        assertEquals(
            "If it is clear, go out at 22:00 for the moon passing Venus.",
            OutlookWords.headline(report(goOut(listOf(moonVenus), conditional = true))),
        )
        assertEquals(
            "Cloud will hide the moon passing Venus tonight.",
            OutlookWords.follow(report(Outlook.Overcast(null, moonVenus)), now),
        )
        assertEquals(
            "The moon passing Venus is still worth a look.",
            OutlookWords.follow(
                report(
                    goOut(listOf(moonVenus), conditional = true),
                    excluded = listOf(Excluded("Leonids at their best", 0L, Gate.Moon, "92")),
                ),
                now,
            ),
        )
    }

    @Test
    fun `a planet conjunction keeps its planet's capital`() {
        val pair = eventPick(EventKind.Conjunction, "Venus and Jupiter at their closest", "2026-12-13T22:00:00Z")

        assertEquals(
            "If it is clear, go out at 22:00 for Venus and Jupiter at their closest.",
            OutlookWords.headline(report(goOut(listOf(pair), conditional = true))),
        )
    }

    @Test
    fun `a spell's hours are counted down`() {
        val r = report(
            goOut(
                listOf(planetPick(SkyBody.Saturn, "2026-12-13T21:30:00Z")),
                from = "2026-12-13T21:00:00Z",
                until = "2026-12-13T23:30:00Z",
            ),
        )

        assertEquals(
            "Cloudy until 21:00, then two clear hours. Go out at 21:30 for Saturn.",
            OutlookWords.headline(r),
        )
    }

    // ---- excluded

    private fun excluded(
        gate: Gate,
        note: String? = null,
        darkness: DarknessShortfall? = null,
        kind: PickKind? = null,
        atMillis: Long? = 0L,
    ) = OutlookWords.excluded(Excluded("x", atMillis, gate, note, darkness, kind), 40, now)

    @Test
    fun `each gate has its own reason`() {
        assertEquals("Forecast 80% cloud when it crosses.", excluded(Gate.Cloud, "80"))
        assertEquals("The moon is up and 70% lit, which washes it out.", excluded(Gate.Moon, "70"))
        assertEquals("In the earth's shadow, so it will not show.", excluded(Gate.Sunlit))
        assertEquals("Satellite times are days old, so they cannot be trusted.", excluded(Gate.Stale))
        assertEquals("The radiant is low.", excluded(Gate.Visibility, "The radiant is low."))
    }

    @Test
    fun `time says already over only for something that has gone`() {
        assertEquals("Already over.", excluded(Gate.Time, atMillis = now - 1))
        assertEquals("Not during tonight's darkness.", excluded(Gate.Time, atMillis = now + 1))
        assertEquals("Not during tonight's darkness.", excluded(Gate.Time, atMillis = null))
    }

    @Test
    fun `a cloud exclusion with no forecast hour says there is none`() {
        assertEquals(
            "No forecast for that hour, so it cannot be counted on.",
            excluded(Gate.Cloud, null),
        )
    }

    @Test
    fun `darkness says which way it fell short`() {
        assertEquals("It never gets dark enough tonight.", excluded(Gate.Darkness, darkness = DarknessShortfall.NeverDark))
        assertEquals("Only in twilight, which washes it out.", excluded(Gate.Darkness, darkness = DarknessShortfall.Twilight))
        assertEquals("It is not dark enough yet.", excluded(Gate.Darkness, darkness = DarknessShortfall.NotYet))
    }

    @Test
    fun `height says at best for a pass and by then for a planet`() {
        assertEquals("Only 14 degrees up at best.", excluded(Gate.Height, "14", kind = PickKind.Pass))
        assertEquals("Only 4 degrees up by then.", excluded(Gate.Height, "4", kind = PickKind.Planet))
    }

    /** The figure is floored, so a planet just risen or set reads 0 or less, which is not "up". */
    @Test
    fun `height says one degree, and nothing is up at the horizon or under it`() {
        assertEquals(
            listOf(
                "Only 1 degree up by then.",
                "Only 1 degree up at best.",
                "On the horizon by then.",
                "Below the horizon by then.",
            ),
            listOf(
                excluded(Gate.Height, "1", kind = PickKind.Planet),
                excluded(Gate.Height, "1", kind = PickKind.Pass),
                excluded(Gate.Height, "0", kind = PickKind.Planet),
                excluded(Gate.Height, "-3", kind = PickKind.Planet),
            ),
        )
    }

    @Test
    fun `a weak aurora gives its figure`() {
        val e = Excluded(Outlooks.AURORA_SUBJECT, null, Gate.Aurora, "12")

        assertEquals("12%, too weak to see from here.", OutlookWords.excluded(e, 40, now))
    }

    @Test
    fun `an aurora above the threshold that was held back is an old reading`() {
        val e = Excluded(Outlooks.AURORA_SUBJECT, null, Gate.Aurora, "65")

        assertEquals("65%, but the reading is too old to act on.", OutlookWords.excluded(e, 40, now))
    }

    // ---- alerts

    @Test
    fun `the alert is the aurora headline`() {
        assertEquals(
            "Aurora likely now: 65% here. Look north, low down, while it stays clear until 01:30.",
            OutlookWords.auroraAlert(65, at("2026-12-14T01:30:00Z"), Compass.North),
        )
        assertEquals("Aurora likely now: 65% here. Look north, low down.", OutlookWords.auroraAlert(65, null, Compass.North))
    }

    @Test
    fun `the alert sends an observer below the equator south`() {
        assertEquals("Aurora likely now: 65% here. Look south, low down.", OutlookWords.auroraAlert(65, null, Compass.South))
    }

    /**
     * The alert fires at the user's own threshold, 30% by default and as low
     * as 10%, so "likely" is said only at even odds or better.
     */
    @Test
    fun `calls an aurora below even odds possible rather than likely`() {
        assertEquals("Aurora possible now: 30% here. Look north, low down.", OutlookWords.auroraAlert(30, null, Compass.North))
        assertEquals("Aurora possible now: 49% here. Look north, low down.", OutlookWords.auroraAlert(49, null, Compass.North))
        assertEquals("Aurora likely now: 50% here. Look north, low down.", OutlookWords.auroraAlert(50, null, Compass.North))
        assertEquals(
            "If it is clear, aurora is possible now: 30% here. Look north, low down.",
            OutlookWords.headline(report(Outlook.AuroraNow(30, null, conditional = true))),
        )
        assertEquals(
            "Aurora possible now: 30% here. Look north, low down.",
            OutlookWords.headline(report(Outlook.AuroraNow(30, null, conditional = false))),
        )
    }

    // ---- what else tonight holds

    @Test
    fun `the rest of the night is named under the headline with its times`() {
        val r = report(
            goOut(
                listOf(planetPick(SkyBody.Saturn, "2026-12-13T20:00:00Z")),
                from = "2026-12-13T19:00:00Z",
                until = "2026-12-14T07:50:00Z",
                underway = true,
                allNight = true,
                also = listOf(passPick("H-2A R/B", "2026-12-14T05:41:00Z")),
            ),
        )

        assertEquals("Clear all night. Go out at 20:00 for Saturn.", OutlookWords.headline(r))
        assertEquals("Also tonight: H-2A rocket body at 05:41.", OutlookWords.follow(r, now))
    }

    /** A shower under the headline is watched from its time, as it is in the headline. */
    @Test
    fun `a shower under the headline is from its time`() {
        val r = report(
            goOut(
                listOf(planetPick(SkyBody.Saturn, "2026-12-13T20:00:00Z")),
                conditional = true,
                also = listOf(eventPick(EventKind.MeteorShower, "Geminids at their best", "2026-12-14T03:00:00Z")),
            ),
        )

        assertEquals("Also tonight: the Geminids from 03:00.", OutlookWords.follow(r, now))
    }

    @Test
    fun `the rest follows a go-out headline, and the aurora reading is left to its own place`() {
        val r = report(
            goOut(
                listOf(planetPick(SkyBody.Saturn, "2026-12-13T20:00:00Z")),
                conditional = true,
                also = listOf(
                    planetPick(SkyBody.Mars, "2026-12-13T23:00:00Z"),
                    passPick("H-2A R/B", "2026-12-14T05:41:00Z"),
                ),
            ),
            aurora = 12,
        )

        assertEquals(
            "Also tonight: Mars at 23:00 and H-2A rocket body at 05:41.",
            OutlookWords.follow(r, now),
        )
    }

    @Test
    fun `under a moon that hides a shower the rest follows what is still worth a look`() {
        val r = report(
            goOut(
                listOf(planetPick(SkyBody.Jupiter, "2026-12-13T22:00:00Z", altitude = 62.0)),
                conditional = true,
                also = listOf(planetPick(SkyBody.Mars, "2026-12-14T03:00:00Z")),
            ),
            excluded = listOf(Excluded("Leonids at their best", at("2026-12-14T01:00:00Z"), Gate.Moon, "92")),
        )

        assertEquals(
            "Jupiter is still worth a look, high in the south around 22:00. Also tonight: Mars at 03:00.",
            OutlookWords.follow(r, now),
        )
    }

    // ---- the aurora reading

    private val minute = 60_000L

    private fun reading(
        probability: Int? = 12,
        polledMinutesAgo: Long? = 5,
        threshold: Int = 40,
        report: OutlookReport? = report(Outlook.Quiet(at("2026-12-13T18:45:00Z"), null, conditional = false)),
    ) = OutlookWords.auroraReading(probability, polledMinutesAgo?.let { now - it * minute }, threshold, report, now)

    @Test
    fun `a weak reading is a quiet line with its age`() {
        assertEquals(
            AuroraReading(12, "Aurora 12%, well under the 40% that would wake you. Checked 5 minutes ago.", false),
            reading(),
        )
        assertEquals(
            "Aurora 35%, just under the 40% that would wake you. Checked 5 minutes ago.",
            reading(probability = 35)?.words,
        )
    }

    /** The case that went missing: the notification fired, and the screen it opens said nothing. */
    @Test
    fun `a reading at or over the threshold is prominent, with what is in the way`() {
        val cloudy = report(
            Outlook.Overcast(null, null),
            excluded = listOf(Excluded(Outlooks.AURORA_SUBJECT, null, Gate.Cloud, "85")),
        )
        assertEquals(
            AuroraReading(
                30,
                "At the 30% that would wake you, but the forecast has 85% cloud here now. Checked 5 minutes ago.",
                true,
            ),
            reading(probability = 30, threshold = 30, report = cloudy),
        )
        val light = report(
            Outlook.Quiet(at("2026-12-13T18:45:00Z"), null, conditional = false),
            excluded = listOf(Excluded(Outlooks.AURORA_SUBJECT, null, Gate.Darkness, null)),
        )
        assertEquals(
            "Over the 25% that would wake you, but it is not dark enough to see yet. Checked 5 minutes ago.",
            reading(probability = 30, threshold = 25, report = light)?.words,
        )
    }

    @Test
    fun `a strong reading with nothing in the way, or before the outlook, still says it`() {
        assertEquals(
            AuroraReading(55, "Over the 40% that would wake you. Checked 5 minutes ago.", true),
            reading(probability = 55, report = null),
        )
    }

    @Test
    fun `an old reading is never prominent and says it is too old`() {
        assertEquals(
            AuroraReading(55, "Aurora 55%, but that reading is too old to go by. Checked 4 hours ago.", false),
            reading(probability = 55, polledMinutesAgo = 4 * 60),
        )
    }

    @Test
    fun `nothing where the headline is the aurora, or there is no reading or position`() {
        assertNull(reading(probability = 55, report = report(Outlook.AuroraNow(55, null, conditional = false))))
        assertNull(reading(probability = null))
        assertNull(reading(report = report(Outlook.NoLocation)))
    }
}
