# Model and drift monitor

Compares the fraud-score distribution of the newest scored transactions with a reference window
(the oldest ones) and summarises model health. Writes each report to `drift_reports` (Flyway V6 in
the orchestrator), which the analyst panel shows.

| Metric | How | Alert at |
|---|---|---|
| PSI | 10 fixed bins on [0, 1], Laplace smoothing 0.5 per bin | ≥ 0.2 |
| Kolmogorov-Smirnov | two-sample D statistic on raw scores (ties handled); p-value reported only | ≥ 0.15 |
| Jensen-Shannon | same bins, base 2 (0 = same, 1 = disjoint) | ≥ 0.1 |

Status: `OK`, `DRIFT` (any metric at or above its threshold) or `INSUFFICIENT_DATA` (fewer than
50 scored transactions in either window). Model health for the current window: decision mix, mean
score, share of transactions the scorer could not score, model versions seen, and alert precision
(analyst-confirmed FRAUD among reviewed REVIEW/BLOCKED alerts).

Limits: it watches the score only, not each input feature, and the model it watches is a
rule-based heuristic, not a trained model. Precision is only over alerts an analyst reviewed.

```bash
uv sync --frozen && uv run --frozen python -m pytest
POSTGRES_PASSWORD=... DRIFT_INTERVAL_SECONDS=60 uv run --frozen python -m monitor.service
curl -X POST localhost:8001/run    # report now; GET /report, GET /metrics (Prometheus text)
```

Settings: `DRIFT_REFERENCE_SIZE` (200), `DRIFT_CURRENT_SIZE` (200), `DRIFT_MIN_WINDOW` (50),
`DRIFT_PSI`, `DRIFT_KS`, `DRIFT_JS`, `DRIFT_INTERVAL_SECONDS` (60; 0 = only on POST /run),
`DRIFT_PORT` (8001), `DRIFT_BIND`, `POSTGRES_*`. It reads only score, decision, status, model
version and timestamps, never card or customer identifiers.
