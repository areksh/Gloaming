package sh.arek.gloaming.work

import android.content.Context
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import sh.arek.gloaming.Graph
import sh.arek.gloaming.Notes
import sh.arek.gloaming.data.BootAware
import sh.arek.gloaming.domain.PollResult
import sh.arek.gloaming.runCatchingUnlessCancelled
import sh.arek.gloaming.widget.AuroraWidget

/**
 * What one full refresh found, and when the soonest of the three wants waking.
 *
 * The three pollers are deliberately separate things (ADR-0009) and this is not
 * an attempt to unify them. It is the one piece they genuinely share: a wake
 * runs all three, and the next alarm belongs to whichever asks first.
 */
data class RefreshOutcome(
    val aurora: PollResult?,
    /** Minutes until the pass planner wants waking, or null if it asked for nothing. */
    val passWakeMinutes: Int?,
    val eventWakeMinutes: Int?,
    /**
     * The stages that ran out of time, by the name the journal gives them:
     * cut off by their own budget, or never started because earlier ones had
     * spent it. Not failures, and kept apart from them - a check that timed
     * out has a wake of its own in the figures above, see [Refresh.wakeMinutes].
     */
    val timedOut: List<String> = emptyList(),
) {
    /**
     * The soonest of the three, in minutes.
     *
     * This is the arithmetic that was wrong. A scheduled wake took the soonest
     * of the three; "check now" took the aurora interval alone - so on a quiet
     * overcast night, where the aurora schedule is content to sleep for an
     * hour, pressing the button could push the next wake out past a pass alert
     * due in half an hour and deliver it after the pass. Having one function
     * both callers use is the point of it existing.
     *
     * @param fallbackMinutes used when the aurora poll did not get far enough
     *   to return a plan of its own.
     */
    fun nextWakeMinutes(fallbackMinutes: Int): Int = listOfNotNull(
        aurora?.next?.delayMinutes ?: fallbackMinutes,
        passWakeMinutes,
        eventWakeMinutes,
    ).min()
}

/** How one stage of a refresh ended. See [Refresh.stage]. */
sealed interface StageResult<out T> {
    /** It ran to its end and this is what it answered. */
    data class Done<T>(val value: T) : StageResult<T>

    /** Its budget ran out before it finished, and it was stopped. */
    data object TimedOut : StageResult<Nothing>

    /** There was no budget left to start it with. */
    data object Skipped : StageResult<Nothing>

    /** It threw. The pollers catch their own failures, so this is something else. */
    data class Failed(val error: Throwable) : StageResult<Nothing>
}

/**
 * Everything the app looks at, in one go.
 *
 * Shared by the scheduled wake and by the button, so that pressing "check now"
 * does exactly what the alarm would have done a few minutes later - which is
 * what somebody pressing it expects, and is also the only way the two paths
 * cannot drift apart again.
 *
 * Nothing here throws, with one exception. Each poller is guarded on its own,
 * because one of them failing must not cost the others their turn or the
 * schedule its next wake. The exception is being cancelled: a check whose
 * caller has gone - the screen rotated away under "check now" - stops where it
 * is and lets the cancellation through, rather than working on unasked and
 * writing each remaining stage into the journal as a failure.
 */
object Refresh {

    /**
     * What the whole refresh may spend, when it runs inside a broadcast.
     *
     * A `goAsync` broadcast is killed at sixty seconds, and the kill is not
     * graceful: the coroutine's `finally` never runs, so nothing is recorded
     * and - because the provisional alarm is still the one armed at the top of
     * PollReceiver - the next wake comes almost immediately and repeats the
     * same work. Measured on a Pixel 8a, that loop ran for hours at 95% CPU
     * and completed not one pass check in eighteen polls.
     *
     * The old arithmetic could not fit. The aurora poll alone was allowed
     * forty-five seconds and the two checks after it were allowed everything
     * they liked, which on a slow network came to seventy-plus.
     *
     * Forty-five seconds, against a sixty second limit, leaves room for the
     * process start that comes out of the same allowance - six seconds of it,
     * measured.
     */
    const val POLL_BUDGET_MILLIS: Long = 45_000L

