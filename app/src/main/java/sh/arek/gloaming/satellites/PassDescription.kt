package sh.arek.gloaming.satellites

import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import sh.arek.gloaming.astronomy.Compass

/** How far up the sky a pass gets, in the terms someone outside would use. */
enum class Height(val label: String) {
    /** Near enough overhead to have to look up rather than out. */
    High("high"),
    Middling("midway up"),
    /** Down among the roofs and trees. */
    Low("low"),
}

/**
 * What the pass is worth, without ever claiming a magnitude.
 *
 * The two that are not about quality say why there is nothing to see, because
 * that is the useful thing to know about a pass that is happening anyway.
 */
enum class Prominence {
    /** High, close and in sunlight: as good as this object gets. */
    Striking,
    Good,
    /** Low, distant, or lit for only part of its crossing. */
    Modest,
    /** In the Earth's shadow throughout, so it reflects nothing. */
    InShadow,
    /** The sky where the observer stands is not dark enough. */
    TooLight,
}

/**
 * A train of Starlinks in words, given times already formatted for the locale.
 *
 * Not a [PassDescription], because the questions are different ones. For a
 * single satellite what matters is how high and how bright; for a train it is
 * when the first light appears and how long they keep coming, which is the
 * whole of what makes a train worth walking outside for. The height and the
 * direction are the same for every member, so saying them once would be saying
 * nothing about the train at all.
 *
 * "About", because [members] counts what went up on that launch and not what
 * will be visible: the faintest of them will be lost, and a sentence promising
 * a number nobody can count is the same mistake as promising a magnitude.
 */
fun describeTrain(
    members: Int,
    risesTowards: Compass,
    risesAt: String,
    lastClearAt: String,
): String =
    "A train of about $members Starlink satellites, rising ${risesTowards.label} at $risesAt, " +
        "the last clear by $lastClearAt."

/**
 * A pass in words rather than numbers.
 *
 * The app prints no magnitudes, deliberately. The open datasets are stale,
 * incomplete, or in two incompatible conventions that produce answers a
 * magnitude and a half apart, and an app that says "magnitude 2.5" and delivers
 * 4.5 half the time is worse than one that never claimed a number. CelesTrak's
 * `visual` group has already answered "is this worth telling someone about";
 * what is left is ranking within it, which these buckets do adequately.
 *
 * Everything used here is exact geometry: how high the pass gets, how close it
 * comes, and whether the sun is still on the satellite.
 *
 * **The phase angle is deliberately not used**, though the sourcing document
 * lists it. The propagator publishes a geodetic position rather than the state
 * vector it holds, so getting the sun-satellite-observer angle would mean
 * either inverting a conversion inside vendored code that is replaced wholesale
 * on upgrade, or carrying the satellite into astronomy-engine's frame. That is
 * a real failure mode added in order to separate "bright" from "very bright",
 * in a feature whose whole premise is not making that sort of claim.
 */
