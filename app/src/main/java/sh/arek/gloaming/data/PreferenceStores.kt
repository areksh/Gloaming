package sh.arek.gloaming.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Settings and alert state in plain `SharedPreferences`.
 *
 * Not `EncryptedSharedPreferences`: Jetpack Security is effectively
 * unmaintained, and this holds a location the user typed on their own device -
 * the same threat model as the rest of their phone. Encrypting it would add a
 * dependency and imply a protection it does not provide.
 *
 * These take `SharedPreferences` rather than a `Context` on purpose. Which
 * storage is in play - credential-encrypted or device-encrypted - is the whole
 * point of the split, so it is named at the call site instead of being derived
 * inside. Deriving it here once cost exactly that: calling `applicationContext`
 * on a device-protected context hands back the ordinary one, so both stores
 * quietly became the same file.
 */
const val PREFERENCES_FILE = "gloaming"

/** The wake record's own file. See [wakePreferences]. */
const val WAKE_FILE = "wake"

private const val KEY_LATITUDE = "latitude"
private const val KEY_LONGITUDE = "longitude"
private const val KEY_THRESHOLD = "threshold"
private const val KEY_ALERTS_ENABLED = "alerts_enabled"
private const val KEY_POLL_MINUTES = "poll_minutes"
private const val KEY_BEFORE_UNLOCK = "alerts_before_unlock"
private const val KEY_CLOUD_TOLERANCE = "cloud_tolerance"
private const val KEY_CLOUD_GATE = "cloud_gate_enabled"
private const val KEY_QUIET_START = "quiet_hours_start"
private const val KEY_QUIET_END = "quiet_hours_end"
private const val KEY_QUIET_OVERRIDE = "quiet_hours_override"
private const val KEY_NIGHT_VISION = "night_vision"
private const val KEY_PASS_ALERTS = "pass_alerts_enabled"
private const val KEY_AURORA_INTERVAL = "aurora_alert_interval_minutes"
private const val KEY_ISS_INTERVAL = "iss_pass_alert_interval_minutes"
private const val KEY_BRIGHT_INTERVAL = "bright_pass_alert_interval_minutes"
private const val KEY_TRAIN_INTERVAL = "train_pass_alert_interval_minutes"
private const val KEY_FOLLOW_STATION = "follow_station_passes"
private const val KEY_WATCH_DURATION = "watch_duration"
private const val KEY_PRECISE_BEFORE_UNLOCK = "precise_location_before_unlock"
private const val KEY_PASS_LEAD = "pass_alert_lead_minutes"
private const val KEY_MINIMUM_ELEVATION = "minimum_pass_elevation_degrees"
private const val KEY_LIVE_LEAD = "live_follow_lead_minutes"
private const val KEY_LIVE_MAX = "live_follow_max_minutes"
private const val KEY_LOG_RETENTION = "log_retention_days"
private const val KEY_SETUP_DONE = "setup_done"
private const val KEY_COMPASS_OFFERED_AT = "compass_offered_at"
private const val KEY_COMPASS_CHECKED_AT = "compass_checked_at"
private const val KEY_COMPASS_OFFSET = "compass_offset_degrees"
private const val KEY_NIGHT_VISION_FINDING = "night_vision_when_finding"
private const val KEY_FIND_AIM = "find_aim"

private const val KEY_LAST_ALERT_AT = "last_alert_at"
private const val KEY_LAST_ALERT_PROBABILITY = "last_alert_probability"
private const val KEY_ARMED = "armed"
private const val KEY_LAST_POLL_AT = "last_poll_at"
private const val KEY_LAST_PROBABILITY = "last_probability"
private const val KEY_LAST_READING_AT = "last_reading_at"
private const val KEY_LAST_ERROR = "last_error"
private const val KEY_LAST_FROM_AURORAWATCH = "last_from_aurorawatch"
private const val KEY_LAST_PASS_PEAK_AT = "last_pass_peak_at"
private const val KEY_LAST_ISS_ALERT_AT = "last_iss_alert_at"
private const val KEY_LAST_BRIGHT_ALERT_AT = "last_bright_alert_at"
private const val KEY_LAST_TRAIN_ALERT_AT = "last_train_alert_at"
private const val KEY_NEXT_PASS_CHECK_AT = "next_pass_check_at"
private const val KEY_LOCATION_AUTOMATIC = "location_automatic"
private const val KEY_LOCATION_CADENCE = "location_cadence"
private const val KEY_LOCATION_CADENCE_HOURS = "location_cadence_hours"
private const val KEY_LOCATION_UPDATED_AT = "location_updated_at"
private const val KEY_BACKGROUND_REVOKED = "background_location_revoked"
private const val KEY_EVENT_ALERTS = "event_alerts_enabled"
private const val KEY_EVERY_EVENT = "notify_about_every_event"
private const val KEY_EVERY_CONSTELLATION = "show_every_constellation"
private const val KEY_STARRED_EVENTS = "starred_events"
private const val KEY_CALENDAR_SYNC = "calendar_sync"
private const val KEY_AUTOMATIC_SETTINGS = "automatic_settings"
private const val KEY_EVENT_HEADS_UP = "event_heads_up_days"
private const val KEY_EVENT_LEAD = "event_alert_lead_minutes"
private const val KEY_ECLIPSE_FOLLOW_MAX = "eclipse_follow_max_minutes"
private const val KEY_HIDDEN_KINDS = "hidden_event_kinds"
private const val KEY_ANNOUNCED_COMETS = "announced_comets"
private const val KEY_FADED_COMETS = "faded_comets"
private const val KEY_SYNCED_EVENTS = "synced_events"
private const val KEY_SYNCED_DESTINATION = "synced_destination"
private const val KEY_PENDING_VERDICT = "pending_verdict"
private const val KEY_COMET_MAGNITUDE = "comet_magnitude_threshold"
private const val KEY_COMET_ALTITUDE = "minimum_comet_altitude_degrees"
private const val KEY_COMET_STALE = "comet_observation_stale_days"
private const val KEY_COMET_MOON = "comet_moon_tolerance"
private const val KEY_ANNOUNCED_EVENTS = "announced_events"
private const val KEY_NEXT_EVENT_CHECK_AT = "next_event_check_at"
private const val KEY_LAST_PASS_CATALOGUE = "last_pass_catalogue"
private const val KEY_FOLLOWING_CATALOGUE = "following_catalogue"
private const val KEY_FOLLOWING_PEAK_AT = "following_peak_at"
private const val KEY_FOLLOWING_RISES_AT = "following_rises_at"
private const val KEY_PASS_CHECK_FINGERPRINT = "next_pass_check_fingerprint"
private const val KEY_EVENT_CHECK_FINGERPRINT = "next_event_check_fingerprint"
private const val KEY_BOOKMARK_SALT = "bookmark_salt"

