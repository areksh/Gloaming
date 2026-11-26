package sh.arek.gloaming.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileSkyCacheTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun cache() = FileSkyCache(temporaryFolder.root)

    @Test
    fun `returns nothing before anything has been written`() {
        assertNull(cache().readStatus())
        assertNull(cache().readGrid())
    }

    @Test
    fun `round-trips the status and its etag`() {
        cache().writeStatus("""{"schema":1}""", "\"abc\"")

        val (body, etag) = cache().readStatus()!!
        assertEquals("""{"schema":1}""", body)
        assertEquals("\"abc\"", etag)
    }

    @Test
    fun `round-trips the grid still compressed`() {
        val gzipped = byteArrayOf(0x1f, 0x8b.toByte(), 1, 2, 3)

        cache().writeGrid(CachedGrid("\"grid-1\"", gzipped))

        val read = cache().readGrid()!!
        assertArrayEquals(gzipped, read.gzipped)
        assertEquals("\"grid-1\"", read.etag)
    }

    // Without an ETag the next poll must fetch unconditionally rather than
    // reuse a stale one left behind from an earlier write.
    @Test
    fun `clears a previous etag when written without one`() {
        cache().writeStatus("a", "\"first\"")
        cache().writeStatus("b", null)

        assertNull(cache().readStatus()!!.second)
    }

    @Test
    fun `clears a previous grid etag when written without one`() {
        cache().writeGrid(CachedGrid("\"first\"", byteArrayOf(1)))
        cache().writeGrid(CachedGrid(null, byteArrayOf(2)))

        assertNull(cache().readGrid()!!.etag)
    }

    @Test
    fun `reads back a status written with no etag`() {
        cache().writeStatus("""{"schema":1}""", null)

        val (body, etag) = cache().readStatus()!!
        assertEquals("""{"schema":1}""", body)
        assertNull(etag)
    }

    /** A grid is current when it is fetched, so with no note it was current then. */
    @Test
    fun `a grid nobody has noted was last current when it was written`() {
        cache().writeGrid(CachedGrid("\"grid-1\"", byteArrayOf(1)))

        assertEquals(cache().gridWrittenAt(), cache().gridCurrentAt())
    }

    @Test
    fun `remembers across instances when the grid was last seen to be current`() {
        cache().writeGrid(CachedGrid("\"grid-1\"", byteArrayOf(1)))
        val later = cache().gridWrittenAt()!! + 3 * 3_600_000L

        cache().gridSeenCurrent(later)

        assertEquals(later, cache().gridCurrentAt())
    }

    /**
     * A note older than the grid's file was made about the grid before this
     * one, by a process that died between writing the new grid and noting it.
     */
    @Test
    fun `a note from before the grid was written says nothing about it`() {
        cache().writeGrid(CachedGrid("\"grid-1\"", byteArrayOf(1)))
        val written = cache().gridWrittenAt()!!

        cache().gridSeenCurrent(written - 3_600_000L)

        assertEquals(written, cache().gridCurrentAt())
    }

    @Test
    fun `no grid was never current, whatever a note left behind says`() {
        cache().gridSeenCurrent(1_000L)

        assertNull(cache().gridCurrentAt())
    }
}
