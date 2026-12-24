package io.github.adagioburner.facesecurity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

class ActivityLogTest {

    @get:Rule
    val dir = TemporaryFolder()

    private val current get() = File(dir.root, ActivityLog.FILE_NAME)
    private val previous get() = File(dir.root, ActivityLog.FILE_NAME + ".1")

    /** A log whose files hold three of the entries below each: nine letters and the line break. */
    private fun small() = ActivityLog(dir.root, maxBytes = 30)

    private fun entry(n: Int) = String.format(Locale.ROOT, "entry %03d", n)

    private fun ActivityLog.add(vararg entries: String) = entries.forEach { assertNull(it, append(it)) }

    /** A folder with a file in it, where [file] should be: it can be neither read, written, moved onto nor deleted. */
    private fun blockWithFolder(file: File) {
        assertTrue(file.mkdir())
        File(file, "in the way").writeText("x")
    }

    // Keeping and reading

    @Test
    fun `a log with nothing kept yet is empty, and nothing is wrong`() {
        assertEquals(ActivityLog.Read(emptyList(), null), ActivityLog(dir.root).newest(50))
    }

    @Test
    fun `entries come back newest first`() {
        val log = ActivityLog(dir.root)
        log.add("first", "second", "third")
        assertEquals(ActivityLog.Read(listOf("third", "second", "first"), null), log.newest(50))
    }

    @Test
    fun `no more entries come back than were asked for, and they are the newest`() {
        val log = ActivityLog(dir.root)
        log.add("first", "second", "third")
        assertEquals(listOf("third", "second"), log.newest(2).entries)
        assertEquals(listOf("third"), log.newest(1).entries)
    }

    @Test
    fun `what one run of the app wrote, the next one finds and adds to`() {
        ActivityLog(dir.root).add("first", "second")
        val next = ActivityLog(dir.root)
        assertEquals(listOf("second", "first"), next.newest(50).entries)
        next.add("third")
        assertEquals(listOf("third", "second", "first"), ActivityLog(dir.root).newest(50).entries)
    }

    @Test
    fun `the file holds one entry a line, oldest first`() {
        ActivityLog(dir.root).add("first", "second")
        assertEquals("first\nsecond\n", current.readText())
        assertFalse(previous.exists())
    }

    // Entries with line breaks in them

    private val awkward = listOf(
        "two\nlines",
        "a line break of the other kind\r\nhere",
        "a back\\slash",
        "ends with a backslash\\",
        "\\n that is a backslash and an n",
        "\\\\n",
        "\n",
        "\\",
        "a zero\u0000byte",
        "\\0 that is a backslash and a zero",
        "\u0000",
        "   ",
        "ünïcödé € 😀",
    )

    @Test
    fun `an entry with line breaks and backslashes comes back as it was`() {
        val log = ActivityLog(dir.root)
        awkward.forEach { log.add(it) }
        assertEquals(awkward.asReversed(), ActivityLog(dir.root).newest(50).entries)
    }

    @Test
    fun `an entry is one line of the file whatever is in it`() {
        for (entry in awkward) {
            val line = ActivityLog.encode(entry)
            assertFalse(entry, '\n' in line || '\r' in line)
            assertEquals(entry, ActivityLog.decode(line))
        }
        assertEquals("two\\nlines", ActivityLog.encode("two\nlines"))
        assertEquals("a\\rb", ActivityLog.encode("a\rb"))
        assertEquals("a\\\\b", ActivityLog.encode("a\\b"))
        assertEquals("a\\0b", ActivityLog.encode("a\u0000b"))
    }

    @Test
    fun `a backslash before any other letter, or at the end of a line, is read as it stands`() {
        assertEquals("a\\xb", ActivityLog.decode("a\\xb"))
        assertEquals("a\\", ActivityLog.decode("a\\"))
        assertEquals("plain", ActivityLog.decode("plain"))
    }

