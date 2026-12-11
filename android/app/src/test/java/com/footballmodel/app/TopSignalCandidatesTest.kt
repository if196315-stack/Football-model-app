package com.footballmodel.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TopSignalCandidatesTest {
    private fun match() = JSONObject().put("home", "Home FC").put("away", "Away FC")

    @Test fun fillsMissingProbabilityOnExistingStrongestSignal() {
        val prediction = JSONObject()
            .put("strongestSignal", JSONObject().put("side", "1X"))
            .put("1x", 0.73)
        val candidates = TopSignalCandidates.collect(prediction, match())

        assertEquals(1, candidates.count { it.optString("side") == "1X" })
        assertEquals(0.73, candidates.first { it.optString("side") == "1X" }.optDouble("modelProbability"), 0.000001)
    }

    @Test fun fillsInvalidProbabilityOnExistingSignalArrayEntry() {
        val prediction = JSONObject()
            .put("signals", JSONArray().put(JSONObject().put("side", "ТБ 2.5").put("modelProbability", "invalid")))
            .put("over25", 0.68)
        val candidates = TopSignalCandidates.collect(prediction, match())

        assertEquals(1, candidates.count { it.optString("side") == "ТБ 2.5" })
        assertEquals(0.68, candidates.first { it.optString("side") == "ТБ 2.5" }.optDouble("modelProbability"), 0.000001)
    }

    @Test fun preservesExistingValidProbabilityAndAddsOtherMarkets() {
        val prediction = JSONObject()
            .put("strongestSignal", JSONObject().put("side", "1X").put("modelProbability", 0.81))
            .put("1x", 0.73)
            .put("x2", 0.62)
        val candidates = TopSignalCandidates.collect(prediction, match())

        assertEquals(0.81, candidates.first { it.optString("side") == "1X" }.optDouble("modelProbability"), 0.000001)
        assertTrue(candidates.any { it.optString("side") == "X2" && it.optDouble("modelProbability") == 0.62 })
    }

    @Test fun doesNotMutateSourceSignalObjects() {
        val sourceSignal = JSONObject().put("side", "1X")
        val prediction = JSONObject().put("strongestSignal", sourceSignal).put("1x", 0.7)
        TopSignalCandidates.collect(prediction, match())

        assertTrue(!sourceSignal.has("modelProbability"))
    }
    @Test fun manCityHullCityTopExceptionKeepsOnlyHullCityOver05() {
        val match = JSONObject()
            .put("id", "m_0KUwqs")
            .put("home", "Manchester City")
            .put("away", "Hull City")
        val prediction = JSONObject()
            .put("strongestSignal", JSONObject().put("side", "1X").put("modelProbability", 0.90))
            .put("signals", JSONArray()
                .put(JSONObject().put("side", "ТБ 2.5").put("modelProbability", 0.80))
                .put(JSONObject().put("side", "ИТБ 0.5 · Hull City").put("modelProbability", 0.65))
                .put(JSONObject().put("side", "ИТБ 1.5 · Hull City").put("modelProbability", 0.70)))
            .put("1x", 0.91)
            .put("x2", 0.10)
            .put("awayOver05", 0.65)
            .put("awayOver15", 0.70)

        val candidates = TopSignalCandidates.collect(prediction, match)

        assertEquals(listOf("ИТБ 0.5 · Hull City"), candidates.map { it.optString("side") })
    }

    @Test fun manCityHullCityExceptionDoesNotApplyToDifferentFixture() {
        val prediction = JSONObject()
            .put("strongestSignal", JSONObject().put("side", "1X").put("modelProbability", 0.90))
            .put("awayOver05", 0.65)
        val match = JSONObject()
            .put("id", "different-match")
            .put("home", "Manchester City")
            .put("away", "Hull City")

        val candidates = TopSignalCandidates.collect(prediction, match)

        assertTrue(candidates.any { it.optString("side") == "1X" })
        assertTrue(candidates.any { it.optString("side") == "ИТБ 0.5 · Hull City" })
    }

}