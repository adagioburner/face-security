package io.github.adagioburner.facesecurity

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/**
 * The activity log on the phone's storage, so that it outlives the app's process. Plain Kotlin.
 *
 * One entry a line, oldest first, in two files in [dir]: the one being written, and the one
 * before it. When the first is full it takes the place of the second. So the log never grows
 * past about twice [maxBytes], and once it has been that long it holds about the last
 * [maxBytes] at the least.
 *
 * No exception leaves this class: a log that cannot be written or read must not stop the
 * guard. [append] and [newest] hand back what went wrong, and [clear] whether it worked.
 *
 * Not safe for use from several threads at once. [Stats], its one user, calls it from one
 * thread at a time.
 *
 * Open, so that a test can put storage that has stopped answering in its place.
 */
internal open class ActivityLog(dir: File, private val maxBytes: Long = MAX_BYTES) {
    private val current = File(dir, FILE_NAME)
    private val previous = File(dir, "$FILE_NAME.1")

    /** Entries from storage, and what went wrong if some of them could not be read. */
    data class Read(val entries: List<String>, val trouble: String?)

    /**
     * Adds [entry] at the end, cut as [cut] cuts it. Returns null when it is written, and
     * otherwise what went wrong. An empty entry is not kept.
     */
    open fun append(entry: String): String? = try {
        val bytes = (encode(cut(entry)) + "\n").toByteArray(Charsets.UTF_8)
        // A run of the app that died while it wrote left half a line. This entry is not written
        // onto its end: a line break goes first, and counts towards the limit like the entry.
        val cutOff = endsMidLine(current)
        val full = current.length() + (if (cutOff) 1 else 0) + bytes.size > maxBytes
        if (full) {
            previous.delete()
            current.renameTo(previous)
        }
        // A full file that could not be moved away is written over: better to lose its lines
        // than to have a file that grows without end.
        FileOutputStream(current, !full).use { out ->
            if (cutOff && !full) out.write('\n'.code)
            out.write(bytes)
        }
        null
    } catch (e: Exception) {
        failureText(e)
    }

    /** The newest entries, at most [max], newest first. */
    open fun newest(max: Int): Read {
        var trouble: String? = null
        val lines = listOf(previous, current).flatMap { file ->
            try {
                lines(file)
            } catch (e: Exception) {
                trouble = failureText(e)
                emptyList()
            }
        }
        return Read(lines.takeLast(max).asReversed().map(::decode), trouble)
    }

    /** Deletes the log. Returns false if a file of it is still there. */
    open fun clear(): Boolean {
        current.delete()
        previous.delete()
        return !current.exists() && !previous.exists()
    }

    private fun endsMidLine(file: File): Boolean {
        if (file.length() == 0L) return false
        return RandomAccessFile(file, "r").use { it.seek(it.length() - 1); it.read() != '\n'.code }
    }

    private fun lines(file: File): List<String> {
        if (!file.exists()) return emptyList()
        // Only this class writes these files, so one this long is not one of ours. Don't read it into memory.
        if (file.length() > maxBytes + SLACK_BYTES) throw IOException("${file.name} is too long to be this app's, ${file.length()} bytes")
        return file.readLines(Charsets.UTF_8).filter(::isEntry)
    }

    companion object {
        const val FILE_NAME = "activity.log"

        /** The most one file holds: about 1,300 of the log's commonest line, "You (score 0.71, light 120)" with its time. */
        const val MAX_BYTES = 64L * 1024

        /** The most letters of an entry that are kept. */
        const val MAX_ENTRY = 1000

        /**
         * How far past its limit a file of ours can be. A file holds one entry at the least,
         * whatever its limit, and an entry is at most three bytes a letter and its line break.
         */
        const val SLACK_BYTES = 3L * MAX_ENTRY + 1

        /** [entry] cut to the most letters it may have, and not through the middle of a sign made of two. */
        fun cut(entry: String): String {
            if (entry.length <= MAX_ENTRY) return entry
            val end = if (entry[MAX_ENTRY - 1].isHighSurrogate()) MAX_ENTRY - 1 else MAX_ENTRY
            return entry.substring(0, end)
        }

        /**
         * Whether [line] of a file is an entry. Storage that lost power while a file grew can
         * give the new part back as a run of zero bytes. An entry never holds one: [encode]
         * writes it another way.
         */
        fun isEntry(line: String): Boolean = line.isNotEmpty() && '\u0000' !in line

        /** An entry as one line: its line breaks, backslashes and zero bytes written so that [decode] gives them back. */
        fun encode(entry: String): String = buildString(entry.length) {
            for (c in entry) when (c) {
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\u0000' -> append("\\0")
                else -> append(c)
            }
        }

        fun decode(line: String): String = buildString(line.length) {
            var i = 0
            while (i < line.length) {
                val c = line[i]
                val next = line.getOrNull(i + 1)
                when {
                    c == '\\' && next == '\\' -> { append('\\'); i += 2 }
                    c == '\\' && next == 'n' -> { append('\n'); i += 2 }
                    c == '\\' && next == 'r' -> { append('\r'); i += 2 }
                    c == '\\' && next == '0' -> { append('\u0000'); i += 2 }
                    else -> { append(c); i++ }
                }
            }
        }
    }
}
