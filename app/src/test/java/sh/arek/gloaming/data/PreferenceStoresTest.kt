package sh.arek.gloaming.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.data.LocationMode
import sh.arek.gloaming.data.WatchDuration

class PreferenceStoresTest {

    private fun settingsStore() = PreferencesSettingsStore(FakeSharedPreferences())

    @Test
    fun `keeps a custom retention`() {
        val store = settingsStore()

        store.write(UserSettings(logRetentionDays = 30))

        assertEquals(30, store.read().logRetentionDays)
    }

    @Test
    fun `clamps a stored retention beyond a year`() {
        val prefs = FakeSharedPreferences()
        prefs.edit().putInt("log_retention_days", 9999).commit()

        assertEquals(365, PreferencesSettingsStore(prefs).read().logRetentionDays)
    }

    /**
     * The position must come back exactly as typed.
     *
     * This is the regression: saving 55.95 and reopening the app showed 56.0,
     * because the coarse mirror was landing in the same store as the precise
     * value and overwriting it.
     */
    @Test
    fun `returns the position exactly as it was written`() {
        val store = settingsStore()

        store.write(UserSettings(latitude = 55.95, longitude = -3.19))

        val read = store.read()
        assertEquals(55.95, read.latitude!!, 0.0)
        assertEquals(-3.19, read.longitude!!, 0.0)
    }

    @Test
    fun `survives values that do not round to anything tidy`() {
        val store = settingsStore()

        store.write(UserSettings(latitude = -42.8794, longitude = 147.3294))

        assertEquals(-42.8794, store.read().latitude!!, 0.0)
        assertEquals(147.3294, store.read().longitude!!, 0.0)
    }

    /**
     * Every field, each set away from its default.
     *
     * The name has to be true for this to be worth anything. It was not: the
     * test set eleven fields of twenty-eight and drifted further behind with
     * each one added, which is how four calendar settings shipped without ever
     * being written to disk - turning calendar alerts off, restarting, and
     * finding them on again. Comparing the whole object means a field added
     * without persistence fails here rather than on somebody's phone.
     */
    /**
     * Every field, each set away from its default.
     *
     * The name has to be true for this to be worth anything, and twice now it
     * has not been. It first set eleven fields of twenty-eight, which is how
     * four calendar settings shipped without ever being written to disk -
     * turning calendar alerts off, restarting, and finding them on again.
     * Comparing the whole object fixed that much. It did not fix the rest:
     * `hiddenEventKinds` was still never persisted, because a field the
     * fixture leaves at its default compares equal whether it was written or
     * not, so the calendar's kind filter was lost on every restart.
     *
     * The test below this one now polices that, so the trap cannot be sprung a
     * third time.
     */
    private fun everySettingChanged() = UserSettings(
        latitude = 69.65,
        longitude = 18.96,
        threshold = 70,
        alertsEnabled = false,
        pollIntervalMinutes = 30,
        alertsBeforeUnlock = true,
        cloudTolerance = 55,
        cloudGateEnabled = false,
        quietHours = QuietHours(23 * 60, 7 * 60),
        quietHoursOverride = true,
        nightVision = true,
        showEveryConstellation = true,
        passAlertsEnabled = false,
        auroraAlertIntervalMinutes = 180,
        issPassAlertIntervalMinutes = 720,
        brightPassAlertIntervalMinutes = 60,
        trainPassAlertIntervalMinutes = 120,
        followStationPassesAutomatically = true,
        watchDuration = WatchDuration.UntilLight,
        preciseLocationBeforeUnlock = true,
        passAlertLeadMinutes = 45,
        minimumPassElevationDegrees = 30,
        liveFollowLeadMinutes = 15,
        liveFollowMaxMinutes = 20,
        logRetentionDays = 14,
        eventAlertsEnabled = false,
        eventHeadsUpDays = 7,
        eventAlertLeadMinutes = 240,
        eclipseFollowMaxMinutes = 240,
        locationMode = LocationMode.Automatic,
        locationCadence = LocationCadence.Every(12),
        locationUpdatedAt = 1_800_000_000_000L,
        backgroundLocationRevoked = true,
        notifyAboutEveryEvent = false,
        starredEvents = setOf("SolarEclipse|1817197223000"),
        calendarSync = CalendarSync.OwnCalendar,
        automaticSettings = true,
        hiddenEventKinds = setOf("Conjunction", "Season"),
        cometMagnitudeThreshold = 8,
        minimumCometAltitudeDegrees = 25,
        cometObservationStaleDays = 30,
        cometMoonTolerance = 25,
        setupDone = true,
        compassOfferedAt = 1_800_000_000_000L,
        compassCheckedAt = 1_800_100_000_000L,
        compassOffsetDegrees = -7.5,
        nightVisionWhenFinding = false,
        findAim = FindAim.LookThrough,
    )

