package sh.arek.gloaming.domain

import java.util.TimeZone
import sh.arek.gloaming.astronomy.ConstellationTonight
import sh.arek.gloaming.astronomy.PlanetTonight
import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.satellites.PassChannel
import sh.arek.gloaming.satellites.PassDescription
import sh.arek.gloaming.satellites.SatellitePass

/**
 * Everything up tonight, for the Sky tab: the complete list Tonight's
 * highlights are picked from.
 *
 * Tonight answers "what is worth going out for"; this answers "what is up
 * there", so nothing is cut. Three hundred passes is an ordinary night, which
 * is why they are grouped by the hour they are highest in rather than listed flat,
 * and why the ones already gone are folded away rather than leading.
 *
 * @property earlierPasses passes that have set, earliest first.
 * @property passHours the passes still to come or under way, each under the
 *   start of the local hour it is highest in, by when it is highest.
 * @property seasonal the patterns that rise and set, by when each is highest.
 * @property alwaysUp the patterns that never set from here, by name: the same
 *   every night, so the order of the night says nothing about them.
 * @property events tonight's events, comets and noctilucent prompt, by time.
 * @property filteredOut there are passes tonight, and the chosen channels (and
 *   "good passes only", when it is on) hide every one - a different thing to
 *   say from a night with none.
 * @property goodAhead the next [SHORT_PASSES] passes still to come or under
 *   way that are good, by rise, for Sky's short view. It ignores the chosen
 *   channels and "good passes only": the short view shows no chips, so it
 *   never hides anything without showing why.
 * @property passCount every pass tonight, the ones already set included,
 *   before any filter: the total the all-passes page starts from.
 */
data class SkyList(
    val earlierPasses: List<SatellitePass>,
    val passHours: List<Pair<Long, List<SatellitePass>>>,
    val planets: List<PlanetTonight>,
    val seasonal: List<ConstellationTonight>,
    val alwaysUp: List<ConstellationTonight>,
    val events: List<SkyEvent>,
    val filteredOut: Boolean,
    val goodAhead: List<SatellitePass>,
    val passCount: Int,
) {
    companion object {
        /** How many passes Sky's short view shows at most. */
        const val SHORT_PASSES = 5

        /**
         * @param goodOnly keep only passes [PassDescription.isGood] grades
         *   good, in the fold and the hours alike.
         */
        fun of(
            list: TonightList,
            nowMillis: Long,
            channels: Set<PassChannel>,
            goodOnly: Boolean = false,
            zone: TimeZone = TimeZone.getDefault(),
        ): SkyList {
            val shown = list.passes
                .filter { it.channel in channels && (!goodOnly || PassDescription.isGood(it)) }
                .sortedBy { it.risesAt }
            val (gone, ahead) = shown.partition { it.setsAt <= nowMillis }
            // Under the hour each is highest in, since that is the time its
            // row says; by rise, one rising at 18:58 would read "19:03" under
            // a heading of 18:00.
            val hours = ahead
                .sortedBy { it.peaksAt }
                .groupBy { startOfLocalHour(it.peaksAt, zone) }
                .toList()
                .sortedBy { it.first }

            // A snapshot from before the full list was kept has only the
            // shortlist; that is still better than an empty section.
            val patterns = list.everyConstellation.ifEmpty { list.constellations }

            return SkyList(
                earlierPasses = gone,
                passHours = hours,
                planets = list.planets.sortedBy { it.peakAt },
                seasonal = patterns.filterNot { it.isCircumpolar }.sortedBy { it.peakAt },
                alwaysUp = patterns.filter { it.isCircumpolar }.sortedBy { it.constellation.name },
                events = (list.events + list.comets + listOfNotNull(list.noctilucent)).sortedBy { it.at },
                filteredOut = shown.isEmpty() && list.passes.isNotEmpty(),
                goodAhead = list.passes
                    .filter { it.setsAt > nowMillis && PassDescription.isGood(it) }
                    .sortedBy { it.risesAt }
                    .take(SHORT_PASSES),
                passCount = list.passes.size,
            )
        }
    }
}

/**
 * The instant the hour [millis] falls in began, on the clock [zone] keeps.
 *
 * By the zone's offset rather than by rounding the instant, so a zone half an
 * hour off UTC gets its own hours and not Greenwich's. Done with `TimeZone`
 * because `java.time` needs core library desugaring below Android 8 and none
 * is configured: reaching for `ZoneId` here once crashed Tonight and Sky on
 * every Android 7 phone.
 */
internal fun startOfLocalHour(millis: Long, zone: TimeZone): Long {
    val offset = zone.getOffset(millis)
    return Math.floorDiv(millis + offset, LOCAL_HOUR_MILLIS) * LOCAL_HOUR_MILLIS - offset
}

private const val LOCAL_HOUR_MILLIS = 3_600_000L
