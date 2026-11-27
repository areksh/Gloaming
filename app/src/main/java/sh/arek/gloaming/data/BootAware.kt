package sh.arek.gloaming.data

import android.content.Context
import android.content.SharedPreferences
import android.os.UserManager
import java.io.File
import kotlin.math.roundToInt

/**
 * Which storage the app uses, and whether it may run yet.
 *
 * Android splits app storage in two. Credential-encrypted storage is the
 * default and is cryptographically unavailable until the device is first
 * unlocked after a boot. Device-encrypted storage is available immediately.
 *
 * That distinction matters here because GrapheneOS can reboot on a timer: after
 * one of those reboots the device sits at the lock screen, and an app whose
 * data and scheduler live in credential-encrypted storage is simply asleep
 * until someone picks the phone up. For a four-hour reboot interval that is
 * most of a night.
 *
 * The split adopted:
 *
 * - **Caches** (manifest, status, grid) always live in device-encrypted
 *   storage. They are public data fetched from a public endpoint, so there is
 *   nothing to protect.
 * - **Alert state**, as far as the widget shows it, likewise: the aurora
 *   reading (a probability, when it was taken, whether it failed) and the
 *   latch and last alert that decide the next one. The rest of the alert
 *   state is made from the position and follows the poll's settings: see
 *   below.
 * - **Settings used by the poll** live in device-encrypted storage only when
 *   before-unlock alerting is switched on, and then carry the observer's
 *   *grid cell* rather than the position typed in.
 * - **Tonight's outlook** (one sentence, when it was written, the end of the
 *   night it describes, the check it was decided against, and the observer's
 *   1-degree *grid cell* as the place it is about) follows those settings:
 *   device-encrypted only while before-unlock alerting is on, so the widget
 *   can quote it before first unlock, and otherwise credential-encrypted. See
 *   [outlookPartition]; turning the option off clears the device-encrypted
 *   copy with the mirror.
 * - **The location cadence and when the position was last refreshed** are
 *   ordinary settings, kept beside the precise position in
 *   credential-encrypted storage (the mirror carries a copy, like the rest of
 *   the settings). Only the background location alarm reads
 *   them, and that only runs while unlocked.
 * - **The kept Tonight** (`tonight-snapshot.json`: the night's list, keyed by
 *   the observer's grid cell and the end of the night, so it is never shown
 *   for another place) is derived from the precise position, so it lives in
 *   credential-encrypted `filesDir` and never in device-encrypted storage.
 *   Backups exclude it.
 * - **The precise position** never leaves credential-encrypted storage, and
 *   nor does the cloud reading taken at it - see [weatherCacheContext].
 * - **The rest of the alert state** is made from the position: the pass
 *   last announced and the pass being followed, by catalogue number and the
 *   instant each peaks or rises here; what has been announced and what has
 *   been written to the calendar, keyed by instants some of which are worked
 *   out here; a verdict waiting to be given, with the cloud there; when each
 *   channel last spoke; and the pollers' bookmarks, each with a fingerprint
 *   of the position to about a kilometre and the settings that poller
 *   reads. It is kept wherever the poll's settings are, by
 *   [alertStateBesidePosition]: credential-encrypted with before-unlock
 *   alerting off, where no check runs before unlock to want it;
 *   device-encrypted with it on, where the position it is made from is the
 *   one the mirror beside it holds.
 *
 *   It moves with the option, because it is what stops the app announcing
 *   everything again and writing the calendar twice (see [saveSettings]).
 *   Switched off, all of it goes back beside the position. Switched on, it
 *   comes to the device-encrypted store, though it was made at the precise
 *   position - which the option's description says - less the pass and its
 *   instants, the verdict and the bookmarks, which are dropped unless the
 *   exact position was chosen too, and are taken out again if that choice
 *   is withdrawn. What does come across, and stays, is what was announced
 *   and synced and when each channel last spoke. Some of those keys carry
 *   an instant worked out at the precise position (noctilucent cloud, an
 *   eclipse's local maximum, an occultation), and such an instant places
 *   the observer about as closely as a pass's would. They are kept all the
 *   same, because without them every notice is given again and every
 *   calendar entry written twice, and the option's description says they
 *   are there. A pass is not announced twice for want of the record of it:
 *   the channel's own last-alert instant comes across, and its shortest
 *   interval is as long as the longest lead.
 *
 *   Each bookmark's fingerprint is keyed with a random salt kept in the same
 *   store ([PreferencesBookmarkSalt]). Kept beside the fingerprint the salt
 *   hides nothing, and it is not what protects the position: where the
 *   bookmark is kept is.
 *
 * **What is still readable before first unlock with the option off.** Not
 * nothing, and the first two are made from the precise position:
 *
 * - the journal (`Graph.journal`, device-encrypted so that a wake before
 *   unlock can write to it): each pass check by catalogue number, name and
 *   the minute it peaks here, each calendar notice by kind, title and
 *   minute, and each verdict given from a notification, with the
 *   probability and the cloud it was given under;
 * - the verdict log (`Graph.verdicts`, beside it): for an aurora alert, the
 *   cloud cover and the probability at the position the poll read; for a
 *   pass, the satellite's name, how high it peaked here, and when the alert
 *   went out; for a calendar notice, its title and when. A known
 *   satellite's elevation at a known time narrows the observer to two small
 *   patches of ground, which is why the journal leaves the elevation out;
 *   this file has it. And the cloud reading taken at the precise position,
 *   which is kept out of the cache there, is in both files figure by
 *   figure for the aurora alerts answered;
 * - what the widget shows of the alert state: the aurora probability at the
 *   observer's grid cell, when it was read, the last alert, and whether the
 *   reading came from AuroraWatch UK, which says the observer is in the UK;
 * - the wake record (times only), the flag for this option, and the public
 *   caches;
 * - and a cloud reading at the whole degree, written to the cache there by
 *   a forecast that was asked for with the option on and arrived after it
 *   was switched off. It stays until the settings are next saved, which
 *   clears that cache while the option is off.
 *
 * And with the option on but the whole degree kept, for as long as nothing
 * overwrites it: a pass followed from a notification that was posted before
 * the switch, a record written by a check whose process ended before it
 * could be cleared up after ([clearingAfterACoarsening]), or a cloud reading
 * that was asked for at the exact position and arrived after the switch,
 * each made at the exact position.
 *
 * Whether the journal and the verdict log move beside the position as the
 * alert state's records have is not settled. Nothing here should be read as
 * saying that no trace of the position can be found before first unlock.
 */
