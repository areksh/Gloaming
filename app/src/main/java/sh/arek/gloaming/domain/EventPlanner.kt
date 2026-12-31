package sh.arek.gloaming.domain

import sh.arek.gloaming.astronomy.EventChannel
import sh.arek.gloaming.astronomy.EventKind
import sh.arek.gloaming.astronomy.SkyCalendar
import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.astronomy.Visibility
import sh.arek.gloaming.data.AlertState
import sh.arek.gloaming.data.CloudCover
import sh.arek.gloaming.data.UserSettings

/**
 * When to speak about something in the calendar, and when to come back.
 *
 * The third small specific thing, alongside [AlertDecision] for aurora and
 * [PassPlanner] for passes, and deliberately not a generalisation of either.
 * The design warns that "an adaptive attention system for all event types" is
 * how a two-week feature becomes a six-month one; these three share the gates
 * and the channel taxonomy and no machinery at all.
 *
 * Everything here is pure. The same events, settings and state give the same
 * answer, with no clock, no network and no Android.
 *
 * **The darkness gate is deliberately not applied.** Sec. 9.2 says every
 * outdoor event is gated on darkness, and that rule was written with aurora and
 * passes in mind. A solar eclipse happens in daylight by definition, so gating
 * on the sun being down would suppress every one of them. Whether a thing can
 * be seen from here is already settled, per kind and with the right rule for
 * each, by the visibility verdict the calendar attaches - so applying a blanket
 * sun-below-six gate on top would be answering the same question twice and
 * getting it wrong the second time.
 *
 * **There are no per-channel intervals either**, which is the other departure
 * from [PassPlanner]. Passes needed them because a clear night over Edinburgh
 * has upwards of forty worth looking at. The whole calendar produces about
 * forty events a year, of which only the good ones speak, so a rate limit built
 * for things that come over nightly would be apparatus with nothing to do. The
 * per-channel switch Android already gives every notification channel is the
 * control that fits.
 */
object EventPlanner {

    /**
     * How long to sleep when the calendar has nothing coming.
     *
     * Twelve hours rather than the pass poller's six: these events are known
     * months ahead and never arrive unexpectedly, so there is nothing a shorter
     * wake could discover.
     */
    const val DORMANT_INTERVAL_MILLIS: Long = 12 * 60 * 60 * 1000L

    /**
     * How long an announced event is remembered after its date.
     *
     * Long enough that a device which sleeps through the event itself does not
     * wake afterwards and announce it retrospectively, short enough that the
     * record stays a handful of entries. Events arrive about weekly at most.
     *
     * A week of that, and the rest is the longest an entry can still be worth
     * looking at once its date has passed. The calendar keeps an entry while
     * any part of it is still ahead, so an opposition is on the list for three
     * weeks afterwards - and a record forgotten inside that would announce the
     * same one a second time in the same season. Taken from the calendar rather
     * than written out again, because the two have to move together.
     */
    const val REMEMBER_FOR_MILLIS: Long =
        SkyCalendar.LONGEST_WINDOW_MILLIS + 7 * 24 * 60 * 60 * 1000L

    /**
     * How late a heads-up may be and still be one.
     *
     * A notice that arrives two days late, an hour before the on-the-day alert,
     * is not advance warning - it is the same alert twice. This happens to
     * anybody who installs the app shortly before an eclipse, and dropping it
     * is better than doubling up.
     */
    const val HEADS_UP_GRACE_MILLIS: Long = 12 * 60 * 60 * 1000L

    /** Which of the two notices this is. */
    enum class Phase { HeadsUp, Tonight }

    sealed interface Decision {
        data class Announce(val event: SkyEvent, val phase: Phase) : Decision

        /** Known and worth telling about, but not yet. */
        data class TooSoon(val event: SkyEvent, val phase: Phase) : Decision

        data class AlreadyTold(val event: SkyEvent) : Decision

