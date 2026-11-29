package sh.arek.gloaming.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.astronomy.AltAz

class CompassCheckTest {

    private val day = 24 * 60 * 60 * 1000L
    private val hour = 60 * 60 * 1000L
    private val now = 1_800_000_000_000L

    private fun offered(
        accuracy: CompassAccuracy = CompassAccuracy.Unreliable,
        offeredAt: Long? = null,
    ) = CompassCheck.shouldOffer(accuracy, offeredAt, now)

    private fun offset(
        pointing: AltAz = AltAz(30.0, 100.0),
        moon: AltAz = AltAz(30.0, 104.0),
        current: Double = 1.0,
        accuracy: CompassAccuracy = CompassAccuracy.High,
    ): Double? = (lineUp(pointing, moon, current, accuracy) as? LineUp.Corrected)?.offset

    private fun lineUp(
        pointing: AltAz? = AltAz(30.0, 100.0),
        moon: AltAz = AltAz(30.0, 104.0),
        current: Double = 1.0,
        accuracy: CompassAccuracy? = CompassAccuracy.High,
    ): LineUp = CompassCheck.lineUp(pointing, moon, current, accuracy)

    @Test
    fun `maps the platform's sensor statuses`() {
        assertEquals(CompassAccuracy.Unreliable, CompassAccuracy.fromSensorStatus(0))
        assertEquals(CompassAccuracy.Low, CompassAccuracy.fromSensorStatus(1))
        assertEquals(CompassAccuracy.Medium, CompassAccuracy.fromSensorStatus(2))
        assertEquals(CompassAccuracy.High, CompassAccuracy.fromSensorStatus(3))
    }

    @Test
    fun `reads an out-of-range sensor status as unreliable`() {
        assertEquals(CompassAccuracy.Unreliable, CompassAccuracy.fromSensorStatus(-1))
        assertEquals(CompassAccuracy.Unreliable, CompassAccuracy.fromSensorStatus(4))
    }

    @Test
    fun `offers when the compass is unreliable`() {
        assertTrue(offered(CompassAccuracy.Unreliable))
    }

    @Test
    fun `offers when the compass is low`() {
        assertTrue(offered(CompassAccuracy.Low))
    }

    @Test
    fun `does not offer at medium or high`() {
        assertFalse(offered(CompassAccuracy.Medium))
        assertFalse(offered(CompassAccuracy.High))
    }

    @Test
    fun `offers at most once a week`() {
        assertFalse(offered(offeredAt = now - (6 * day + 23 * hour)))
        assertTrue(offered(offeredAt = now - 7 * day))
    }

    @Test
    fun `holds the weekly boundary to the millisecond`() {
        assertFalse(offered(offeredAt = now - (7 * day - 1)))
        assertTrue(offered(offeredAt = now - 7 * day))
    }

    @Test
    fun `corrects by the moon's bearing`() {
        assertEquals(5.0, offset()!!, 1e-9)
    }

    @Test
    fun `refuses a moon too low`() {
        assertNull(offset(pointing = AltAz(4.0, 100.0), moon = AltAz(4.0, 104.0)))
        assertNotNull(offset(pointing = AltAz(5.0, 100.0), moon = AltAz(5.0, 104.0)))
    }

    @Test
    fun `refuses a moon so high that its bearing means nothing`() {
        // Near the zenith a degree of tilt swings the bearing wildly, the same
        // reason Guide stops asking for a turn up there.
        assertNull(offset(pointing = AltAz(86.0, 100.0), moon = AltAz(86.0, 104.0)))
        assertNotNull(offset(pointing = AltAz(84.0, 100.0), moon = AltAz(84.0, 104.0)))
    }

    @Test
    fun `refuses when not pointed at the moon`() {
        assertNull(offset(pointing = AltAz(20.0, 100.0), moon = AltAz(30.0, 104.0)))
    }

    @Test
    fun `allows a tilt mismatch up to the limit`() {
        assertNotNull(offset(pointing = AltAz(25.0, 100.0), moon = AltAz(30.0, 104.0)))
        assertNull(offset(pointing = AltAz(24.9, 100.0), moon = AltAz(30.0, 104.0)))
    }