    @Test
    fun `an entry is cut to the most letters one may have`() {
        val log = ActivityLog(dir.root)
        log.add("x".repeat(ActivityLog.MAX_ENTRY + 500), "y".repeat(ActivityLog.MAX_ENTRY))
        assertEquals(listOf("y".repeat(ActivityLog.MAX_ENTRY), "x".repeat(ActivityLog.MAX_ENTRY)), log.newest(50).entries)
    }

    @Test
    fun `an entry is cut by its own letters, not by those it takes in the file`() {
        val log = ActivityLog(dir.root)
        log.add("\n".repeat(ActivityLog.MAX_ENTRY + 500))
        assertEquals(listOf("\n".repeat(ActivityLog.MAX_ENTRY)), log.newest(50).entries)
    }

    @Test
    fun `an entry is not cut through the middle of a sign made of two`() {
        val most = ActivityLog.MAX_ENTRY
        assertEquals("the sign fits", "x".repeat(most - 2) + "😀", ActivityLog.cut("x".repeat(most - 2) + "😀" + "more"))
        assertEquals("the sign would be cut", "x".repeat(most - 1), ActivityLog.cut("x".repeat(most - 1) + "😀" + "more"))
        assertEquals("as long as it may be", "x".repeat(most), ActivityLog.cut("x".repeat(most)))
        assertEquals("short", ActivityLog.cut("short"))

        val log = ActivityLog(dir.root)
        log.add("x".repeat(most - 1) + "😀" + "more")
        assertEquals(listOf("x".repeat(most - 1)), log.newest(50).entries)
    }

    // A full file

    @Test
    fun `an entry that fills the file to the last byte still goes into it`() {
        val log = small()
        log.add(entry(1), entry(2), entry(3))
        assertEquals(30, current.length())
        assertFalse(previous.exists())
    }

    @Test
    fun `a file's limit is counted in bytes, not in letters`() {
        val log = small()
        // Three bytes a sign and the line break: ten bytes an entry, as those above.
        log.add("€€€", "€€€", "€€€")
        assertEquals(30, current.length())
        assertFalse(previous.exists())
        log.add("€€€")
        assertEquals("€€€\n€€€\n€€€\n", previous.readText())
        assertEquals("€€€\n", current.readText())

        // Twenty bytes in the file, and an entry of four letters that takes thirteen: by its letters
        // it would fit, by its bytes it does not.
        log.add("€€€", "€€€€")
        assertEquals("€€€\n€€€\n", previous.readText())
        assertEquals("€€€€\n", current.readText())
    }

    @Test
    fun `when the file is full it becomes the earlier file, and a new one is begun`() {
        val log = small()
        log.add(entry(1), entry(2), entry(3), entry(4))
        assertEquals("entry 001\nentry 002\nentry 003\n", previous.readText())
        assertEquals("entry 004\n", current.readText())
    }

    @Test
    fun `the log is the entries of both files`() {
        val log = small()
        (1..5).forEach { log.add(entry(it)) }
        assertEquals((5 downTo 1).map(::entry), log.newest(50).entries)
        assertEquals(listOf(entry(5), entry(4), entry(3)), log.newest(3).entries)
    }

    @Test
    fun `when the file is full again, the earlier file is dropped`() {
        val log = small()
        (1..7).forEach { log.add(entry(it)) }
        assertEquals("entry 004\nentry 005\nentry 006\n", previous.readText())
        assertEquals("entry 007\n", current.readText())
        assertEquals(listOf(entry(7), entry(6), entry(5), entry(4)), log.newest(50).entries)
    }

    @Test
    fun `however much is written, no file grows past its limit and the newest entries are there`() {
        val log = small()
        for (n in 1..200) {
            log.add(entry(n))
            assertTrue(current.length() <= 30)
            assertTrue(!previous.exists() || previous.length() <= 30)
            assertEquals(entry(n), log.newest(1).entries.single())
            if (n >= 4) assertTrue("at least a full file of entries", log.newest(50).entries.size >= 4)
        }
        assertEquals(setOf(ActivityLog.FILE_NAME, ActivityLog.FILE_NAME + ".1"), dir.root.list()!!.toSet())
    }

