package com.footballmodel.app

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt
import java.text.Normalizer

/**
 * Bridges backend UEFA paperSignals into the app's persistent Bets history.
 * The feed/archive is authoritative for these paper-only entries; importing is
 * idempotent and updates a matching pending local row instead of duplicating it.
 */
internal object UefaPaperBetImporter {
    private const val SETTLED_PAPER_STAKE_RUB = TopBetStakeMigration.STANDARD_STAKE_RUB
    // Compile ICU-backed regexes once; normalizeText is called repeatedly while
    // scanning imported bets and feed fixtures on the main thread.
    private val combiningMarksRegex = Regex("\\p{Mn}+")
    private val nonAlphaNumericRegex = Regex("[^a-z0-9]+")
    private val excludedPaperSignalIds = setOf("a479aac3d5a7864b151b", "3fb2b309c84e0dafad4f", "c3b279f109074fcbbf0c", "28ecfccda8f24626566b", "a4492587108500498f80", "865839eb433e43cd854d", "f1fba97b5a003a622528", "d23779ab177afc4ee37f", "16998bfe36cf27b25488", "6e819e3d7241a187e90b", "49b06e91a7cdf8f8d5f7", "cccf6eeab148e7fa93c1", "cc5974e18a0d3dac1d31", "1764459527a687260408", "96fdf99e060263db4b46", "287e91d9779c510cd458", "d6d6a3fb0afcea50c5d5", "c21445264fae412d3fe4", "5de14027cb524ab68011")

