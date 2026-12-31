package sh.arek.gloaming.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class NightBrightnessTest {

    @Test
    fun asksForTheLowestThePanelHas() {
        for (sdk in (24..27) + (31..37)) assertEquals("API $sdk", 0f, nightBrightness(sdk), 0f)
    }

    /** Android 9 to 11 ignore a zero, which would leave the screen undimmed. */
    @Test
    fun staysAboveZeroWhereZeroIsIgnored() {
        for (sdk in 28..30) assertEquals("API $sdk", 0.01f, nightBrightness(sdk), 0f)
    }
}
