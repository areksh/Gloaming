package sh.arek.gloaming.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import sh.arek.gloaming.domain.EventPlanner
import sh.arek.gloaming.domain.FindTarget
import sh.arek.gloaming.domain.SkyList
import sh.arek.gloaming.domain.TonightList
import sh.arek.gloaming.satellites.PassChannel
import sh.arek.gloaming.satellites.PassDescription
import sh.arek.gloaming.ui.theme.LocalPalette

/** The Sky tab's list, reached by tag from a test. */
const val SKY_LIST_TAG = "sky-list"

/** The folded row of passes that have already set. */
const val SKY_EARLIER_TAG = "sky-earlier"

/** The link from the short view to every pass tonight. */
const val SKY_ALL_PASSES_LINK_TAG = "sky-all-passes"

/** The all-passes page's list. */
const val SKY_PASSES_PAGE_TAG = "sky-passes-page"

/** The all-passes page's way back to the short view. */
const val SKY_PASSES_BACK_TAG = "sky-passes-back"

/** The chip that lists only the good passes on the all-passes page. */
const val SKY_GOOD_ONLY_TAG = "sky-good-only"

/** The short view's line for a night with passes left and none of them good. */
const val SKY_NO_GOOD_TAG = "sky-no-good"

/** A line Sky was opened with, such as a notification's pass having finished. */
const val SKY_NOTE_TAG = "sky-note"

/** One row on Sky, by what it is about. */
fun skyRowTag(subject: RowSubject): String = when (subject) {
    is RowSubject.Pass -> "sky-pass:${subject.pass.catalogue}:${subject.pass.risesAt}"
    is RowSubject.Planet -> "sky-planet:${subject.planet.body.name}"
    is RowSubject.Constellation -> "sky-pattern:${subject.seen.constellation.name}"
    is RowSubject.Event -> "sky-event:${EventPlanner.starKey(subject.event)}"
    RowSubject.Moon -> "sky-moon"
    RowSubject.Twilight -> "sky-twilight"
    RowSubject.Clear -> "sky-clear"
}

/** The chip that shows or hides one kind of pass. */
fun skyChannelTag(channel: PassChannel): String = "sky-channel:${channel.name}"

/** What a channel's chip says. */
private fun channelLabel(channel: PassChannel): String = when (channel) {
    PassChannel.Iss -> "Space station"
    PassChannel.Bright -> "Bright"
    PassChannel.Trains -> "Starlink trains"
}

