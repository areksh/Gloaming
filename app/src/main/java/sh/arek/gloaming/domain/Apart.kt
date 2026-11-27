package sh.arek.gloaming.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import sh.arek.gloaming.runCatchingUnlessCancelled

/**
 * What [fetch] returns, if it returns within [allowanceMillis]; null if it
 * does not, or fails.
 *
 * For a fetch a check can do without, waited for under a clock of its own:
 * the cloud forecast a notice is gated on ([GateForecast]) and the comet
 * document the calendar is built with ([EventPoller]). The pass check's
 * elements are fetched with the two halves of this, [startApart] and
 * [awaitWithin], so that the fetch can run while the sky is swept.
 *
 * The fetch is started apart from the check and waited for, rather than run
 * inside it, so that the wait is bounded and the fetch is not. A fetch ends
 * when the coroutine waiting on it is cancelled (see `OkHttpFetcher.get`), so
 * run inside the check, giving up the wait would give up the answer on its
 * way too. Waited for from outside, the check waits the allowance and no
 * more, and an answer that arrives after that still lands in its cache,
 * where the next check finds it - if the process lives that long, which
 * after a broadcast has finished it may not. The caches are written whole
 * or not at all for that reason (see `replaceWith`).
 *
 * And the wait is not cancellable. The arithmetic before it has no suspension
 * point, so on a phone slow enough to run it past the stage's budget the check
 * is already cancelled by the time it gets here, and a fetch it waited for in
 * the ordinary way would end at once: the answer lost on exactly the nights
 * the phone was slow. Waited for regardless, a check that overran by moments
 * still has what it asked for, at the cost of at most this allowance past its
 * budget. A caller that should not go on once cancelled says so itself, after
 * this returns.
 */
internal suspend fun <T> awaitApart(allowanceMillis: Long, fetch: suspend () -> T): T? =
    startApart(fetch).awaitWithin(allowanceMillis)

/**
 * Starts [fetch] apart from the check, to be collected with [awaitWithin].
 *
 * The two halves of [awaitApart], for a fetch wanted whatever happens next:
 * started before arithmetic that cannot be interrupted, it has that
 * arithmetic's time to arrive in, on threads of its own, and costs the
 * arithmetic none.
 */
internal suspend fun <T> startApart(fetch: suspend () -> T): Deferred<T> {
    // The caller's dispatcher, outside the caller's job.
    val apart = CoroutineScope(currentCoroutineContext().minusKey(Job) + SupervisorJob())
    return apart.async { fetch() }
}

/**
 * What a fetch started with [startApart] returned, if it has, or does within
 * [allowanceMillis]; null if it does not, or failed. One that has already
 * answered is taken whatever the allowance, a spent one included.
 */
internal suspend fun <T> Deferred<T>.awaitWithin(allowanceMillis: Long): T? =
    withContext(NonCancellable) {
        runCatchingUnlessCancelled {
            if (isCompleted) await() else withTimeoutOrNull(allowanceMillis) { await() }
        }.getOrNull()
    }
