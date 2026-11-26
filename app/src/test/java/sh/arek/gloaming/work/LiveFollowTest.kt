package sh.arek.gloaming.work

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What happens when a live tracker's own arithmetic throws.
 *
 * The pass and eclipse trackers each run a coroutine that re-derives a pass or
 * an eclipse and then ticks once a second, calling the propagator or the
 * ephemeris every time. Launched in a scope with nothing to catch a failure, a
 * throw from either went to the thread's uncaught exception handler - which on
 * Android ends the process, taking the poll schedule's next wake lock and
 * anything else in flight with it, to report a countdown that could not be
 * drawn.
 *
 * The thread's default handler stands in for that here: anything it is handed
 * is a crash.
 */
class LiveFollowTest {

    private val crashes = CopyOnWriteArrayList<Throwable>()
    private var before: Thread.UncaughtExceptionHandler? = null

    @Before
    fun catchCrashes() {
        before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, failure -> crashes += failure }
    }

    @After
    fun putTheHandlerBack() {
        Thread.setDefaultUncaughtExceptionHandler(before)
    }

    @Test
    fun `work that throws is handed to the tracker instead of ending the process`() {
        val failures = CopyOnWriteArrayList<Throwable>()
        val scope = LiveFollow.scope { failures += it }

        runBlocking {
            scope.launch { throw IllegalStateException("the propagator diverged") }.join()
        }

        assertTrue("reached the uncaught exception handler: $crashes", crashes.isEmpty())
        assertEquals(listOf("the propagator diverged"), failures.map { it.message })
    }

    /** Stopping a tracker cancels its work, which is not the work failing. */
    @Test
    fun `work that is cancelled is not reported as a failure`() {
        val failures = CopyOnWriteArrayList<Throwable>()
        val scope = LiveFollow.scope { failures += it }

        runBlocking {
            val work = scope.launch { delay(60_000) }
            work.cancelAndJoin()
            scope.launch { throw CancellationException("stopped") }.join()
        }

        assertTrue(failures.toString(), failures.isEmpty())
        assertTrue(crashes.toString(), crashes.isEmpty())
    }

    /** One failure does not poison the scope for whatever is started in it next. */
    @Test
    fun `the scope still runs work after some of it has thrown`() {
        val scope = LiveFollow.scope {}
        var ran = false

        runBlocking {
            scope.launch { throw IllegalStateException("once") }.join()
            scope.launch { ran = true }.join()
        }

        assertTrue(ran)
    }
}