/**
 * Everything up tonight: the complete list Tonight's highlights are picked
 * from, so nothing the app mentions is out of reach.
 *
 * Two views. The short one opens on the next [SkyList.SHORT_PASSES] good
 * passes, then a link to every pass tonight, then the planets, patterns, moon
 * and events: a busy night has a hundred passes or more, and listing them all
 * first buried everything else. The all-passes page behind the link is the
 * full list - the ones already gone folded into one row, the rest under the
 * hour they are highest in - with the kind chips and "Good passes only" over
 * it.
 *
 * Both are lazy lists for Ahead's reason, and more so: a night of three
 * hundred passes is three times the rows of a year of events. Every row on
 * either opens the same sheet Tonight's rows do, with Find it on anything
 * that can be pointed at.
 *
 * @param allPasses whether the all-passes page is showing; held by the
 *   caller, so choosing Sky on the bar and a notification's tap can close it.
 * @param onAllPassesChange asked to open the page (the link) or close it
 *   (its back arrow).
 * @param passesListState the page's own scroll, apart from [listState], so
 *   the short view keeps its place while the page is open.
 * @param openSubject a subject to open the sheet on, from a notification;
 *   [onSubjectShown] is called once it is open, so the caller can forget it.
 * @param note a line to say at the top, from a notification whose subject
 *   could not be shown.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SkyScreen(
    state: MainUiState,
    actions: UiActions,
    listState: LazyListState,
    onFindIt: (FindTarget) -> Unit,
    modifier: Modifier = Modifier,
    openSubject: RowSubject? = null,
    onSubjectShown: () -> Unit = {},
    note: String? = null,
    nowMillis: Long = System.currentTimeMillis(),
    allPasses: Boolean = false,
    onAllPassesChange: (Boolean) -> Unit = {},
    passesListState: LazyListState = rememberLazyListState(),
) {
    val palette = LocalPalette.current
    // The channels switched off, as names joined by commas so the choice
    // saves as plain text; and whether only good passes are listed.
    var hiddenText by rememberSaveable { mutableStateOf("") }
    val hidden = hiddenText.split(',').filter { it.isNotEmpty() }
    var goodOnly by rememberSaveable { mutableStateOf(false) }
    var showEarlier by rememberSaveable { mutableStateOf(false) }
    // By tag, so a sheet opened from the list survives a rotation; a subject
    // handed in is held as itself, since it may be a pass the list never had.
    var openedTag by rememberSaveable { mutableStateOf<String?>(null) }
    var handed by remember { mutableStateOf<RowSubject?>(null) }

    LaunchedEffect(openSubject) {
        if (openSubject != null) {
            handed = openSubject
            onSubjectShown()
        }
    }

    val list = state.tonight
    val channels = PassChannel.entries.filterNot { it.name in hidden }.toSet()
    val sky = remember(list, nowMillis / MINUTE_MILLIS, channels, goodOnly) {
        list?.let { SkyList.of(it, nowMillis, channels, goodOnly) }
    }
    val onPage = allPasses && state.settings.hasLocation && list != null && sky != null

    if (onPage) {
        AllPassesPage(
            list = list,
            sky = sky,
            state = state,
            listState = passesListState,
            channels = channels,
            onChannelToggle = { channel ->
                hiddenText = (if (channel.name in hidden) hidden - channel.name else hidden + channel.name)
                    .joinToString(",")
            },
            goodOnly = goodOnly,
            onGoodOnlyChange = { goodOnly = it },
            showEarlier = showEarlier,
            onShowEarlierChange = { showEarlier = it },
            onBack = { onAllPassesChange(false) },
            onOpen = { openedTag = it },
            modifier = modifier,
        )
    } else {
        LazyColumn(
            modifier = modifier.testTag(SKY_LIST_TAG),
            state = listState,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            note?.let { line ->
                item(key = "note") {
                    Text(line, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag(SKY_NOTE_TAG))
                }
            }

            if (!state.settings.hasLocation) {
                item(key = "no-location") {
                    Text(
                        "Set where you are in Settings first, so Gloaming knows what is in your sky.",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                return@LazyColumn
            }
            if (list == null || sky == null) {
                item(key = "working") {
                    Text(WORKING_OUT_TONIGHT, style = MaterialTheme.typography.bodyLarge, color = palette.muted)
                }
                return@LazyColumn
            }

            heading("passes", "Passes")
            rows(sky.goodAhead.map { RowSubject.Pass(it) }) { openedTag = it }
            val why = emptyNightNote(list, state)
            when {
                why != null -> item(key = "passes-note") {
                    Text(why, style = MaterialTheme.typography.bodyMedium, color = palette.muted)
                }
                sky.goodAhead.isEmpty() -> item(key = SKY_NO_GOOD_TAG) {
                    Text(
                        "No good passes left tonight",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.muted,
                        modifier = Modifier.testTag(SKY_NO_GOOD_TAG),
                    )
                }
            }
            item(key = SKY_ALL_PASSES_LINK_TAG) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { onAllPassesChange(true) }
                        .padding(vertical = 8.dp)
                        .testTag(SKY_ALL_PASSES_LINK_TAG),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "All passes tonight (${sky.passCount})",
                        style = MaterialTheme.typography.labelLarge,
                        color = palette.accent,
                    )
                    Icon(SkyIcons.chevron, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                }
            }

            if (sky.planets.isNotEmpty()) {
                heading("planets", "Planets")
                rows(sky.planets.map { RowSubject.Planet(it) }) { openedTag = it }
            }
            if (sky.seasonal.isNotEmpty()) {
                heading("patterns", "Constellations")
                rows(sky.seasonal.map { RowSubject.Constellation(it) }) { openedTag = it }
            }
            if (sky.alwaysUp.isNotEmpty()) {
                heading("always-up", "Up all night, every night")
                rows(sky.alwaysUp.map { RowSubject.Constellation(it) }) { openedTag = it }
            }
            val others = listOfNotNull(list.moon?.let { RowSubject.Moon }) + sky.events.map { RowSubject.Event(it) }
            if (others.isNotEmpty()) {
                heading("others", "Moon, events and comets")
                rows(others) { openedTag = it }
            }
        }
    }

    val shown = handed ?: openedTag?.let { tag ->
        sky?.let { subjectsOf(it, list).firstOrNull { s -> skyRowTag(s) == tag } }
    }
    shown?.let { subject ->
        val dismiss = {
            handed = null
            openedTag = null
        }
        val target = findTarget(subject)
        SubjectSheet(
            heading = heading(subject) ?: SheetHeading("", "", null),
            subject = subject,
            state = state,
            actions = actions,
            onDismiss = dismiss,
            findIt = target?.let {
                {
                    FindItButton {
                        dismiss()
                        onFindIt(it)
                    }
                }
            },
        )
    }
}

/**
 * Every pass tonight: a heading with a way back, the filters, then the ones
 * already gone folded into one row and the rest under the hour they are
 * highest in.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun AllPassesPage(
    list: TonightList,
    sky: SkyList,
    state: MainUiState,
    listState: LazyListState,
    channels: Set<PassChannel>,
    onChannelToggle: (PassChannel) -> Unit,
    goodOnly: Boolean,
    onGoodOnlyChange: (Boolean) -> Unit,
    showEarlier: Boolean,
    onShowEarlierChange: (Boolean) -> Unit,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalPalette.current
    val chipColors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = palette.accent,
        selectedLabelColor = palette.onAccent,
        labelColor = palette.text,
    )
    LazyColumn(
        modifier = modifier.testTag(SKY_PASSES_PAGE_TAG),
        state = listState,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "page-header") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.testTag(SKY_PASSES_BACK_TAG)) {
                    Icon(SkyIcons.back, contentDescription = "Back")
                }
                Text(
                    "All passes",
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.semantics { heading() },
                )
            }
        }
        item(key = "channels") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (channel in PassChannel.entries) {
                    FilterChip(
                        selected = channel in channels,
                        onClick = { onChannelToggle(channel) },
                        label = { Text(channelLabel(channel)) },
                        modifier = Modifier.testTag(skyChannelTag(channel)),
                        colors = chipColors,
                    )
                }
                FilterChip(
                    selected = goodOnly,
                    onClick = { onGoodOnlyChange(!goodOnly) },
                    label = { Text("Good passes only") },
                    modifier = Modifier.testTag(SKY_GOOD_ONLY_TAG),
                    colors = chipColors,
                )
            }
        }
        passesNote(list, sky, state)?.let { line ->
            item(key = "passes-note") { Text(line, style = MaterialTheme.typography.bodyMedium, color = palette.muted) }
        }
        if (sky.earlierPasses.isNotEmpty()) {
            item(key = SKY_EARLIER_TAG) {
                Text(
                    if (showEarlier) "Earlier tonight - hide" else "Earlier tonight (${sky.earlierPasses.size})",
                    style = MaterialTheme.typography.labelLarge,
                    color = palette.accent,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onShowEarlierChange(!showEarlier) }
                        .padding(vertical = 6.dp)
                        .testTag(SKY_EARLIER_TAG),
                )
            }
            if (showEarlier) rows(sky.earlierPasses.map { RowSubject.Pass(it) }, onOpen)
        }
        for ((hour, passes) in sky.passHours) {
            stickyHeader(key = "hour:$hour") {
                Text(
                    clock(hour),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(palette.ground)
                        .padding(vertical = 4.dp),
                )
            }
            rows(passes.map { RowSubject.Pass(it) }, onOpen)
        }
    }
}

/**
 * Every subject of the night, to find the open one again by its tag: every
 * pass, unfiltered, whichever view is showing. Not only the rows on view, or
 * a sheet would close by itself when its pass set and left the short view's
 * five, and come back unasked when the page that lists it was opened.
 */