    @Test
    fun `with files of the usual size the log takes 128 KB at most and never reaches back less than 1,300 of its commonest line`() {
        val log = ActivityLog(dir.root)
        val usual = "2026-12-23 14:03:05  You (score 0.71, light 120)"
        var before = 0L
        var files = 1
        for (n in 1..4000) {
            log.add(usual)
            assertTrue(current.length() <= 64 * 1024 && previous.length() <= 64 * 1024)
            if (current.length() < before) {
                files++
                assertTrue("after line $n", log.newest(10_000).entries.size >= 1300)
            }
            before = current.length()
        }
        assertEquals("the file was full twice", 3, files)
        assertEquals(64L * 1024, ActivityLog.MAX_BYTES)
    }

    @Test
    fun `an entry longer than a file gets a file to itself`() {
        val log = small()
        val long = "l".repeat(50)
        log.add(entry(1), entry(2), long, entry(3))
        assertEquals("$long\n", previous.readText())
        assertEquals("entry 003\n", current.readText())
        assertEquals(listOf(entry(3), long), log.newest(50).entries)
    }

    @Test
    fun `the longest entry there can be is read back, even from a log with very small files`() {
        val longest = "€".repeat(ActivityLog.MAX_ENTRY)
        val log = ActivityLog(dir.root, maxBytes = 1)
        log.add(longest)
        assertEquals(ActivityLog.SLACK_BYTES, current.length())
        assertEquals(ActivityLog.Read(listOf(longest), null), log.newest(50))
    }

    @Test
    fun `a full file that cannot be moved away is begun again, so that it does not grow without end`() {
        val log = small()
        blockWithFolder(previous)
        for (n in 1..20) {
            log.add(entry(n))
            assertTrue("after entry $n: ${current.length()} bytes", current.length() <= 30)
        }
        assertEquals("entry 019\nentry 020\n", current.readText())
        assertEquals(listOf(entry(20), entry(19)), log.newest(50).entries)
    }

    @Test
    fun `an empty folder where the earlier file belongs is cleared away`() {
        assertTrue(previous.mkdir())
        val log = small()
        (1..4).forEach { log.add(entry(it)) }
        assertEquals("entry 001\nentry 002\nentry 003\n", previous.readText())
        assertEquals("entry 004\n", current.readText())
    }

    // A line that was cut off

    @Test
    fun `an entry is not written onto the end of a line that an earlier run left cut off`() {
        current.writeText("whole\ncut o")
        val log = ActivityLog(dir.root)
        log.add("next", "one more")
        assertEquals("whole\ncut o\nnext\none more\n", current.readText())
        assertEquals(listOf("one more", "next", "cut o", "whole"), log.newest(50).entries)
    }

    @Test
    fun `the line break after a cut-off line counts towards the limit, so that the file does not pass it`() {
        // Twenty bytes. An entry of ten would fill the file to the last byte, and the line break is one too many.
        current.writeText("entry 001\ncut off li")
        val log = small()
        log.add(entry(2))
        assertEquals("entry 001\ncut off li", previous.readText())
        assertEquals("entry 002\n", current.readText())
        assertEquals(listOf(entry(2), "cut off li", entry(1)), log.newest(50).entries)
    }

    @Test
    fun `a cut-off line with room after it for a line break and the entry stays in its file`() {
        current.writeText("cut off li")
        val log = small()
        log.add(entry(2))
        assertEquals("cut off li\nentry 002\n", current.readText())
        assertFalse(previous.exists())
    }

    @Test
    fun `a cut-off line, its line break and an entry that fill the file to the last byte stay in it`() {
        // Nineteen bytes, one for the line break and ten for the entry.
        current.writeText("entry 001\ncut off l")
        val log = small()
        log.add(entry(2))
        assertEquals("entry 001\ncut off l\nentry 002\n", current.readText())
        assertEquals(30, current.length())
        assertFalse(previous.exists())
    }

    @Test
    fun `a file that ends with a whole line gets no empty line`() {
        current.writeText("whole\n")
        ActivityLog(dir.root).add("next")
        assertEquals("whole\nnext\n", current.readText())
    }

