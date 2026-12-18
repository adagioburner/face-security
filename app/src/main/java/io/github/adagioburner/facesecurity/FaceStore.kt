package io.github.adagioburner.facesecurity

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/** The owner's enrolled face embeddings, kept in the app's private storage. */
class FaceStore(context: Context) {
    // v2: brightness-normalized embeddings; faces registered with older builds must be registered again.
    private val file = File(context.applicationContext.noBackupFilesDir, "owner_face_v2.bin")

    fun hasFace(): Boolean = file.exists() && load().isNotEmpty()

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

    fun load(): List<FloatArray> {
        if (!file.exists()) return emptyList()
        return try {
            DataInputStream(file.inputStream().buffered()).use { inp ->
                List(inp.readInt()) { FloatArray(inp.readInt()) { inp.readFloat() } }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    companion object {
        /** Upper limit on stored samples (6 per registration, so 8 angles). */
        const val MAX_SAMPLES = 48
    }

    fun clear() {
        file.delete()
    }
}
