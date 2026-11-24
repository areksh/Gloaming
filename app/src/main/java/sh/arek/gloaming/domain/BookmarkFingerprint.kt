package sh.arek.gloaming.domain

import java.security.MessageDigest
import sh.arek.gloaming.data.UserSettings

/**
 * What a poller's bookmark was worked out from, in a form that can be compared
 * and not read.
 *
 * The pass and calendar pollers each leave a bookmark - "nothing to do before
 * this moment" - so that the aurora poll's wakes do not drag hours of orbital
 * arithmetic along with them. A bookmark is an answer to a question, and the
 * question includes where the observer is and what they have asked to be told:
 * move, star tonight's eclipse, lower the elevation bar or ask for more notice,
 * and the moment worked out before is the answer to something else. Kept
 * regardless, it held the poller back for up to twelve hours after the change.
 *
 * So each bookmark is stored with one of these, and a poller ignores a bookmark
 * whose fingerprint is not the one its settings give now. Comparing rather than
 * clearing on save, because settings are written by more routes than the
 * screen: the background location refresh stores a new position, and the
 * before-unlock mirror is rewritten beside it.
 *
 * **Every setting the poller reads goes in, and nothing else.** One left out is
 * the old defect again for that setting; one too many only costs a check that
 * finds nothing new. `BookmarkFingerprintTest` names every field of
 * [UserSettings] as read or not read by each poller, and fails when a field is
 * added that it has not been told about.
 *
 * **It must not give the position away.** Alert state lives in device-encrypted
 * storage, readable before first unlock, and the precise position never does
 * (see [sh.arek.gloaming.data.BootAware]). A bare hash of a position is not a
 * secret: there are only so many places on Earth to a hundredth of a degree,
 * and trying them all takes seconds. So the hash is keyed with [salt], a random
 * value kept wherever the settings the poller reads are kept - beside the
 * precise position while that is credential-encrypted, and beside the mirror
 * when before-unlock alerting has put a position in the weaker store already.
 * Without the salt the fingerprint says nothing about what went into it.
 */
object BookmarkFingerprint {

    /**
     * How finely the position counts, in fingerprints per degree: about a
     * kilometre, the same step the screen keys its own work on.
     *
     * A detected position wanders a few hundred metres from one fix to the
     * next. Counted exactly, every background refresh would throw both
     * bookmarks away and cost twenty seconds of arithmetic, for passes and rise
     * times that move by seconds over that distance.
     */
    private const val STEPS_PER_DEGREE = 100.0

    /** Enough of the digest to make a chance match a non-event, and no more to store. */
    private const val KEPT_BYTES = 16

    /** Everything `PassPoller` and `PassPlanner` read from the settings. */
    fun passes(user: UserSettings, salt: String): String = digest(
        salt,
        "passes",
        user.alertsEnabled,
        user.passAlertsEnabled,
        step(user.latitude),
        step(user.longitude),
        user.minimumPassElevationDegrees,
        user.passAlertLeadMinutes,
        user.issPassAlertIntervalMinutes,
        user.brightPassAlertIntervalMinutes,
        user.trainPassAlertIntervalMinutes,
        user.quietHours?.startMinute,
        user.quietHours?.endMinute,
        user.cloudGateEnabled,
        user.cloudTolerance,
        user.followStationPassesAutomatically,
    )

    /**
     * Everything `EventPoller`, `EventPlanner`, the comet finder and the
     * calendar sync read from the settings.
     */
    fun events(user: UserSettings, salt: String): String = digest(
        salt,
        "events",
        user.alertsEnabled,
        user.eventAlertsEnabled,
        step(user.latitude),
        step(user.longitude),
        user.hiddenEventKinds.sorted(),
        user.notifyAboutEveryEvent,
        user.starredEvents.sorted(),
        user.eventHeadsUpDays,
        user.eventAlertLeadMinutes,
        user.quietHours?.startMinute,
        user.quietHours?.endMinute,
        user.cloudGateEnabled,
        user.cloudTolerance,
        user.cometMagnitudeThreshold,
        user.minimumCometAltitudeDegrees,
        user.cometObservationStaleDays,
        user.cometMoonTolerance,
        user.calendarSync.name,
    )

    private fun step(degrees: Double?): Long? = degrees?.let { Math.round(it * STEPS_PER_DEGREE) }

    /**
     * The values in order, each on a line of its own so that no two different
     * lists can run together into the same text.
     */
    private fun digest(salt: String, kind: String, vararg values: Any?): String {
        val text = (listOf(salt, kind) + values.map { it.toString() }).joinToString("\n")
        return MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .take(KEPT_BYTES)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }
}
