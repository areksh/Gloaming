package sh.arek.gloaming.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.arek.gloaming.data.AlertState
import sh.arek.gloaming.data.HeldOutlook
import sh.arek.gloaming.data.UserSettings
import sh.arek.gloaming.domain.Outlook

class WidgetContentTest {

    private val now = 1_800_000_000_000L
    private val minute = 60_000L
    private val located = UserSettings(latitude = 55.95, longitude = -3.19, threshold = 30)

    private fun content(
        settings: UserSettings = located,
        state: AlertState = AlertState(lastProbability = 42, lastPollAt = now - 10 * minute),
        held: HeldOutlook? = null,
    ) = WidgetContent.of(settings, state, held, now)

    private fun outlook(
        validUntil: Long = now + 4 * 60 * minute,
        writtenAt: Long = now - minute,
        place: String = "56,357",
        // The check the default state holds, so the sentence is current.
        pollAt: Long? = now - 10 * minute,
    ) = HeldOutlook("Clear from 22:00. Look for the ISS at 22:14.", writtenAt, validUntil, place, pollAt)

    private val sentence = "Clear from 22:00. Look for the ISS at 22:14."
    private val quiet = Outlook.Quiet(darkFrom = now, learn = null, conditional = false)

    private fun update(
        before: HeldOutlook? = null,
        outlook: Outlook? = quiet,
        words: String? = sentence,
        nightEnd: Long? = now + 4 * 60 * minute,
        settings: UserSettings = located,
        state: AlertState = AlertState(lastProbability = 12, lastPollAt = now - 10 * minute),
    ) = WidgetContent.update(before, outlook, words, nightEnd, settings, state, now)

    @Test
    fun `shows tonight's outlook while it is still tonight`() {
        val content = content(held = outlook())

        assertEquals("Clear from 22:00. Look for the ISS at 22:14.", content.detail)
        assertEquals("42%", content.headline)
    }

    @Test
    fun `falls back to the reading once the night is over`() {
        val content = content(held = outlook(validUntil = now))

        assertTrue(content.detail, content.detail.contains("10 minutes ago"))
    }

    @Test
    fun `does not show an outlook worked out for somewhere else`() {
        val content = content(held = outlook(place = "40,100"))

        assertTrue(content.detail, content.detail.contains("10 minutes ago"))
    }

    @Test
    fun `stops showing an outlook once it has aged`() {
        val fresh = content(held = outlook(writtenAt = now - WidgetContent.OUTLOOK_FRESH_MILLIS + 1))
        val aged = content(held = outlook(writtenAt = now - WidgetContent.OUTLOOK_FRESH_MILLIS))

        assertEquals("Clear from 22:00. Look for the ISS at 22:14.", fresh.detail)
        assertTrue(aged.detail, aged.detail.contains("10 minutes ago"))
    }

    /**
     * The sentence was decided from the reading of one check. Once a newer
     * check lands the figure above it moves on, and a sentence quoting the
     * old reading - "Aurora likely now: 62%" over "12%" - contradicts it.
     */
    @Test
    fun `stops showing the outlook once a newer check has landed`() {
        val content = content(
            state = AlertState(lastProbability = 12, lastPollAt = now - 10 * minute),
            held = outlook(pollAt = now - 40 * minute),
        )

        assertEquals("12%", content.headline)
        assertTrue(content.detail, content.detail.contains("10 minutes ago"))
    }

    @Test
    fun `does not show an outlook written before any check once one has landed`() {
        val content = content(held = outlook(pollAt = null))

        assertTrue(content.detail, content.detail.contains("10 minutes ago"))
    }

    @Test
    fun `shows an outlook written before any check while there still has been none`() {
        val content = content(state = AlertState(), held = outlook(pollAt = null))

        assertEquals("Clear from 22:00. Look for the ISS at 22:14.", content.detail)
    }

    // --- what the screen leaves for the widget ---

    @Test
    fun `leaves tonight's sentence with the check it was worked out against`() {
        assertEquals(
            HeldUpdate.Write(HeldOutlook(sentence, now, now + 4 * 60 * minute, "56,357", now - 10 * minute)),
            update(),
        )
    }

    /** A live aurora reading is the figure on the widget; a copy of it can only go stale. */
    @Test
    fun `never leaves a live aurora reading for the widget, and takes away what it left before`() {
        val aurora = Outlook.AuroraNow(62, null, conditional = false)

        assertEquals(HeldUpdate.Clear, update(before = outlook(), outlook = aurora, words = "Aurora now: 62% here."))
        assertEquals(HeldUpdate.Keep, update(before = null, outlook = aurora, words = "Aurora now: 62% here."))
    }