private const val UNSET = Long.MIN_VALUE

/**
 * Absent quiet hours, distinct from any real minute of the day.
 *
 * Midnight is 0 and a valid start, so zero cannot mean "unset" here - reading
 * it that way would either lose a period starting at midnight or invent one
 * that silences the app on its own initiative.
 */
private const val NO_MINUTE = -1

/**
 * Preferences in the ordinary, credential-encrypted store: unreadable until the
 * device has been unlocked after a boot. The precise position lives here.
 */
@Synchronized
fun credentialPreferences(context: Context): SharedPreferences =
    credentialCache ?: context.applicationContext
        .getSharedPreferences(PREFERENCES_FILE, Context.MODE_PRIVATE)
        .also { credentialCache = it }

/**
 * One instance per file per process, held here rather than left to chance.
 *
 * `SharedPreferences` keeps its values in memory and only reconciles with the
 * file on write, so two instances of the same file in one process are two
 * caches that silently diverge - the documented behaviour is that this is
 * unsupported. Every caller here used to build its own from a freshly created
 * device-protected context, which is a new `Context` each time, and relying on
 * the framework's own cache to collapse them again is relying on an
 * implementation detail for correctness.
 *
 * This bit: a calendar row id written by the screen was invisible to the very
 * next read, so unstarring an event could never find the row to delete.
 */
private var credentialCache: SharedPreferences? = null
private var deviceCache: SharedPreferences? = null
private var wakeCache: SharedPreferences? = null

/**
 * Preferences in the device-encrypted store: readable before first unlock.
 *
 * Note the deliberate absence of `applicationContext` - it would undo exactly
 * the property this function exists to provide.
 */
@Synchronized
fun devicePreferences(context: Context): SharedPreferences =
    deviceCache ?: BootAware.deviceContext(context)
        .getSharedPreferences(PREFERENCES_FILE, Context.MODE_PRIVATE)
        .also { deviceCache = it }

/**
 * A file of its own, for the record each wake leaves behind.
 *
 * Device-encrypted like the settings mirror beside it, because the wake it
 * exists to explain is the one before anybody has unlocked the phone.
 *
 * Separate from [devicePreferences] for one reason: it is written with
 * `commit` rather than `apply` - the whole point of the record is to survive a
 * process about to be killed, and `apply` writes on the thread that does not
 * get to finish - and a synchronous write wants to be a small one. A few keys
 * of its own cost a fraction of what rewriting the settings file would, and
 * cannot contend with a settings save.
 */
@Synchronized
fun wakePreferences(context: Context): SharedPreferences =
    wakeCache ?: BootAware.deviceContext(context)
        .getSharedPreferences(WAKE_FILE, Context.MODE_PRIVATE)
        .also { wakeCache = it }

class PreferencesSettingsStore(private val prefs: SharedPreferences) : SettingsStore {

