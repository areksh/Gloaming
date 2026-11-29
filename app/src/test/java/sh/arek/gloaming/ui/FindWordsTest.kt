package sh.arek.gloaming.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.astronomy.AltAz
import sh.arek.gloaming.astronomy.ConstellationTonight
import sh.arek.gloaming.astronomy.Constellations
import sh.arek.gloaming.astronomy.EventKind
import sh.arek.gloaming.astronomy.PlanetTonight
import sh.arek.gloaming.astronomy.SkyBody
import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.astronomy.Visibility
import sh.arek.gloaming.data.FindAim
import sh.arek.gloaming.domain.CompassAccuracy
import sh.arek.gloaming.domain.FindTarget
import sh.arek.gloaming.domain.Guidance
import sh.arek.gloaming.domain.LineUp
import sh.arek.gloaming.domain.MoonTonight
import sh.arek.gloaming.domain.TargetFix
import sh.arek.gloaming.domain.TonightList
import sh.arek.gloaming.satellites.PassChannel
import sh.arek.gloaming.satellites.SatelliteElements
import sh.arek.gloaming.satellites.SatellitePass
import sh.arek.gloaming.satellites.SatellitesDocument

/** The words on the Find screen and which rows of the night it can point at. */
class FindWordsTest {

    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L

    private val pass = SatellitePass(
        25544, "ISS (ZARYA)", PassChannel.Iss, now + hour, 225.0, now + hour + 240_000L, 68.0, 180.0,
        now + hour + 480_000L, 135.0, 420.0, true, null, null,
    )

    private val jupiter = PlanetTonight(SkyBody.Jupiter, 46.0, now, 178.0, -2.4, null, null)

    private fun event(kind: EventKind) = SkyEvent(
        kind = kind,
        at = now,
        from = now,
        until = now + hour,
        title = "Something",
        detail = "",
        visibility = Visibility.Good,
    )

    private fun fix(
        position: AltAz? = null,
        risesAt: Long? = null,
        riseAzimuth: Double? = null,
    ) = TargetFix("Saturn", position, risesAt, riseAzimuth, "Pale yellow.")

    /** The instruction once tonight has been worked out, which is the usual case. */
    private fun instruction(fix: TargetFix?, guidance: Guidance?) = findInstruction(fix, guidance, tonightKnown = true)

    private fun night(
        planets: List<PlanetTonight> = emptyList(),
        moon: MoonTonight? = null,
        passes: List<SatellitePass> = emptyList(),
    ) = TonightList(
        darkFrom = now,
        darkUntil = now + 8 * hour,
        passes = passes,
        bestPasses = passes,
        events = emptyList(),
        comets = emptyList(),
        noctilucent = null,
        moon = moon,
        planets = planets,
    )

    // --- which rows Find can point at ---

    @Test
    fun `points at the planet a planet row is about`() {
        assertEquals(FindTarget.Planet(SkyBody.Jupiter), findTarget(RowSubject.Planet(jupiter)))
    }

    @Test
    fun `points at the pattern a constellation row is about`() {
        val orion = ConstellationTonight(
            Constellations.WATCHED.first { it.name == "Orion" }, 30.0, now, 180.0, false, false,
        )

        assertEquals(FindTarget.Pattern("Orion"), findTarget(RowSubject.Constellation(orion)))
    }

    @Test
    fun `points at the moon from a moon row`() {
        assertEquals(FindTarget.Moon, findTarget(RowSubject.Moon))
    }

    @Test
    fun `points at the pass a pass row is about, by satellite and rise`() {
        assertEquals(FindTarget.Pass(25544, now + hour), findTarget(RowSubject.Pass(pass)))
    }

    @Test
    fun `points at the moon from an event that happens to the moon`() {
        for (kind in listOf(EventKind.LunarEclipse, EventKind.Occultation, EventKind.MoonPhase, EventKind.MoonQuarter)) {
            assertEquals(kind.name, FindTarget.Moon, findTarget(RowSubject.Event(event(kind))))
        }
    }

    @Test
    fun `points at the moon from an event itself, as a row does`() {
        for (kind in EventKind.entries) {
            assertEquals(
                kind.name,
                findTarget(RowSubject.Event(event(kind))),
                findTarget(event(kind)),
            )
        }
        assertEquals(FindTarget.Moon, findTarget(event(EventKind.LunarEclipse)))
        assertNull(findTarget(event(EventKind.SolarEclipse)))
    }

