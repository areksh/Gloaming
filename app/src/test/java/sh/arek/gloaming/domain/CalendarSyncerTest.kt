package sh.arek.gloaming.domain

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.astronomy.EventKind
import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.astronomy.Visibility
import sh.arek.gloaming.data.CalendarSync

/** What actually reaches the calendar, and what is recorded about it afterwards. */
class CalendarSyncerTest {

    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()

    private fun event(
        kind: EventKind = EventKind.LunarEclipse,
        title: String = "Total lunar eclipse",
        from: String = "2028-12-31T01:00:00Z",
    ) = SkyEvent(
        kind = kind,
        at = at(from),
        from = at(from),
        until = at(from) + 3_600_000L,
        title = title,
        detail = "Totality from 02:11 to 03:24.",
        visibility = Visibility.Good,
    )

    private fun key(event: SkyEvent) = EventPlanner.starKey(event)

    /** Hands out row ids in order, and records everything it was asked to do. */
    private class FakeWriter(
        private val permitted: Boolean = true,
        private val refuses: Boolean = false,
    ) : CalendarWriter {
        val written = mutableListOf<Triple<SkyEvent, CalendarSync, String?>>()
        val removed = mutableListOf<String>()
        private var next = 1

        override fun write(event: SkyEvent, destination: CalendarSync, rowId: String?): String? {
            written += Triple(event, destination, rowId)
            if (refuses) return null
            return rowId ?: (next++).toString()
        }

        override fun remove(rowId: String) {
            removed += rowId
        }

        var discarded = 0

        override fun discardOwnCalendar() {
            discarded++
        }

        override fun isPermitted() = permitted

        override fun destinationName(destination: CalendarSync) = "Test calendar"
    }

    @Test
    fun `writes a newly starred event and records the row it got`() {
        val eclipse = event()
        val writer = FakeWriter()

        val record = CalendarSyncer.sync(
            writer = writer,
            destination = CalendarSync.OwnCalendar,
            starred = setOf(key(eclipse)),
            events = listOf(eclipse),
            synced = emptySet(),
        )

        assertEquals(listOf(eclipse), writer.written.map { it.first })
        assertEquals(setOf("${key(eclipse)}|1"), record.rows)
    }

    @Test
    fun `passes the destination the user chose through to the writer`() {
        val eclipse = event()
        val writer = FakeWriter()

        CalendarSyncer.sync(
            writer, CalendarSync.DeviceCalendar, setOf(key(eclipse)), listOf(eclipse), emptySet(),
        )

        assertEquals(CalendarSync.DeviceCalendar, writer.written.single().second)
    }

    @Test
    fun `removes the row when the star comes off, and forgets it`() {
        val eclipse = event()
        val writer = FakeWriter()

        val record = CalendarSyncer.sync(
            writer = writer,
            destination = CalendarSync.OwnCalendar,
            starred = emptySet(),
            events = listOf(eclipse),
            synced = setOf("${key(eclipse)}|42"),
        )

        assertEquals(listOf("42"), writer.removed)
        assertEquals(emptySet<String>(), record.rows)
    }

    /**
     * Switching the destination off takes back everything the app wrote.
     * Leaving the entries would make "off" mean "stop adding more", which is
     * not what anybody reading that switch would expect.
     */
    @Test
    fun `takes everything back when the destination is switched off`() {
        val eclipse = event()
        val writer = FakeWriter()

        val record = CalendarSyncer.sync(
            writer = writer,
            destination = CalendarSync.Off,
            starred = setOf(key(eclipse)),
            events = listOf(eclipse),
            synced = setOf("${key(eclipse)}|42"),
        )

        assertEquals(listOf("42"), writer.removed)
        assertEquals(emptySet<String>(), record.rows)
        // And the calendar itself goes, so "off" does not leave an empty one
        // named after the app sitting in somebody's calendar list.
        assertEquals(1, writer.discarded)
    }

    @Test
    fun `leaves the calendar alone while the destination is still set`() {
        val eclipse = event()
        val writer = FakeWriter()

        CalendarSyncer.sync(
            writer, CalendarSync.OwnCalendar, setOf(key(eclipse)), listOf(eclipse), emptySet(),
        )

        assertEquals(0, writer.discarded)
    }