        /**
         * Held back by the user's quiet hours, with when the silence lifts.
         *
         * The moment matters because a calendar notice, unlike an aurora
         * reading, is not offered again on the next poll: its due moment is in
         * the past by then and it drops out of the reckoning entirely. Carrying
         * the end of the silence is what lets the planner come back for an
         * event that is still going on.
         */
        data class InQuietHours(val event: SkyEvent, val until: Long) : Decision

        data class TooCloudy(val event: SkyEvent) : Decision

        /** Nothing in the calendar has anything to say. */
        data object Nothing : Decision

        /** The moment this poller asked for has not arrived; the wake is someone else's. */
        data object Resting : Decision
    }

    /**
     * Which kinds are worth warning about in advance.
     *
     * An eclipse or a shower peak is something people arrange an evening or a
     * journey around, so a couple of days of notice is the useful part. A
     * conjunction is a look out of the window on the night, and two alerts for
     * one would be the surest way to have the channel muted.
     */
    private fun wantsHeadsUp(kind: EventKind): Boolean = when (kind) {
        EventKind.SolarEclipse, EventKind.LunarEclipse, EventKind.MeteorShower -> true
        // A comet is the strongest case of all for advance notice: it is the
        // one thing here somebody might take a night off work or drive to a
        // dark site for, and unlike an eclipse it is not in the newspaper.
        EventKind.Comet -> true
        // An occultation gets notice too, unlike the conjunction it replaces.
        // It lasts under an hour, happens at a specific minute, and a handful
        // of naked-eye ones reach any one place in a decade - so a notice on
        // the night is a notice that arrives while it is already half over.
        EventKind.Occultation -> true
        EventKind.Conjunction,
        EventKind.Elongation,
        EventKind.MoonPhase,
        EventKind.MoonQuarter,
        EventKind.Season,
        // An opposition or a greatest brilliancy is a good few weeks either
        // side of its date rather than an appointment, so notice on the night
        // is the useful half and days of warning would only be noise.
        EventKind.Opposition,
        EventKind.GreatestBrightness,
        -> false
        // Tonight or not at all: the conditions are worked out for the night
        // they apply to, so there is no future one to give notice of.
        EventKind.Noctilucent -> false
        // Never announced at all, so there is no advance notice to give.
        EventKind.Constellation -> false
    }

    /**
     * The events allowed to interrupt: seeable from here, and on a channel.
     */
    fun announceable(events: List<SkyEvent>, settings: UserSettings): List<SkyEvent> {
        if (!settings.alertsEnabled || !settings.eventAlertsEnabled) return emptyList()
        return events
            .filter { EventChannel.of(it.kind) != null }
            .filterNot { isHidden(it, settings) }
            .filter { worthAnnouncing(it, settings) }
            .filter { settings.notifyAboutEveryEvent || !canBeStarred(it) || isStarred(it, settings) }
    }

    /**
     * Whether this one is worth an interruption, given what the user has said.
     *
     * Marginal is the interesting case, and a star is the answer to it. A
     * near-total lunar eclipse with the moon seven degrees up in a brightening
     * sky is not worth waking somebody at half past four for uninvited - but if
     * they have put a star on it, they have invited it, and overruling that
     * would make the star a control that does nothing on exactly the events
     * somebody would most want it for.
     *
     * A star never rescues [Visibility.NotFromHere]. That is not a judgement
     * about whether it is worth the trouble; it is the ground being in the way.
     */
    private fun worthAnnouncing(event: SkyEvent, settings: UserSettings): Boolean =
        when (event.visibility) {
            Visibility.Good -> true
            is Visibility.Marginal -> isStarred(event, settings)
            is Visibility.NotFromHere -> false
        }

    /**
     * Whether the user has filtered this kind out.
     *
     * One answer for the list and for the alerts alike: hiding meteor showers
     * should mean not being woken about them, not merely not seeing them in a
     * list somebody may never scroll.
     */
    fun isHidden(event: SkyEvent, settings: UserSettings): Boolean =
        event.kind.name in settings.hiddenEventKinds

    fun isStarred(event: SkyEvent, settings: UserSettings): Boolean =
        starKey(event) in settings.starredEvents

