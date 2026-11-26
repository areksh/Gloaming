package sh.arek.gloaming

import java.io.IOException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * What a failure is allowed to look like once it reaches a human.
 *
 * These strings are not developer-only. The recorded reason is shown on the
 * Tonight screen as "Last check failed: ..." and written to the journal people
 * export and send in, so a failure that describes itself as `timeout`, or as a
 * bare hostname, costs somebody an evening of guessing.
 */
class FailuresTest {

    @Test
    fun `says what the exception says`() {
        val failure = IOException("GET https://example.test/status.json returned 503")

        assertEquals("GET https://example.test/status.json returned 503", failure.describe())
    }

    // Better than the empty string, which is what a bare `message` would give.
    @Test
    fun `falls back to the type when there is no message at all`() {
        assertEquals("IOException", IOException().describe())
    }

    /**
     * The case this exists for. A failure to resolve a name arrives as an
     * exception whose entire message is the hostname, so the message alone
     * reads as though the app is reporting a website rather than a fault.
     */
    @Test
    fun `names the type of a cause, which is where its meaning is`() {
        val failure = IOException(
            "GET https://example.test/status.json could not be sent",
            UnknownHostException("example.test"),
        )

        assertEquals(
            "GET https://example.test/status.json could not be sent: " +
                "UnknownHostException: example.test",
            failure.describe(),
        )
    }

    @Test
    fun `follows a chain of causes to the bottom`() {
        val failure = IOException(
            "the aurora grid could not be read",
            IllegalArgumentException("Aurora grid was truncated", IOException("unexpected end")),
        )

        assertEquals(
            "the aurora grid could not be read: " +
                "IllegalArgumentException: Aurora grid was truncated: IOException: unexpected end",
            failure.describe(),
        )
    }

    @Test
    fun `does not repeat a reason the wrapper has already stated`() {
        val failure = IOException(
            "could not sign in: the key expired",
            IllegalStateException("the key expired"),
        )

        assertEquals("could not sign in: the key expired", failure.describe())
    }

    /**
     * An exception chained to itself would otherwise walk forever, on a
     * background wake holding a wake lock.
     */
    @Test
    fun `stops rather than looping when the causes form a cycle`() {
        val outer = IOException("outer")
        val inner = IOException("inner", outer)
        outer.initCause(inner)

        val described = outer.describe()

        assertTrue(described.startsWith("outer"))
        assertTrue(described.length < 200)
    }

    // --- failures that are caught, and the one thing that is not a failure ---

    @Test
    fun `hands back what the work returned`() = runTest {
        assertEquals(Result.success(7), runCatchingUnlessCancelled { 7 })
    }

    @Test
    fun `catches a failure for the caller to deal with`() = runTest {
        val failure = IOException("offline")

        assertEquals(failure, runCatchingUnlessCancelled { throw failure }.exceptionOrNull())
    }

    /**
     * A cancellation arrives as an exception, and caught as one it became
     * whatever the work's fallback was: a cancelled forecast fetch read as
     * "cloud unknown", which notifies. It goes on up instead.
     */
    @Test
    fun `lets a cancellation through when the caller has been cancelled`() = runTest {
        var caught: Result<Unit>? = null
        var thrown: Throwable? = null

        val check = launch {
            try {
                caught = runCatchingUnlessCancelled { delay(10_000) }
            } catch (cancelled: CancellationException) {
                thrown = cancelled
                throw cancelled
            }
        }
        delay(1_000)
        check.cancelAndJoin()

        assertEquals(null, caught)
        assertTrue(thrown.toString(), thrown is CancellationException)
    }

    /**
     * But a cancellation exception is not always this coroutine being
     * cancelled. A child that was cancelled, or a library that throws one for
     * its own reasons, delivers the same exception to a caller that is still
     * running - and let through, it skipped the poller's own fallback and
     * retry and took the whole stage down with it.
     */
    @Test
    fun `catches a cancellation thrown at a caller that is still running`() = runTest {
        val stray = CancellationException("a child gave up")

        val result = runCatchingUnlessCancelled { throw stray }

        assertEquals(stray, result.exceptionOrNull())
    }
}
