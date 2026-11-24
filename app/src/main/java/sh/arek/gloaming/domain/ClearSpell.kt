package sh.arek.gloaming.domain

import kotlinx.serialization.Serializable
import sh.arek.gloaming.data.HourlyCover

/**
 * A stretch of tonight's darkness the forecast puts under the cloud tolerance.
 *
 * The number the app already had - "80% cloud" - is the wrong summary of a
 * night that is overcast until midnight and then clear for three hours, and it
 * is the second of those that decides whether anybody puts a coat on. This is
 * the same question the cloud gate asks, asked of the hours ahead instead of
 * the hour now.
 *
 * Everything here is arithmetic over a list. No clock, no network, no Android:
 * the hours arrive from the forecast that was fetched anyway.
 */
@Serializable
data class ClearSpell(
    /** When it starts, never earlier than now or the start of the darkness. */
    val from: Long,
    /**
     * When it ends, never later than the end of the darkness. Where the
     * forecast stops first, this is where it stops: see [openEnded].
     */
    val until: Long,
    /** Whether it has already begun, which changes what there is to say about it. */
    val underway: Boolean,
    /** Whether it covers the whole of tonight's darkness that is still to come. */
    val allNight: Boolean,
    /**
     * Whether the forecast stops while it is still clear, before the darkness
     * ends. [until] is then the end of what is known rather than the cloud
     * coming back, and is not to be said as when it clouds over: the forecast
     * runs two days from midnight GMT, so for tomorrow night it stops at
     * midnight. False in a spell saved before it was kept.
     */
    val openEnded: Boolean = false,
) {
    companion object {

        /** An hourly reading describes the hour that begins at its timestamp. */
        private const val HOUR_MILLIS: Long = 60 * 60 * 1000L

        /**
         * The first spell worth waiting for, or null if there is none.
         *
         * The first rather than the longest. Somebody reading this is deciding
         * whether to stay up, and the next gap is what that decision turns on -
         * a longer one at four in the morning is a different question and
         * usually a rhetorical one.
         *
         * @param hourly cover per hour, judged on [HourlyCover.effective], in any
         *   order, gaps allowed.
         * @param tolerance the user's own cloud tolerance, as a percentage.
         * @param darkFrom start of tonight's darkness.
         * @param darkUntil end of it.
         * @param nowMillis so a spell half behind you is reported from here.
         */
        fun first(
            hourly: List<HourlyCover>,
            tolerance: Int,
            darkFrom: Long,
            darkUntil: Long,
            nowMillis: Long,
        ): ClearSpell? = runs(hourly, tolerance, darkFrom, darkUntil, nowMillis).firstOrNull()

        /**
         * Every spell in the rest of tonight's darkness, in time order.
         *
         * The headline turns on the first; the timeline marks them all, so a
         * second gap at three in the morning is on the screen rather than
         * left for somebody to find by staying up.
         */
        fun all(
            hourly: List<HourlyCover>,
            tolerance: Int,
            darkFrom: Long,
            darkUntil: Long,
            nowMillis: Long,
        ): List<ClearSpell> = runs(hourly, tolerance, darkFrom, darkUntil, nowMillis).toList()

        /** Lazily, so [first] stops at the first run as it always has. */
        private fun runs(
            hourly: List<HourlyCover>,
            tolerance: Int,
            darkFrom: Long,
            darkUntil: Long,
            nowMillis: Long,
        ): Sequence<ClearSpell> = sequence {
            val windowFrom = maxOf(darkFrom, nowMillis)
            if (windowFrom >= darkUntil) return@sequence

            // Sorted rather than assumed sorted. These come out of a cache file
            // that may have been written hours ago by a different version, and
            // an out-of-order array would produce a spell running backwards
            // rather than an obvious failure.
            val ordered = hourly.sortedBy { it.atMillis }
            val forecastEnd = ordered.lastOrNull()?.let { it.atMillis + HOUR_MILLIS }

            var runFrom: Long? = null
            var runUntil = 0L

            for (entry in ordered) {
                val entryUntil = entry.atMillis + HOUR_MILLIS
                val clear = entry.effective <= tolerance &&
                    entry.atMillis < darkUntil &&
                    entryUntil > windowFrom

                // A missing hour breaks the run rather than joining what is
                // either side of it: calling 20:00 and 22:00 one continuous
                // spell would be inventing 21:00.
                val continues = clear && runFrom != null && entry.atMillis == runUntil
                if (continues) {
                    runUntil = entryUntil
                    continue
                }

                // A run that is open and not continued has ended. Yielded
                // before a new run starts, or the clear hour after a gap would
                // silently replace the run the gap just ended.
                runFrom?.let { yield(spell(it, runUntil, windowFrom, darkUntil, forecastEnd)) }
                runFrom = null
                if (clear) {
                    runFrom = entry.atMillis
                    runUntil = entryUntil
                }
            }

            runFrom?.let { yield(spell(it, runUntil, windowFrom, darkUntil, forecastEnd)) }
        }

        private fun spell(
            from: Long,
            until: Long,
            windowFrom: Long,
            darkUntil: Long,
            forecastEnd: Long?,
        ): ClearSpell {
            val start = maxOf(from, windowFrom)
            val end = minOf(until, darkUntil)
            return ClearSpell(
                from = start,
                until = end,
                underway = start <= windowFrom,
                allNight = start <= windowFrom && end >= darkUntil,
                openEnded = until == forecastEnd && until < darkUntil,
            )
        }
    }
}