    @Test
    fun `does not rewrite the same sentence against the same check`() {
        val before = HeldOutlook(sentence, now - 5 * minute, now + 4 * 60 * minute, "56,357", now - 10 * minute)

        assertEquals(HeldUpdate.Keep, update(before = before))
    }

    @Test
    fun `rewrites the same sentence once a newer check has landed`() {
        val before = HeldOutlook(sentence, now - 45 * minute, now + 4 * 60 * minute, "56,357", now - 40 * minute)

        assertEquals(
            HeldUpdate.Write(HeldOutlook(sentence, now, now + 4 * 60 * minute, "56,357", now - 10 * minute)),
            update(before = before),
        )
    }

    @Test
    fun `leaves nothing where there is no sentence, night or place`() {
        assertEquals(HeldUpdate.Keep, update(words = null))
        assertEquals(HeldUpdate.Keep, update(nightEnd = null))
        assertEquals(HeldUpdate.Keep, update(settings = UserSettings()))
    }

    @Test
    fun `a failed check outranks the held outlook`() {
        val content = content(
            state = AlertState(lastProbability = 42, lastPollAt = now - 10 * minute, lastError = "offline"),
            held = outlook(),
        )

        assertEquals("Last check failed", content.detail)
    }

    @Test
    fun `keeps asking for a location whatever outlook is held`() {
        val content = content(settings = UserSettings(), held = outlook())

        assertEquals("Tap to set your location", content.detail)
    }

    @Test
    fun `shows the local probability and how old it is`() {
        val content = content()

        assertEquals("42%", content.headline)
        assertTrue(content.detail, content.detail.contains("10 minutes ago"))
    }

    @Test
    fun `asks for a location before it has one`() {
        val content = content(settings = UserSettings())

        assertEquals(WidgetContent.NO_READING, content.headline)
        assertEquals("Tap to set your location", content.detail)
    }

    @Test
    fun `says so before the first reading`() {
        val content = content(state = AlertState())

        assertEquals(WidgetContent.NO_READING, content.headline)
        assertEquals("Not checked yet", content.detail)
    }

    /**
     * The whole point of the widget is answering "is it worth checking?" at a
     * glance, so it has to say when a reading crosses the user's own bar rather
     * than leaving them to compare two numbers.
     */
    @Test
    fun `marks a reading that has crossed the user's threshold`() {
        assertTrue(content(state = AlertState(lastProbability = 60, lastPollAt = now)).worthLooking)
        assertTrue(content(state = AlertState(lastProbability = 30, lastPollAt = now)).worthLooking)
    }

    @Test
    fun `does not mark a reading below the threshold`() {
        assertTrue(!content(state = AlertState(lastProbability = 29, lastPollAt = now)).worthLooking)
    }

    @Test
    fun `does not mark a reading it does not have`() {
        assertTrue(!content(state = AlertState()).worthLooking)
    }

    /**
     * A stale reading must not be presented as current. A phone that has been
     * offline for a week showing "5%" is worse than one showing nothing, since
     * the reassurance is what stops the user looking out of the window.
     */
    @Test
    fun `does not present a stale reading as current`() {
        val week = 7 * 24 * 60 * minute
        val content = content(state = AlertState(lastProbability = 42, lastPollAt = now - week))

        assertEquals(WidgetContent.NO_READING, content.headline)
        assertTrue(content.detail, content.detail.contains("7 days ago"))
        assertTrue(!content.worthLooking)
    }

    /**
     * The poll can be a minute old while the reading it fell back on is a
     * day old: a phone that cannot reach the CDN goes on polling. The age is
     * the reading's.
     */
    @Test
    fun `goes by when the reading arrived, not when the last poll ran`() {
        val stale = AlertState(lastProbability = 42, lastPollAt = now - minute, lastReadingAt = now - 13 * 60 * minute)
        val held = AlertState(lastProbability = 42, lastPollAt = now - minute, lastReadingAt = now - 20 * minute)

        assertEquals(WidgetContent.NO_READING, content(state = stale).headline)
        assertTrue(content(state = held).detail, content(state = held).detail.contains("20 minutes ago"))
    }

    @Test
    fun `still shows a reading that is merely a few hours old`() {
        val state = AlertState(lastProbability = 42, lastPollAt = now - 3 * 60 * minute)

        assertEquals("42%", content(state = state).headline)
    }

    @Test
    fun `reports a failed check rather than hiding it`() {
        val state = AlertState(
            lastProbability = 42,
            lastPollAt = now - 5 * minute,
            lastError = "offline",
        )

        assertEquals("Last check failed", content(state = state).detail)
    }
}
