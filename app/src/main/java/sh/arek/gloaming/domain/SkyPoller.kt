package sh.arek.gloaming.domain

import java.util.Calendar
import sh.arek.gloaming.astronomy.Compass
import sh.arek.gloaming.astronomy.Darkness
import sh.arek.gloaming.astronomy.Twilight
import sh.arek.gloaming.aurora.Likelihood
import sh.arek.gloaming.data.AlertState
import sh.arek.gloaming.data.AlertStateStore
import sh.arek.gloaming.data.CloudCover
import sh.arek.gloaming.data.Conditions
import sh.arek.gloaming.data.VerdictChannel
import sh.arek.gloaming.data.ManifestRepository
import sh.arek.gloaming.data.SettingsStore
import sh.arek.gloaming.data.SkyRepository
import sh.arek.gloaming.data.SkyStatus
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.data.WeatherSource
import sh.arek.gloaming.describe
import sh.arek.gloaming.runCatchingUnlessCancelled

/** Posts the user-facing notification. Local, always: nothing pushes to this app. */
interface AuroraNotifier {
    /**
     * @param likelihood how likely an aurora is here, and which reading said so
     *   - the notification attributes it, since AuroraWatch's terms require
     *   attribution and since "a UK magnetometer says this" carries more weight
     *   than a global model.
     * @param cloud the forecast over the observer, or null when it could not be
     *   reached - in which case the notification says cloud cover is unknown
     *   rather than implying a clear sky.
     */
    /**
     * @param threshold the bar in force at the moment of the alert, carried so
     *   the "was it worth it?" record says what the alert was judged against -
     *   the setting can be changed the next morning, and the record has to mean
     *   what it meant on the night.
     * @param clearUntil where the clear spell now under way ends, or null when
     *   the forecast holds none - the alert then says nothing about cloud.
     * @param towards which way to look: the observer's nearer pole.
     */
    fun notifyAurora(
        likelihood: Likelihood,
        status: SkyStatus,
        cloud: CloudCover?,
        threshold: Int? = null,
        clearUntil: Long? = null,
        towards: Compass,
    )
}

/** How dark it is where the observer stands, and when that next changes. */
fun interface DarknessCheck {
    fun at(latitude: Double, longitude: Double, atMillis: Long): Darkness
}

/** What one poll did, for logging and for the UI to show. */
sealed interface PollOutcome {
    data class Notified(val probability: Int) : PollOutcome
    data class Quiet(val probability: Int, val reason: AlertDecision.Result) : PollOutcome
    data object NoLocation : PollOutcome
    data object AlertsDisabled : PollOutcome
    data object NoGrid : PollOutcome

    /**
     * The server says it has no aurora map it stands behind, so nothing was
     * decided from the one held.
     *
     * The Worker publishes a status naming no map once NOAA has served the
     * same one for an hour (or it has failed to fetch one for that long). The
     * phone still holds the last map it was sent, and the status arrives
     * fresh, so nothing about the reading's age says anything is wrong: a map
     * frozen during a storm would otherwise alert for as long as it stayed
     * frozen. Only the status can say so, and this is the app listening.
     */
    data object MapWithdrawn : PollOutcome {
        /** For the trouble line on Tonight, which shows it as it stands. */
        const val SENTENCE: String = "The aurora map has stopped updating at its source, so no " +
            "reading is being taken from it and no aurora alert will be sent until it is back."
    }
    data class Failed(val reason: String) : PollOutcome

    /**
     * The only reading to be had arrived [ageMinutes] ago, past
     * [SkyPoller.READING_MAX_AGE_MILLIS], so nothing was decided on it. Null
     * minutes is a reading whose age could not be told at all.
     *
     * @property failure why no newer one was had, for the journal. Null where
     *   the fetch worked and the server had nothing newer, which is the
     *   publisher stalled and not this phone's connection.
     */
    data class TooOld(val ageMinutes: Long?, val failure: String? = null) : PollOutcome {
        /** For the trouble line on Tonight, which shows it as it stands. */
        fun sentence(): String {
            val age = ageMinutes ?: return "The aurora reading's age cannot be told and no newer one " +
                "has arrived, so it is not being used for alerts."
            val said = when {
                age < 60 -> "$age minute${if (age == 1L) "" else "s"}"
                age < 48 * 60 -> (age / 60).let { "$it hour${if (it == 1L) "" else "s"}" }
                else -> "${age / (24 * 60)} days"
            }
            return "The aurora reading is $said old and no newer one has arrived, " +
                "so it is not being used for alerts."
        }
    }
}

