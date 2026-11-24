package sh.arek.gloaming.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Who the app owes credit to, and on what terms.
 *
 * These are obligations rather than courtesies. AuroraWatch UK's conditions
 * require attribution and forbid the word "official"; Open-Meteo ships under
 * CC BY 4.0; the vendored astronomy code is MIT, which requires its notice to
 * travel with every copy of the software - and an APK is a copy. Getting any of
 * them wrong is a licence breach, not a presentation bug, which is why the
 * wording is pinned here rather than left to whoever next edits the screen.
 */
class CreditsTest {

    private fun named(name: String, fromAuroraWatch: Boolean = false) =
        credits(fromAuroraWatch).firstOrNull { it.name == name }

    /**
     * Their terms tie the credit to the data. A global-grid reading is not
     * theirs, and crediting them for it would misattribute a number they had no
     * part in - which is its own kind of dishonesty, and the reverse of what
     * the requirement is for.
     */
    @Test
    fun `leaves AuroraWatch out unless their reading is the one on screen`() {
        assertEquals(null, named("AuroraWatch UK", fromAuroraWatch = false))
        assertNotNull(named("AuroraWatch UK", fromAuroraWatch = true))
    }

    /** Their sentence, not a paraphrase of it. */
    @Test
    fun `carries the AuroraWatch attribution word for word`() {
        val credit = named("AuroraWatch UK", fromAuroraWatch = true)!!

        assertEquals(
            "AuroraWatch UK alerts data is provided by Lancaster University, UK using " +
                "data from the SAMNET and/or AuroraWatchNet magnetometer networks.",
            credit.body,
        )
    }

    /**
     * Both the university and the alerts themselves have to be reachable from
     * the credit, and so do the terms: every other source here names its
     * licence in its own sentence, and this one cannot, because the sentence
     * is theirs word for word.
     *
     * The two magnetometer networks are named in that sentence but not linked.
     * The pages the API advertises for them are gone - re-checked 2026-08-30,
     * and AuroraWatch UK's own site no longer links them either, so they have
     * been withdrawn rather than moved. A link to a 404 credits nobody.
     */
    @Test
    fun `links AuroraWatch UK, Lancaster University and the terms`() {
        val links = named("AuroraWatch UK", fromAuroraWatch = true)!!.links

        assertEquals(
            listOf("AuroraWatch UK", "Lancaster University", "Conditions of use"),
            links.map { it.label },
        )
        assertTrue(links.all { it.url.startsWith("https://") })
    }

    /**
     * "Must not be called official" is one of their conditions, and it is the
     * kind of word that creeps into UI copy meaning nothing more than
     * "authoritative".
     */
    @Test
    fun `never describes anything as official`() {
        val everything = (credits(true) + credits(false))
            .joinToString(" ") { it.name + " " + it.body }

        assertFalse(everything.lowercase().contains("official"))
    }

    /** CC BY 4.0 wants the credit whether or not the cloud gate is on today. */
    @Test
    fun `credits Open-Meteo and NOAA whichever reading is on screen`() {
        for (fromAuroraWatch in listOf(true, false)) {
            assertNotNull(named("Open-Meteo", fromAuroraWatch))
            assertNotNull(named("NOAA Space Weather Prediction Center", fromAuroraWatch))
        }
    }

    /**
     * MIT requires the permission notice in all copies, so it has to be in the
     * APK - not merely in the repository beside the vendored source, which
     * nobody who installs the app ever sees.
     */
    @Test
    fun `ships the whole MIT notice for the vendored astronomy code`() {
        val credit = named("astronomy-engine")!!

        val licence = credit.licence!!
        assertTrue(licence.contains("Copyright (c) 2019-2023 Don Cross"))
        // The notice is wrapped as upstream wraps it, so match within a line.
        assertTrue(licence.contains("shall be included in all"))
    }

    /**
     * The OFL requires its text and copyright line to travel with the font, and
     * the font is in the APK. Compared against the copy shipped beside it so an
     * upgrade of one cannot leave the other describing a different release.
     */
    @Test
    fun `credits the typeface with the whole OFL`() {
        val credit = named("Atkinson Hyperlegible Next")!!

        val licence = credit.licence!!
        assertTrue(licence.contains("Copyright 2020-2024 The Atkinson Hyperlegible Next Project Authors"))
        assertTrue(licence.contains("SIL OPEN FONT LICENSE Version 1.1"))
        assertTrue(licence.contains("DEALINGS IN THE FONT SOFTWARE."))
        val shipped = listOf(
            "src/main/fonts/OFL.txt",
            "app/src/main/fonts/OFL.txt",
        ).map(::File).first { it.isFile }
        assertEquals(shipped.readText().trim(), licence.trim())
    }

