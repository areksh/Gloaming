package sh.arek.gloaming.domain

import sh.arek.gloaming.astronomy.Noctilucent
import sh.arek.gloaming.astronomy.SkyCalendar
import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.comets.Comets
import sh.arek.gloaming.data.AlertStateStore
import sh.arek.gloaming.data.CometRepository
import sh.arek.gloaming.data.CloudCover
import sh.arek.gloaming.data.ManifestRepository
import sh.arek.gloaming.data.SettingsStore
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.data.WeatherSource
import sh.arek.gloaming.describe
import sh.arek.gloaming.runCatchingUnlessCancelled

/** Posts a calendar notification. Local, like everything else the app announces. */
interface EventNotifier {
    fun notifyEvent(event: SkyEvent, phase: EventPlanner.Phase)

    /**
     * The closing half of a story the app started.
     *
     * Having told somebody a comet was worth going out for, it owes them the
     * news that it no longer is - once, and then silence. Comets disappointing
     * is the normal case rather than the exception, and an app that only ever
     * announces arrivals quietly teaches people that its comets never amount to
     * anything.
     */
    fun notifyCometFaded(name: String)
}

/**
 * Where the calendar comes from.
 *
 * An interface only so tests can hand over a fixed list. There is nothing to
 * fetch: the real implementation is arithmetic over a vendored ephemeris.
 */
fun interface CalendarSource {
    /**
     * @param shouldStop asked between the calendar's contributors, so a poll
     *   with a deadline can end a build that would otherwise run past it. See
     *   [EventPoller.BUILD_BUDGET_MILLIS].
     */
    fun events(
        latitude: Double,
        longitude: Double,
        fromMillis: Long,
        shouldStop: () -> Boolean,
    ): List<SkyEvent>
}

/** What one calendar check did, and when to come back. */
data class EventPollResult(
    val decision: EventPlanner.Decision,
    val nextWakeAtMillis: Long,
    val failure: String? = null,
)

/**
 * One wake's worth of sky calendar.
 *
 * The third sibling, after [SkyPoller] and [PassPoller], and the least busy of
 * them by a long way: aurora asks an upstream what the sky is doing now, passes
 * work out the next twelve hours from held elements, and this works out a year
 * from arithmetic that was equally true a century ago. There is nothing to poll
 * for, only moments to keep.
 *
 * Recomputing a year costs about a quarter of a second, so it happens only when
 * the moment the last check asked for has actually arrived.
 *
 * Nothing here throws. A background wake that crashes is worse than one that
 * records a failure and comes back.
 */
