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
        return awaitApart(ALLOWANCE_MILLIS) {
            val endpoint = manifests.refresh().endpoints[SkyPoller.ENDPOINT_WEATHER]
                ?: return@awaitApart null
            weather.cloudCover(endpoint, latitude, longitude)
        }
    }

    /**
     * The same reading under the same allowance, for a caller that already
     * holds the manifest and so knows where the forecast is: the aurora
     * poll, which has just fetched it. Nothing of the allowance is then
     * spent asking for the manifest again - which, on the day it is due and
     * will not come, would be all of it.
     *
     * @param endpoint where the forecast is published, or null where the
     *   manifest names nowhere, which is unknown like any other.
     */
    suspend fun cloudCover(
        endpoint: String?,
        weather: WeatherSource,
        user: UserSettings,
        latitude: Double,
        longitude: Double,
    ): CloudCover? {
        if (!user.cloudGateEnabled || endpoint == null) return null
        return awaitApart(ALLOWANCE_MILLIS) { weather.cloudCover(endpoint, latitude, longitude) }
    }
}
