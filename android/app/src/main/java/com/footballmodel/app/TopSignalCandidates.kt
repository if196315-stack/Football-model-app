package com.footballmodel.app

import org.json.JSONObject
import java.util.Locale

/**
 * Builds the common TOP market candidate set for foreground ranking and background alerts.
 * Existing signal objects win, but missing/invalid probabilities are filled from the
 * corresponding complete prediction field in exactly the same way in both paths.
 */
internal object TopSignalCandidates {
    fun collect(prediction: JSONObject, match: JSONObject): List<JSONObject> {
        val candidates = mutableListOf<JSONObject>()

        fun normalizedSide(signal: JSONObject): String =
            signal.optString("side").trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

        fun addCandidate(source: JSONObject) {
            val candidate = JSONObject(source.toString())
            val key = normalizedSide(candidate)
            if (key.isNotBlank() && candidates.none { normalizedSide(it) == key }) {
                candidates.add(candidate)
            }
        }

        prediction.optJSONObject("strongestSignal")?.let(::addCandidate)
        prediction.optJSONArray("signals")?.let { signals ->
            for (index in 0 until signals.length()) signals.optJSONObject(index)?.let(::addCandidate)
        }

        val rawMarkets = listOf(
            "1x" to "1X",
            "x2" to "X2",
            "bttsYes" to "ОЗ ДА",
            "over25" to "ТБ 2.5",
            "homeOver05" to "ИТБ 0.5 · ${match.optString("home")}",
            "homeOver15" to "ИТБ 1.5 · ${match.optString("home")}",
            "awayOver05" to "ИТБ 0.5 · ${match.optString("away")}",
            "awayOver15" to "ИТБ 1.5 · ${match.optString("away")}"
        )
        rawMarkets.forEach { (field, side) ->
            val probability = prediction.optDouble(field, Double.NaN)
            if (!probability.isFinite() || probability !in 0.0..1.0) return@forEach
            val key = side.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)
            val existing = candidates.firstOrNull { normalizedSide(it) == key }
            if (existing == null) {
                candidates.add(JSONObject().put("side", side).put("modelProbability", probability))
            } else if (!existing.optDouble("modelProbability", Double.NaN).isFinite() ||
                existing.optDouble("modelProbability", Double.NaN) !in 0.0..1.0) {
                existing.put("modelProbability", probability)
            }
        }
        // This explicitly approved fixture is restricted to one market only:
        // Hull City team total over 0.5. Do not expose its other candidate markets in TOP.
        if (match.optString("id") == "m_0KUwqs") {
            val awayTeam = match.optString("away").trim()
            val isHullCity = awayTeam.equals("Hull City", ignoreCase = true)
            if (!isHullCity) return emptyList()
            val allowedSide = "ИТБ 0.5 · $awayTeam"
                .replace(',', '.')
                .trim()
                .replace(Regex("\\s+"), " ")
                .lowercase(Locale.ROOT)
            return candidates.filter { candidate ->
                normalizedSide(candidate).replace(',', '.') == allowedSide
            }
        }
        return candidates
    }
}