    @Test
    fun `offers nothing for a row with nothing to point at`() {
        assertNull(findTarget(RowSubject.Twilight))
        assertNull(findTarget(RowSubject.Clear))
        assertNull(findTarget(RowSubject.Event(event(EventKind.MeteorShower))))
        assertNull(findTarget(RowSubject.Event(event(EventKind.SolarEclipse))))
    }

    // --- where it is ---

    @Test
    fun `says where the target is and where the phone faces`() {
        assertEquals(
            "South-east, 24 degrees up. You are facing south, 10 degrees up.",
            whereLine(fix(position = AltAz(24.0, 135.0)), AltAz(10.0, 180.0)),
        )
    }

    @Test
    fun `rounds both to the whole degree`() {
        assertEquals(
            "North-west, 25 degrees up. You are facing west, 9 degrees up.",
            whereLine(fix(position = AltAz(24.6, 310.0)), AltAz(9.4, 266.0)),
        )
    }

    @Test
    fun `says down when the phone faces below the horizon`() {
        assertEquals(
            "North, 10 degrees up. You are facing north, 12 degrees down.",
            whereLine(fix(position = AltAz(10.0, 0.0)), AltAz(-12.0, 2.0)),
        )
    }

    @Test
    fun `says one degree rather than one degrees`() {
        assertEquals(
            "East, 1 degree up. You are facing east, 1 degree down.",
            whereLine(fix(position = AltAz(1.0, 90.0)), AltAz(-1.0, 90.0)),
        )
    }

    @Test
    fun `says only where the target is before the compass has a reading`() {
        assertEquals("North, 10 degrees up.", whereLine(fix(position = AltAz(10.0, 0.0)), null))
    }

    @Test
    fun `says where and when a target below the horizon comes up`() {
        assertEquals(
            "Rises in the east at ${clock(now + hour)}. You are facing south, 10 degrees up.",
            whereLine(fix(risesAt = now + hour, riseAzimuth = 92.0), AltAz(10.0, 180.0)),
        )
    }

    @Test
    fun `says when a target rises even where it is not known where`() {
        assertEquals("Rises at ${clock(now + hour)}.", whereLine(fix(risesAt = now + hour), null))
    }

    @Test
    fun `says nothing of where a target is that cannot be placed`() {
        assertNull(whereLine(fix(), AltAz(10.0, 180.0)))
    }

    // --- the instruction ---

    @Test
    fun `guides in the words the guide gives`() {
        val guidance = Guidance(turnDegrees = 30.0, tiltDegrees = 20.0, aligned = false)

        assertEquals("Turn right, then tilt up.", instruction(fix(position = AltAz(30.0, 30.0)), guidance))
    }

    @Test
    fun `says there when lined up`() {
        val guidance = Guidance(turnDegrees = 1.0, tiltDegrees = 1.0, aligned = true)

        assertEquals("There.", instruction(fix(position = AltAz(30.0, 30.0)), guidance))
    }

    @Test
    fun `waits for the compass before guiding`() {
        assertEquals("Waiting for the compass.", instruction(fix(position = AltAz(30.0, 30.0)), null))
    }

    @Test
    fun `gives the rise time of a target not yet up, compass or not`() {
        val guidance = Guidance(turnDegrees = 30.0, tiltDegrees = 20.0, aligned = false)

        assertEquals("Not up until ${clock(now + hour)}.", instruction(fix(risesAt = now + hour), guidance))
        assertEquals("Not up until ${clock(now + hour)}.", instruction(fix(risesAt = now + hour), null))
    }

    @Test
    fun `says so of a target below the horizon with no rise to give`() {
        assertEquals("Cannot be pointed at now.", instruction(fix(), null))
    }

    @Test
    fun `says so of a target that has gone`() {
        assertEquals("That one has gone for tonight.", instruction(null, null))
    }

    @Test
    fun `says tonight is still being worked out rather than that the target has gone`() {
        assertEquals("Working out tonight...", findInstruction(null, null, tonightKnown = false))
        assertEquals("That one has gone for tonight.", instruction(null, null))
    }

