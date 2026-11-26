package sh.arek.gloaming.ui

/** What the two position fields amount to when Save is pressed. */
sealed interface TypedPosition {

    /** A position that can be stored. */
    data class Valid(val latitude: Double, val longitude: Double) : TypedPosition

    /** Both fields empty: the position is being taken away, which is allowed. */
    data object None : TypedPosition

    /** Not a position. [why] is for the person who typed it, and names the field. */
    data class Refused(val why: String) : TypedPosition
}

/**
 * Reads the latitude and longitude as typed.
 *
 * The rule that matters is that anything short of two good numbers is
 * [TypedPosition.Refused], so the caller has nothing to store and the position
 * already held stays held. Each field used to be parsed alone and whatever
 * came back was saved, and for "55,95" - a decimal as most of Europe writes
 * one, and as a number pad in those locales types it - what came back was
 * nothing: Save on a correct position deleted it and said nothing.
 *
 * Forgiving about what a keyboard or a paste adds, since none of it is in
 * doubt: a comma for the decimal mark, a degree sign, a leading plus, the
 * typographic minus, digits from another script. Strict about everything
 * else, exponents and thousands separators included: a position guessed at is
 * worse than one asked for again.
 */
fun readTypedPosition(latitudeText: String, longitudeText: String): TypedPosition {
    if (latitudeText.isBlank() && longitudeText.isBlank()) return TypedPosition.None

    val latitude = readDegrees(latitudeText)?.takeIf { it in -90.0..90.0 }
        ?: return TypedPosition.Refused(
            "Latitude needs to be a number from -90 to 90, north positive. Nothing was saved.",
        )
    val longitude = readDegrees(longitudeText)?.takeIf { it in -180.0..180.0 }
        ?: return TypedPosition.Refused(
            "Longitude needs to be a number from -180 to 180, east positive. Nothing was saved.",
        )
    return TypedPosition.Valid(latitude, longitude)
}

/**
 * What a position field should hold once the stored value has gone from
 * [shown] to [stored] underneath it.
 *
 * A field still showing what it was given follows the store; one that has
 * been typed in is left alone. Without the first half a background refresh
 * that landed while the app was closed left the fields on the older position,
 * and Save then wrote it back.
 */
fun fieldFollowing(typed: String, shown: Double?, stored: Double?): String =
    if (typed == shown?.toString().orEmpty()) stored?.toString().orEmpty() else typed

/** One field as a number of degrees, or null when it is not plainly one. */
private fun readDegrees(text: String): Double? {
    val plain = buildString {
        for (character in text.trim().removeSuffix("°").trim()) {
            val digit = Character.digit(character, 10)
            append(
                when {
                    digit >= 0 -> '0' + digit
                    character == ',' || character == '٫' -> '.'
                    character == '−' -> '-'
                    else -> character
                },
            )
        }
    }
    // Shaped like a decimal and nothing else, so that what toDouble would
    // also accept - "NaN", "1e2", "0x1p3" - is refused with the rest.
    if (!DEGREES.matches(plain)) return null
    return plain.toDoubleOrNull()
}

private val DEGREES = Regex("""[+-]?\d{1,3}(\.\d*)?""")
