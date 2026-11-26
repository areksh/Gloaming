package sh.arek.gloaming.satellites

import kotlin.math.abs

/**
 * Whether the space station reaches the sky above a given latitude.
 *
 * The prediction does not need this: [PassFinder] asks the propagator how high
 * an orbit gets over the observer, and a station pass over Tromso, three
 * degrees up at best, is simply never announced. What is missing without this is the
 * explanation. A user who is never told about the ISS cannot tell an app that
 * has decided there is nothing to see from an app that is broken, and the
 * second reading is the one people reach for.
 *
 * The station's orbit is inclined 51.6 degrees, so its ground track never goes
 * beyond that. Visibility runs a good deal further, because a satellite 400 km
 * up is above the horizon long before it is overhead. The geometry, on a
 * spherical earth of radius R = 6371 km with the station at height h: an
 * observer at latitude L beyond the inclination i is never nearer the ground
 * track than a central angle psi = L - i, reached when the track turns at its
 * northern (or southern) limit on the observer's own meridian, and the
 * elevation of a satellite seen across a central angle psi is
 *
 *     tan(elevation) = (cos psi - R / (R + h)) / sin psi
 *
 * At h = 420 km that gives a best pass of about 31 degrees from 57 north, 19
 * from 60, 14 from 62, 10 from 64, and the horizon itself at about 72. Over
 * any few days the track's turning point sweeps every longitude, so each
 * latitude gets close to its best pass. [PassFinder], on the real ellipsoid
 * with the full propagator, agrees to within half a degree of latitude.
 */
enum class IssCoverage {
    /** Passes happen here, and climb high. */
    Covered,

    /**
     * Past the ground track: passes still come and clear the bar, but none of
     * them climbs much past 30 degrees, and the further out the fewer there
     * are that clear it at all.
     */
    Marginal,

    /**
     * The station never climbs as high as the 10 degrees a pass has to clear
     * by default, and from about 72 degrees never rises at all.
     */
    None,

    ;

    companion object {

        /** The station's orbital inclination, degrees. Quoted to the user. */
        const val INCLINATION_DEGREES: Double = 51.6

        /** Where the best pass of the year falls to about 30 degrees. */
        const val MARGINAL_ABOVE_DEGREES: Double = 57.0

        /**
         * Where the best pass falls below [PassFinder.MINIMUM_PEAK_ELEVATION_DEGREES],
         * the default bar a pass has to clear to be announced. Somebody who
         * has lowered their bar to 5 degrees can still be told of a pass a
         * little beyond this line; the note says how high the station gets,
         * which stays true for them.
         *
         * The geometry above puts that at about 64.1 degrees for a 420 km
         * orbit, a little lower for a lower one. The propagator still finds a
         * pass of 10.8 degrees from 64 north and none at 10 from 64.5, so the
         * line is drawn at 64.5: the one mistake this must not make is telling
         * somebody the station never reaches them in a week it is announced.
         */
        const val NONE_ABOVE_DEGREES: Double = 64.5

        /**
         * Beyond this the station does not clear the horizon at all.
         *
         * The same geometry with the elevation at zero: the sub-point has to
         * come within acos(R / (R + h)) of the observer, 20.3 degrees for a
         * 420 km orbit, and the track reaches 51.6, so the horizon is at 71.9.
         * Rounded up to the degree, so that nobody the station does reach for
         * a moment is told it never rises.
         */
        const val NEVER_RISES_ABOVE_DEGREES: Double = 72.0

        /**
         * How well [latitude] is served, north or south.
         *
         * Both thresholds approximate a fuzzy edge, and both boundary values
         * land in [Marginal] - which is the hedge rather than a direction.
         * Standing exactly on either line, the honest answer is that passes
         * are possible and not dependable, and that is what Marginal says: at
         * the lower edge it declines to promise the high passes [Covered]
         * implies, and at the upper it declines to rule out the occasional one
         * [None] denies.
         */
        fun of(latitude: Double): IssCoverage = when {
            abs(latitude) > NONE_ABOVE_DEGREES -> None
            abs(latitude) >= MARGINAL_ABOVE_DEGREES -> Marginal
            else -> Covered
        }
    }
}
