package com.footballmodel.app

/**
 * Single source of truth for paper-bet settlement, shared by the foreground UI
 * and background worker. Returns null for unsupported/ambiguous market keys so
 * the bet remains pending rather than being recorded as a false loss or push.
 */
internal object BetSettlement {
    /**
     * API-Sport scoreStatus.final is authoritative when the field is present.
     * Missing field keeps legacy feeds compatible; explicit false/null never settles.
     */
    fun isConfirmedFinal(status: String, scoreStatusFinalPresent: Boolean,
                         scoreStatusFinal: Boolean?): Boolean {
        val normalized = status.trim().uppercase(java.util.Locale.ROOT)
            .replace(Regex("[\\s-]+"), "_")
        val finished = normalized in setOf(
            "FINISHED", "FT", "FULL_TIME", "FULLTIME", "AET", "AFTER_EXTRA_TIME",
            "PEN", "AFTER_PENALTIES", "MATCH_FINISHED"
        )
        if (!finished) return false
        return if (scoreStatusFinalPresent) scoreStatusFinal == true else true
    }


    /** One canonical status resolver for all providers and both settlement paths. */
    fun matchStatus(match: org.json.JSONObject): String {
        val resolved = FeedMerger.resolveStatus(
            match.optString("status"),
            match.optString("statusShort"),
            match.optString("statusLong")
        )
        return if (FeedMerger.isTerminalStatus(resolved)) "FINISHED" else resolved
    }

    /** A final flag, when supplied, must explicitly confirm the result. */
    fun isFinalMatch(match: org.json.JSONObject): Boolean {
        val hasFinalFlag = match.has("scoreStatusFinal")
        val finalFlag = if (hasFinalFlag && !match.isNull("scoreStatusFinal"))
            match.optBoolean("scoreStatusFinal") else null
        return isConfirmedFinal(matchStatus(match), hasFinalFlag, finalFlag)
    }

    fun isSettledStatus(status: String): Boolean = status in setOf("WON", "LOST", "PUSH")

    /**
     * A previously settled local record is stale if its exact fixture is explicitly
     * scheduled/live again. Reopen only against a matched current fixture; scheduled
     * states additionally require a future kickoff to avoid reopening old matches.
     */
    fun isKickoffWithinReopenWindow(kickoffMillis: Long?, nowMillis: Long,
                                    graceMillis: Long = 6 * 60 * 60 * 1000L): Boolean {
        if (kickoffMillis == null || graceMillis < 0L) return false
        return kickoffMillis <= nowMillis && nowMillis - kickoffMillis <= graceMillis
    }

    fun shouldReopenSettledBet(currentStatus: String, matchStatus: String,
                               kickoffInFuture: Boolean,
                               kickoffRecentlyPassed: Boolean = false): Boolean {
        if (!isSettledStatus(currentStatus)) return false
        return when (matchStatus.trim().uppercase()) {
            "IN_PLAY", "LIVE", "PAUSED" -> true
            // A provider may briefly retain SCHEDULED at kickoff. Reopen a stale
            // settlement for a short window after the exact fixture's kickoff too.
            "SCHEDULED", "TIMED" -> kickoffInFuture || kickoffRecentlyPassed
            else -> false
        }
    }

    fun settledResult(
        currentStatus: String,
        matchStatus: String,
        scoreStatusFinalPresent: Boolean,
        scoreStatusFinal: Boolean?,
        homeGoals: Int?,
        awayGoals: Int?,
        marketKey: String
    ): String? {
        if (currentStatus != "PENDING" || homeGoals == null || awayGoals == null ||
            !isConfirmedFinal(matchStatus, scoreStatusFinalPresent, scoreStatusFinal)) return null
        return result(marketKey, homeGoals, awayGoals)
    }


    /** Mutates one bet only after the shared fixture and final-result gates pass. */
    fun settleBet(bet: org.json.JSONObject, match: org.json.JSONObject): Boolean {
        val hasFinalFlag = match.has("scoreStatusFinal")
        val finalFlag = if (hasFinalFlag && !match.isNull("scoreStatusFinal"))
            match.optBoolean("scoreStatusFinal") else null
        val homeScore = if (match.isNull("homeScore")) null else match.optInt("homeScore")
        val awayScore = if (match.isNull("awayScore")) null else match.optInt("awayScore")
        val result = settledResult(
            bet.optString("status"), matchStatus(match), hasFinalFlag, finalFlag,
            homeScore, awayScore, bet.optString("marketKey")
        ) ?: return false
        bet.put("status", result)
            .put("score", "$homeScore:$awayScore")
            .put("matchStatus", "FINISHED")
        return true
    }

