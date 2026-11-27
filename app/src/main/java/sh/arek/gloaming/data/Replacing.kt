package sh.arek.gloaming.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Replaces this file with what [write] writes, whole or not at all.
 *
 * The caches are written by fetches that can outlive the check that started
 * them (see `awaitApart`), in a process the system may end at any moment. A
 * file written in place and cut short is new by its date and unreadable, and
 * a cache is trusted by its date: satellite elements cut short that way read
 * as none held and none wanted, and the pass check called the sky empty for
 * as long as the date stayed young.
 *
 * So the bytes go to a temporary file beside this one, onto the disk, and
 * are then renamed over it: a reader finds the old copy or the new one. The
 * temporary file is this call's own, so two writes at once - two fetches of
 * one document finishing together - cannot write into each other's.
 *
 * A process ended mid-write leaves its temporary file behind, and the next
 * write here takes it away once it is older than any write could be.
 *
 * @throws IOException where the write or the rename fails; this file is then
 *   as it was.
 */
internal fun File.replaceWith(write: (OutputStream) -> Unit) {
    val directory = parentFile ?: throw IOException("$name has no directory to be written in")
    val abandonedBefore = System.currentTimeMillis() - ABANDONED_AFTER_MILLIS
    temporaries().filter { it.lastModified() < abandonedBefore }.forEach { it.delete() }

    val temporary = File.createTempFile("$name.", TEMPORARY_SUFFIX, directory)
    try {
        FileOutputStream(temporary).use {
            write(it)
            // Onto the disk before the rename, not only into the page cache:
            // a rename is durable before the bytes it names are.
            it.fd.sync()
        }
        if (!temporary.renameTo(this)) throw IOException("could not move the new $name into place")
    } finally {
        // Gone already where the rename succeeded.
        temporary.delete()
    }
}

/**
 * Deletes this file and anything a [replaceWith] of it that never finished
 * left beside it, for a file that has to be gone and not only replaced: a
 * half-written copy holds what the whole one would have.
 */
internal fun File.deleteWithTemporaries() {
    delete()
    temporaries().forEach { it.delete() }
}

/** The temporary files of writes to this one, finished or not. */
private fun File.temporaries(): List<File> {
    val prefix = "$name."
    return parentFile?.listFiles { file ->
        file.name.startsWith(prefix) && file.name.endsWith(TEMPORARY_SUFFIX)
    }?.toList().orEmpty()
}

/** [replaceWith], for text. */
internal fun File.replaceWith(text: String) = replaceWith { it.write(text.toByteArray()) }

/** [replaceWith], for bytes. */
internal fun File.replaceWith(bytes: ByteArray) = replaceWith { it.write(bytes) }

private const val TEMPORARY_SUFFIX = ".tmp"

/** Far longer than a write of a few kilobytes takes; a write under way is left alone. */
private const val ABANDONED_AFTER_MILLIS = 60_000L
