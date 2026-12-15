# ADR 0006: Decision engine, Kafka intake and analyst feedback

## Context

Stages 3–5 turn a scored transaction into an action and add a second, streaming intake path. The
score comes from a rule-based heuristic, not a trained model, and the scorer can be unavailable.
Kafka delivers at least once. Analysts need a queue and a way to record what really happened.

## Decision

- **Decision engine in the orchestrator**, a pure function of (amount, stored scoring outcome,
  policy thresholds): BLOCKED at score ≥ 0.70, REVIEW at ≥ 0.40, REVIEW for amount ≥ 10000, REVIEW
  when the scorer was unavailable; every rule that fired is stored as a reason. The policy version
  string includes the thresholds (`rules-1:r=0.40,b=0.70,a=10000`).
- **Stored once, immutable** (Flyway V4): `decision`, `decision_reasons`, `decision_policy_version`,
  `intake_channel`, `source_event_id`, guarded by a trigger like the scoring outcome (ADR 0005).
  Rows from before V4 report `decision: NOT_RECORDED`.
- **Kafka intake** (`fraudfort.transactions.v1`, JSON `{eventId, transaction}`) runs the same
  score → decide → store path as the API. Idempotency: unique `(client_id, source_event_id)`; a
  redelivered event returns the stored row. Invalid events are not retried and go to
  `fraudfort.transactions.v1.DLT`; other failures are retried twice, then dead-lettered, so one bad
  record never blocks a partition. Events are owned by a configured client id; the topic is a
  trusted internal channel.
- **Analyst feedback** (V5 `analyst_reviews`): one verdict (FRAUD / LEGIT) per transaction,
  inserted, never merged; a second verdict is a 409. The verdict never changes the intake decision.
- **Drift monitor as a separate service** that reads the database and writes `drift_reports` (V6);
  the orchestrator only serves the latest report to the panel.

## Consequences

- The intake record shows what was decided, why and under which policy, also after restarts.
- Changing thresholds changes the policy version of new rows only; old rows keep theirs.
- Scorer outages create review work instead of silent approvals.
- No velocity or history features: the engine sees one transaction at a time.
