package io.github.adagioburner.facesecurity

import java.time.LocalDate
import java.time.LocalDateTime

/**
 * The text of the activity log's lines: how one is written, and how the screen shows them.
 * Plain Kotlin. Nothing here goes by the phone's language: the digits and the names are the
 * same everywhere, so a line written under one language is read under another. A line is
 * written without a formatter. Its day is read with the ISO one, which has no language.
 */
internal object LogLines {
    private val days = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    private val months = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    private val stamped = Regex("""([0-9]{4}-[0-9]{2}-[0-9]{2}) ([0-9]{2}:[0-9]{2}:[0-9]{2} {2}.*)""", RegexOption.DOT_MATCHES_ALL)

    /** A line of the log. It says the day too, so that it still says when after a night or a restart of the app. */
    fun line(at: LocalDateTime, msg: String): String =
        "${digits(at.year, 4)}-${digits(at.monthValue, 2)}-${digits(at.dayOfMonth, 2)} " +
            "${digits(at.hour, 2)}:${digits(at.minute, 2)}:${digits(at.second, 2)}  $msg"

    private fun digits(n: Int, count: Int) = n.toString().padStart(count, '0')

    private fun name(day: LocalDate) = "${days[day.dayOfWeek.value - 1]} ${day.dayOfMonth} ${months[day.monthValue - 1]} ${day.year}"

    /**
     * [lines], newest first, as the screen shows them: each with its time only, and the day
     * above the lines of each day. Lines of [today] at the top need no day above them.
     * A line that does not say when it was written is shown as it is.
     */
    fun shown(lines: List<String>, today: LocalDate): List<String> {
        val shown = ArrayList<String>(lines.size + 2)
        var day = today
        for (line in lines) {
            val parts = stamped.matchEntire(line)?.groupValues
            val lineDay = parts?.let { runCatching { LocalDate.parse(it[1]) }.getOrNull() }
            if (parts == null || lineDay == null) {
                shown += line
                continue
            }
            if (lineDay != day) {
                shown += "-- ${name(lineDay)} --"
                day = lineDay
            }
            shown += parts[2]
        }
        return shown
    }
}