    fun sync(bets: JSONArray, feed: JSONObject): Boolean {
        var changed = removeExcludedPaperRows(bets)
        changed = deduplicateImportedRows(bets) || changed
        val bySignalId = HashMap<String, JSONObject>()
        for (i in 0 until bets.length()) {
            val bet = bets.optJSONObject(i) ?: continue
            val signalId = bet.optString("paperSignalId").ifBlank {
                bet.optString("id").removePrefix("UEFA_PAPER:")
                    .takeIf { bet.optString("id").startsWith("UEFA_PAPER:") }.orEmpty()
            }
            if (signalId.isNotBlank() && isImportedPaperRow(bet)) bySignalId[signalId] = bet
        }

        val competitions = feed.optJSONArray("competitions") ?: return false
        for (competitionIndex in 0 until competitions.length()) {
            val competition = competitions.optJSONObject(competitionIndex) ?: continue
            val matches = competition.optJSONArray("matches") ?: continue
            for (matchIndex in 0 until matches.length()) {
                val match = matches.optJSONObject(matchIndex) ?: continue
                val matchId = match.optString("id").trim()
                if (matchId.isBlank()) continue
                val signals = match.optJSONArray("paperSignals") ?: continue
                for (signalIndex in 0 until signals.length()) {
                    val signal = signals.optJSONObject(signalIndex) ?: continue
                    val signalId = signal.optString("signal_id").trim()
                    if (signalId.isBlank() || signalId in excludedPaperSignalIds) continue
                    val marketKey = marketKey(signal) ?: continue
                    val odds = signal.optDouble("price", Double.NaN)
                    val probability = signal.optDouble("model_probability", Double.NaN)
                    if (!odds.isFinite() || odds < 1.50 ||
                        !probability.isFinite() || probability < 0.60) continue

                    val matchStatus = match.optString("status").trim().uppercase()
                    val homeScore = if (match.isNull("homeScore")) null else match.optInt("homeScore")
                    val awayScore = if (match.isNull("awayScore")) null else match.optInt("awayScore")
                    val result = when (signal.optString("result").trim().uppercase()) {
                        "WIN", "WON" -> "WON"
                        "LOSS", "LOST" -> "LOST"
                        "PUSH" -> "PUSH"
                        else -> if (BetSettlement.isConfirmedFinal(
                                matchStatus, match.has("scoreStatusFinal"),
                                if (match.has("scoreStatusFinal") && !match.isNull("scoreStatusFinal"))
                                    match.optBoolean("scoreStatusFinal") else null
                            ) && homeScore != null && awayScore != null
                        ) BetSettlement.result(marketKey, homeScore, awayScore) else null
                    }
                    val desiredStatus = result ?: "PENDING"
                    val score = if (homeScore != null && awayScore != null) "$homeScore:$awayScore" else ""
                    val existing = bySignalId[signalId] ?: findMatchingBet(bets, match, marketKey, odds)

                    if (existing != null) {
                        var rowChanged = false
                        if (existing.optString("paperSignalId") != signalId) {
                            existing.put("paperSignalId", signalId)
                            rowChanged = true
                        }
                        if (existing.optString("matchId") != matchId) {
                            existing.put("matchId", matchId)
                            rowChanged = true
                        }
                        for ((field, value) in listOf(
                            "home" to match.optString("home"),
                            "away" to match.optString("away"),
                            "date" to match.optString("utcDate"),
                            "kickoff" to match.optString("utcDate")
                        )) {
                            if (existing.optString(field).isBlank() && value.isNotBlank()) {
                                existing.put(field, value)
                                rowChanged = true
                            }
                        }
                        if (existing.optString("status") == "PENDING" &&
                            desiredStatus != "PENDING") {
                            existing.put("status", desiredStatus)
                                .put("matchStatus", matchStatus)
                                .put("score", score)
                                .put("paperProfitUnits", signal.optDouble("profit_units", 0.0))
                                .put("settledAt", signal.optString("settled_at"))
                            rowChanged = true
                        }
                        // Imported UEFA paper signals use the same fixed 1,000 RUB TOP stake as the historical archive.
                        // This branch only runs for paper-tagged/imported rows.
                        if (isImportedPaperRow(existing)) {
                            if (existing.optString("source") != "UEFA_PAPER") {
                                existing.put("source", "UEFA_PAPER")
                                rowChanged = true
                            }
                            if (existing.optDouble("stake", Double.NaN) != SETTLED_PAPER_STAKE_RUB) {
                                existing.put("stake", SETTLED_PAPER_STAKE_RUB)
                                rowChanged = true
                            }
                        }
                        if (rowChanged) changed = true
                        bySignalId[signalId] = existing
                        continue
                    }

                    val side = marketLabel(signal, match)
                    val imported = JSONObject()
                        .put("id", "UEFA_PAPER:$signalId")
                        .put("paperSignalId", signalId)
                        .put("source", "UEFA_PAPER")
                        .put("paperOnly", true)
                        .put("status", desiredStatus)
                        .put("matchId", matchId)
                        .put("league", competition.optString("name").ifBlank { competition.optString("code") })
                        .put("date", match.optString("utcDate"))
                        .put("kickoff", match.optString("utcDate"))
                        .put("home", match.optString("home"))
                        .put("away", match.optString("away"))
                        .put("market", side)
                        .put("marketKey", marketKey)
                        .put("odds", odds)
                        .put("stake", SETTLED_PAPER_STAKE_RUB)
                        .put("probability", signal.optDouble("model_probability", 0.0))
                        .put("matchStatus", matchStatus)
                        .put("score", score)
                        .put("paperProfitUnits", signal.optDouble("profit_units", 0.0))
                        .put("createdAt", System.currentTimeMillis())
                    if (desiredStatus != "PENDING") {
                        imported.put("settledAt", signal.optString("settled_at"))
                    }
                    bets.put(imported)
                    bySignalId[signalId] = imported
                    changed = true
                }
            }
        }
        changed = deduplicateImportedRows(bets) || changed
        changed = removeLegacyPaperSignalDuplicates(bets, feed) || changed
        return changed
    }

    private fun removeExcludedPaperRows(bets: JSONArray): Boolean {
        val removeIndices = ArrayList<Int>()
        for (i in 0 until bets.length()) {
            val bet = bets.optJSONObject(i) ?: continue
            val signalId = bet.optString("paperSignalId")
            val id = bet.optString("id")
            val excluded = signalId in excludedPaperSignalIds ||
                id in excludedPaperSignalIds.map { "UEFA_PAPER:$it" } ||
                (bet.optString("matchId") == "m_1WLVGt" &&
                    bet.optString("marketKey") == "bttsYes" &&
                    (bet.optString("source") == "UEFA_PAPER" || bet.optBoolean("paperOnly")))
            if (excluded) removeIndices.add(i)
        }
        for (index in removeIndices.sortedDescending()) bets.remove(index)
        return removeIndices.isNotEmpty()
    }