    /**
     * Shared accumulator settlement. Every leg uses the exact same fixture resolver
     * and single-market settlement function as an ordinary bet.
     */
    fun settleCoupon(
        bet: org.json.JSONObject,
        findMatch: (org.json.JSONObject) -> org.json.JSONObject?
    ): Boolean {
        if (bet.optString("status") != "PENDING") return false
        val selections = bet.optJSONArray("selections") ?: return false
        if (selections.length() == 0) return false
        val beforeStatus = bet.optString("status")
        val beforeScores = bet.optString("couponScores")
        val beforeMatchStatus = bet.optString("matchStatus")
        val beforeOdds = bet.optDouble("odds", 1.0)
        var allSettled = true
        var lost = false
        var effectiveOdds = 1.0
        var validSelections = 0
        val scores = mutableListOf<String>()
        for (i in 0 until selections.length()) {
            val pick = selections.optJSONObject(i)
            if (pick == null) {
                allSettled = false
                continue
            }
            validSelections++
            val match = findMatch(pick)
            if (match == null || match.isNull("homeScore") || match.isNull("awayScore")) {
                allSettled = false
                continue
            }
            val scoreLabel = pick.optString("home") + " " + match.optInt("homeScore") +
                ":" + match.optInt("awayScore") + " " + pick.optString("away")
            if (isFinalMatch(match)) {
                val leg = org.json.JSONObject()
                    .put("status", "PENDING")
                    .put("marketKey", pick.optString("marketKey"))
                if (!settleBet(leg, match)) {
                    allSettled = false
                    continue
                }
                val result = leg.optString("status")
                scores.add(scoreLabel + " · ФИНАЛ")
                if (result == "LOST") lost = true
                if (result == "WON") effectiveOdds *= pick.optDouble("odds", 1.0)
            } else {
                allSettled = false
                val status = matchStatus(match)
                if (FeedMerger.isLiveStatus(status)) {
                    val phase = if (FeedMerger.isHalfTimeStatus(status)) " · ПЕРЕРЫВ" else " · LIVE"
                    scores.add(scoreLabel + phase)
                }
            }
        }
        if (validSelections != selections.length()) allSettled = false
        bet.put("couponScores", scores.joinToString(" · "))
        val anyLive = scores.any { it.contains("LIVE") || it.contains("ПЕРЕРЫВ") }
        bet.put("matchStatus", if (anyLive) "IN_PLAY" else if (allSettled) "FINISHED" else "SCHEDULED")
        if (lost) bet.put("status", "LOST")
        else if (allSettled) {
            bet.put("status", if (effectiveOdds > 1.0) "WON" else "PUSH")
            bet.put("odds", effectiveOdds)
        }
        return beforeStatus != bet.optString("status") ||
            beforeScores != bet.optString("couponScores") ||
            beforeMatchStatus != bet.optString("matchStatus") ||
            kotlin.math.abs(beforeOdds - bet.optDouble("odds", 1.0)) > 0.000001
    }

    fun result(marketKey: String, homeGoals: Int, awayGoals: Int): String? {
        if (homeGoals < 0 || awayGoals < 0) return null
        val total = homeGoals + awayGoals
        val direct = when (marketKey) {
            "1x" -> homeGoals >= awayGoals
            "x2" -> awayGoals >= homeGoals
            "12" -> homeGoals != awayGoals
            "1" -> homeGoals > awayGoals
            "x" -> homeGoals == awayGoals
            "2" -> awayGoals > homeGoals
            "bttsYes" -> homeGoals > 0 && awayGoals > 0
            "bttsNo" -> homeGoals == 0 || awayGoals == 0
            else -> null
        }
        if (direct != null) return if (direct) "WON" else "LOST"

        val totalMarket = Regex("^(over|under)(\\d{2,})$").matchEntire(marketKey)
        if (totalMarket != null) {
            val line = totalMarket.groupValues[2].toIntOrNull()?.div(10.0) ?: return null
            return compare(total.toDouble(), line, totalMarket.groupValues[1] == "over")
        }

        val teamMarket = Regex("^(home|away)(Over|Under)(\\d{2,})$").matchEntire(marketKey)
        if (teamMarket != null) {
            val line = teamMarket.groupValues[3].toIntOrNull()?.div(10.0) ?: return null
            val goals = if (teamMarket.groupValues[1] == "home") homeGoals else awayGoals
            return compare(goals.toDouble(), line, teamMarket.groupValues[2] == "Over")
        }

        val spread = Regex("^spread:(home|away):([+-]?\\d+(?:\\.\\d+)?)$").matchEntire(marketKey)
        if (spread != null) {
            val handicap = spread.groupValues[2].toDoubleOrNull() ?: return null
            // Quarter-goal handicaps require split-stake settlement, which this
            // history model cannot represent safely. Leave them pending.
            val quarterRemainder = kotlin.math.abs(handicap * 4.0 - kotlin.math.round(handicap * 4.0))
            val halfLineRemainder = kotlin.math.abs(handicap * 2.0 - kotlin.math.round(handicap * 2.0))
            if (quarterRemainder > 0.000001 || halfLineRemainder > 0.000001) return null
            val adjusted = if (spread.groupValues[1] == "home")
                homeGoals + handicap - awayGoals
            else awayGoals + handicap - homeGoals
            return when {
                adjusted > 0.000001 -> "WON"
                adjusted < -0.000001 -> "LOST"
                else -> "PUSH"
            }
        }
        return null
    }

    private fun compare(actual: Double, line: Double, over: Boolean): String =
        when {
            over && actual > line || !over && actual < line -> "WON"
            over && actual < line || !over && actual > line -> "LOST"
            else -> "PUSH"
        }
}