    /**
     * The starred record with everything long past dropped.
     *
     * The same treatment as the announced record, and for the same reason: a
     * star on an eclipse that happened last year is a preference about nothing.
     */
    fun pruneStars(keys: Set<String>, now: Long): Set<String> = prune(keys, now)

    /**
     * The event [starKey] names, as [events] now has it, or null for none.
     *
     * The one with that very key if there is one, and otherwise the same
     * event at the moment it has moved to. Most of what is listed is placed
     * by when it is best seen from here, counted from dusk here, so a phone
     * carried a few kilometres works out a moment a few seconds different.
     * Taken for another event, that was the Geminids' heads-up given four
     * times over, and a star that no longer did anything.
     */
    fun find(starKey: String, events: List<SkyEvent>): SkyEvent? =
        events.firstOrNull { starKey(it) == starKey } ?: movedTo(starKey, events)

    /**
     * Where the event of a key that matches nothing exactly has moved to.
     *
     * The nearest of its kind within [SAME_MOMENT_MILLIS]. Failing that, for
     * a phone that has gone further, the one of its kind within reach of the
     * same night ([sameNightMillis]), if there is exactly one: between two it
     * would be a guess. A comet is keyed on its name, which does not move.
     */
    private fun movedTo(starKey: String, events: List<SkyEvent>): SkyEvent? {
        val (kind, at) = momentOf(starKey) ?: return null
        val alike = events.filter { it.kind.name == kind }
        fun within(reach: Long) = alike.filter { Math.abs(it.at - at) <= reach }
        return within(SAME_MOMENT_MILLIS).minByOrNull { Math.abs(it.at - at) }
            ?: within(sameNightMillis(kind)).singleOrNull()
    }

    /** The kind and the moment in a star key, or null for a comet's or a malformed one. */
    private fun momentOf(starKey: String): Pair<String, Long>? {
        if (starKey.startsWith(COMET_PREFIX)) return null
        val at = starKey.substringAfter('|', "").toLongOrNull() ?: return null
        return starKey.substringBefore('|') to at
    }

    /** Whether two star keys can be one event, seen from two places. */
    fun couldBeSame(one: String, other: String): Boolean {
        val (kind, at) = momentOf(one) ?: return false
        val (otherKind, otherAt) = momentOf(other) ?: return false
        return kind == otherKind && Math.abs(at - otherAt) <= sameNightMillis(kind)
    }

    /**
     * How far a moment can move and the nearest event be taken for the same
     * one with another of its kind on that night: a quarter of a degree of
     * longitude, which is ordinary moving about.
     *
     * Short on purpose. The best moment of a night is searched for in steps
     * of ten minutes from dusk, so two events of one night are whole steps
     * apart and a journey shifts both alike. The nearest is then the wrong one
     * only where the journey was itself within this of a whole step, and the
     * shorter this is the fewer those are.
     */
    private const val SAME_MOMENT_MILLIS: Long = 60 * 1000L

    /**
     * How far a moment can move at all: forty-five degrees of longitude.
     * Well short of the day between one night's event and the next night's,
     * so that what was said about the one never silences the other.
     */
    private const val SAME_NIGHT_MILLIS: Long = 3 * 60 * 60 * 1000L

    /**
     * The same for noctilucent conditions, of which a night has one. Once
     * their window is open their moment is the moment of the check, so by
     * morning it is hours from the one that was announced.
     */
    private const val SAME_NIGHT_NOCTILUCENT_MILLIS: Long = 12 * 60 * 60 * 1000L

    private fun sameNightMillis(kind: String): Long =
        if (kind == EventKind.Noctilucent.name) SAME_NIGHT_NOCTILUCENT_MILLIS else SAME_NIGHT_MILLIS

