package sh.arek.gloaming.domain

import sh.arek.gloaming.astronomy.SkyEvent

/**
 * What has to change in the phone's calendar to match what is starred.
 *
 * Pure arithmetic over three sets, and separate from the code that touches the
 * calendar provider on purpose: the provider part is a handful of statements,
 * and this is where every mistake anybody would actually notice lives - a
 * second copy of the same eclipse, an entry left behind after the star came
 * off, or a delete aimed at a row the app never created.
 *
 * The last of those is why the app keeps its own record of what it wrote
 * rather than searching the calendar for things that look like its own. It
 * deletes by row id, and only ids it put in that record itself, so there is no
 * path by which a heuristic gone wrong reaches somebody's dentist appointment.
 */
object CalendarSyncPlan {

    /**
     * @property write events to insert or update.
     * @property remove calendar row ids to delete.
     * @property keep the record entries that survive unchanged.
     */
    data class Plan(
        val write: List<SkyEvent>,
        val remove: List<String>,
        val keep: Map<String, String>,
    )

    /**
     * @param starred star keys, as [EventPlanner.starKey] makes them.
     * @param events the calendar as it currently stands.
     * @param synced star key to calendar row id, for what the app has written.
     * @param moved keys in [synced] whose event has moved since its row was
     *   written, so that the row is written again in place.
     */
    fun of(
        starred: Set<String>,
        events: List<SkyEvent>,
        synced: Map<String, String>,
        moved: Set<String> = emptySet(),
    ): Plan {
        val wanted = events.associateBy { EventPlanner.starKey(it) }.filterKeys { it in starred }

        // Written when it is new, and written again when it is already there:
        // an update in place rather than a delete and a re-insert, so a
        // reminder the user set on the row survives a comet's dates moving.
        val write = wanted.values.toList()

        // **Decided by the stars alone, never by [events].** The star is what
        // the user asked for; the event list is a derived view that is empty
        // for a moment on every cold start while the year is worked out again.
        // Reading that emptiness as "every event has gone" deleted the user's
        // whole calendar and wrote it back a second later - on every single
        // launch, losing any reminder they had set on a row. Seen on a real
        // phone, and invisible to every test that handed in a populated list.
        //
        // A star on something that really has dropped out of the year keeps its
        // entry until the star itself is pruned, which `EventPlanner.pruneStars`
        // does once it is well past. That is the right order: an entry for an
        // eclipse that has already happened is harmless, and an entry deleted
        // because a list had not finished loading is not.
        //
        // Nor by a star that names a slightly different moment. A check in
        // the background follows a star to where its event has moved without
        // rewriting the star, so a row can be recorded under the later moment;
        // once the event leaves the list there is nothing to match the two by
        // but that they are close.
        val listed = events.mapTo(HashSet()) { EventPlanner.starKey(it) }
        val unmatched = starred.filter { it !in listed && it !in synced }
        val orphaned = synced.filterKeys { key ->
            key !in starred && (key in listed || unmatched.none { EventPlanner.couldBeSame(it, key) })
        }

        return Plan(
            write = write.filterNot { EventPlanner.starKey(it) in synced },
            remove = orphaned.values.toList(),
            keep = synced - orphaned.keys,
        ).let { plan ->
            // Events already in the record still need writing when their times
            // may have moved: a comet's always, and anything else's when its
            // key has just been carried to a new moment.
            val again = wanted.values.filter {
                val key = EventPlanner.starKey(it)
                key in plan.keep && (movesOnRecompute(it) || key in moved)
            }
            plan.copy(write = plan.write + again)
        }
    }

    /** Everything the app has written, on its way out. */
    fun clearing(synced: Map<String, String>): Plan =
        Plan(write = emptyList(), remove = synced.values.toList(), keep = emptyMap())

    /**
     * Whether this event's own times can change under a stable key.
     *
     * Only a comet. Every other event here is keyed on the instant it happens,
     * so a changed time is a changed key, which the caller says; a comet is
     * keyed on its name because the calendar invents its moment, and that
     * moment moves every time the calendar is recomputed.
     */
    private fun movesOnRecompute(event: SkyEvent): Boolean =
        event.kind == sh.arek.gloaming.astronomy.EventKind.Comet

    // --- the flat form the preference store keeps ---

    /** Star key and row id joined, matching how [EventPlanner.key] joins its parts. */
    fun flatten(synced: Map<String, String>): Set<String> =
        synced.map { "${it.key}$SEPARATOR${it.value}" }.toSet()

    /**
     * Split at the **last** separator, not the first.
     *
     * A comet's key carries its name, and a name can contain anything - a
     * designation like "C/2028 A1 (Some | Name)" included. Splitting at the
     * first bar would turn the row id into part of the name, and the app would
     * then try to delete a row that does not exist while orphaning the one that
     * does.
     */
    fun read(flat: Set<String>): Map<String, String> = flat.mapNotNull { entry ->
        val cut = entry.lastIndexOf(SEPARATOR)
        if (cut <= 0 || cut == entry.length - 1) null
        else entry.substring(0, cut) to entry.substring(cut + 1)
    }.toMap()

    private const val SEPARATOR = '|'
}
