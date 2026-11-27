package sh.arek.gloaming

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import java.io.File
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import sh.arek.gloaming.calendar.AndroidCalendarWriter
import sh.arek.gloaming.data.AlertStateStore
import sh.arek.gloaming.data.AndroidCompassSource
import sh.arek.gloaming.data.AndroidLocationGrants
import sh.arek.gloaming.data.AndroidLocationSource
import sh.arek.gloaming.data.BootAware
import sh.arek.gloaming.data.CometRepository
import sh.arek.gloaming.data.CompassSource
import sh.arek.gloaming.data.FileCometCache
import sh.arek.gloaming.data.FileManifestStore
import sh.arek.gloaming.data.FileSatelliteCache
import sh.arek.gloaming.data.FileSkyCache
import sh.arek.gloaming.data.FileTonightSnapshots
import sh.arek.gloaming.data.FileVerdictLog
import sh.arek.gloaming.data.FileWeatherCache
import sh.arek.gloaming.data.GloamingEndpoints
import sh.arek.gloaming.data.Journal
import sh.arek.gloaming.data.LocationSource
import sh.arek.gloaming.data.ManifestRepository
import sh.arek.gloaming.data.OpenMeteoWeather
import sh.arek.gloaming.data.OutlookStore
import sh.arek.gloaming.data.PreferencesAlertStateStore
import sh.arek.gloaming.data.PreferencesBookmarkSalt
import sh.arek.gloaming.data.PreferencesSettingsStore
import sh.arek.gloaming.data.SatelliteRepository
import sh.arek.gloaming.data.SettingsStore
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.data.SkyRepository
import sh.arek.gloaming.data.TonightSnapshots
import sh.arek.gloaming.data.VerdictLog
import sh.arek.gloaming.data.WeatherSource
import sh.arek.gloaming.data.credentialPreferences
import sh.arek.gloaming.data.devicePreferences
import sh.arek.gloaming.domain.Calibration
import sh.arek.gloaming.domain.CalendarWriter
import sh.arek.gloaming.domain.EventPoller
import sh.arek.gloaming.domain.LocationGrantSource
import sh.arek.gloaming.domain.PassPoller
import sh.arek.gloaming.domain.SkyPoller
import sh.arek.gloaming.domain.WatchCloud
import sh.arek.gloaming.net.HttpFetcher
import sh.arek.gloaming.net.OkHttpFetcher
import sh.arek.gloaming.net.ReportingFetcher
import sh.arek.gloaming.notify.AndroidAuroraNotifier
import sh.arek.gloaming.notify.AndroidEventNotifier
import sh.arek.gloaming.notify.AndroidPassNotifier
import sh.arek.gloaming.ui.ScreenResults
import sh.arek.gloaming.work.AndroidPassFollower
import sh.arek.gloaming.work.StormService

/**
 * How the pieces are wired together.
 *
 * Deliberately hand-written rather than a DI framework. The graph is a handful
 * of objects with no scoping to speak of, and a background wake wants to be
 * cheap to start. Hilt earns its keep when the graph grows past what this file
 * can state plainly; it has not yet.
 *
 * Everything the background poll touches is anchored in device-protected
 * storage, so a wake before first unlock finds its caches and state where it
 * expects them.
 */
object Graph {

    /** One client, so connections and the thread pool are reused across wakes. */
    private val httpClient by lazy { OkHttpFetcher.defaultClient() }

    /**
     * The outbound boundary, wrapped so that what it is doing can be shown.
     *
     * Every fetch in the app is built here, so one wrapper covers the manifest,
     * the status document, the grid, the elements, the comets and the forecast.
     * See [ReportingFetcher]: it changes no answer, only records one.
     */
    private fun fetcher(): HttpFetcher = ReportingFetcher(OkHttpFetcher(httpClient))

    /**
     * Caches live in device-protected storage unconditionally. They hold the
     * manifest, the status document and the aurora grid - all published at a
     * public URL, so there is nothing here that credential encryption would be
     * protecting.
     */
    private fun cacheDirectory(context: Context): File =
        File(BootAware.deviceContext(context).filesDir, BootAware.CACHE_DIRECTORY)