    /**
     * The starred record with each star carried to where its event now is.
     *
     * Events move a little with the observer: see [find]. A shower's star is
     * carried further. Shower peaks were nine hours early until 2026-11-26,
     * and putting them right moved many of them to the next night - the
     * Geminids of 2026, seen from Europe, among them. So a shower star is
     * moved to the one shower within [REKEY_REACH_MILLIS] of it, when there is
     * exactly one.
     *
     * Two in reach, and it is left: a star moved on a guess is a star on
     * something nobody chose. So is one whose event has a star already, and
     * one that matches nothing, which is on something past or something this
     * list does not reach to.
     */
    fun rekeyStars(keys: Set<String>, events: List<SkyEvent>): Set<String> {
        val moved = moves(keys, events)
        return if (moved.isEmpty()) keys else keys.mapTo(LinkedHashSet()) { moved[it] ?: it }
    }

    /**
     * [keys] without any star on [event], under its present key or an earlier
     * one.
     *
     * An event starred again after its moment moved has two stars, and
     * [rekeyStars] leaves the older where it is. With only the newer taken
     * off, the older would be carried to the event and star it again.
     */
    fun unstar(keys: Set<String>, event: SkyEvent, events: List<SkyEvent>): Set<String> {
        val current = starKey(event)
        return keys.filterTo(LinkedHashSet()) { key ->
            val names = find(key, events) ?: correctedShower(key, events)
            key != current && names?.let(::starKey) != current
        }
    }

    /** Which of the star keys in [keys] have moved, and to what. See [rekeyStars]. */
    fun moves(keys: Set<String>, events: List<SkyEvent>): Map<String, String> {
        val present = events.mapTo(HashSet(), ::starKey)
        val moved = LinkedHashMap<String, String>()
        for (key in keys) {
            if (key in present) continue
            val target = (movedTo(key, events) ?: correctedShower(key, events))?.let(::starKey) ?: continue
            if (target in keys || target in moved.values) continue
            moved[key] = target
        }
        return moved
    }

    private fun correctedShower(starKey: String, events: List<SkyEvent>): SkyEvent? {
        val (kind, at) = momentOf(starKey) ?: return null
        if (kind != EventKind.MeteorShower.name) return null
        return events.singleOrNull {
            it.kind == EventKind.MeteorShower && Math.abs(it.at - at) <= REKEY_REACH_MILLIS
        }
    }

    /**
     * The announced record as asked of [events]: what was said about an event
     * before the phone moved counts as said about it now. See [find].
     *
     * For reading only. What is stored keeps the moment it was said with, so
     * that a journey of many small moves is measured from where it began.
     */
    fun rekeyAnnounced(keys: Set<String>, events: List<SkyEvent>): Set<String> =
        keys.mapTo(LinkedHashSet()) { key ->
            val moved = find(key.substringBeforeLast('|'), events) ?: return@mapTo key
            "${starKey(moved)}|${key.substringAfterLast('|')}"
        }

    /**
     * How far a shower's best night can have moved and still be the same
     * shower. The correction was nine hours, which moves the best night by
     * one at most; a day and a half reaches that and no further.
     */
    const val REKEY_REACH_MILLIS: Long = 36 * 60 * 60 * 1000L

    /**
     * Identifies one event, for starring and for the announced record alike.
     *
     * Kind and time rather than the title, because a title is prose and prose
     * gets reworded - a star should survive that.
     *
     * The time is as seen from where the phone was, so a key kept from earlier
     * is looked up with [find] and never compared as it stands.
     *
     * **A comet is the exception, and has to be.** Every other event here has a
     * moment that stays put: from one place, an eclipse is at its instant
     * whenever you ask. A comet has no such moment, so the calendar invents one - the
     * best night from now - which moves every time the calendar is recomputed.
     * Keyed on time, a star would be lost within a day of being set and a comet
     * would be announced afresh on every wake. Its name is the stable thing, so
     * that is what it is keyed on.
     */
    fun starKey(event: SkyEvent): String = when (event.kind) {
        EventKind.Comet -> "${event.kind}|${event.title}"
        else -> "${event.kind}|${event.at}"
    }

    /** Identifies one notice about one event, so neither phase repeats. */
    fun key(event: SkyEvent, phase: Phase): String = "${starKey(event)}|$phase"

