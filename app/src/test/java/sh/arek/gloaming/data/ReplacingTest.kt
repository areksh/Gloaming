package sh.arek.gloaming.data

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The caches are written by fetches that outlive the check that started them,
 * in a process the system may end at any moment. A file written in place and
 * cut short is new by its date and unreadable: for the satellite elements that
 * was an empty sky for as long as the date stayed young.
 */
class ReplacingTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun held(): File = File(folder.root, "sats.json").apply { writeText("the old copy") }

    @Test
    fun `replaces what was there`() {
        val file = held()

        file.replaceWith("the new copy")

        assertEquals("the new copy", file.readText())
    }

    @Test
    fun `writes a file that was not there`() {
        val file = File(folder.root, "comets.json")

        file.replaceWith("the first copy")

        assertEquals("the first copy", file.readText())
    }

    /** Which is what a process ended half way through a write leaves behind. */
    @Test
    fun `a write cut short leaves the old copy whole`() {
        val file = held()

        val failure = runCatching {
            file.replaceWith { out ->
                out.write("the ne".toByteArray())
                out.flush()
                throw IOException("cut short")
            }
        }.exceptionOrNull()

        assertTrue("$failure", failure is IOException)
        assertEquals("the old copy", file.readText())
    }

    @Test
    fun `leaves nothing else behind, whether the write succeeds or not`() {
        val file = held()

        file.replaceWith("the new copy")
        runCatching { file.replaceWith { throw IOException("cut short") } }

        assertEquals(listOf("sats.json"), folder.root.list()!!.toList())
    }

    /**
     * A process ended mid-write leaves its temporary file, and nothing will
     * ever finish it. The next write to the same file takes it away, once it
     * is old enough not to be a write still under way from another thread.
     */
    @Test
    fun `clears away what a write that never finished left, but not one under way`() {
        val file = held()
        val abandoned = File(folder.root, "sats.json.1234.tmp").apply {
            writeText("half")
            setLastModified(System.currentTimeMillis() - 10 * 60_000L)
        }
        val underWay = File(folder.root, "sats.json.5678.tmp").apply { writeText("half") }
        val anothers = File(folder.root, "sats.etag").apply { writeText("an etag") }

        file.replaceWith("the new copy")

        assertTrue("took away a write under way", underWay.exists())
        assertTrue("took away another file", anothers.exists())
        assertTrue("left an abandoned write", !abandoned.exists())
    }

    /** Two fetches of one document can finish together; neither may write into the other's file. */
    @Test
    fun `two writes at once each land whole`() {
        val file = held()
        val long = "a".repeat(200_000)
        val other = "b".repeat(200_000)

        val threads = listOf(long, other).map { text -> Thread { repeat(20) { file.replaceWith(text) } } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        assertTrue("a mixture of the two", file.readText().let { it == long || it == other })
    }
}
