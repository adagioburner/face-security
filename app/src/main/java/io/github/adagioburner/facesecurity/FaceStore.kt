package io.github.adagioburner.facesecurity

import android.content.Context
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/** What the face file holds. */
internal sealed interface StoredFace {
    /** Samples of the owner's face: at least one, all of the same size, every value a number. */
    class Samples(val samples: List<FloatArray>) : StoredFace

    /** There are no samples to compare a face with. */
    sealed interface NoSamples : StoredFace

    /** No face is registered: there is no file, or a file with no samples in it. */
    data object None : NoSamples

    /**
     * There is a file, and it cannot be read as samples. That is not "no face registered": the
     * owner registered one, and the guard must say that it cannot use it. [reason] is for the
     * log and the owner.
     */
    data class Unreadable(val reason: String) : NoSamples

    /**
     * What to tell the owner where they register a face, or null if there is nothing to tell.
     * With [protectionSwitchedOn] a face was registered once, because the switch is only there
     * after setup. So no face then means that it is gone, and before setup it means nothing.
     */
    fun setupNote(protectionSwitchedOn: Boolean): String? = when (this) {
        is Samples -> null
        is Unreadable -> "The face you registered cannot be read ($reason). Register it again."
        None -> if (protectionSwitchedOn) "Protection is switched on, but the face you registered is gone. Register it again." else null
    }
}

/** The owner's enrolled face embeddings, kept in [file] in the app's private storage. */
class FaceStore(private val file: File) {
    constructor(context: Context) : this(File(context.applicationContext.noBackupFilesDir, FILE_NAME))

    fun hasFace(): Boolean = read() is StoredFace.Samples

    fun save(embeddings: List<FloatArray>) {
        val tmp = File(file.path + ".tmp")
        DataOutputStream(tmp.outputStream().buffered()).use { out ->
            out.writeInt(embeddings.size)
            for (e in embeddings) {
                out.writeInt(e.size)
                e.forEach(out::writeFloat)
            }
        }
        tmp.renameTo(file)
    }

    /**
     * The samples, or none if no face is registered or the file cannot be read. For the screens,
     * which show the same thing either way: a face to register. The guard asks [read], which
     * tells the two apart.
     */
    fun load(): List<FloatArray> = (read() as? StoredFace.Samples)?.samples ?: emptyList()

    /**
     * What the file holds. Read afresh each time, so a file that could not be read once (storage
     * that was not ready, say) is tried again at the next check.
     */
    internal fun read(): StoredFace {
        if (!file.exists()) return StoredFace.None
        val bytes = try {
            val length = file.length()
            if (length > MAX_FILE_BYTES) return StoredFace.Unreadable("it is $length bytes long, more than a face file can be")
            file.readBytes()
        } catch (e: IOException) {
            return StoredFace.Unreadable(failureText(e))
        }
        return parse(bytes)
    }

    companion object {
        // v3: contrast-stretched faces; faces registered with older builds must be registered again.
        const val FILE_NAME = "owner_face_v3.bin"

        /** The files of the formats before. This version cannot use them, and they describe the owner's face. */
        internal val OLD_FILE_NAMES = listOf("owner_face.bin", "owner_face_v2.bin")

        /**
         * Upper limit on stored samples (6 per registration, so 8 angles). Also the most that
         * [read] accepts: lowering it makes face files that hold more unreadable.
         */
        const val MAX_SAMPLES = 48

        /** The most values of one sample that [read] accepts. The model gives 128. */
        internal const val MAX_VALUES = 4096

        /** The longest file that can hold samples within those limits. */
        internal const val MAX_FILE_BYTES = 4L + MAX_SAMPLES * (4L + 4L * MAX_VALUES)

        /**
         * What [bytes] hold, in the layout [save] writes: the number of samples, then for each its
         * number of values and the values. Every number in them is checked before it is used, so
         * a damaged file cannot make this allocate what it claims to hold, and the length must
         * fit exactly. The reasons carry the numbers, so that a reported one says what the file looked like.
         */
        internal fun parse(bytes: ByteArray): StoredFace {
            fun tooShort(forWhat: String) = StoredFace.Unreadable("it is ${bytes.size} bytes long, too short to say $forWhat")
            // Big-endian, as DataOutputStream writes.
            val buf = ByteBuffer.wrap(bytes)
            if (buf.remaining() < 4) return tooShort("how many samples it holds")
            val count = buf.int
            if (count == 0 && !buf.hasRemaining()) return StoredFace.None
            if (count !in 1..MAX_SAMPLES) return StoredFace.Unreadable("it says it holds $count samples")
            if (buf.remaining() < 4) return tooShort("how long its samples are")
            val size = buf.getInt(buf.position())
            if (size !in 1..MAX_VALUES) return StoredFace.Unreadable("it says a sample holds $size values")
            val expected = 4L + count * (4L + 4L * size)
            if (bytes.size.toLong() != expected) {
                return StoredFace.Unreadable("it is ${bytes.size} bytes long, and $count samples of $size values take $expected")
            }
            val samples = ArrayList<FloatArray>(count)
            for (s in 0 until count) {
                val n = buf.int
                if (n != size) return StoredFace.Unreadable("sample ${s + 1} says it holds $n values, and the first holds $size")
                val sample = FloatArray(size)
                for (i in 0 until size) {
                    val value = buf.float
                    if (!value.isFinite()) return StoredFace.Unreadable("value ${i + 1} of sample ${s + 1} is not a number")
                    sample[i] = value
                }
                samples += sample
            }
            return StoredFace.Samples(samples)
        }

        /** Deletes the face files of earlier formats in [dir], and what a save of theirs left unfinished. Returns how many there were. */
        internal fun deleteOldFormats(dir: File): Int =
            OLD_FILE_NAMES.flatMap { listOf(it, "$it.tmp") }.count { File(dir, it).delete() }

        /** [deleteOldFormats] where this app keeps the face file, with a line in the activity log if there were any. */
        fun deleteOldFormats(context: Context) {
            val deleted = deleteOldFormats(context.applicationContext.noBackupFilesDir)
            if (deleted > 0) Stats.log("Deleted face files of an older version of the app: $deleted")
        }
    }

    fun clear() {
        file.delete()
    }
}