    /** Nothing is written twice, however many polls go past. */
    @Test
    fun `writes nothing on a second pass with nothing changed`() {
        val eclipse = event()
        val writer = FakeWriter()

        val once = CalendarSyncer.sync(
            writer, CalendarSync.OwnCalendar, setOf(key(eclipse)), listOf(eclipse), emptySet(),
        )
        writer.written.clear()

        val twice = CalendarSyncer.sync(
            writer, CalendarSync.OwnCalendar, setOf(key(eclipse)), listOf(eclipse), once.rows,
        )

        assertTrue(writer.written.toString(), writer.written.isEmpty())
        assertEquals(once.rows, twice.rows)
    }

    /**
     * A comet's dates move every time the calendar is recomputed, and it is
     * keyed on its name so that is the same entry. The row it already has is
     * handed back to the writer, which updates in place - so a reminder the
     * user set on it survives.
     */
    @Test
    fun `updates a comet's existing row rather than adding a second one`() {
        val comet = event(kind = EventKind.Comet, title = "Comet 12P")
        val moved = event(kind = EventKind.Comet, title = "Comet 12P", from = "2029-01-07T01:00:00Z")
        val writer = FakeWriter()

        val record = CalendarSyncer.sync(
            writer = writer,
            destination = CalendarSync.OwnCalendar,
            starred = setOf(key(comet)),
            events = listOf(moved),
            synced = setOf("${key(comet)}|42"),
        )

        assertEquals(listOf(moved), writer.written.map { it.first })
        assertEquals("42", writer.written.single().third)
        assertEquals(emptyList<String>(), writer.removed)
        assertEquals(setOf("${key(comet)}|42"), record.rows)
    }

    /**
     * A permission revoked from the system settings leaves the record alone.
     *
     * The rows are still in the calendar and the app can no longer reach them,
     * so forgetting the ids would mean granting the permission again wrote a
     * second copy of everything and orphaned the first.
     */
    @Test
    fun `keeps its record untouched when the permission has gone`() {
        val eclipse = event()
        val held = setOf("${key(eclipse)}|42")

        val record = CalendarSyncer.sync(
            writer = FakeWriter(permitted = false),
            destination = CalendarSync.OwnCalendar,
            starred = setOf(key(eclipse)),
            events = listOf(eclipse),
            synced = held,
        )

        assertEquals(held, record.rows)
    }

    /**
     * End to end through the syncer: an empty event list must not cost the user
     * their calendar entries, and must not report the record as gone either -
     * because the next pass would then write a second copy of everything.
     */
    @Test
    fun `keeps everything when the event list has not loaded yet`() {
        val eclipse = event()
        val writer = FakeWriter()
        val held = setOf("${key(eclipse)}|42")

        val record = CalendarSyncer.sync(
            writer = writer,
            destination = CalendarSync.OwnCalendar,
            starred = setOf(key(eclipse)),
            events = emptyList(),
            synced = held,
        )

        assertEquals(emptyList<String>(), writer.removed)
        assertTrue(writer.written.toString(), writer.written.isEmpty())
        assertEquals(held, record.rows)
    }

    @Test
    fun `does nothing at all without a writer`() {
        val eclipse = event()
        val held = setOf("${key(eclipse)}|42")

        assertEquals(
            held,
            CalendarSyncer.sync(null, CalendarSync.OwnCalendar, emptySet(), emptyList(), held).rows,
        )
    }

    /**
     * A write the provider refused records nothing, so the next pass tries
     * again rather than believing an entry exists that does not.
     */
    @Test
    fun `records nothing for a write the calendar refused`() {
        val eclipse = event()
        val writer = FakeWriter(refuses = true)

        val record = CalendarSyncer.sync(
            writer, CalendarSync.OwnCalendar, setOf(key(eclipse)), listOf(eclipse), emptySet(),
        )

        assertEquals(emptySet<String>(), record.rows)
    }

    /**
     * Moving to another calendar used to leave the rows already written in
     * the old one, and go on updating them there by bare row id - so the
     * entries never reached the calendar the user had just chosen.
     */
    @Test
    fun `moving to another calendar takes the rows out of the old one and writes them to the new`() {
        val eclipse = event()
        val writer = FakeWriter()

        val record = CalendarSyncer.sync(
            writer = writer,
            destination = CalendarSync.DeviceCalendar,
            starred = setOf(key(eclipse)),
            events = listOf(eclipse),
            synced = setOf("${key(eclipse)}|42"),
            syncedTo = CalendarSync.OwnCalendar,
        )

        assertEquals(listOf("42"), writer.removed)
        assertEquals(listOf(Triple(eclipse, CalendarSync.DeviceCalendar, null)), writer.written)
        assertEquals(setOf("${key(eclipse)}|1"), record.rows)
        assertEquals(CalendarSync.DeviceCalendar, record.destination)
    }

