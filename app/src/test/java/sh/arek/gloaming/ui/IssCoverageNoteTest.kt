package sh.arek.gloaming.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * That a user beyond the station's reach is told so.
 *
 * Nothing else on the screen would tell them. The app has no pass list to show
 * empty - it only ever speaks through notifications - so from a user's side an
 * unreachable station and a broken app produce exactly the same experience,
 * which is nothing at all. This sentence is the entire difference.
 */
class IssCoverageNoteTest {

    @Test
    fun `says nothing to a user under the ground track`() {
        assertNull(describeIssCoverage(51.5))
        assertNull(describeIssCoverage(55.95))
    }

    @Test
    fun `tells a user beyond it that the orbit does not reach them`() {
        val text = describeIssCoverage(69.6)

        // Not "never above your horizon": from Tromso it does rise, to about
        // three degrees, and only from about 72 degrees does it not rise at all.
        assertEquals(
            "The station's orbit reaches 51.6 degrees north and south, and you are at " +
                "69.6, so it never climbs more than about 10 degrees above your horizon. " +
                "Other bright satellites are unaffected - many of them are in polar orbits.",
            text,
        )
    }

    /**
     * Not "brief and occasional": from 58 degrees the station clears the 10
     * degree bar nearly as often as it does from Edinburgh, and for as long.
     * What is true across the whole band is that it stays low.
     */
    @Test
    fun `warns a user just past it without promising nothing`() {
        val text = describeIssCoverage(58.0)

        assertEquals(
            "The station's orbit reaches 51.6 degrees north and south, and you are at " +
                "58.0, so its passes here stay low, none of them much more than 30 degrees up.",
            text,
        )
    }

    /**
     * Past about 72 degrees the station does not clear the horizon at all, and
     * "never more than about 10 degrees" would be an invitation to look for a
     * low pass that cannot happen.
     */
    @Test
    fun `tells a user in the far north that it never rises`() {
        val text = describeIssCoverage(78.2)!!

        assertTrue(text, text.contains("it never rises above your horizon"))
        assertTrue(text, !text.contains("10 degrees"))
        assertEquals(describeIssCoverage(78.2), describeIssCoverage(-78.2))
        assertEquals(describeIssCoverage(90.0)!!.substringAfter(", so "), text.substringAfter(", so "))
    }

    @Test
    fun `says the same thing in the southern hemisphere`() {
        assertEquals(describeIssCoverage(69.6), describeIssCoverage(-69.65))
        assertEquals(describeIssCoverage(58.0), describeIssCoverage(-58.0))
    }

    @Test
    fun `states the latitude without a locale-dependent separator`() {
        // The sentence is British English throughout, so a machine set to a
        // decimal-comma locale must not render "69,6" in the middle of it.
        assertTrue(describeIssCoverage(69.6)!!.contains("69.6"))
        // Away from a rounding tie, which a double cannot represent anyway.
        assertTrue(describeIssCoverage(69.68)!!.contains("69.7"))
    }
}