    private fun findMatchingBet(bets: JSONArray, match: JSONObject, marketKey: String,
                                odds: Double): JSONObject? {
        val fixture = fixtureTeamsKey(match)
        val matchId = match.optString("id").trim()
        fun sameFixture(bet: JSONObject): Boolean =
            (matchId.isNotBlank() && bet.optString("matchId") == matchId) ||
                fixtureTeamsKey(bet) == fixture
        for (i in 0 until bets.length()) {
            val bet = bets.optJSONObject(i) ?: continue
            if (!isImportedPaperRow(bet) ||
                !sameFixture(bet) ||
                canonicalMarketKey(bet.optString("marketKey")) != canonicalMarketKey(marketKey)) continue
            val existingOdds = bet.optDouble("odds", Double.NaN)
            if (existingOdds.isFinite() && abs(existingOdds - odds) < 0.005) return bet
        }
        // Re-issued paper signals may carry refreshed odds. Reuse the imported
        // row for the same fixture + market rather than creating a duplicate.
        for (i in 0 until bets.length()) {
            val bet = bets.optJSONObject(i) ?: continue
            if (isImportedPaperRow(bet) &&
                sameFixture(bet) &&
                canonicalMarketKey(bet.optString("marketKey")) == canonicalMarketKey(marketKey)) return bet
        }
        return null
    }

    private fun isImportedPaperRow(bet: JSONObject): Boolean =
        bet.optString("source") == "UEFA_PAPER" ||
            bet.optString("id").startsWith("UEFA_PAPER:") ||
            bet.optBoolean("paperOnly") ||
            bet.optString("paperSignalId").isNotBlank()

    private fun deduplicateImportedRows(bets: JSONArray): Boolean {
        val keeperByKey = LinkedHashMap<String, JSONObject>()
        val removeIndices = ArrayList<Int>()
        var changed = false
        for (i in 0 until bets.length()) {
            val bet = bets.optJSONObject(i) ?: continue
            if (!isImportedPaperRow(bet)) continue
            if (bet.optString("source") != "UEFA_PAPER") {
                bet.put("source", "UEFA_PAPER")
                changed = true
            }
            val rawMarketKey = bet.optString("marketKey").ifBlank { normalizeText(bet.optString("market")) }
            val marketKey = canonicalMarketKey(rawMarketKey)
            if (marketKey.isBlank()) continue
            if (rawMarketKey != marketKey) {
                bet.put("marketKey", marketKey)
                changed = true
            }
            val key = "${fixtureTeamsKey(bet)}|$marketKey"
            val keeper = keeperByKey[key]
            if (keeper == null) {
                keeperByKey[key] = bet
                continue
            }
            val currentSettled = BetSettlement.isSettledStatus(bet.optString("status"))
            val keeperSettled = BetSettlement.isSettledStatus(keeper.optString("status"))
            if (currentSettled && !keeperSettled) {
                val keeperIndex = (0 until bets.length()).firstOrNull {
                    bets.optJSONObject(it) === keeper
                }
                if (keeperIndex != null) removeIndices.add(keeperIndex)
                keeperByKey[key] = bet
            } else {
                removeIndices.add(i)
            }
        }
        for (index in removeIndices.sortedDescending()) bets.remove(index)
        return changed || removeIndices.isNotEmpty()
    }