    /**
     * What each stage may spend, and they are separate numbers on purpose.
     *
     * Splitting the budget rather than letting each stage take what is left
     * guarantees the later ones a turn. A slow aurora fetch must not be able to
     * spend the pass check's share: a stale aurora reading costs a few minutes
     * of latency on something that changes over hours, where a missed pass
     * check costs the whole pass.
     */
    /**
     * What these numbers do and do not bind, because the first guess at them
     * was wrong in a way only a measurement showed.
     *
     * A timeout cancels at suspension points, and only one of the two kinds
     * of work inside a stage has them.
     *
     * A fetch under way is cut off. `OkHttpFetcher` cancels its call when the
     * coroutine waiting on it is cancelled, so a stage's share ends the fetch
     * in flight as well as refusing the next one. It used to make a blocking
     * call nothing could interrupt, which ran on until the server answered or
     * the client's own twenty-second deadline passed: a fetch started with
     * seconds of a stage left could carry the poll past the broadcast's sixty,
     * 45 + 20 + 6 = 71. The fetches a check can do without - the forecast,
     * the comets, freshened elements - are waited for under allowances of
     * their own, apart from the check, so that a stage's end costs them the
     * wait and not the answer (see `awaitApart`).
     *
     * The astronomy is a tight loop with no suspension point at all, so a stage
     * that is computing cannot be interrupted and simply runs to the end of its
     * work. That is why the pass sweep and the calendar build carry deadlines
     * of their own, and stop [sh.arek.gloaming.domain.GateForecast.ALLOWANCE_MILLIS]
     * - two seconds - short of their stage's share: the cloud forecast is
     * asked for after them, only when they have found something to announce,
     * and it gets those two seconds inside the stage, by a clock of its own.
     * The comet document is fetched before the build, under a clock of its
     * own too ([sh.arek.gloaming.domain.EventPoller.COMET_ALLOWANCE_MILLIS]),
     * and the build's deadline is counted from after it. So the pass stage is
     * the sweep's fourteen seconds and the forecast's two, and the calendar
     * stage the comets' two, the build's fourteen and the forecast's two.
     *
     * Measured on a Pixel 8a, one complete poll: the pass check took 7.45s
     * against its twelve, and the calendar check took 11.64s against an earlier
     * budget of eight - over it, uncancelled, and completing anyway. The eight
     * was a guess, and an unenforceable guess reads in the source as a
     * guarantee. The build is given fourteen, and the comets and the forecast
     * two each.
     *
     * The aurora stage gave up five seconds to make room for that, eighteen
     * to thirteen, and two more for the comets' allowance, to eleven. It is
     * the status and the map, and once a day the manifest and its signature
     * before them, and its share is the most they may take together, a slow
     * one included; what they take on a cold radio has not been measured,
     * and "aurora poll timed out" in the journal on ordinary nights would
     * say eleven is too few. The forecast an aurora alert is gated on comes
     * after them and is waited for until the share is nearly over, or two
     * seconds if it already is. The
     * time went to the sweep, which is arithmetic that cannot be hurried and
     * on an idle phone needs over eleven seconds for the near hours alone,
     * and to the calendar stage, so that a slow comet fetch no longer comes
     * out of the build's time.
     *
     * Together: eleven, sixteen and eighteen are the forty-five of
     * [POLL_BUDGET_MILLIS], and with the six seconds of process start that is
     * fifty-one against the broadcast's sixty. The forecast cannot add to it
     * where a stage keeps to its share: its wait is inside the stage - the
     * two-second allowance for a pass or a calendar notice, and for an
     * aurora alert whatever [forecastShare] says the stage can spare. A check that had spent its share by the time it asked - the
     * arithmetic overrunning, or the aurora stage's fetches taking all
     * eleven seconds - still waits out the allowance before it decides, so
     * two seconds is the most a stage can run past its share on the
     * forecast's account.
     *
     * So the compute is bounded by the work rather than by these, at around
     * twenty seconds for both checks together. What keeps that from becoming
     * another overrun on slower hardware is not this: it is the provisional
     * wake in PollAlarm, which makes a killed poll cost one cycle instead of
     * looping.
     */
    const val AURORA_MILLIS: Long = 11_000L
    const val PASSES_MILLIS: Long = 16_000L
    const val EVENTS_MILLIS: Long = 18_000L

