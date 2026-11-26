package sh.arek.gloaming.data

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Keeps the last known-good manifest, and its signature, in one file in the
 * app's private storage.
 *
 * A plain file rather than DataStore or Room: this is one small opaque blob and
 * its signature, written about once a day, and it must be readable early in a
 * background wake before anything heavier is initialised.
 *
 * The bytes are stored exactly as received. The signature covers those exact
 * bytes, so anything that re-encoded them - even re-serialising equivalent JSON
 * - would make the cached copy fail verification.
 *
 * One file, written aside and moved into place, so the body and the signature
 * are replaced together or not at all. They used to be two files written one
 * after the other, and a kill between the two left a pair that failed
 * verification: the app then held no manifest, and with nothing to compare
 * against, the rollback guard let any older signed copy back in. The old pair
 * is still read when it is all there is, so an update keeps what it held.
 */
class FileManifestStore(private val directory: File) : ManifestStore {

    private val file = File(directory, "manifest.signed")
    private val legacyBodyFile = File(directory, "manifest.json")
    private val legacySignatureFile = File(directory, "manifest.sig")

    init {
        directory.mkdirs()
    }

    override fun read(): CachedManifest? {
        if (file.isFile) {
            runCatching { decode(file.readBytes()) }.getOrNull()?.let { return it }
            // Unreadable. The pair it replaced is still here only if the write
            // that made this file never read it back, so it is the copy to use.
        }
        if (!legacyBodyFile.isFile || !legacySignatureFile.isFile) return null
        return runCatching { CachedManifest(legacyBodyFile.readBytes(), legacySignatureFile.readBytes()) }
            .getOrNull()
    }

    /** The moment the copy held was moved into place. */
    override fun writtenAt(): Long? =
        (file.takeIf { it.isFile } ?: legacyBodyFile.takeIf { it.isFile })?.lastModified()

    /**
     * Writes the pair aside and renames it over the copy held, which replaces
     * it in one step. A write that does not finish leaves the old copy whole.
     *
     * @throws IOException when the new copy could not be put in place.
     */
    override fun write(cached: CachedManifest) {
        val temporary = File(directory, "${file.name}.tmp")
        // Onto the disk before the rename, not only into the page cache. A
        // rename is durable before the bytes it names are, so a power cut
        // just after it could leave the new name on an empty file.
        FileOutputStream(temporary).use {
            it.write(encode(cached))
            it.fd.sync()
        }
        if (!temporary.renameTo(file)) {
            temporary.delete()
            throw IOException("could not move the new manifest into place")
        }
        // The old pair goes only once the new file reads back whole, so there
        // is no moment at which neither holds a manifest.
        if (runCatching { decode(file.readBytes()) }.isSuccess) {
            legacyBodyFile.delete()
            legacySignatureFile.delete()
        }
    }

    private fun encode(cached: CachedManifest): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeInt(cached.signature.size)
            it.write(cached.signature)
            it.write(cached.body)
        }
        return bytes.toByteArray()
    }

    private fun decode(bytes: ByteArray): CachedManifest {
        val input = DataInputStream(bytes.inputStream())
        val length = input.readInt()
        if (length < 0 || length > bytes.size - Int.SIZE_BYTES) throw IOException("manifest file is damaged")
        val signature = ByteArray(length).also { input.readFully(it) }
        return CachedManifest(bytes.copyOfRange(Int.SIZE_BYTES + length, bytes.size), signature)
    }
}
