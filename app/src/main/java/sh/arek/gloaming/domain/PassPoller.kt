package sh.arek.gloaming.domain

import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import sh.arek.gloaming.astronomy.Twilight
import sh.arek.gloaming.data.AlertState
import sh.arek.gloaming.data.AlertStateStore
import sh.arek.gloaming.data.ManifestRepository
import sh.arek.gloaming.data.SatelliteRepository
import sh.arek.gloaming.data.SettingsStore
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.data.WeatherSource
import sh.arek.gloaming.describe
import sh.arek.gloaming.runCatchingUnlessCancelled
import sh.arek.gloaming.satellites.PassChannel
import sh.arek.gloaming.satellites.PassDescription
import sh.arek.gloaming.satellites.PassFinder
import sh.arek.gloaming.satellites.SatellitePass
import sh.arek.gloaming.satellites.SatellitesDocument
import sh.arek.gloaming.satellites.TrainFinder

/** Posts the pass notification. Local, like everything else the app announces. */
interface PassNotifier {
    fun notifyPass(pass: SatellitePass, description: PassDescription)
}

/**
 * Asks for a pass to be followed live when it comes round.
 *
 * Separate from [PassNotifier] because it is a different promise: the notifier
 * has spoken by the time it returns, whereas this books something for later and
 * may be refused by the system when the moment arrives.
 */
fun interface PassFollower {
    fun follow(pass: SatellitePass)
}

/** Whether the sun is far enough down where the observer stands. */
fun interface DarknessAt {
    fun isDark(latitude: Double, longitude: Double, atMillis: Long): Boolean
}

/** What one pass check did, and when to come back. */
data class PassPollResult(
    val decision: PassPlanner.Decision,
    val nextWakeAtMillis: Long,
    val failure: String? = null,
)

/**
 * One wake's worth of satellite passes.
 *
 * The aurora poller's sibling, and deliberately only that: they share the gates
 * and the channel taxonomy and no machinery. Aurora asks an upstream what the
 * sky is doing now; this works out what the sky will do from elements it
 * already holds, which is a different problem with a different shape.
 *
 * Elements are freshened before a pass rather than on a cadence. There is no
 * point polling for something deterministic - but a pass predicted from a
 * two-hourly cron that landed badly is worth re-deriving, because reboosts and
 * debris avoidance move a pass by tens of seconds to minutes.
 *
 * Nothing here throws. A background wake that crashes is worse than one that
 * records a failure and comes back.
 */
