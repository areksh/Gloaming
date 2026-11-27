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

    /** What the widget shows, which is read before the phone is first unlocked. */
    private val shownKeys = setOf(
        "last_alert_at",
        "last_alert_probability",
        "armed",
        "last_poll_at",
        "last_probability",
        "last_reading_at",
        "last_error",
        "last_from_aurorawatch",
    )

    private fun shownOnly(state: AlertState) = AlertState(
        lastAlertAt = state.lastAlertAt,
        lastAlertProbability = state.lastAlertProbability,
        armed = state.armed,
        lastPollAt = state.lastPollAt,
        lastProbability = state.lastProbability,
        lastReadingAt = state.lastReadingAt,
        lastError = state.lastError,
        lastFromAuroraWatch = state.lastFromAuroraWatch,
    )

    /**
     * The alert state is kept where the phone can read it before it is first
     * unlocked, for the widget. Most of it is not the widget's and is made
     * from the position: which pass was announced and when it peaks here,
     * which events, what is in the calendar, a verdict's cloud, the pollers'
     * bookmarks. With before-unlock alerting off none of that may be kept
     * there, and nothing wants it there: no check runs before unlock. So it
     * is kept wherever the poll's settings are, and only the aurora reading
     * the widget shows stays.
     */
    @Test
    fun `what is made from the position is kept where it is told to be, and nowhere else`() {
        val readableBeforeUnlock = FakeSharedPreferences()
        val besideThePosition = FakeSharedPreferences()
        val store = PreferencesAlertStateStore(readableBeforeUnlock) { besideThePosition }

        store.update { everyAlertFieldChanged() }

        assertEquals(shownKeys, readableBeforeUnlock.all.keys)
        assertEquals(emptySet<String>(), besideThePosition.all.keys intersect shownKeys)
        assertTrue(besideThePosition.all.keys.size >= 15)
        assertEquals(
            everyAlertFieldChanged(),
            PreferencesAlertStateStore(readableBeforeUnlock) { besideThePosition }.read(),
        )
    }

    /** With before-unlock alerting on the two are one store, and it is written as it always was. */
    @Test
    fun `told to keep it all in the one store, it does`() {
        val prefs = FakeSharedPreferences()

        PreferencesAlertStateStore(prefs) { prefs }.update { everyAlertFieldChanged() }

        assertEquals(everyAlertFieldChanged(), PreferencesAlertStateStore(prefs).read())
    }

    /**
     * Before first unlock the other store cannot be opened. What the widget
     * shows is still read and written. The rest is neither: none of it is
     * reported, and what is kept is as it was once the phone is unlocked.
     */
    @Test
    fun `with the other store closed what is shown is read and written and the rest is left alone`() {
        val readableBeforeUnlock = FakeSharedPreferences()
        val besideThePosition = FakeSharedPreferences()
        PreferencesAlertStateStore(readableBeforeUnlock) { besideThePosition }.update { everyAlertFieldChanged() }

        val locked = PreferencesAlertStateStore(readableBeforeUnlock) { null }
        val seen = locked.update { it.copy(lastPollAt = 5_000L, followingCatalogue = null, announcedEvents = emptySet()) }

        assertEquals(shownOnly(everyAlertFieldChanged()).copy(lastPollAt = 5_000L), seen)
        assertEquals(
            everyAlertFieldChanged().copy(lastPollAt = 5_000L),
            PreferencesAlertStateStore(readableBeforeUnlock) { besideThePosition }.read(),
        )
    }

    /** A store that throws when it is opened locked is a store that cannot be opened. */
    @Test
    fun `a store that cannot be opened is a closed one`() {
        val prefs = FakeSharedPreferences()
        val store = PreferencesAlertStateStore(prefs) { throw IllegalStateException("locked") }

        val seen = store.update { everyAlertFieldChanged() }

        assertEquals(everyAlertFieldChanged(), seen)
        assertEquals(shownOnly(everyAlertFieldChanged()), store.read())
    }

    /**
     * An earlier build kept all of it together. What was announced, what is
     * in the calendar and when each channel last spoke must come through an
     * update, or the app says it all again and writes the calendar twice. So
     * the first time the right store can be opened, what is in the wrong one
     * is moved.
     */
    @Test
    fun `what an earlier build kept with the rest is moved, once, to where it belongs`() {
        val readableBeforeUnlock = FakeSharedPreferences()
        PreferencesAlertStateStore(readableBeforeUnlock).update { everyAlertFieldChanged() }
        val besideThePosition = FakeSharedPreferences()

        val read = PreferencesAlertStateStore(readableBeforeUnlock) { besideThePosition }.read()

        assertEquals(everyAlertFieldChanged(), read)
        assertEquals(shownKeys, readableBeforeUnlock.all.keys)
    }

    /** Still closed, it is not thrown away for want of somewhere to put it. */
    @Test
    fun `what an earlier build kept waits where it is while the other store is closed`() {
        val readableBeforeUnlock = FakeSharedPreferences()
        PreferencesAlertStateStore(readableBeforeUnlock).update { everyAlertFieldChanged() }
        val besideThePosition = FakeSharedPreferences()

        PreferencesAlertStateStore(readableBeforeUnlock) { null }.update { it.copy(lastPollAt = 5_000L) }

        assertEquals(
            everyAlertFieldChanged().copy(lastPollAt = 5_000L),
            PreferencesAlertStateStore(readableBeforeUnlock) { besideThePosition }.read(),
        )
    }

    /** Where both hold some, the one in the right place is the one that has been in use. */
    @Test
    fun `a stray copy in the wrong store does not replace what is in the right one`() {
        val readableBeforeUnlock = FakeSharedPreferences()
        val besideThePosition = FakeSharedPreferences()
        PreferencesAlertStateStore(readableBeforeUnlock).update { AlertState(lastPassCatalogue = 1, followingCatalogue = 2) }
        PreferencesAlertStateStore(FakeSharedPreferences()) { besideThePosition }
            .update { AlertState(lastPassCatalogue = 25544) }

        val read = PreferencesAlertStateStore(readableBeforeUnlock) { besideThePosition }.read()

        assertEquals(25544, read.lastPassCatalogue)
        assertEquals(2, read.followingCatalogue)
        assertEquals(emptySet<String>(), readableBeforeUnlock.all.keys - shownKeys)
    }

    /**
     * Switching before-unlock alerting changes which store is the right one.
     * What has been announced and synced goes with the switch, in either
     * direction, and nothing of it stays behind.
     */
    @Test
    fun `rehoming moves all of it from one store to the other and leaves what is shown`() {
        val from = FakeSharedPreferences()
        val to = FakeSharedPreferences()
        PreferencesAlertStateStore(from).update { everyAlertFieldChanged() }
        PreferencesAlertStateStore(FakeSharedPreferences()) { to }
            .update { AlertState(announcedComets = setOf("left from before"), followingCatalogue = 7) }

        PreferencesAlertStateStore.rehome(from = from, to = to)

        assertEquals(shownKeys, from.all.keys)
        assertEquals(
            everyAlertFieldChanged(),
            PreferencesAlertStateStore(from) { to }.read(),
        )
    }

    /**
     * Where the position kept in the new store is the whole degree, the pass,
     * the verdict and the bookmarks are not to go there at all. Moved with
     * the rest and taken out after, they were on the disk in between, and a
     * process ended there left them for as long as nothing overwrote them.
     */
    @Test
    fun `rehoming without what places the observer never writes it to the new store`() {
        val from = FakeSharedPreferences()
        val to = FakeSharedPreferences()
        PreferencesAlertStateStore(from).update { everyAlertFieldChanged() }
        val before = PreferencesAlertStateStore.coarsenings

        PreferencesAlertStateStore.rehome(from = from, to = to, withWhatPlaces = false)

        assertEquals(shownKeys, from.all.keys)
        assertEquals(
            setOf(
                "last_iss_alert_at", "last_bright_alert_at", "last_train_alert_at",
                "announced_events", "announced_comets", "faded_comets",
                "synced_events", "synced_destination",
            ),
            to.all.keys,
        )
        // Never, and not only not now: the fake remembers all it was given.
        assertEquals(to.all.keys, to.everPut)
        // And a check running across it is told, as after any clear-out.
        assertEquals(before + 1, PreferencesAlertStateStore.coarsenings)
    }

    /**
     * The new store may hold some of it already: what an earlier build kept
     * there, not yet moved because nothing has read the state since the
     * update. With nothing to bring across there is still that to take out.
     */
    @Test
    fun `rehoming without what places the observer takes it out of the new store even with nothing to bring`() {
        val from = FakeSharedPreferences()
        val to = FakeSharedPreferences()
        PreferencesAlertStateStore(to).update { everyAlertFieldChanged() }

        PreferencesAlertStateStore.rehome(from = from, to = to, withWhatPlaces = false)

        val left = PreferencesAlertStateStore(to).read()
        assertNull(left.lastPassCatalogue)
        assertNull(left.followingCatalogue)
        assertNull(left.pendingVerdict)
        assertNull(left.passCheckFingerprint)
        assertEquals(everyAlertFieldChanged().announcedEvents, left.announcedEvents)
    }

    /**
     * A read asks which store is the right one, and that can be slow: it
     * asks the system whether the phone is unlocked. Asked outside the lock,
     * the answer could be a moment out of date by the time it was used - the
     * option switched and everything moved in between - and the read then
     * took what it found in the new place for something left in the wrong
     * one, and moved it all back. With the option on and its store emptied,
     * every notice was given again and the calendar written twice.
     *
     * So the store is asked for under the lock a switch is made under, and a
     * switch waits for a read that has already asked.
     */
    @Test
    fun `a read under way when the option is switched does not move everything back`() {
        val readableBeforeUnlock = FakeSharedPreferences()
        val besideThePosition = FakeSharedPreferences()
        val on = java.util.concurrent.atomic.AtomicBoolean(false)
        PreferencesAlertStateStore(readableBeforeUnlock) { besideThePosition }.update { everyAlertFieldChanged() }
        val asked = java.util.concurrent.CountDownLatch(1)
        val switched = java.util.concurrent.CountDownLatch(1)
        val slowToAnswer = PreferencesAlertStateStore(readableBeforeUnlock) {
            val right = if (on.get()) readableBeforeUnlock else besideThePosition
            asked.countDown()
            switched.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            right
        }

        val reading = Thread { slowToAnswer.read() }.apply { start() }
        asked.await()
        PreferencesAlertStateStore.switching {
            on.set(true)
            PreferencesAlertStateStore.rehome(from = besideThePosition, to = readableBeforeUnlock)
        }
        switched.countDown()
        reading.join()

        assertEquals(emptySet<String>(), besideThePosition.all.keys)
        assertEquals(
            everyAlertFieldChanged(),
            PreferencesAlertStateStore(readableBeforeUnlock) { readableBeforeUnlock }.read(),
        )
    }

    /**
     * A check that was running when the kept position was made coarser
     * writes what it worked out at the finer one after the clear-out. The
     * count is how whoever ran the check knows to clear out again.
     */
    @Test
    fun `forgetting what places the observer is counted, so a check that straddled it can tell`() {
        val prefs = FakeSharedPreferences()
        val before = PreferencesAlertStateStore.coarsenings

        PreferencesAlertStateStore.forgetWhatPlaces(prefs)

        assertEquals(before + 1, PreferencesAlertStateStore.coarsenings)
    }

    /**
     * A check tells which position to work at from the flag, and whether to
     * clear up after itself from the count. Counted only as the records were
     * cleared, before the flag was written, a check that began in between
     * read the count after it had moved and the flag before it had: it
     * worked at the exact position, wrote what it found into the store just
     * cleared, and saw nothing to clear up. So the count is moved once more
     * when the flag is in place.
     */
    @Test
    fun `a coarsening can be counted again once the flag that goes with it is written`() {
        val before = PreferencesAlertStateStore.coarsenings

        PreferencesAlertStateStore.noteCoarsening()

        assertEquals(before + 1, PreferencesAlertStateStore.coarsenings)
    }

    /**
     * For when the position kept before unlock is made coarser: what would
     * place the phone more closely than that goes, and what only stops the
     * app repeating itself stays.
     */
    @Test
    fun `forgetting what places the observer takes the passes, the verdict and the bookmarks only`() {
        val prefs = FakeSharedPreferences()
        PreferencesAlertStateStore(prefs).update { everyAlertFieldChanged() }

        PreferencesAlertStateStore.forgetWhatPlaces(prefs)

        assertEquals(
            everyAlertFieldChanged().copy(
                lastPassPeakAt = null,
                lastPassCatalogue = null,
                followingCatalogue = null,
                followingPeakAt = null,
                followingRisesAt = null,
                pendingVerdict = null,
                nextPassCheckAt = null,
                passCheckFingerprint = null,
                nextEventCheckAt = null,
                eventCheckFingerprint = null,
            ),
            PreferencesAlertStateStore(prefs).read(),
        )
    }

    /**
     * The change is made to what is stored at that moment, whoever stored it
     * and through whichever instance - every caller builds a store of its own
     * over the same preferences.
     */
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