    /**
     * What a stage actually gets: its share, or whatever is left of the budget,
     * whichever is smaller, and never a negative number.
     *
     * Zero means the budget is gone and the stage is skipped rather than run.
     * `withTimeout(0)` would throw instantly and read in the log as a failure,
     * which is the wrong word for a turn that never came.
     */
    fun stageTimeout(remainingMillis: Long, preferredMillis: Long): Long =
        minOf(preferredMillis, remainingMillis).coerceAtLeast(0L)

    /**
     * How much of the aurora stage's share an alert's forecast may be waited
     * for in: the share, less whatever the pass and calendar stages would be
     * left short by.
     *
     * With the whole budget in hand that is the share. A check that began
     * late - it waited its turn behind another - has less than the three
     * shares left, the two later stages are cut to fit, and their arithmetic
     * runs to its own deadlines regardless: a ten-second wait for cloud would
     * then be time the sweep and the build overran by. So the wait gives way
     * first, down to the two seconds it has everywhere (which the poller
     * holds it to, whatever this says).
     */
    fun forecastShare(remainingMillis: Long, shareMillis: Long): Long =
        minOf(shareMillis, remainingMillis - PASSES_MILLIS - EVENTS_MILLIS).coerceAtLeast(0L)

    /**
     * The stage budgets apply to the button as much as to the alarm, and that
     * is a deliberate small loss: pressing "check now" on a slow network now
     * gives the aurora fetch eleven seconds where it used to give forty-five.
     * One set of numbers for both callers is what stops them drifting - the
     * same reason `everything` exists at all - and the constrained caller is
     * the one that has to set the bar.
     *
     * One check at a time, by [CheckLock.CHECKS]: a refresh waits for one
     * already running - "check now" behind the alarm's, or the other way
     * round - and the wait comes out of its budget, so that a poll in a
     * broadcast still ends inside the broadcast's sixty seconds. One that
     * waits out its whole budget runs no stage at all, by [withoutTurn]: each
     * is skipped, and asks for the retry wake. The check it waited on was
     * doing the same work.
     *
     * @param budgetMillis a backstop on the whole refresh, over and above the
     *   per-stage shares. It only bites when a stage overruns its own, or the
     *   wait for another check is long.
     */
    suspend fun everything(
        context: Context,
        tag: String,
        budgetMillis: Long = POLL_BUDGET_MILLIS,
    ): RefreshOutcome {
        val deadline = System.currentTimeMillis() + budgetMillis
        return CheckLock.CHECKS.within(budgetMillis) { held ->
            if (!held) {
                val application = context.applicationContext
                Notes.w(application, tag, "another check ran for the whole poll budget; every stage skipped")
                return@within withoutTurn(retryMinutes(application))
            }
            // Through BootAware, so that a switch to a coarser kept position
            // thrown while this ran does not leave what it worked out at the
            // finer one where a locked phone can read it.
            BootAware.clearingAfterACoarsening(context.applicationContext) {
                everythingBy(context, tag, deadline)
            }
        }
    }

    /**
     * What a refresh that never had its turn answers: every stage skipped,
     * and each asking for the retry wake, as a stage skipped for want of time
     * does.
     *
     * Answered at once, without the stages, rather than by going on to them
     * and leaving each to find no time left: the time left is read off the
     * wall clock, and a clock stepped back while the refresh waited would
     * have given them some, to run without the lock beside the check that
     * held it.
     */
    fun withoutTurn(retryMinutes: Int): RefreshOutcome = RefreshOutcome(
        aurora = null,
        passWakeMinutes = retryMinutes,
        eventWakeMinutes = retryMinutes,
        timedOut = listOf(AURORA_STAGE, PASS_STAGE, CALENDAR_STAGE),
    )

