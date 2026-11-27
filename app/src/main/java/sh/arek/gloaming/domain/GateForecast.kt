package sh.arek.gloaming.domain

import sh.arek.gloaming.data.CloudCover
import sh.arek.gloaming.data.ManifestRepository
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.data.WeatherSource

/**
 * The cloud forecast a notice is gated on - a pass, a calendar event, or an
 * aurora alert - asked for under a clock of its own.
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
     * forecast that takes longer is answered by the one already held, if
     * that is recent enough, and is otherwise an unknown one, and unknown
     * announces: a notice sent without the gate is better than one lost to a
     * slow server.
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
     * The reading, or null for unknown: the gate is off, the manifest names
     * no forecast, or none came within [ALLOWANCE_MILLIS] and none recent
     * enough is held either (see [held]).
     *
     * The allowance is counted here, and nothing else ends the wait: the fetch
     * is started apart from the check and waited for, by [awaitApart], so a
     * reading that arrives after the allowance still lands in the forecast
     * cache for the next check, and a check whose arithmetic overran its
     * stage - cancelled by the time it gets here - still waits out the
     * allowance for the cloud rather than losing it, and with it the gate, on
     * exactly the nights the phone was slow.
     */
    suspend fun cloudCover(
        manifests: ManifestRepository,
        weather: WeatherSource,
        user: UserSettings,
        latitude: Double,
        longitude: Double,
    ): CloudCover? {
        if (!user.cloudGateEnabled) return null
        // Set where the manifest was read and names no forecast: that is the
        // forecast withdrawn, and unknown, not one that was late.
        val withdrawn = java.util.concurrent.atomic.AtomicBoolean(false)
        return awaitApart(ALLOWANCE_MILLIS) {
            val endpoint = manifests.refresh().endpoints[SkyPoller.ENDPOINT_WEATHER]
            if (endpoint == null) {
                withdrawn.set(true)
                return@awaitApart null
            }
            weather.cloudCover(endpoint, latitude, longitude)
        } ?: if (withdrawn.get()) null else held(weather, latitude, longitude)
    }

    /**
     * The reading already held, for a forecast that did not come in time.
     *
     * A forecast that fails has always fallen back on the one held, where it
     * is from the last three hours (`OpenMeteoWeather.STALE_LIMIT_MS`):
     * losing the gate to a bad moment lets through exactly the notice the
     * gate is there to hold. One that was only slow got no such answer, and
     * was unknown with an overcast reading an hour old in the cache. Null
     * where nothing recent enough is held, which is unknown, and announces.
     *
     * Not where the manifest names no forecast at all. That is the forecast
     * withdrawn, and a reading from before is not one to go on holding
     * notices back with.
     */
    private fun held(weather: WeatherSource, latitude: Double, longitude: Double): CloudCover? =
        weather.lastKnown(latitude, longitude)

    /**
     * The same reading, for a caller that already
     * holds the manifest and so knows where the forecast is: the aurora
     * poll, which has just fetched it. Nothing of the allowance is then
     * spent asking for the manifest again - which, on the day it is due and
     * will not come, would be all of it.
     *
     * @param endpoint where the forecast is published, or null where the
     *   manifest names nowhere, which is unknown like any other.
     * @param allowanceMillis how long to wait, for a caller with more than
     *   [ALLOWANCE_MILLIS] to give: the aurora poll, whose forecast is the
     *   last thing in a stage that is fetches and no arithmetic.
     */
    suspend fun cloudCover(
        endpoint: String?,
        weather: WeatherSource,
        user: UserSettings,
        latitude: Double,
        longitude: Double,
        allowanceMillis: Long = ALLOWANCE_MILLIS,
    ): CloudCover? {
        if (!user.cloudGateEnabled || endpoint == null) return null
        return awaitApart(allowanceMillis) { weather.cloudCover(endpoint, latitude, longitude) }
            ?: held(weather, latitude, longitude)
    }
}