    private fun removeLegacyPaperSignalDuplicates(bets: JSONArray, feed: JSONObject): Boolean {
        val paperKeys = HashSet<String>()
        val competitions = feed.optJSONArray("competitions") ?: return false
        for (ci in 0 until competitions.length()) {
            val competition = competitions.optJSONObject(ci) ?: continue
            val matches = competition.optJSONArray("matches") ?: continue
            for (mi in 0 until matches.length()) {
                val match = matches.optJSONObject(mi) ?: continue
                val matchKey = fixtureTeamsKey(match)
                val signals = match.optJSONArray("paperSignals") ?: continue
                for (si in 0 until signals.length()) {
                    val signal = signals.optJSONObject(si) ?: continue
                    val market = marketKey(signal) ?: continue
                    paperKeys.add("$matchKey|$market")
                }
            }
        }
        if (paperKeys.isEmpty()) return false
        val remove = ArrayList<Int>()
        for (i in 0 until bets.length()) {
            val bet = bets.optJSONObject(i) ?: continue
            if (!bet.optString("source").equals("AI_MANUAL", true)) continue
            val market = canonicalMarketKey(bet.optString("marketKey"))
            if (market.isBlank() || "${fixtureTeamsKey(bet)}|$market" !in paperKeys) continue
            val matchId = bet.optString("matchId")
            val legacyPaperId = matchId.isNotBlank() &&
                bet.optString("id").startsWith("AI_MANUAL:$matchId:$market:")
            val taggedPaper = bet.optBoolean("paperOnly") || bet.optString("paperSignalId").isNotBlank()
            // Older builds recorded a paper-only recommendation as AI_MANUAL and omitted its marker.
            if (taggedPaper || (legacyPaperId && bet.optDouble("stake", Double.NaN) <= 1.0001)) {
                remove.add(i)
            }
        }
        for (index in remove.sortedDescending()) bets.remove(index)
        return remove.isNotEmpty()
    }

    private fun fixtureTeamsKey(row: JSONObject): String {
        val home = normalizeText(row.optString("home"))
        val away = normalizeText(row.optString("away"))
        return if (home.isNotBlank() && away.isNotBlank()) "$home|$away"
            else fixtureKey(row)
    }

    private fun fixtureKey(row: JSONObject): String {
        val home = normalizeText(row.optString("home"))
        val away = normalizeText(row.optString("away"))
        val date = row.optString("date").ifBlank {
            row.optString("kickoff").ifBlank { row.optString("utcDate") }
        }.take(10)
        if (home.isNotBlank() && away.isNotBlank() && date.isNotBlank()) {
            return "$home|$away|$date"
        }
        return row.optString("matchId").trim().ifBlank { row.optString("id").trim() }
    }

    private fun canonicalMarketKey(key: String): String = when (key.trim()) {
        "homeOver5" -> "homeOver05"
        "awayOver5" -> "awayOver05"
        "over5" -> "over05"
        else -> key.trim()
    }

    private fun normalizeText(value: String): String = Normalizer.normalize(
        value.trim().lowercase(java.util.Locale.ROOT), Normalizer.Form.NFD
    ).replace(combiningMarksRegex, "")
        .replace(nonAlphaNumericRegex, " ")
        .trim()

    private fun marketKey(signal: JSONObject): String? {
        val point = signal.optDouble("point", Double.NaN)
        val line = if (point.isFinite()) (point * 10.0).roundToInt() else return when (signal.optString("market")) {
            "btts" -> if (signal.optString("outcome") == "yes") "bttsYes" else "bttsNo"
            "double_chance" -> when (signal.optString("outcome")) {
                "1x" -> "1x"
                "x2" -> "x2"
                else -> null
            }
            else -> null
        }
        val lineKey = if (line in 0..9) "0$line" else line.toString()
        return when (signal.optString("market")) {
            "btts" -> if (signal.optString("outcome") == "yes") "bttsYes" else "bttsNo"
            "double_chance" -> when (signal.optString("outcome")) {
                "1x" -> "1x"
                "x2" -> "x2"
                else -> null
            }
            "match_total_over" -> "over$lineKey"
            "team_total_over" -> when (signal.optString("team")) {
                "home" -> "homeOver$lineKey"
                "away" -> "awayOver$lineKey"
                else -> null
            }
            else -> null
        }
    }

    private fun marketLabel(signal: JSONObject, match: JSONObject): String = when (signal.optString("market")) {
        "btts" -> if (signal.optString("outcome") == "yes") "Обе забьют — Да" else "Обе забьют — Нет"
        "double_chance" -> if (signal.optString("outcome") == "1x") "1X" else "X2"
        "match_total_over" -> "ТБ ${signal.optDouble("point")}"
        "team_total_over" -> {
            val team = if (signal.optString("team") == "home") match.optString("home") else match.optString("away")
            "ИТБ ${signal.optDouble("point")} · $team"
        }
        else -> signal.optString("market")
    }
}