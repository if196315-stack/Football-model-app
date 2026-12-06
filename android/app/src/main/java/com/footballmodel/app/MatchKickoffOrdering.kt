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

    private fun parse(raw: String): Long? {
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
