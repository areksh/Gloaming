package sh.arek.gloaming.work

import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import sh.arek.gloaming.domain.PollResult
import sh.arek.gloaming.domain.StormMode
import sh.arek.gloaming.runCatchingUnlessCancelled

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

    /**
     * One of the watch's polls: the forecast first, when there is one to ask
     * for, then the aurora poll.
     *
     * Never throws, but for a cancellation. Either half can - the settings
     * unreadable, the poller failing to be built - and a throw here ends the
     * loop in a coroutine with nothing to catch it, which on Android ends the
     * process: the app taken down, with whatever check was running, over a
     * live display. A forecast that cannot be had costs only the forecast,
     * and the poll goes ahead on the reading already held.
     *
     * And never longer than a check's aurora stage, [Refresh.AURORA_MILLIS],
     * the two halves together. It runs holding [CheckLock], and the alarm's
     * check waits for that lock out of its own budget: a poll whose fetches
     * hung - which, before a fetch could be cut short, they could for as long
     * as the network kept them waiting - held every check back with it, and a
     * check that waits out its budget skips everything. Cut off, it is a poll
     * that came back with nothing; the next is two minutes off.
     *
     * @param refreshCloud null for a watch the user started, which no reading
     *   can end, so there is nothing to ask the forecast for.
     * @param onFailure told what failed, for the log.
     * @return the poll's reading, or null when it failed or ran out of time.
     */
    suspend fun pollOnce(
        refreshCloud: (suspend () -> Unit)?,
        poll: suspend () -> PollResult,
        onFailure: (String, Throwable) -> Unit,
    ): PollResult? = try {
        withTimeout(Refresh.AURORA_MILLIS) {
            if (refreshCloud != null) {
                runCatchingUnlessCancelled { refreshCloud() }
                    .onFailure { onFailure("storm forecast failed", it) }
            }
            runCatchingUnlessCancelled { poll() }
                .onFailure { onFailure("storm poll failed", it) }
                .getOrNull()
        }
    } catch (timedOut: TimeoutCancellationException) {
        onFailure("storm poll timed out", timedOut)
        null
    }
}
