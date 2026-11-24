package sh.arek.gloaming.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Telling "Android asked and was told no" from "Android did not ask".
 *
 * After two refusals, or once notifications are switched off in the system's
 * own page for the app, Android answers a request at once with a refusal and
 * shows nothing. The button that made the request then does nothing at all,
 * and it is the only route the app offers back to being allowed.
 */
class NotificationAskTest {

    private fun open(
        granted: Boolean = false,
        rationaleBefore: Boolean = false,
        rationaleAfter: Boolean = false,
        elapsedMillis: Long = 40,
    ) = NotificationAsk.shouldOpenSettings(granted, rationaleBefore, rationaleAfter, elapsedMillis)

    @Test
    fun `a refusal that came back at once, with nothing to explain, was never shown`() {
        assertTrue(open())
    }

    @Test
    fun `a grant needs nothing more`() {
        assertFalse(open(granted = true))
    }

    /** The first refusal: Android showed its dialog, and now wants a reason given before the next. */
    @Test
    fun `a first refusal is an answer, not a dead end`() {
        assertFalse(open(rationaleAfter = true, elapsedMillis = 2_500))
    }

    /** The second refusal: shown, read and declined, which is the user's answer and stays one. */
    @Test
    fun `a second refusal that the user gave is left alone`() {
        assertFalse(open(rationaleBefore = true, rationaleAfter = false, elapsedMillis = 1_800))
    }

    /** A dialog dismissed without choosing reports like one never shown, except that it took time. */
    @Test
    fun `a dialog that was on screen for a while was shown`() {
        assertFalse(open(elapsedMillis = NotificationAsk.ANSWERED_WITHOUT_ASKING_MILLIS))
        assertTrue(open(elapsedMillis = NotificationAsk.ANSWERED_WITHOUT_ASKING_MILLIS - 1))
    }
}