    /** What the journal calls each stage. */
    private const val AURORA_STAGE = "aurora poll"
    private const val PASS_STAGE = "pass check"
    private const val CALENDAR_STAGE = "calendar check"

    /**
     * What a check that ran out of time asks for: the wake a poll that never
     * finished falls back on, and for the same reason.
     */
    private fun retryMinutes(application: Context): Int = PollAlarm.provisionalMinutes(
        runCatching { BootAware.pollSettings(application).read().pollIntervalMinutes }
            .getOrDefault(0),
    )

    /** [everything], once it has its turn, with what is left until [deadline]. */
    private suspend fun everythingBy(context: Context, tag: String, deadline: Long): RefreshOutcome {
        val application = context.applicationContext
        val remaining = { deadline - System.currentTimeMillis() }
        val timedOut = mutableListOf<String>()

        /** Says in the journal how a stage that gave no answer ended, and keeps count. */
        fun <T> answerOf(name: String, result: StageResult<T>): T? = when (result) {
            is StageResult.Done -> result.value
            StageResult.TimedOut -> {
                Notes.w(application, tag, "$name timed out; nothing decided this wake")
                timedOut += name
                null
            }
            StageResult.Skipped -> {
                Notes.w(application, tag, "$name skipped: no time left in the poll budget")
                timedOut += name
                null
            }
            is StageResult.Failed -> {
                Notes.w(application, tag, "$name failed", result.error)
                null
            }
        }

        val retryMinutes = retryMinutes(application)

        val aurora = answerOf(
            AURORA_STAGE,
            remaining().let { left ->
                val share = stageTimeout(left, AURORA_MILLIS)
                // Told how long it has, so that an alert's forecast can be
                // waited for until then and not for a flat two seconds.
                val forForecast = forecastShare(left, share)
                stage(share) { Graph.poller(application).poll(forForecast) }
            },
        )

        if (aurora != null) {
            val unlocked = BootAware.isUnlocked(application)
            val storm = if (aurora.storm) ", storm" else ""
            Notes.i(
                application,
                tag,
                "poll outcome: ${aurora.outcome} (unlocked=$unlocked, " +
                    "next in ${aurora.next.delayMinutes}m: ${aurora.next.reason}$storm)",
            )
            // Only once unlocked: a foreground service cannot be started before
            // then, and the attempt would throw.
            //
            // Guarded, because being unlocked is not the only way it can throw -
            // a background start has its own restrictions and its own quota -
            // and this sits between the aurora poll and the two checks after
            // it. Unguarded, one refused service start took the pass and
            // calendar checks with it and left a journal reading "poll outcome"
            // and then nothing, which is the hardest shape there is to diagnose.
            // Live mode is a display; it does not get to cost an alert.
            if (unlocked) {
                runCatchingUnlessCancelled { StormService.apply(application, aurora.storm) }
                    .onFailure { Notes.w(application, tag, "could not apply live mode", it) }
            }
        }

        val passes = stage(stageTimeout(remaining(), PASSES_MILLIS)) {
            Graph.passPoller(application).poll()
        }
        answerOf(PASS_STAGE, passes)?.let {
            // The failure is said out loud rather than dropped. A sweep that
            // ran out of time used to look exactly like a quiet sky from the
            // journal, which is the one record kept for the morning after a
            // night that produced nothing.
            //
            // Through JournalLines, never the decision itself in a template:
            // a decision carries the pass, and a pass printed whole is where
            // it was in this observer's sky.
            Notes.i(application, tag, JournalLines.passCheck(it, minutesUntil(it.nextWakeAtMillis)))
        }
        val passWake = wakeMinutes(passes.map { minutesUntil(it.nextWakeAtMillis) }, retryMinutes)

        val events = stage(stageTimeout(remaining(), EVENTS_MILLIS)) {
            Graph.eventPoller(application).poll()
        }
        answerOf(CALENDAR_STAGE, events)?.let {
            Notes.i(application, tag, JournalLines.calendarCheck(it, minutesUntil(it.nextWakeAtMillis)))
        }
        val eventWake = wakeMinutes(events.map { minutesUntil(it.nextWakeAtMillis) }, retryMinutes)

        // Redrawn by the refresh rather than on a schedule of its own, so it is
        // exactly as fresh as the data behind it and costs no wakes.
        runCatchingUnlessCancelled { AuroraWidget.refresh(application) }

        return RefreshOutcome(aurora, passWake, eventWake, timedOut)
    }

