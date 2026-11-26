package sh.arek.gloaming.work

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * What the live trackers run their work in.
 *
 * [PassService] and [EclipseService] each launch one coroutine that re-derives
 * a pass or an eclipse and then calls the propagator or the ephemeris once a
 * second until it is over. That arithmetic can throw - elements that decay
 * part way through a pass, an ephemeris asked about an instant it will not
 * answer - and a coroutine with nothing to catch it hands the failure to the
 * thread's uncaught exception handler, which on Android ends the process: the
 * app taken down, with whatever poll was in flight, over a countdown that
 * could not be drawn.
 *
 * The same answer `Graph` gives the scope the screen's results are worked out
 * in, and for the same reason. Here rather than there because a tracker has
 * something to do about it beyond a line in the log.
 */
internal object LiveFollow {

    /**
     * A scope whose work cannot take the process down.
     *
     * @param onFailure handed whatever the work threw, on the thread it threw
     *   on. A tracker's answer is to say so in the journal and stop itself,
     *   since there is nothing left for it to follow. A cancellation is not a
     *   failure and never arrives here.
     */
    fun scope(onFailure: (Throwable) -> Unit): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, failure -> onFailure(failure) },
    )
}
