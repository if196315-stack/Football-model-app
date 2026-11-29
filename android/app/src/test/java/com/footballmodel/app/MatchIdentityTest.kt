package com.footballmodel.app

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchIdentityTest {
    @Test fun matchingIdDoesNotOverrideDifferentTeams() {
        val bet = JSONObject().put("matchId", "same-id").put("home", "Brest")
            .put("away", "Paris").put("date", "2026-11-27")
        val other = JSONObject().put("id", "same-id").put("home", "Hamburg")
            .put("away", "Bayern").put("utcDate", "2026-11-27T18:00:00Z")
        assertFalse(MatchIdentity.sameFixture(bet, other))
    }

    @Test fun matchingTeamsOnWrongDateAreRejected() {
        val bet = JSONObject().put("home", "Hamburg").put("away", "Bayern")
            .put("date", "2026-11-28")
        val oldFixture = JSONObject().put("home", "Hamburg").put("away", "Bayern")
            .put("utcDate", "2026-01-31T17:00:00Z")
        assertFalse(MatchIdentity.sameFixture(bet, oldFixture))
    }

    @Test fun exactTeamsAndDateAreAccepted() {
        val bet = JSONObject().put("home", "Sunderland").put("away", "Tottenham")
            .put("date", "2026-11-29")
        val fixture = JSONObject().put("home", "Sunderland").put("away", "Tottenham")
            .put("utcDate", "2026-11-29T16:00:00Z")
        assertTrue(MatchIdentity.sameFixture(bet, fixture))
    }

    @Test fun sameFixtureMatchesAcrossUtcLocalMidnightBoundary() {
        val bet = JSONObject().put("home", "Real Madrid").put("away", "PSV Eindhoven")
            .put("date", "2026-11-25")
        val fixture = JSONObject().put("home", "Real Madrid").put("away", "PSV Eindhoven")
            .put("utcDate", "2026-11-24T23:30:00Z")
        assertTrue(MatchIdentity.sameFixture(bet, fixture))
    }

    @Test fun sameTeamsMoreThanOneDayApartAreRejected() {
        val bet = JSONObject().put("home", "Real Madrid").put("away", "PSV Eindhoven")
            .put("date", "2026-11-27")
        val fixture = JSONObject().put("home", "Real Madrid").put("away", "PSV Eindhoven")
            .put("utcDate", "2026-11-24T23:30:00Z")
        assertFalse(MatchIdentity.sameFixture(bet, fixture))
    }

    @Test fun dateLessBetCanMatchOnlyWhenTeamPairIsUnique() {
        val bet = JSONObject().put("home", "Brest").put("away", "Paris")
        val fixture = JSONObject().put("home", "Brest").put("away", "Paris")
            .put("utcDate", "2026-11-27T18:00:00Z")
        assertTrue(MatchIdentity.sameFixture(bet, fixture))
        assertTrue(MatchIdentity.uniqueMatch(listOf(fixture)) === fixture)
        assertTrue(MatchIdentity.uniqueMatch(listOf(fixture, fixture)) == null)
    }

    @Test fun sharedLookupValidatesDuplicateIdsAndFallsBackToUniqueSameFixture() {
        val wrong = JSONObject().put("id", "duplicate").put("home", "Other")
            .put("away", "Club").put("utcDate", "2026-11-28T17:30:00Z")
        val right = JSONObject().put("id", "duplicate").put("home", "Elche")
            .put("away", "Atletico Madrid").put("utcDate", "2026-11-28T17:30:00Z")
            .put("status", "FINISHED")
        val feed = JSONObject().put("competitions", JSONArray().put(
            JSONObject().put("matches", JSONArray().put(wrong).put(right))
        ))
        val bet = JSONObject().put("matchId", "duplicate").put("home", "Elche")
            .put("away", "Atletico Madrid").put("date", "2026-11-28")
        assertTrue(MatchIdentity.buildLookup(feed)(bet) === right)

        val legacyBet = JSONObject().put("home", "Elche").put("away", "Atletico Madrid")
            .put("date", "2026-11-28")
        assertTrue(MatchIdentity.buildLookup(feed)(legacyBet) === right)
    }

    @Test fun sharedLookupRejectsAmbiguousFixturesAndWrongDates() {
        val first = JSONObject().put("id", "one").put("home", "Elche")
            .put("away", "Atletico Madrid").put("utcDate", "2026-11-28T17:30:00Z")
        val second = JSONObject().put("id", "two").put("home", "Elche")
            .put("away", "Atletico Madrid").put("utcDate", "2026-11-28T20:30:00Z")
        val feed = JSONObject().put("competitions", JSONArray().put(
            JSONObject().put("matches", JSONArray().put(first).put(second))
        ))
        val noId = JSONObject().put("home", "Elche").put("away", "Atletico Madrid")
            .put("date", "2026-11-28")
        assertNull(MatchIdentity.buildLookup(feed)(noId))
        val wrongDate = JSONObject().put("home", "Elche").put("away", "Atletico Madrid")
            .put("date", "2026-12-10")
        assertNull(MatchIdentity.buildLookup(feed)(wrongDate))
    }


    @Test fun archivedFinishedEvaluationIsUsedWhenLiveCompetitionDroppedFixture() {
        val archived = JSONObject().put("id", "archived-id").put("home", "Elche")
            .put("away", "Atletico Madrid").put("utcDate", "2026-11-28")
            .put("status", "FINISHED").put("homeScore", 1).put("awayScore", 0)
        val feed = JSONObject().put("competitions", JSONArray())
            .put("evaluationMatches", JSONArray().put(archived))
        val bet = JSONObject().put("matchId", "archived-id").put("home", "Elche")
            .put("away", "Atletico Madrid").put("date", "2026-11-28T17:30:00Z")
        assertTrue(MatchIdentity.buildLookup(feed)(bet) === archived)
    }

    @Test fun archivedFinalOverridesStaleScheduledCurrentFixture() {
        val current = JSONObject().put("id", "m1").put("home", "Elche")
            .put("away", "Atletico Madrid").put("utcDate", "2026-11-28")
            .put("status", "SCHEDULED")
        val archived = JSONObject().put("id", "m1").put("home", "Elche")
            .put("away", "Atletico Madrid").put("utcDate", "2026-11-28")
            .put("status", "FINISHED").put("homeScore", 2).put("awayScore", 3)
        val feed = JSONObject().put("competitions", JSONArray().put(
            JSONObject().put("matches", JSONArray().put(current))
        )).put("evaluationMatches", JSONArray().put(archived))
        val bet = JSONObject().put("matchId", "m1").put("home", "Elche")
            .put("away", "Atletico Madrid").put("date", "2026-11-28")
        assertTrue(MatchIdentity.buildLookup(feed)(bet) === archived)
    }

    @Test fun currentFixtureTakesPrecedenceOverArchivedSnapshot() {
        val current = JSONObject().put("id", "m1").put("home", "Elche")
            .put("away", "Atletico Madrid").put("utcDate", "2026-11-28")
            .put("status", "IN_PLAY").put("homeScore", 0).put("awayScore", 0)
        val archived = JSONObject().put("id", "m1").put("home", "Elche")
            .put("away", "Atletico Madrid").put("utcDate", "2026-11-28")
            .put("status", "FINISHED").put("homeScore", 1).put("awayScore", 0)
        val feed = JSONObject().put("competitions", JSONArray().put(
            JSONObject().put("matches", JSONArray().put(current))
        )).put("evaluationMatches", JSONArray().put(archived))
        val bet = JSONObject().put("matchId", "m1").put("home", "Elche")
            .put("away", "Atletico Madrid").put("date", "2026-11-28")
        assertTrue(MatchIdentity.buildLookup(feed)(bet) === current)
    }

}
