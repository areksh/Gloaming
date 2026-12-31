package sh.arek.gloaming.domain

import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.data.CalendarSync

/**
 * Brings the phone's calendar into line with what is starred.
 *
 * The join between [CalendarSyncPlan], which decides, and [CalendarWriter],
 * which acts. Small enough to read in one go on purpose - it is the only place
 * a delete is issued, and the only ids it can issue one for are ids it was
 * handed by its own record.
 */
object CalendarSyncer {

    /**
     * The record as it now stands, to be written back.
     *
     * @property rows "star key|row id" per entry.
     * @property destination the calendar those rows are in, or null where that
     *   is not known.
     */
    data class Synced(val rows: Set<String>, val destination: CalendarSync?)

    /**
     * @param synced the record as stored: "star key|row id" per entry.
     * @param syncedTo the calendar those rows were written to, or null where
     *   that is not known.
     */
    fun sync(
        writer: CalendarWriter?,
        destination: CalendarSync,
        starred: Set<String>,
        events: List<SkyEvent>,
        synced: Set<String>,
        syncedTo: CalendarSync? = null,
    ): Synced {
        // Each row under the key its event has now. The moment in a key moves
        // with the phone, and a row left under the old one was taken for an
        // entry nobody wanted and one not yet written: deleted and put back,
        // without whatever reminder the user had set on it.
        val stored = CalendarSyncPlan.read(synced)
        val carried = EventPlanner.moves(stored.keys, events)
        val held = stored.mapKeys { (key, _) -> carried[key] ?: key }

        // Nothing to do and nothing to undo. Notably this is also the answer
        // when the permission has been revoked from the system settings: the
        // rows stay where they are, because the app cannot reach them, and the
        // record stays with them so that granting it again finds them rather
        // than writing a second copy of everything.
        if (writer == null || !writer.isPermitted()) return Synced(synced, syncedTo)

        // Switching the destination off takes back everything the app put
        // there. Leaving the entries would make "off" mean "stop adding more",
        // which is not what anybody reading that switch would expect.
        //
        // Moving to another calendar takes them out of the old one first and
        // writes them afresh to the new. Kept, they stayed where they were and
        // went on being updated there by row id, never reaching the calendar
        // just chosen. Only when the old one is known: an install from before
        // it was recorded leaves its rows alone rather than delete on a guess.
        val moved = syncedTo != null && syncedTo != destination
        val plan = when {
            destination == CalendarSync.Off -> CalendarSyncPlan.clearing(held)
            moved -> CalendarSyncPlan.of(starred, events, emptyMap())
                .let { it.copy(remove = held.values.toList()) }
            else -> CalendarSyncPlan.of(starred, events, held, moved = carried.values.toSet())
        }

        plan.remove.forEach { writer.remove(it) }

        // Off means off. Leaving an empty calendar named after the app in
        // somebody's calendar list is not what anybody reading that switch
        // expects, and it is the app's own calendar to remove - it holds
        // nothing the user put there.
        if (destination == CalendarSync.Off) writer.discardOwnCalendar()

        val written = plan.write.mapNotNull { event ->
            val key = EventPlanner.starKey(event)
            writer.write(event, destination, plan.keep[key])?.let { key to it }
        }

        return Synced(CalendarSyncPlan.flatten(plan.keep + written), destination)
    }
}
