package sh.arek.gloaming.domain

import kotlinx.coroutines.CoroutineScope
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
 * the cloud forecast a notice is gated on ([GateForecast]), and the comet
 * document the calendar is built with ([EventPoller]).
 *
 * The fetch is started apart from the check and waited for, rather than run
 * inside it, because a fetch under way cannot be cut short: the HTTP client
 * blocks until the server answers or its own twenty second deadline passes,
 * and a coroutine waits for everything it started. Run inside the check, the
 * allowance would have been twenty seconds whatever it said. Waited for from
 * outside, it is the allowance; an answer that arrives after that still lands
 * in its cache, where the next check finds it.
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
internal suspend fun <T> awaitApart(allowanceMillis: Long, fetch: suspend () -> T): T? {
    // The caller's dispatcher, outside the caller's job.
    val apart = CoroutineScope(currentCoroutineContext().minusKey(Job) + SupervisorJob())
    val started = apart.async { fetch() }
    return withContext(NonCancellable) {
        runCatchingUnlessCancelled { withTimeoutOrNull(allowanceMillis) { started.await() } }
            .getOrNull()
    }
}
