package com.footballmodel.app

import org.json.JSONObject
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** A fixture ID alone is never sufficient to settle or display a paper bet. */
internal object MatchIdentity {
    fun normalizedTeam(value: String): String =
        value.trim().replace(Regex("\\s+"), " ").lowercase(java.util.Locale.ROOT)

    fun matchDate(match: JSONObject): String =
        match.optString("utcDate").take(10).ifBlank {
            match.optString("dateEvent").take(10).ifBlank {
                match.optString("kickoff").take(10).ifBlank { match.optString("date").take(10) }
            }
        }

    fun betDate(bet: JSONObject): String =
        bet.optString("date").take(10).ifBlank {
            bet.optString("kickoff").take(10).ifBlank { bet.optString("utcDate").take(10) }
        }

    fun uniqueMatch(matches: List<JSONObject>?): JSONObject? = matches?.singleOrNull()

    private fun dateMillis(value: String): Long? {
        val parser = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val position = ParsePosition(0)
        val parsed = parser.parse(value, position) ?: return null
        return parsed.time.takeIf { position.index == value.length }
    }

    fun sameFixture(bet: JSONObject, match: JSONObject): Boolean {
        val home = normalizedTeam(bet.optString("home"))
        val away = normalizedTeam(bet.optString("away"))
        if (home.isBlank() || away.isBlank()) return false
        if (home != normalizedTeam(match.optString("home")) ||
            away != normalizedTeam(match.optString("away"))) return false
        val expectedDate = betDate(bet)
        val actualDate = matchDate(match)
        // Bet timestamps can be stored in local time while the feed uses UTC.
        // Permit a one-calendar-day boundary difference, but never a distant fixture.
        if (expectedDate.isBlank()) return true
        if (actualDate.isBlank()) return false
        if (expectedDate == actualDate) return true
        val expectedMillis = dateMillis(expectedDate) ?: return false
        val actualMillis = dateMillis(actualDate) ?: return false
        return kotlin.math.abs(expectedMillis - actualMillis) <= 86_400_000L
    }

    /**
     * Shared fixture resolver for foreground and background settlement.
     * Exact IDs are accepted only after teams/date validate; fallback matching
     * is permitted only when exactly one fixture satisfies the same identity rule.
     */
    fun buildLookup(feed: JSONObject): (JSONObject) -> JSONObject? {
        fun index(rows: Iterable<JSONObject>): Pair<HashMap<String, MutableList<JSONObject>>, HashMap<String, MutableList<JSONObject>>> {
            val byId = HashMap<String, MutableList<JSONObject>>()
            val byTeams = HashMap<String, MutableList<JSONObject>>()
            for (match in rows) {
                val id = match.optString("id").trim()
                if (id.isNotBlank()) byId.getOrPut(id) { mutableListOf() }.add(match)
                val home = normalizedTeam(match.optString("home"))
                val away = normalizedTeam(match.optString("away"))
                if (home.isNotBlank() && away.isNotBlank()) {
                    byTeams.getOrPut("$home|$away") { mutableListOf() }.add(match)
                }
            }
            return byId to byTeams
        }

        val currentRows = mutableListOf<JSONObject>()
        val competitions = feed.optJSONArray("competitions")
        if (competitions != null) for (i in 0 until competitions.length()) {
            val matches = competitions.optJSONObject(i)?.optJSONArray("matches") ?: continue
            for (j in 0 until matches.length()) {
                matches.optJSONObject(j)?.let(currentRows::add)
            }
        }
        val (currentById, currentByTeams) = index(currentRows)

        // Finished fixtures can leave the live competition list but remain in
        // evaluationMatches. Use this archive only when no current fixture matches.
        val archivedRows = mutableListOf<JSONObject>()
        val evaluations = feed.optJSONArray("evaluationMatches")
        if (evaluations != null) for (i in 0 until evaluations.length()) {
            evaluations.optJSONObject(i)?.let(archivedRows::add)
        }
        val (archiveById, archiveByTeams) = index(archivedRows)

        fun candidates(
            bet: JSONObject,
            byId: HashMap<String, MutableList<JSONObject>>,
            byTeams: HashMap<String, MutableList<JSONObject>>
        ): List<JSONObject>? {
            val home = normalizedTeam(bet.optString("home"))
            val away = normalizedTeam(bet.optString("away"))
            if (home.isBlank() || away.isBlank()) return null
            val targetId = bet.optString("matchId").trim()
            if (targetId.isNotBlank()) {
                val exact = byId[targetId].orEmpty().filter { sameFixture(bet, it) }
                if (exact.isNotEmpty()) return exact
            }
            val byTeam = byTeams["$home|$away"].orEmpty().filter { sameFixture(bet, it) }
            return byTeam.takeIf { it.isNotEmpty() }
        }

        return { bet ->
            val current = candidates(bet, currentById, currentByTeams)?.let(::uniqueMatch)
            val archived = candidates(bet, archiveById, archiveByTeams)?.let(::uniqueMatch)
            when {
                current == null -> archived
                archived == null -> current
                // A stale scheduled/current-feed row must not hide a confirmed
                // final result retained in the evaluation archive. Conversely,
                // current LIVE or current terminal data remains authoritative.
                FeedMerger.isLiveStatus(BetSettlement.matchStatus(current)) -> current
                BetSettlement.isFinalMatch(current) -> current
                BetSettlement.isFinalMatch(archived) -> archived
                else -> current
            }
        }
    }

}
