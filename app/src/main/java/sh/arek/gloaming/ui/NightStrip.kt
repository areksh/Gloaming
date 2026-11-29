package sh.arek.gloaming.ui

import java.util.Calendar
import java.util.TimeZone
import sh.arek.gloaming.domain.startOfLocalHour
import sh.arek.gloaming.satellites.displayName

/**
 * The stretch of the night the strip draws: all of it, or the hours round now.
 *
 * [zoomed] only once the night is under way and the reader has not asked for
 * the whole of it.
 */
data class StripWindow(val fromMillis: Long, val untilMillis: Long, val zoomed: Boolean)

/** A whole hour on the strip's axis, and whether it is labelled. */
data class HourTick(val atMillis: Long, val hour: Int, val named: Boolean)

/** A picked pass or event, marked across the sky band at its moment. */
data class StripTick(val atMillis: Long, val label: String, val tag: PickTag)

/**
 * A tick's label to be placed: the tick's [x] on the strip, the label's
 * [width], and whether it is the go-out one, which is placed first.
 */
data class LabelSpan(val x: Float, val width: Float, val go: Boolean)

/**
 * The night as one horizontal strip, from sunset to sunrise: the sky, the
 * cloud, a bar for each body, and ticks for what was picked, the go-out one
 * named so. Pure and clock-free; the drawing is [NightStripView].
 *
 * Everything is in real milliseconds and only the labels read the wall clock,
 * so the night the clocks change is as long on the axis as it really is.
 */
object NightStrips {

    /** How far behind now the zoomed strip starts. */
    const val ZOOM_BEHIND_MILLIS: Long = 30 * 60 * 1000L

    /** How far ahead of now the zoomed strip runs. */
    const val ZOOM_AHEAD_MILLIS: Long = 150 * 60 * 1000L

    /** Below this width on the strip, in dp, the trip out is its tick alone; at or above it, a band too. */
    const val GO_BAND_MIN_DP: Float = 6f

    /** Cover at or above which a stretch of the night is called mostly cloudy. */
    private const val CLOUDY_PERCENT: Int = 50

    /**
     * The whole night, or - with [zoom] and the night under way - three hours
     * from half an hour before now. The three hours slide rather than run
     * past sunset or sunrise, and a night shorter than that is drawn whole.
     */
    fun window(timeline: Timeline, zoom: Boolean): StripWindow {
        val start = timeline.startMillis
        val end = timeline.endMillis
        val now = timeline.nowMillis
        if (!zoom || now == null) return StripWindow(start, end, zoomed = false)
        val span = minOf(ZOOM_BEHIND_MILLIS + ZOOM_AHEAD_MILLIS, end - start)
        val from = (now - ZOOM_BEHIND_MILLIS).coerceIn(start, end - span)
        return StripWindow(from, from + span, zoomed = true)
    }

    /**
     * Every whole hour after [fromMillis] up to [untilMillis], read off the
     * clock in [zone], every third named. Truncated in the zone, so a zone half
     * an hour off UTC has its ticks on its own hours, and stepped in real
     * hours, so the night the clocks go back has the hour of one o'clock twice.
     */
    fun hourTicks(fromMillis: Long, untilMillis: Long, zone: TimeZone): List<HourTick> {
        val ticks = mutableListOf<HourTick>()
        val clock = Calendar.getInstance(zone)
        var at = startOfLocalHour(fromMillis, zone) + TICK_STEP_MILLIS
        while (at <= untilMillis) {
            clock.timeInMillis = at
            val hour = clock.get(Calendar.HOUR_OF_DAY)
            ticks += HourTick(at, hour, named = hour % 3 == 0)
            at += TICK_STEP_MILLIS
        }
        return ticks
    }

    /**
     * The picked passes and events, in time order, the Go pick's labelled
     * "go out · ..." so the one mark says both what and when to be outside.
     * A picked planet has its bar instead.
     */
    fun ticks(timeline: Timeline): List<StripTick> =
        timeline.rows
            .filter { it.pick != null && (it.subject is RowSubject.Pass || it.subject is RowSubject.Event) }
            .sortedBy { it.atMillis }
            .map { row ->
                val tag = row.pick!!
                StripTick(row.atMillis, if (tag == PickTag.Go) "$GO_OUT · ${shortLabel(row)}" else shortLabel(row), tag)
            }

    /**
     * [ticks] with a bare "go out" tick at the start of [trip] where none of
     * them is the Go pick's - a go pick that is a planet has a bar but no
     * tick, and the trip out must still be marked.
     */
    fun withGoOut(ticks: List<StripTick>, trip: List<Long>): List<StripTick> {
        if (trip.isEmpty() || ticks.any { it.tag == PickTag.Go }) return ticks
        return (ticks + StripTick(trip.min(), GO_OUT, PickTag.Go)).sortedBy { it.atMillis }
    }

