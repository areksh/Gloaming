package sh.arek.gloaming.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reading a position somebody typed.
 *
 * What is at stake is the position already stored. Save used to parse each
 * field on its own and store whatever came back, and what comes back from a
 * number written the way most of Europe writes one - "55,95" - is nothing. So
 * pressing Save on a correct position deleted it, without a word.
 */
class TypedPositionTest {

    private fun valid(latitude: String, longitude: String): TypedPosition.Valid {
        val read = readTypedPosition(latitude, longitude)
        assertTrue("expected a position from '$latitude', '$longitude' but got $read", read is TypedPosition.Valid)
        return read as TypedPosition.Valid
    }

    private fun refused(latitude: String, longitude: String): String {
        val read = readTypedPosition(latitude, longitude)
        assertTrue("expected a refusal of '$latitude', '$longitude' but got $read", read is TypedPosition.Refused)
        return (read as TypedPosition.Refused).why
    }

    @Test
    fun `reads plain decimals`() {
        assertEquals(TypedPosition.Valid(55.95, -3.19), valid("55.95", "-3.19"))
    }

    @Test
    fun `reads a comma as the decimal mark`() {
        assertEquals(TypedPosition.Valid(55.95, -3.19), valid("55,95", "-3,19"))
    }

    @Test
    fun `forgives the things a keyboard or a paste adds`() {
        assertEquals(TypedPosition.Valid(55.95, -3.19), valid("  55.95° ", "−3.19"))
        assertEquals(TypedPosition.Valid(55.0, 3.0), valid("+55", "3"))
    }

    @Test
    fun `reads digits that are not ASCII`() {
        assertEquals(TypedPosition.Valid(55.95, -3.19), valid("٥٥٫٩٥", "-٣.١٩"))
    }

    @Test
    fun `both left empty is a position taken away on purpose`() {
        assertEquals(TypedPosition.None, readTypedPosition("", "  "))
    }

    @Test
    fun `one left empty is refused, not stored as half a position`() {
        assertTrue(refused("55.95", "").contains("Longitude"))
        assertTrue(refused("", "-3.19").contains("Latitude"))
    }

    @Test
    fun `refuses what is not a number, and says which field`() {
        assertTrue(refused("north", "-3.19").contains("Latitude"))
        assertTrue(refused("55.95", "3 W").contains("Longitude"))
        assertTrue(refused("55.95, -3.19", "").contains("Latitude"))
        assertTrue(refused("1,234,5", "0").contains("Latitude"))
        assertTrue(refused("NaN", "0").contains("Latitude"))
        assertTrue(refused("1e2", "0").contains("Latitude"))
    }

    @Test
    fun `refuses a latitude past the poles`() {
        assertTrue(refused("91", "0").contains("-90 to 90"))
        assertTrue(refused("-90.01", "0").contains("-90 to 90"))
        assertEquals(TypedPosition.Valid(90.0, 0.0), valid("90", "0"))
        assertEquals(TypedPosition.Valid(-90.0, 0.0), valid("-90", "0"))
    }

    /**
     * The fields are a copy of the stored position, and the store can change
     * under them: a background refresh lands while the app is closed. A field
     * nobody has touched follows it, or the next Save writes the older
     * position back over the newer one.
     */
    @Test
    fun `an untouched field follows the stored position as it changes`() {
        assertEquals("55.96", fieldFollowing(typed = "55.95", shown = 55.95, stored = 55.96))
        assertEquals("55.96", fieldFollowing(typed = "", shown = null, stored = 55.96))
        assertEquals("", fieldFollowing(typed = "55.95", shown = 55.95, stored = null))
    }

    @Test
    fun `a field being edited is left as typed`() {
        assertEquals("55,9", fieldFollowing(typed = "55,9", shown = 55.95, stored = 55.96))
        assertEquals("", fieldFollowing(typed = "", shown = 55.95, stored = 55.96))
    }

    @Test
    fun `refuses a longitude more than half way round`() {
        assertTrue(refused("0", "181").contains("-180 to 180"))
        assertTrue(refused("0", "-180.5").contains("-180 to 180"))
        assertEquals(TypedPosition.Valid(0.0, 180.0), valid("0", "180"))
        assertEquals(TypedPosition.Valid(0.0, -180.0), valid("0", "-180"))
    }
}