    override fun read(): UserSettings {
        val latitude = prefs.getLong(KEY_LATITUDE, UNSET)
        val longitude = prefs.getLong(KEY_LONGITUDE, UNSET)
        val quietStart = prefs.getInt(KEY_QUIET_START, NO_MINUTE)
        val quietEnd = prefs.getInt(KEY_QUIET_END, NO_MINUTE)
        val compassOfferedAt = prefs.getLong(KEY_COMPASS_OFFERED_AT, UNSET)
        val compassCheckedAt = prefs.getLong(KEY_COMPASS_CHECKED_AT, UNSET)
        val compassOffset = prefs.getLong(KEY_COMPASS_OFFSET, UNSET)
        return UserSettings(
            latitude = if (latitude == UNSET) null else Double.fromBits(latitude),
            longitude = if (longitude == UNSET) null else Double.fromBits(longitude),
            threshold = prefs.getInt(KEY_THRESHOLD, UserSettings.DEFAULT_THRESHOLD),
            alertsEnabled = prefs.getBoolean(KEY_ALERTS_ENABLED, true),
            pollIntervalMinutes = prefs.getInt(KEY_POLL_MINUTES, UserSettings.DEFAULT_POLL_MINUTES),
            alertsBeforeUnlock = prefs.getBoolean(KEY_BEFORE_UNLOCK, false),
            cloudTolerance = prefs.getInt(
                KEY_CLOUD_TOLERANCE,
                UserSettings.DEFAULT_CLOUD_TOLERANCE,
            ),
            cloudGateEnabled = prefs.getBoolean(KEY_CLOUD_GATE, true),
            quietHours = if (quietStart == NO_MINUTE || quietEnd == NO_MINUTE) {
                null
            } else {
                QuietHours(quietStart, quietEnd)
            },
            quietHoursOverride = prefs.getBoolean(KEY_QUIET_OVERRIDE, false),
            nightVision = prefs.getBoolean(KEY_NIGHT_VISION, false),
            passAlertsEnabled = prefs.getBoolean(KEY_PASS_ALERTS, true),
            auroraAlertIntervalMinutes = prefs.getInt(
                KEY_AURORA_INTERVAL,
                UserSettings.DEFAULT_ALERT_INTERVAL_MINUTES,
            ),
            issPassAlertIntervalMinutes = prefs.getInt(
                KEY_ISS_INTERVAL,
                UserSettings.DEFAULT_ALERT_INTERVAL_MINUTES,
            ),
            brightPassAlertIntervalMinutes = prefs.getInt(
                KEY_BRIGHT_INTERVAL,
                UserSettings.DEFAULT_ALERT_INTERVAL_MINUTES,
            ),
            trainPassAlertIntervalMinutes = prefs.getInt(
                KEY_TRAIN_INTERVAL,
                UserSettings.DEFAULT_ALERT_INTERVAL_MINUTES,
            ),
            followStationPassesAutomatically = prefs.getBoolean(KEY_FOLLOW_STATION, false),
            watchDuration = WatchDuration.of(prefs.getString(KEY_WATCH_DURATION, null)),
            preciseLocationBeforeUnlock = prefs.getBoolean(KEY_PRECISE_BEFORE_UNLOCK, false),
            passAlertLeadMinutes = prefs.getInt(
                KEY_PASS_LEAD,
                UserSettings.DEFAULT_PASS_LEAD_MINUTES,
            ),
            minimumPassElevationDegrees = prefs.getInt(
                KEY_MINIMUM_ELEVATION,
                UserSettings.DEFAULT_MINIMUM_ELEVATION_DEGREES,
            ),
            liveFollowLeadMinutes = prefs.getInt(
                KEY_LIVE_LEAD,
                UserSettings.DEFAULT_LIVE_LEAD_MINUTES,
            ),
            liveFollowMaxMinutes = prefs.getInt(
                KEY_LIVE_MAX,
                UserSettings.DEFAULT_LIVE_MAX_MINUTES,
            ),
            locationMode = if (prefs.getBoolean(KEY_LOCATION_AUTOMATIC, false)) {
                LocationMode.Automatic
            } else {
                LocationMode.Manual
            },
            locationCadence = when (prefs.getString(KEY_LOCATION_CADENCE, null)) {
                // A stored "manual", from before Update now stopped being a
                // cadence, reads as the default like any other value unknown here.
                "every" -> LocationCadence.Every(
                    prefs.getInt(KEY_LOCATION_CADENCE_HOURS, LocationCadence.MIN_HOURS)
                        .coerceIn(LocationCadence.MIN_HOURS, LocationCadence.MAX_HOURS),
                )
                else -> LocationCadence.OnOpen
            },
            locationUpdatedAt = prefs.getLong(KEY_LOCATION_UPDATED_AT, UNSET).takeIf { it != UNSET },
            backgroundLocationRevoked = prefs.getBoolean(KEY_BACKGROUND_REVOKED, false),
            eventAlertsEnabled = prefs.getBoolean(KEY_EVENT_ALERTS, true),
            notifyAboutEveryEvent = prefs.getBoolean(KEY_EVERY_EVENT, true),
            showEveryConstellation = prefs.getBoolean(KEY_EVERY_CONSTELLATION, false),
            starredEvents = prefs.getStringSet(KEY_STARRED_EVENTS, emptySet()).orEmpty(),
            // By name rather than by ordinal: an ordinal is a position in a
            // list, and inserting a destination in the middle of that list
            // would silently move everybody's setting to a different one.
            calendarSync = CalendarSync.entries
                .firstOrNull { it.name == prefs.getString(KEY_CALENDAR_SYNC, null) }
                ?: CalendarSync.Off,
            automaticSettings = prefs.getBoolean(KEY_AUTOMATIC_SETTINGS, false),
            // Read with the default as its fallback rather than an empty set,
            // so a fresh install still starts with the moon's quarters folded
            // away - there are as many of them as every other kind combined.
            hiddenEventKinds = prefs.getStringSet(
                KEY_HIDDEN_KINDS,
                UserSettings.DEFAULT_HIDDEN_EVENT_KINDS,
            ).orEmpty(),
            eventHeadsUpDays = prefs.getInt(
                KEY_EVENT_HEADS_UP,
                UserSettings.DEFAULT_EVENT_HEADS_UP_DAYS,
            ),
            eventAlertLeadMinutes = prefs.getInt(
                KEY_EVENT_LEAD,
                UserSettings.DEFAULT_EVENT_LEAD_MINUTES,
            ),
            eclipseFollowMaxMinutes = prefs.getInt(
                KEY_ECLIPSE_FOLLOW_MAX,
                UserSettings.DEFAULT_ECLIPSE_FOLLOW_MAX_MINUTES,
            ),
            logRetentionDays = prefs.getInt(
                KEY_LOG_RETENTION,
                UserSettings.DEFAULT_LOG_RETENTION_DAYS,
            ).coerceIn(0, UserSettings.MAX_LOG_RETENTION_DAYS),
            cometMagnitudeThreshold = prefs.getInt(
                KEY_COMET_MAGNITUDE,
                UserSettings.DEFAULT_COMET_MAGNITUDE,
            ),
            minimumCometAltitudeDegrees = prefs.getInt(
                KEY_COMET_ALTITUDE,
                UserSettings.DEFAULT_COMET_ALTITUDE_DEGREES,
            ),
            cometObservationStaleDays = prefs.getInt(
                KEY_COMET_STALE,
                UserSettings.DEFAULT_COMET_STALE_DAYS,
            ),
            cometMoonTolerance = prefs.getInt(
                KEY_COMET_MOON,
                UserSettings.DEFAULT_COMET_MOON_TOLERANCE,
            ),
            // Absent means an install from before setup existed, which has
            // been used only if it was given a position.
            setupDone = if (prefs.contains(KEY_SETUP_DONE)) {
                prefs.getBoolean(KEY_SETUP_DONE, false)
            } else {
                latitude != UNSET && longitude != UNSET
            },
            compassOfferedAt = if (compassOfferedAt == UNSET) null else compassOfferedAt,
            compassCheckedAt = if (compassCheckedAt == UNSET) null else compassCheckedAt,
            compassOffsetDegrees = if (compassOffset == UNSET) 0.0 else Double.fromBits(compassOffset),
            nightVisionWhenFinding = prefs.getBoolean(KEY_NIGHT_VISION_FINDING, true),
            // By name, as the calendar choice is, so a reordering cannot move it.
            findAim = FindAim.entries.firstOrNull { it.name == prefs.getString(KEY_FIND_AIM, null) }
                ?: FindAim.TopEdge,
        )
    }

