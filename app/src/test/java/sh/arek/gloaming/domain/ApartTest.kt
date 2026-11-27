package sh.arek.gloaming.domain

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wait is bounded and the fetch is not. With fetches that now end when
 * whatever waits on them is cancelled, that is only true while the fetch is
 * started apart from the waiting: run inside it, the end of the allowance
 * would end the fetch, and the late answer would never reach its cache.
 */
class ApartTest {

    @Test
    fun `a fetch that outlasts its allowance still finishes`() = runTest {
        var landed = false

        val answer = awaitApart(allowanceMillis = 2_000L) {
            delay(5_000L)
            landed = true
            "late"
        }

        assertNull(answer)
        assertEquals(2_000L, testScheduler.currentTime)
        advanceUntilIdle()
        assertTrue("the fetch was ended with the wait", landed)
    }

    @Test
    fun `a fetch inside its allowance is the answer`() = runTest {
        assertEquals("prompt", awaitApart(allowanceMillis = 2_000L) { delay(500L); "prompt" })
    }
}
