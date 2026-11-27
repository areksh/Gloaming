package sh.arek.gloaming.work

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import kotlin.random.Random
import sh.arek.gloaming.data.BootAware
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.data.wakePreferences

/**
 * Scheduling, on `AlarmManager` rather than `WorkManager`.
 *
 * `WorkManager` keeps its queue in credential-encrypted storage and is not
 * Direct Boot aware, so nothing it schedules runs until the device has been
 * unlocked at least once. On a phone set to reboot every few hours that means
 * no alerts for most of a night. `AlarmManager` with a Direct Boot aware
 * receiver runs regardless.
 *
 * The alarm is inexact. `setAndAllowWhileIdle` fires through Doze without the
 * exact-alarm permission, which is reserved for alarm clocks and calendars; the
 * design never needs a precise moment, only a wake that actually happens.
 */
object PollAlarm {

    private const val REQUEST_CODE = 1

    /** How far either side of the requested interval a wake may land. */
    private const val SPREAD_DIVISOR = sh.arek.gloaming.domain.Delivery.JITTER_DIVISOR

    /** However short the request, the wake is still in the future. */
    private const val MINIMUM_DELAY_MILLIS = 30_000L

    /**
     * The soonest a *provisional* wake may come, whatever the poll interval.
     *
     * PollReceiver arms one before it does any work, so that a process death
     * between there and the real reschedule cannot end the schedule. That makes
     * it the alarm a failing phone retries at - and armed at the poll interval,
     * a phone set to two minutes retried a killed poll every two minutes,
     * repeating the work that had just been killed and never getting far enough
     * to record anything. It ran for hours at 95% CPU and finished no pass check
     * at all.
     *
     * Fifteen minutes is the app's own default interval: long enough that a
     * struggling phone stops stampeding, short enough that a recovery still
     * happens within a night.
     */
    private const val PROVISIONAL_FLOOR_MINUTES = 15

    /**
     * What the provisional wake asks for, given the interval in the settings.
     *
     * Never sooner than the floor, never later than the schedule already is: a
     * phone that polls twice a day should not be dragged awake by a safety net.
     */
    fun provisionalMinutes(intervalMinutes: Int): Int =
        maxOf(intervalMinutes, PROVISIONAL_FLOOR_MINUTES)

    /**
     * Whether there should be a wake at all.
     *
     * One answer, asked by everything that arms the alarm: opening the app,
     * the boot receiver, a check from the screen, and the poll itself on its
     * way out. Each used to decide for itself, and two of them did not ask: a
     * check from the screen and the end of a poll armed the next wake whatever
     * the settings, so one pull to refresh with alerts off started a chain of
     * wakes that each found alerts disabled, until the next reboot.
     *
     * The rule is what the pollers do, and has to stay that. With alerts off
     * the aurora poll answers "alerts disabled" and the pass and calendar
     * checks go dormant whatever their own switches say, so there is nothing a
     * wake could do. If those switches ever come to stand on their own, this
     * is the line that has to change with them.
     */
    fun wanted(settings: UserSettings): Boolean = settings.alertsEnabled

    /**
     * What the alarm should be once a check has finished: the minutes to arm
     * it for, or null for no alarm.
     *
     * @param settings as they stand now, read after the check and not before
     *   it. A check takes up to three quarters of a minute, and alerts
     *   switched off in that time must stay off.
     * @param outcome what the check found, or null if it never returned.
     */
    fun afterCheck(settings: UserSettings, outcome: RefreshOutcome?): Int? {
        if (!wanted(settings)) return null
        return outcome?.nextWakeMinutes(settings.pollIntervalMinutes) ?: settings.pollIntervalMinutes
    }

    /**
     * The next wake for a phone that has not been unlocked since it started,
     * with before-unlock alerting off: six hours.
     *
     * Such a phone can do nothing until it is unlocked - the settings and the
     * position are in credential-encrypted storage - and unlocking it
     * delivers `BOOT_COMPLETED`, on which [BootReceiver] arms the real
     * schedule from the settings it can read by then. This wake is only the
     * backstop if that does not happen. At the provisional fifteen minutes it
     * was some thirty wakes on a phone left locked overnight, each of which
     * could do nothing; six hours is the pass poller's dormant interval, the
     * app's own figure for "look again rather than not at all".
     */
    const val LOCKED_WAKE_MINUTES = 6 * 60

    /**
     * What the alarm should be once a wake has finished: [afterCheck] for one
     * that polled, and [LOCKED_WAKE_MINUTES] for one skipped because the
     * phone is locked and before-unlock alerting is off.
     *
     * The skipped one cannot read the settings - they are in
     * credential-encrypted storage, and reading them throws - so it does not
     * try. It used to, and the throw left the provisional wake record
     * incomplete: each such wake then reported the one before it as killed at
     * sixty seconds, and the provisional fifteen minutes stood whatever the
     * interval.
     *
     * @param skippedLocked the wake was skipped for that reason, and the
     *   phone is still locked as it ends.
     * @param settings read only for a wake that polled, after the poll.
     */
    fun afterWake(skippedLocked: Boolean, settings: () -> UserSettings, outcome: RefreshOutcome?): Int? =
        if (skippedLocked) LOCKED_WAKE_MINUTES else afterCheck(settings(), outcome)

