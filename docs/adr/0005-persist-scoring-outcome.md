# ADR 0005 — Persist the scoring outcome with the transaction

Status: Accepted · Date: 2026-12-07 · Supersedes the "score not persisted" point of ADR 0004

## Context

Until now the score was returned only in the `201` response to `POST /transactions`. A later
read, or the same read after a restart, could not show what the scorer had decided, which rule
set produced it, or that the scorer had been down. That is not an audit trail: the decision
engine (stage 3) and the analyst panel (stage 5) need the original input, not a re-score.

## Decision

- The orchestrator stores the outcome of the one scoring call made at intake **in the same
  insert** as the transaction (migration `V3__persist_scoring_decision.sql`):
  `scoring_status`, `fraud_score`, `score_reasons`, `scoring_model_version`, `scored_at`,
  `scoring_failure`.
- `scoring_model_version` is the version the scorer reports (`heuristic-0.1.0` today: the rule
  set of `HeuristicModel`; an MLflow model version from stage 7).
- An outage is a recorded outcome, not a missing one: `UNAVAILABLE` plus a coarse cause
  (`TIMEOUT`, `CONNECTION_FAILED`, `HTTP_<code>`, `EMPTY_RESPONSE`, `INVALID_SCORE`,
  `INVALID_RESPONSE`). The scorer's response body is never stored (it can echo request data).
- The outcome is **immutable**: JPA columns are not updatable, and a database trigger rejects
  any change to them, including back-filling a row that has none.
- Rows stored before V3 keep all six columns `NULL`. The API reports them as
  `scoringStatus: NOT_RECORDED` and shows no score, reasons, version or failure: nothing was
  kept, so nothing is reconstructed or re-scored.
- Because the scorer's free text is now persisted, `ScoringClient` bounds it: at most 32 reasons
  and 128 characters per reason and per version; larger responses are `INVALID_RESPONSE`.

## Consequences

- `GET /transactions/{id}` and the list return the same scoring fields as the create response.
- A CHECK constraint keeps the combinations consistent (`SCORED` has a score in `[0, 1]`;
  `UNAVAILABLE` has a cause and no score).
- Re-scoring with a newer model, if ever needed, must be a separate record; it cannot overwrite
  the intake outcome.