    /**
     * The cloud reading is the one cached thing that says where the user was,
     * and at about a kilometre rather than the whole degree the settings mirror
     * keeps - so it does not live with the rest unconditionally. See
     * [BootAware.weatherCacheContext].
     */
    private fun weatherDirectory(context: Context): File =
        File(BootAware.weatherCacheContext(context).filesDir, BootAware.CACHE_DIRECTORY)

    /**
     * The app's own log.
     *
     * Beside the caches in device-protected storage, so a poll before first
     * unlock can record what it did - which is exactly the run hardest to find
     * out about afterwards.
     */
    fun journal(context: Context): Journal =
        Journal(File(cacheDirectory(context.applicationContext), Journal.FILE_NAME))

    /** Replaced by instrumented tests only; null means Android's own answer. */
    @Volatile
    var locationGrantsOverride: LocationGrantSource? = null

    /** Which location grants are held, for the screen to reconcile its settings with. */
    fun locationGrants(context: Context): LocationGrantSource =
        locationGrantsOverride ?: AndroidLocationGrants(context)

    /** Settings as shown and edited: the precise position the user typed. */
    fun settings(context: Context): SettingsStore =
        PreferencesSettingsStore(credentialPreferences(context))

    /**
     * Settings as every decision should actually see them.
     *
     * A layer between the store and the pollers rather than a rewrite of the
     * store, and that distinction is the whole design. With automatic settings
     * on, the calibrated values are composed over the stored ones here; with it
     * off, this is the store unchanged. Nothing ever overwrites what the user
     * typed, so switching automatic mode off restores exactly what they had -
     * which is what makes the switch safe to try.
     *
     * Wrapping [source] rather than taking a context, so the before-unlock
     * mirror gets the same treatment as the ordinary store: a poll before first
     * unlock should not quietly use different thresholds from one after it.
     */
    fun effectiveSettings(context: Context, source: SettingsStore): SettingsStore {
        val application = context.applicationContext
        return object : SettingsStore {
            override fun read(): UserSettings {
                val stored = source.read()
                if (!stored.automaticSettings) return stored
                return runCatching { Calibration.inForce(stored, Calibration.of(verdicts(application).read())) }
                    .getOrDefault(stored)
            }

            // Straight through. What is written is what the user chose, never
            // what was derived from it - otherwise one pass through the
            // composition would bake the recommendations into the store and
            // there would be nothing to go back to.
            override fun write(settings: UserSettings) = source.write(settings)
        }
    }

    /**
     * Alert state also lives in device-protected storage, so that a poll
     * before unlock and one after share the same hysteresis and rate limiting
     * rather than each keeping their own, and so that the widget can read it.
     *
     * But for the pollers' bookmarks, which are made from the position and
     * so are kept wherever the poll's settings are: see
     * [BootAware.bookmarkPreferences], and [BootAware] for what else in the
     * alert state is made from the position and is still kept here.
     */
    fun alertState(context: Context): AlertStateStore {
        val application = context.applicationContext
        return PreferencesAlertStateStore(devicePreferences(application)) {
            BootAware.bookmarkPreferences(application)
        }
    }

    /**
     * The value the pass and calendar pollers key their bookmark fingerprints
     * with, from the same store [BootAware.pollSettings] reads the settings
     * from and [BootAware.bookmarkPreferences] keeps the fingerprints in. See
     * [PreferencesBookmarkSalt] for what it is and is not for.
     */
    private fun bookmarkSalt(context: Context): String = PreferencesBookmarkSalt(
        if (BootAware.beforeUnlockEnabled(context)) {
            devicePreferences(context)
        } else {
            credentialPreferences(context)
        },
    ).read()

    /** Tonight's outlook, in whichever store [BootAware.outlookPartition] chooses. */
    fun outlookStore(context: Context): OutlookStore = BootAware.outlookStore(context)

    /**
     * The cloud source, for anything that only wants what is already held.
     *
     * Its cheap reads - the last reading and the hours ahead - touch no network
     * at all, which is what lets the screen show a forecast without spending
     * the one request an hour Open-Meteo's terms allow.
     */
    /**
     * The signed manifest, for anything that needs an endpoint from it.
     *
     * Refreshing is a no-op for a copy less than a day old, so calling this on
     * a screen costs nothing on all but the first open of the day.
     */
    fun manifests(context: Context): ManifestRepository {
        val application = context.applicationContext
        return ManifestRepository(
            http = fetcher(),
            store = FileManifestStore(cacheDirectory(application)),
            publicKey = GloamingEndpoints.MANIFEST_PUBLIC_KEY,
            manifestUrl = GloamingEndpoints.MANIFEST_URL,
        )
    }

