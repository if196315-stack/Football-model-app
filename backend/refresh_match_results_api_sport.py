"""Fast API-Sport result confirmation for the Android feeds.

The normal model/odds pipelines remain untouched. This job only enriches existing
fixtures with API-Sport status, score and scoreStatus.final so Android can settle
paper bets as soon as the provider confirms the result.
"""
from __future__ import annotations

import json
import os
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any

import requests

from update_odds_api_sport import URL, kickoff, team_similarity

ROOT = Path(__file__).resolve().parents[1]
FEEDS = (ROOT / "docs" / "data.json", ROOT / "docs" / "uefa-data.json")
TIMEOUT = 25
LOOKBACK_DAYS = 7
# Provider status is the authoritative lifecycle signal. API-Sport's nested
# scoreStatus.final can be null even after its top-level status becomes finished;
# forwarding that null blocks Android settlement indefinitely.
FINISHED = {
    "finished", "ft", "aet", "pen", "after extra time",
    "after penalties", "match finished",
}
LIVE = {
    "inprogress", "in progress", "in play", "live", "1h", "2h",
    "1st half", "2nd half", "first half", "second half",
    "in play 1st half", "in play 2nd half",
    "halftime", "half time", "break", "paused",
    "extra time", "in extra time", "et", "penalties",
    "penalty shootout", "in penalty shootout",
}


def normalized_status(match: dict) -> str:
    return str(match.get("status") or "").strip().casefold().replace("_", " ").replace("-", " ")


def is_finished_status(status: str) -> bool:
    return status in FINISHED


def is_live_status(status: str) -> bool:
    return status in LIVE


def response_matches(response: Any) -> tuple[list[dict], int]:
    if not response.ok:
        raise RuntimeError(
            f"API-Sport result request failed ({response.status_code}): "
            f"{response.text[:1000]}"
        )
    payload = response.json()
    if isinstance(payload, list):
        return payload, 1
    if not isinstance(payload, dict):
        raise ValueError("Unexpected API-Sport matches response")
    matches = payload.get("matches")
    if not isinstance(matches, list):
        raise ValueError("API-Sport response does not contain a matches list")
    return matches, max(1, min(int(payload.get("totalPages") or 1), 100))


def fetch_recent_matches(session: Any, today: date | None = None) -> list[dict]:
    today = today or datetime.now(timezone.utc).date()
    params = {
        "date_from": (today - timedelta(days=LOOKBACK_DAYS)).isoformat(),
        "date_to": today.isoformat(),
        "status": "inprogress,finished",
        "exclude_amateur": "false",
        "fields": (
            "id,status,dateEvent,startTimestamp,homeTeam,awayTeam,"
            "homeScore,awayScore,scoreStatus,currentMatchMinute,overtimeLength"
        ),
        "page_size": 500,
        "sort": "desc",
        "tz": "Etc/UTC",
    }
    matches: list[dict] = []
    page = 1
    while True:
        page_params = {**params, "page": page}
        response = session.get(URL, params=page_params, timeout=TIMEOUT)
        rows, total_pages = response_matches(response)
        matches.extend(rows)
        if page >= total_pages:
            break
        page += 1
    return matches


def score_value(match: dict, side: str) -> int | None:
    score = match.get(f"{side}Score")
    if isinstance(score, dict):
        # Model markets are full-time (90 minutes), not extra-time markets.
        # API-Sport exposes each football half separately; summing period1+2
        # excludes extra time while current may include it.
        first_half = score.get("period1")
        second_half = score.get("period2")
        if (not isinstance(first_half, bool) and isinstance(first_half, int)
                and not isinstance(second_half, bool) and isinstance(second_half, int)
                and first_half >= 0 and second_half >= 0):
            return first_half + second_half
        score = score.get("current")
    if isinstance(score, bool):
        return None
    try:
        value = int(score)
    except (TypeError, ValueError, OverflowError):
        return None
    return value if value >= 0 else None


def provider_status(match: dict) -> str:
    return normalized_status(match)


def elapsed_value(match: dict, key: str) -> int | None:
    """Read the provider's elapsed/added minute without accepting booleans or negatives."""
    provider_key = "currentMatchMinute" if key == "elapsed" else "overtimeLength"
    raw = match.get(provider_key)
    if raw is None:
        aliases = ("elapsed", "minute") if key == "elapsed" else ("extra", "elapsedExtra")
        raw = next((match.get(alias) for alias in aliases if match.get(alias) is not None), None)
    if isinstance(raw, bool):
        return None
    try:
        value = int(raw)
    except (TypeError, ValueError, OverflowError):
        return None
    return value if value >= 0 else None