private fun subjectsOf(sky: SkyList, list: TonightList?): List<RowSubject> =
    list?.passes.orEmpty().map { RowSubject.Pass(it) } +
        sky.planets.map { RowSubject.Planet(it) } +
        (sky.seasonal + sky.alwaysUp).map { RowSubject.Constellation(it) } +
        listOfNotNull(list?.moon?.let { RowSubject.Moon }) +
        sky.events.map { RowSubject.Event(it) }

/** Why the short view has no passes at all, where it is not just that none are good. */
private fun emptyNightNote(list: TonightList, state: MainUiState): String? = when {
    !list.elementsHeld -> describeMissingElements(state.alertState.lastPollAt != null, state.elementsFailure).text
    list.passes.isEmpty() -> "Nothing crossing tonight that clears the horizon in sunlight."
    else -> null
}

/** Why there are no passes under the chips, where there are none to show. */
private fun passesNote(list: TonightList, sky: SkyList, state: MainUiState): String? = when {
    sky.filteredOut -> "Every pass is hidden by the filters above"
    else -> emptyNightNote(list, state)
}

private fun LazyListScope.heading(key: String, text: String) {
    item(key = "heading:$key") {
        Text(
            text,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 8.dp).semantics { heading() },
        )
    }
}

private fun LazyListScope.rows(subjects: List<RowSubject>, onOpen: (String) -> Unit) {
    for (subject in subjects) {
        val tag = skyRowTag(subject)
        item(key = tag) { SkyRow(subject, onOpen = { onOpen(tag) }) }
    }
}

