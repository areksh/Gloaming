package sh.arek.gloaming

/**
 * An extra from an intent, or null where reading it throws.
 *
 * The launcher activity is exported, so any app can start it with any extras.
 * On Android 7 to 12, reading one extra unparcels the whole bundle, and an
 * extra holding a Parcelable or Serializable class this app does not have
 * throws while that happens. Uncaught, that took the whole process down,
 * including a foreground service following a pass or a storm. An intent that
 * cannot be read is treated as one carrying nothing.
 *
 * @param read the read itself, and anything else that touches the bundle,
 *   such as removing the extra once it has been taken.
 */
fun extraOrNull(read: () -> String?): String? =
    try {
        read()
    } catch (unreadable: RuntimeException) {
        null
    }
