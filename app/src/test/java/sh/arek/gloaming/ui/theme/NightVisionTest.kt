package sh.arek.gloaming.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * That night vision actually preserves night vision.
 *
 * The whole feature is one property: no green and no blue reaches the eye. A
 * palette that merely looked reddish - a red tint over grey surfaces, or a
 * dimmed white - would pass any visual review and still cost twenty minutes of
 * dark adaptation the first time somebody opened the app on a hillside.
 */
class NightVisionTest {

    private val foregrounds = mapOf(
        "primary" to NightColorScheme.primary,
        "secondary" to NightColorScheme.secondary,
        "tertiary" to NightColorScheme.tertiary,
        "onBackground" to NightColorScheme.onBackground,
        "onSurface" to NightColorScheme.onSurface,
        "onSurfaceVariant" to NightColorScheme.onSurfaceVariant,
        "outline" to NightColorScheme.outline,
        "error" to NightColorScheme.error,
    )

    private val surfaces = mapOf(
        "background" to NightColorScheme.background,
        "surface" to NightColorScheme.surface,
        "surfaceVariant" to NightColorScheme.surfaceVariant,
        "onPrimary" to NightColorScheme.onPrimary,
    )

    @Test
    fun `emits no green or blue at all`() {
        for ((name, colour) in foregrounds) {
            assertEquals("$name has green in it", 0f, colour.green, 0f)
            assertEquals("$name has blue in it", 0f, colour.blue, 0f)
        }
    }

    @Test
    fun `everything readable is actually red`() {
        for ((name, colour) in foregrounds) {
            assertTrue("$name is not lit at all", colour.red > 0f)
        }
    }

    /**
     * Pure black, not near-black. These are OLED panels, so a black pixel is an
     * unlit pixel - no glow from the phone at all beyond the few characters
     * actually being read.
     */
    @Test
    fun `every surface is unlit`() {
        for ((name, colour) in surfaces) {
            assertEquals("$name is not black", Color.Black.value, colour.value)
        }
    }

    /**
     * Every colour the scheme holds, by reflection, so a role nobody listed is
     * still checked.
     *
     * The lists above name the roles this app set, and that was the hole: a
     * scheme is some fifty roles, Material fills in whichever are left out, and
     * its defaults are lavender and grey. A segmented button, a card, a
     * progress track and the pull-to-refresh disc draw with container roles
     * that were never set here, so each lit up in night vision while every
     * test of the roles that had been thought of passed.
     */
    private val everyRole: Map<String, Color> =
        ColorScheme::class.java.declaredMethods
            .filter { it.name.startsWith("get") && it.parameterCount == 0 && it.returnType == Long::class.javaPrimitiveType }
            .associate { it.name.removePrefix("get").substringBefore('-') to Color((it.invoke(NightColorScheme) as Long).toULong()) }

    @Test
    fun `finds the whole scheme to check`() {
        assertTrue("only ${everyRole.size} roles found: ${everyRole.keys}", everyRole.size >= 36)
        assertTrue(everyRole.keys.containsAll(listOf("Primary", "SecondaryContainer", "SurfaceContainerHighest", "Scrim")))
    }

    @Test
    fun `no role carries green or blue, whether set here or left to Material`() {
        val lit = everyRole.filterValues { it.green != 0f || it.blue != 0f }.keys.sorted()
        assertEquals("roles that are not pure red or black", emptyList<String>(), lit)
    }

    /**
     * Anything a layout sits on stays unlit: a card or a sheet a few shades
     * above black is most of the screen glowing.
     */
    @Test
    fun `every ground a layout sits on is unlit, the tinted and raised ones too`() {
        val grounds = everyRole.filterKeys {
            it == "Background" || it == "Scrim" || it == "SurfaceTint" || (it.startsWith("Surface") && it != "SurfaceVariant")
        }
        assertTrue(grounds.size >= 9)
        val glowing = grounds.filterValues { it != Color.Black }.keys.sorted()
        assertEquals("grounds that are lit", emptyList<String>(), glowing)
    }

    // Text has to stay legible, or the mode gets switched off and the point is
    // lost. The brightest red is well clear of the dimmest.
    @Test
    fun `keeps enough contrast between its reds to read`() {
        assertTrue(NightColorScheme.primary.red > NightColorScheme.outline.red + 0.4f)
    }
}
