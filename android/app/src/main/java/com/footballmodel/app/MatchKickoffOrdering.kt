package com.footballmodel.app

import org.json.JSONObject
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Shared chronological ordering for fixture and paper-bet lists.
 *
 * Prefer a full ISO kickoff datetime over startTimestamp because some feeds
 * provide a date-only epoch value alongside an exact utcDate.
 */
internal object MatchKickoffOrdering {
    private val utc: TimeZone = TimeZone.getTimeZone("UTC")
    private val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSSX",
        "yyyy-MM-dd'T'HH:mm:ssX",
        // A few fixture providers omit the UTC suffix. Their feed contract is UTC.
        "yyyy-MM-dd'T'HH:mm:ss.SSS",
        "yyyy-MM-dd'T'HH:mm:ss",
        "yyyy-MM-dd'T'HH:mm",
        "yyyy-MM-dd"
    )

    fun timestamp(match: JSONObject): Long? {
        val rawValues = listOf(
            match.optString("utcDate"),
            match.optString("dateEvent"),
            match.optString("kickoff"),
            match.optString("date")
        ).filter { it.isNotBlank() }

        // Exact date-time strings are the most reliable source for kickoff time.
        rawValues.asSequence().filter { it.contains('T') }
            .mapNotNull(::parse)
            .firstOrNull()
            ?.let { return it }

        val epoch = match.optLong("startTimestamp", 0L)
        if (epoch > 0L) return if (epoch < 10_000_000_000L) epoch * 1000L else epoch

        return rawValues.firstNotNullOfOrNull(::parse)
    }

    fun comparator(): Comparator<JSONObject> =
        compareBy<JSONObject> { timestamp(it) ?: Long.MAX_VALUE }

    // SimpleDateFormat is mutable and not thread-safe. Keep one formatter per
    // pattern per calling thread so parsing never constructs ICU formatters in a
    // hot path and background callers cannot race with one another.
    private val threadParsers = object : ThreadLocal<Map<String, SimpleDateFormat>>() {
        override fun initialValue(): Map<String, SimpleDateFormat> =
            patterns.associateWith { pattern ->
                SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    timeZone = utc
                }
            }
    }

    // Parse the feed's common ISO-8601 timestamps without SimpleDateFormat/ICU.
    // This path is used while rendering large archived bet histories on the UI thread.
    private fun parseIsoFast(raw: String): Long? {
        if (raw.length < 10 || raw[4] != '-' || raw[7] != '-') return null
        fun number(start: Int, end: Int): Int {
            if (end > raw.length) return -1
            var value = 0
            for (index in start until end) {
                val digit = raw[index] - '0'
                if (digit !in 0..9) return -1
                value = value * 10 + digit
            }
            return value
        }
        val year = number(0, 4)
        val month = number(5, 7)
        val day = number(8, 10)
        if (year < 1 || month !in 1..12 || day !in 1..31) return null
        if (raw.length == 10) {
            return try {
                java.util.GregorianCalendar(utc, Locale.US).apply {
                    isLenient = false
                    clear()
                    set(year, month - 1, day, 0, 0, 0)
                }.timeInMillis
            } catch (_: Exception) { null }
        }
        if (raw.length < 16 || raw[10] != 'T' || raw[13] != ':') return null
        val hour = number(11, 13)
        val minute = number(14, 16)
        var second = 0
        var millis = 0
        var index = 16
        if (index < raw.length && raw[index] == ':') {
            if (index + 3 > raw.length) return null
            second = number(index + 1, index + 3)
            if (second < 0) return null
            index += 3
        }
        if (index < raw.length && raw[index] == '.') {
            val fractionStart = ++index
            while (index < raw.length && raw[index].isDigit()) index++
            val digits = index - fractionStart
            if (digits !in 1..3) return null
            val fraction = number(fractionStart, index)
            millis = when (digits) { 1 -> fraction * 100; 2 -> fraction * 10; else -> fraction }
        }
        if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
        var offsetMinutes = 0
        if (index < raw.length && raw[index] != 'Z') {
            val sign = if (raw[index] == '+') 1 else if (raw[index] == '-') -1 else return null
            index++
            val offsetHour = number(index, index + 2)
            if (offsetHour !in 0..23) return null
            index += 2
            if (index < raw.length && raw[index] == ':') index++
            val offsetMinute = number(index, index + 2)
            if (offsetMinute !in 0..59) return null
            index += 2
            offsetMinutes = sign * (offsetHour * 60 + offsetMinute)
        } else if (index < raw.length && raw[index] == 'Z') {
            index++
        }
        if (index != raw.length) return null
        return try {
            val localAsUtc = java.util.GregorianCalendar(utc, Locale.US).apply {
                isLenient = false
                clear()
                set(year, month - 1, day, hour, minute, second)
                set(java.util.Calendar.MILLISECOND, millis)
            }.timeInMillis
            localAsUtc - offsetMinutes * 60_000L
        } catch (_: Exception) { null }
    }

    private fun parse(raw: String): Long? {
        parseIsoFast(raw)?.let { return it }
        val parsers = threadParsers.get()
        for (pattern in patterns) {
            try {
                val parser = parsers[pattern] ?: continue
                // Require the whole field to match; date-only patterns must not
                // silently truncate a date-time value to midnight.
                val position = ParsePosition(0)
                val parsed = parser.parse(raw, position)
                if (parsed != null && position.index == raw.length) return parsed.time
            } catch (_: Exception) {
                // Try the next supported ISO format.
            }
        }
        return null
    }
}
