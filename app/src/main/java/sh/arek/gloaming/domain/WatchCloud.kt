package sh.arek.gloaming.domain

import sh.arek.gloaming.data.ManifestRepository
import sh.arek.gloaming.data.OpenMeteoWeather
import sh.arek.gloaming.data.SettingsStore
import sh.arek.gloaming.data.WeatherSource

/**
 * Keeps the cloud reading current while a live watch runs.
 *
 * [StormMode] ends a watch when the sky closes in, and judges that from the
 * last reading held. Nothing fetched one for it: a forecast is fetched when an
 * alert is being decided or the screen is open, and a watch is neither. So the
 * only reading a watch ever saw was the one from before it began, and once
 * that was three hours old it counted as none - which a running watch rides
 * out. Started under a clear sky, it ran to its cap under any cloud at all.
 *
 * One instance for the life of a watch, asked before each of its polls.
 *
 * **This adds no request beyond the one an hour the app already makes.** The
 * forecast source answers from its cache for an hour after a fetch that
 * worked, so most of what is asked here is answered without the network. That
 * cache does not remember a fetch that failed, though, and a watch polls every
 * two minutes; so the hour is counted here as well, from the last time this
 * asked at all, whatever came of it.
 *
 * @param settings the settings the poll itself reads, so the reading is taken
 *   at the position the poll will look it up under.
 */
class WatchCloud(
    private val manifests: ManifestRepository,
    private val weather: WeatherSource,
    private val settings: SettingsStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var askedAt: Long? = null

    /**
     * Asks for a fresh reading if one is due. Never fails: a forecast that
     * cannot be had leaves the reading as it was, and a watch that has lost
     * its forecast carries on.
     */
    suspend fun refresh() {
        val user = settings.read()
        // Cloud decides nothing for somebody who has switched the gate off, so
        // their position is not sent anywhere to ask about it.
        if (!user.cloudGateEnabled) return
        val latitude = user.latitude ?: return
        val longitude = user.longitude ?: return

        val at = now()
        val last = askedAt
        if (last != null && at - last < OpenMeteoWeather.REFRESH_INTERVAL_MS) return
        askedAt = at

        // Apart from the watch's poll, and waited for no longer than a notice
        // waits for its forecast. The two share one bound (see
        // StormWatch.pollOnce), so a forecast waited for as long as it took
        // left the poll what remained; and what a late one brings is read
        // from the cache by the poll after this one just the same.
        awaitApart(GateForecast.ALLOWANCE_MILLIS) {
            val endpoint = manifests.refresh().endpoints[SkyPoller.ENDPOINT_WEATHER]
                ?: return@awaitApart null
            weather.cloudCover(endpoint, latitude, longitude)
        }
    }
}
