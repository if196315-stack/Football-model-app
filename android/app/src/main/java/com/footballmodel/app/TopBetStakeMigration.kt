package com.footballmodel.app

import org.json.JSONArray
import java.util.Locale

/** Normalizes every recorded TOP paper bet to the requested 1,000 RUB flat stake. */
internal object TopBetStakeMigration {
    const val STANDARD_STAKE_RUB = 1000.0

    fun normalize(bets: JSONArray): Boolean {
        var changed = false
        for (index in 0 until bets.length()) {
            val bet = bets.optJSONObject(index) ?: continue
            val source = bet.optString("source").trim().uppercase(Locale.ROOT)
            val isTopBet = source == "AI_MANUAL" || source == "UEFA_PAPER" ||
                bet.optBoolean("paperOnly") || bet.optString("paperSignalId").isNotBlank() ||
                bet.optString("id").startsWith("UEFA_PAPER:")
            if (!isTopBet) continue
            if (bet.optDouble("stake", Double.NaN) != STANDARD_STAKE_RUB) {
                bet.put("stake", STANDARD_STAKE_RUB)
                changed = true
            }
        }
        return changed
    }
}