    @Test
    fun `round-trips every setting`() {
        val store = settingsStore()
        val settings = everySettingChanged()

        store.write(settings)

        assertEquals(settings, store.read())
    }

    /**
     * The guard on the test above: the fixture must differ from the defaults in
     * every single field.
     *
     * Without this, adding a setting and forgetting to persist it passes both
     * round-trip tests - the fixture leaves the new field at its default, the
     * store returns the default because it never wrote anything, and the two
     * compare equal. That is precisely how `hiddenEventKinds` shipped
     * unpersisted for a whole phase.
     *
     * Java reflection rather than Kotlin's, which would need `kotlin-reflect`
     * on the test path for nothing this does not already get. Computed
     * properties have no backing field and so do not appear, which is right:
     * they are derived and there is nothing to persist.
     */
    @Test
    fun `the round-trip fixture leaves no field at its default`() {
        val defaults = UserSettings()
        val changed = everySettingChanged()

        val untouched = UserSettings::class.java.declaredFields
            .filterNot { it.isSynthetic || java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .onEach { it.isAccessible = true }
            .filter { it.get(changed) == it.get(defaults) }
            .map { it.name }

        assertEquals(
            "these are left at their default, so the round-trip test cannot see them",
            emptyList<String>(),
            untouched,
        )
    }

    /**
     * The same, the other way round: a field left at its default must survive
     * too. A store that only writes non-defaults would pass the test above and
     * still lose a deliberate "off" that happens to match the default.
     */
    @Test
    fun `round-trips a settings object left entirely at its defaults`() {
        val store = settingsStore()

        store.write(UserSettings())

        assertEquals(UserSettings(), store.read())
    }

    // Off is the default, and it has to survive being written: a null that read
    // back as some stored pair would silence the app on its own initiative.
    @Test
    fun `clearing quiet hours removes them rather than storing midnight`() {
        val store = settingsStore()
        store.write(UserSettings(quietHours = QuietHours(23 * 60, 7 * 60)))

        store.write(UserSettings(quietHours = null))

        assertNull(store.read().quietHours)
    }

    @Test
    fun `round-trips quiet hours that begin at midnight`() {
        val store = settingsStore()

        store.write(UserSettings(quietHours = QuietHours(0, 6 * 60)))

        assertEquals(QuietHours(0, 6 * 60), store.read().quietHours)
    }

    @Test
    fun `reads sensible defaults from an empty store`() {
        val settings = settingsStore().read()

        assertNull(settings.latitude)
        assertNull(settings.longitude)
        assertEquals(UserSettings.DEFAULT_THRESHOLD, settings.threshold)
        assertTrue(settings.alertsEnabled)
        assertEquals(false, settings.alertsBeforeUnlock)
        assertEquals(UserSettings.DEFAULT_CLOUD_TOLERANCE, settings.cloudTolerance)
        assertTrue(settings.cloudGateEnabled)
        assertNull(settings.quietHours)
        assertEquals(false, settings.quietHoursOverride)
        assertEquals(false, settings.nightVision)
    }

    @Test
    fun `an existing install with a location counts as set up`() {
        val prefs = FakeSharedPreferences()
        // What an install from before first-run setup holds: a position, and
        // no setup key at all.
        PreferencesSettingsStore(prefs).write(UserSettings(latitude = 55.95, longitude = -3.19))
        prefs.edit().remove("setup_done").apply()

        assertTrue(PreferencesSettingsStore(prefs).read().setupDone)
    }

    @Test
    fun `an install from before the compass check reads its defaults`() {
        val settings = settingsStore().read()

        assertNull(settings.compassOfferedAt)
        assertNull(settings.compassCheckedAt)
        assertEquals(0.0, settings.compassOffsetDegrees, 0.0)
        assertTrue(settings.nightVisionWhenFinding)
        assertEquals(FindAim.TopEdge, settings.findAim)
    }

    @Test
    fun `a fresh install is not set up`() {
        assertEquals(false, settingsStore().read().setupDone)
    }

    @Test
    fun `an explicit set-up stays set up with no location`() {
        val store = settingsStore()
        store.write(UserSettings(setupDone = true))

        assertTrue(store.read().setupDone)
    }

    @Test
    fun `an explicit not-yet-set-up survives a location being saved`() {
        val store = settingsStore()
        store.write(UserSettings(latitude = 55.95, longitude = -3.19, setupDone = false))

        assertEquals(false, store.read().setupDone)
    }

    @Test
    fun `reads an unknown cadence as each time the app opens`() {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("location_cadence", "fortnightly").apply()

        assertEquals(LocationCadence.OnOpen, PreferencesSettingsStore(prefs).read().locationCadence)
    }

    @Test
    fun `reads a stored manual cadence as each time the app opens`() {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("location_cadence", "manual").apply()

        assertEquals(LocationCadence.OnOpen, PreferencesSettingsStore(prefs).read().locationCadence)
    }

    @Test
    fun `clamps stored interval hours to one through forty-eight`() {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString("location_cadence", "every").putInt("location_cadence_hours", 500).apply()

        assertEquals(LocationCadence.Every(48), PreferencesSettingsStore(prefs).read().locationCadence)
    }

    @Test
    fun `clearing a location removes it rather than storing a zero`() {
        val store = settingsStore()
        store.write(UserSettings(latitude = 55.95, longitude = -3.19))

        store.write(UserSettings(latitude = null, longitude = null))

        assertNull(store.read().latitude)
        assertNull(store.read().longitude)
    }

    /**
     * Every field of the alert state, each away from its default.
     *
     * Held to the same bar as the settings above, and for the same reason: this
     * is where the app remembers what it has already said, so a field that
     * silently fails to persist means saying it all again after a reboot.
     */
    private fun everyAlertFieldChanged() = AlertState(
        lastAlertAt = 1_700_000_000_000,
        lastAlertProbability = 62,
        armed = false,
        lastPollAt = 1_700_000_100_000,
        lastProbability = 41,
        lastReadingAt = 1_700_000_090_000,
        lastError = "offline",
        lastFromAuroraWatch = true,
        lastPassPeakAt = 1_700_000_150_000,
        lastPassCatalogue = 25544,
        lastIssAlertAt = 1_700_000_160_000,
        lastBrightAlertAt = 1_700_000_170_000,
        lastTrainAlertAt = 1_700_000_180_000,
        nextPassCheckAt = 1_700_000_200_000,
        passCheckFingerprint = "0f1e2d3c4b5a69788796a5b4c3d2e1f0",
        announcedEvents = setOf("SolarEclipse|1700000000000|Tonight"),
        nextEventCheckAt = 1_700_000_300_000,
        eventCheckFingerprint = "f0e1d2c3b4a5968778695a4b3c2d1e0f",
        announcedComets = setOf("C/1995 O1 (Hale-Bopp)"),
        fadedComets = mapOf("C/2020 F3 (NEOWISE)" to 1_700_000_250_000),
        syncedEvents = setOf("SolarEclipse|1817197223000|42"),
        syncedDestination = CalendarSync.DeviceCalendar,
        pendingVerdict = """{"atMillis":1817197223000,"channel":"Aurora","probability":45}""",
        followingCatalogue = 25544,
        followingPeakAt = 1_700_000_400_000,
        followingRisesAt = 1_700_000_350_000,
    )

    @Test
    fun `round-trips alert state`() {
        val store = PreferencesAlertStateStore(FakeSharedPreferences())
        val state = everyAlertFieldChanged()

        store.update { state }

        assertEquals(state, store.read())
    }

    /** The same guard the settings fixture has, for the same failure. */
    @Test
    fun `the alert state fixture leaves no field at its default`() {
        val defaults = AlertState()
        val changed = everyAlertFieldChanged()

        val untouched = AlertState::class.java.declaredFields
            .filterNot { it.isSynthetic || java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .onEach { it.isAccessible = true }
            .filter { it.get(changed) == it.get(defaults) }
            .map { it.name }

        assertEquals(
            "these are left at their default, so the round-trip test cannot see them",
            emptyList<String>(),
            untouched,
        )
    }

    // --- one state, many writers ---

    /**
     * The change is made to what is stored at that moment, whoever stored it
     * and through whichever instance - every caller builds a store of its own
     * over the same preferences.
     */
    private val bookmarkKeys = setOf(
        "next_pass_check_at",
        "next_pass_check_fingerprint",
        "next_event_check_at",
        "next_event_check_fingerprint",
    )

    private val bookmarked = AlertState(
        lastPollAt = 1_000L,
        nextPassCheckAt = 2_000L,
        passCheckFingerprint = "a pass fingerprint",
        nextEventCheckAt = 3_000L,
        eventCheckFingerprint = "an event fingerprint",
    )

    /**
     * A bookmark's fingerprint is worked out from the position the poller
     * read, to about a kilometre. The alert state is kept where the phone can
     * read it before it is first unlocked, and nothing made from the precise
     * position may be kept there. So the bookmarks - each instant with its
     * fingerprint, which mean nothing apart - are kept wherever the poll's
     * settings are, and with before-unlock alerting off that is the other
     * store.
     */
    @Test
    fun `the pollers' bookmarks are kept where they are told to be, and nowhere else`() {
        val readableBeforeUnlock = FakeSharedPreferences()
        val besideThePosition = FakeSharedPreferences()
        val store = PreferencesAlertStateStore(readableBeforeUnlock) { besideThePosition }

        store.update { bookmarked }

        assertEquals(emptySet<String>(), readableBeforeUnlock.all.keys intersect bookmarkKeys)
        assertEquals(bookmarkKeys, besideThePosition.all.keys)
        assertEquals(bookmarked, PreferencesAlertStateStore(readableBeforeUnlock) { besideThePosition }.read())
    }

    /** With before-unlock alerting on the two are one store, and it is written as it always was. */
    @Test
    fun `bookmarks told to be in the same store are kept with the rest`() {
        val prefs = FakeSharedPreferences()

        PreferencesAlertStateStore(prefs) { prefs }.update { bookmarked }

        assertTrue(prefs.all.keys.containsAll(bookmarkKeys))
        assertEquals(bookmarked, PreferencesAlertStateStore(prefs) { prefs }.read())
    }

    /**
     * Before first unlock the other store cannot be opened. The rest of the
     * alert state is still read and written - the widget shows it - and the
     * bookmarks are neither: none are reported, and those kept are as they
     * were when the phone is unlocked.
     */
    @Test
    fun `with nowhere to keep bookmarks the rest is read and written and they are left alone`() {
        val readableBeforeUnlock = FakeSharedPreferences()
        val besideThePosition = FakeSharedPreferences()
        PreferencesAlertStateStore(readableBeforeUnlock) { besideThePosition }.update { bookmarked }

        val locked = PreferencesAlertStateStore(readableBeforeUnlock) { null }
        val seen = locked.update { it.copy(lastPollAt = 5_000L) }

        assertEquals(AlertState(lastPollAt = 5_000L), seen)
        assertEquals(
            bookmarked.copy(lastPollAt = 5_000L),
            PreferencesAlertStateStore(readableBeforeUnlock) { besideThePosition }.read(),
        )
    }

    /** A store that throws when it is opened locked is a store that cannot be opened. */
    @Test
    fun `a bookmark store that cannot be opened is no bookmark store`() {
        val prefs = FakeSharedPreferences()
        val store = PreferencesAlertStateStore(prefs) { throw IllegalStateException("locked") }

        val seen = store.update { bookmarked }

        assertEquals(1_000L, seen.lastPollAt)
        assertEquals(1_000L, store.read().lastPollAt)
        assertEquals(null, store.read().nextPassCheckAt)
    }

    /**
     * An earlier build kept the bookmarks with everything else. They are not
     * gone by, and they are taken out at the first write.
     */
    @Test
    fun `bookmarks an earlier build left with the rest are not used, and are taken away`() {
        val readableBeforeUnlock = FakeSharedPreferences()
        PreferencesAlertStateStore(readableBeforeUnlock).update { bookmarked }
        val store = PreferencesAlertStateStore(readableBeforeUnlock) { FakeSharedPreferences() }

        assertEquals(AlertState(lastPollAt = 1_000L), store.read())
        store.update { it.copy(lastPollAt = 6_000L) }

        assertEquals(emptySet<String>(), readableBeforeUnlock.all.keys intersect bookmarkKeys)
    }

    /** For when before-unlock alerting is switched off, and what was made under it has to go. */
    @Test
    fun `forgetting the bookmarks in a store takes them and nothing else`() {
        val prefs = FakeSharedPreferences()
        PreferencesAlertStateStore(prefs).update { bookmarked }

        PreferencesAlertStateStore.forgetBookmarks(prefs)

        assertEquals(AlertState(lastPollAt = 1_000L), PreferencesAlertStateStore(prefs).read())
    }

    @Test
    fun `an update builds on what another store instance has just written`() {
        val prefs = FakeSharedPreferences()
        val poller = PreferencesAlertStateStore(prefs)
        val receiver = PreferencesAlertStateStore(prefs)
        poller.update { everyAlertFieldChanged() }

        val stored = receiver.update { it.copy(followingCatalogue = 20580) }

        assertEquals(everyAlertFieldChanged().copy(followingCatalogue = 20580), stored)
        assertEquals(stored, poller.read())
    }

    /**
     * Two writers at once, each changing a field of its own a thousand times.
     * Read-then-write without a lock loses one side's change whenever the two
     * interleave, which is what left a pass announced twice; under the lock
     * every one of the two thousand lands.
     */
    @Test
    fun `updates from two threads at once lose nothing`() {
        val prefs = FakeSharedPreferences()
        val rounds = 1_000
        val start = java.util.concurrent.CountDownLatch(1)
        val aurora = Thread {
            start.await()
            repeat(rounds) {
                PreferencesAlertStateStore(prefs).update {
                    it.copy(lastAlertProbability = (it.lastAlertProbability ?: 0) + 1)
                }
            }
        }
        val passes = Thread {
            start.await()
            repeat(rounds) {
                PreferencesAlertStateStore(prefs).update {
                    it.copy(lastPassCatalogue = (it.lastPassCatalogue ?: 0) + 1)
                }
            }
        }
        aurora.start()
        passes.start()
        start.countDown()
        aurora.join()
        passes.join()

        val state = PreferencesAlertStateStore(prefs).read()
        assertEquals(rounds, state.lastAlertProbability)
        assertEquals(rounds, state.lastPassCatalogue)
    }

    @Test
    fun `alert state defaults to armed with nothing recorded`() {
        val state = PreferencesAlertStateStore(FakeSharedPreferences()).read()

        assertTrue(state.armed)
        assertNull(state.lastAlertAt)
        assertNull(state.lastPollAt)
        assertNull(state.lastError)
    }

    // The two stores are separate files, and writing the coarse mirror must not
    // touch the precise copy. Conflating them is exactly what went wrong.
    @Test
    fun `the two stores do not share values`() {
        val credential = PreferencesSettingsStore(FakeSharedPreferences())
        val device = PreferencesSettingsStore(FakeSharedPreferences())

        credential.write(UserSettings(latitude = 55.95, longitude = -3.19))
        device.write(UserSettings(latitude = 56.0, longitude = 357.0))

        assertEquals(55.95, credential.read().latitude!!, 0.0)
        assertNotEquals(credential.read().longitude!!, device.read().longitude!!, 0.0)
    }

    // --- the two stores share one file ---

    /**
     * Clearing the settings must not take the alert state with it.
     *
     * They share one preferences file, and `clear()` was `edit().clear()` - so
     * every settings save with before-unlock alerting off, which is the
     * default, wiped the hysteresis latch, the last poll, the record of which
     * events had already been announced, which comets had said goodbye, and the
     * next check times. Changing any setting made the app forget it had already
     * told you about tonight's eclipse.
     */
    @Test
    fun `clearing the settings leaves the alert state alone`() {
        val prefs = FakeSharedPreferences()
        val settings = PreferencesSettingsStore(prefs)
        val state = PreferencesAlertStateStore(prefs)

        settings.write(everySettingChanged())
        state.update { everyAlertFieldChanged() }

        settings.clear()

        assertEquals(everyAlertFieldChanged(), state.read())
    }

    @Test
    fun `clearing the settings does clear the settings`() {
        val prefs = FakeSharedPreferences()
        val settings = PreferencesSettingsStore(prefs)

        settings.write(everySettingChanged())
        settings.clear()

        assertEquals(UserSettings(), settings.read())
    }

    /**
     * The list of keys `clear()` removes is written out by hand, so it can fall
     * behind `write()`. This is what catches that: anything `write()` puts in
     * the file must be something `clear()` takes back out.
     */
    @Test
    fun `clearing removes every key the settings store writes`() {
        val prefs = FakeSharedPreferences()
        PreferencesSettingsStore(prefs).write(everySettingChanged())
        val written = prefs.all.keys

        PreferencesSettingsStore(prefs).clear()

        assertEquals(emptySet<String>(), prefs.all.keys intersect written)
    }

    // --- the bookmark salt ---

    /**
     * A state written before bookmarks carried a fingerprint reads back with
     * none, which no fingerprint the poller works out can equal - so the first
     * check after an update ignores the old bookmark and looks again.
     */
    @Test
    fun `a bookmark from before fingerprints existed reads back without one`() {
        val prefs = FakeSharedPreferences()
        prefs.edit()
            .putLong("next_pass_check_at", 1_700_000_200_000)
            .putLong("next_event_check_at", 1_700_000_300_000)
            .commit()

        val state = PreferencesAlertStateStore(prefs).read()

        assertEquals(1_700_000_200_000, state.nextPassCheckAt)
        assertNull(state.passCheckFingerprint)
        assertNull(state.eventCheckFingerprint)
    }

    @Test
    fun `the bookmark salt is made once and then kept`() {
        val prefs = FakeSharedPreferences()

        val first = PreferencesBookmarkSalt(prefs).read()

        assertTrue(first, Regex("[0-9a-f]{32}").matches(first))
        assertEquals(first, PreferencesBookmarkSalt(prefs).read())
        assertNotEquals(first, PreferencesBookmarkSalt(FakeSharedPreferences()).read())
    }

    /** An ordinary save is not a reason to forget every bookmark. */
    @Test
    fun `saving the settings keeps the bookmark salt`() {
        val prefs = FakeSharedPreferences()
        val salt = PreferencesBookmarkSalt(prefs).read()

        PreferencesSettingsStore(prefs).write(everySettingChanged())
        PreferencesSettingsStore(prefs).write(everySettingChanged().copy(threshold = 20))

        assertEquals(salt, PreferencesBookmarkSalt(prefs).read())
    }

    /**
     * Turning before-unlock alerting off clears the mirror so that no position
     * stays in the weaker store. A fingerprint worked out from that position is
     * still in the alert state beside it until the poller next runs, and with
     * the salt left behind it could be matched against every place in turn.
     */
    @Test
    fun `clearing the settings takes the bookmark salt with the position it hid`() {
        val prefs = FakeSharedPreferences()
        PreferencesSettingsStore(prefs).write(everySettingChanged())
        val salt = PreferencesBookmarkSalt(prefs).read()

        PreferencesSettingsStore(prefs).clear()

        assertNotEquals(salt, PreferencesBookmarkSalt(prefs).read())
    }

    /** The same, for a mirror reduced from the precise position to the grid cell. */
    @Test
    fun `making the stored position coarser takes the bookmark salt with the finer one`() {
        val prefs = FakeSharedPreferences()
        val precise = UserSettings(
            latitude = 55.95,
            longitude = -3.19,
            alertsBeforeUnlock = true,
            preciseLocationBeforeUnlock = true,
        )
        PreferencesSettingsStore(prefs).write(precise)
        val salt = PreferencesBookmarkSalt(prefs).read()

        PreferencesSettingsStore(prefs).write(
            precise.copy(latitude = 56.0, longitude = -3.0, preciseLocationBeforeUnlock = false),
        )

        assertNotEquals(salt, PreferencesBookmarkSalt(prefs).read())
    }
}

/**
 * Where tonight's outlook is kept. It carries the observer's grid cell, so it
 * follows the same rule as the settings mirror: the device-encrypted store
 * only when before-unlock alerting is on.
 */
class OutlookPartitionTest {

    @Test
    fun `keeps the outlook in device-encrypted storage only when before-unlock alerting is on`() {
        assertEquals(StoragePartition.Device, BootAware.outlookPartition(beforeUnlock = true, unlocked = true))
        assertEquals(StoragePartition.Device, BootAware.outlookPartition(beforeUnlock = true, unlocked = false))
    }

    @Test
    fun `keeps the outlook beside the precise position otherwise`() {
        assertEquals(StoragePartition.Credential, BootAware.outlookPartition(beforeUnlock = false, unlocked = true))
    }

    /** Credential-encrypted storage cannot be opened before first unlock, so there is nothing to read. */
    @Test
    fun `has nowhere to read the outlook from before first unlock with the option off`() {
        assertNull(BootAware.outlookPartition(beforeUnlock = false, unlocked = false))
    }
}

class MirrorSelectionTest {

    private val precise = UserSettings(latitude = 55.95, longitude = -3.19, threshold = 40)

    @Test
    fun `mirrors nothing when before-unlock alerting is off`() {
        assertNull(BootAware.mirrorOf(precise.copy(alertsBeforeUnlock = false)))
    }

    @Test
    fun `mirrors nothing when there is no location to reduce`() {
        assertNull(BootAware.mirrorOf(UserSettings(alertsBeforeUnlock = true)))
    }

    // Only the cell reaches the weaker store. This is the privacy claim the
    // whole option rests on.
    @Test
    fun `mirrors the grid cell rather than the precise position`() {
        val mirror = BootAware.mirrorOf(precise.copy(alertsBeforeUnlock = true))!!

        assertEquals(56.0, mirror.latitude!!, 0.0)
        assertEquals(-3.0, mirror.longitude!!, 0.0)
        assertNotEquals(precise.latitude!!, mirror.latitude!!, 0.0)
    }

    /**
     * A longitude, not a grid column.
     *
     * The mirror used to store the grid's own 0-359 column, so a user west of
     * Greenwich came back at 357 before first unlock. The aurora lookup wraps
     * and did not care, which is why it went unnoticed - but everything else
     * that takes a longitude does: the cloud forecast rejects 357 outright, and
     * a bounding box would place Edinburgh in Kazakhstan.
     */
    @Test
    fun `mirrors a western longitude as negative, not as a grid column`() {
        val mirror = BootAware.mirrorOf(precise.copy(alertsBeforeUnlock = true))!!

        assertTrue("longitude ${mirror.longitude} is outside -180..180", mirror.longitude!! in -180.0..180.0)
    }

    // Rounding still has to land on the same cell it always did, or a poll
    // before unlock would read a different part of the grid from one after it.
    @Test
    fun `mirrors to the same grid cell as the precise position`() {
        val settings = precise.copy(alertsBeforeUnlock = true)

        val mirror = BootAware.mirrorOf(settings)!!

        assertEquals(settings.cell, mirror.cell)
    }

    @Test
    fun `mirrors an eastern longitude unchanged`() {
        val tromso = UserSettings(latitude = 69.65, longitude = 18.96, alertsBeforeUnlock = true)

        val mirror = BootAware.mirrorOf(tromso)!!

        assertEquals(19.0, mirror.longitude!!, 0.0)
        assertEquals(tromso.cell, mirror.cell)
    }

    @Test
    fun `carries the rest of the settings the poll needs`() {
        val mirror = BootAware.mirrorOf(precise.copy(alertsBeforeUnlock = true))!!

        assertEquals(40, mirror.threshold)
        assertEquals(true, mirror.alertsBeforeUnlock)
    }

    /**
     * Rounding costs the aurora nothing and costs passes a great deal.
     *
     * The grid lookup rounds to whole degrees anyway, so an aurora alert before
     * first unlock is exactly as good either way. A pass prediction is not:
     * a degree is 111 km, which moves rise and set by tens of seconds and the
     * peak by whole degrees of elevation - so "look south-west at 22:14" stops
     * being true. Somebody who wants accurate passes before first unlock can
     * say so, and what they are trading is stated where they say it.
     */
    @Test
    fun `mirrors the precise position when the user has asked for that`() {
        val settings = precise.copy(alertsBeforeUnlock = true, preciseLocationBeforeUnlock = true)

        val mirror = BootAware.mirrorOf(settings)!!

        assertEquals(55.95, mirror.latitude!!, 0.0)
        assertEquals(-3.19, mirror.longitude!!, 0.0)
    }

    /** And it is off unless asked for: the default is still the grid cell. */
    @Test
    fun `rounds by default`() {
        val mirror = BootAware.mirrorOf(precise.copy(alertsBeforeUnlock = true))!!

        assertEquals(56.0, mirror.latitude!!, 0.0)
    }

    /** The option means nothing on its own; before-unlock alerting still gates it. */
    @Test
    fun `mirrors nothing precise when before-unlock alerting is off`() {
        val settings = precise.copy(alertsBeforeUnlock = false, preciseLocationBeforeUnlock = true)

        assertNull(BootAware.mirrorOf(settings))
    }
}