    override fun write(settings: UserSettings) {
        // Read before the edit. For the before-unlock mirror this flag going
        // off means the position here is about to become coarser than the one
        // held, and the bookmark salt has to go with the finer one; see
        // PreferencesBookmarkSalt. For the ordinary store it changes nothing
        // that matters: a new salt costs one check that ignores its bookmark.
        val coarsened = prefs.getBoolean(KEY_PRECISE_BEFORE_UNLOCK, false) &&
            !settings.preciseLocationBeforeUnlock
        prefs.edit().apply {
            if (coarsened) remove(KEY_BOOKMARK_SALT)
            if (settings.latitude == null) {
                remove(KEY_LATITUDE)
            } else {
                putLong(KEY_LATITUDE, settings.latitude.toRawBits())
            }
            if (settings.longitude == null) {
                remove(KEY_LONGITUDE)
            } else {
                putLong(KEY_LONGITUDE, settings.longitude.toRawBits())
            }
            putInt(KEY_THRESHOLD, settings.threshold)
            putBoolean(KEY_ALERTS_ENABLED, settings.alertsEnabled)
            putInt(KEY_POLL_MINUTES, settings.pollIntervalMinutes)
            putBoolean(KEY_BEFORE_UNLOCK, settings.alertsBeforeUnlock)
            putInt(KEY_CLOUD_TOLERANCE, settings.cloudTolerance)
            putBoolean(KEY_CLOUD_GATE, settings.cloudGateEnabled)
            val quietHours = settings.quietHours
            if (quietHours == null) {
                remove(KEY_QUIET_START)
                remove(KEY_QUIET_END)
            } else {
                putInt(KEY_QUIET_START, quietHours.startMinute)
                putInt(KEY_QUIET_END, quietHours.endMinute)
            }
            putBoolean(KEY_QUIET_OVERRIDE, settings.quietHoursOverride)
            putBoolean(KEY_NIGHT_VISION, settings.nightVision)
            putBoolean(KEY_PASS_ALERTS, settings.passAlertsEnabled)
            putInt(KEY_AURORA_INTERVAL, settings.auroraAlertIntervalMinutes)
            putInt(KEY_ISS_INTERVAL, settings.issPassAlertIntervalMinutes)
            putInt(KEY_BRIGHT_INTERVAL, settings.brightPassAlertIntervalMinutes)
            putInt(KEY_TRAIN_INTERVAL, settings.trainPassAlertIntervalMinutes)
            putBoolean(KEY_FOLLOW_STATION, settings.followStationPassesAutomatically)
            putString(KEY_WATCH_DURATION, settings.watchDuration.name)
            putBoolean(KEY_PRECISE_BEFORE_UNLOCK, settings.preciseLocationBeforeUnlock)
            putInt(KEY_PASS_LEAD, settings.passAlertLeadMinutes)
            putInt(KEY_MINIMUM_ELEVATION, settings.minimumPassElevationDegrees)
            putInt(KEY_LIVE_LEAD, settings.liveFollowLeadMinutes)
            putInt(KEY_LIVE_MAX, settings.liveFollowMaxMinutes)
            putInt(KEY_LOG_RETENTION, settings.logRetentionDays)
            putBoolean(KEY_LOCATION_AUTOMATIC, settings.locationMode == LocationMode.Automatic)
            when (val cadence = settings.locationCadence) {
                LocationCadence.OnOpen -> {
                    putString(KEY_LOCATION_CADENCE, "open")
                    remove(KEY_LOCATION_CADENCE_HOURS)
                }
                is LocationCadence.Every -> {
                    putString(KEY_LOCATION_CADENCE, "every")
                    putInt(KEY_LOCATION_CADENCE_HOURS, cadence.hours)
                }
            }
            val updatedAt = settings.locationUpdatedAt
            if (updatedAt == null) {
                remove(KEY_LOCATION_UPDATED_AT)
            } else {
                putLong(KEY_LOCATION_UPDATED_AT, updatedAt)
            }
            putBoolean(KEY_BACKGROUND_REVOKED, settings.backgroundLocationRevoked)
            putBoolean(KEY_EVENT_ALERTS, settings.eventAlertsEnabled)
            putBoolean(KEY_EVERY_EVENT, settings.notifyAboutEveryEvent)
            putBoolean(KEY_EVERY_CONSTELLATION, settings.showEveryConstellation)
            // A defensive copy, for the reason the announced record carries one:
            // SharedPreferences keeps the very set handed to it.
            putStringSet(KEY_STARRED_EVENTS, settings.starredEvents.toSet())
            putString(KEY_CALENDAR_SYNC, settings.calendarSync.name)
            putBoolean(KEY_AUTOMATIC_SETTINGS, settings.automaticSettings)
            putStringSet(KEY_HIDDEN_KINDS, settings.hiddenEventKinds.toSet())
            putInt(KEY_EVENT_HEADS_UP, settings.eventHeadsUpDays)
            putInt(KEY_EVENT_LEAD, settings.eventAlertLeadMinutes)
            putInt(KEY_ECLIPSE_FOLLOW_MAX, settings.eclipseFollowMaxMinutes)
            putInt(KEY_COMET_MAGNITUDE, settings.cometMagnitudeThreshold)
            putInt(KEY_COMET_ALTITUDE, settings.minimumCometAltitudeDegrees)
            putInt(KEY_COMET_STALE, settings.cometObservationStaleDays)
            putInt(KEY_COMET_MOON, settings.cometMoonTolerance)
            putBoolean(KEY_SETUP_DONE, settings.setupDone)
            if (settings.compassOfferedAt == null) {
                remove(KEY_COMPASS_OFFERED_AT)
            } else {
                putLong(KEY_COMPASS_OFFERED_AT, settings.compassOfferedAt)
            }
            if (settings.compassCheckedAt == null) {
                remove(KEY_COMPASS_CHECKED_AT)
            } else {
                putLong(KEY_COMPASS_CHECKED_AT, settings.compassCheckedAt)
            }
            putLong(KEY_COMPASS_OFFSET, settings.compassOffsetDegrees.toRawBits())
            putBoolean(KEY_NIGHT_VISION_FINDING, settings.nightVisionWhenFinding)
            putString(KEY_FIND_AIM, settings.findAim.name)
        }.apply()
    }

