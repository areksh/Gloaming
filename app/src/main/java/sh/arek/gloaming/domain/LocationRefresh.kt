package sh.arek.gloaming.domain

import sh.arek.gloaming.data.LocationCadence
import sh.arek.gloaming.data.LocationMode
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.data.isDue

/** Why a background location wake did nothing. */
enum class RefreshSkip {
    /** The position is typed in, so there is nothing to detect. */
    NotAutomatic,

    /** The cadence is answered by opening the app or by the button. */
    NotBackground,

    /** Before first unlock the settings cannot be read. */
    Locked,

    /** The background grant has been taken away since the cadence was chosen. */
    NoPermission,

    /** The wake came early; the last refresh is still within its interval. */
    NotDue,
}

/**
 * Whether and when the phone's position is refreshed with no screen open.
 *
 * Pure and clock-free: the receiver supplies the instant, the lock state and
 * the permission, so every decision it can make is a unit test here rather
 * than a night spent waiting for an alarm. ADR-0016 records why there is a
 * background refresh at all.
 */
object LocationRefresh {

    /**
     * The soonest a refresh alarm may be asked for.
     *
     * A position more than an interval old asks for "now", and the receiver
     * re-arms after every wake. Without a floor a refresh that keeps finding no
     * fix would re-arm for the past and wake the phone back to back.
     */
    private const val MINIMUM_DELAY_MILLIS = 15 * 60_000L

    private const val MILLIS_PER_HOUR = 60L * 60 * 1000

    /**
     * Why this wake should not refresh, or null if it should.
     *
     * Checked in this order, cheapest and most permanent first, so the answer
     * names the reason the user would want to know about: a cadence that does
     * not run in the background says so even when the permission is gone too.
     */
    fun skip(
        settings: UserSettings,
        unlocked: Boolean,
        backgroundPermission: Boolean,
        now: Long,
    ): RefreshSkip? = when {
        settings.locationMode != LocationMode.Automatic -> RefreshSkip.NotAutomatic
        settings.locationCadence !is LocationCadence.Every -> RefreshSkip.NotBackground
        !unlocked -> RefreshSkip.Locked
        !backgroundPermission -> RefreshSkip.NoPermission
        !settings.locationCadence.isDue(settings.locationUpdatedAt, now) -> RefreshSkip.NotDue
        else -> null
    }

    /**
     * When the next refresh should be asked for, or null if none should be.
     *
     * One interval after the last refresh, and never sooner than a quarter of
     * an hour from [now]. A position never refreshed is overdue, so it gets the
     * quarter of an hour: counting an interval from [now] instead pushed the
     * first refresh a whole interval out on every wake that found no fix and
     * on every save that re-armed it.
     */
    fun nextAt(settings: UserSettings, now: Long): Long? {
        if (settings.locationMode != LocationMode.Automatic) return null
        val cadence = settings.locationCadence as? LocationCadence.Every ?: return null
        val soonest = now + MINIMUM_DELAY_MILLIS
        val updatedAt = settings.locationUpdatedAt ?: return soonest
        return maxOf(updatedAt + cadence.hours * MILLIS_PER_HOUR, soonest)
    }

    /**
     * The soonest opening the app may arm a refresh for: no sooner than it
     * would arm the poll. See [onOpenAt].
     */
    private const val OPEN_MINIMUM_DELAY_MILLIS = 30_000L

    /**
     * When opening the app should arm the refresh alarm for, or null if the
     * settings ask for none.
     *
     * Opening the app puts back an alarm that has gone: a force stop takes it,
     * and so does the process dying part way through a refresh on a phone that
     * had not yet armed the next; nothing else put it back short of a reboot,
     * an update or a change of cadence, while the screen went on saying "every
     * six hours". There is no trustworthy way to ask whether it has gone - the
     * PendingIntent a force stop leaves behind on Android 14 and below reads
     * as pending - so it is armed every time, for the moment it was last armed
     * for, [recordedAt]. Armed again for the same moment, a pending alarm is
     * unchanged; a missing one is back.
     *
     * Not for [nextAt] worked out afresh. For a position that is overdue that
     * is a quarter of an hour from now, and arming it on every open let
     * somebody who opens the app often keep pushing the refresh off. A moment
     * already past is armed for half a minute from now instead: it was due,
     * and whatever was meant to deliver it has not.
     *
     * @param recordedAt the wall-clock moment the alarm was last armed for, or
     *   null when there is no record - a first run, or an install from before
     *   it was kept - in which case it is [nextAt], as opening the app always
     *   did.
     */
    fun onOpenAt(settings: UserSettings, recordedAt: Long?, now: Long): Long? {
        val planned = nextAt(settings, now) ?: return null
        val recorded = recordedAt ?: return planned
        return maxOf(recorded, now + OPEN_MINIMUM_DELAY_MILLIS)
    }

    /**
     * What a save from the screen should write, given what is stored now.
     *
     * The screen holds the copy it read when it was last brought forward, and
     * the background refresh may have stored a newer fix since. Saving any
     * other setting from that copy would write the older position back over
     * it. While the position is detected nobody types one, so a newer stored
     * fix is always the truer answer and keeps its place; a typed position is
     * left exactly as typed.
     */
    fun keepNewerFix(saving: UserSettings, stored: UserSettings): UserSettings {
        if (saving.locationMode != LocationMode.Automatic) return saving
        val storedAt = stored.locationUpdatedAt ?: return saving
        val savingAt = saving.locationUpdatedAt
        if (savingAt != null && savingAt >= storedAt) return saving
        return saving.copy(
            latitude = stored.latitude,
            longitude = stored.longitude,
            locationUpdatedAt = storedAt,
        )
    }
}