    /**
     * Whether starring this is a thing the user could have done.
     *
     * Noctilucent conditions never appear in the calendar - they are worked out
     * for tonight and would otherwise fill it with ninety identical entries -
     * so there is nothing to put a star on. Making them obey the star filter
     * would silence them permanently the moment somebody turned it on, for a
     * reason they could never see or undo.
     */
    fun canBeStarred(event: SkyEvent): Boolean = event.kind != EventKind.Noctilucent

    /** When [phase] of [event] becomes due. */
    private fun dueAt(event: SkyEvent, phase: Phase, settings: UserSettings): Long = when (phase) {
        Phase.HeadsUp -> event.from - settings.eventHeadsUpMillis
        Phase.Tonight -> event.from - settings.eventAlertLeadMillis
    }

    /**
     * Every notice due now and not yet given, the longest overdue first.
     *
     * A heads-up whose moment has already passed is skipped rather than fired
     * late: somebody installing the app the day before an eclipse would
     * otherwise get a "in two days" notice and an "in an hour" notice within
     * the same afternoon, and only the second is any use.
     */
    private fun allDue(
        events: List<SkyEvent>,
        now: Long,
        settings: UserSettings,
        state: AlertState,
    ): List<Pair<SkyEvent, Phase>> = announceable(events, settings)
        .filter { now <= it.until }
        .flatMap { event ->
            Phase.entries
                .filter { it != Phase.HeadsUp || wantsHeadsUp(event.kind) }
                .filter {
                    it != Phase.HeadsUp ||
                        now <= dueAt(event, Phase.HeadsUp, settings) + HEADS_UP_GRACE_MILLIS
                }
                .map { event to it }
        }
        .filter { (event, phase) -> now >= dueAt(event, phase, settings) }
        .filter { (event, phase) -> key(event, phase) !in state.announcedEvents }
        .sortedBy { (event, phase) -> dueAt(event, phase, settings) }

    /** The notice that has been due longest, if any is due at all. */
    fun due(
        events: List<SkyEvent>,
        now: Long,
        settings: UserSettings,
        state: AlertState,
    ): Pair<SkyEvent, Phase>? = allDue(events, now, settings, state).firstOrNull()

    /**
     * The first of [pending] that [cloud] is not holding back, if there is one.
     *
     * The cloud gate applies to the notice on the day and not to the heads-up.
     * A forecast two days out says nothing useful about the sky, and the point
     * of advance notice is to let somebody arrange to be somewhere - which is a
     * decision they should get to make against their own forecast.
     *
     * Looking past the first matters because a held notice stays due. An
     * opposition is worth a look for six weeks, so under a week of cloud its
     * notice heads the list on every check - and taking the head alone meant
     * nothing behind it was ever considered, not even an eclipse's heads-up,
     * which no cloud holds and which is dropped half a day after it falls due.
     */
    private fun sayable(
        pending: List<Pair<SkyEvent, Phase>>,
        settings: UserSettings,
        cloud: CloudCover?,
    ): Pair<SkyEvent, Phase>? {
        val overcast = settings.cloudGateEnabled &&
            cloud != null &&
            cloud.total > settings.cloudTolerance
        return if (overcast) pending.firstOrNull { it.second == Phase.HeadsUp } else pending.firstOrNull()
    }

    /**
     * What to do about the calendar at [now].
     *
     * One thing is said per check: the notice due longest that nothing is
     * holding back. Quiet hours hold all of them alike, so that answer names
     * the first; cloud holds only the notices for tonight (see [sayable]), so
     * [Decision.TooCloudy] is the answer only when it holds every one that is
     * due, and names the first of those.
     */
    fun decide(
        events: List<SkyEvent>,
        now: Long,
        settings: UserSettings,
        state: AlertState,
        localMinuteOfDay: Int,
        cloud: CloudCover?,
    ): Decision {
        val pending = allDue(events, now, settings, state)
        val (first, _) = pending.firstOrNull()
            ?: return alreadyToldOrNothing(events, now, settings, state)

        val quietHours = settings.quietHours
        if (quietHours != null && quietHours.contains(localMinuteOfDay)) {
            return Decision.InQuietHours(
                event = first,
                until = now + quietHours.minutesUntilEnd(localMinuteOfDay) * 60_000L,
            )
        }

        val (event, phase) = sayable(pending, settings, cloud) ?: return Decision.TooCloudy(first)
        return Decision.Announce(event, phase)
    }