object BootAware {

    /** Storage that survives a reboot without needing the user's credential. */
    fun deviceContext(context: Context): Context =
        context.applicationContext.createDeviceProtectedStorageContext()

    /** True once the user has unlocked since boot. */
    fun isUnlocked(context: Context): Boolean =
        context.getSystemService(UserManager::class.java)?.isUserUnlocked ?: true

    /**
     * Whether before-unlock alerting is enabled.
     *
     * Read from device-encrypted storage because it has to be answerable in
     * exactly the state where the other store cannot be opened.
     */
    fun beforeUnlockEnabled(context: Context): Boolean =
        PreferencesSettingsStore(devicePreferences(context)).read().alertsBeforeUnlock

    /**
     * Whether a scheduled poll can do anything right now.
     *
     * Before first unlock without the option enabled there is no location to
     * read and no settings to obey, so the wake reschedules and does nothing.
     */
    fun canPollNow(context: Context): Boolean =
        isUnlocked(context) || beforeUnlockEnabled(context)

    /**
     * Persists settings to the right places.
     *
     * The precise position goes to credential-encrypted storage. The mirror in
     * device-encrypted storage is written only when before-unlock alerting is
     * on, and is reduced to the grid cell first. Turning the option off clears
     * that mirror rather than leaving a stale copy behind, which would keep the
     * data at the weaker protection after the user opted out of it.
     */
    fun saveSettings(context: Context, settings: UserSettings) {
        // All of it as one step, to another save as much as to anything that
        // reads the alert state: see PreferencesAlertStateStore.switching.
        // Settings are saved from the screen and from the background location
        // refresh, on different threads. Each save reads how the option stood,
        // writes how it stands now and moves the alert state's records to
        // match; two at once, each in the other's middle, left the flag one
        // way and the records the other.
        PreferencesAlertStateStore.switching {
            PreferencesSettingsStore(credentialPreferences(context)).write(settings)

            val mirror = PreferencesSettingsStore(devicePreferences(context))
            // Read before it is overwritten: coarsening the mirror has to take
            // the cloud reading with it, and only the old value says whether
            // the reading was taken at a finer position than the new one
            // allows.
            val before = mirror.read()
            val wasOn = before.alertsBeforeUnlock
            val wasPrecise = before.preciseLocationBeforeUnlock
            val toMirror = mirrorOf(settings)
            if (wasPrecise && toMirror?.preciseLocationBeforeUnlock != true) {
                FileWeatherCache(File(deviceContext(context).filesDir, CACHE_DIRECTORY)).clear()
            }
            if (toMirror == null) {
                mirror.clear()
                // The held outlook names the grid cell, so it goes with the mirror.
                PreferencesOutlookStore(devicePreferences(context)).clear()
                // The cloud reading goes with it. It was taken at the mirror's
                // whole degree, so leaving it would keep a position in the
                // weaker store after the user opted out of having one there -
                // the same reason the mirror itself is cleared rather than
                // left stale.
                FileWeatherCache(File(deviceContext(context).filesDir, CACHE_DIRECTORY)).clear()
                // The flag itself must survive, or the next locked wake cannot
                // tell that the user turned the option off rather than never
                // set it.
                mirror.write(UserSettings(alertsBeforeUnlock = false))
                // The mirror's flag says which store the alert state's
                // records belong in, so they move in the same step.
                rehomeAlertState(context, wasOn, wasPrecise, toMirror)
            } else {
                // Switched on, the records first and the flag after. Both are
                // in the one file, and the flag written first could reach the
                // disk by itself: a process ended there would start with the
                // option on and the records in the other store, where
                // nothing looks for them. The other way about, a start
                // between the two finds the option off and the records
                // somewhere the store knows to fetch them from.
                rehomeAlertState(context, wasOn, wasPrecise, toMirror)
                mirror.write(toMirror)
                // And where that made the kept position coarser, counted
                // again now that the flag says so: see noteCoarsening.
                if ((!wasOn || wasPrecise) && !toMirror.preciseLocationBeforeUnlock) {
                    PreferencesAlertStateStore.noteCoarsening()
                }
            }
        }
    }