class EventPoller(
    private val calendar: CalendarSource,
    /**
     * The published comets, refreshed on the calendar's own wake.
     *
     * Here rather than on a wake of its own because comets are calendar events
     * and the document changes far more slowly than this poller runs: elements
     * are republished weekly, magnitudes daily, and the dormant interval caps
     * this at twelve hours. Most refreshes will be a 304.
     */
    private val comets: CometRepository,
    private val manifests: ManifestRepository,
    private val weather: WeatherSource,
    private val settings: SettingsStore,
    private val state: AlertStateStore,
    private val notifier: EventNotifier,
    /**
     * Where starred events go, when the user has asked for that.
     *
     * Null where nothing can write to a calendar, which is the default and is
     * also what the two other pollers pass. Here rather than on a wake of its
     * own because this is the poller that already recomputes the year ahead:
     * a comet's dates move on every recompute, and the entry has to move with
     * them.
     */
    private val calendarWriter: CalendarWriter? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val localMinuteOfDay: (Long) -> Int = ::deviceLocalMinuteOfDay,
    /**
     * What the bookmark's fingerprint is keyed with, read from wherever the
     * settings above come from. See [BookmarkFingerprint] for why it has to be.
     */
    private val bookmarkSalt: () -> String = { "" },
) {

    suspend fun poll(): EventPollResult {
        val at = now()
        return runCatchingUnlessCancelled { pollOnce(at) }.getOrElse {
            EventPollResult(
                decision = EventPlanner.Decision.Nothing,
                nextWakeAtMillis = at + RETRY_AFTER_NO_ANSWER_MILLIS,
                failure = it.describe(),
            )
        }
    }

    private suspend fun pollOnce(at: Long): EventPollResult {
        val user = settings.read()
        val latitude = user.latitude
        val longitude = user.longitude

        if (!user.alertsEnabled || !user.eventAlertsEnabled || latitude == null || longitude == null) {
            return dormant(at)
        }

        val held = state.read()
        // The bookmark only holds while the settings it was worked out from
        // do. One made before an event was starred, a position moved or more
        // notice asked for - or made before bookmarks carried a fingerprint at
        // all - is passed over, and this check works the answer out again.
        val inputs = BookmarkFingerprint.events(user, bookmarkSalt())
        val due = held.nextEventCheckAt
        if (due != null && at < due && held.eventCheckFingerprint == inputs) {
            return EventPollResult(EventPlanner.Decision.Resting, due)
        }

        // Comets come from a published document rather than from arithmetic,
        // so they are worked out separately and merged in. Kept against the
        // comet that produced each, because saying one has faded means knowing
        // which comet an announcement was about.
        val published = runCatchingUnlessCancelled { comets.refresh(manifests.refresh()) }
            .getOrElse { comets.cached() }
        val byComet = Comets.byComet(published, latitude, longitude, user, at)

        // The forecast now, before the calendar is built rather than once
        // something is known to be due tonight. A year of calendar is twelve
        // seconds of arithmetic that no budget can interrupt, against the
        // fifteen this check is given; when it runs past them, everything
        // after it happens in a cancelled coroutine, where a fetch fails at
        // once. Fetched afterwards, the reading could not be had on exactly
        // those nights; "no forecast" announces, so the cloud gate was skipped
        // whenever the phone was slow. The reading is cached for an hour, so
        // asking on every check that gets this far is still at most one
        // request an hour. Nothing from here to the end of the check suspends,
        // so a build that overruns its budget still ends in a decision.
        val cloud = cloudCover(user, latitude, longitude)

        // Tonight's noctilucent prompt is merged in here rather than coming
        // from the calendar, because it is a condition rather than a dated
        // occasion: it holds most clear nights for three months, and ninety
        // identical entries would bury the things worth scrolling to.
        val buildBy = at + BUILD_BUDGET_MILLIS
        val events = calendar.events(latitude, longitude, at) { now() >= buildBy } +
            listOfNotNull(Noctilucent.event(latitude, longitude, at)) +
            byComet.values

        // What has been said, less anything said about a comet that has since
        // had its goodbye - which is this check's own goodbyes too, further
        // down. Let go before deciding, so a comet that is back in the
        // calendar is one this check can speak about.
        val known = held.copy(
            announcedEvents = EventPlanner.releaseComets(
                held.announcedEvents,
                followed = byComet.filterKeys { it in held.announcedComets }.values,
            ),
        )

        val decision = EventPlanner.decide(
            events = events,
            now = at,
            settings = user,
            state = known,
            localMinuteOfDay = localMinuteOfDay(at),
            cloud = cloud,
        )

        val announced = decision as? EventPlanner.Decision.Announce
        announced?.let { notifier.notifyEvent(it.event, it.phase) }

        val said = announced?.let { EventPlanner.key(it.event, it.phase) }
        val spokenAbout = announced
            ?.let { decision -> byComet.entries.firstOrNull { it.value === decision.event }?.key }

        sayGoodbyeToFadedComets(held, byComet)
        val wake = EventPlanner.nextWake(
            decision,
            events,
            at,
            user,
            known.copy(
                announcedEvents = EventPlanner.prune(known.announcedEvents + listOfNotNull(said), at),
            ),
            cloud,
        )

        // After the announcement rather than before it: the calendar is a
        // convenience and the notification is the thing the app is for, so a
        // provider that hangs must not be able to delay one.
        //
        // From the record as it stands now rather than as it was read before
        // the calendar was built, which is long enough ago for the screen to
        // have synced a star of its own in between.
        val recorded = state.read()
        val syncedBefore = recorded.syncedEvents
        val syncedTo = recorded.syncedDestination
        val syncedAfter = CalendarSyncer.sync(
            writer = calendarWriter,
            destination = user.calendarSync,
            starred = user.starredEvents,
            events = events,
            synced = syncedBefore,
            syncedTo = syncedTo,
        )

        // On the state as it stands now, not on the copy read before the year
        // was worked out: everything else that writes here has had those
        // seconds to do it in, and only the fields below are this poller's.
        // See AlertStateStore.update.
        state.update { current ->
            // A comet's notices are kept while it is followed, and no longer:
            // the same rule as above, applied to what is on record now.
            val followed = byComet.filterKeys { it in current.announcedComets }.values
            val stillSaid = EventPlanner.releaseComets(current.announcedEvents, followed)
            AlertStateChange.synced(syncedBefore, syncedAfter)(
                current.copy(
                    announcedEvents = EventPlanner.prune(stillSaid + listOfNotNull(said), at),
                    announcedComets = (current.announcedComets intersect byComet.keys) +
                        listOfNotNull(spokenAbout),
                    nextEventCheckAt = wake,
                    eventCheckFingerprint = inputs,
                ),
            )
        }
        return EventPollResult(decision, wake)
    }

    /**
     * Says goodbye to any comet that has stopped being worth going out for.
     *
     * A comet leaves the list either by fading below the threshold or by
     * dropping out of the published document, and both mean the same thing to
     * somebody who was told to look for it. Exactly one notice each way: the
     * name is forgotten as the notice goes out, so a comet cannot say goodbye
     * twice, and a comet that brightens again is announced again from scratch -
     * which needs what was said about it forgotten too, and that is
     * [EventPlanner.releaseComets].
     */
    private fun sayGoodbyeToFadedComets(
        held: sh.arek.gloaming.data.AlertState,
        byComet: Map<String, SkyEvent>,
    ) {
        for (name in held.announcedComets - byComet.keys) {
            notifier.notifyCometFaded(name)
        }
    }

    private suspend fun cloudCover(
        user: UserSettings,
        latitude: Double,
        longitude: Double,
    ): CloudCover? {
        if (!user.cloudGateEnabled) return null
        val endpoint = runCatchingUnlessCancelled {
            manifests.refresh().endpoints[SkyPoller.ENDPOINT_WEATHER]
        }.getOrNull() ?: return null
        return runCatchingUnlessCancelled { weather.cloudCover(endpoint, latitude, longitude) }
            .getOrNull()
    }

    private fun dormant(at: Long) = EventPollResult(
        decision = EventPlanner.Decision.Nothing,
        nextWakeAtMillis = at + EventPlanner.DORMANT_INTERVAL_MILLIS,
    )

    companion object {
        /**
         * How soon to come back when this wake learned nothing.
         *
         * A calendar that threw does not know there is nothing coming; it knows
         * it failed to look. Both come back as `Decision.Nothing`, so carrying
         * the dormant interval - half a day, the answer for a calendar that
         * really is empty - hid every notice in between on one transient fault.
         */
        const val RETRY_AFTER_NO_ANSWER_MILLIS = 15 * 60_000L

        /** The real calendar: a year of arithmetic, no network, no hosted file. */
        val REAL: CalendarSource = CalendarSource { latitude, longitude, fromMillis, shouldStop ->
            SkyCalendar.events(latitude, longitude, fromMillis, shouldStop = shouldStop)
        }

        /**
         * What one calendar build may spend before it gives up its turn.
         *
         * The poll lives inside a broadcast Android kills at sixty seconds, and
         * a year of calendar measures 11.6 on a woken Pixel 8a and 12.5 in
         * Doze. That fits, and fitting by three seconds is not the same as
         * being bounded - which is what the satellite sweep proved when a
         * throttled phone pushed it past the limit and the kill took the
         * reschedule, the bookmark and the next poll's chance with it.
         *
         * SkyCalendar.Interrupted comes back through the poller's own catch as
         * a failure, which now retries in fifteen minutes rather than sleeping
         * the dormant half day.
         */
        const val BUILD_BUDGET_MILLIS = 20_000L
    }
}