/**
 * What the poll did, and when to come back.
 *
 * The schedule comes out of the poll rather than being asked for separately
 * because the poll is what learned the things it depends on - and because the
 * next wake has to be armed even when the poll failed, from whatever is known.
 */
data class PollResult(
    val outcome: PollOutcome,
    val next: PollPlan,
    /** Whether storm mode should be running after this poll. */
    val storm: Boolean = false,
)

/**
 * One wake: fetch, look up, decide, and notify if warranted.
 *
 * Every step happens on the device. The server does not know where the user is,
 * so it could not make this decision even if it wanted to - which is the point.
 *
 * The gates run cheapest first. Threshold, darkness, hysteresis, quiet hours and
 * rate limiting all cost nothing, and between them they end most polls; only a
 * poll that has already decided to notify pays for a cloud forecast. That
 * ordering is why the darkness gate saves battery rather than merely improving
 * the decision.
 *
 * Nothing here throws. A background wake that crashes is worse than one that
 * records a failure and tries again later, and the failure is surfaced in the
 * UI rather than swallowed.
 */
class SkyPoller(
    private val manifests: ManifestRepository,
    private val sky: SkyRepository,
    private val weather: WeatherSource,
    private val settings: SettingsStore,
    private val state: AlertStateStore,
    private val notifier: AuroraNotifier,
    private val now: () -> Long = System::currentTimeMillis,
    private val darkness: DarknessCheck = DarknessCheck(Twilight::darkness),
    /** Minutes since local midnight, for quiet hours. The device's own zone. */
    private val localMinuteOfDay: (Long) -> Int = ::deviceLocalMinuteOfDay,
    /** Whether storm mode is running now, which decides which bar it has to clear. */
    private val stormRunning: () -> Boolean = { false },
    /**
     * A clock that only goes forward, in milliseconds from anywhere, for
     * counting how much of its share a poll has used. Not [now]: that is the
     * wall clock, which can be set while a poll runs.
     */
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000L },
) {

    /**
     * @param shareMillis how long the caller will wait for this poll, where
     *   it knows: the aurora stage's share of a check. An alert's forecast is
     *   then waited for until that is nearly up, and otherwise for
     *   [GateForecast.ALLOWANCE_MILLIS]. A length and not an instant, and
     *   counted down on a clock that only goes forward, so that the wait -
     *   which nothing can cut short - does not hang on the wall clock: it
     *   is what is left of the share, and at most the share.
     */
    suspend fun poll(shareMillis: Long? = null): PollResult {
        val began = elapsed()
        val user = settings.read()
        val previous = state.read()
        val at = now()
        // What is left of the share for an alert's forecast to be waited
        // for in, asked when the wait begins.
        val forecastAllowance = {
            shareMillis
                ?.let { share ->
                    val longest = (share - FORECAST_MARGIN_MILLIS).coerceAtLeast(GateForecast.ALLOWANCE_MILLIS)
                    (longest - (elapsed() - began)).coerceIn(GateForecast.ALLOWANCE_MILLIS, longest)
                }
                ?: GateForecast.ALLOWANCE_MILLIS
        }

        val attempt = runCatchingUnlessCancelled { pollOnce(user, previous, at, forecastAllowance) }
            .getOrElse { Attempt(PollOutcome.Failed(it.describe())) }

        record(attempt)
        return PollResult(
            outcome = attempt.outcome,
            next = nextPoll(user, at, attempt.status),
            // A reading too old to go by is evidence that nothing current is
            // coming in, unlike a poll that reached nothing at all, so a watch
            // started on it ends rather than running on a display long over.
            storm = attempt.outcome !is PollOutcome.TooOld &&
                attempt.outcome != PollOutcome.MapWithdrawn &&
                storm(user, at, attempt.probability),
        )
    }

    /** What one attempt produced, including what the schedule needs from it. */
    private class Attempt(
        val outcome: PollOutcome,
        val status: SkyStatus? = null,
        val probability: Int? = null,
        /** Which reading produced the probability, or null when none was taken. */
        val source: Likelihood.Source? = null,
        /** The sky as it was, where an alert went out about it. */
        val conditions: Conditions? = null,
        /** When the reading arrived on this device. See [sh.arek.gloaming.data.SkySnapshot.receivedAt]. */
        val readingAt: Long? = null,
    )

    private suspend fun pollOnce(
        user: UserSettings,
        previous: AlertState,
        at: Long,
        forecastAllowance: () -> Long,
    ): Attempt {
        if (!user.alertsEnabled) return Attempt(PollOutcome.AlertsDisabled)

        val latitude = user.latitude ?: return Attempt(PollOutcome.NoLocation)
        val longitude = user.longitude ?: return Attempt(PollOutcome.NoLocation)
        // The grid cell rather than the raw position, so a poll before unlock -
        // which only has the cell - produces exactly the same answer as one
        // after it.
        val cell = user.cell ?: return Attempt(PollOutcome.NoLocation)

        val manifest = manifests.refresh()
        val snapshot = sky.refresh(manifest)
        val receivedAt = snapshot.receivedAt
        // Before anything is decided, because everything after this treats the
        // reading as the sky now. A copy that cannot be dated, or that the
        // device clock says arrived in the future, is not one to wake anybody
        // on either. No status is handed on: the schedule should not keep the
        // storm cadence for a storm that may be long over.
        //
        // Against the clock as it reads now, after the fetch, and not against
        // [at]. [at] is when the poll began, and a reading that has just come
        // in arrived after that: measured from there every fresh reading had a
        // negative age, was taken for one from the future, and was set aside,
        // so that no poll that reached the network could ever alert.
        val age = receivedAt?.let { now() - it }
        if (age == null || age < 0 || age > READING_MAX_AGE_MILLIS) {
            val minutes = age?.takeIf { it >= 0 }?.let { it / 60_000L }
            return Attempt(PollOutcome.TooOld(minutes, snapshot.failure?.describe()), readingAt = receivedAt)
        }
        // A status that names no map, which the reading's age cannot see: the
        // status that says so arrives as fresh as any. After the age all the
        // same, since a status saying so that is itself hours old - held by a
        // phone that has been offline since - is only an old reading, and is
        // not the server saying anything now. No status is handed on, for the
        // reason above: a watch should not keep the storm cadence for a storm
        // nobody can vouch for.
        if (snapshot.status.ovalEtag == null) return Attempt(PollOutcome.MapWithdrawn)
        val status = snapshot.status
        val grid = snapshot.grid ?: return Attempt(PollOutcome.NoGrid, status)

        // One model, whichever source it came from: inside the UK a real
        // magnetometer reading can raise what the global grid says.
        val likelihood = Likelihood.evaluate(
            latitude = latitude,
            longitude = longitude,
            ovation = grid.probabilityAt(cell.latitude.toDouble(), cell.longitude.toDouble()),
            aurorawatch = status.aurorawatch,
        )
        val probability = likelihood.probability

        val decision = AlertDecision.evaluate(
            probability = probability,
            isDark = darkness.at(latitude, longitude, at) is Darkness.Now,
            localMinuteOfDay = localMinuteOfDay(at),
            settings = user,
            state = previous,
            now = at,
            // The user's own answer to how often this may interrupt them, the
            // same as quiet hours and for the same reason. It used to be a
            // constructor default nobody could reach.
            minimumIntervalMillis = user.auroraAlertIntervalMinutes.coerceAtLeast(1) * 60_000L,
        )
        if (decision != AlertDecision.Notify) {
            return Attempt(
                PollOutcome.Quiet(probability, decision), status, probability, likelihood.source,
                readingAt = receivedAt,
            )
        }

        // Only now, with everything free already satisfied, is a radio wake
        // worth paying for. Under a clock of its own, as for a pass or a
        // calendar notice: the stage's share ends a fetch under way, and a
        // forecast waited for in the ordinary way took the poll with it when
        // the share ran out - the alert decided on a moment before, unsent
        // and unrecorded. See GateForecast.
        //
        // Note that before first unlock the position here is the grid cell, a
        // whole degree, because that is all the device-protected mirror holds.
        // The forecast is correspondingly for the region rather than the
        // spot, which is the cost of the privacy choice the user made when
        // they enabled it.
        //
        // And for as long as this part of the check has, where that is known,
        // not for the two seconds a pass or a calendar notice gives it. There
        // every second comes out of arithmetic that cannot be hurried; here
        // the forecast is the last of a few small fetches, most of the
        // stage is usually still in hand, and an aurora alert sent under
        // full cloud because the forecast took three seconds is the alert
        // the gate exists to hold. Never less than the two seconds, so a
        // stage already spent costs what it costs everywhere else.
        val cloud = GateForecast.cloudCover(
            manifest.endpoints[ENDPOINT_WEATHER], weather, user, latitude, longitude, forecastAllowance(),
        )
        val gated = AlertDecision.cloudGate(cloud, user)
        if (gated != AlertDecision.Notify) {
            return Attempt(
                PollOutcome.Quiet(probability, gated), status, probability, likelihood.source,
                readingAt = receivedAt,
            )
        }

        notifier.notifyAurora(
            likelihood, status, cloud, user.threshold, clearUntil(user, latitude, longitude, at),
            towards = Compass.polewardOf(latitude),
        )
        return Attempt(
            PollOutcome.Notified(probability),
            status,
            probability,
            likelihood.source,
            // The same conditions the notification's actions carry, kept here
            // too so the Tonight card can ask about an alert that was swiped
            // away at two in the morning. Kp and Bz live nowhere else at all.
            Conditions(
                atMillis = now(),
                channel = VerdictChannel.Aurora,
                probability = probability,
                source = likelihood.source.name,
                kp = status.kp?.value,
                bz = status.solarWind?.bz,
                cloudTotal = cloud?.total,
                cloudLow = cloud?.low,
                cloudMid = cloud?.mid,
                cloudHigh = cloud?.high,
                threshold = user.threshold,
                subject = "Aurora",
            ),
            readingAt = receivedAt,
        )
    }

    /**
     * Where the clear spell the observer is in ends, from the held forecast.
     *
     * Only a spell already under way counts: the alert speaks of now, and a
     * clear patch that begins at three would make "while it stays clear until"
     * claim a clear sky that is not there yet. Read from the cache rather than
     * fetched, like the schedule's own look at the sky.
     */
    private fun clearUntil(user: UserSettings, latitude: Double, longitude: Double, at: Long): Long? {
        val dark = darkness.at(latitude, longitude, at) as? Darkness.Now ?: return null
        return ClearSpell.first(
            hourly = weather.forecast(latitude, longitude),
            tolerance = user.cloudTolerance,
            darkFrom = at,
            darkUntil = dark.endsAt ?: (at + PassPlanner.HORIZON_MILLIS),
            nowMillis = at,
        // Nor a spell the forecast merely stops in: where the forecast ends
        // is not where the clear sky does, and saying "until" of it would be a
        // claim nobody forecast.
        )?.takeIf { it.underway && !it.openEnded }?.until
    }

    /**
     * When to come back.
     *
     * Computed from whatever is known, including after a failure: darkness needs
     * no network, so even a poll that could reach nothing still sleeps through
     * the daylight rather than retrying at the storm rate all afternoon.
     *
     * Without a position there is nothing to compute, and the flat interval
     * stands in - which is also the only case where the user's own poll interval
     * is still used.
     */
    private fun nextPoll(user: UserSettings, at: Long, status: SkyStatus?): PollPlan {
        val latitude = user.latitude
        val longitude = user.longitude
        if (latitude == null || longitude == null) {
            return PollPlan(user.pollIntervalMinutes, PollingPolicy.Reason.QUIET)
        }

        return PollingPolicy.next(
            darkness = darkness.at(latitude, longitude, at),
            now = at,
            // Read from the cache rather than fetched: the schedule must not
            // cost the very radio wake it exists to save.
            cloud = weather.lastKnown(latitude, longitude),
            status = status,
        )
    }

    /**
     * Whether to watch minute by minute after this poll.
     *
     * A poll that never reached a reading leaves it alone rather than guessing:
     * false would end a display that is still going because the network
     * flickered, and true would start one on no evidence at all.
     */
    private fun storm(user: UserSettings, at: Long, probability: Int?): Boolean {
        val running = stormRunning()
        val latitude = user.latitude ?: return false
        val longitude = user.longitude ?: return false
        if (probability == null) return running

        return StormMode.shouldRun(
            running = running,
            probability = probability,
            darkness = darkness.at(latitude, longitude, at),
            cloud = weather.lastKnown(latitude, longitude),
            cloudMatters = user.cloudGateEnabled,
        )
    }

    /**
     * Persists what happened.
     *
     * Re-arming is evaluated on every poll that produced a reading, not only on
     * quiet ones, so activity falling away between wakes still clears the latch.
     *
     * Applied to the state as it stands when it is stored, not to the copy the
     * poll read when it began: the pass and calendar checks and the live
     * trackers write to the same state in between, and their fields must come
     * through this untouched. See [AlertStateStore.update].
     */
    private fun record(attempt: Attempt) {
        val outcome = attempt.outcome
        val timestamp = now()
        val threshold = settings.read().threshold
        val fromAuroraWatch = attempt.source == Likelihood.Source.AURORAWATCH

        fun next(previous: AlertState) = when (outcome) {
            is PollOutcome.Notified -> previous.copy(
                lastAlertAt = timestamp,
                lastAlertProbability = outcome.probability,
                armed = false,
                lastPollAt = timestamp,
                lastProbability = outcome.probability,
                lastReadingAt = attempt.readingAt,
                lastError = null,
                lastFromAuroraWatch = fromAuroraWatch,
                // Replaces whatever was there. The card asks about the last
                // alert, which is the one anybody can still remember - and an
                // unanswered question from a fortnight ago is not one worth
                // holding a screen for.
                pendingVerdict = attempt.conditions?.encode() ?: previous.pendingVerdict,
            )

            is PollOutcome.Quiet -> previous.copy(
                armed = previous.armed ||
                    AlertDecision.shouldReArm(outcome.probability, threshold),
                lastPollAt = timestamp,
                lastProbability = outcome.probability,
                lastReadingAt = attempt.readingAt,
                lastError = null,
                lastFromAuroraWatch = fromAuroraWatch,
            )

            is PollOutcome.Failed -> previous.copy(
                lastPollAt = timestamp,
                lastError = outcome.reason,
            )

            // The reading on the screen stays, at its real age where that is
            // known, so it is shown as old rather than as just checked. The
            // error is what puts the trouble line under it.
            //
            // Dated before the poll time moves on. State from before readings
            // were dated has only the poll to go by (readingAt falls back to
            // it), so advancing the poll and leaving the reading undated made
            // the old figure read as just taken - the thing this is here to
            // stop. A stamp from the future is no better than none.
            //
            // Only for such a state, though. The reading set aside here is
            // not the one on the screen: where that one is dated it keeps
            // its date, and is not given the date of a copy nothing was
            // taken from.
            is PollOutcome.TooOld -> previous.copy(
                lastReadingAt = previous.lastReadingAt
                    ?: attempt.readingAt?.takeIf { it <= timestamp }
                    ?: previous.readingAt,
                lastPollAt = timestamp,
                lastError = outcome.sentence(),
            )

            // As for a reading too old: what is on the screen stays, at the
            // age it has, with the reason under it.
            PollOutcome.MapWithdrawn -> previous.copy(
                lastReadingAt = previous.readingAt,
                lastPollAt = timestamp,
                lastError = PollOutcome.MapWithdrawn.SENTENCE,
            )

            else -> previous.copy(lastPollAt = timestamp, lastError = null)
        }

        state.update(::next)
    }

    companion object {
        /** The manifest key for the cloud forecast, which is never compiled in. */
        const val ENDPOINT_WEATHER = "weather"

        /**
         * What is left of the stage after the forecast's wait, for the alert
         * to be posted and recorded in. Neither suspends, so this is ample.
         */
        const val FORECAST_MARGIN_MILLIS = 500L

        /**
         * How old a reading may be and still be decided on.
         *
         * The status is republished every three to five minutes, so a copy
         * this old means several refreshes in a row have been missed: behind a
         * captive portal, with the CDN out of reach, or with the publisher
         * stalled. Anything younger is a missed fetch or two, and an aurora
         * lasts longer than that.
         */
        const val READING_MAX_AGE_MILLIS: Long = 30 * 60 * 1000L
    }
}

/**
 * Minutes since midnight in the device's own time zone.
 *
 * `Calendar` rather than `java.time`, which needs core library desugaring at
 * `minSdk 24` for the sake of one arithmetic.
 */
fun deviceLocalMinuteOfDay(atMillis: Long): Int {
    val calendar = Calendar.getInstance()
    calendar.timeInMillis = atMillis
    return calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
}
