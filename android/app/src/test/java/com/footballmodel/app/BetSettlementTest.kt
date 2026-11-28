package com.footballmodel.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import org.json.JSONArray

class BetSettlementTest {
    @Test fun apiSportFinalFlagControlsSettlement() {
        assertEquals(true, BetSettlement.isConfirmedFinal("FINISHED", true, true))
        assertEquals(false, BetSettlement.isConfirmedFinal("FINISHED", true, false))
        assertEquals(false, BetSettlement.isConfirmedFinal("FINISHED", true, null))
        assertEquals(false, BetSettlement.isConfirmedFinal("IN_PLAY", true, true))
        // Older feeds without the new field retain the previous finished-status behavior.
        assertEquals(true, BetSettlement.isConfirmedFinal("FT", false, null))
    }

    @Test fun doubleChanceAndMatchResultMarkets() {
        assertEquals("LOST", BetSettlement.result("x2", 3, 1))
        assertEquals("WON", BetSettlement.result("x2", 1, 1))
        assertEquals("WON", BetSettlement.result("1x", 0, 0))
        assertEquals("LOST", BetSettlement.result("1x", 0, 1))
        assertEquals("LOST", BetSettlement.result("12", 2, 2))
        assertEquals("WON", BetSettlement.result("1", 2, 0))
        assertEquals("WON", BetSettlement.result("x", 1, 1))
        assertEquals("WON", BetSettlement.result("2", 0, 1))
    }

    @Test fun bothTeamsToScore() {
        assertEquals("WON", BetSettlement.result("bttsYes", 1, 1))
        assertEquals("LOST", BetSettlement.result("bttsYes", 1, 0))
        assertEquals("WON", BetSettlement.result("bttsNo", 0, 2))
        assertEquals("LOST", BetSettlement.result("bttsNo", 1, 1))
    }

    @Test fun matchAndTeamTotalsIncludingHalfGoalLines() {
        assertEquals("WON", BetSettlement.result("over05", 0, 1))
        assertEquals("LOST", BetSettlement.result("over15", 1, 0))
        assertEquals("WON", BetSettlement.result("over25", 2, 1))
        assertEquals("WON", BetSettlement.result("under25", 1, 1))
        assertEquals("PUSH", BetSettlement.result("under20", 2, 0))
        assertEquals("WON", BetSettlement.result("homeOver05", 1, 0))
        assertEquals("LOST", BetSettlement.result("homeOver15", 1, 0))
        assertEquals("WON", BetSettlement.result("awayOver05", 1, 1))
        assertEquals("PUSH", BetSettlement.result("awayUnder10", 0, 1))
    }

    @Test fun handicapsAndUnknownMarketsAreSafe() {
        assertEquals("WON", BetSettlement.result("spread:home:-0.5", 1, 0))
        assertEquals("PUSH", BetSettlement.result("spread:home:-1.0", 1, 0))
        assertEquals("LOST", BetSettlement.result("spread:away:+1.0", 2, 0))
        assertNull(BetSettlement.result("spread:home:-0.25", 1, 0))
        assertNull(BetSettlement.result("some-unmapped-market", 3, 0))
        assertNull(BetSettlement.result("over15", -1, 2))
    }


    @Test fun sharedSettlementGateMovesOnlyConfirmedFinalPendingBets() {
        assertNull(BetSettlement.settledResult("PENDING", "FINISHED", true, false, 2, 1, "1x"))
        assertNull(BetSettlement.settledResult("PENDING", "IN_PLAY", true, true, 2, 1, "1x"))
        assertNull(BetSettlement.settledResult("WON", "FINISHED", true, true, 2, 1, "1x"))
        assertEquals("WON", BetSettlement.settledResult("PENDING", "FINISHED", true, true, 2, 1, "1x"))
        assertEquals("PUSH", BetSettlement.settledResult("PENDING", "FINISHED", true, true, 2, 0, "under20"))
        assertNull(BetSettlement.settledResult("PENDING", "FINISHED", true, true, null, 1, "1x"))
    }

    @Test fun staleSettledBetReopensOnlyForCurrentNonFinalFixture() {
        assertEquals(true, BetSettlement.shouldReopenSettledBet("LOST", "SCHEDULED", true))
        assertEquals(true, BetSettlement.shouldReopenSettledBet("WON", "IN_PLAY", false))
        assertEquals(true, BetSettlement.shouldReopenSettledBet("PUSH", "PAUSED", false))
        assertEquals(false, BetSettlement.shouldReopenSettledBet("LOST", "SCHEDULED", false))
        assertEquals(false, BetSettlement.shouldReopenSettledBet("LOST", "FINISHED", false))
        assertEquals(false, BetSettlement.shouldReopenSettledBet("PENDING", "SCHEDULED", true))
    }

