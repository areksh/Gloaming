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
class CheckLock {

    private val mutex = Mutex()

    /** Runs [block] once no other check is running, waiting for its turn. */
    suspend fun <T> taking(block: suspend () -> T): T = mutex.withLock { block() }

    /**
     * Takes the lock for [block], waiting at most [millis] for it; or, if it
     * cannot be had in that time, runs [block] without it, with [held] false
     * so that it knows to do nothing that needs it.
     */
    suspend fun <T> within(millis: Long, block: suspend (held: Boolean) -> T): T {
        val held = millis > 0 && kotlinx.coroutines.withTimeoutOrNull(millis) { mutex.lock() } != null
        try {
            return block(held)
        } finally {
            if (held) mutex.unlock()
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
