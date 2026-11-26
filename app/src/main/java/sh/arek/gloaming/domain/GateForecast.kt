package sh.arek.gloaming.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import sh.arek.gloaming.data.CloudCover
import sh.arek.gloaming.data.ManifestRepository
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.data.WeatherSource
import sh.arek.gloaming.runCatchingUnlessCancelled

/**
 * The cloud forecast a pass or calendar notice is gated on, asked for under a
 * clock of its own.
 *
 * Asked for last, once the sweep or the build has found something it might
 * announce, and not before: it is a request to a third party carrying the
 * position, worth making only for a notice it could hold back. Asked for
 * first, it was made on every check that got that far, day and night, and the
 * time it took came out of the arithmetic's allowance - so a slow Open-Meteo
 * left the sweep and the build no time to finish, and no pass or calendar
 * notice went out at all while it stayed slow.
 */
internal object GateForecast {

    /**
     * What the forecast may take, after the arithmetic and inside the stage.
     *
     * Open-Meteo answers in well under a second when it answers at all, so
     * two seconds is room for a poor mobile connection and no more. A
     * forecast that takes longer is an unknown one, and unknown announces: a
     * notice sent without the gate is better than one lost to a slow server.
     * Every second here is one the sweep and the build do not have, and the
     * sweep in particular needs all it can be given: see
     * `PassPoller.SCAN_BUDGET_MILLIS`.
     *
     * The pass sweep and the calendar build stop this much short of their
     * stage's share in `Refresh`, so that the forecast is asked for while the
     * stage still has the time to wait for it. See `PassPoller` and
     * `EventPoller` for the two deadlines, and `RefreshBudgetTest` for the
     * sums.
     */
    const val ALLOWANCE_MILLIS: Long = 2_000L

    /**
     * The reading, or null for unknown: the gate is off, the forecast could not
     * be had, or it did not come within [ALLOWANCE_MILLIS].
     *
     * The allowance is counted here, and nothing else ends the wait.
     *
     * The fetch is started apart from the check and waited for, rather than
     * run inside it, because a fetch under way cannot be cut short: the HTTP
     * client blocks until the server answers or its own twenty second deadline
     * passes, and a coroutine waits for everything it started. Run inside the
     * check, the allowance would have been twenty seconds whatever it said.
     * Waited for from outside, it is two; a reading that arrives after that
     * still lands in the forecast cache, where the next check finds it.
     *
     * And the wait is not cancellable. The arithmetic before it has no
     * suspension point, so on a phone slow enough to run it past the stage's
     * budget the check is already cancelled by the time it gets here, and
     * every fetch it started would fail at once: the reading lost on exactly
     * the nights the phone was slow, and "unknown" sending the notice the gate
     * should have held. Waited for regardless, a check that overran by moments
     * still decides with the cloud in hand, at the cost of at most this
     * allowance past its budget.
     */
    suspend fun cloudCover(
        manifests: ManifestRepository,
        weather: WeatherSource,
        user: UserSettings,
        latitude: Double,
        longitude: Double,
    ): CloudCover? {
        if (!user.cloudGateEnabled) return null
        // The caller's dispatcher, outside the caller's job.
        val apart = CoroutineScope(currentCoroutineContext().minusKey(Job) + SupervisorJob())
        val fetch = apart.async {
            val endpoint = manifests.refresh().endpoints[SkyPoller.ENDPOINT_WEATHER]
                ?: return@async null
            weather.cloudCover(endpoint, latitude, longitude)
        }
        return withContext(NonCancellable) {
            runCatchingUnlessCancelled { withTimeoutOrNull(ALLOWANCE_MILLIS) { fetch.await() } }
                .getOrNull()
        }
    }
}