    /**
     * Saves the settings as [change] makes them from what is stored now, or
     * not at all where it answers null. True where they were saved.
     *
     * For anything that changes a setting or two some time after it read
     * them: the background location refresh, which takes up to twenty seconds
     * to find a position. Saved as the copy it read with the position
     * changed, it put back whatever the screen had changed in between -
     * before-unlock alerting switched off, among them, which came back on
     * behind a screen that showed it off. The read, the change and the save
     * are one step here ([PreferencesAlertStateStore.switching]).
     */
    fun updateSettings(context: Context, change: (UserSettings) -> UserSettings?): Boolean =
        PreferencesAlertStateStore.switching {
            val stored = PreferencesSettingsStore(credentialPreferences(context)).read()
            val next = change(stored) ?: return@switching false
            saveSettings(context, next)
            true
        }

    /**
     * Runs a check, and afterwards takes out of the device-encrypted store
     * whatever it wrote there that the position kept there no longer allows.
     *
     * A check takes seconds. One that was running when the kept position was
     * made coarser - before-unlock alerting switched on with the whole
     * degree, or the exact position given up - worked out its pass and its
     * verdict at the finer position, and writes them after the clear-out
     * that switch made. So whoever runs a check runs it through here: where
     * a clear-out happened meanwhile, it is made again.
     */
    suspend fun <T> clearingAfterACoarsening(context: Context, check: suspend () -> T): T {
        val before = PreferencesAlertStateStore.coarsenings
        try {
            return check()
        } finally {
            if (PreferencesAlertStateStore.coarsenings != before) {
                runCatching {
                    val mirror = PreferencesSettingsStore(devicePreferences(context)).read()
                    if (mirror.alertsBeforeUnlock && !mirror.preciseLocationBeforeUnlock) {
                        PreferencesAlertStateStore.forgetWhatPlaces(devicePreferences(context))
                    }
                }
            }
        }
    }