def apply_provider_match(target: dict, source: dict, updated_at: str) -> bool:
    status = provider_status(source)
    if not is_finished_status(status) and not is_live_status(status):
        return False

    final_status = target.get("scoreStatusFinal")
    # A final score is immutable for this settlement pipeline; ignore stale snapshots.
    if final_status is True and target.get("status") == "FINISHED":
        return False

    home_score = score_value(source, "home")
    away_score = score_value(source, "away")
    # A top-level finished status is authoritative even when the optional nested
    # scoreStatus.final field is absent or null. A live status must never settle.
    final = True if is_finished_status(status) else False

    mapped_status = "FINISHED" if is_finished_status(status) else "IN_PLAY"
    changed = False
    values = {
        "status": mapped_status,
        "scoreStatusFinal": final,
        "resultProvider": "API-Sport",
    }
    if home_score is not None and away_score is not None:
        values["homeScore"] = home_score
        values["awayScore"] = away_score
    elapsed = elapsed_value(source, "elapsed")
    added = elapsed_value(source, "extra")
    if elapsed is not None:
        values["elapsed"] = elapsed
    if added is not None:
        values["elapsedExtra"] = added

    for key, value in values.items():
        # Always write an explicit boolean so Android can distinguish live from final.
        if key not in target or target.get(key) != value:
            target[key] = value
            changed = True
    if changed:
        target["resultUpdatedAt"] = updated_at
    return changed


def result_fixture(target: dict, candidates: list[dict]) -> dict | None:
    """Conservative identity match for settlement: both clubs and kickoff must agree.

    The odds pipeline can tolerate fuzzy nearest-neighbour matching; result settlement
    cannot. A false positive permanently closes a different fixture.
    """
    target_time = kickoff(target)
    if target_time is None:
        return None
    raw_time = target.get("utcDate") or target.get("dateEvent")
    date_only = isinstance(raw_time, str) and len(raw_time.strip()) == 10 and "T" not in raw_time
    accepted = []
    for candidate in candidates:
        candidate_time = kickoff(candidate)
        if candidate_time is None:
            continue
        if date_only:
            if candidate_time.date() != target_time.date():
                continue
        elif abs((candidate_time - target_time).total_seconds()) > 3 * 3600:
            continue
        home = team_similarity(target.get("home"), candidate.get("homeTeam"))
        away = team_similarity(target.get("away"), candidate.get("awayTeam"))
        # Require strong agreement for each side independently; a high score
        # on one club must not compensate for a different opponent.
        if home >= 0.68 and away >= 0.68 and home + away >= 1.48:
            accepted.append(candidate)
    # Even two near-identical provider fixtures are ambiguous: do not settle either.
    return accepted[0] if len(accepted) == 1 else None


def sync_feed(payload: dict, provider_matches: list[dict],
              updated_at: str | None = None) -> dict:
    updated_at = updated_at or datetime.now(timezone.utc).isoformat()
    matched = changed = 0
    samples = []
    targets = []
    for competition in payload.get("competitions", []):
        for target in competition.get("matches", []):
            targets.append((competition.get("code"), target))

    # A fixture can disappear from the live competition list after kickoff or
    # after the provider's rolling schedule window. Its frozen prediction remains
    # in predictionArchive and is the authoritative identity for pending bets.
    archive = payload.get("predictionArchive")
    archive_matches = archive.get("matches") if isinstance(archive, dict) else None
    if isinstance(archive_matches, dict):
        known = {id(target) for _, target in targets}
        for target in archive_matches.values():
            if isinstance(target, dict) and id(target) not in known:
                targets.append((target.get("leagueCode") or target.get("league"), target))

    for competition_code, target in targets:
        source = result_fixture(target, provider_matches)
        if source is None:
            continue
        status = provider_status(source)
        if status not in FINISHED | LIVE:
            continue
        matched += 1
        if apply_provider_match(target, source, updated_at):
            changed += 1
            if len(samples) < 20:
                samples.append({
                    "competition": competition_code,
                    "home": target.get("home"),
                    "away": target.get("away"),
                    "status": target.get("status"),
                    "score": [target.get("homeScore"), target.get("awayScore")],
                    "scoreStatusFinal": target.get("scoreStatusFinal"),
                })

    # Rebuild the app's completed-match archive from all frozen predictions.
    # This makes final results available to Android settlement even when the
    # fixture has been dropped from competitions[].matches.
    if isinstance(archive_matches, dict):
        evaluation = []
        for target in archive_matches.values():
            if (isinstance(target, dict) and target.get("status") == "FINISHED"
                    and target.get("homeScore") is not None
                    and target.get("awayScore") is not None
                    and isinstance(target.get("prediction"), dict)):
                evaluation.append(target)
        if payload.get("evaluationMatches") != evaluation:
            payload["evaluationMatches"] = evaluation
            changed += 1

    return {"matched": matched, "changed": changed, "samples": samples,
            "archiveTargets": len(archive_matches) if isinstance(archive_matches, dict) else 0,
            "evaluationMatches": len(payload.get("evaluationMatches", []))}


def main() -> int:
    key = os.getenv("API_SPORT_KEY", "").strip()
    if not key:
        raise RuntimeError("API_SPORT_KEY missing from GitHub Secrets")
    session = requests.Session()
    session.headers.update({"Authorization": key, "Accept": "application/json"})
    today = datetime.now(timezone.utc).date()
    provider_matches = fetch_recent_matches(session, today)
    updated_at = datetime.now(timezone.utc).isoformat()
    summary = {"providerMatches": len(provider_matches), "feeds": {}}
    for path in FEEDS:
        if not path.exists():
            continue
        payload = json.loads(path.read_text(encoding="utf-8"))
        result = sync_feed(payload, provider_matches, updated_at)
        summary["feeds"][path.name] = result
        if result["changed"]:
            tmp = path.with_suffix(path.suffix + ".tmp")
            tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
            tmp.replace(path)
    print(json.dumps(summary, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
