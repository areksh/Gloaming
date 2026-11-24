package sh.arek.gloaming

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The platform refuses cleartext on every Android the app runs on, not only
 * from 9, where that is the default. Read from the source files, as the
 * permissions are.
 */
class NetworkSecurityConfigTest {

    private fun source(path: String): File =
        listOf("src/main/$path", "app/src/main/$path")
            .map(::File)
            .firstOrNull { it.isFile }
            ?: error("could not locate $path from ${File("").absolutePath}")

    @Test
    fun `the application names a network security config`() {
        val manifest = source("AndroidManifest.xml").readText()

        assertTrue(manifest.contains("""android:networkSecurityConfig="@xml/network_security_config""""))
    }

    @Test
    fun `the config permits no cleartext`() {
        val config = source("res/xml/network_security_config.xml").readText()

        assertTrue(config, Regex("""<base-config\s+cleartextTrafficPermitted="false"""").containsMatchIn(config))
        assertTrue(config, !config.contains("""cleartextTrafficPermitted="true""""))
    }
}