    /** What opening the app does about the wake. See [onOpen]. */
    sealed interface OnOpen {
        /** Alerts are off: nothing is armed. */
        data object Nothing : OnOpen

        /** Arm for this elapsed-realtime instant. */
        data class At(val elapsedMillis: Long) : OnOpen

        /** No usable record: arm the flat interval, as a first run does. */
        data class Fresh(val minutes: Int) : OnOpen
    }

    /**
     * What opening the app should do about the wake.
     *
     * Opening the app is there to make sure a schedule exists - on a first
     * run, after a force stop, or wherever the chain was lost - and not to
     * push back one that does. It used to arm the flat interval on every open
     * and every rotation, and what that replaced could be a wake asked for two
     * minutes out to announce a pass: the alert moved to a quarter of an hour
     * later, or half an hour as inexact alarms land, and past the peak.
     *
     * So it arms again, every time, for the moment the last [schedule] asked
     * for - or half a minute from now, if that moment has gone. Arming an
     * alarm for the time it is already set for changes nothing, so a wake that
     * is pending stays where it was; one that has gone, which nothing on the
     * device can be asked about reliably, is put back; and one long past its
     * time - an alarm app standby is sitting on, which it has deferred by a
     * year - is brought back to now.
     *
     * Not "is a wake pending?" and arm only if not. The only way to ask is
     * whether the alarm's PendingIntent exists, and on Android 14 and below a
     * force stop takes the app's alarms and leaves those records behind: the
     * very case this is for read as pending, and the schedule stayed dead.
     *
     * A record from before this boot is no use - elapsed realtime starts again
     * at zero, and its target would read as days ahead - and neither is one
     * whose target is further off than its own request could have put it. The
     * boot receiver arms afresh after a reboot in any case, so either way the
     * answer is the fresh interval, which is what opening the app always did.
     *
     * @param lastArmed [lastArmed], the record every [schedule] leaves.
     * @param nowElapsedMillis `SystemClock.elapsedRealtime()`.
     * @param bootInstantMillis wall clock less elapsed realtime, now; see
     *   [WakeRecord.bootInstantMillis].
     */
    fun onOpen(
        settings: UserSettings,
        lastArmed: WakeRecord?,
        nowElapsedMillis: Long,
        bootInstantMillis: Long,
    ): OnOpen {
        if (!wanted(settings)) return OnOpen.Nothing
        val record = lastArmed ?: return OnOpen.Fresh(settings.pollIntervalMinutes)
        val target = record.targetElapsedMillis ?: return OnOpen.Fresh(settings.pollIntervalMinutes)
        val sameBoot =
            kotlin.math.abs(bootInstantMillis - record.bootInstantMillis) <= WakeAudit.SAME_BOOT_MILLIS
        val possible = target - nowElapsedMillis <= longestDelayMillis(record.askedMinutes)
        if (!sameBoot || !possible) return OnOpen.Fresh(settings.pollIntervalMinutes)
        return OnOpen.At(maxOf(target, nowElapsedMillis + MINIMUM_DELAY_MILLIS))
    }