    @Test
    fun `a full file that is begun again does not begin with an empty line, though its last line was cut off`() {
        blockWithFolder(previous)
        current.writeText("entry 001\nentry 002\ncut o")
        small().add(entry(3))
        assertEquals("entry 003\n", current.readText())
    }

    @Test
    fun `lines that are empty or hold zero bytes are not entries`() {
        current.writeText("first\n\n\u0000\u0000\u0000\u0000\nsecond\u0000\u0000\n\nthird\n")
        assertEquals(ActivityLog.Read(listOf("third", "first"), null), ActivityLog(dir.root).newest(50))
        assertTrue(ActivityLog.isEntry("x"))
        assertFalse(ActivityLog.isEntry(""))
        assertFalse(ActivityLog.isEntry("x\u0000"))
    }

    // When storage fails

    @Test
    fun `an entry that cannot be written is said each time, and one that is written is not`() {
        val gone = File(dir.root, "gone")
        val log = ActivityLog(gone)
        val trouble = log.append("first")
        assertNotNull(trouble)
        assertTrue(trouble, trouble!!.startsWith("FileNotFoundException"))
        assertEquals(trouble, log.append("second"))

        assertTrue(gone.mkdir())
        assertNull(log.append("third"))
        assertEquals("only what was written is in the log", listOf("third"), log.newest(50).entries)

        assertTrue(gone.deleteRecursively())
        assertEquals(trouble, log.append("fourth"))
    }

    @Test
    fun `a file that cannot be read is said, and the entries of the other file still come`() {
        val log = small()
        (1..4).forEach { log.add(entry(it)) }
        assertTrue(previous.delete())
        blockWithFolder(previous)
        val read = ActivityLog(dir.root).newest(50)
        assertEquals(listOf(entry(4)), read.entries)
        assertTrue(read.trouble, read.trouble!!.startsWith("FileNotFoundException"))
    }

    @Test
    fun `the file being written cannot be read either, and that is said too`() {
        val log = small()
        (1..4).forEach { log.add(entry(it)) }
        assertTrue(current.delete())
        blockWithFolder(current)
        val read = ActivityLog(dir.root).newest(50)
        assertEquals(listOf(entry(3), entry(2), entry(1)), read.entries)
        assertNotNull(read.trouble)
    }

    @Test
    fun `a file far too long to be the app's is not read, and that is said`() {
        val limit = 30 + ActivityLog.SLACK_BYTES
        current.writeText("x".repeat(limit.toInt()) + "\n")
        assertEquals(limit + 1, current.length())
        val read = small().newest(50)
        assertEquals(emptyList<String>(), read.entries)
        assertEquals("IOException: activity.log is too long to be this app's, ${limit + 1} bytes", read.trouble)
    }

    @Test
    fun `a file as long as one of the app's can be is read`() {
        val limit = 30 + ActivityLog.SLACK_BYTES
        current.writeText("x".repeat(limit.toInt() - 1) + "\n")
        assertEquals(limit, current.length())
        val read = small().newest(50)
        assertEquals(1, read.entries.size)
        assertNull(read.trouble)
    }

    // Clearing

    @Test
    fun `clearing deletes both files`() {
        val log = small()
        (1..5).forEach { log.add(entry(it)) }
        assertTrue(current.exists() && previous.exists())
        assertTrue(log.clear())
        assertEquals(emptyList<String>(), dir.root.list()!!.toList())
        assertEquals(ActivityLog.Read(emptyList(), null), log.newest(50))
        log.add("after")
        assertEquals(listOf("after"), log.newest(50).entries)
    }

    @Test
    fun `clearing a log with nothing kept is done at once`() {
        assertTrue(ActivityLog(dir.root).clear())
    }

    @Test
    fun `clearing says when a file of the log is still there`() {
        val withEarlier = small()
        withEarlier.add(entry(1))
        blockWithFolder(previous)
        assertFalse(withEarlier.clear())
        assertFalse("the file that could be deleted is", current.exists())
    }

    @Test
    fun `clearing says when the file being written is still there`() {
        blockWithFolder(current)
        assertFalse(ActivityLog(dir.root).clear())
    }
}
