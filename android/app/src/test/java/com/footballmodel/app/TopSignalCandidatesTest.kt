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
}