    fun weather(context: Context): WeatherSource =
        placedWeather(context.applicationContext, fetcher())

    /**
     * The forecast, held to the position the cache it writes may keep.
     *
     * For every caller, the pollers as well as the screen. The pollers read
     * their position from the mirror, which is already the rounded one, so the
     * wrapper changes nothing for them today; but that was an accident of
     * where their settings come from, and the rule belongs on the cache.
     */
    private fun placedWeather(application: Context, http: HttpFetcher): WeatherSource =
        BootAware.weatherFor(
            OpenMeteoWeather(http, FileWeatherCache(weatherDirectory(application))),
            BootAware.weatherMirror(application),
        )

    fun poller(context: Context): SkyPoller {
        val application = context.applicationContext
        val http = fetcher()

        return SkyPoller(
            manifests = ManifestRepository(
                http = http,
                store = FileManifestStore(cacheDirectory(application)),
                publicKey = GloamingEndpoints.MANIFEST_PUBLIC_KEY,
                manifestUrl = GloamingEndpoints.MANIFEST_URL,
            ),
            sky = SkyRepository(http, FileSkyCache(cacheDirectory(application))),
            weather = placedWeather(application, http),
            // Whichever store is authoritative for polling: the device-protected
            // mirror when before-unlock alerting is on, the normal one otherwise.
            settings = effectiveSettings(application, BootAware.pollSettings(application)),
            state = alertState(application),
            notifier = AndroidAuroraNotifier(application),
            stormRunning = { StormService.running },
        )
    }

    /**
     * What a live watch refreshes its cloud reading through: the same manifest,
     * the same forecast cache and the same settings [poller] reads, so the
     * reading it fetches is the one the watch's own polls then find.
     */
    fun watchCloud(context: Context): WatchCloud {
        val application = context.applicationContext
        return WatchCloud(
            manifests = manifests(application),
            weather = weather(application),
            settings = effectiveSettings(application, BootAware.pollSettings(application)),
        )
    }

    /**
     * The status document and the aurora grid as last fetched.
     *
     * For anything that only wants to ask how old they are - the downloads card
     * does, and has no business constructing a poller to find out.
     */
    fun sky(context: Context): SkyRepository {
        val application = context.applicationContext
        return SkyRepository(fetcher(), FileSkyCache(cacheDirectory(application)))
    }

    /**
     * The elements as last fetched, for anything that only needs to read them.
     *
     * The live tracker takes this rather than the poller's own copy: it works
     * from what is already on the device and never fetches, which is what lets
     * it run in a field with no signal.
     */
    fun satellites(context: Context): SatelliteRepository {
        val application = context.applicationContext
        return SatelliteRepository(
            fetcher(),
            FileSatelliteCache(cacheDirectory(application)),
        )
    }

    /**
     * The comets as last fetched.
     *
     * Read-only like [satellites], and for a stronger version of the same
     * reason: a comet's elements are good for months, so the screen has no
     * business fetching to draw a list.
     */
    fun comets(context: Context): CometRepository {
        val application = context.applicationContext
        return CometRepository(
            fetcher(),
            FileCometCache(cacheDirectory(application)),
        )
    }

    /**
     * The pass planner, sharing the aurora poll's wake rather than owning an
     * alarm of its own.
     *
     * Passes are deterministic, so there is nothing to poll for: it keeps its
     * own next-interesting-moment in the same alert state and does nothing at
     * all on the wakes in between.
     */
    fun passPoller(context: Context): PassPoller {
        val application = context.applicationContext
        val http = fetcher()

        return PassPoller(
            manifests = ManifestRepository(
                http = http,
                store = FileManifestStore(cacheDirectory(application)),
                publicKey = GloamingEndpoints.MANIFEST_PUBLIC_KEY,
                manifestUrl = GloamingEndpoints.MANIFEST_URL,
            ),
            satellites = SatelliteRepository(
                http,
                FileSatelliteCache(cacheDirectory(application)),
            ),
            weather = placedWeather(application, http),
            settings = effectiveSettings(application, BootAware.pollSettings(application)),
            state = alertState(application),
            notifier = AndroidPassNotifier(application),
            follower = AndroidPassFollower(application),
            bookmarkSalt = { bookmarkSalt(application) },
        )
    }