    /**
     * Nothing is due - but saying why matters, because "there is nothing on"
     * and "you have already been told" read the same in a log and are not the
     * same thing.
     */
    private fun alreadyToldOrNothing(
        events: List<SkyEvent>,
        now: Long,
        settings: UserSettings,
        state: AlertState,
    ): Decision {
        // Not merely the ones under way: an eclipse announced this morning and
        // starting this afternoon is still the thing the app has spoken about,
        // and the log should say so rather than reporting an empty sky.
        val underway = announceable(events, settings)
            .filter { now <= it.until }
            .firstOrNull { event ->
                Phase.entries.any { key(event, it) in state.announcedEvents }
            }
        return if (underway != null) Decision.AlreadyTold(underway) else Decision.Nothing
    }

    /**
     * When to wake next: the soonest notice still ahead, or a long sleep.
     *
     * There is no cadence here at all. Every one of these events was knowable
     * a century ago, so a poll would only ever rediscover what the last one
     * already worked out.
     *
     * The exception is a notice quiet hours held back, which is why [decision]
     * is here. Everything else this looks at is still ahead of [now]; a
     * suppressed notice is behind it, so it contributes nothing to the
     * reckoning below and the wake would fall twelve hours later - past the
     * end of any event it concerned. Coming back when the silence lifts gives
     * the notice its one remaining chance, and if the event has finished by
     * then [due] finds nothing and nothing is said.
     *
     * The other exception is a second notice that was due on the check which
     * has just announced one. A check says one thing, and the notice left over
     * is behind [now] too, so it used to wait out the dormant half day and was
     * lost if its event ended first. After an announcement, with something
     * else still due, the answer is [now]: come back at once, which the
     * alarm's own floor turns into a minute or so.
     *
     * That cannot go round for ever, and the reason is in the two conditions.
     * It follows an announcement and nothing else - a notice held back by cloud
     * stays due for as long as its event lasts, and coming straight back for
     * that would wake the phone every minute under an overcast sky. And every
     * announcement is in [state] by the time this is asked, which [due] then
     * leaves out, so each wake at once has one notice fewer to find and the
     * run is no longer than the notices that were due.
     *
     * What is still due but held by [cloud] does not count either. The check
     * that comes back would only hold it again, having rebuilt a year of
     * calendar to find that out.
     *
     * @param state as it stands after this check, with anything it announced
     *   already recorded.
     * @param cloud the reading [decide] was given, or null for none.
     */
    fun nextWake(
        decision: Decision,
        events: List<SkyEvent>,
        now: Long,
        settings: UserSettings,
        state: AlertState,
        cloud: CloudCover? = null,
    ): Long {
        if (decision is Decision.Announce &&
            sayable(allDue(events, now, settings, state), settings, cloud) != null
        ) {
            return now
        }

        val soonest = announceable(events, settings)
            .flatMap { event ->
                Phase.entries
                    .filter { it != Phase.HeadsUp || wantsHeadsUp(event.kind) }
                    .filter { key(event, it) !in state.announcedEvents }
                    .map { dueAt(event, it, settings) }
            }
            .filter { it > now }
            .minOrNull()

        val silenceLifts = (decision as? Decision.InQuietHours)?.until ?: Long.MAX_VALUE

        // Both of those are deadlines - be there before the notice falls due,
        // be there when the silence lifts - so they are asked for early enough
        // that the alarm's own slack still lands in time. The dormant cap is a
        // cadence and keeps its own spacing. See Delivery.
        val deadline = minOf(soonest ?: Long.MAX_VALUE, silenceLifts)
        val inTime = if (deadline == Long.MAX_VALUE) Long.MAX_VALUE else Delivery.askAt(deadline, now)

        return minOf(inTime, now + DORMANT_INTERVAL_MILLIS)
    }

