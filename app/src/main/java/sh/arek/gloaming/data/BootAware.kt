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
 * - **Alert state** likewise, but for the pollers' bookmarks below. It began
 *   as timestamps, a probability and a latch, with nothing in it to protect,
 *   and has since grown things that are made from the position: see "Not yet
 *   so" at the end.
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
 * - **The pollers' bookmarks** are part of the alert state and are made from
 *   the position: when the pass and the calendar checks are next due, each
 *   with a fingerprint of what that was worked out from
 *   (`passCheckFingerprint`, `eventCheckFingerprint`), which is the position
 *   to a hundredth of a degree - about a kilometre - and the settings that
 *   poller reads. They are kept wherever the poll's settings are, by
 *   [bookmarkPreferences]: credential-encrypted with before-unlock alerting
 *   off, where no check runs before unlock to want them; device-encrypted
 *   with it on, where the position they are made from is the one the mirror
 *   beside them already holds - the grid cell, or the position as typed
 *   where the user chose to keep that there. Turning the option off takes
 *   them out of the device-encrypted store with the mirror, and so does
 *   making the mirror's position coarser.
 *
 *   Each fingerprint is keyed with a random salt kept in the same store
 *   ([PreferencesBookmarkSalt]). Kept beside the fingerprint the salt hides
 *   nothing, and it is not what protects the position: where the bookmark is
 *   kept is.
 *
 * **Not yet so.** The rest of the alert state is device-encrypted whatever
 * the option says, and with the option off these parts of it are made from
 * the precise position all the same, as they have been since they were
 * added:
 *
 * - the pass last announced and the pass being followed: a catalogue number
 *   with the instant it peaks or rises here (`lastPassPeakAt`,
 *   `lastPassCatalogue`, `followingCatalogue`, `followingPeakAt`,
 *   `followingRisesAt`). Set against the public elements those place the
 *   observer far more closely than a grid cell;
 * - the keys of what has been announced (`announcedEvents`), which carry an
 *   event's instant, and for some kinds - noctilucent cloud, a solar
 *   eclipse's local maximum, an occultation - that instant is worked out at
 *   the observer's position;
 * - a pending verdict (`pendingVerdict`), which carries the cloud cover
 *   there and how high the display stood;
 * - and, coarser, the aurora probability at the observer's grid cell.
 *
 * Whether those move beside the position too, or the rule is drawn round
 * them, is not settled. Nothing here should be read as saying that no trace
 * of the position can be found before first unlock with the option off.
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
        PreferencesSettingsStore(credentialPreferences(context)).write(settings)

        val mirror = PreferencesSettingsStore(devicePreferences(context))
        // Read before it is overwritten: coarsening the mirror has to take the
        // cloud reading with it, and only the old value says whether the
        // reading was taken at a finer position than the new one allows.
        val wasPrecise = mirror.read().preciseLocationBeforeUnlock
        val toMirror = mirrorOf(settings)
        if (wasPrecise && toMirror?.preciseLocationBeforeUnlock != true) {
            FileWeatherCache(File(deviceContext(context).filesDir, CACHE_DIRECTORY)).clear()
            // The bookmarks kept beside the mirror were made from the finer
            // position too. Without them the next checks look again.
            PreferencesAlertStateStore.forgetBookmarks(devicePreferences(context))
        }
        if (toMirror == null) {
            mirror.clear()
            // The held outlook names the grid cell, so it goes with the mirror.
            PreferencesOutlookStore(devicePreferences(context)).clear()
            // And the pollers' bookmarks, which were made from that cell while
            // the option was on and kept here; with it off they are kept
            // beside the position. See bookmarkPreferences.
            PreferencesAlertStateStore.forgetBookmarks(devicePreferences(context))
            // The cloud reading goes with it. It was taken at the mirror's
            // whole degree, so leaving it would keep a position in the weaker
            // store after the user opted out of having one there - the same
            // reason the mirror itself is cleared rather than left stale.
            FileWeatherCache(File(deviceContext(context).filesDir, CACHE_DIRECTORY)).clear()
            // The flag itself must survive, or the next locked wake cannot tell
            // that the user turned the option off rather than never set it.
            mirror.write(UserSettings(alertsBeforeUnlock = false))
        } else {
            mirror.write(toMirror)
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
     * Where the pollers' bookmarks are kept: the store [pollSettings] reads
     * from, since a bookmark is made from the position in those settings. Null
     * where that store cannot be opened - before first unlock, with
     * before-unlock alerting off - which is also when nothing wants them.
     * See [PreferencesAlertStateStore].
     */
    fun bookmarkPreferences(context: Context): SharedPreferences? = when {
        beforeUnlockEnabled(context) -> devicePreferences(context)
        isUnlocked(context) -> credentialPreferences(context)
        else -> null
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
