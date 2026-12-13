package com.footballmodel.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TopBetStakeMigrationTest {
    @Test fun normalizesSettledAndOpenTopBetsButLeavesOtherSourcesUntouched() {
        val settled = JSONObject().put("source", "AI_MANUAL").put("status", "WON").put("stake", 25)
        val openPaper = JSONObject().put("source", "UEFA_PAPER").put("status", "PENDING").put("stake", 25)
        val alreadyCorrect = JSONObject().put("source", "AI_MANUAL").put("status", "LOST").put("stake", 1000)
        val ordinary = JSONObject().put("source", "MANUAL").put("status", "PENDING").put("stake", 25)
        val automatic = JSONObject().put("source", "AI_AUTO").put("status", "PENDING").put("stake", 25)
        val bets = JSONArray().put(settled).put(openPaper).put(alreadyCorrect).put(ordinary).put(automatic)

        assertTrue(TopBetStakeMigration.normalize(bets))
        assertEquals(1000.0, settled.optDouble("stake"), 0.0)
        assertEquals(1000.0, openPaper.optDouble("stake"), 0.0)
        assertEquals(1000.0, alreadyCorrect.optDouble("stake"), 0.0)
        assertEquals(25.0, ordinary.optDouble("stake"), 0.0)
        assertEquals(25.0, automatic.optDouble("stake"), 0.0)
        assertFalse(TopBetStakeMigration.normalize(bets))
    }

    @Test fun recognizesLegacyPaperRowsEvenWhenSourceWasNotMigrated() {
        val legacy = JSONObject().put("id", "UEFA_PAPER:signal-1").put("stake", 25)
        assertTrue(TopBetStakeMigration.normalize(JSONArray().put(legacy)))
        assertEquals(1000.0, legacy.optDouble("stake"), 0.0)
    }
}
