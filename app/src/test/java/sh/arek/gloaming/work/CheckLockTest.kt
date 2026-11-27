package sh.arek.gloaming.work

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The lock every check takes, when the wait for it runs out.
 *
 * The race this guards against - the lock acquired at the instant the wait's
 * timeout fires, so that the wait reports it was not had - needs the timeout
 * and the acquisition on two threads at once, and cannot be made to happen on
 * demand. What can be tested is the shape of it, from a lock that is acquired
 * and then does not return before the wait runs out; and that a lock that is
 * held is given back whatever the check does.
 */
class CheckLockTest {

    /** Takes the lock, and then does not come back until it is cancelled. */
    private class LateToReturn(private val real: Mutex = Mutex()) : Mutex by real {
        override suspend fun lock(owner: Any?) {
            real.lock(owner)
            awaitCancellation()
        }
    }

    /**
     * A lock acquired as the wait ran out used to be held for the life of the
     * process: the check was told it did not have it, so it never gave it
     * back, every later check waited out its whole budget and skipped
     * everything, and the live watch never polled again.
     */
    @Test
    fun `a lock taken as the wait runs out is held, and given back`() = runTest {
        val lock = CheckLock(LateToReturn())

        val held = lock.within(3_000L) { it }

        assertTrue("taken, but told it was not", held)
        assertEquals("never given back", 7, lock.ifFree { 7 })
    }

    /**
     * The same instant, reached another way: "Check now" cancelled - the
     * screen left, the phone turned - just as the lock is handed to it. The
     * wait then ends in the cancellation, not in an empty answer, and a lock
     * taken on the way out has to be given back all the same.
     */
    @Test
    fun `a lock taken as its caller is cancelled is given back`() = runTest {
        val mutex = LateToReturn()
        val lock = CheckLock(mutex)
        var ran = false

        val check = launch { lock.within(60_000L) { ran = true } }
        kotlinx.coroutines.yield()
        check.cancel()
        check.join()

        assertFalse("ran after it was cancelled", ran)
        assertFalse("kept the lock", mutex.isLocked)
    }

    /** One that really was not had is reported as not had, and nothing is given back that was not taken. */
    @Test
    fun `a lock another check holds throughout is reported as not held`() = runTest {
        val lock = CheckLock()
        val holding = launch { lock.taking { kotlinx.coroutines.delay(10_000) } }
        yield()

        val held = lock.within(3_000L) { it }
        val stillHeldByTheOther = lock.ifFree { 7 } == null
        holding.join()

        assertFalse(held)
        assertTrue("the other check's lock was given back for it", stillHeldByTheOther)
        assertEquals(7, lock.ifFree { 7 })
    }

    @Test
    fun `a lock that was had is given back after a throw and after a cancellation`() = runTest {
        val lock = CheckLock()

        runCatching { lock.within(3_000L) { throw java.io.IOException("offline") } }
        assertEquals("kept after a throw", 7, lock.ifFree { 7 })

        val cancelled = launch { lock.within(3_000L) { kotlinx.coroutines.delay(10_000) } }
        yield()
        cancelled.cancel()
        cancelled.join()
        assertEquals("kept after a cancellation", 7, lock.ifFree { 7 })
    }
}