    /**
     * Removes everything **this store** wrote, and nothing else.
     *
     * Not `edit().clear()`, which it was. The settings and the alert state
     * share one preferences file, so clearing the file took the whole alert
     * state with it - the hysteresis latch, the last poll, which events had
     * already been announced, which comets had said goodbye, the next check
     * times. That ran on every settings save with before-unlock alerting off,
     * which is the default: changing any setting made the app forget it had
     * already told you about tonight's eclipse.
     *
     * Found by watching a calendar row id vanish six seconds after it was
     * written, with the write and the read-back both provably correct.
     *
     * The bookmark salt goes too, though [PreferencesBookmarkSalt] wrote it.
     * It is kept beside these settings because it hides the position in them,
     * and it has to leave with that position for the same reason.
     */
    fun clear() {
        prefs.edit().apply {
            SETTINGS_KEYS.forEach(::remove)
            remove(KEY_BOOKMARK_SALT)
        }.apply()
    }
}

/**
 * The random value the pollers' bookmark fingerprints are keyed with.
 *
 * A fingerprint is worked out from the position the poller read. Unkeyed,
 * trying every square kilometre on Earth recovers that position from it in
 * seconds; keyed with a value that is not beside it, it says nothing. See
 * [sh.arek.gloaming.domain.BookmarkFingerprint].
 *
 * [prefs] is the store the poll's settings are read from - whichever
 * [BootAware.pollSettings] chooses - and the fingerprints are kept there too
 * ([BootAware.alertStateBesidePosition]), so the salt hides nothing from anyone
 * who can read that store, and that is everybody who can read a fingerprint:
 * nothing logs one, and backups leave the preferences out. What keeps a
 * fingerprint from giving the position away is where it is kept. The salt
 * is left over from when the fingerprints were kept apart from it, and
 * does no more now than make a fingerprint met on its own unreadable.
 *
 * The salt is dropped whenever a position it was used on leaves that file or
 * is made coarser there. [PreferencesSettingsStore.clear] does the first and
 * [PreferencesSettingsStore.write] the second. A new salt only means the next
 * check ignores its bookmark and looks again.
 */
class PreferencesBookmarkSalt(private val prefs: SharedPreferences) {

    /** The salt, made on first use. */
    fun read(): String = synchronized(LOCK) {
        prefs.getString(KEY_BOOKMARK_SALT, null)
            ?: fresh().also { prefs.edit().putString(KEY_BOOKMARK_SALT, it).apply() }
    }

    private fun fresh(): String = ByteArray(SALT_BYTES)
        .also { java.security.SecureRandom().nextBytes(it) }
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private companion object {
        const val SALT_BYTES = 16

        /** One for the process: two first reads at once must agree on the salt. */
        val LOCK = Any()
    }
}

/**
 * Every key [PreferencesSettingsStore] owns.
 *
 * Written out rather than derived, because the thing it guards against is a key
 * being added to `write` and forgotten here - which a reflective list would
 * hide rather than catch. `PreferenceStoresTest` fails if the two drift apart.
 */
internal val SETTINGS_KEYS = listOf(
    KEY_ALERTS_ENABLED,
    KEY_AURORA_INTERVAL,
    KEY_AUTOMATIC_SETTINGS,
    KEY_BACKGROUND_REVOKED,
    KEY_BEFORE_UNLOCK,
    KEY_BRIGHT_INTERVAL,
    KEY_CALENDAR_SYNC,
    KEY_CLOUD_GATE,
    KEY_CLOUD_TOLERANCE,
    KEY_COMPASS_CHECKED_AT,
    KEY_COMPASS_OFFERED_AT,
    KEY_COMPASS_OFFSET,
    KEY_COMET_ALTITUDE,
    KEY_COMET_MAGNITUDE,
    KEY_COMET_MOON,
    KEY_COMET_STALE,
    KEY_ECLIPSE_FOLLOW_MAX,
    KEY_EVENT_ALERTS,
    KEY_EVENT_HEADS_UP,
    KEY_EVENT_LEAD,
    KEY_EVERY_CONSTELLATION,
    KEY_EVERY_EVENT,
    KEY_FIND_AIM,
    KEY_FOLLOW_STATION,
    KEY_HIDDEN_KINDS,
    KEY_ISS_INTERVAL,
    KEY_LATITUDE,
    KEY_LIVE_LEAD,
    KEY_LIVE_MAX,
    KEY_LOCATION_AUTOMATIC,
    KEY_LOCATION_CADENCE,
    KEY_LOCATION_CADENCE_HOURS,
    KEY_LOCATION_UPDATED_AT,
    KEY_LOG_RETENTION,
    KEY_LONGITUDE,
    KEY_MINIMUM_ELEVATION,
    KEY_NIGHT_VISION,
    KEY_NIGHT_VISION_FINDING,
    KEY_PASS_ALERTS,
    KEY_PASS_LEAD,
    KEY_POLL_MINUTES,
    KEY_PRECISE_BEFORE_UNLOCK,
    KEY_QUIET_END,
    KEY_QUIET_OVERRIDE,
    KEY_QUIET_START,
    KEY_SETUP_DONE,
    KEY_STARRED_EVENTS,
    KEY_THRESHOLD,
    KEY_TRAIN_INTERVAL,
    KEY_WATCH_DURATION,
)

