# Whole-stack end-to-end test

`scripts/e2e/run_e2e.sh` starts FraudFort from a clean checkout and runs
`scripts/e2e/check_stack.py` against it. CI runs it in the `e2e-stack` job (all services in
containers). Everything is synthetic: generated card tokens (`tok_syn_*`), customers
(`syn-cust-*`), devices (`syn-dev-*`); passwords and the token-signing key are created per run and
deleted afterwards.

```bash
scripts/e2e/run_e2e.sh                          # containers (CI)
FRAUDFORT_E2E_MODE=host scripts/e2e/run_e2e.sh  # Postgres + Kafka in containers, services on the host
```

Requirements: Docker + Compose v2, JDK 21, uv, python3, free local ports 5432, 6379, 8000, 8001,
8080, 8099 (host mode) and 9094. Duration: about 3–5 minutes with warm caches. The last line is
`38/38 checks passed`; the results are also written to `e2e-summary.json` (CI artifact).

## What it does and what must come out

The expected values follow from three deterministic pieces: the generator
(`services/tx-generator`, fixed seeds), the rule-based `HeuristicModel` (`services/scoring`) and
the default decision policy (review ≥ 0.40, block ≥ 0.70, amount ≥ 10000 → review).

| Step | Input | Expected |
|---|---|---|
| Trust boundaries | requests without / with a non-analyst token; `GET /panel/index.html` | 401; 403 on `/api/v1/alerts`; panel 200 with `Content-Security-Policy: default-src 'self' …` |
| 1. Reference traffic | 4 golden events + 196 baseline events (seed 1) on `fraudfort.transactions.v1` | exactly 200 stored, all `intakeChannel: KAFKA`, all `scoringStatus: SCORED` by `heuristic-0.1.0` |
| Golden: approve | 45.00 EUR, MCC 5411, PL, 14:00 UTC | APPROVED, score 0.0, `score_below_review_threshold` |
| Golden: review | 1500.00 EUR, 5411, PL, 03:00 UTC | REVIEW, 0.4 (`elevated_amount`, `off_hours_utc`) |
| Golden: block | 7500.00 EUR, MCC 7995 (gambling), PL, 14:00 UTC | BLOCKED, 0.7 (`high_amount`, `high_risk_mcc:gambling`) |
| Golden: amount | 12000.00 EUR, 5411, PL, 14:00 UTC | REVIEW, 0.4, reasons `score_at_or_above_review_threshold` + `amount_at_or_above_review_limit` |
| 2. Redelivery | the 4 golden events again | not stored again; `fraudfort_intake_duplicates_total` +4 |
| Poison | 3 invalid messages (not JSON, no transaction, negative amount) | nothing stored; `fraudfort_intake_rejected_total` +3; records on `fraudfort.transactions.v1.DLT` |
| Baseline | 200 baseline events (seed 2) | exactly 400 stored; drift report **OK** (PSI 0.114, KS 0.085, JS 0.027); window decision mix 198 / 2 / 0 |
| Analyst loop | open queue; FRAUD on golden-block, LEGIT on golden-review; FRAUD again on golden-block | open queue holds the three golden alerts, not the approved one; 201, 201, then 409 |
| 3. Shift | 200 `shifted` events (seed 3) | exactly 600 stored; drift report **DRIFT** on PSI (2.29), KS (0.63) and JS (0.37); decision mix 116 / 65 / 19; alert precision 0.5 (1 of 2 reviewed); `model_kind` says it is not a trained ML model; same report via `GET /api/v1/monitoring/drift` |
| Restart | orchestrator restarted | golden-block keeps decision, score, reasons and `scoredAt`; verdict still FRAUD; still 600 transactions (no re-ingestion) |

The dead-letter topic content itself (original value plus exception headers) is asserted by the
Testcontainers test `KafkaIntakeIntegrationTest`; the E2E test checks the counter.

## What it does not prove

- Fraud-detection quality. The scorer is a hand-written heuristic and the traffic is synthetic, so
  the decision mix shows the pipeline works, not that it catches fraud.
- Load, latency under load or failover (single Kafka broker, single orchestrator).
- A real identity provider: tokens come from the local demo key.