    /**
     * What belongs in device-encrypted storage, or null if nothing should.
     *
     * The position is rounded to the grid's own resolution first: the lookup
     * rounds to whole degrees anyway, so alerting loses nothing while what sits
     * in the weaker store is a region rather than an address.
     *
     * Rounded, not converted to a [GridCell]'s coordinates. The cell numbers a
     * column from 0 to 359, and storing that as a longitude put every user west
     * of Greenwich at, say, 357 - which the aurora lookup wraps and does not
     * notice, but which the cloud forecast rejects outright and which would put
     * Edinburgh in Kazakhstan for anything that compares longitudes. This stays
     * a real longitude; `GridCell.of` does the wrapping where the grid needs it.
     */
    fun mirrorOf(settings: UserSettings): UserSettings? {
        val latitude = settings.latitude
        val longitude = settings.longitude
        if (!settings.alertsBeforeUnlock || latitude == null || longitude == null) return null
        // Asked for explicitly, and only worth asking for because of passes:
        // see UserSettings.preciseLocationBeforeUnlock.
        if (settings.preciseLocationBeforeUnlock) return settings
        return settings.copy(
            latitude = latitude.roundToInt().toDouble(),
            longitude = longitude.roundToInt().toDouble(),
        )
    }

    /**
     * Where the cloud reading may be kept.
     *
     * The reading records where the user was, at the rounded position the
     * request carried - two decimal places, about a kilometre. That is far
     * finer than the whole degree the settings mirror is reduced to, so it
     * cannot simply sit in device-encrypted storage with the caches: doing so
     * would put a kilometre-precise position where a phone that has not been
     * unlocked since boot will hand it over, which is exactly what the split
     * exists to prevent.
     *
     * So it follows the settings it was taken from. With before-unlock alerting
     * off, the poll reads the precise position and the reading belongs in
     * credential-encrypted storage; a locked poll does not run in that
     * configuration anyway. With it on, the poll reads the whole-degree mirror,
     * the request carries no more than that, and the reading is no more
     * revealing than the mirror already beside it. The screen holds the
     * precise position, so [weatherFor] reduces whatever it asks with to the
     * mirror's too.
     */
    fun weatherCacheContext(context: Context): Context =
        if (beforeUnlockEnabled(context)) {
            deviceContext(context)
        } else {
            context.applicationContext
        }

    /**
     * The cloud source every caller uses, the screen included.
     *
     * Where the reading is kept in device-encrypted storage, every position
     * that reaches it - to fetch, to keep, or to read back - is first reduced
     * by [mirrorOf], the same rule the settings mirror beside it is reduced by.
     * The pollers already ask at the mirror's position; the screen asks at the
     * precise one, and without this it put a reading taken at about a
     * kilometre into the weaker store, and flipped the cache between the two
     * keys so each fetched again.
     *
     * @param mirror the device-encrypted settings where the reading is kept
     *   there (see [weatherCacheContext]), or null where it is kept in
     *   credential-encrypted storage and the precise position is allowed.
     */
    fun weatherFor(source: WeatherSource, mirror: UserSettings?): WeatherSource =
        if (mirror == null) {
            source
        } else {
            PlacedWeather(source) { latitude, longitude ->
                // Null only where the mirror says before-unlock alerting is
                // off, which contradicts the cache being here: ask nothing.
                val kept = mirrorOf(mirror.copy(latitude = latitude, longitude = longitude))
                val keptLatitude = kept?.latitude
                val keptLongitude = kept?.longitude
                if (keptLatitude == null || keptLongitude == null) null else keptLatitude to keptLongitude
            }
        }

    /** The settings mirror, where the cloud reading is kept beside it; see [weatherFor]. */
    fun weatherMirror(context: Context): UserSettings? =
        if (beforeUnlockEnabled(context)) PreferencesSettingsStore(devicePreferences(context)).read() else null