    /**
     * The sky calendar's poller.
     *
     * Shares the aurora wake rather than owning an alarm, the same as
     * [passPoller]: the calendar has nothing to poll for, only moments to keep,
     * and a third alarm would be a third thing to get wrong after a reboot.
     */
    fun eventPoller(context: Context): EventPoller {
        val application = context.applicationContext
        val http = fetcher()

        return EventPoller(
            calendar = EventPoller.REAL,
            comets = CometRepository(http, FileCometCache(cacheDirectory(application))),
            manifests = ManifestRepository(
                http = http,
                store = FileManifestStore(cacheDirectory(application)),
                publicKey = GloamingEndpoints.MANIFEST_PUBLIC_KEY,
                manifestUrl = GloamingEndpoints.MANIFEST_URL,
            ),
            weather = placedWeather(application, http),
            settings = effectiveSettings(application, BootAware.pollSettings(application)),
            state = alertState(application),
            notifier = AndroidEventNotifier(application),
            calendarWriter = calendarWriter(application),
            bookmarkSalt = { bookmarkSalt(application) },
        )
    }

    /**
     * Where starred events go, when the user has asked for that.
     *
     * Constructed unconditionally and harmless when the feature is off or the
     * permission is not held: every method checks and returns rather than
     * throwing, which is what a background wake needs.
     */
    /**
     * The "was it worth it?" record.
     *
     * Beside the journal in device-protected storage, so a verdict pressed from
     * a notification before the phone has been unlocked since boot still lands.
     * These alerts arrive overnight, which is exactly that state.
     */
    fun verdicts(context: Context): VerdictLog =
        FileVerdictLog(cacheDirectory(context.applicationContext))

    fun calendarWriter(context: Context): CalendarWriter =
        AndroidCalendarWriter(context.applicationContext)

    /**
     * The phone's compass, for Find. Nothing is registered until a screen
     * collects its readings, and nothing stays registered once it stops.
     */
    fun compass(context: Context): CompassSource = AndroidCompassSource(context.applicationContext)

    /** Replaced by instrumented tests only; null means the phone's own position. */
    @Volatile
    var locationSourceOverride: LocationSource? = null

    /** The phone's own position, for the screen and the background refresh. See [AndroidLocationSource]. */
    fun locationSource(context: Context): LocationSource =
        locationSourceOverride ?: AndroidLocationSource(context.applicationContext)

    /**
     * Tonight and the year ahead as the screen shows them, one for the life of
     * the process so a rotation or another open finds them rather than
     * starting again. Their own scope, on the default dispatcher: a run is
     * several seconds of arithmetic, and nothing about a screen going away
     * should stop it.
     */
    @Volatile
    private var screenResults: ScreenResults? = null

    private fun newScreenResults(context: Context): ScreenResults {
        // Logged rather than left to crash the app: the holder has already
        // ended the run that threw (see ScreenResults).
        val logged = CoroutineExceptionHandler { _, e ->
            Log.w("Gloaming", "could not work out what the screen shows", e)
        }
        return ScreenResults(
            CoroutineScope(SupervisorJob() + Dispatchers.Default + logged),
            snapshots = tonightSnapshots(context),
        ).also { it.prefetchSnapshot() }
    }

    /** One instance per process, made on first use. */
    @Synchronized
    fun screenResults(context: Context): ScreenResults =
        screenResults ?: newScreenResults(context).also { screenResults = it }

    /**
     * Drops the holder so the next [screenResults] makes a fresh one, which
     * seeds itself from the snapshot again, as a cold start does. Instrumented
     * tests only; the old holder's run, if any, is left to finish unseen.
     */
    @VisibleForTesting
    @Synchronized
    fun resetScreenResultsForTest() {
        screenResults = null
    }

    /**
     * Where the last worked-out Tonight is kept: `filesDir`, which is
     * credential-encrypted, and never device-protected storage. The snapshot
     * is derived from the precise position, which must not be readable before
     * first unlock (see [BootAware]).
     */
    fun tonightSnapshots(context: Context): TonightSnapshots =
        FileTonightSnapshots(context.applicationContext.filesDir)
}