    /**
     * The ticks [window] shows: [ticks] and the trip both cut to the window
     * first, then [withGoOut], so a trip moment in view whose Go tick is out
     * of it still says go out, and a trip wholly out of view adds nothing.
     */
    fun stripTicks(timeline: Timeline, window: StripWindow): List<StripTick> {
        val inWindow = window.fromMillis..window.untilMillis
        return withGoOut(ticks(timeline).filter { it.atMillis in inWindow }, timeline.trip.filter { it in inWindow })
    }

    /**
     * Where each label's left edge goes, in [spans]' order, or null for one
     * with no room. The Go label is placed first, so it is the one that always
     * gets its place; the rest follow in order. Each tries the right of its
     * tick and then the left, and takes the first that is on the strip and
     * clear of every label already placed by at least [pad]. A Go label that
     * fits neither side - one wider than half the strip, near its middle -
     * sits centred on its tick, kept on the strip: it is the only "go out"
     * the strip has, so it never simply vanishes.
     */
    fun placeLabels(spans: List<LabelSpan>, stripWidth: Float, pad: Float): List<Float?> {
        val placed = arrayOfNulls<Float>(spans.size)
        val taken = mutableListOf<ClosedFloatingPointRange<Float>>()
        val order = spans.indices.sortedBy { if (spans[it].go) 0 else 1 }
        for (i in order) {
            val span = spans[i]
            val centred = (span.x - span.width / 2).coerceIn(0f, (stripWidth - span.width).coerceAtLeast(0f))
            val tries = listOf(span.x + pad, span.x - pad - span.width) + if (span.go) listOf(centred) else emptyList()
            val at = tries.firstOrNull { left ->
                val right = left + span.width
                left >= 0f && (right <= stripWidth || left == 0f && span.go) &&
                    taken.none { left < it.endInclusive + pad && right > it.start - pad }
            } ?: continue
            placed[i] = at
            taken += at..(at + span.width)
        }
        return placed.toList()
    }

    /**
     * Whether the forecast puts more cloud than [tolerance] over [atMillis],
     * so something up then is drawn as hidden. The comparison
     * [sh.arek.gloaming.domain.ClearSpell] makes: at the tolerance is clear.
     * No forecast for the moment is not a reason to hide anything.
     */
    fun hidden(cloud: List<CloudSpan>, atMillis: Long, tolerance: Int): Boolean {
        val span = cloud.firstOrNull { atMillis >= it.fromMillis && atMillis < it.untilMillis } ?: return false
        return span.cover > tolerance
    }

    /**
     * The strip in words, for a screen reader: the span of the night, when it
     * is mostly cloudy, who is up and when, and now.
     */
    fun summary(timeline: Timeline): String {
        val start = timeline.startMillis
        val end = timeline.endMillis

        fun span(from: Long, until: Long): String = when {
            from <= start && until >= end -> "all night"
            from <= start -> "until ${clock(until)}"
            until >= end -> "from ${clock(from)}"
            else -> "from ${clock(from)} to ${clock(until)}"
        }

        val sentences = mutableListOf("Tonight from sunset at ${clock(start)} to sunrise at ${clock(end)}.")

        val cloudy = mutableListOf<LongRange>()
        for (cloud in timeline.cloud.sortedBy { it.fromMillis }.filter { it.cover >= CLOUDY_PERCENT }) {
            val last = cloudy.lastOrNull()
            if (last != null && last.last >= cloud.fromMillis) {
                cloudy[cloudy.lastIndex] = last.first..maxOf(last.last, cloud.untilMillis)
            } else {
                cloudy += cloud.fromMillis..cloud.untilMillis
            }
        }
        if (cloudy.isNotEmpty()) {
            sentences += "Mostly cloudy " + cloudy.joinToString(", and ") { span(it.first, it.last) } + "."
        }

        timeline.chart?.let { chart -> UpCharts.summary(chart).takeIf { it.isNotEmpty() }?.let { sentences += it } }
        timeline.nowMillis?.let { sentences += "Now ${clock(it)}." }
        return sentences.joinToString(" ")
    }
}

/**
 * What a row is called where there is room for a word or two: a satellite's
 * name without its catalogue suffix ("ISS" for "ISS (ZARYA)"), anything else
 * its title up to the first comma ("Saturn" for "Saturn, 30 degrees high").
 */
internal fun shortLabel(row: TimelineRow): String = when (val subject = row.subject) {
    is RowSubject.Pass -> displayName(subject.pass.name.substringBefore(" ("))
    else -> row.title.substringBefore(",")
}

/** What the go-out mark says, alone or before the Go pick's name. */
private const val GO_OUT = "go out"

/** An hour of real time: the ticks step by this, so the night the clocks go back shows one o'clock twice. */
private const val TICK_STEP_MILLIS = 3_600_000L
