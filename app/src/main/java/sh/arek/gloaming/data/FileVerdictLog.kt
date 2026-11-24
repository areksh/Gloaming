package sh.arek.gloaming.data

import java.io.File
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * The verdicts, in one small JSON file.
 *
 * Modelled on [FileWeatherCache] rather than on anything larger, and for the
 * same reasons: it is read on a background wake before anything heavy is
 * initialised, and there is not much of it. A season of real nights at this
 * latitude is a few dozen entries.
 *
 * No database. The project has rejected both Room and DataStore in writing, and
 * a list this size read whole and written whole is the honest shape for it.
 *
 * In device-protected storage beside the journal, so a verdict pressed from a
 * notification before the phone has been unlocked since boot still lands - which
 * is a real case, since the alerts this asks about arrive overnight.
 *
 * **Records no position.** The same rule the journal follows: what is kept is
 * what the sky was doing and what the user thought of it.
 */
class FileVerdictLog(directory: File, private val cap: Int = CAP) : VerdictLog {

    private val file = File(directory, FILE_NAME)
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(Verdict.serializer())

    init {
        directory.mkdirs()
    }

    override fun read(): List<Verdict> = held() ?: emptyList()

    /** What the file holds, or null where there is a file and it will not parse. */
    private fun held(): List<Verdict>? {
        if (!file.isFile) return emptyList()
        return runCatching { json.decodeFromString(serializer, file.readText()) }.getOrNull()
    }

    /**
     * Appends, oldest dropped first once the cap is reached.
     *
     * Never throws, for the reason the journal does not: a full disk should
     * cost a record, not a broadcast receiver.
     *
     * Written aside and renamed into place, so a write the disk cannot finish
     * leaves the history as it was rather than truncated. A file that will not
     * parse is renamed out of the way first rather than written over: a
     * season of answers is what every calibrated default rests on, and a
     * damaged copy can still be recovered by hand where an overwritten one
     * cannot.
     */
    override fun append(verdict: Verdict) {
        runCatching {
            val before = held() ?: run {
                val aside = File(file.parentFile, "$DAMAGED_PREFIX${System.currentTimeMillis()}")
                if (!file.renameTo(aside)) return
                emptyList()
            }
            val kept = (before + verdict).takeLast(cap)
            val temporary = File(file.parentFile, "$FILE_NAME.tmp")
            temporary.writeText(json.encodeToString(serializer, kept))
            if (!temporary.renameTo(file)) temporary.delete()
        }
    }

    /** Everything, including any damaged copy kept aside: clearing means gone. */
    override fun clear() {
        runCatching {
            file.delete()
            file.parentFile?.listFiles { _, name -> name.startsWith(DAMAGED_PREFIX) }?.forEach { it.delete() }
        }
    }

    companion object {
        const val FILE_NAME = "verdicts.json"

        /** A copy that would not parse, set aside with when it was found. */
        private const val DAMAGED_PREFIX = "$FILE_NAME.damaged-"

        /**
         * Two seasons' worth, which is well past the point the recommendations
         * stop moving - and small enough that reading the file whole on a
         * background wake costs nothing worth measuring.
         */
        const val CAP = 500
    }
}
