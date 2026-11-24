package sh.arek.gloaming.domain

import sh.arek.gloaming.data.AlertState
import sh.arek.gloaming.data.AlertStateStore
import sh.arek.gloaming.data.Conditions

/**
 * What the writers outside the pollers do to the alert state, each as a change
 * to hand to [AlertStateStore.update].
 *
 * Those writers are a service, three receivers and the screen, none of which
 * can be run in a unit test. Kept here as plain functions, what each of them
 * changes - and above all what it leaves alone - can be: every one touches only
 * the fields named in its own first line, on whatever state it is given.
 */
object AlertStateChange {

    /** Sets the three `following` fields: the pass the live tracker has been asked for. */
    fun following(catalogue: Int, peaksAt: Long, risesAt: Long): (AlertState) -> AlertState = {
        it.copy(
            followingCatalogue = catalogue,
            followingPeakAt = peaksAt,
            followingRisesAt = risesAt,
        )
    }

    /** Clears the three `following` fields: the request is spent, or its pass is over. */
    val notFollowing: (AlertState) -> AlertState = {
        it.copy(followingCatalogue = null, followingPeakAt = null, followingRisesAt = null)
    }

    /**
     * Clears `pendingVerdict`, the question about the alert at [alertAtMillis],
     * now that it has been answered.
     *
     * Only that alert's. An answer pressed on an old notification must not
     * take away the question about a newer alert, which nobody has answered.
     */
    fun verdictGiven(alertAtMillis: Long): (AlertState) -> AlertState = {
        if (Conditions.decode(it.pendingVerdict)?.atMillis == alertAtMillis) {
            it.copy(pendingVerdict = null)
        } else {
            it
        }
    }

    /**
     * Brings `syncedEvents` and `syncedDestination` up to date with one
     * calendar sync, which started from the record [before] and left it as
     * [after].
     *
     * As what the sync added and what it took away, rather than as [after]
     * whole. A sync talks to the calendar provider between reading the record
     * and writing it, which is long enough for the other place that syncs -
     * the screen, or the calendar check - to have recorded a row of its own,
     * and a row dropped from the record is one the app can never find again to
     * remove.
     */
    fun synced(before: Set<String>, after: CalendarSyncer.Synced): (AlertState) -> AlertState = {
        it.copy(
            syncedEvents = it.syncedEvents - (before - after.rows) + (after.rows - before),
            // The calendar the rows are now in. Whole, unlike the rows: there
            // is one destination, and the sync that ran last knows it.
            syncedDestination = after.destination,
        )
    }
}
