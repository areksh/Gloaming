package sh.arek.gloaming.work

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import sh.arek.gloaming.astronomy.SkyEvent
import sh.arek.gloaming.data.Answer
import sh.arek.gloaming.data.Conditions
import sh.arek.gloaming.domain.EventPlanner
import sh.arek.gloaming.domain.EventPollResult
import sh.arek.gloaming.domain.PassPlanner
import sh.arek.gloaming.domain.PassPollResult
import sh.arek.gloaming.satellites.SatellitePass

/**
 * What the journal is told about a pass or a calendar event, and nothing more.
 *
 * The journal is exported and sent to people, so it must never be able to say
 * where the observer stands. A pass printed whole did: its rise, peak and set
 * azimuths, its peak elevation and its range at a known instant, set against
 * the public orbital elements, work back to the observer's position. An event
 * printed whole carried its local contact times and how high it stood.
 *
 * So a pass is named by its catalogue number and name and an event by its kind
 * and title, and each is placed by its peak to the minute. That is enough to
 * match a journal line to a notification and too coarse to locate anyone.
 */
object JournalLines {

    fun passCheck(result: PassPollResult, wakeMinutes: Int): String =
        "pass check: ${describe(result.decision)} (next in ${wakeMinutes}m)${why(result.failure)}"

    fun calendarCheck(result: EventPollResult, wakeMinutes: Int): String =
        "calendar check: ${describe(result.decision)} (next in ${wakeMinutes}m)${why(result.failure)}"

    /** A pass, by what it is and roughly when, never by where it is in the sky. */
    fun pass(pass: SatellitePass): String = "${pass.catalogue} ${pass.name} peaking ${minute(pass.peaksAt)}"

    fun event(event: SkyEvent): String = "${event.kind} \"${event.title}\" at ${minute(event.at)}"

    /**
     * An instant to the minute, in UTC like the journal's own stamps.
     *
     * A new formatter each time, because SimpleDateFormat is not safe to share
     * between threads and the pollers run on several.
     */
    fun minute(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm'Z'", Locale.UK)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(millis))

    /**
     * A "was it worth it?" answer, with the sky it was about.
     *
     * Not how high the pass got. The verdict log keeps that for the
     * calibration, but in the journal it sits beside the pass check that named
     * the satellite and its peak, and a known satellite's peak elevation at a
     * known minute narrows the observer down to two small patches of ground.
     */
    fun verdict(answer: Answer, conditions: Conditions): String = buildString {
        append("${conditions.channel} ${answer.name}")
        conditions.probability?.let { append(" probability=$it") }
        conditions.threshold?.let { append(" threshold=$it") }
        conditions.source?.let { append(" source=$it") }
        conditions.kp?.let { append(" kp=$it") }
        conditions.bz?.let { append(" bz=$it") }
        conditions.cloudTotal?.let { append(" cloud=$it") }
        conditions.cloudLow?.let { append(" cloudLow=$it") }
        conditions.cloudMid?.let { append(" cloudMid=$it") }
        conditions.cloudHigh?.let { append(" cloudHigh=$it") }
        conditions.magnitude?.let { append(" magnitude=$it") }
        conditions.moonInterference?.let { append(" moon=$it") }
    }

    private fun why(failure: String?): String = failure?.let { " - $it" } ?: ""

    private fun describe(decision: PassPlanner.Decision): String = when (decision) {
        is PassPlanner.Decision.Announce -> "Announce ${pass(decision.pass)}"
        is PassPlanner.Decision.TooSoon -> "TooSoon ${pass(decision.pass)}"
        is PassPlanner.Decision.AlreadyTold -> "AlreadyTold ${pass(decision.pass)}"
        is PassPlanner.Decision.InQuietHours ->
            "InQuietHours ${pass(decision.pass)} until ${minute(decision.until)}"
        is PassPlanner.Decision.TooCloudy -> "TooCloudy ${pass(decision.pass)}"
        // When the channel is free again follows from when the last alert went
        // out, which followed from a pass's peak here.
        is PassPlanner.Decision.RateLimited -> "RateLimited until ${minute(decision.until)}"
        PassPlanner.Decision.Nothing -> "Nothing"
        PassPlanner.Decision.Resting -> "Resting"
    }

    private fun describe(decision: EventPlanner.Decision): String = when (decision) {
        is EventPlanner.Decision.Announce -> "Announce ${decision.phase} ${event(decision.event)}"
        is EventPlanner.Decision.TooSoon -> "TooSoon ${decision.phase} ${event(decision.event)}"
        is EventPlanner.Decision.AlreadyTold -> "AlreadyTold ${event(decision.event)}"
        is EventPlanner.Decision.InQuietHours ->
            "InQuietHours ${event(decision.event)} until ${minute(decision.until)}"
        is EventPlanner.Decision.TooCloudy -> "TooCloudy ${event(decision.event)}"
        EventPlanner.Decision.Nothing -> "Nothing"
        EventPlanner.Decision.Resting -> "Resting"
    }
}
