package sh.arek.gloaming.domain

/**
 * What to do when a request to post notifications comes back refused.
 *
 * Android stops asking: after two refusals, or once notifications are
 * switched off on the system's own page for the app, a request is answered at
 * once with a refusal and no dialog. Nothing in the answer says so. The only
 * signs are that it came back faster than anybody could have read a dialog,
 * and that Android wanted no rationale shown either before or after - it
 * wants one after a first refusal, and before a second.
 */
object NotificationAsk {

    /**
     * Whether the refusal was Android's own, with nothing shown, so that the
     * system's page for the app is the only place left to allow it.
     */
    fun shouldOpenSettings(
        granted: Boolean,
        rationaleBefore: Boolean,
        rationaleAfter: Boolean,
        elapsedMillis: Long,
    ): Boolean =
        !granted && !rationaleBefore && !rationaleAfter && elapsedMillis < ANSWERED_WITHOUT_ASKING_MILLIS

    /**
     * Quicker than a dialog can be drawn, read and dismissed. A refusal with
     * nothing shown takes a few tens of milliseconds; the fastest deliberate
     * tap takes several hundred.
     */
    const val ANSWERED_WITHOUT_ASKING_MILLIS: Long = 400
}
