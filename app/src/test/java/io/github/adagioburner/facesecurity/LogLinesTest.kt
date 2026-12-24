package io.github.adagioburner.facesecurity

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Locale

class LogLinesTest {

    private val today = LocalDate.of(2026, 12, 23)

    @Test
    fun `a line says the day and the time, then what happened`() {
        assertEquals("2026-12-23 09:05:07  Protection on", LogLines.line(LocalDateTime.of(2026, 12, 23, 9, 5, 7), "Protection on"))
        assertEquals("2027-01-02 23:59:00  x", LogLines.line(LocalDateTime.of(2027, 1, 2, 23, 59, 0, 999_000_000), "x"))
    }

    @Test
    fun `lines of today are shown with the time only`() {
        val lines = listOf("2026-12-23 14:00:30  Locked: not you", "2026-12-23 14:00:00  Protection on")
        assertEquals(listOf("14:00:30  Locked: not you", "14:00:00  Protection on"), LogLines.shown(lines, today))
    }

    @Test
    fun `the lines of each earlier day have the day above them, once`() {
        val lines = listOf(
            "2026-12-23 08:00:00  d",
            "2026-12-22 23:59:59  c",
            "2026-12-22 07:00:00  b",
            "2026-12-21 12:00:00  a",
        )
        assertEquals(
            listOf(
                "08:00:00  d",
                "-- Tue 22 Dec 2026 --",
                "23:59:59  c",
                "07:00:00  b",
                "-- Mon 21 Dec 2026 --",
                "12:00:00  a",
            ),
            LogLines.shown(lines, today),
        )
    }

    @Test
    fun `when the newest line is not of today, its day stands at the top`() {
        assertEquals(
            listOf("-- Tue 22 Dec 2026 --", "23:00:00  Stopped: the phone has no PIN"),
            LogLines.shown(listOf("2026-12-22 23:00:00  Stopped: the phone has no PIN"), today),
        )
    }

    @Test
    fun `lines of today under those of another day have today above them`() {
        // The phone's clock was set back and forward again.
        val lines = listOf("2026-12-23 10:00:00  c", "2026-12-22 10:00:00  b", "2026-12-23 09:00:00  a")
        assertEquals(
            listOf("10:00:00  c", "-- Tue 22 Dec 2026 --", "10:00:00  b", "-- Wed 23 Dec 2026 --", "09:00:00  a"),
            LogLines.shown(lines, today),
        )
    }

    @Test
    fun `a line that does not say when is shown as it is, among the lines of the day around it`() {
        val lines = listOf("2026-12-22 10:00:02  c", "half a li", "2026-12-22 10:00:00  a")
        assertEquals(listOf("-- Tue 22 Dec 2026 --", "10:00:02  c", "half a li", "10:00:00  a"), LogLines.shown(lines, today))
    }

    @Test
    fun `a line that only looks as if it said when is shown as it is`() {
        val lines = listOf(
            "2026-02-30 10:00:00  no such day",
            "2026-12-23 10:00:00 one space",
            "2026-12-23 10:00  no seconds",
            " 2026-12-23 10:00:00  a space before",
            "٢٠٢٦-١٢-٢٣ ١٠:٠٠:٠٠  other digits",
        )
        assertEquals(lines, LogLines.shown(lines, today))
    }

    @Test
    fun `a line of more than one line is shown whole`() {
        assertEquals(listOf("10:00:00  first\nsecond"), LogLines.shown(listOf("2026-12-23 10:00:00  first\nsecond"), today))
    }

    @Test
    fun `no lines are shown as none`() {
        assertEquals(emptyList<String>(), LogLines.shown(emptyList(), today))
    }

    @Test
    fun `a line that was written is shown with its time`() {
        val line = LogLines.line(LocalDateTime.of(2026, 12, 23, 9, 5, 7), "Match 0.71")
        assertEquals(listOf("09:05:07  Match 0.71"), LogLines.shown(listOf(line), today))
    }

    @Test
    fun `the last days of a year and the first of the next keep their own year`() {
        assertEquals("2026-12-27 00:00:00  x", LogLines.line(LocalDateTime.of(2026, 12, 27, 0, 0, 0), "x"))
        assertEquals("2026-12-31 23:59:59  x", LogLines.line(LocalDateTime.of(2026, 12, 31, 23, 59, 59), "x"))
        assertEquals("2027-01-01 00:00:00  x", LogLines.line(LocalDateTime.of(2027, 1, 1, 0, 0, 0), "x"))
        assertEquals(
            listOf("-- Fri 1 Jan 2027 --", "00:00:00  c", "-- Thu 31 Dec 2026 --", "23:59:59  b", "-- Sun 27 Dec 2026 --", "00:00:00  a"),
            LogLines.shown(listOf("2027-01-01 00:00:00  c", "2026-12-31 23:59:59  b", "2026-12-27 00:00:00  a"), today),
        )
    }

    @Test
    fun `every month and every day of the week has its name`() {
        val named = mapOf(
            "2026-01-01" to "Thu 1 Jan 2026",
            "2026-02-07" to "Sat 7 Feb 2026",
            "2026-03-08" to "Sun 8 Mar 2026",
            "2026-04-13" to "Mon 13 Apr 2026",
            "2026-05-19" to "Tue 19 May 2026",
            "2026-06-24" to "Wed 24 Jun 2026",
            "2026-07-31" to "Fri 31 Jul 2026",
            "2026-08-01" to "Sat 1 Aug 2026",
            "2026-09-06" to "Sun 6 Sep 2026",
            "2026-10-12" to "Mon 12 Oct 2026",
            "2026-11-17" to "Tue 17 Nov 2026",
            "2026-12-27" to "Sun 27 Dec 2026",
        )
        for ((day, name) in named) assertEquals(listOf("-- $name --", "10:00:00  x"), LogLines.shown(listOf("$day 10:00:00  x"), today))
    }

    @Test
    fun `a line is written and shown the same way whatever the phone's language is`() {
        val before = Locale.getDefault()
        try {
            for (tag in listOf("ar-EG", "hi-IN", "th-TH-u-nu-thai", "de-DE", "tr-TR")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                assertEquals(tag, "2026-12-23 09:05:07  Protection on", LogLines.line(LocalDateTime.of(2026, 12, 23, 9, 5, 7), "Protection on"))
                assertEquals(tag, listOf("-- Tue 22 Dec 2026 --", "09:05:07  x"), LogLines.shown(listOf("2026-12-22 09:05:07  x"), today))
            }
        } finally {
            Locale.setDefault(before)
        }
    }
}