    @Test
    fun `refuses a correction too large to be a compass error`() {
        assertNull(offset(moon = AltAz(30.0, 131.0)))
        assertNotNull(offset(moon = AltAz(30.0, 130.0)))
    }

    @Test
    fun `judges the size of the correction rather than the new total`() {
        // The change is 20 degrees; only the total passes 30.
        assertEquals(35.0, offset(moon = AltAz(30.0, 120.0), current = 15.0)!!, 1e-9)
    }

    @Test
    fun `wraps the correction across north`() {
        assertEquals(4.0, offset(AltAz(30.0, 358.0), AltAz(30.0, 2.0), 0.0)!!, 1e-9)
    }

    @Test
    fun `wraps a negative correction across north`() {
        assertEquals(-4.0, offset(AltAz(30.0, 2.0), AltAz(30.0, 358.0), 0.0)!!, 1e-9)
    }

    @Test
    fun `normalises the new total into minus 180 to 180`() {
        assertEquals(-175.0, offset(moon = AltAz(30.0, 110.0), current = 175.0)!!, 1e-9)
    }

    @Test
    fun `says how far the correction moved the compass`() {
        assertEquals(LineUp.Corrected(offset = 5.0, change = 4.0), lineUp())
    }

    @Test
    fun `names why it refused`() {
        assertEquals(LineUp.MoonTooLow, lineUp(moon = AltAz(4.0, 104.0)))
        assertEquals(LineUp.MoonTooHigh, lineUp(moon = AltAz(86.0, 104.0)))
        assertEquals(LineUp.NotOnMoon, lineUp(pointing = AltAz(20.0, 100.0)))
        assertEquals(LineUp.NoReading, lineUp(pointing = null))
    }

    @Test
    fun `refuses a large correction to a compass the platform calls sound, saying how large`() {
        assertEquals(LineUp.TooFarOut(-90.0), lineUp(pointing = AltAz(30.0, 100.0), moon = AltAz(30.0, 10.0)))
        assertEquals(
            LineUp.TooFarOut(-90.0),
            lineUp(pointing = AltAz(30.0, 100.0), moon = AltAz(30.0, 10.0), accuracy = CompassAccuracy.Medium),
        )
    }

    @Test
    fun `corrects an unsure compass however far it is out`() {
        // A compass the platform will not vouch for can be a quarter turn out;
        // refusing that left only creeping up on it thirty degrees at a time.
        for (accuracy in listOf(CompassAccuracy.Unreliable, CompassAccuracy.Low)) {
            assertEquals(
                LineUp.Corrected(offset = -89.0, change = -90.0),
                lineUp(pointing = AltAz(30.0, 100.0), moon = AltAz(30.0, 10.0), accuracy = accuracy),
            )
            assertEquals(
                LineUp.Corrected(offset = 171.0, change = 170.0),
                lineUp(pointing = AltAz(30.0, 100.0), moon = AltAz(30.0, 270.0), accuracy = accuracy),
            )
        }
    }

    @Test
    fun `still refuses an unsure compass when the phone is not on the moon`() {
        assertEquals(
            LineUp.NotOnMoon,
            lineUp(pointing = AltAz(10.0, 100.0), moon = AltAz(30.0, 10.0), accuracy = CompassAccuracy.Unreliable),
        )
    }

    @Test
    fun `undoes a large correction once the compass is sound again`() {
        // Stored at -89 while the compass was unsure; recalibrated, it now
        // reads true, so lining up asks for +89 back to none.
        assertEquals(
            LineUp.Corrected(offset = 0.0, change = 89.0),
            lineUp(pointing = AltAz(30.0, 15.0), moon = AltAz(30.0, 104.0), current = -89.0),
        )
    }

    @Test
    fun `refuses a large change that leaves a sound compass further out`() {
        assertEquals(
            LineUp.TooFarOut(40.0),
            lineUp(pointing = AltAz(30.0, 64.0), moon = AltAz(30.0, 104.0), current = 20.0),
        )
    }

    @Test
    fun `holds a compass of unknown accuracy to the cap`() {
        assertEquals(
            LineUp.TooFarOut(-90.0),
            lineUp(pointing = AltAz(30.0, 100.0), moon = AltAz(30.0, 10.0), accuracy = null),
        )
    }
}