/**
 * The alert state: what the widget shows in [prefs], and the rest wherever
 * the poll's settings are.
 *
 * [prefs] is device-encrypted, because the widget reads the alert state
 * before the phone is first unlocked, and so may a poll. What the widget
 * shows is the aurora reading - a probability, when it was taken, whether it
 * failed - with the latch and the last alert that decide the next one, and
 * that stays in [prefs] whatever the settings say.
 *
 * The rest is made from the position: the pass last announced and the pass
 * being followed, by catalogue number and the instant each peaks or rises
 * here; what has been announced and what has been written to the calendar,
 * keyed by instants some of which are worked out here; a verdict waiting to
 * be given, with the cloud there; when each channel last spoke; and the
 * pollers' bookmarks, with a fingerprint of the position to about a
 * kilometre. The precise position is not kept where it can be read before
 * unlock, and nor is this, so all of it is kept in [besidePosition]: see
 * [BootAware.alertStateBesidePosition], and [BootAware] for what is still
 * readable there all the same. With before-unlock alerting on that
 * is [prefs] itself, where the position is the one the user chose to keep
 * there. With it off it is the credential-encrypted store, beside the
 * position, which is no loss: no check runs before unlock then to want it.
 *
 * An earlier build kept all of it in [prefs]. The first time the right store
 * can be opened, what is in the wrong one is moved, because what has been
 * announced and synced has to come through an update: without it the app
 * says everything again and writes the calendar twice.
 *
 * @param besidePosition the store the rest is kept in, asked for each time
 *   since it changes with the setting; null, or a throw, where it cannot be
 *   opened - locked, with before-unlock alerting off. Then none of the rest
 *   is reported, and nothing of it is written, moved or taken away: a change
 *   to it made then is lost, and nothing that makes one runs then.
 */
