package sh.arek.gloaming.work

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One check at a time, across the whole process.
 *
 * The alert state is updated atomically, but a check is three steps - decide,
 * notify, record - and the state each decides on is the one it read before
 * the others recorded anything. Two checks at once - the live watch's poll,
 * every two minutes, alongside the alarm's; or "check now" alongside a
 * background check - both saw nothing said yet, and both said it.
 *
 * Held around [Refresh.everything], which the alarm and "check now" both run,
 * and around the live watch's poll. Nothing that holds it takes it again: a
 * Mutex is not re-entrant, and the second take would wait for ever. The one
 * place that could look like that is `StormService.apply`, called from inside
 * a refresh, and it only starts the service - the watch's polls run later, in
 * a coroutine of their own, and take their turn or skip it.
 *
 * Given back on a throw and on a cancellation alike, by `withLock` and by the
 * `finally` in [ifFree].
 */
class CheckLock(
    /** A lock of the tests' own, for the one race no real lock shows on demand. */
    private val mutex: Mutex = Mutex(),
) {

    /** Runs [block] once no other check is running, waiting for its turn. */
    suspend fun <T> taking(block: suspend () -> T): T = mutex.withLock { block() }

    /**
     * Takes the lock for [block], waiting at most [millis] for it; or, if it
     * cannot be had in that time, runs [block] without it, with [held] false
     * so that it knows to do nothing that needs it.
     *
     * The lock is taken for an owner of this call's own, and asked after when
     * the wait comes back empty. A timed wait can take the lock at the instant
     * its timeout fires and still come back as though it had not - the race
     * the coroutines documentation warns of for exactly this pattern - and a
     * lock taken that way and reported as not had was never given back: every
     * later check waited out its budget and skipped everything, and the live
     * watch never polled again, for the life of the process. A caller
     * cancelled at that instant - "check now", when its screen is left -
     * took it the same way, and gives it back the same way.
     */
    suspend fun <T> within(millis: Long, block: suspend (held: Boolean) -> T): T {
        val owner = Any()
        val held = try {
            millis > 0 &&
                (kotlinx.coroutines.withTimeoutOrNull(millis) { mutex.lock(owner) } != null || mutex.holdsLock(owner))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // The same instant from the other side: the caller cancelled as
            // the lock was handed to it. The wait ends in the cancellation,
            // not in an answer, and the lock goes back before it goes on up.
            if (mutex.holdsLock(owner)) mutex.unlock(owner)
            throw cancelled
        }
        try {
            return block(held)
        } finally {
            if (held) mutex.unlock(owner)
        }
    }

    /**
     * Runs [block] if no other check is running, and otherwise not at all:
     * null, at once. For the live watch, whose poll behind a running check
     * would only repeat that check's work - and whose polls, two minutes
     * apart, would queue behind a slow one.
     */
    suspend fun <T> ifFree(block: suspend () -> T): T? {
        if (!mutex.tryLock()) return null
        try {
            return block()
        } finally {
            mutex.unlock()
        }
    }

    companion object {
        /** The one every check in the app takes. */
        val CHECKS = CheckLock()
    }
}
