package sh.arek.gloaming.ui

import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import sh.arek.gloaming.astronomy.ConstellationTonight
import sh.arek.gloaming.astronomy.Constellations
import sh.arek.gloaming.astronomy.PlanetTonight
import sh.arek.gloaming.astronomy.SkyBody
import sh.arek.gloaming.data.AlertState
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.domain.FindTarget
import sh.arek.gloaming.domain.TonightList
import sh.arek.gloaming.satellites.PassChannel
import sh.arek.gloaming.satellites.SatellitePass

/**
 * The Sky tab: the next five good passes, every pattern, each with a sheet,
 * and every pass of the night on a page of its own.
 *
 * **These need the device unlocked**, for the reason recorded in [ScreensTest].
 */
class SkyScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private val minute = 60_000L
    private val now = 1_793_642_400_000L // 2026-11-02 18:00 UTC

    private fun pass(
        catalogue: Int,
        risesIn: Long,
        channel: PassChannel = PassChannel.Bright,
        elevation: Double = 40.0,
    ) = SatellitePass(
        catalogue = catalogue,
        name = "OBJECT $catalogue",
        channel = channel,
        risesAt = now + risesIn,
        riseAzimuth = 10.0,
        peaksAt = now + risesIn + 5 * minute,
        peakElevation = elevation,
        peakAzimuth = 280.0,
        setsAt = now + risesIn + 10 * minute,
        setAzimuth = 200.0,
        rangeAtPeakKm = 900.0,
        sunlitAtPeak = true,
        entersShadowAt = null,
        leavesShadowAt = null,
    )

    /** Twenty passes across three hours, three of them already gone, and three of them the station. */
    private val passes = (0 until 20).map { i ->
        pass(30000 + i, risesIn = (i - 2) * 9 * minute - 15 * minute, channel = if (i % 7 == 3) PassChannel.Iss else PassChannel.Bright)
    }
    private val gone = passes.filter { it.setsAt <= now }
    private val ahead = passes.filter { it.setsAt > now }.sortedBy { it.risesAt }

    private fun pattern(name: String, circumpolar: Boolean) = ConstellationTonight(
        Constellations.WATCHED.first { it.name == name }, 50.0, now + 4 * 60 * minute, 180.0, circumpolar, false,
    )
    private val orion = pattern("Orion", circumpolar = false)
    private val ursaMajor = pattern("Ursa Major", circumpolar = true)

    private fun nightOf(passes: List<SatellitePass>) = TonightList(
        darkFrom = now - 40 * minute,
        darkUntil = now + 12 * 60 * minute,
        passes = passes,
        bestPasses = emptyList(),
        events = emptyList(),
        comets = emptyList(),
        noctilucent = null,
        planets = listOf(PlanetTonight(SkyBody.Saturn, 39.0, now + 3 * 60 * minute, 180.0, 0.9, null, null)),
        everyConstellation = listOf(orion, ursaMajor),
    )
    private val night = nightOf(passes)

    private val found = mutableListOf<FindTarget>()

    private fun state(
        settings: UserSettings = UserSettings(latitude = 53.0, longitude = -3.0),
        tonight: TonightList = night,
    ) = MainUiState(
        settings = settings,
        alertState = AlertState(),
        latitudeInput = "53",
        longitudeInput = "-3",
        quietFromInput = "23:00",
        quietUntilInput = "07:00",
        batteryExempt = true,
        notificationsAllowed = true,
        nowMillis = now,
        tonight = tonight,
    )

    private val pageChanges = mutableListOf<Boolean>()

    /** The list being looked at: the short view's, or the all-passes page's. */
    private var listTag = SKY_LIST_TAG

    private fun show(tonight: TonightList = night, allPasses: Boolean = false) {
        listTag = if (allPasses) SKY_PASSES_PAGE_TAG else SKY_LIST_TAG
        compose.setContent {
            SkyScreen(
                state = state(tonight = tonight),
                actions = UiActions(),
                listState = rememberLazyListState(),
                onFindIt = { found += it },
                nowMillis = now,
                allPasses = allPasses,
                onAllPassesChange = { pageChanges += it },
            )
        }
    }

    /** The all-passes page, open. */
    private fun showPage(tonight: TonightList = night) = show(tonight, allPasses = true)

    private fun scrollTo(tag: String) {
        compose.onNodeWithTag(listTag).performScrollToNode(hasTestTag(tag))
    }

    private fun absent(tag: String) {
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size)
    }

    @Test
    fun theShortViewListsTheNextFiveGoodPasses() {
        show()

        for (pass in ahead.take(5)) {
            val tag = skyRowTag(RowSubject.Pass(pass))
            scrollTo(tag)
            compose.onNodeWithTag(tag).assertIsDisplayed()
        }
        absent(skyRowTag(RowSubject.Pass(ahead[5])))
    }

    @Test
    fun theLinkCountsEveryPassAndOpensThePage() {
        show()

        scrollTo(SKY_ALL_PASSES_LINK_TAG)
        compose.onNodeWithTag(SKY_ALL_PASSES_LINK_TAG).assertTextEquals("All passes tonight (20)")
        compose.onNodeWithTag(SKY_ALL_PASSES_LINK_TAG).performClick()

        assertEquals(listOf(true), pageChanges)
    }

    @Test
    fun noGoodPassesLeftSaysSoAndKeepsTheLink() {
        show(tonight = nightOf(passes.map { it.copy(peakElevation = 10.0) }))

        scrollTo(SKY_NO_GOOD_TAG)
        compose.onNodeWithTag(SKY_NO_GOOD_TAG).assertIsDisplayed()
        scrollTo(SKY_ALL_PASSES_LINK_TAG)
        compose.onNodeWithTag(SKY_ALL_PASSES_LINK_TAG).assertIsDisplayed()
    }

    @Test
    fun goodOnlyHidesAPoorPass() {
        val poor = pass(39999, risesIn = 30 * minute, elevation = 10.0)
        showPage(tonight = nightOf(passes + poor))
        val tag = skyRowTag(RowSubject.Pass(poor))

        scrollTo(tag)
        compose.onNodeWithTag(tag).assertIsDisplayed()

        scrollTo(SKY_GOOD_ONLY_TAG)
        compose.onNodeWithTag(SKY_GOOD_ONLY_TAG).performClick()
        absent(tag)
    }

    @Test
    fun thePageSurvivesRotation() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            var allPasses by rememberSaveable { mutableStateOf(false) }
            SkyScreen(
                state = state(),
                actions = UiActions(),
                listState = rememberLazyListState(),
                onFindIt = {},
                nowMillis = now,
                allPasses = allPasses,
                onAllPassesChange = { allPasses = it },
            )
        }
        compose.onNodeWithTag(SKY_LIST_TAG).performScrollToNode(hasTestTag(SKY_ALL_PASSES_LINK_TAG))
        compose.onNodeWithTag(SKY_ALL_PASSES_LINK_TAG).performClick()
        compose.onNodeWithTag(SKY_PASSES_PAGE_TAG).assertIsDisplayed()

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithTag(SKY_PASSES_PAGE_TAG).assertIsDisplayed()
    }

    @Test
    fun listsEveryPassStillToCome() {
        showPage()

        for (pass in passes - gone.toSet()) {
            val tag = skyRowTag(RowSubject.Pass(pass))
            scrollTo(tag)
            compose.onNodeWithTag(tag).assertIsDisplayed()
        }
    }

    @Test
    fun foldsThePassesAlreadySet() {
        showPage()
        val tag = skyRowTag(RowSubject.Pass(gone.first()))

        assertEquals(0, compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size)

        scrollTo(SKY_EARLIER_TAG)
        compose.onNodeWithTag(SKY_EARLIER_TAG).performClick()
        scrollTo(tag)
        compose.onNodeWithTag(tag).assertIsDisplayed()
    }

    @Test
    fun channelChipsHideAndShow() {
        showPage()
        val bright = passes.first { it.channel == PassChannel.Bright && it.setsAt > now }
        val tag = skyRowTag(RowSubject.Pass(bright))

        compose.onNodeWithTag(skyChannelTag(PassChannel.Bright)).performClick()
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size)

        compose.onNodeWithTag(skyChannelTag(PassChannel.Bright)).performClick()
        scrollTo(tag)
        compose.onNodeWithTag(tag).assertIsDisplayed()
    }

    @Test
    fun tappingAPassOpensItsSheetWithFindIt() {
        show()
        val pass = ahead.first()
        val tag = skyRowTag(RowSubject.Pass(pass))

        scrollTo(tag)
        compose.onNodeWithTag(tag).performClick()
        compose.onNodeWithTag(ROW_SHEET_TAG).assertIsDisplayed()
        compose.onNode(hasText("Highest at", substring = true)).assertIsDisplayed()
        compose.onNodeWithTag(FIND_IT_TAG).performClick()

        assertEquals(listOf<FindTarget>(FindTarget.Pass(pass.catalogue, pass.risesAt)), found)
    }

    /**
     * Someone watching a pass with its sheet open: the pass sets and leaves
     * the short view's five, and the sheet stays until they close it.
     */
    @Test
    fun aSheetStaysOpenWhenItsPassSets() {
        val pass = ahead.first()
        var clock by mutableStateOf(now)
        compose.setContent {
            SkyScreen(
                state = state(),
                actions = UiActions(),
                listState = rememberLazyListState(),
                onFindIt = {},
                nowMillis = clock,
            )
        }
        val tag = skyRowTag(RowSubject.Pass(pass))
        scrollTo(tag)
        compose.onNodeWithTag(tag).performClick()
        compose.onNodeWithTag(ROW_SHEET_TAG).assertIsDisplayed()

        clock = pass.setsAt + 2 * minute

        compose.waitForIdle()
        compose.onNodeWithTag(ROW_SHEET_TAG).assertIsDisplayed()
    }

    @Test
    fun anAlwaysUpPatternHasASheet() {
        show()
        val tag = skyRowTag(RowSubject.Constellation(ursaMajor))

        scrollTo(tag)
        compose.onNodeWithTag(tag).performClick()
        compose.onNode(hasText("Never sets from here.", substring = true)).assertIsDisplayed()
    }

    @Test
    fun aPatternSheetDrawsItsFigure() {
        show()
        val tag = skyRowTag(RowSubject.Constellation(ursaMajor))

        scrollTo(tag)
        compose.onNodeWithTag(tag).performClick()
        compose.onNodeWithTag(FIGURE_SKETCH_TAG).assertIsDisplayed()
        compose.onNode(hasText("As it stands at", substring = true)).assertIsDisplayed()
    }

    @Test
    fun aPatternSheetWithoutALocationLeavesTheFigureOut() {
        // Sky lists no patterns without a location, so the sheet is opened as a notification would.
        val subject = RowSubject.Constellation(ursaMajor)
        compose.setContent {
            SubjectSheet(heading(subject)!!, subject, state(UserSettings()), UiActions(), onDismiss = {})
        }

        compose.onNodeWithTag(FIGURE_SKETCH_TAG).assertDoesNotExist()
        compose.onNode(hasText("Never sets from here.", substring = true)).assertIsDisplayed()
    }
}
