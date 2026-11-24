package sh.arek.gloaming.domain

import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.data.CalendarSync
import sh.arek.gloaming.data.FindAim
import sh.arek.gloaming.data.LocationCadence
import sh.arek.gloaming.data.LocationMode
import sh.arek.gloaming.data.QuietHours
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.data.WatchDuration

/**
 * What a bookmark is good for: exactly the settings its poller reads.
 *
 * A setting the poller reads and the fingerprint leaves out is a setting whose
 * change the poller sleeps through, which is the defect the fingerprint exists
 * to end. So every field of [UserSettings] is named here, changed on its own,
 * and declared read or not read by each poller - and a field added to the
 * settings that this file has not been told about fails the last test, so the
 * question is asked of whoever adds it.
 */
class BookmarkFingerprintTest {

    private val base = UserSettings(latitude = 55.95, longitude = -3.19)
    private val salt = "0123456789abcdef0123456789abcdef"

    /** Every field of the settings, each moved off the value [base] has. */
    private val changes = mapOf<String, (UserSettings) -> UserSettings>(
        "latitude" to { it.copy(latitude = 57.48) },
        "longitude" to { it.copy(longitude = -4.22) },
        "threshold" to { it.copy(threshold = it.threshold + 10) },
        "alertsEnabled" to { it.copy(alertsEnabled = !it.alertsEnabled) },
        "pollIntervalMinutes" to { it.copy(pollIntervalMinutes = it.pollIntervalMinutes + 5) },
        "alertsBeforeUnlock" to { it.copy(alertsBeforeUnlock = !it.alertsBeforeUnlock) },
        "cloudTolerance" to { it.copy(cloudTolerance = it.cloudTolerance + 10) },
        "cloudGateEnabled" to { it.copy(cloudGateEnabled = !it.cloudGateEnabled) },
        "quietHours" to { it.copy(quietHours = QuietHours(23 * 60, 7 * 60)) },
        "quietHoursOverride" to { it.copy(quietHoursOverride = !it.quietHoursOverride) },
        "nightVision" to { it.copy(nightVision = !it.nightVision) },
        "passAlertsEnabled" to { it.copy(passAlertsEnabled = !it.passAlertsEnabled) },
        "auroraAlertIntervalMinutes" to {
            it.copy(auroraAlertIntervalMinutes = it.auroraAlertIntervalMinutes + 60)
        },
        "issPassAlertIntervalMinutes" to {
            it.copy(issPassAlertIntervalMinutes = it.issPassAlertIntervalMinutes + 60)
        },
        "brightPassAlertIntervalMinutes" to {
            it.copy(brightPassAlertIntervalMinutes = it.brightPassAlertIntervalMinutes + 60)
        },
        "trainPassAlertIntervalMinutes" to {
            it.copy(trainPassAlertIntervalMinutes = it.trainPassAlertIntervalMinutes + 60)
        },
        "followStationPassesAutomatically" to {
            it.copy(followStationPassesAutomatically = !it.followStationPassesAutomatically)
        },
        "watchDuration" to { it.copy(watchDuration = WatchDuration.UntilLight) },
        "preciseLocationBeforeUnlock" to {
            it.copy(preciseLocationBeforeUnlock = !it.preciseLocationBeforeUnlock)
        },
        "passAlertLeadMinutes" to { it.copy(passAlertLeadMinutes = it.passAlertLeadMinutes + 15) },
        "minimumPassElevationDegrees" to {
            it.copy(minimumPassElevationDegrees = it.minimumPassElevationDegrees + 5)
        },
        "liveFollowLeadMinutes" to { it.copy(liveFollowLeadMinutes = it.liveFollowLeadMinutes + 5) },
        "liveFollowMaxMinutes" to { it.copy(liveFollowMaxMinutes = it.liveFollowMaxMinutes + 5) },
        "logRetentionDays" to { it.copy(logRetentionDays = it.logRetentionDays + 7) },
        "locationMode" to { it.copy(locationMode = LocationMode.Automatic) },
        "locationCadence" to { it.copy(locationCadence = LocationCadence.Every(12)) },
        "locationUpdatedAt" to { it.copy(locationUpdatedAt = 1_800_000_000_000L) },
        "backgroundLocationRevoked" to {
            it.copy(backgroundLocationRevoked = !it.backgroundLocationRevoked)
        },
        "hiddenEventKinds" to { it.copy(hiddenEventKinds = it.hiddenEventKinds + "Conjunction") },
        "notifyAboutEveryEvent" to { it.copy(notifyAboutEveryEvent = !it.notifyAboutEveryEvent) },
        "showEveryConstellation" to { it.copy(showEveryConstellation = !it.showEveryConstellation) },
        "starredEvents" to { it.copy(starredEvents = it.starredEvents + "SolarEclipse|1817197223000") },
        "eventAlertsEnabled" to { it.copy(eventAlertsEnabled = !it.eventAlertsEnabled) },
        "calendarSync" to { it.copy(calendarSync = CalendarSync.OwnCalendar) },
        "automaticSettings" to { it.copy(automaticSettings = !it.automaticSettings) },
        "eventHeadsUpDays" to { it.copy(eventHeadsUpDays = it.eventHeadsUpDays + 1) },
        "eventAlertLeadMinutes" to { it.copy(eventAlertLeadMinutes = it.eventAlertLeadMinutes + 60) },
        "eclipseFollowMaxMinutes" to {
            it.copy(eclipseFollowMaxMinutes = it.eclipseFollowMaxMinutes + 30)
        },
        "cometMagnitudeThreshold" to {
            it.copy(cometMagnitudeThreshold = it.cometMagnitudeThreshold + 1)
        },
        "minimumCometAltitudeDegrees" to {
            it.copy(minimumCometAltitudeDegrees = it.minimumCometAltitudeDegrees + 5)
        },
        "cometObservationStaleDays" to {
            it.copy(cometObservationStaleDays = it.cometObservationStaleDays + 1)
        },
        "cometMoonTolerance" to { it.copy(cometMoonTolerance = it.cometMoonTolerance + 10) },
        "setupDone" to { it.copy(setupDone = !it.setupDone) },
        "compassOfferedAt" to { it.copy(compassOfferedAt = 1_800_000_000_000L) },
        "compassCheckedAt" to { it.copy(compassCheckedAt = 1_800_100_000_000L) },
        "compassOffsetDegrees" to { it.copy(compassOffsetDegrees = -7.5) },
        "nightVisionWhenFinding" to { it.copy(nightVisionWhenFinding = !it.nightVisionWhenFinding) },
        "findAim" to { it.copy(findAim = FindAim.LookThrough) },
    )

