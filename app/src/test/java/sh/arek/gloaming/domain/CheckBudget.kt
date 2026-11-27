package sh.arek.gloaming.domain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import sh.arek.gloaming.data.CloudCover
import sh.arek.gloaming.data.HourlyCover
import sh.arek.gloaming.data.WeatherSource

/**
 * A check run the way `Refresh` runs one: under a budget that cancels it.
 *
 * For the case the budget is there for and a plain test never reaches - the
 * arithmetic in the middle of a check outlasting it. That arithmetic has no
 * suspension point, so it runs on to its end regardless; what the cancellation
 * changes is everything after it, where the next suspending call fails at
 * once instead of doing its work.
 *
 * On a real dispatcher and a real clock, because the timer has to fire on
 * another thread while this one is busy, which virtual time cannot do.
 */
class CheckBudget {

    @Volatile
    private var check: Job? = null

    /**
     * Called from the middle of the check's arithmetic: returns only once the
     * budget has run out, as a slow phone's sweep would.
     */
    fun outlast() {
        while (check?.isActive != false) Thread.sleep(1)
    }

    /** What [work] returned, or null if the cancellation ended it first. */
    fun <T> run(work: suspend () -> T): T? {
        var finished: T? = null
        runBlocking(Dispatchers.Default) {
            withTimeoutOrNull(BUDGET_MILLIS) {
                check = coroutineContext.job
                finished = work()
            }
        }
        return finished
    }

    private companion object {
        const val BUDGET_MILLIS = 50L
    }
}

/**
 * A forecast that takes [takesMillis] to arrive, in virtual time, as Open-Meteo
 * does on a bad night. [asked] counts the fetches started. [known] is the
 * reading already held, from the last three hours, if there is one.
 */
class SlowSky(
    private val takesMillis: Long,
    private val cover: CloudCover,
    private val known: CloudCover? = null,
) : WeatherSource {

    var asked = 0
        private set

    override suspend fun cloudCover(baseUrl: String, latitude: Double, longitude: Double): CloudCover {
        asked++
        kotlinx.coroutines.delay(takesMillis)
        return cover
    }

    override fun lastKnown(latitude: Double, longitude: Double): CloudCover? = known

    override fun forecast(latitude: Double, longitude: Double) = emptyList<HourlyCover>()
}

/**
 * A forecast that is fetched, as the real one is: by a suspending call, which
 * a cancelled coroutine cannot make. [asked] counts the fetches that ran.
 */
class FetchedSky(private val cover: CloudCover) : WeatherSource {

    @Volatile
    var asked = 0
        private set

    override suspend fun cloudCover(baseUrl: String, latitude: Double, longitude: Double): CloudCover =
        withContext(Dispatchers.Default) {
            asked++
            cover
        }

    override fun lastKnown(latitude: Double, longitude: Double): CloudCover? = null

    override fun forecast(latitude: Double, longitude: Double) = emptyList<HourlyCover>()
}