class PreferencesAlertStateStore(
    private val prefs: SharedPreferences,
    private val besidePosition: () -> SharedPreferences? = { prefs },
) : AlertStateStore {

    private fun otherStore(): SharedPreferences? = runCatching { besidePosition() }.getOrNull()

    /**
     * Under the lock, like [update], and for the same reason a switch of the
     * option is made under it ([switching]): which store is the right one is
     * asked and used in one step. Asked outside, the answer could be out of
     * date by the time it was used - everything moved by a switch in between
     * - and this then took what it found in the new place for something left
     * in the wrong one, and moved it all back.
     */
    override fun read(): AlertState = synchronized(LOCK) {
        val beside = otherStore()
        settle(beside)
        read(beside)
    }

    private fun read(beside: SharedPreferences?): AlertState {
        val lastAlertAt = prefs.getLong(KEY_LAST_ALERT_AT, UNSET)
        val lastPollAt = prefs.getLong(KEY_LAST_POLL_AT, UNSET)
        val lastAlertProbability = prefs.getInt(KEY_LAST_ALERT_PROBABILITY, -1)
        val lastProbability = prefs.getInt(KEY_LAST_PROBABILITY, -1)
        fun instant(key: String): Long? = beside?.getLong(key, UNSET)?.takeIf { it != UNSET }
        fun number(key: String): Int? = beside?.getInt(key, -1)?.takeIf { it >= 0 }
        fun set(key: String): Set<String> = beside?.getStringSet(key, emptySet()).orEmpty()
        return AlertState(
            lastAlertAt = if (lastAlertAt == UNSET) null else lastAlertAt,
            lastAlertProbability = lastAlertProbability.takeIf { it >= 0 },
            armed = prefs.getBoolean(KEY_ARMED, true),
            lastPollAt = if (lastPollAt == UNSET) null else lastPollAt,
            lastProbability = lastProbability.takeIf { it >= 0 },
            lastReadingAt = prefs.getLong(KEY_LAST_READING_AT, UNSET).takeIf { it != UNSET },
            lastError = prefs.getString(KEY_LAST_ERROR, null),
            lastFromAuroraWatch = prefs.getBoolean(KEY_LAST_FROM_AURORAWATCH, false),
            lastPassPeakAt = instant(KEY_LAST_PASS_PEAK_AT),
            lastIssAlertAt = instant(KEY_LAST_ISS_ALERT_AT),
            lastBrightAlertAt = instant(KEY_LAST_BRIGHT_ALERT_AT),
            lastTrainAlertAt = instant(KEY_LAST_TRAIN_ALERT_AT),
            nextPassCheckAt = instant(KEY_NEXT_PASS_CHECK_AT),
            passCheckFingerprint = beside?.getString(KEY_PASS_CHECK_FINGERPRINT, null),
            eventCheckFingerprint = beside?.getString(KEY_EVENT_CHECK_FINGERPRINT, null),
            announcedEvents = set(KEY_ANNOUNCED_EVENTS),
            announcedComets = set(KEY_ANNOUNCED_COMETS),
            // "when|name": the time first, because a name could hold anything.
            fadedComets = set(KEY_FADED_COMETS)
                .mapNotNull { entry ->
                    val at = entry.substringBefore('|').toLongOrNull() ?: return@mapNotNull null
                    entry.substringAfter('|', "").takeIf { it.isNotEmpty() }?.let { it to at }
                }
                .toMap(),
            syncedEvents = set(KEY_SYNCED_EVENTS),
            // By name, as the setting is; a name this build does not know
            // reads as not known, which clears nothing.
            syncedDestination = CalendarSync.entries
                .firstOrNull { it.name == beside?.getString(KEY_SYNCED_DESTINATION, null) },
            pendingVerdict = beside?.getString(KEY_PENDING_VERDICT, null),
            nextEventCheckAt = instant(KEY_NEXT_EVENT_CHECK_AT),
            lastPassCatalogue = number(KEY_LAST_PASS_CATALOGUE),
            followingCatalogue = number(KEY_FOLLOWING_CATALOGUE),
            followingPeakAt = instant(KEY_FOLLOWING_PEAK_AT),
            followingRisesAt = instant(KEY_FOLLOWING_RISES_AT),
        )
    }

    /**
     * Read, change and write under one lock for the whole process.
     *
     * The lock is shared by every instance, because there are many: each
     * caller asks `Graph` for a store of its own, all over the one
     * preferences object. That is enough to make the step indivisible, since
     * `apply` puts its values in memory before it returns - the next read
     * sees them whether or not they have reached the disk - and nothing in
     * this app runs in a second process to hold a copy of its own.
     */
    override fun update(change: (AlertState) -> AlertState): AlertState = synchronized(LOCK) {
        // Asked for once, for the read and the write both. Asked for twice it
        // could be closed for the read and open for the write - the phone
        // unlocked in between - and what the read could not see would be
        // written back as nothing.
        val beside = otherStore()
        settle(beside)
        val current = read(beside)
        val next = change(current)
        if (next != current) write(next, beside)
        next
    }

    /** Whether [prefs] holds any of what belongs in [beside], which is another store. */
    private fun misplaced(beside: SharedPreferences?): Boolean =
        beside != null && beside !== prefs && BESIDE_POSITION_KEYS.any(prefs::contains)

    /**
     * Moves what an earlier build kept in [prefs] to [beside], where that is
     * another store and is open. What [beside] already holds stays: it is the
     * copy that has been in use. Under [LOCK].
     *
     * Into the right store first, and onto the disk, and out of the wrong one
     * second, so that a process ended between the two leaves both copies, and
     * the next call finishes the job, where the other order would leave
     * neither.
     */
    private fun settle(beside: SharedPreferences?) {
        if (!misplaced(beside) || beside == null) return
        val found = prefs.all.filterKeys { it in BESIDE_POSITION_KEYS }
        // Committed, not applied: an apply reaches the disk whenever the
        // file's last one does, and this file's removal could be written
        // before that file's copy.
        beside.edit().apply {
            found.forEach { (key, value) -> if (!beside.contains(key)) putAny(key, value) }
        }.commit()
        prefs.edit().apply { found.keys.forEach(::remove) }.apply()
    }

    companion object {
        private val LOCK = Any()

        private val BOOKMARK_KEYS = setOf(
            KEY_NEXT_PASS_CHECK_AT,
            KEY_PASS_CHECK_FINGERPRINT,
            KEY_NEXT_EVENT_CHECK_AT,
            KEY_EVENT_CHECK_FINGERPRINT,
        )

        /**
         * What places the observer more closely than a grid cell does: a
         * pass by catalogue number with the instant it peaks or rises here,
         * a verdict's cloud and elevation, and the bookmarks' fingerprints.
         */
        private val PLACING_KEYS = BOOKMARK_KEYS + setOf(
            KEY_LAST_PASS_PEAK_AT,
            KEY_LAST_PASS_CATALOGUE,
            KEY_FOLLOWING_CATALOGUE,
            KEY_FOLLOWING_PEAK_AT,
            KEY_FOLLOWING_RISES_AT,
            KEY_PENDING_VERDICT,
        )

        /**
         * Everything in the alert state that is made from the position, and
         * so is kept beside it. All of it but what the widget shows.
         */
        internal val BESIDE_POSITION_KEYS = PLACING_KEYS + setOf(
            KEY_LAST_ISS_ALERT_AT,
            KEY_LAST_BRIGHT_ALERT_AT,
            KEY_LAST_TRAIN_ALERT_AT,
            KEY_ANNOUNCED_EVENTS,
            KEY_ANNOUNCED_COMETS,
            KEY_FADED_COMETS,
            KEY_SYNCED_EVENTS,
            KEY_SYNCED_DESTINATION,
        )

        /**
         * Moves what is made from the position out of [from] and into [to],
         * replacing whatever of it [to] held: for when before-unlock alerting
         * is switched, which changes the store it belongs in. It has to go
         * with the switch, in either direction. Left behind, the app would
         * no longer know what it had announced or written to the calendar,
         * and would do both again.
         *
         * Switched on, this is a copy of records made at the precise
         * position into the store readable before unlock, which the option's
         * own description says. What is made after that is made from the
         * position kept there.
         *
         * @param withWhatPlaces false where the position kept in [to] is
         *   coarser than the one the records were made at: what places the
         *   observer more closely than that (see [forgetWhatPlaces]) is then
         *   not moved, and is gone. Counted in [coarsenings] like a clear-out.
         */
        fun rehome(from: SharedPreferences, to: SharedPreferences, withWhatPlaces: Boolean = true) {
            if (from === to) return
            synchronized(LOCK) {
                if (!withWhatPlaces) coarsened.incrementAndGet()
                val held = from.all.filterKeys { it in BESIDE_POSITION_KEYS }
                // Nothing to move is not a reason to empty [to]: a read in the
                // moment before this may already have settled it there. But
                // what must not be there is taken out all the same - an
                // earlier build's records, kept there and not yet moved.
                if (held.isEmpty()) {
                    if (!withWhatPlaces) to.edit().apply { PLACING_KEYS.forEach(::remove) }.apply()
                    return
                }
                // Left out of the move itself, where the position kept in the
                // new store is too coarse for it. Moved and taken out after,
                // it was on the disk there in between.
                val moving = if (withWhatPlaces) held else held.filterKeys { it !in PLACING_KEYS }
                // Onto the disk in the new place before it leaves the old:
                // see settle.
                to.edit().apply {
                    BESIDE_POSITION_KEYS.forEach(::remove)
                    moving.forEach { (key, value) -> putAny(key, value) }
                }.commit()
                from.edit().apply { BESIDE_POSITION_KEYS.forEach(::remove) }.apply()
            }
        }

        /**
         * Takes out of [prefs] what places the observer more closely than a
         * grid cell: for when the position kept before unlock is made
         * coarser, and what was made from the finer one has to leave with
         * it. What only stops the app repeating itself - what was announced,
         * what was synced, when each channel last spoke - stays, though some
         * of those keys carry an instant worked out at the finer position:
         * losing them costs every notice and calendar entry a second time.
         */
        fun forgetWhatPlaces(prefs: SharedPreferences) {
            synchronized(LOCK) {
                prefs.edit().apply { PLACING_KEYS.forEach(::remove) }.apply()
                coarsened.incrementAndGet()
            }
        }

        private val coarsened = java.util.concurrent.atomic.AtomicInteger()

        /**
         * How many times what places the observer has been cleared out of
         * the device-encrypted store in this process, by [forgetWhatPlaces]
         * or by a [rehome] that left it behind.
         *
         * A check that was running when it ran worked its answer out at the
         * finer position, and writes it after the clear-out: the pass it
         * announced, with its instants, into the store that was just cleared
         * of exactly that. Whoever runs a check reads this before and after,
         * and clears out again where it moved. See
         * [BootAware.clearingAfterACoarsening].
         */
        val coarsenings: Int get() = coarsened.get()

        /**
         * Counts a coarsening once more, when the flag that goes with it has
         * been written.
         *
         * A check takes the position to work at from that flag and reads
         * [coarsenings] as it starts. The clearing-out comes before the flag
         * (see `BootAware.saveSettings`), so a check starting between the
         * two read the count already moved and the flag not yet: it worked
         * at the finer position and found nothing to clear up after. Moved
         * again here, the count that check read is no longer the count when
         * it ends.
         */
        fun noteCoarsening() {
            coarsened.incrementAndGet()
        }

        /**
         * Runs [block] with every read and update of every alert-state store
         * held off: for switching before-unlock alerting, which is the flag
         * that says which store is the right one and the move from one to the
         * other, and must be one step to anything that reads. Between the
         * two, a reader found the new store empty: nothing announced and
         * nothing synced, which is every notice again and the calendar
         * written twice.
         */
        fun <T> switching(block: () -> T): T = synchronized(LOCK) { block() }

        /** Puts back a value as the type it was read as. */
        private fun SharedPreferences.Editor.putAny(key: String, value: Any?) {
            when (value) {
                is Long -> putLong(key, value)
                is Int -> putInt(key, value)
                is Boolean -> putBoolean(key, value)
                is String -> putString(key, value)
                is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
                else -> remove(key)
            }
        }
    }

    private fun write(state: AlertState, beside: SharedPreferences?) {
        prefs.edit().apply {
            state.lastAlertAt?.let { putLong(KEY_LAST_ALERT_AT, it) } ?: remove(KEY_LAST_ALERT_AT)
            state.lastAlertProbability?.let { putInt(KEY_LAST_ALERT_PROBABILITY, it) }
                ?: remove(KEY_LAST_ALERT_PROBABILITY)
            putBoolean(KEY_ARMED, state.armed)
            state.lastPollAt?.let { putLong(KEY_LAST_POLL_AT, it) } ?: remove(KEY_LAST_POLL_AT)
            state.lastProbability?.let { putInt(KEY_LAST_PROBABILITY, it) }
                ?: remove(KEY_LAST_PROBABILITY)
            state.lastReadingAt?.let { putLong(KEY_LAST_READING_AT, it) } ?: remove(KEY_LAST_READING_AT)
            state.lastError?.let { putString(KEY_LAST_ERROR, it) } ?: remove(KEY_LAST_ERROR)
            putBoolean(KEY_LAST_FROM_AURORAWATCH, state.lastFromAuroraWatch)
            // The rest in the same edit, where this is the store for it.
            if (beside === prefs) putBesidePosition(state)
        }.apply()
        // And after what is shown, where it is another store. Only the
        // aurora alert has a part in each: the latch and the last alert are
        // shown, the verdict waiting to be given is not. A process ended
        // between the two writes that kept only the first loses that
        // question; one that kept only the second would have the alert sent
        // again, the latch still saying it was not. Pass and calendar
        // records are all in the one store, with their bookmarks.
        // Where the other store is closed, nothing of the rest is written.
        if (beside != null && beside !== prefs) beside.edit().putBesidePosition(state).apply()
    }

    private fun SharedPreferences.Editor.putBesidePosition(state: AlertState): SharedPreferences.Editor = apply {
        fun instant(key: String, value: Long?) { value?.let { putLong(key, it) } ?: remove(key) }
        fun number(key: String, value: Int?) { value?.let { putInt(key, it) } ?: remove(key) }
        fun text(key: String, value: String?) { value?.let { putString(key, it) } ?: remove(key) }
        instant(KEY_LAST_PASS_PEAK_AT, state.lastPassPeakAt)
        number(KEY_LAST_PASS_CATALOGUE, state.lastPassCatalogue)
        instant(KEY_LAST_ISS_ALERT_AT, state.lastIssAlertAt)
        instant(KEY_LAST_BRIGHT_ALERT_AT, state.lastBrightAlertAt)
        instant(KEY_LAST_TRAIN_ALERT_AT, state.lastTrainAlertAt)
        // A defensive copy: SharedPreferences keeps the very set handed to
        // it and hands the same instance back on read, so a later mutation
        // of ours would silently rewrite what is on disk.
        putStringSet(KEY_ANNOUNCED_EVENTS, state.announcedEvents.toSet())
        putStringSet(KEY_ANNOUNCED_COMETS, state.announcedComets.toSet())
        putStringSet(KEY_FADED_COMETS, state.fadedComets.mapTo(mutableSetOf()) { "${it.value}|${it.key}" })
        putStringSet(KEY_SYNCED_EVENTS, state.syncedEvents.toSet())
        text(KEY_SYNCED_DESTINATION, state.syncedDestination?.name)
        text(KEY_PENDING_VERDICT, state.pendingVerdict)
        instant(KEY_NEXT_PASS_CHECK_AT, state.nextPassCheckAt)
        text(KEY_PASS_CHECK_FINGERPRINT, state.passCheckFingerprint)
        instant(KEY_NEXT_EVENT_CHECK_AT, state.nextEventCheckAt)
        text(KEY_EVENT_CHECK_FINGERPRINT, state.eventCheckFingerprint)
        number(KEY_FOLLOWING_CATALOGUE, state.followingCatalogue)
        instant(KEY_FOLLOWING_PEAK_AT, state.followingPeakAt)
        instant(KEY_FOLLOWING_RISES_AT, state.followingRisesAt)
    }
}