    /**
     * Everything compiled into the APK from elsewhere is Apache-2.0, which
     * asks that a copy of the licence goes with the work. Compared with the
     * file beside the source, so neither can be edited without the other.
     */
    @Test
    fun `credits the bundled libraries with the whole Apache licence`() {
        val credit = named("The libraries inside the app")!!

        for (library in listOf("OkHttp", "Okio", "Kotlin", "kotlinx.serialization", "kotlinx.coroutines", "AndroidX", "Compose")) {
            assertTrue("$library is not named", credit.body.contains(library))
        }
        val licence = credit.licence!!
        assertTrue(licence.startsWith("Apache License"))
        assertTrue(licence.contains("Version 2.0, January 2004"))
        assertTrue(licence.contains("4. Redistribution."))
        assertTrue(licence.trim().endsWith("END OF TERMS AND CONDITIONS"))
        val shipped = listOf(
            "src/main/licences/Apache-2.0.txt",
            "app/src/main/licences/Apache-2.0.txt",
        ).map(::File).first { it.isFile }
        assertEquals(shipped.readText().trim(), licence.trim())
    }

    /** Their usage policy asks for credit, and the elements are now in use. */
    @Test
    fun `credits CelesTrak for the orbital elements`() {
        val credit = named("CelesTrak")!!

        assertTrue(credit.links.any { it.url.startsWith("https://celestrak.org") })
    }

    /**
     * GPL-3 to GPL-3 vendoring needs no permission, only compliance: keep the
     * copyright notices and licence headers in the files, and credit the
     * project. Unlike MIT it does not require its text in every copy - it
     * requires the corresponding source, which the repository link provides.
     */
    @Test
    fun `credits Look4Sat for the vendored propagator`() {
        val credit = named("Look4Sat")!!

        assertTrue(credit.body.contains("GPL-3"))
        assertEquals(null, credit.licence)
        assertTrue(credit.links.any { it.url == "https://github.com/rt-bishop/Look4Sat" })
    }

    /**
     * The vendored file is replaced wholesale on an upgrade, and its licence
     * could change with it. Comparing the two catches a notice that has quietly
     * stopped describing the code it covers.
     */
    @Test
    fun `the shipped notice matches the vendored licence file`() {
        val vendored = listOf(
            "src/main/vendor/io/github/cosinekitty/astronomy/LICENSE",
            "app/src/main/vendor/io/github/cosinekitty/astronomy/LICENSE",
        ).map(::File).first { it.isFile }

        assertEquals(vendored.readText().trim(), named("astronomy-engine")!!.licence!!.trim())
    }

    // --- comets ---

    /**
     * CC BY-NC-SA 4.0 requires appropriate credit, a link to the licence, and
     * an indication that changes were made. The app does change the data: it
     * takes a median over a fortnight of reports and corrects the published
     * absolute magnitude by it, so what is shown is derived rather than
     * quoted, and the credit has to survive somebody rewording this screen.
     */
    @Test
    fun `credits COBS with the licence and a link to it`() {
        val credit = named("COBS Comet Observation Database")!!

        assertTrue(credit.body, credit.body.contains("CC BY-NC-SA 4.0"))
        assertTrue(
            credit.links.toString(),
            credit.links.any { it.url == "https://creativecommons.org/licenses/by-nc-sa/4.0/" },
        )
        assertTrue(
            credit.links.toString(),
            credit.links.any { it.url == "https://cobs.si/" },
        )
    }

    /** The orbits are the MPC's, and are a separate debt from the brightnesses. */
    @Test
    fun `credits the Minor Planet Center for the orbits`() {
        val credit = named("Minor Planet Center")!!

        assertTrue(
            credit.links.toString(),
            credit.links.any { it.url.contains("minorplanetcenter.net") },
        )
    }

    /** Neither credit depends on which aurora reading happens to be on screen. */
    @Test
    fun `credits both comet sources whatever else is showing`() {
        for (fromAuroraWatch in listOf(true, false)) {
            assertNotNull(named("COBS Comet Observation Database", fromAuroraWatch))
            assertNotNull(named("Minor Planet Center", fromAuroraWatch))
        }
    }
}