    /**
     * An install from before the destination was recorded does not know where
     * its rows are, and an update must not delete anything by surprise.
     */
    @Test
    fun `with the old calendar unknown, removes nothing and records the one in use`() {
        val eclipse = event()
        val writer = FakeWriter()
        val held = setOf("${key(eclipse)}|42")

        val record = CalendarSyncer.sync(
            writer = writer,
            destination = CalendarSync.DeviceCalendar,
            starred = setOf(key(eclipse)),
            events = listOf(eclipse),
            synced = held,
            syncedTo = null,
        )

        assertEquals(emptyList<String>(), writer.removed)
        assertEquals(held, record.rows)
        assertEquals(CalendarSync.DeviceCalendar, record.destination)
    }

    @Test
    fun `the same calendar as before is left as it is`() {
        val eclipse = event()
        val writer = FakeWriter()
        val held = setOf("${key(eclipse)}|42")

        val record = CalendarSyncer.sync(
            writer, CalendarSync.OwnCalendar, setOf(key(eclipse)), listOf(eclipse), held,
            syncedTo = CalendarSync.OwnCalendar,
        )

        assertEquals(emptyList<String>(), writer.removed)
        assertEquals(held, record.rows)
    }

    /** Where the rows are has not changed if the app could not reach them. */
    @Test
    fun `without the permission the rows are still where they were`() {
        val eclipse = event()

        val record = CalendarSyncer.sync(
            FakeWriter(permitted = false), CalendarSync.DeviceCalendar, setOf(key(eclipse)), listOf(eclipse),
            setOf("${key(eclipse)}|42"), syncedTo = CalendarSync.OwnCalendar,
        )

        assertEquals(CalendarSync.OwnCalendar, record.destination)
    }

    /** Taken out and put back, a row loses any reminder the user set on it. */
    @Test
    fun `an event that moved with the observer keeps its row, updated in place`() {
        val before = event(kind = EventKind.Conjunction, from = "2027-02-08T18:20:00Z")
        val after = event(kind = EventKind.Conjunction, from = "2027-02-08T18:20:24Z")
        val writer = FakeWriter()

        val record = CalendarSyncer.sync(
            writer = writer,
            destination = CalendarSync.OwnCalendar,
            starred = setOf(key(after)),
            events = listOf(after),
            synced = setOf("${key(before)}|7"),
        )

        assertEquals(emptyList<String>(), writer.removed)
        assertEquals(listOf(Triple(after, CalendarSync.OwnCalendar, "7")), writer.written)
        assertEquals(setOf("${key(after)}|7"), record.rows)
    }

    /**
     * The check in the background follows a star without rewriting it, so the
     * record can name a later moment than the star does. Once the event is
     * over neither matches anything, and that is no reason to delete the entry.
     */
    @Test
    fun `an entry whose star names a slightly different moment survives the event leaving the list`() {
        val starred = event(kind = EventKind.Conjunction, from = "2027-02-08T18:20:00Z")
        val written = event(kind = EventKind.Conjunction, from = "2027-02-08T18:20:24Z")
        val writer = FakeWriter()

        val record = CalendarSyncer.sync(
            writer = writer,
            destination = CalendarSync.OwnCalendar,
            starred = setOf(key(starred)),
            events = emptyList(),
            synced = setOf("${key(written)}|7"),
        )

        assertEquals(emptyList<String>(), writer.removed)
        assertEquals(setOf("${key(written)}|7"), record.rows)
    }

    @Test
    fun `taking the star off one of two on a night removes only its row`() {
        val off = event(kind = EventKind.Conjunction, from = "2027-02-08T18:20:00Z")
        val kept = event(kind = EventKind.Conjunction, from = "2027-02-08T18:40:00Z")
        val writer = FakeWriter()

        CalendarSyncer.sync(
            writer = writer,
            destination = CalendarSync.OwnCalendar,
            starred = setOf(key(kept)),
            events = listOf(off, kept),
            synced = setOf("${key(off)}|7", "${key(kept)}|8"),
        )

        assertEquals(listOf("7"), writer.removed)
    }
}
