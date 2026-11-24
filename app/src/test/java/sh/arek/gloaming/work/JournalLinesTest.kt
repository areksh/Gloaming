package sh.arek.gloaming.work

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.astronomy.EventKind
import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.astronomy.Visibility
import sh.arek.gloaming.data.Answer
import sh.arek.gloaming.data.Conditions
import sh.arek.gloaming.data.VerdictChannel
import sh.arek.gloaming.domain.EventPlanner
import sh.arek.gloaming.domain.EventPollResult
import sh.arek.gloaming.domain.PassPlanner
import sh.arek.gloaming.domain.PassPollResult
import sh.arek.gloaming.satellites.PassChannel
import sh.arek.gloaming.satellites.SatellitePass

/**
 * What the journal is told about a pass or an event.
 *
 * The journal is written to be exported and sent to somebody, and an azimuth,
 * an elevation and a range at a known instant, against public orbital
 * elements, are enough to work out where the observer was standing. So the
 * geometry is given distinctive values here and none of them may come out.
 */
class JournalLinesTest {

    /** 2026-11-24T21:14:37.123Z: a peak with seconds and milliseconds to lose. */
    private val peak = 1_795_554_877_123L

    private val pass = SatellitePass(
        catalogue = 25544,
        name = "ISS (ZARYA)",
        channel = PassChannel.Iss,
        risesAt = peak - 271_457L,
        riseAzimuth = 231.4567,
        peaksAt = peak,
        peakElevation = 47.8912,
        peakAzimuth = 163.2345,
        setsAt = peak + 283_911L,
        setAzimuth = 74.6789,
        rangeAtPeakKm = 541.3217,
        sunlitAtPeak = true,
        entersShadowAt = peak + 123_457L,
        leavesShadowAt = null,
    )

    private val event = SkyEvent(
        kind = EventKind.SolarEclipse,
        at = peak,
        from = peak - 3_917_321L,
        until = peak + 4_011_987L,
        title = "Partial eclipse of the sun",
        detail = "Low in the south-west, 17.3456 degrees up, 61.2345% covered",
        visibility = Visibility.Marginal("only 17.3456 degrees up"),
    )

    private val passDecisions = listOf(
        PassPlanner.Decision.Announce(pass),
        PassPlanner.Decision.TooSoon(pass),
        PassPlanner.Decision.AlreadyTold(pass),
        PassPlanner.Decision.InQuietHours(pass, until = peak + 1_234_567L),
        PassPlanner.Decision.TooCloudy(pass),
        PassPlanner.Decision.RateLimited(until = peak + 7_654_321L),
        PassPlanner.Decision.Nothing,
        PassPlanner.Decision.Resting,
    )

    private val eventDecisions = listOf(
        EventPlanner.Decision.Announce(event, EventPlanner.Phase.Tonight),
        EventPlanner.Decision.TooSoon(event, EventPlanner.Phase.HeadsUp),
        EventPlanner.Decision.AlreadyTold(event),
        EventPlanner.Decision.InQuietHours(event, until = peak + 1_234_567L),
        EventPlanner.Decision.TooCloudy(event),
        EventPlanner.Decision.Nothing,
        EventPlanner.Decision.Resting,
    )

    /** Every number that depends on where the observer stands, as it would print. */
    private val geometry = listOf(
        "231.4567", "47.8912", "163.2345", "74.6789", "541.3217",
        "17.3456", "61.2345",
        // The instants themselves, to the millisecond.
        "$peak", "${peak - 271_457L}", "${peak + 283_911L}", "${peak + 123_457L}",
        "${peak - 3_917_321L}", "${peak + 4_011_987L}",
        "${peak + 1_234_567L}", "${peak + 7_654_321L}",
        // Seconds of a clock time are finer than the minute.
        "21:14:37",
    )

    private fun assertNoGeometry(line: String) {
        for (value in geometry) {
            assertFalse("\"$line\" gives away $value", line.contains(value))
        }
        assertFalse("\"$line\" prints a whole object", line.contains("SatellitePass("))
        assertFalse("\"$line\" prints a whole object", line.contains("SkyEvent("))
    }

    @Test
    fun `no pass decision puts the pass's geometry into the journal`() {
        for (decision in passDecisions) {
            assertNoGeometry(JournalLines.passCheck(PassPollResult(decision, peak), 12))
        }
    }

    @Test
    fun `no calendar decision puts the event's local circumstances into the journal`() {
        for (decision in eventDecisions) {
            assertNoGeometry(JournalLines.calendarCheck(EventPollResult(decision, peak), 12))
        }
    }

    @Test
    fun `a pass is recorded by its number, its name and its peak to the minute`() {
        val line = JournalLines.passCheck(PassPollResult(PassPlanner.Decision.Announce(pass), peak), 12)

        assertTrue(line, line.contains("25544"))
        assertTrue(line, line.contains("ISS (ZARYA)"))
        assertTrue(line, line.contains("2026-11-24T21:14Z"))
        assertTrue(line, line.contains("Announce"))
        assertTrue(line, line.contains("next in 12m"))
    }

    @Test
    fun `an event is recorded by its kind, its title and its peak to the minute`() {
        val line = JournalLines.calendarCheck(
            EventPollResult(EventPlanner.Decision.Announce(event, EventPlanner.Phase.Tonight), peak),
            30,
        )

        assertTrue(line, line.contains("SolarEclipse"))
        assertTrue(line, line.contains("Partial eclipse of the sun"))
        assertTrue(line, line.contains("2026-11-24T21:14Z"))
        assertTrue(line, line.contains("Tonight"))
    }

    @Test
    fun `a failure is still said out loud`() {
        val line = JournalLines.passCheck(
            PassPollResult(PassPlanner.Decision.Nothing, peak, failure = "ran out of time"),
            5,
        )

        assertEquals("pass check: Nothing (next in 5m) - ran out of time", line)
    }

    @Test
    fun `a verdict on a pass leaves out how high it got`() {
        val conditions = Conditions(
            atMillis = peak,
            channel = VerdictChannel.Pass,
            cloudTotal = 12,
            peakElevation = 47.8912,
        )

        val line = JournalLines.verdict(Answer.Worth, conditions)

        assertEquals("Pass Worth cloud=12", line)
    }

    @Test
    fun `a time is given to the minute, in UTC`() {
        assertEquals("2026-11-24T21:14Z", JournalLines.minute(peak))
    }

    /**
     * The guard on the rule rather than on these two lines.
     *
     * A decision, a pass, an event or a track printed whole carries everything
     * in it, at full precision, into whatever string it lands in. Nothing in
     * the app's own source may interpolate one; what is said about them goes
     * through [JournalLines], which names the parts that are safe to keep.
     */
    @Test
    fun `no source file interpolates a whole decision, pass, event or track`() {
        val root = listOf("src/main/java", "app/src/main/java")
            .map(::File)
            .firstOrNull { it.isDirectory }
            ?: error("could not locate the main sources from ${File("").absolutePath}")
        val whole = Regex("""\$\{?(?:[A-Za-z_][A-Za-z0-9_]*\.)*(decision|pass|event|track)\b(?![.(\w])""")

        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                file.readLines().mapIndexedNotNull { index, line ->
                    if (whole.containsMatchIn(line)) "${file.name}:${index + 1}: ${line.trim()}" else null
                }
            }
            .toList()

        assertTrue(offenders.joinToString("\n"), offenders.isEmpty())
    }
}