    /**
     * A night opened from the last one kept has its list but no elements until
     * the fresh run lands, so a pass that has risen since is missing from that
     * list and cannot be placed. That is not the pass having gone.
     */
    @Test
    fun `tonight is not known while a night without elements is being worked out again`() {
        val list = TonightList(null, null, emptyList(), emptyList(), emptyList(), emptyList(), null)
        val elements = SatellitesDocument(schema = 1, updated = "2026-11-01T00:00:00Z")

        assertFalse(findTonightKnown(list, updating = true, elements = null))
        assertTrue(findTonightKnown(list, updating = true, elements = elements))
        assertTrue(findTonightKnown(list, updating = false, elements = null))
        assertFalse(findTonightKnown(null, updating = false, elements = null))
    }

    @Test
    fun `a target that can be placed is placed whether or not tonight is known`() {
        assertEquals(
            "Not up until ${clock(now + hour)}.",
            findInstruction(fix(risesAt = now + hour), null, tonightKnown = false),
        )
    }

    // --- the compass ---

    @Test
    fun `says how far the compass can be trusted at each accuracy`() {
        assertEquals(
            "The compass is unreliable right now, so this could point anywhere.",
            accuracyLine(CompassAccuracy.Unreliable),
        )
        assertEquals(
            "Compass accuracy is low, so this could be 20 degrees out.",
            accuracyLine(CompassAccuracy.Low),
        )
        assertEquals(
            "Compass accuracy is medium, so this could be a few degrees out.",
            accuracyLine(CompassAccuracy.Medium),
        )
        assertEquals("Compass accuracy is high.", accuracyLine(CompassAccuracy.High))
    }

    @Test
    fun `names why Line up refused`() {
        assertEquals("The moon is too low to line up on.", lineUpWords(LineUp.MoonTooLow))
        assertEquals("The moon is too high to line up on.", lineUpWords(LineUp.MoonTooHigh))
        assertEquals("Point at the moon first.", lineUpWords(LineUp.NotOnMoon))
        assertEquals("Waiting for the compass.", lineUpWords(LineUp.NoReading))
    }

    @Test
    fun `says a compass too far out needs a figure of eight, not more pointing`() {
        assertEquals(
            "That would move the compass 88 degrees, more than a compass is usually out. " +
                "Move the phone in a slow figure of eight, then line up again.",
            lineUpWords(LineUp.TooFarOut(-87.6)),
        )
    }

    @Test
    fun `says how far the compass was out when Line up corrected it`() {
        assertEquals("Lined up. The compass was 90 degrees out.", lineUpWords(LineUp.Corrected(-89.0, -90.0)))
    }

    @Test
    fun `notes what Line up decided for the journal`() {
        assertEquals(
            "line up corrected by -90° to -89° (accuracy Low, aim TopEdge)",
            lineUpNote(LineUp.Corrected(-89.4, -90.2), CompassAccuracy.Low, FindAim.TopEdge),
        )
        assertEquals(
            "line up refused: too far out, +88° (accuracy High, aim LookThrough)",
            lineUpNote(LineUp.TooFarOut(87.6), CompassAccuracy.High, FindAim.LookThrough),
        )
        assertEquals(
            "line up refused: no compass reading (accuracy unknown, aim TopEdge)",
            lineUpNote(LineUp.NoReading, null, FindAim.TopEdge),
        )
        assertEquals(
            "line up refused: tilt not on the moon (accuracy Medium, aim TopEdge)",
            lineUpNote(LineUp.NotOnMoon, CompassAccuracy.Medium, FindAim.TopEdge),
        )
    }

    @Test
    fun `leaves the moon's height out of the journal`() {
        // At a known instant it would say where the user stood.
        assertNull(lineUpNote(LineUp.MoonTooLow, CompassAccuracy.High, FindAim.TopEdge))
        assertNull(lineUpNote(LineUp.MoonTooHigh, CompassAccuracy.High, FindAim.TopEdge))
    }

    @Test
    fun `never rounds a refused change down to the limit it broke`() {
        assertTrue(lineUpWords(LineUp.TooFarOut(30.4)).startsWith("That would move the compass 31 degrees"))
    }

    @Test
    fun `says how far out the compass was once lined up`() {
        assertEquals("Lined up. The compass was 3 degrees out.", lineUpResult(-3.4))
        assertEquals("Lined up. The compass was 1 degree out.", lineUpResult(0.6))
    }

    @Test
    fun `says the compass was right when lining up changed nothing worth saying`() {
        assertEquals("Lined up. The compass was already right.", lineUpResult(0.4))
    }

    // --- the chips ---