class PassPoller(
    private val manifests: ManifestRepository,
    private val satellites: SatelliteRepository,
    private val weather: WeatherSource,
    private val settings: SettingsStore,
    private val state: AlertStateStore,
    private val notifier: PassNotifier,
    private val follower: PassFollower = PassFollower {},
    private val now: () -> Long = System::currentTimeMillis,
    private val darkness: DarknessAt = DarknessAt(Twilight::isDark),
    private val localMinuteOfDay: (Long) -> Int = ::deviceLocalMinuteOfDay,
    /**
     * What the bookmark's fingerprint is keyed with, read from wherever the
     * settings above come from. See [BookmarkFingerprint] for why it has to be.
     */
    private val bookmarkSalt: () -> String = { "" },
) {

    companion object {
        /**
         * How far ahead the first sweep looks.
         *
         * The same three hours `PassPlanner.FRESHEN_BEFORE_MILLIS` uses for "a
         * pass is close enough to be worth spending a fetch on", because it is
         * the same judgement: near enough to act on.
         */
        private val NEAR_HORIZON_MILLIS = PassPlanner.FRESHEN_BEFORE_MILLIS

        /**
         * How many times the near window the far one is: nine hours to three.
         * Swept at the same step, it costs about that many times as much.
         */
        private val FAR_TO_NEAR = (PassPlanner.HORIZON_MILLIS - NEAR_HORIZON_MILLIS) / NEAR_HORIZON_MILLIS

        /**
         * What the sweep may spend before it gives up its turn, counted from
         * the start of the check.
         *
         * The poll runs in a broadcast Android kills at sixty seconds, and the
         * kill takes the reschedule with it - no bookmark written, no alarm
         * armed, the provisional one left standing, and the next wake repeating
         * the work that was just killed. Twelve times in one night, measured.
         *
         * A timeout around the call cannot help: the sweep is a tight loop with
         * no suspension point for cancellation to land on, which is why the one
         * in `Refresh` never fired. This is the bound that actually holds.
         *
         * Fourteen seconds: the pass stage's sixteen in `Refresh`, less the two
         * the forecast is allowed after it ([GateForecast.ALLOWANCE_MILLIS]),
         * so that a sweep which uses all of its time still leaves the forecast
         * inside the stage.
         *
         * It has to cover the near three hours on a phone left idle, because
         * that is the sweep that finds a pass about to be announced and that
         * is the phone it is usually announced from. A whole horizon measured
         * 7.4 seconds on a woken Pixel 8a and over 45 in Doze; the near hours
         * are a quarter of it, so a little over eleven. Ten seconds, which
         * this was for a day, ran out on every wake of a night in Doze and
         * announced nothing. `RefreshBudgetTest` holds it above that cost.
         */
        const val SCAN_BUDGET_MILLIS = 14_000L

        /**
         * How soon to come back when this wake learned nothing.
         *
         * Covers both a sweep that ran out of time and a check that threw, and
         * they are the same case: the app does not know the sky is empty, it
         * knows it failed to find out. Both used to come back as
         * `Decision.Nothing` carrying the dormant interval - the answer for a
         * sky that really is empty - so one transient fault at dusk took six
         * hours of passes with it, silently.
         */
        private const val RETRY_AFTER_NO_ANSWER_MILLIS = 15 * 60_000L

        /** The longest notice the settings offer before a pass's peak. */
        private val LONGEST_LEAD_MILLIS = UserSettings.PASS_LEAD_CHOICES.max() * 60_000L

        /**
         * How far short of the near window's end the next check is asked for,
         * when the near hours were swept and held nothing worth choosing but
         * the far hours could not be swept in the time left.
         *
         * The near sweep is still an answer: nothing in the next three hours
         * will be announced. What it does not know is the pass that rises just
         * after them, so the next check has to come in time for that one. It
         * peaks after the window ends, so its alert falls due no earlier than
         * the window's end less the lead - sixty minutes at the longest the
         * settings offer. The check that finds it is also the one that
         * freshens the elements for it, being within
         * [PassPlanner.FRESHEN_BEFORE_MILLIS] of its rise, and the one that
         * asks for the alert's wake through [Delivery].
         *
         * The bookmark is an inexact alarm, and one may land as late as twice
         * the interval asked for ([Delivery.SLACK_DIVISOR]). So it asks for
         * half of what there is before that alert: (180 - 60) / 2 = 60
         * minutes after this check, which is 180 - 60 = 120 minutes before
         * the window's end. At the latest, 120 minutes after this check, it
         * lands on the alert itself, and a pass rising any later is later
         * still. Below the eighty minutes where the alarm's window stops
         * growing (see [Delivery]) the system's own slack is three quarters
         * of what was asked, so an hour, spread at most an eighth later by
         * `PollAlarm`, lands by about 118.
         *
         * In Doze that is a near sweep of eleven seconds or so every hour or
         * two, where it was fourteen seconds of sweep that finished nothing
         * every fifteen to thirty minutes.
         */
        val SEAM_MARGIN_MILLIS: Long =
            NEAR_HORIZON_MILLIS - (NEAR_HORIZON_MILLIS - LONGEST_LEAD_MILLIS) / Delivery.SLACK_DIVISOR
    }

    suspend fun poll(): PassPollResult {
        val at = now()
        return runCatchingUnlessCancelled { pollOnce(at) }.getOrElse {
            PassPollResult(
                decision = PassPlanner.Decision.Nothing,
                nextWakeAtMillis = at + RETRY_AFTER_NO_ANSWER_MILLIS,
                failure = it.describe(),
            )
        }
    }

    private suspend fun pollOnce(at: Long): PassPollResult {
        val user = settings.read()
        val latitude = user.latitude
        val longitude = user.longitude

        if (!user.alertsEnabled || !user.passAlertsEnabled || latitude == null || longitude == null) {
            return dormant(at)
        }

        val held = state.read()
        // The bookmark only holds while the settings it was worked out from
        // do. One made for another position, bar or lead - or made before
        // bookmarks carried a fingerprint at all - is passed over, and this
        // check works the answer out again.
        val inputs = BookmarkFingerprint.passes(user, bookmarkSalt())
        val due = held.nextPassCheckAt
        if (due != null && at < due && held.passCheckFingerprint == inputs) {
            return PassPollResult(PassPlanner.Decision.Resting, due)
        }

        val isDarkAt = { instant: Long -> darkness.isDark(latitude, longitude, instant) }
        val scan = predictions(
            at = at,
            latitude = latitude,
            longitude = longitude,
            isDarkAt = isDarkAt,
            bar = user.minimumPassElevationDegrees.toDouble(),
            user = user,
            held = held,
            deadline = at + SCAN_BUDGET_MILLIS,
        )

        // The near hours swept to the end with nothing in them worth choosing,
        // and no time for the rest: that is an answer for the near hours, and
        // the next check is asked for in time to sweep the ones after them.
        // See SEAM_MARGIN_MILLIS.
        val nearEnd = scan.nothingChosenBefore
        if (!scan.complete && nearEnd != null) {
            val back = nearEnd - SEAM_MARGIN_MILLIS
            state.update { current ->
                current.copy(nextPassCheckAt = back, passCheckFingerprint = inputs)
            }
            return PassPollResult(PassPlanner.Decision.Resting, back)
        }

        // A sweep that ran out of time says nothing, rather than saying what it
        // managed to see. Half a catalogue is not a quiet sky: announcing from
        // it could speak about a later pass while an earlier one sat unread,
        // and the channel's rate limit would then hold its tongue about the one
        // that mattered. Better to come back and look properly.
        if (!scan.complete) {
            return PassPollResult(
                decision = PassPlanner.Decision.Resting,
                nextWakeAtMillis = at + RETRY_AFTER_NO_ANSWER_MILLIS,
                failure = "the pass sweep ran out of time; nothing decided this wake",
            )
        }

        val upcoming = PassPlanner.visible(passes = scan.passes, isDarkAt = isDarkAt)

        val next = PassPlanner.chooseNext(upcoming, at, user, held)
        // The forecast is only worth a request once a pass is close enough to
        // speak about, which is the same reason the aurora poll leaves it
        // until last. Under a clock of its own, inside the time the sweep's
        // deadline leaves for it: see GateForecast.
        val closeEnough = next != null && at >= next.peaksAt - user.passAlertLeadMillis
        val cloud = if (closeEnough) {
            GateForecast.cloudCover(manifests, weather, user, latitude, longitude)
        } else {
            null
        }

        val decision = PassPlanner.decide(
            passes = upcoming,
            now = at,
            settings = user,
            state = held,
            localMinuteOfDay = localMinuteOfDay(at),
            cloud = cloud,
        )

        val announced = decision as? PassPlanner.Decision.Announce
        val channel = announced?.pass?.channel
        announced?.let { (pass) ->
            notifier.notifyPass(
                pass = pass,
                description = PassDescription.of(pass, observerIsDark = true),
            )
        }

        // Only the station, and only when the user has said so. The bright
        // catalogue cannot reach here at all - see PassPlanner.shouldFollow.
        val followed = announced?.pass
            ?.takeIf { channel != null && PassPlanner.shouldFollow(channel, user) }
            ?.also { runCatchingUnlessCancelled { follower.follow(it) } }

        val wake = PassPlanner.nextWake(decision, at, upcoming, user, held)
        // On the state as it stands now, not on the copy read before the
        // sweep: the aurora poll, the calendar check and the notification
        // buttons have all had seconds in which to write, and only the fields
        // below are this poller's to set. See AlertStateStore.update.
        state.update { current ->
            current.copy(
                lastPassPeakAt = announced?.pass?.peaksAt ?: current.lastPassPeakAt,
                lastPassCatalogue = announced?.pass?.catalogue ?: current.lastPassCatalogue,
                // Only the channel that spoke starts its clock again; the other
                // keeps whatever budget it had.
                lastIssAlertAt =
                    if (channel == PassChannel.Iss) at else current.lastIssAlertAt,
                lastBrightAlertAt =
                    if (channel == PassChannel.Bright) at else current.lastBrightAlertAt,
                lastTrainAlertAt =
                    if (channel == PassChannel.Trains) at else current.lastTrainAlertAt,
                nextPassCheckAt = wake,
                passCheckFingerprint = inputs,
                // Written as well as scheduled: an alarm does not survive a
                // reboot, and losing a follow the user has already acted on is
                // worst at exactly the moment it matters.
                followingCatalogue = followed?.catalogue ?: current.followingCatalogue,
                followingPeakAt = followed?.peaksAt ?: current.followingPeakAt,
                followingRisesAt = followed?.risesAt ?: current.followingRisesAt,
            )
        }
        return PassPollResult(decision, wake)
    }

    /**
     * What one sweep of the catalogue found, and whether it got to the end.
     *
     * Incomplete is not an error and not an empty sky. It means the answer is
     * not known yet, which is a different thing from knowing there is nothing -
     * and the caller has to keep them apart, because one of them is a reason to
     * sleep for six hours.
     *
     * @param nothingChosenBefore set on an incomplete scan whose near hours
     *   were swept to the end and held nothing the planner would choose: the
     *   end of those hours, before which nothing will be announced. Null on
     *   every other scan.
     * @param tookMillis on a complete scan, how long the sweep took, by the
     *   clock readings it took anyway: what the next sweep of the same kind
     *   can be expected to cost.
     * @param endedAt on a complete scan, the last of those readings.
     */
    private data class Scan(
        val passes: List<SatellitePass>,
        val complete: Boolean,
        val nothingChosenBefore: Long? = null,
        val tookMillis: Long = 0L,
        val endedAt: Long = 0L,
    )

    /**
     * The passes ahead, from elements freshened only when one is close.
     *
     * The held copy answers "how soon is the next pass", which is what decides
     * whether a fetch is worth making at all - so a dormant device with nothing
     * coming makes no request. The prediction is redone only if the fetch
     * actually brought back something different.
     *
     * Elements that are missing, that cannot be read, or that are older than
     * [PassPlanner.STALE_AFTER_MILLIS] are fetched whatever is coming, so
     * that fetch is started at once, apart from the check ([startApart]).
     * With none held there is nothing to sweep without it, and it is waited
     * for as long as the sweep has. With old ones held it is not waited for
     * at all: they are swept with the whole of the sweep's time, which on an
     * idle phone the near hours need nearly all of, and the answer is
     * collected afterwards. A phone holds elements a day old for as long as
     * the list goes without being republished, which has been days, so this
     * is the ordinary path for days at a time and must cost the sweep
     * nothing.
     *
     * Whether elements young enough to keep want freshening depends on how
     * soon the next pass is, which only the sweep can say. Either way the
     * fresh ones are swept a second time only if a second sweep, going by
     * what the first took, fits in what is left before [deadline].
     *
     * When it does not - a phone in Doze at the alert wake, where one near
     * sweep is eleven of the fourteen seconds - the pass is decided from the
     * elements that found it, as it was before elements were freshened at
     * all, and the fresh ones wait in the cache for the next check. Swept
     * again regardless, the second sweep ran out of time, the check decided
     * nothing, and the retry fifteen minutes on came after the pass had
     * peaked: an alert from elements an hour or two older is better than
     * none. A second sweep that is started and cut off all the same falls
     * back to the first, for the same reason.
     */
    private suspend fun predictions(
        at: Long,
        latitude: Double,
        longitude: Double,
        isDarkAt: (Long) -> Boolean,
        bar: Double,
        user: UserSettings,
        held: AlertState,
        deadline: Long,
    ): Scan {
        val sweep = { elements: SatellitesDocument ->
            staged(elements, latitude, longitude, at, bar, isDarkAt, user, held, deadline)
        }
        val age = satellites.cachedAgeMillis()
        val document = satellites.cached()
        val refresh: suspend () -> SatellitesDocument? = { satellites.refresh(manifests.refresh()) }
        // Wanted whatever is coming. A file that will not parse is elements
        // not held, however new its date: one cut short as it was written is
        // fresh by its date and empty to read.
        val early = if (document == null || PassPlanner.shouldFreshen(age, millisToNextPass = null)) {
            startApart(refresh)
        } else {
            null
        }

        if (document == null) {
            val fetched = early?.awaitWithin((deadline - now()).coerceAtLeast(0L))
            // A check cancelled while it waited stops here, before a sweep
            // nothing could then interrupt.
            coroutineContext.ensureActive()
            // With none to be had either, the check rests as it does on an
            // empty sky. It has not looked, and a failure would say so; but a
            // failure comes back in a quarter of an hour, and the phone this
            // happens to is one that cannot reach the elements at all - no
            // network yet, a firewall, a manifest that names none - for which
            // that is ninety-six wakes a day and nothing to show for them.
            return fetched?.let(sweep) ?: Scan(emptyList(), complete = true)
        }

        val fromHeld = sweep(document)
        if (!fromHeld.complete) return fromHeld

        val soonest = PassPlanner.next(PassPlanner.visible(fromHeld.passes, isDarkAt), at)
            ?.let { it.risesAt - at }

        if (early == null && !PassPlanner.shouldFreshen(age, soonest)) return fromHeld

        // With the check's budget already spent there is no time to wait for
        // a fetch, and the answer is the one a fetch that failed would get -
        // the held elements, which were good enough to find the pass with.
        if (!coroutineContext.isActive) return fromHeld

        // Waited for until the sweep's deadline and no longer, apart from the
        // check (see awaitApart), leaving the forecast its time after it. A
        // fetch ends with its stage, and one still under way when the stage
        // ran out took the check down with it, and the alert the sweep had
        // just found. Elements that come later land in the cache for the
        // next check.
        val fresh = (early ?: startApart(refresh)).awaitWithin((deadline - now()).coerceAtLeast(0L))
        if (fresh == null || fresh == document) return fromHeld

        // The same windows again, at about the cost of the first time.
        if (now() + fromHeld.tookMillis > deadline) return fromHeld
        val fromFresh = sweep(fresh)
        return if (fromFresh.complete) fromFresh else fromHeld
    }

    /**
     * The near hours first, and the rest only if the near hours settle nothing.
     *
     * The sweep costs time in proportion to the window: the whole horizon is
     * 175 objects at thirty second steps, which measures 7.4 seconds on a woken
     * Pixel 8a and over 45 in Doze, where the CPU is throttled. Most of that is
     * wasted most of the time, because the pass that matters is usually the next
     * one and it is usually soon.
     *
     * The condition for stopping early is the delicate part, and it is not "the
     * near window has a pass in it". A pass can be there and count for nothing -
     * invisible because it is daylight then, or on a channel still inside its
     * rate limit, both of which `chooseNext` weighs and discards. Stopping on
     * one of those would sleep straight past the real pass behind it. So the
     * test is whether the planner would actually *choose* something in the near
     * window; if it would, nothing further out can be sooner, and the rest of
     * the horizon cannot change the answer.
     *
     * When it would not, the far window is swept and added. The two are
     * adjacent rather than overlapping - `PassFinder` reports passes that
     * *begin* inside the window it is given, so a pass under way at the seam
     * belongs to the near sweep and is not counted twice.
     *
     * DORMANT_INTERVAL_MILLIS is six hours against a twelve hour horizon, and
     * that margin is what makes the whole scheme safe: the app only commits to
     * a long sleep having seen the full horizon, never the near window alone.
     *
     * The far window is three times the near one at the same step, so it
     * costs about three times what the near sweep just took, and it is not
     * started when that would not fit before [deadline]: on a phone in Doze
     * the near hours take about eleven seconds of the fourteen and the far
     * ones would take thirty-four, so starting them only spent the rest of
     * the budget on a sweep that could not finish. Skipped, or started and
     * cut off all the same, the scan is incomplete but carries the end of the
     * near window, before which it knows nothing will be chosen - an answer
     * the check turns into an early bookmark rather than throwing away. On a
     * woken phone the whole horizon fits and is swept as it always was.
     */
    private fun staged(
        document: SatellitesDocument,
        latitude: Double,
        longitude: Double,
        at: Long,
        bar: Double,
        isDarkAt: (Long) -> Boolean,
        user: UserSettings,
        held: AlertState,
        deadline: Long,
    ): Scan {
        val nearEnd = at + NEAR_HORIZON_MILLIS
        val near = predict(document, latitude, longitude, at, nearEnd, bar, deadline)
        if (!near.complete) return near

        val choosable = PassPlanner.chooseNext(
            PassPlanner.visible(near.passes, isDarkAt),
            at,
            user,
            held,
        )
        if (choosable != null) return near

        val nearOnly = Scan(near.passes, complete = false, nothingChosenBefore = nearEnd)
        if (near.endedAt + FAR_TO_NEAR * near.tookMillis > deadline) return nearOnly

        val far = predict(
            document, latitude, longitude, nearEnd, at + PassPlanner.HORIZON_MILLIS, bar, deadline,
        )
        if (!far.complete) return nearOnly
        return Scan(
            near.passes + far.passes,
            complete = true,
            tookMillis = near.tookMillis + far.tookMillis,
            endedAt = far.endedAt,
        )
    }

    /**
     * Every pass in the horizon, single objects and trains alike.
     *
     * The two ends of a train are dropped from the ordinary sweep. Their
     * elements are published so the train can be worked out, but they are also
     * two Starlinks, and without this the same launch would be announced twice
     * over - once as a train and once as an unremarkable bright satellite a few
     * minutes later.
     */
    private fun predict(
        document: SatellitesDocument,
        latitude: Double,
        longitude: Double,
        from: Long,
        until: Long,
        bar: Double,
        deadline: Long,
    ): Scan {
        val ends = document.trains.flatMap { listOf(it.lead, it.tail) }.toSet()
        val found = mutableListOf<SatellitePass>()

        // Checked between objects rather than inside the sweep of one, which
        // keeps PassFinder free of a clock it has no business knowing about.
        // One object is a fraction of a second even throttled, so the grain is
        // fine enough to stop well short of the sixty a broadcast gets. The
        // same readings time the sweep, first to last.
        var first: Long? = null
        for (satellite in document.satellites) {
            val reading = now()
            if (first == null) first = reading
            if (reading >= deadline) return Scan(found, complete = false)
            if (satellite.catalogue in ends) continue
            found += PassFinder.passes(satellite, latitude, longitude, from, until, bar)
        }

        val last = now()
        if (last >= deadline) return Scan(found, complete = false)
        return Scan(
            found + TrainFinder.passes(document, latitude, longitude, from, until, bar),
            complete = true,
            tookMillis = last - (first ?: last),
            endedAt = last,
        )
    }

    private fun dormant(at: Long) = PassPollResult(
        decision = PassPlanner.Decision.Nothing,
        nextWakeAtMillis = at + PassPlanner.DORMANT_INTERVAL_MILLIS,
    )
}
