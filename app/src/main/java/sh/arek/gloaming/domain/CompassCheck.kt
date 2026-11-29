package sh.arek.gloaming.domain

import kotlin.math.abs
import sh.arek.gloaming.astronomy.AltAz

/** How far the platform vouches for the compass, weakest first. */
enum class CompassAccuracy {
    Unreliable,
    Low,
    Medium,
    High;

    companion object {
        /**
         * Maps the platform's sensor status: 0 unreliable, 1 low, 2 medium,
         * 3 high (the `SENSOR_STATUS_*` constants, named here so this stays
         * free of Android). Anything else reads as [Unreliable]: it offers a
         * check, and lets Line up correct by more than
         * [CompassCheck.MAX_OFFSET_DEGREES], which a compass the platform will
         * not vouch for may need.
         */
        fun fromSensorStatus(status: Int): CompassAccuracy = when (status) {
            1 -> Low
            2 -> Medium
            3 -> High
            else -> Unreliable
        }
    }
}

/**
 * The rules for checking the compass against the moon.
 *
 * The moon is the one target the user can point at with certainty and whose
 * true bearing the app already knows, so lining the phone up on it shows how
 * far the compass reads from true.
 */
object CompassCheck {
    const val OFFER_EVERY_MILLIS = 7 * 24 * 60 * 60 * 1000L

    /**
     * The largest change one check may make while the platform vouches for
     * the compass ([CompassAccuracy.Medium] or better), unless the change
     * leaves the correction within this of none; more than that from a
     * compass it calls sound is a phone not on the moon, not a compass error.
     * A compass it calls [CompassAccuracy.Unreliable] or [CompassAccuracy.Low]
     * can be out by anything, and is corrected however far.
     */
    const val MAX_OFFSET_DEGREES = 30.0

    /** How far the phone's tilt may differ from the moon's altitude. */
    const val MAX_TILT_MISMATCH = 5.0

    /** Below this the moon is too near the horizon to be lined up with. */
    const val MIN_MOON_ALTITUDE = 5.0

    /**
     * Whether to offer the check: only when the compass is [CompassAccuracy.Unreliable]
     * or [CompassAccuracy.Low], and at most once per [OFFER_EVERY_MILLIS]
     * since [offeredAt] (null if never offered).
     */
    fun shouldOffer(accuracy: CompassAccuracy, offeredAt: Long?, now: Long): Boolean {
        if (accuracy != CompassAccuracy.Unreliable && accuracy != CompassAccuracy.Low) return false
        return offeredAt == null || now - offeredAt >= OFFER_EVERY_MILLIS
    }

    /**
     * What lining [pointing] up on the [moon] makes of the compass, given the
     * [accuracy] the platform claims for it.
     *
     * The correction is the moon's azimuth minus the pointing azimuth, wrapped
     * to -180..180; a [LineUp.Corrected] offset is [currentOffset] plus that,
     * normalised to the same range. Refused when there is no reading, when the
     * moon is below [MIN_MOON_ALTITUDE] or at or above [Guide.ZENITH_DEGREES],
     * where a bearing means nothing, when the altitudes differ by more than
     * [MAX_TILT_MISMATCH] (the phone is not pointing at the moon), or when the
     * correction itself - the change this check would make - exceeds
     * [MAX_OFFSET_DEGREES] while the compass is at least
     * [CompassAccuracy.Medium] (or of unknown accuracy) and the new total
     * would too. That last escape is what undoes a large correction stored
     * while the compass was unsure, once it has recovered and reads true.
     */
    fun lineUp(pointing: AltAz?, moon: AltAz, currentOffset: Double, accuracy: CompassAccuracy?): LineUp {
        if (moon.altitude < MIN_MOON_ALTITUDE) return LineUp.MoonTooLow
        if (moon.altitude >= Guide.ZENITH_DEGREES) return LineUp.MoonTooHigh
        if (pointing == null) return LineUp.NoReading
        if (abs(pointing.altitude - moon.altitude) > MAX_TILT_MISMATCH) return LineUp.NotOnMoon
        val correction = signed180(moon.azimuth - pointing.azimuth)
        val total = signed180(currentOffset + correction)
        val unsure = accuracy == CompassAccuracy.Unreliable || accuracy == CompassAccuracy.Low
        val tooFar = abs(correction) > MAX_OFFSET_DEGREES && abs(total) > MAX_OFFSET_DEGREES
        if (!unsure && tooFar) return LineUp.TooFarOut(correction)
        return LineUp.Corrected(total, correction)
    }

    private fun signed180(degrees: Double): Double {
        val wrapped = wrap360(degrees)
        return if (wrapped > 180.0) wrapped - 360.0 else wrapped
    }
}

/** What one tap of Line up came to. */
sealed interface LineUp {
    /** The compass correction is now [offset]; it moved by [change], both in degrees. */
    data class Corrected(val offset: Double, val change: Double) : LineUp

    /** No compass reading to line up with yet. */
    data object NoReading : LineUp

    data object MoonTooLow : LineUp

    data object MoonTooHigh : LineUp

    /** The phone's tilt is not the moon's, so it is not on the moon. */
    data object NotOnMoon : LineUp

    /** A compass the platform calls sound would have moved by [change] degrees, more than [CompassCheck.MAX_OFFSET_DEGREES]. */
    data class TooFarOut(val change: Double) : LineUp
}
