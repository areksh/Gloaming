package sh.arek.gloaming.work

import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import sh.arek.gloaming.domain.PollResult
import sh.arek.gloaming.domain.StormMode

/**
 * The loop [StormService] runs, apart from the service that runs it.
 *
 * A service cannot be started in a unit test, and what this loop does when the
 * watch is stopped under it is exactly the kind of thing that needs one. So the
 * loop is here, with the poll, the clock and the notification handed in, and
 * the service keeps only what needs Android.
 */
internal object StormWatch {

    /** Why a watch ended of its own accord. */
    enum class Ended { DisplayOver, TimeLimit }

    /**
     * Polls until the display fades, the sky closes in, it gets light, or the
     * cap is reached.
     *
     * The cap is a safety net rather than a feature: a bug that left this
     * running would hold a wake lock all night, which is the worst thing this
     * app could do to a phone.
     *
     * @param poll one poll, or null when it failed.
     * @param manual whether the user asked for this watch, read each time
     *   round because a watch that began automatically can be taken over.
     * @param show puts a poll's reading on the ongoing notification.
     */
    suspend fun run(
        capMillis: Long,
        now: () -> Long,
        poll: suspend () -> PollResult?,
        manual: () -> Boolean,
        show: (PollResult) -> Unit,
    ): Ended {
        val startedAt = now()

        while (true) {
            // Waits before polling rather than after. Storm mode is entered as
            // the result of a poll that has only just finished, so an immediate
            // one would re-fetch what is already known.
            delay(StormMode.POLL_MINUTES * 60_000L)

            val result = poll()

            // A watch stopped while that poll was in flight ends here, before
            // anything is shown. The poll can come back with a reading all the
            // same - its last stretch has nothing a cancellation can interrupt
            // - and by then the service has been destroyed and its
            // notification taken down. Shown regardless, the reading was
            // posted again as a notification nothing owned, and "Stop
            // watching" could not remove it.
            coroutineContext.ensureActive()

            if (result != null) {
                show(result)
                // A watch the user started runs until they end it or the cap
                // does. They are outside looking at a sky the model has not
                // caught up with, which is the whole reason to ask for it.
                if (!result.storm && !manual()) return Ended.DisplayOver
            }

            if (now() - startedAt > capMillis) return Ended.TimeLimit
        }
    }
}