    /** Does what [onOpen] says, from the clocks and the record as they are now. */
    fun armOnOpen(context: Context, settings: UserSettings) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val lastArmed = lastArmed(context)
        when (
            val arm = onOpen(
                settings,
                lastArmed,
                nowElapsed,
                bootInstantMillis = System.currentTimeMillis() - nowElapsed,
            )
        ) {
            OnOpen.Nothing -> Unit
            is OnOpen.Fresh -> schedule(context, arm.minutes)
            is OnOpen.At -> scheduleAt(context, arm.elapsedMillis, lastArmed)
        }
    }

    /** What the last [schedule] asked for and when, or null if that cannot be read. */
    fun lastArmed(context: Context): WakeRecord? =
        runCatching { WakeRecordStore(wakePreferences(context)).read() }.getOrNull()

    /** Arms or cancels the alarm as [afterCheck] says. */
    fun rearm(context: Context, settings: UserSettings, outcome: RefreshOutcome?) {
        val minutes = afterCheck(settings, outcome)
        if (minutes == null) cancel(context) else schedule(context, minutes)
    }

    /**
     * Arms or cancels the alarm as [afterWake] says, at the end of a wake.
     * An alarm armed here replaces the provisional wake's record with a
     * complete one.
     */
    fun rearmAfterWake(
        context: Context,
        skippedLocked: Boolean,
        settings: () -> UserSettings,
        outcome: RefreshOutcome?,
    ) {
        val minutes = afterWake(skippedLocked, settings, outcome)
        if (minutes == null) cancel(context) else schedule(context, minutes)
    }

    /**
     * Queues the next poll.
     *
     * Uses elapsed-realtime rather than wall-clock so a timezone change or an
     * NTP correction cannot push the next wake hours away.
     *
     * Leaves the record [WakeAudit] reads on the next wake. It is written here,
     * by every caller, rather than by the poll alone - the button reschedules
     * after a manual check, the boot receiver reschedules after a reboot, and
     * the settings screen reschedules when alerting is switched on. A record
     * left behind by the poll alone would be measured against an alarm one of
     * those had since replaced, and a wake correctly delivered at twelve hours
     * would be reported as one asked for at thirty minutes and hours late.
     *
     * @param pollInFlight true only for the provisional wake armed at the top
     *   of `PollReceiver`, where a poll is about to run and has not yet
     *   finished. Everything else is scheduling from a standing start with
     *   nothing in flight, so the record it leaves is complete.
     */
    fun schedule(context: Context, intervalMinutes: Int, pollInFlight: Boolean = false) {
        val elapsed = SystemClock.elapsedRealtime()
        val triggerAt = elapsed + delayMillis(intervalMinutes)

        alarmManager(context)?.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            triggerAt,
            pendingIntent(context),
        )

        val now = System.currentTimeMillis()
        WakeRecordStore(wakePreferences(context)).write(
            WakeRecord(
                atMillis = now,
                askedMinutes = intervalMinutes,
                complete = !pollInFlight,
                bootInstantMillis = now - elapsed,
                targetElapsedMillis = triggerAt,
            ),
        )
    }

    /**
     * Arms the wake for an instant [onOpen] chose.
     *
     * The record is left as it is when the instant is the one it already
     * names: that is the same wake armed again, and the record is what the
     * next poll measures its own lateness and completeness by. A new instant
     * is a new wake, recorded as one.
     */
    private fun scheduleAt(context: Context, triggerAtElapsed: Long, lastArmed: WakeRecord?) {
        alarmManager(context)?.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            triggerAtElapsed,
            pendingIntent(context),
        )
        if (lastArmed?.targetElapsedMillis == triggerAtElapsed) return

        val elapsed = SystemClock.elapsedRealtime()
        val now = System.currentTimeMillis()
        WakeRecordStore(wakePreferences(context)).write(
            WakeRecord(
                atMillis = now,
                // Whole minutes, rounded up, which is what the record holds.
                askedMinutes = ((triggerAtElapsed - elapsed + 59_999L) / 60_000L).toInt().coerceAtLeast(1),
                complete = true,
                bootInstantMillis = now - elapsed,
                targetElapsedMillis = triggerAtElapsed,
            ),
        )
    }

    /**
     * How long until the next wake, jittered.
     *
     * Jitter is here to stop every install waking on the same boundary and
     * arriving at the CDN together, and that is all it is for. It used to be
     * added to the interval rather than spread around it, which quietly made
     * every wake up to a quarter later than asked for - on top of the batching
     * window the system already attaches to an inexact alarm, and in an app
     * whose one complaint is that checks arrive late. Spreading either side
     * de-aliases installs just as well and leaves the average where the policy
     * put it.
     *
     * @param random injected so the spread can be exercised without waiting for
     *   a distribution to show itself.
     */
    fun delayMillis(intervalMinutes: Int, random: Random = Random): Long {
        val period = intervalMinutes.coerceAtLeast(1) * 60_000L
        val spread = (period / SPREAD_DIVISOR).coerceAtLeast(1)
        return (period + random.nextLong(-spread, spread + 1)).coerceAtLeast(MINIMUM_DELAY_MILLIS)
    }

    /** The furthest [delayMillis] can put a wake asked for [intervalMinutes]. */
    private fun longestDelayMillis(intervalMinutes: Int): Long {
        val period = intervalMinutes.coerceAtLeast(1) * 60_000L
        val spread = (period / SPREAD_DIVISOR).coerceAtLeast(1)
        return (period + spread).coerceAtLeast(MINIMUM_DELAY_MILLIS)
    }

    /**
     * Takes the alarm down, and the PendingIntent with it.
     *
     * Nothing asks whether that PendingIntent exists any more - see [onOpen]
     * for why the answer cannot be trusted - but one left behind is still a
     * record of a wake that will not come.
     */
    fun cancel(context: Context) {
        val pending = pendingIntent(context)
        alarmManager(context)?.cancel(pending)
        pending.cancel()
    }

    private fun alarmManager(context: Context): AlarmManager? =
        context.getSystemService(AlarmManager::class.java)

    /**
     * The alarm is registered against device-protected storage so it can be
     * rebuilt and fired before the user unlocks.
     */
    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        BootAware.deviceContext(context),
        REQUEST_CODE,
        Intent(context.applicationContext, PollReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