    @Test
    fun `names each kind of target on its chip`() {
        val list = night(planets = listOf(jupiter), passes = listOf(pass))

        assertEquals("Jupiter", chipLabel(FindTarget.Planet(SkyBody.Jupiter), list, now))
        assertEquals("The moon", chipLabel(FindTarget.Moon, list, now))
        assertEquals("The Plough", chipLabel(FindTarget.Pattern("Ursa Major"), list, now))
        assertEquals("The Southern Cross", chipLabel(FindTarget.Pattern("Crux"), list, now))
        assertEquals("Orion", chipLabel(FindTarget.Pattern("Orion"), list, now))
        assertEquals("Aurora", chipLabel(FindTarget.Aurora, list, now))
    }

    @Test
    fun `adds the rise time to the chip of something not yet up`() {
        val rising = jupiter.copy(risesAt = now + 2 * hour)
        val moon = MoonTonight(90.0, 0.5, 0.5, 0.2, risesAt = now + 3 * hour, setsAt = null)
        val list = night(planets = listOf(rising), moon = moon, passes = listOf(pass))

        assertEquals("Jupiter, ${clock(now + 2 * hour)}", chipLabel(FindTarget.Planet(SkyBody.Jupiter), list, now))
        assertEquals("The moon, ${clock(now + 3 * hour)}", chipLabel(FindTarget.Moon, list, now))
        assertEquals("ISS (ZARYA), ${clock(now + hour)}", chipLabel(FindTarget.Pass(25544, now + hour), list, now))
    }

    @Test
    fun `leaves the time off once it has risen`() {
        val rose = jupiter.copy(risesAt = now - hour)
        val list = night(planets = listOf(rose), passes = listOf(pass))

        assertEquals("Jupiter", chipLabel(FindTarget.Planet(SkyBody.Jupiter), list, now))
        assertEquals("ISS (ZARYA)", chipLabel(FindTarget.Pass(25544, now + hour), list, now + hour))
    }

    @Test
    fun `names a pass whose rise is a few seconds from tonight's as tonight's`() {
        val list = night(passes = listOf(pass))

        assertEquals(
            "ISS (ZARYA), ${clock(now + hour)}",
            chipLabel(FindTarget.Pass(25544, now + hour + 3_000L), list, now),
        )
        assertEquals("Satellite 25544", chipLabel(FindTarget.Pass(25544, now + hour + 11 * 60_000L), list, now))
    }

    @Test
    fun `names a pass the night no longer holds by its satellite where the elements know it`() {
        val elements = SatellitesDocument(
            schema = 1,
            updated = "2026-11-01T00:00:00Z",
            satellites = listOf(
                SatelliteElements(
                    name = "ISS (ZARYA)", catalogue = 25544, epoch = 21320.51955234,
                    epochMillis = 1637065689322L, meanMotion = 15.48582035, eccentricity = 0.0004694,
                    inclination = 51.6447, raan = 309.4881, argPerigee = 203.6966, meanAnomaly = 299.8876,
                    bstar = 0.000031985, meanMotionDot = 0.00001288,
                ),
            ),
        )

        assertEquals("ISS (ZARYA)", chipLabel(FindTarget.Pass(25544, now - 60_000L), night(), now, elements))
        assertEquals(
            "ISS (ZARYA), ${clock(now + hour)}",
            chipLabel(FindTarget.Pass(25544, now + hour), night(), now, elements),
        )
    }

    @Test
    fun `names a pass the night no longer holds by its satellite number`() {
        assertEquals("Satellite 25544", chipLabel(FindTarget.Pass(25544, now + hour), night(), now))
    }

    @Test
    fun `says there is nothing to point at when nothing is coming either`() {
        assertEquals("Nothing to point at right now.", nothingToPointAt(null))
    }

    @Test
    fun `names the next thing up and from when`() {
        assertEquals(
            "Nothing to point at right now. Next up: Saturn, from ${clock(now + hour)}.",
            nothingToPointAt("Saturn" to now + hour),
        )
    }

    // --- what is in view ---

    @Test
    fun `names what is in view`() {
        assertEquals("In view: the moon, Jupiter, the Plough.", inViewLine(listOf("The moon", "Jupiter", "The Plough")))
    }

    @Test
    fun `says when nothing is in view`() {
        assertEquals("Nothing up in this part of the sky.", inViewLine(emptyList()))
    }
}
