package sh.arek.gloaming.data

/**
 * A cloud source that sees every position through [place] first.
 *
 * So whoever calls - a poller holding the mirror's whole degree, or the screen
 * holding the precise position - the request, the cached reading and the
 * lookup that reads it back all use the same position. See
 * [BootAware.weatherFor], which is where the rule comes from.
 *
 * @param place the position to use instead, or null for one that may not be
 *   asked about at all, which reads as no reading.
 */
class PlacedWeather(
    private val inner: WeatherSource,
    private val place: (Double, Double) -> Pair<Double, Double>?,
) : WeatherSource {

    override suspend fun cloudCover(baseUrl: String, latitude: Double, longitude: Double): CloudCover? {
        val (keptLatitude, keptLongitude) = place(latitude, longitude) ?: return null
        return inner.cloudCover(baseUrl, keptLatitude, keptLongitude)
    }

    override fun heldAgeMillis(): Long? = inner.heldAgeMillis()

    override fun lastKnown(latitude: Double, longitude: Double): CloudCover? {
        val (keptLatitude, keptLongitude) = place(latitude, longitude) ?: return null
        return inner.lastKnown(keptLatitude, keptLongitude)
    }

    override fun forecast(latitude: Double, longitude: Double): List<HourlyCover> {
        val (keptLatitude, keptLongitude) = place(latitude, longitude) ?: return emptyList()
        return inner.forecast(keptLatitude, keptLongitude)
    }
}