data class PassDescription(
    val prominence: Prominence,
    val height: Height,
    val risesTowards: Compass,
    val peaksTowards: Compass,
    val setsTowards: Compass,
    /**
     * True when the pass goes near enough the zenith that the bearing of its
     * highest point means nothing. See [PassDescription.OVERHEAD_DEGREES].
     */
    val overhead: Boolean,
    /** True when the satellite goes out part-way across the sky. */
    val goesIntoShadow: Boolean,
    /** True when it is dark on the way up and lights up before it sets. */
    val comesOutOfShadow: Boolean,
) {

    /** Where to look at the highest point, in one word. */
    val peaksLabel: String get() = if (overhead) "overhead" else peaksTowards.label

    /** One line, plain and honest about how much of a claim it is making. */
    val headline: String
        get() {
            // "High in the east" for something going over the observer's head
            // is not a smaller version of the right answer; it is the wrong
            // way to look. See [OVERHEAD_DEGREES].
            val where = if (overhead) {
                "passing overhead"
            } else {
                "${height.label} in the ${peaksTowards.label}"
            }
            val opening = when (prominence) {
                Prominence.Striking -> "Bright, $where."
                Prominence.Good -> "A good pass, $where."
                // Modest is also a high pass lit for only a little of its
                // crossing, and that one is not low: it is brief.
                Prominence.Modest ->
                    if (height == Height.Low) "Low and brief, probably faint."
                    else "Brief, probably faint, $where."
                Prominence.InShadow ->
                    "It stays in the Earth's shadow throughout, so there will be nothing to see."
                Prominence.TooLight -> "The sky will still be too light to see it."
            }
            return when {
                goesIntoShadow && prominence.isVisible ->
                    "$opening It goes into the Earth's shadow part-way across."
                comesOutOfShadow && prominence.isVisible ->
                    "$opening It is in shadow at first and lights up part-way across."
                else -> opening
            }
        }

    companion object {

        /** At or above this, a pass is worth looking straight up for. */
        const val HIGH_DEGREES: Double = 50.0

        /** Below this it is behind whatever the observer has on their horizon. */
        const val LOW_DEGREES: Double = 25.0

        /**
         * At or above this, the pass is described as overhead and given no
         * bearing at all.
         *
         * Two reasons, and either alone would be enough.
         *
         * The bearing is not stable. Azimuth is ill-conditioned near the
         * zenith: the whole compass converges there, so a fraction of a second
         * of timing moves the azimuth of the highest point by degrees while
         * every other number in the pass holds. Observed on two phones on
         * 2026-09-22, the same 89.2 degree pass re-evaluated six times before
         * it was announced put its peak between 97.3 and 102.1 degrees - across
         * a sector boundary, so the word would have changed with it - while the
         * rise and set azimuths of those same evaluations agreed to five
         * decimal places.
         *
         * And it is not useful. Ten degrees off the zenith is within the arc a
         * person sweeps looking up; there is no "east" about it, and sending
         * somebody to face east is worse than sending them nowhere, because
         * they will look out rather than up. The rise and set bearings still
         * say where to stand and are still given.
         */
        const val OVERHEAD_DEGREES: Double = 80.0

        /**
         * Range at the highest point, beyond which even an overhead pass is
         * small and slow.
         *
         * Separates a low-orbit object at a few hundred kilometres from
         * something in a much higher orbit that happens to be overhead.
         */
        const val CLOSE_KM: Double = 700.0

        /**
         * Whether [pass] is graded [Prominence.Striking] or [Prominence.Good]
         * for someone already in the dark: the same call the planner makes, so
         * Sky and the notifications never disagree about which passes are good.
         */
        fun isGood(pass: SatellitePass): Boolean =
            of(pass, observerIsDark = true).prominence.let { it == Prominence.Striking || it == Prominence.Good }

        /**
         * @param observerIsDark whether the sun is far enough below the horizon
         *   where the observer stands, from
         *   [sh.arek.gloaming.astronomy.Twilight]. Passed in rather than
         *   computed here so this stays free of clocks and ephemerides.
         */
        fun of(pass: SatellitePass, observerIsDark: Boolean): PassDescription {
            val everSunlit = pass.sunlitAtPeak ||
                pass.entersShadowAt != null ||
                pass.leavesShadowAt != null

            val height = when {
                pass.peakElevation >= HIGH_DEGREES -> Height.High
                pass.peakElevation >= LOW_DEGREES -> Height.Middling
                else -> Height.Low
            }

            val prominence = when {
                !observerIsDark -> Prominence.TooLight
                !everSunlit -> Prominence.InShadow
                // Dark at the peak, so judged as if it peaked where it was
                // last lit - and never striking, being out by the time it is
                // closest. A pass bright to 70 degrees that went out seconds
                // before its peak is a good one, and one lit only low down a
                // glimpse, however high it then went in the shadow.
                !pass.sunlitAtPeak -> if (isLitEnough(pass)) Prominence.Good else Prominence.Modest
                height == Height.High && pass.rangeAtPeakKm <= CLOSE_KM -> Prominence.Striking
                height != Height.Low -> Prominence.Good
                else -> Prominence.Modest
            }

            return PassDescription(
                overhead = pass.peakElevation >= OVERHEAD_DEGREES,
                prominence = prominence,
                height = height,
                risesTowards = Compass.of(pass.riseAzimuth),
                peaksTowards = Compass.of(pass.peakAzimuth),
                setsTowards = Compass.of(pass.setAzimuth),
                goesIntoShadow = pass.entersShadowAt != null,
                comesOutOfShadow = pass.leavesShadowAt != null,
            )
        }

        /**
         * Whether enough of [pass] is in sunlight for it to be worth going out
         * for: lit at its highest, or dark there but lit up to at least
         * [LOW_DEGREES] - the height that makes a pass lit at its peak a good
         * one. See [litElevation].
         *
         * The one rule for it. The prominence, the outlook's sunlit gate, the
         * timeline's dimming and Sky all ask this, so a pass the notification
         * calls good is never one Tonight sets aside as in the shadow.
         */
        fun isLitEnough(pass: SatellitePass): Boolean =
            pass.sunlitAtPeak || litElevation(pass) >= LOW_DEGREES

        /**
         * The highest the pass is seen in sunlight, in degrees: its peak where
         * it is lit there, otherwise an estimate of its height where it goes
         * into the shadow on the way up, or comes out of it on the way down,
         * whichever is higher. Zero for a pass never lit.
         *
         * The pass carries when it went out but not how high it was then, so
         * the height is worked out from that time. The estimate assumes a
         * spherical earth of radius [EARTH_RADIUS_KM]; a circular orbit, at
         * the height the range and elevation at the peak put it, crossed at a
         * steady angular rate as seen from the earth's centre; and the pass
         * rising and setting at the geometric horizon, with no refraction. On
         * those terms the climb is mostly low down and its last part steep: a
         * pass peaking overhead is about 33 degrees up three quarters of the
         * way from rise to peak, one peaking at 50 about 29. Good to a degree
         * or two for a low orbit, which is every pass that has a shadow
         * crossing worth judging.
         */
        fun litElevation(pass: SatellitePass): Double {
            if (pass.sunlitAtPeak) return pass.peakElevation
            val climb = pass.peaksAt - pass.risesAt
            val descent = pass.setsAt - pass.peaksAt
            val up = pass.entersShadowAt
                ?.takeIf { climb > 0 }
                ?.let { elevationAt(pass, (it - pass.risesAt).toDouble() / climb) }
            val down = pass.leavesShadowAt
                ?.takeIf { descent > 0 }
                ?.let { elevationAt(pass, (pass.setsAt - it).toDouble() / descent) }
            return maxOf(up ?: 0.0, down ?: 0.0)
        }

        /**
         * The estimated elevation [fraction] of the way from the horizon to
         * the peak, by the model in [litElevation].
         */
        private fun elevationAt(pass: SatellitePass, fraction: Double): Double {
            val f = fraction.coerceIn(0.0, 1.0)
            val peak = Math.toRadians(pass.peakElevation)
            val range = pass.rangeAtPeakKm
            val radius = sqrt(EARTH_RADIUS_KM * EARTH_RADIUS_KM + range * range + 2 * EARTH_RADIUS_KM * range * sin(peak))
            // The angle at the earth's centre between observer and satellite
            // at the peak, the closest the ground track comes.
            val closest = atan2(range * cos(peak), EARTH_RADIUS_KM + range * sin(peak))
            val horizon = EARTH_RADIUS_KM / radius
            val reach = horizon / cos(closest)
            if (reach >= 1.0 || reach.isNaN()) return 0.0
            // Along the track from the peak, back towards where it rose.
            val along = acos(reach) * (1 - f)
            val apart = acos(cos(closest) * cos(along))
            return Math.toDegrees(atan2(cos(apart) - horizon, sin(apart))).coerceAtLeast(0.0)
        }

        /** The earth's mean radius, in kilometres. */
        private const val EARTH_RADIUS_KM: Double = 6371.0
    }
}

/** Whether there is anything for the observer to see at all. */
val Prominence.isVisible: Boolean
    get() = this == Prominence.Striking || this == Prominence.Good || this == Prominence.Modest
