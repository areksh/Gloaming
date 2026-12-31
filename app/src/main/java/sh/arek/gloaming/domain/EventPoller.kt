package sh.arek.gloaming.domain

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import sh.arek.gloaming.astronomy.Noctilucent
import sh.arek.gloaming.astronomy.SkyCalendar
import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.comets.CometsDocument
import sh.arek.gloaming.comets.Comets
import sh.arek.gloaming.data.AlertState
import sh.arek.gloaming.data.AlertStateStore
import sh.arek.gloaming.data.CometRepository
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
        //
        // Fetched under a clock of its own, and the build's deadline counted
        // from after it: see COMET_ALLOWANCE_MILLIS. Without a document in
        // that time the check builds with the copy already held, and a late
        // one lands in the cache for the next check. A check cancelled while
        // it waited stops here, before a build nothing could then interrupt.
        val published = awaitApart(COMET_ALLOWANCE_MILLIS) { comets.refresh(manifests.refresh()) }
            ?: comets.cached()
        currentCoroutineContext().ensureActive()
        val buildBy = now() + BUILD_BUDGET_MILLIS
        val byComet = Comets.byComet(published, latitude, longitude, user, at)
        val watch = cometWatch(published, byComet, held, user, latitude, longitude, at)

        // Tonight's noctilucent prompt is merged in here rather than coming
        // from the calendar, because it is a condition rather than a dated
        // occasion: it holds most clear nights for three months, and ninety
        // identical entries would bury the things worth scrolling to.
        val events = calendar.events(latitude, longitude, at) { now() >= buildBy } +
            listOfNotNull(Noctilucent.event(latitude, longitude, at)) +
            byComet.values
        // The settings as asked of this calendar. A star names the moment of
        // its event, and that moment moves: with the phone, and for a shower
        // when the peaks were corrected. A star put on before then is read
        // here as being on the event it was put on. Read so and not written - the screen puts
        // the stored star right when it is next opened - so that nothing has
        // to have opened the app for a starred event to be announced.
        val asked = user.copy(starredEvents = EventPlanner.rekeyStars(user.starredEvents, events))
        // What may be announced: all of it, less a comet back at the edge it
        // fell from days ago. Still in the calendar and still synced; just not
        // news. See EventPlanner.mayAnnounceAgain.
        val alertable = events.filter { event -> watch.heldBack.none { it === event } }

        // What has been said, less anything said about a comet that has since
        // had its goodbye - which is this check's own goodbyes too, further
        // down. Let go before deciding, so a comet that is back in the
        // calendar is one this check can speak about.
        //
        // And read as said about the events where they now are, the phone
        // having perhaps moved since: see EventPlanner.rekeyAnnounced.
        val known = held.copy(
            announcedEvents = EventPlanner.rekeyAnnounced(
                watch.release(held.announcedEvents, held.announcedComets),
                events,
            ),
        )
        val pending = EventPlanner.due(alertable, at, asked, known)

        // The forecast is only worth a request when something is about to be
        // announced for tonight, which is the same reason the other two
        // pollers leave it until last. A heads-up two days out is not
        // cloud-gated at all, so it never costs one. Under a clock of its own,
        // inside the time the build's deadline leaves for it: see
        // GateForecast.
        val cloud = if (pending?.second == EventPlanner.Phase.Tonight) {
            GateForecast.cloudCover(manifests, weather, asked, latitude, longitude)
        } else {
            null
        }

        val decision = EventPlanner.decide(
            events = alertable,
            now = at,
            settings = asked,
            state = known,
            localMinuteOfDay = localMinuteOfDay(at),
            cloud = cloud,
        )

        val announced = decision as? EventPlanner.Decision.Announce
        announced?.let { notifier.notifyEvent(it.event, it.phase) }

        val said = announced?.let { EventPlanner.key(it.event, it.phase) }
        val spokenAbout = announced
            ?.let { decision -> byComet.entries.firstOrNull { it.value === decision.event }?.key }

        for (name in watch.faded) notifier.notifyCometFaded(name)

        // What was said, recorded as soon as it is said and before anything
        // else can go wrong: the calendar sync below talks to a provider that
        // can hang, and a check killed or failing there used to have said
        // its notice without recording it, so the next check said it again.
        //
        // On the state as it stands now, not on the copy read before the year
        // was worked out: everything else that writes here has had those
        // seconds to do it in, and only the fields below are this poller's.
        // See AlertStateStore.update.
        state.update { current ->
            // A comet's notices are kept while it is followed, and no longer:
            // the same rule as above, applied to what is on record now.
            val stillSaid = watch.release(current.announcedEvents, current.announcedComets)
            current.copy(
                announcedEvents = EventPlanner.prune(stillSaid + listOfNotNull(said), at),
                announcedComets = watch.stillFollowed(current.announcedComets) +
                    listOfNotNull(spokenAbout),
                fadedComets = EventPlanner.recentFades(
                    current.fadedComets + watch.faded.associateWith { at },
                    at,
                ) - listOfNotNull(spokenAbout).toSet(),
            )
        }

        val wake = EventPlanner.nextWake(
            decision,
            alertable,
            at,
            asked,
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
            destination = asked.calendarSync,
            starred = asked.starredEvents,
            events = events,
            synced = syncedBefore,
            syncedTo = syncedTo,
        )

        // And then what the sync did, with the bookmark: on the state as it
        // stands now, again, the sync having taken as long as it took. A check
        // that never gets here leaves no bookmark, so the next wake checks
        // again and the sync is tried again - and finds the notice on record.
        state.update { current ->
            AlertStateChange.synced(syncedBefore, syncedAfter)(
                current.copy(nextEventCheckAt = wake, eventCheckFingerprint = inputs),
            )
        }
        return EventPollResult(decision, wake)
    }

    /**
     * What this check makes of the comets it has spoken about, and of those it
     * has said goodbye to.
     *
     * @param followed by name, the calendar entries of the comets still
     *   followed: spoken about, not since said to have faded, and still
     *   listed - or listed but for a measurement that has grown too old.
     * @param faded the comets whose goodbye is due on this check.
     * @param heldBack the entries of comets back too soon after their goodbye,
     *   and no clearer of the threshold, to be announced again.
     * @param known false when there is no comet document at all.
     */
    private class CometWatch(
        val followed: Map<String, SkyEvent>,
        val faded: Set<String>,
        val heldBack: List<SkyEvent>,
        private val known: Boolean,
    ) {
        /** [keys] less what was said about any comet in [announced] no longer followed. */
        fun release(keys: Set<String>, announced: Set<String>): Set<String> =
            if (!known) keys
            else EventPlanner.releaseComets(keys, followed.filterKeys { it in announced }.values)

        /** Those of [announced] still followed. */
        fun stillFollowed(announced: Set<String>): Set<String> =
            if (!known) announced else announced intersect followed.keys
    }

    /**
     * Which comets this check still follows, which it says goodbye to, and
     * which it holds back.
     *
     * A comet leaves the list by fading below the threshold or by dropping
     * out of the published document, and both mean the same thing to somebody
     * who was told to look for it: one goodbye, and the record of what was
     * said let go with it ([EventPlanner.releaseComets]), so that a comet
     * which really brightens again can be announced from scratch.
     *
     * Two things that look like leaving are not, and used to be taken for it.
     * No document at all - a refresh that failed with nothing cached - says
     * nothing about any comet, so nothing changes. And a comet that is off the
     * list only because its last measurement is now too old to count, with
     * nothing seen to have changed, is still followed: it is worked out again
     * as though the measurement still counted, and if that lists it, it stays.
     * Either way round, a comet that wandered across the threshold was a
     * goodbye on the way out and a fresh announcement on the way back.
     *
     * And one that does come back within [EventPlanner.COMET_COMEBACK_HOLD_MILLIS]
     * of its goodbye is held back unless it is now well clear of the
     * threshold: see [EventPlanner.mayAnnounceAgain].
     */
    private fun cometWatch(
        published: CometsDocument?,
        byComet: Map<String, SkyEvent>,
        held: AlertState,
        user: UserSettings,
        latitude: Double,
        longitude: Double,
        at: Long,
    ): CometWatch {
        if (published == null) return CometWatch(emptyMap(), emptySet(), emptyList(), known = false)

        val missing = held.announcedComets - byComet.keys
        // Worked out only when a followed comet is missing: a second sweep of
        // the year for every comet in the document.
        val listedButForStaleness = if (missing.isEmpty()) {
            emptyMap()
        } else {
            Comets.byComet(
                published,
                latitude,
                longitude,
                user.copy(cometObservationStaleDays = Int.MAX_VALUE),
                at,
            ).filterKeys { it in missing }
        }
        val followed = byComet + listedButForStaleness

        val threshold = user.cometMagnitudeThreshold.toDouble()
        val recentFades = EventPlanner.recentFades(held.fadedComets, at)
        val heldBack = byComet
            .filterKeys { it in recentFades && it !in held.announcedComets }
            .filter { (name, event) ->
                val comet = published.comets.firstOrNull { it.name == name }
                val magnitude = comet?.let {
                    Comets.nightFor(it, latitude, longitude, user, aroundMillis = event.at, nowMillis = at)
                }?.magnitude
                !EventPlanner.mayAnnounceAgain(recentFades[name], at, magnitude, threshold)
            }
            .values
            .toList()

        return CometWatch(
            followed = followed,
            faded = held.announcedComets - followed.keys,
            heldBack = heldBack,
            known = true,
        )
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
         * What the comet document may take to fetch, before the calendar is
         * built and inside the calendar stage.
         *
         * The build's deadline used to be counted from the start of the
         * check, with the comet fetch inside it, and a year of calendar takes
         * twelve and a half of its fourteen seconds in Doze: a round trip of
         * more than a second and a half stopped the build, and the check
         * failed and came back every fifteen minutes while the network stayed
         * slow. Two seconds, the forecast's figure and for the forecast's
         * reason ([GateForecast.ALLOWANCE_MILLIS]): room for a poor mobile
         * connection and no more. A document that takes longer is the one
         * already held, which for comets costs almost nothing - their
         * elements are good for months - and the late one lands in the cache.
         */
        const val COMET_ALLOWANCE_MILLIS = 2_000L

        /**
         * What one calendar build may spend before it gives up its turn,
         * counted from the end of the comet fetch ([COMET_ALLOWANCE_MILLIS]).
         *
         * The poll lives inside a broadcast Android kills at sixty seconds, and
         * a year of calendar measures 11.6 on a woken Pixel 8a and 12.5 in
         * Doze. Fitting is not the same as being bounded - which is what the
         * satellite sweep proved when a throttled phone pushed it past the
         * limit and the kill took the reschedule, the bookmark and the next
         * poll's chance with it.
         *
         * Fourteen seconds: the calendar stage's eighteen in `Refresh`, less
         * the two the comet fetch is allowed before it and the two the
         * forecast is allowed after it ([GateForecast.ALLOWANCE_MILLIS]), so
         * that a build which uses all of its time still leaves the forecast
         * inside the stage. It covers the comets' arithmetic as well as the
         * year's.
         *
         * SkyCalendar.Interrupted comes back through the poller's own catch as
         * a failure, which now retries in fifteen minutes rather than sleeping
         * the dormant half day.
         */
        const val BUILD_BUDGET_MILLIS = 14_000L
    }
}
