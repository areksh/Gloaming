package sh.arek.gloaming.satellites

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Catalogue names said as words. "SL-16 R/B" is how CelesTrak files a spent
 * upper stage; nobody standing in a field reads "R/B" as "rocket body".
 */
class SatelliteNamesTest {

    @Test fun `writes out a rocket body`() = assertEquals("SL-16 rocket body", displayName("SL-16 R/B"))

    @Test fun `spaces a numbered rocket body`() = assertEquals("SL-12 rocket body (2)", displayName("SL-12 R/B(2)"))

    @Test fun `leaves other names alone`() {
        assertEquals("ISS (ZARYA)", displayName("ISS (ZARYA)"))
        assertEquals("COSMOS 1408 DEB", displayName("COSMOS 1408 DEB"))
    }

    @Test fun `only the whole token`() = assertEquals("XR/BY", displayName("XR/BY"))

    @Test fun `case-sensitive`() = assertEquals("SL-16 r/b", displayName("SL-16 r/b"))
}