    /**
     * The announced record, with everything long over dropped.
     *
     * Unparseable keys go too. They can only come from a version that wrote a
     * different format, and keeping one forever would be a slow leak in a
     * preferences file.
     */
    fun prune(keys: Set<String>, now: Long): Set<String> = keys.filterTo(mutableSetOf()) { key ->
        // A comet's key carries its name where everything else carries a time,
        // so there is no age to compare and dropping it would be wrong twice
        // over: the star would vanish, and the comet would be announced again
        // on the very next wake. Comets are kept until they fade, which is
        // [releaseComets] and not a matter of age at all.
        if (key.startsWith(COMET_PREFIX)) return@filterTo true

        val at = key.split("|").getOrNull(1)?.toLongOrNull() ?: return@filterTo false
        now - at <= REMEMBER_FOR_MILLIS
    }

    /**
     * The announced record, without what was said about any comet the app is
     * no longer following.
     *
     * A comet's notices are remembered for exactly as long as the comet is
     * followed - from the first announcement until the notice that it has
     * faded - and no longer. That notice ends "unless it brightens again", and
     * a record kept past it made the promise false: a comet that faded and
     * then brightened was passed over as already told for good. Whether one
     * back soon after its goodbye is worth saying so about is
     * [mayAnnounceAgain].
     *
     * A record with nobody following it is also what a phone was left holding
     * by every fade before this existed, so the first check after an update
     * lets those go as well.
     *
     * @param followed the calendar entries of the comets still followed: spoken
     *   about, not since said to have faded, and still in the calendar.
     */
    fun releaseComets(keys: Set<String>, followed: Collection<SkyEvent>): Set<String> {
        val kept = followed.flatMapTo(mutableSetOf()) { event -> Phase.entries.map { key(event, it) } }
        return keys.filterTo(mutableSetOf()) { !it.startsWith(COMET_PREFIX) || it in kept }
    }

    /**
     * How long after a comet's goodbye a return is not news by itself.
     *
     * Whether a comet is listed is a hard edge at the user's threshold, and a
     * comet's brightness wanders across it: one estimate a little bright, the
     * next a little faint. Each crossing used to be a notice - a goodbye on
     * the way out, a fresh announcement on the way back - up to twice a day
     * for one comet. A fortnight is longer than any such run of estimates,
     * and short against the months a comet worth seeing stays one.
     */
    const val COMET_COMEBACK_HOLD_MILLIS: Long = 14 * 24 * 60 * 60 * 1000L

    /**
     * How far inside the threshold a comet must now be, in magnitudes, to be
     * announced again within [COMET_COMEBACK_HOLD_MILLIS] of its goodbye.
     *
     * One magnitude: twice the slack the calendar already allows at the edge,
     * and more than an estimate's ordinary scatter, so a comet that clears it
     * has brightened rather than been measured differently.
     */
    const val COMET_COMEBACK_MARGIN: Double = 1.0

    /**
     * Whether a comet listed now may be announced, given when its goodbye was
     * said.
     *
     * Always, if it never had one or had it long enough ago. Within
     * [COMET_COMEBACK_HOLD_MILLIS], only if it is at least
     * [COMET_COMEBACK_MARGIN] brighter than [threshold] - that is, it has
     * brightened by that much since it fell below the threshold - which is
     * the "unless it brightens again" the goodbye promises.
     *
     * @param magnitude the comet's on its best night, or null when none can be
     *   worked out, which is no evidence of brightening.
     */
    fun mayAnnounceAgain(fadedAt: Long?, now: Long, magnitude: Double?, threshold: Double): Boolean {
        if (fadedAt == null || now - fadedAt >= COMET_COMEBACK_HOLD_MILLIS) return true
        return magnitude != null && magnitude <= threshold - COMET_COMEBACK_MARGIN
    }

    /** The goodbyes still recent enough to hold a comet back. */
    fun recentFades(faded: Map<String, Long>, now: Long): Map<String, Long> =
        faded.filterValues { now - it < COMET_COMEBACK_HOLD_MILLIS }

    private val COMET_PREFIX = "${EventKind.Comet}|"
}