    /**
     * Where the part of the alert state that is made from the position is
     * kept: the store [pollSettings] reads from, since it is made from the
     * position in those settings. Null where that store cannot be opened -
     * before first unlock, with before-unlock alerting off - which is also
     * when nothing wants it. See [PreferencesAlertStateStore].
     */
    fun alertStateBesidePosition(context: Context): SharedPreferences? = when {
        beforeUnlockEnabled(context) -> devicePreferences(context)
        isUnlocked(context) -> credentialPreferences(context)
        else -> null
    }

    /**
     * Keeps the position-made part of the alert state where the settings
     * being saved say it belongs. Under the same lock as the mirror's write,
     * and on which side of it depends on the direction: see [saveSettings].
     *
     * - Before-unlock alerting switched off: it goes to the
     *   credential-encrypted store, whole.
     * - Switched on: it comes to the device-encrypted store, so that what has
     *   been announced and written to the calendar is not done again - the
     *   option's description says as much. Less what places the observer
     *   more closely than the position now kept there: a pass's instants and
     *   a verdict's cloud are dropped unless the exact position was chosen
     *   too.
     * - Left on with the kept position made coarser: the same is taken out
     *   of the device-encrypted store, for the same reason.
     *
     * Called under [PreferencesAlertStateStore.switching], with the read of
     * how the option stood and the mirror's write, so that nothing reads the
     * alert state between the flag changing and the records arriving, and no
     * other save decides from a flag this one is about to change. A check already running when the switch is
     * thrown writes its answer afterwards, to the new place, on top of what
     * was moved; what it must not leave there is dealt with by
     * [clearingAfterACoarsening].
     */
    private fun rehomeAlertState(context: Context, wasOn: Boolean, wasPrecise: Boolean, toMirror: UserSettings?) {
        val device = devicePreferences(context)
        val isOn = toMirror != null
        val precise = toMirror?.preciseLocationBeforeUnlock == true
        when {
            wasOn && !isOn -> PreferencesAlertStateStore.rehome(from = device, to = credentialPreferences(context))
            !wasOn && isOn -> PreferencesAlertStateStore.rehome(
                from = credentialPreferences(context),
                to = device,
                withWhatPlaces = precise,
            )
            isOn && wasPrecise && !precise -> PreferencesAlertStateStore.forgetWhatPlaces(device)
        }
    }

    /** Settings for the polling path, from whichever store is authoritative. */
    fun pollSettings(context: Context): SettingsStore =
        if (beforeUnlockEnabled(context)) {
            PreferencesSettingsStore(devicePreferences(context))
        } else {
            PreferencesSettingsStore(credentialPreferences(context))
        }
    /**
     * Where tonight's outlook may be kept, or null where it cannot be read.
     *
     * The outlook names the observer's grid cell, so it follows the settings
     * mirror: device-encrypted only while before-unlock alerting is on, which
     * is also the only time the widget reads it before first unlock, and
     * otherwise credential-encrypted beside the precise position. That store
     * cannot be opened before first unlock, so with the option off a locked
     * phone has no outlook to read rather than an exception.
     */
    fun outlookPartition(beforeUnlock: Boolean, unlocked: Boolean): StoragePartition? = when {
        beforeUnlock -> StoragePartition.Device
        unlocked -> StoragePartition.Credential
        else -> null
    }

    /** Tonight's outlook, from the store [outlookPartition] chooses now. */
    fun outlookStore(context: Context): OutlookStore =
        when (outlookPartition(beforeUnlockEnabled(context), isUnlocked(context))) {
            StoragePartition.Device -> PreferencesOutlookStore(devicePreferences(context))
            StoragePartition.Credential -> PreferencesOutlookStore(credentialPreferences(context))
            null -> NothingHeld
        }

    /** Where the cached documents live under whichever store holds them. */
    const val CACHE_DIRECTORY = "sky"
}

/** The two halves of app storage; see [BootAware]. */
enum class StoragePartition { Device, Credential }
