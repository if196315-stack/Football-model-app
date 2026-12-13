package com.footballmodel.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UefaPaperBetImporterTest {
    private fun feed(status: String = "FINISHED", result: String = "WIN"): JSONObject =
        JSONObject(
            """
            {
              "competitions": [{
                "code": "UCL",
                "name": "Лига чемпионов УЕФА",
                "matches": [{
                  "id": "m_18IfVI",
                  "utcDate": "2026-11-25T17:45:00Z",
                  "home": "Sabah FK",
                  "away": "Barcelona",
                  "status": "$status",
                  "scoreStatusFinal": true,
                  "homeScore": 1,
                  "awayScore": 4,
                  "paperSignals": [{
                    "signal_id": "890b9b6096346575331f",
                    "market": "btts",
                    "outcome": "yes",
                    "price": 1.58,
                    "model_probability": 0.72350051,
                    "result": "$result",
                    "profit_units": 0.58,
                    "status": "SETTLED",
                    "settled_at": "2026-11-25T20:08:56Z"
                  }]
                }]
              }]
            }
            """.trimIndent()
        )

    @Test fun preservesManualAtleticoVikingBttsLossWhileRemovingDuplicatePaperRow() {
        val signalId = "a479aac3d5a7864b151b"
        val bets = JSONArray()
            .put(JSONObject().put("id", "AI_MANUAL:m_1WLVGt:bttsYes:1795608397977")
                .put("source", "AI_MANUAL").put("matchId", "m_1WLVGt")
                .put("marketKey", "bttsYes").put("status", "LOST").put("stake", 25.0))
            .put(JSONObject().put("id", "UEFA_PAPER:$signalId")
                .put("paperSignalId", signalId).put("source", "UEFA_PAPER")
                .put("paperOnly", true).put("matchId", "m_1WLVGt")
                .put("marketKey", "bttsYes").put("status", "LOST").put("stake", 25.0))
        val feed = JSONObject(
            """
            {"competitions":[{"code":"UCL","name":"ЛЧ","matches":[{
              "id":"m_1WLVGt","utcDate":"2026-11-25T20:00:00Z",
              "home":"Atlético Madrid","away":"Viking","status":"FINISHED",
              "scoreStatusFinal":true,"homeScore":2,"awayScore":0,
              "paperSignals":[{"signal_id":"$signalId","market":"btts","outcome":"yes",
                "price":2.13,"model_probability":0.64879606,"result":"LOSS","status":"SETTLED"}]
            }]}]}
            """.trimIndent()
        )
        assertTrue(UefaPaperBetImporter.sync(bets, feed))
        assertEquals(1, bets.length())
        assertEquals("AI_MANUAL:m_1WLVGt:bttsYes:1795608397977", bets.getJSONObject(0).getString("id"))
        assertEquals("LOST", bets.getJSONObject(0).getString("status"))
        assertFalse(UefaPaperBetImporter.sync(bets, feed))
        assertEquals(1, bets.length())
    }

    @Test fun retiredUnsupportedTopSignalsAreRemovedAndNeverReimported() {
        val retiredIds = listOf("c3b279f109074fcbbf0c", "28ecfccda8f24626566b")
        val bets = JSONArray()
        for (signalId in retiredIds) {
            bets.put(JSONObject()
                .put("id", "UEFA_PAPER:$signalId")
                .put("paperSignalId", signalId)
                .put("source", "UEFA_PAPER")
                .put("paperOnly", true)
                .put("matchId", "m_1NQ9Kt")
                .put("status", "PENDING")
                .put("marketKey", if (signalId == retiredIds[0]) "over35" else "homeOver25")
                .put("stake", 25.0))
        }
        val feed = JSONObject(
            """
            {"competitions":[{"code":"UEL","name":"ЛЕ","matches":[{
              "id":"m_1NQ9Kt","utcDate":"2026-11-26T18:00:00Z",
              "home":"Union St.Gilloise","away":"Lech Poznań","status":"SCHEDULED",
              "paperSignals":[
                {"signal_id":"c3b279f109074fcbbf0c","market":"match_total_over","point":3.5,"price":2.11},
                {"signal_id":"28ecfccda8f24626566b","market":"team_total_over","point":2.5,"team":"home","price":2.16}
              ]
            }]}]}
            """.trimIndent()
        )
        assertTrue(UefaPaperBetImporter.sync(bets, feed))
        assertEquals(0, bets.length())
        assertFalse(UefaPaperBetImporter.sync(bets, feed))
        assertEquals(0, bets.length())
    }

    @Test fun permanentlyRemovesBodoGlimtLowOddsLossAndNeverReimportsIt() {
        val signalId = "1764459527a687260408"
        val bets = JSONArray().put(JSONObject()
            .put("id", "UEFA_PAPER:$signalId").put("paperSignalId", signalId)
            .put("source", "UEFA_PAPER").put("paperOnly", true)
            .put("matchId", "m_0yKeRt").put("marketKey", "awayOver05")
            .put("odds", 1.24).put("status", "LOST").put("stake", 25.0))
        val feed = JSONObject(
            """
            {"competitions":[{"code":"UCL","name":"ЛЧ","matches":[{
              "id":"m_0yKeRt","utcDate":"2026-11-24T17:45:00Z",
              "home":"Bodø/Glimt","away":"LASK","status":"FINISHED",
              "homeScore":1,"awayScore":0,
              "paperSignals":[{"signal_id":"$signalId","market":"team_total_over",
                "point":0.5,"team":"away","price":1.24,"result":"LOSS"}]
            }]}]}
            """.trimIndent()
        )
        assertTrue(UefaPaperBetImporter.sync(bets, feed))
        assertEquals(0, bets.length())
        assertFalse(UefaPaperBetImporter.sync(bets, feed))
        assertEquals(0, bets.length())
    }

    @Test fun importsSettledUefaPaperSignalIntoCompletedHistory() {
        val bets = JSONArray()
        assertTrue(UefaPaperBetImporter.sync(bets, feed()))
        assertEquals(1, bets.length())
        val bet = bets.getJSONObject(0)
        assertEquals("UEFA_PAPER:890b9b6096346575331f", bet.getString("id"))
        assertEquals("UEFA_PAPER", bet.getString("source"))
        assertEquals("WON", bet.getString("status"))
        assertEquals("bttsYes", bet.getString("marketKey"))
        assertEquals("Обе забьют — Да", bet.getString("market"))
        assertEquals(1.58, bet.getDouble("odds"), 0.0001)
        assertEquals(1000.0, bet.getDouble("stake"), 0.0001)
        assertEquals(580.0, bet.getDouble("stake") * (bet.getDouble("odds") - 1.0), 0.0001)
        assertEquals("1:4", bet.getString("score"))
        assertTrue(BetSettlement.isSettledStatus(bet.getString("status")))
    }

    @Test fun updatesMatchingPendingLocalBetInsteadOfCreatingDuplicate() {
        val bets = JSONArray().put(
            JSONObject()
                .put("id", "local-bet")
                .put("source", "AI_MANUAL")
                .put("status", "PENDING")
                .put("matchId", "m_18IfVI")
                .put("marketKey", "bttsYes")
                .put("odds", 1.58)
                .put("stake", 7.0)
        )
        assertTrue(UefaPaperBetImporter.sync(bets, feed()))
        assertEquals(2, bets.length())
        val manual = bets.getJSONObject(0)
        assertEquals(7.0, manual.getDouble("stake"), 0.0001)
        assertEquals("local-bet", manual.getString("id"))
        assertEquals("PENDING", manual.getString("status"))
        val imported = bets.getJSONObject(1)
        assertEquals("UEFA_PAPER", imported.getString("source"))
        assertEquals(1000.0, imported.getDouble("stake"), 0.0001)
        assertEquals("WON", imported.getString("status"))
    }

    @Test fun migratesPreviouslyImportedSettledPaperRowsToOneThousandRubles() {
        val bets = JSONArray().put(
            JSONObject()
                .put("id", "UEFA_PAPER:890b9b6096346575331f")
                .put("paperSignalId", "890b9b6096346575331f")
                .put("source", "UEFA_PAPER")
                .put("status", "WON")
                .put("stake", 1.0)
                .put("odds", 1.58)
        )
        assertTrue(UefaPaperBetImporter.sync(bets, feed()))
        assertEquals(1000.0, bets.getJSONObject(0).getDouble("stake"), 0.0001)
        assertFalse(UefaPaperBetImporter.sync(bets, feed()))
    }

    @Test fun permanentlyExcludedDuplicatePaperSignalsAreRemoved() {
        val ids = listOf("a4492587108500498f80", "865839eb433e43cd854d", "f1fba97b5a003a622528", "d23779ab177afc4ee37f", "16998bfe36cf27b25488", "6e819e3d7241a187e90b", "49b06e91a7cdf8f8d5f7", "cccf6eeab148e7fa93c1", "cc5974e18a0d3dac1d31", "287e91d9779c510cd458", "d6d6a3fb0afcea50c5d5", "c21445264fae412d3fe4", "5de14027cb524ab68011")
        val bets = JSONArray()
        ids.forEach { signalId ->
            bets.put(JSONObject().put("id", "UEFA_PAPER:$signalId")
                .put("paperSignalId", signalId).put("source", "UEFA_PAPER")
                .put("status", "PENDING").put("matchId", "duplicate-fixture")
                .put("marketKey", "x2").put("odds", 1.56))
        }
        val emptyFeed = JSONObject().put("competitions", JSONArray())
        assertTrue(UefaPaperBetImporter.sync(bets, emptyFeed))
        assertEquals(0, bets.length())
    }


    @Test fun doesNotImportPaperSignalsBelowMinimumOdds() {
        val bets = JSONArray()
        val feed = JSONObject(
            """{"competitions":[{"code":"UCL","name":"ЛЧ","matches":[{
              "id":"low-odds-fixture","home":"Home","away":"Away","status":"SCHEDULED",
              "paperSignals":[{"signal_id":"low-odds-signal","market":"double_chance",
                "outcome":"1x","price":1.49,"model_probability":0.80,"result":""}]
            }]}]}"""
        )
        assertFalse(UefaPaperBetImporter.sync(bets, feed))
        assertEquals(0, bets.length())
    }

    @Test fun importIsIdempotentAndDoesNotReopenSettledRows() {
        val bets = JSONArray()
        assertTrue(UefaPaperBetImporter.sync(bets, feed()))
        assertFalse(UefaPaperBetImporter.sync(bets, feed()))
        assertEquals(1, bets.length())
        assertEquals("WON", bets.getJSONObject(0).getString("status"))
    }


    @Test fun collapsesDuplicateImportedRowsWhenOddsHaveChanged() {
        val bets = JSONArray()
            .put(JSONObject().put("id", "UEFA_PAPER:old-pending").put("source", "UEFA_PAPER")
                .put("status", "PENDING").put("matchId", "m_18IfVI").put("marketKey", "bttsYes")
                .put("odds", 1.56).put("stake", 1.0))
            .put(JSONObject().put("id", "UEFA_PAPER:old-settled").put("source", "UEFA_PAPER")
                .put("status", "WON").put("matchId", "m_18IfVI").put("marketKey", "bttsYes")
                .put("odds", 1.63).put("stake", 25.0))
        assertTrue(UefaPaperBetImporter.sync(bets, feed()))
        assertEquals(1, bets.length())
        assertEquals("WON", bets.getJSONObject(0).getString("status"))
        assertEquals(1000.0, bets.getJSONObject(0).getDouble("stake"), 0.0001)
    }

    @Test fun refreshedOddsReuseExistingImportedRowInsteadOfAddingAnother() {
        val existing = JSONObject().put("id", "UEFA_PAPER:old-signal").put("source", "UEFA_PAPER")
            .put("status", "PENDING").put("matchId", "m_18IfVI").put("marketKey", "bttsYes")
            .put("odds", 1.56).put("stake", 1.0)
        val bets = JSONArray().put(existing)
        assertTrue(UefaPaperBetImporter.sync(bets, feed()))
        assertEquals(1, bets.length())
        assertEquals(1.56, bets.getJSONObject(0).getDouble("odds"), 0.0001)
    }


    @Test fun migratesAndDeduplicatesLegacyRowsIdentifiedByUefaPaperId() {
        val bets = JSONArray()
            .put(JSONObject().put("id", "UEFA_PAPER:old-a").put("status", "PENDING")
                .put("matchId", "m_18IfVI").put("marketKey", "bttsYes").put("odds", 1.56).put("stake", 1.0))
            .put(JSONObject().put("id", "UEFA_PAPER:old-b").put("status", "WON")
                .put("matchId", "m_18IfVI").put("marketKey", "bttsYes").put("odds", 1.58).put("stake", 1.0))
        assertTrue(UefaPaperBetImporter.sync(bets, feed()))
        assertEquals(1, bets.length())
        val kept = bets.getJSONObject(0)
        assertEquals("UEFA_PAPER", kept.getString("source"))
        assertEquals("WON", kept.getString("status"))
        assertEquals(1000.0, kept.getDouble("stake"), 0.0001)
    }

    @Test fun removesLegacyOneRubTopCardWhenSamePaperSignalIsImported() {
        val bets = JSONArray()
            .put(JSONObject().put("id", "AI_MANUAL:m_18IfVI:awayOver05:1700000000000")
                .put("source", "AI_MANUAL").put("status", "PENDING")
                .put("matchId", "m_18IfVI").put("marketKey", "awayOver05")
                .put("home", "Sabah FK").put("away", "Barcelona")
                .put("date", "2026-11-26T01:45:00+08:00").put("stake", 1.0).put("odds", 1.56))
            .put(JSONObject().put("id", "UEFA_PAPER:old-paper").put("source", "UEFA_PAPER")
                .put("status", "PENDING").put("matchId", "old-feed-id").put("marketKey", "awayOver5")
                .put("home", "Sabah FK").put("away", "Barcelona")
                .put("date", "2026-11-25T17:45:00Z").put("stake", 25.0).put("odds", 1.58))
        assertTrue(UefaPaperBetImporter.sync(bets, feedWithAwayTeamTotal()))
        assertEquals(1, bets.length())
        assertEquals("UEFA_PAPER", bets.getJSONObject(0).getString("source"))
        assertEquals("awayOver05", bets.getJSONObject(0).getString("marketKey"))
        assertEquals(1000.0, bets.getJSONObject(0).getDouble("stake"), 0.0001)
    }

    private fun feedWithAwayTeamTotal(): JSONObject = JSONObject(
        """
        {"competitions":[{"code":"UCL","name":"ЛЧ","matches":[{
          "id":"m_18IfVI","utcDate":"2026-11-25T17:45:00Z","home":"Sabah FK","away":"Barcelona",
          "status":"IN_PLAY","homeScore":0,"awayScore":1,"paperSignals":[{
            "signal_id":"away-05","market":"team_total_over","team":"away","point":0.5,
            "price":1.58,"model_probability":0.72,"result":"","status":"PENDING"
          }]
        }]}]}
        """.trimIndent()
    )

    @Test fun unfinishedSignalsRemainPending() {
        val bets = JSONArray()
        assertTrue(UefaPaperBetImporter.sync(bets, feed(status = "IN_PLAY", result = "")))
        assertEquals("PENDING", bets.getJSONObject(0).getString("status"))
        assertEquals(1000.0, bets.getJSONObject(0).getDouble("stake"), 0.0001)
        assertFalse(BetSettlement.isSettledStatus(bets.getJSONObject(0).getString("status")))
    }
}