    /** What `PassPoller` and `PassPlanner` read. */
    private val passesRead = setOf(
        "latitude",
        "longitude",
        "alertsEnabled",
        "passAlertsEnabled",
        "minimumPassElevationDegrees",
        "passAlertLeadMinutes",
        "issPassAlertIntervalMinutes",
        "brightPassAlertIntervalMinutes",
        "trainPassAlertIntervalMinutes",
        "quietHours",
        "cloudGateEnabled",
        "cloudTolerance",
        "followStationPassesAutomatically",
    )

    /** What `EventPoller`, `EventPlanner`, `Comets.byComet` and `CalendarSyncer` read. */
    private val eventsRead = setOf(
        "latitude",
        "longitude",
        "alertsEnabled",
        "eventAlertsEnabled",
        "hiddenEventKinds",
        "notifyAboutEveryEvent",
        "starredEvents",
        "eventHeadsUpDays",
        "eventAlertLeadMinutes",
        "quietHours",
        "cloudGateEnabled",
        "cloudTolerance",
        "cometMagnitudeThreshold",
        "minimumCometAltitudeDegrees",
        "cometObservationStaleDays",
        "cometMoonTolerance",
        "calendarSync",
    )

    @Test
    fun `a change to any setting the pass poller reads changes its fingerprint`() {
        for (name in passesRead) {
            assertNotEquals(
                name,
                BookmarkFingerprint.passes(base, salt),
                BookmarkFingerprint.passes(changes.getValue(name)(base), salt),
            )
        }
    }

    @Test
    fun `a change to any setting the calendar poller reads changes its fingerprint`() {
        for (name in eventsRead) {
            assertNotEquals(
                name,
                BookmarkFingerprint.events(base, salt),
                BookmarkFingerprint.events(changes.getValue(name)(base), salt),
            )
        }
    }

    /**
     * And nothing else does. The time of the last location refresh changes on
     * every refresh, and a bookmark thrown away each hour for that would be
     * twenty seconds of arithmetic an hour for the same answer.
     */
    @Test
    fun `a change to a setting a poller does not read leaves its fingerprint alone`() {
        for ((name, change) in changes) {
            if (name !in passesRead) {
                assertEquals(
                    name,
                    BookmarkFingerprint.passes(base, salt),
                    BookmarkFingerprint.passes(change(base), salt),
                )
            }
            if (name !in eventsRead) {
                assertEquals(
                    name,
                    BookmarkFingerprint.events(base, salt),
                    BookmarkFingerprint.events(change(base), salt),
                )
            }
        }
    }

    /**
     * The guard on the three above. A field added to the settings and not named
     * here would be in neither list, and nobody would have decided whether a
     * poller reads it.
     *
     * Java reflection, as `PreferenceStoresTest` uses for the same job: computed
     * properties have no backing field and so do not appear, which is right.
     */
    @Test
    fun `every field of the settings is named here`() {
        val fields = UserSettings::class.java.declaredFields
            .filterNot { it.isSynthetic || Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()

        assertEquals(fields, changes.keys)
    }

    /** The two pollers' bookmarks are separate things, even over equal settings. */
    @Test
    fun `the two pollers never share a fingerprint`() {
        assertNotEquals(BookmarkFingerprint.passes(base, salt), BookmarkFingerprint.events(base, salt))
    }

    /**
     * A detected position wanders by a few hundred metres between fixes, and
     * the passes over one end of a street are the passes over the other.
     */
    @Test
    fun `a position wandering inside a kilometre keeps the fingerprint`() {
        val wandered = base.copy(latitude = 55.9512, longitude = -3.1889)

        assertEquals(BookmarkFingerprint.passes(base, salt), BookmarkFingerprint.passes(wandered, salt))
        assertEquals(BookmarkFingerprint.events(base, salt), BookmarkFingerprint.events(wandered, salt))
    }

    /**
     * The fingerprint is kept in device-encrypted storage and the position is
     * not, so it must not be possible to work back from one to the other. It
     * is a fixed length of digest and nothing else, so no position is written
     * into it; and without the salt it cannot be recovered by trying every
     * place either, because the same position under another salt is a
     * different fingerprint.
     */
    @Test
    fun `the fingerprint is a keyed digest and nothing else`() {
        val fingerprint = BookmarkFingerprint.passes(base, salt)

        assertTrue(fingerprint, Regex("[0-9a-f]{32}").matches(fingerprint))
        assertNotEquals(fingerprint, BookmarkFingerprint.passes(base, "another salt"))
        assertNotEquals(fingerprint, BookmarkFingerprint.passes(base, ""))
    }
}
