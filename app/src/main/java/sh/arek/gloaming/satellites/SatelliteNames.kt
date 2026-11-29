package sh.arek.gloaming.satellites

/** "R/B" as a whole token, with a directly following "(n)" when there is one. */
private val ROCKET_BODY = Regex("""(?<![A-Za-z0-9])R/B(?:\((\d+)\))?(?![A-Za-z0-9])""")

/**
 * A catalogue name as it should read on screen: "SL-16 R/B" becomes
 * "SL-16 rocket body", and "SL-12 R/B(2)" becomes "SL-12 rocket body (2)".
 *
 * For display only. Keys, tags, starring, deep links, `Excluded.subject`,
 * `Pick.subject` and the verdict record all go by the raw catalogue name, and
 * a name rewritten on one side of a comparison and not the other would never
 * match. Wrap a name here at the moment it becomes text, and nowhere earlier.
 */
fun displayName(name: String): String = ROCKET_BODY.replace(name) { match ->
    val n = match.groupValues[1]
    if (n.isEmpty()) "rocket body" else "rocket body ($n)"
}
