package sh.arek.gloaming.data

import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * That the two preference stores really are two.
 *
 * This is the seam a unit test cannot reach: the split is a property of the
 * Android contexts, not of any logic. It went wrong once already, and silently
 * - `applicationContext` on a device-protected context hands back the ordinary
 * one, so the precise position and its coarse mirror were writing to the same
 * file and the mirror won.
 */
@RunWith(AndroidJUnit4::class)
class StoragePartitionTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private var savedCredential: Map<String, Any?> = emptyMap()
    private var savedDevice: Map<String, Any?> = emptyMap()

    /**
     * A clean slate, and the phone's own settings handed back afterwards.
     *
     * This runs against the real preference stores, so simply clearing them
     * took the location off whatever device the suite was run on - silently,
     * because the app stayed installed and the battery exemption survived. An
     * overnight run then sat at NoLocation until morning and tested nothing,
     * which is the same expensive failure the README's uninstall warning exists
     * to prevent, only harder to notice.
     */
    @Before
    fun emptyBothStores() {
        savedCredential = credentialPreferences(context).all.toMap()
        savedDevice = devicePreferences(context).all.toMap()
        credentialPreferences(context).edit().clear().commit()
        devicePreferences(context).edit().clear().commit()
    }

    @After
    fun putBothStoresBack() {
        restore(credentialPreferences(context), savedCredential)
        restore(devicePreferences(context), savedDevice)
    }

    private fun restore(preferences: SharedPreferences, saved: Map<String, Any?>) {
        preferences.edit().clear().apply {
            for ((key, value) in saved) {
                when (value) {
                    is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value)
                    is Long -> putLong(key, value)
                    is Float -> putFloat(key, value)
                    is String -> putString(key, value)
                    // The only set the app stores is the announced-events
                    // record, and SharedPreferences only ever holds strings.
                    is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
                }
            }
        }.commit()
    }

    @Test
    fun credentialAndDeviceStoresAreDistinct() {
        credentialPreferences(context).edit().putString("marker", "credential").commit()
        devicePreferences(context).edit().putString("marker", "device").commit()

        assertEquals("credential", credentialPreferences(context).getString("marker", null))
        assertEquals("device", devicePreferences(context).getString("marker", null))
    }

    @Test
    fun writingTheMirrorDoesNotDisturbThePreciseLocation() {
        val settings = UserSettings(
            latitude = 55.95,
            longitude = -3.19,
            alertsBeforeUnlock = true,
        )

        BootAware.saveSettings(context, settings)

        // What the user sees comes back exactly as typed.
        val shown = PreferencesSettingsStore(credentialPreferences(context)).read()
        assertEquals(55.95, shown.latitude!!, 0.0)
        assertEquals(-3.19, shown.longitude!!, 0.0)

        // What survives a reboot is only the whole degree - a real longitude,
        // not the grid's own 0-359 column, so anything geographic that reads it
        // gets an answer it can use.
        val mirrored = PreferencesSettingsStore(devicePreferences(context)).read()
        assertEquals(56.0, mirrored.latitude!!, 0.0)
        assertEquals(-3.0, mirrored.longitude!!, 0.0)
        assertNotEquals(shown.longitude, mirrored.longitude, 0.0)
        // And it still lands on the cell the precise position does, so a poll
        // before unlock reads the same part of the grid as one after it.
        assertEquals(settings.cell, mirrored.cell)
    }

    @Test
    fun turningTheOptionOffDeletesTheMirroredLocation() {
        BootAware.saveSettings(
            context,
            UserSettings(latitude = 55.95, longitude = -3.19, alertsBeforeUnlock = true),
        )

        BootAware.saveSettings(
            context,
            UserSettings(latitude = 55.95, longitude = -3.19, alertsBeforeUnlock = false),
        )

        val mirrored = PreferencesSettingsStore(devicePreferences(context)).read()
        assertNull("the coarse location outlived the opt-out", mirrored.latitude)
        assertEquals(false, mirrored.alertsBeforeUnlock)
        // The precise copy is untouched by any of it.
        assertEquals(
            55.95,
            PreferencesSettingsStore(credentialPreferences(context)).read().latitude!!,
            0.0,
        )
    }

    private fun held() = HeldOutlook("Dark from 18:45, with nothing special on.", 1L, 2L, "56,357", 1L)

    /**
     * The held outlook names the observer's grid cell, so it may sit in
     * device-encrypted storage only while before-unlock alerting is on, like
     * the mirror that carries the same cell.
     */
    @Test
    fun theHeldOutlookFollowsTheOption() {
        BootAware.saveSettings(
            context,
            UserSettings(latitude = 55.95, longitude = -3.19, alertsBeforeUnlock = false),
        )
        BootAware.outlookStore(context).write(held())

        assertNull(
            "the grid cell was left where a locked phone can read it",
            PreferencesOutlookStore(devicePreferences(context)).read(),
        )
        assertEquals(held(), PreferencesOutlookStore(credentialPreferences(context)).read())

        BootAware.saveSettings(
            context,
            UserSettings(latitude = 55.95, longitude = -3.19, alertsBeforeUnlock = true),
        )
        BootAware.outlookStore(context).write(held())

        assertEquals(held(), PreferencesOutlookStore(devicePreferences(context)).read())
        assertEquals(held(), BootAware.outlookStore(context).read())
    }

    /** Opting out takes the device-encrypted copy away with the mirror. */
    @Test
    fun turningTheOptionOffTakesTheHeldOutlookWithIt() {
        BootAware.saveSettings(
            context,
            UserSettings(latitude = 55.95, longitude = -3.19, alertsBeforeUnlock = true),
        )
        BootAware.outlookStore(context).write(held())
        assertNotNull(PreferencesOutlookStore(devicePreferences(context)).read())

        BootAware.saveSettings(
            context,
            UserSettings(latitude = 55.95, longitude = -3.19, alertsBeforeUnlock = false),
        )

        assertNull(
            "the grid cell outlived the opt-out",
            PreferencesOutlookStore(devicePreferences(context)).read(),
        )
    }

    /** A reading at the precise position, as a precise poll would have cached. */
    private fun reading() = CachedCloud(
        cover = CloudCover(total = 10, low = 0, mid = 0, high = 10),
        latitude = 55.95,
        longitude = -3.19,
        fetchedAt = System.currentTimeMillis(),
    )

    /**
     * Turning the precision back off has to take the cloud reading with it.
     *
     * While it was on, the poll read a position to two decimal places and the
     * forecast request carried it, so the cached reading in device-encrypted
     * storage records where the user was to about a kilometre. Reducing the
     * mirror back to a whole degree while leaving that behind would keep the
     * finer position exactly where the user just said they did not want one -
     * the same reasoning that clears it when before-unlock alerting is turned
     * off altogether.
     */
    @Test
    fun turningOffPrecisionAlsoDropsTheReadingTakenAtIt() {
        val precise = UserSettings(
            latitude = 55.95,
            longitude = -3.19,
            alertsBeforeUnlock = true,
            preciseLocationBeforeUnlock = true,
        )
        BootAware.saveSettings(context, precise)
        val deviceCache = FileWeatherCache(
            File(BootAware.deviceContext(context).filesDir, BootAware.CACHE_DIRECTORY),
        )
        deviceCache.write(reading())
        assertNotNull(deviceCache.read())

        BootAware.saveSettings(context, precise.copy(preciseLocationBeforeUnlock = false))

        assertNull("the finer reading outlived the precision", deviceCache.read())
        val mirrored = PreferencesSettingsStore(devicePreferences(context)).read()
        assertEquals(56.0, mirrored.latitude!!, 0.0)
    }

    /** Leaving it on must not throw the reading away on every save. */
    @Test
    fun keepsTheReadingWhilePrecisionStaysOn() {
        val precise = UserSettings(
            latitude = 55.95,
            longitude = -3.19,
            alertsBeforeUnlock = true,
            preciseLocationBeforeUnlock = true,
        )
        BootAware.saveSettings(context, precise)
        val deviceCache = FileWeatherCache(
            File(BootAware.deviceContext(context).filesDir, BootAware.CACHE_DIRECTORY),
        )
        deviceCache.write(reading())

        BootAware.saveSettings(context, precise.copy(threshold = 45))

        assertNotNull(deviceCache.read())
    }

    @Test
    fun beforeUnlockFlagIsReadableFromTheDeviceStore() {
        BootAware.saveSettings(
            context,
            UserSettings(latitude = 55.95, longitude = -3.19, alertsBeforeUnlock = true),
        )

        assertEquals(true, BootAware.beforeUnlockEnabled(context))
    }

    @Test
    fun pollReadsTheMirrorWhenBeforeUnlockIsOn() {
        BootAware.saveSettings(
            context,
            UserSettings(latitude = 55.95, longitude = -3.19, alertsBeforeUnlock = true),
        )

        // The polling path must see the cell, which is what a locked wake has.
        val cell = BootAware.pollSettings(context).read().cell!!
        assertEquals(GridCell(56, 357), cell)
    }

    @Test
    fun pollReadsThePreciseStoreWhenBeforeUnlockIsOff() {
        BootAware.saveSettings(
            context,
            UserSettings(latitude = 55.95, longitude = -3.19, alertsBeforeUnlock = false),
        )

        assertEquals(55.95, BootAware.pollSettings(context).read().latitude!!, 0.0)
    }

    /** The caches are public data and live in device storage unconditionally. */
    @Test
    fun deviceStorageIsUsableForCaches() {
        val directory = java.io.File(BootAware.deviceContext(context).filesDir, "sky-test")
        val store = FileManifestStore(directory)

        store.write(CachedManifest("{}".toByteArray(), ByteArray(64)))

        assertEquals("{}", String(store.read()!!.body))
        directory.deleteRecursively()
    }

    /**
     * The cloud reading records where the user was, at the rounded position the
     * request carried - two decimal places, about a kilometre. That is far
     * finer than the whole degree the settings mirror is reduced to, and
     * device-encrypted storage is readable before anyone has unlocked the
     * phone, which is the situation the split exists for.
     *
     * So it follows the settings it derives from. With before-unlock alerting
     * off, polls read the precise position and the reading goes to
     * credential-encrypted storage. With it on, polls read the whole-degree
     * mirror, the request carries no more than that, and the reading may sit in
     * device-encrypted storage beside it.
     */
    @Test
    fun theCloudReadingFollowsThePrecisionItWasTakenAt() {
        val deviceRoot = BootAware.deviceContext(context).filesDir.absolutePath

        BootAware.saveSettings(
            context,
            UserSettings(latitude = 55.95, longitude = -3.19, alertsBeforeUnlock = false),
        )
        assertNotEquals(
            "a kilometre-precise reading was left where a locked phone can read it",
            deviceRoot,
            BootAware.weatherCacheContext(context).filesDir.absolutePath,
        )

        BootAware.saveSettings(
            context,
            UserSettings(latitude = 55.95, longitude = -3.19, alertsBeforeUnlock = true),
        )
        assertEquals(
            deviceRoot,
            BootAware.weatherCacheContext(context).filesDir.absolutePath,
        )
    }
    /**
     * Turning the option off takes the reading with it. It was taken at the
     * mirror's whole degree, so leaving it behind would keep a position in the
     * weaker store after the user opted out of having one there - which is the
     * same reason the settings mirror itself is cleared rather than left.
     */
    @Test
    fun optingOutOfBeforeUnlockTakesTheCloudReadingWithIt() {
        val deviceCache = java.io.File(
            BootAware.deviceContext(context).filesDir,
            BootAware.CACHE_DIRECTORY,
        )
        BootAware.saveSettings(
            context,
            UserSettings(latitude = 55.95, longitude = -3.19, alertsBeforeUnlock = true),
        )
        FileWeatherCache(deviceCache).write(
            CachedCloud(CloudCover(10, 0, 0, 10), latitude = 56.0, longitude = -3.0, fetchedAt = 1),
        )
        assertNotNull(FileWeatherCache(deviceCache).read())

        BootAware.saveSettings(
            context,
            UserSettings(latitude = 55.95, longitude = -3.19, alertsBeforeUnlock = false),
        )

        assertNull(
            "a position was left where a locked phone can read it",
            FileWeatherCache(deviceCache).read(),
        )
    }

    // --- the part of the alert state that is made from the position ---

    private val here = UserSettings(latitude = 55.95, longitude = -3.19)

    /** A pass announced and followed, an event announced and in the calendar, and a reading the widget shows. */
    private val told = AlertState(
        lastPollAt = 1_000L,
        lastProbability = 40,
        lastPassPeakAt = 2_000L,
        lastPassCatalogue = 25544,
        lastIssAlertAt = 1_500L,
        followingCatalogue = 25544,
        followingPeakAt = 2_000L,
        followingRisesAt = 1_800L,
        announcedEvents = setOf("SolarEclipse|1817197223000|Tonight"),
        syncedEvents = setOf("SolarEclipse|1817197223000|42"),
        pendingVerdict = """{"atMillis":1}""",
        nextPassCheckAt = 3_000L,
        passCheckFingerprint = "0f1e2d3c",
    )

    private val madeFromThePosition = setOf(
        "last_pass_peak_at", "last_pass_catalogue", "last_iss_alert_at",
        "following_catalogue", "following_peak_at", "following_rises_at",
        "announced_events", "synced_events", "pending_verdict",
        "next_pass_check_at", "next_pass_check_fingerprint",
    )

    private fun alertState() = sh.arek.gloaming.Graph.alertState(context)

    /**
     * With before-unlock alerting off, which is how the app arrives, nothing
     * made from the position is where a locked phone can read it: not which
     * satellite was announced and when it peaks here, not what has been
     * announced, not the bookmarks. Only the reading the widget shows.
     */
    @Test
    fun withTheOptionOffOnlyTheReadingIsReadableBeforeUnlock() {
        BootAware.saveSettings(context, here)

        alertState().update { told }

        assertEquals(emptySet<String>(), devicePreferences(context).all.keys intersect madeFromThePosition)
        assertEquals(madeFromThePosition, credentialPreferences(context).all.keys intersect madeFromThePosition)
        assertEquals(40, devicePreferences(context).getInt("last_probability", -1))
        assertEquals(told, alertState().read())
    }

    /**
     * Turning the option on brings what has been announced and synced with
     * it, or the app would say it all again and write the calendar twice.
     * What places the phone more closely than the whole degree now kept
     * there does not come: the pass and its instants, the verdict, the
     * bookmarks.
     */
    @Test
    fun turningTheOptionOnBringsWhatWasAnnouncedAndLeavesWhatPlacesThePhone() {
        BootAware.saveSettings(context, here)
        alertState().update { told }

        BootAware.saveSettings(context, here.copy(alertsBeforeUnlock = true))

        val device = devicePreferences(context).all.keys
        assertEquals(
            setOf("last_iss_alert_at", "announced_events", "synced_events"),
            device intersect madeFromThePosition,
        )
        assertEquals(emptySet<String>(), credentialPreferences(context).all.keys intersect madeFromThePosition)
        val read = alertState().read()
        assertEquals(told.announcedEvents, read.announcedEvents)
        assertEquals(told.syncedEvents, read.syncedEvents)
        assertNull(read.lastPassCatalogue)
        assertNull(read.pendingVerdict)
    }

    /** With the exact position chosen as well, all of it comes. */
    @Test
    fun turningTheOptionOnWithTheExactPositionBringsAllOfIt() {
        BootAware.saveSettings(context, here)
        alertState().update { told }

        BootAware.saveSettings(
            context,
            here.copy(alertsBeforeUnlock = true, preciseLocationBeforeUnlock = true),
        )

        assertEquals(told, alertState().read())
        assertEquals(madeFromThePosition, devicePreferences(context).all.keys intersect madeFromThePosition)
    }

    /** And turning it off takes all of it back out of the weaker store, whole. */
    @Test
    fun turningTheOptionOffTakesItAllBackBesideThePosition() {
        BootAware.saveSettings(
            context,
            here.copy(alertsBeforeUnlock = true, preciseLocationBeforeUnlock = true),
        )
        alertState().update { told }
        assertEquals(madeFromThePosition, devicePreferences(context).all.keys intersect madeFromThePosition)

        BootAware.saveSettings(context, here)

        assertEquals(emptySet<String>(), devicePreferences(context).all.keys intersect madeFromThePosition)
        assertEquals(told, alertState().read())
    }

    /** Choosing the whole degree after the exact position takes out what was made from the exact one. */
    @Test
    fun makingTheKeptPositionCoarserTakesOutWhatPlacesThePhone() {
        val exact = here.copy(alertsBeforeUnlock = true, preciseLocationBeforeUnlock = true)
        BootAware.saveSettings(context, exact)
        alertState().update { told }

        BootAware.saveSettings(context, exact.copy(preciseLocationBeforeUnlock = false))

        val read = alertState().read()
        assertNull(read.lastPassCatalogue)
        assertNull(read.followingCatalogue)
        assertNull(read.passCheckFingerprint)
        assertEquals(told.announcedEvents, read.announcedEvents)
    }

    /**
     * An earlier version kept all of it in the device-encrypted store. The
     * first time it is read after an update it is moved, and nothing that
     * was announced or synced is forgotten on the way.
     */
    @Test
    fun whatAnEarlierVersionKeptBeforeUnlockIsMovedBesideThePosition() {
        BootAware.saveSettings(context, here)
        PreferencesAlertStateStore(devicePreferences(context)).update { told }
        assertEquals(madeFromThePosition, devicePreferences(context).all.keys intersect madeFromThePosition)

        val read = alertState().read()

        assertEquals(told, read)
        assertEquals(emptySet<String>(), devicePreferences(context).all.keys intersect madeFromThePosition)
    }

    /**
     * A check takes seconds, and the switch can be thrown while one runs. It
     * worked its pass out at the exact position, and writes it after the
     * switch has cleared such things out of the weaker store; so whatever
     * runs a check clears out again when it ends.
     */
    @Test
    fun aCheckRunningWhenTheOptionIsSwitchedOnLeavesNothingMadeAtTheExactPosition() {
        BootAware.saveSettings(context, here)

        kotlinx.coroutines.runBlocking {
            BootAware.clearingAfterACoarsening(context) {
                BootAware.saveSettings(context, here.copy(alertsBeforeUnlock = true))
                alertState().update { told }
            }
        }

        assertEquals(
            setOf("last_iss_alert_at", "announced_events", "synced_events"),
            devicePreferences(context).all.keys intersect madeFromThePosition,
        )
    }

    /** With no switch thrown, a check's records are left as it wrote them. */
    @Test
    fun aCheckThatStraddledNothingKeepsWhatItWrote() {
        BootAware.saveSettings(context, here.copy(alertsBeforeUnlock = true))

        kotlinx.coroutines.runBlocking {
            BootAware.clearingAfterACoarsening(context) { alertState().update { told } }
        }

        assertEquals(told, alertState().read())
    }

    /**
     * Settings are saved from the screen and from the background location
     * refresh, on different threads. Each save reads how the option stood,
     * writes how it stands now and moves the records to match, and two at
     * once took those steps in each other's middles: the flag left on with
     * the records in the other store, where nothing brings them back, so
     * every notice was given again and the calendar written twice.
     */
    @Test
    fun twoSavesAtOnceLeaveTheRecordsWhereTheFlagSaysTheyAre() {
        BootAware.saveSettings(context, here)
        alertState().update { told.copy(lastPassCatalogue = null, pendingVerdict = null) }
        val exactOn = here.copy(alertsBeforeUnlock = true, preciseLocationBeforeUnlock = true)

        repeat(40) {
            // Released together, so that the two are as nearly at once as two
            // threads can be made to be.
            val together = java.util.concurrent.CyclicBarrier(2)
            val on = Thread { together.await(); BootAware.saveSettings(context, exactOn) }
            val off = Thread { together.await(); BootAware.saveSettings(context, here) }
            on.start(); off.start(); on.join(); off.join()

            val isOn = BootAware.beforeUnlockEnabled(context)
            val right = if (isOn) devicePreferences(context) else credentialPreferences(context)
            val wrong = if (isOn) credentialPreferences(context) else devicePreferences(context)
            assertTrue("round $it, option $isOn: the records are not where the flag says", "announced_events" in right.all.keys)
            assertEquals("round $it, option $isOn", emptySet<String>(), wrong.all.keys intersect madeFromThePosition)
        }
        assertEquals(told.announcedEvents, alertState().read().announcedEvents)
    }

    /**
     * The background location refresh saves a new position some seconds
     * after it read the settings. Saved as the copy it read with the
     * position changed, it put back whatever the screen had changed in
     * between - and turning before-unlock alerting off is one of those
     * things, so the option came back on behind a screen showing it off.
     */
    @Test
    fun aChangeMadeToTheSettingsIsMadeToThemAsTheyStandNotAsTheyWereRead() {
        BootAware.saveSettings(context, here.copy(alertsBeforeUnlock = true))
        // What the refresh would have been holding.
        val readEarlier = PreferencesSettingsStore(credentialPreferences(context)).read()
        assertEquals(true, readEarlier.alertsBeforeUnlock)
        // The screen, meanwhile.
        BootAware.saveSettings(context, here)

        val saved = BootAware.updateSettings(context) { it.copy(latitude = 57.15, longitude = -2.09) }

        assertEquals(true, saved)
        val stored = PreferencesSettingsStore(credentialPreferences(context)).read()
        assertEquals(57.15, stored.latitude!!, 0.0)
        assertEquals("the option came back on", false, stored.alertsBeforeUnlock)
        assertEquals(false, BootAware.beforeUnlockEnabled(context))
    }

    /** And a change that turns out not to apply is not made at all. */
    @Test
    fun aChangeThatDeclinesLeavesTheSettingsAlone() {
        BootAware.saveSettings(context, here)

        val saved = BootAware.updateSettings(context) { null }

        assertEquals(false, saved)
        assertEquals(55.95, PreferencesSettingsStore(credentialPreferences(context)).read().latitude!!, 0.0)
    }
}
