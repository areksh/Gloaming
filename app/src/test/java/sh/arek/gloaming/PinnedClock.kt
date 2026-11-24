package sh.arek.gloaming

import java.util.Locale
import java.util.TimeZone
import org.junit.rules.ExternalResource

/**
 * The default time zone and locale, fixed for one test class and put back.
 *
 * For any test that reads a clock time or a date as text. The screens print
 * in the phone's own zone and locale, so what such a test sees depends on the
 * machine it runs on unless both are pinned - and this project's tests have
 * only ever run on one machine. Run anywhere else, five classes failed for the
 * zone and six for the locale, none of them over a defect in the app.
 *
 * Both are fixed as the rule is constructed, not in `before()`. JUnit builds
 * the test object first, field initialisers and all, and only then runs rules
 * and `@Before`; a fixture that formats a time in an initialiser was reading
 * the machine's zone however carefully `@Before` then pinned it. Declare this
 * first in the class, so it is the first initialiser to run:
 *
 * ```
 * @get:Rule val clock = PinnedClock("Europe/London")
 * ```
 *
 * A test that needs to move the zone part way through can set it directly;
 * `after()` restores what was there before the class was built either way.
 */
class PinnedClock(zone: String, locale: Locale = Locale.UK) : ExternalResource() {

    private val zoneBefore: TimeZone = TimeZone.getDefault()
    private val localeBefore: Locale = Locale.getDefault()

    init {
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        Locale.setDefault(locale)
    }

    override fun after() {
        TimeZone.setDefault(zoneBefore)
        Locale.setDefault(localeBefore)
    }
}