    /**
     * Runs one stage under its budget and says how it ended.
     *
     * Four endings, kept apart because the journal and the schedule treat each
     * differently, and because two of them used to be reported as the others.
     *
     * A stage that is **cut off** by its budget has timed out: it was stopped,
     * it decided nothing, and that is not a failure of anything. A stage whose
     * work **finished** has an answer, even if the budget ran out while it was
     * computing - arithmetic cannot be interrupted, so it ran to its end, and
     * whatever it decided has already been acted on. `withTimeout` on its own
     * reports that second case as a timeout and throws the answer away.
     *
     * A cancellation from **outside** - the screen that asked for this check
     * has gone - is neither, and is not answered here at all: it goes on up,
     * and the stages after this one do not run. Caught here, as it was, it
     * was written to the journal as each of the three checks failing in turn.
     *
     * @param budgetMillis from [stageTimeout]; nothing left means the stage is
     *   not started.
     */
    suspend fun <T> stage(budgetMillis: Long, work: suspend () -> T): StageResult<T> {
        if (budgetMillis <= 0) return StageResult.Skipped

        var finished: StageResult<T>? = null
        try {
            withTimeoutOrNull(budgetMillis) { finished = StageResult.Done(work()) }
        } catch (cancelled: CancellationException) {
            // Either this coroutine has been cancelled, and says so here, or
            // the work raised a cancellation of its own with nobody cancelled -
            // which is the work failing, in an unusual way.
            coroutineContext.ensureActive()
            return StageResult.Failed(cancelled)
        } catch (failure: Throwable) {
            return StageResult.Failed(failure)
        }
        return finished ?: StageResult.TimedOut
    }

    /**
     * What a check contributes to the next wake, given how its stage ended.
     *
     * One that answered asks for what it worked out. One that ran out of time,
     * or never got a turn for want of it, has not learned that nothing is
     * coming - it has failed to find out - so it asks to be tried again at
     * [retryMinutes], the same provisional interval a poll that never finished
     * falls back on. Left asking for nothing, the next wake belonged to
     * whoever else spoke, which can be the aurora schedule sleeping through a
     * whole day. Its own bookmark is no obstacle: a check that was not Resting
     * had none in force, and one that was cut off wrote none.
     *
     * One that failed outright asks for the same, for the same reason: it has
     * not found out either. The pollers catch their own failures and come back
     * with a wake of their own, so this is the poller failing to be built, or
     * a cancellation thrown at a stage nobody cancelled - and asking for
     * nothing there left the next wake to the aurora schedule alone, which can
     * be a whole day.
     */
    fun wakeMinutes(result: StageResult<Int>, retryMinutes: Int): Int = when (result) {
        is StageResult.Done -> result.value
        StageResult.TimedOut, StageResult.Skipped, is StageResult.Failed -> retryMinutes
    }

    private fun <T, R> StageResult<T>.map(transform: (T) -> R): StageResult<R> = when (this) {
        is StageResult.Done -> StageResult.Done(transform(value))
        StageResult.TimedOut -> StageResult.TimedOut
        StageResult.Skipped -> StageResult.Skipped
        is StageResult.Failed -> this
    }

    /** At least a minute: an alarm asked for "now" would spin. */
    fun minutesUntil(millis: Long): Int {
        val delay = millis - System.currentTimeMillis()
        return (delay / 60_000L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }
}