    @Test fun onlyKnownFinalStatusesBelongToCompletedHistory() {
        assertEquals(true, BetSettlement.isSettledStatus("WON"))
        assertEquals(true, BetSettlement.isSettledStatus("LOST"))
        assertEquals(true, BetSettlement.isSettledStatus("PUSH"))
        assertEquals(false, BetSettlement.isSettledStatus("PENDING"))
        assertEquals(false, BetSettlement.isSettledStatus("UNKNOWN"))
    }
    @Test fun scheduledFixtureReopensSettlementDuringKickoffGraceWindow() {
        val now = 1_795_550_000_000L
        val kickoff = now - 4 * 60 * 1000L
        assertEquals(true, BetSettlement.isKickoffWithinReopenWindow(kickoff, now))
        assertEquals(true, BetSettlement.shouldReopenSettledBet(
            "WON", "SCHEDULED", false, true
        ))
        assertEquals(false, BetSettlement.isKickoffWithinReopenWindow(
            now - 7 * 60 * 60 * 1000L, now
        ))
        assertEquals(false, BetSettlement.isKickoffWithinReopenWindow(null, now))
        assertEquals(false, BetSettlement.shouldReopenSettledBet(
            "WON", "SCHEDULED", false, false
        ))
    }


    @Test fun providerStatusAliasesAreNormalizedConsistently() {
        for (status in listOf("FINISHED", "FT", "FULL_TIME", "FULLTIME", "AET",
            "AFTER EXTRA TIME", "AFTER_EXTRA_TIME", "PEN", "AFTER PENALTIES",
            "MATCH_FINISHED")) {
            assertEquals("WON", BetSettlement.settledResult(
                "PENDING", status, false, null, 2, 1, "1x"
            ))
        }
        assertNull(BetSettlement.settledResult(
            "PENDING", "IN_PLAY", false, null, 2, 1, "1x"
        ))
    }

    @Test fun statusLongAndShortAreUsedWhenPrimaryStatusIsMissingOrStale() {
        val longFinal = JSONObject().put("status", "SCHEDULED")
            .put("statusShort", "FT").put("statusLong", "Match Finished")
            .put("homeScore", 2).put("awayScore", 1)
        assertEquals("FINISHED", BetSettlement.matchStatus(longFinal))
        assertEquals(true, BetSettlement.isFinalMatch(longFinal))
        val explicitFalse = JSONObject().put("status", "FINISHED")
            .put("scoreStatusFinal", false).put("homeScore", 2).put("awayScore", 1)
        assertEquals(false, BetSettlement.isFinalMatch(explicitFalse))
    }


    @Test fun sharedCouponSettlementUsesTheSameFinalGateAndMarketRules() {
        val finalMatch = JSONObject().put("id", "final").put("home", "Elche")
            .put("away", "Atletico").put("utcDate", "2026-11-28T17:30:00Z")
            .put("status", "SCHEDULED").put("statusShort", "FT")
            .put("homeScore", 1).put("awayScore", 0)
        val liveMatch = JSONObject().put("id", "live").put("home", "Brest")
            .put("away", "Paris").put("utcDate", "2026-11-28T20:00:00Z")
            .put("status", "IN_PLAY").put("homeScore", 0).put("awayScore", 0)
        val feed = JSONObject().put("competitions", JSONArray().put(
            JSONObject().put("matches", JSONArray().put(finalMatch).put(liveMatch))
        ))
        val coupon = JSONObject().put("status", "PENDING").put("marketKey", "COUPON")
            .put("odds", 3.0).put("selections", JSONArray()
                .put(JSONObject().put("matchId", "final").put("home", "Elche")
                    .put("away", "Atletico").put("date", "2026-11-28")
                    .put("marketKey", "homeOver05").put("odds", 1.8))
                .put(JSONObject().put("matchId", "live").put("home", "Brest")
                    .put("away", "Paris").put("date", "2026-11-28")
                    .put("marketKey", "1x").put("odds", 1.7)))
        val lookup = MatchIdentity.buildLookup(feed)
        assertEquals(true, BetSettlement.settleCoupon(coupon, lookup))
        assertEquals("PENDING", coupon.getString("status"))
        assertTrue(coupon.getString("couponScores").contains("ФИНАЛ"))
        assertEquals("IN_PLAY", coupon.getString("matchStatus"))

        liveMatch.put("status", "FINISHED").put("homeScore", 0).put("awayScore", 1)
        assertEquals(true, BetSettlement.settleCoupon(coupon, lookup))
        assertEquals("LOST", coupon.getString("status"))
    }

    @Test fun sharedCouponDoesNotSettleWhenAnyLegIsAmbiguousOrUnsupported() {
        val match = JSONObject().put("id", "m1").put("home", "Elche")
            .put("away", "Atletico").put("utcDate", "2026-11-28T17:30:00Z")
            .put("status", "FINISHED").put("homeScore", 1).put("awayScore", 0)
        val feed = JSONObject().put("competitions", JSONArray().put(
            JSONObject().put("matches", JSONArray().put(match))
        ))
        val coupon = JSONObject().put("status", "PENDING").put("marketKey", "COUPON")
            .put("selections", JSONArray().put(
                JSONObject().put("home", "Elche").put("away", "Atletico")
                    .put("date", "2026-11-28").put("marketKey", "unsupported")
            ))
        assertEquals(true, BetSettlement.settleCoupon(coupon, MatchIdentity.buildLookup(feed)))
        assertEquals("PENDING", coupon.getString("status"))
    }

}
