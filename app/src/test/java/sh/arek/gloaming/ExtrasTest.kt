package sh.arek.gloaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Reading an extra from an intent another app sent.
 *
 * The launcher activity is exported, so any app can start it with any extras.
 * On Android 7 to 12 reading one extra unparcels the whole bundle, and a class
 * the app does not have throws while that happens - which took the process
 * down, a running foreground service with it.
 */
class ExtrasTest {

    @Test
    fun `a bundle that throws while it is read gives no extra`() {
        val read = extraOrNull { throw RuntimeException("ClassNotFoundException when unmarshalling: evil.Payload") }

        assertNull(read)
    }

    @Test
    fun `an extra that reads is returned as it is`() {
        assertEquals("aurora", extraOrNull { "aurora" })
    }

    @Test
    fun `an absent extra is null`() {
        assertNull(extraOrNull { null })
    }
}