/**
 * One row: when, what, and the line under it, worded as the sheet heads it.
 * A pass in the earth's shadow at its highest says so, since that is what
 * decides whether it is worth looking up for - unless enough of it was lit
 * before that to make it a good pass, by the rule the outlook uses.
 */
@Composable
private fun SkyRow(subject: RowSubject, onOpen: () -> Unit) {
    val palette = LocalPalette.current
    val heading = heading(subject) ?: return
    val shadow = (subject as? RowSubject.Pass)?.pass?.let { !PassDescription.isLitEnough(it) } ?: false
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(vertical = 4.dp)
            .testTag(skyRowTag(subject)),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            "${heading.time}  ${heading.title}",
            style = MaterialTheme.typography.bodyLarge,
            color = if (shadow) palette.muted else palette.text,
        )
        val detail = listOfNotNull(heading.detail, if (shadow) "in shadow at its highest" else null)
        if (detail.isNotEmpty()) {
            Text(detail.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = palette.muted)
        }
    }
}

private const val MINUTE_MILLIS = 60_000L

/** Sky's own two strokes, drawn here as the bar's are, so no icon library is needed. */
private object SkyIcons {
    private fun icon(name: String, draw: PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = draw,
            )
        }.build()

    val back = icon("back") {
        moveTo(19f, 12f)
        horizontalLineTo(5f)
        moveTo(11f, 6f)
        lineTo(5f, 12f)
        lineTo(11f, 18f)
    }

    val chevron = icon("chevron") {
        moveTo(9f, 6f)
        lineTo(15f, 12f)
        lineTo(9f, 18f)
    }
}
