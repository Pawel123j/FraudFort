# FraudFort

**Real-time transaction fraud detection — rules + heuristic scoring, Kafka streaming, SOC analyst panel, drift monitoring.**

A portfolio project demonstrating a production-shape fraud detection system for FinTech / banking:
a Spring Boot orchestrator, a Python scoring service, a decision engine, Kafka streaming, an analyst
panel with feedback, and a drift monitor (PSI/KS/JS), with Docker Compose for the whole local stack.
The target design adds MLflow-tracked trained models, Prometheus/Grafana and Kubernetes (not built yet).

**What runs today.** Every component of the diagram below runs end to end, except the ones
marked *planned* (Redis feature store, MLflow, Prometheus, Grafana). The flow is checked by an automated test from a clean checkout (`scripts/e2e/run_e2e.sh`, CI job `e2e-stack`):
synthetic generator → Kafka → orchestrator (JWT-secured API and Kafka consumer) → scoring service →
decision engine (APPROVED / REVIEW / BLOCKED with reasons) → PostgreSQL (immutable intake record) →
analyst panel (alert queue, FRAUD / LEGIT verdict) → model and drift monitor (PSI, KS, Jensen-Shannon,
decision mix, scorer availability, analyst-confirmed precision).

**The score is not machine learning.** The scoring service runs a transparent **rule-based**
`HeuristicModel` (amount, night-time, merchant category, country, missing device) behind the
`ScoringModel` interface. Nothing is trained, and nothing is calibrated on real fraud. MLflow, a
trained model, the Redis feature store, Prometheus/Grafana dashboards and Kubernetes manifests are
**not built** (stages 6–8). All data is synthetic: generated card tokens (`tok_syn_*`), customers and
devices; never a card number or a real person.

---

## Architecture

```mermaid
flowchart LR
    API[Client / REST]
    GEN["Transaction Generator<br/>(Python)"]
    KAFKA[("Kafka<br/>tx events")]
    ORCH["Orchestrator<br/>Spring Boot 4 · Java 21"]
    SCORE["Scoring Service<br/>FastAPI · rule-based"]
    DECISION{{"Decision Engine<br/>rules + heuristic score"}}
    PG[("PostgreSQL<br/>transactions, alerts")]
    REDIS[("Redis<br/>feature store<br/><i>planned</i>")]
    UI["SOC analyst panel<br/>alert queue · HITL"]
    MLFLOW["MLflow Registry<br/><i>planned</i>"]
    DRIFT["Drift Monitor<br/>PSI / KS / JS"]
    PROM["Prometheus<br/><i>planned</i>"]
    GRAF["Grafana<br/><i>planned</i>"]

    API -->|POST /transactions| ORCH
    GEN -->|publish| KAFKA
    KAFKA -->|consume| ORCH
    ORCH --> DECISION
    DECISION -->|score req| SCORE
    SCORE -->|feature lookup| REDIS
    SCORE -.->|load model| MLFLOW
    DECISION -->|persist tx + status| PG
    ORCH -->|alerts| UI
    UI -->|fraud / legit feedback| ORCH
    DRIFT -->|read scoring history| PG
    DRIFT -.->|drift alert| ORCH
    PROM -.->|scrape| ORCH
    PROM -.->|scrape| SCORE
    GRAF --> PROM
```

**Flow:** transactions arrive via REST or from the synthetic generator over Kafka → the orchestrator
runs the decision engine (rules + the heuristic score from the scoring service) → status (APPROVED /
REVIEW / BLOCKED) plus the reason is persisted to PostgreSQL → REVIEW/BLOCKED items land in the
SOC analyst queue for human review → analyst feedback closes the loop. A drift monitor watches
scoring distributions over time and raises alerts when distributional drift exceeds threshold.

---

## Roadmap

| Stage | Scope | Status |
|---|---|---|
| 1 | Monorepo, Compose (Postgres + Redis), Spring Boot skeleton, Transaction entity + Flyway, POST/GET `/transactions`, integration tests | **done** |
| 2 | FastAPI scoring service + placeholder model, orchestrator → scoring call, dockerize | **done** (rule-based `HeuristicModel`) |
| 3 | Decision engine: rules + score → APPROVED / REVIEW / BLOCKED + reason | **done** ([ADR 0006](docs/adr/0006-decision-engine-and-event-intake.md)) |
| 4 | Kafka streaming, synthetic transaction generator, orchestrator consumer + alerts | **done** (idempotent by `eventId`, dead-letter topic) |
| 5 | SOC analyst panel (alert queue, transaction detail, HITL feedback) | **done** (static HTML/JS served by the orchestrator, no React) |
| 6 | Redis feature store (per-card/customer aggregates), latency measurement | partly: scoring latency timer only; no feature store |
| 7 | MLflow model registry integration, drift monitor service (PSI/KS/JS) | partly: drift and model-health monitor **done**; no MLflow, no trained model |
| 8 | Prometheus + Grafana dashboards, Kubernetes manifests | partly: `/actuator/prometheus` and drift-monitor `/metrics` exist; no Prometheus/Grafana containers, no K8s |

---

## Tech stack

| Layer | Choice |
|---|---|
| Orchestrator | Spring Boot 4.0 · Java 21 · Gradle (Kotlin DSL) |
| Scoring service | FastAPI · Python 3.12 · uv |
| Scoring model | rule-based `HeuristicModel` (Python); a trained model (scikit-learn / XGBoost) is planned, not built |
| Storage | PostgreSQL 16 · Redis 7.4 |
| Migrations | Flyway 10 |
| Streaming | Apache Kafka 4.1 (KRaft mode) · Spring for Apache Kafka · confluent-kafka (generator) |
| Analyst panel | static HTML + ES modules, no build step, served by the orchestrator at `/panel/` |
| Monitoring | drift monitor (Python): PSI · Kolmogorov-Smirnov · Jensen-Shannon, model health; Micrometer → `/actuator/prometheus` |
| Testing | JUnit 5 + Testcontainers (PostgreSQL, Kafka) · pytest · `node --test` · stack E2E script |
| Local dev | Docker Compose v2 |
| Deploy target | Kubernetes |

---

## Quick start


### Verify the build first (no Docker, no identity provider)

Requires JDK 21 on `PATH` and [uv](https://docs.astral.sh/uv/) (it installs Python 3.12
from `services/scoring/.python-version`). These run the Java↔Python scoring contract
tests from a clean checkout; nothing else needs to be running.

```bash
# Scoring service (Python): expect "13 passed"
cd services/scoring && uv sync --frozen && uv run --frozen python -m pytest

# Generator and drift monitor: expect "9 passed" and "17 passed"
(cd ../tx-generator && uv sync --frozen && uv run --frozen python -m pytest)
(cd ../drift-monitor && uv sync --frozen && uv run --frozen python -m pytest)

# Orchestrator side of the contract and the decision engine (Java): expect BUILD SUCCESSFUL
cd ../orchestrator && ./gradlew test --tests '*ScoringClient*' --tests '*ScoringPropertiesTest' --tests '*DecisionEngineTest'

# Analyst panel helpers (Node 20+): expect "pass 7"
node --test src/test/panel/*.test.mjs
```

The full orchestrator suite (`./gradlew test`) also needs a running Docker daemon
(Testcontainers starts PostgreSQL and Kafka).

### End-to-end test of the whole stack (one command)

Requires Docker with Compose v2, JDK 21, uv and python3. From a clean checkout:

```bash
scripts/e2e/run_e2e.sh                          # every service in a container (what CI runs)
FRAUDFORT_E2E_MODE=host scripts/e2e/run_e2e.sh  # Postgres + Kafka in containers, services on the host
```

It generates throwaway passwords and a throwaway signing key, starts the stack, publishes
synthetic events, checks 38 expected results (listed in [docs/e2e.md](docs/e2e.md)), restarts the
orchestrator to prove the stored outcome survives, then tears everything down. Expected last line:
`38/38 checks passed`.

For a scripted three-minute walkthrough on synthetic data, see [docs/demo.md](docs/demo.md).

### Run the whole stack (manual)

```bash
# 1. Throwaway secrets and a local demo identity (key stays outside the repository)
export POSTGRES_PASSWORD=$(python3 -c "import secrets; print(secrets.token_urlsafe(24))")
export REDIS_PASSWORD=$(python3 -c "import secrets; print(secrets.token_urlsafe(24))")
export FRAUDFORT_DEMO_DIR=/tmp/fraudfort-demo
ANALYST_TOKEN=$(uv run --no-project --with 'pyjwt[crypto]' python scripts/demo/demo_token.py \
  --dir $FRAUDFORT_DEMO_DIR --ttl 3600 --sub analyst-1 --scope "transactions:read transactions:analyst metrics:read")
chmod -R a+rX $FRAUDFORT_DEMO_DIR/jwks

# 2. Build the orchestrator jar, then build and start everything
(cd services/orchestrator && ./gradlew bootJar)
docker compose --profile stack up -d --build --wait

# 3. Publish synthetic traffic: golden cases, normal traffic, then a shifted distribution
docker compose --profile tools run --rm tx-generator --golden
docker compose --profile tools run --rm tx-generator --seed 1 --count 200
docker compose --profile tools run --rm tx-generator --seed 3 --count 200 --profile shifted

# 4. Analyst panel: open http://localhost:8080/panel/ and paste $ANALYST_TOKEN
echo "$ANALYST_TOKEN"

# 5. Drift report now (otherwise every 60 s); also shown in the panel under "Model & drift"
curl -s -X POST http://localhost:8001/run | python3 -m json.tool

# 6. Clean up
docker compose --profile stack --profile tools down -v && rm -r $FRAUDFORT_DEMO_DIR
```

Ports (all bound to 127.0.0.1): orchestrator 8080, scoring 8000, drift monitor 8001, Kafka 9094
(host listener; `kafka:9092` inside compose), PostgreSQL 5432, Redis 6379.

### Run only the API (development)

```bash
# 1. Copy environment defaults and fill in the REQUIRED values in .env:
#    POSTGRES_PASSWORD and REDIS_PASSWORD (no defaults; generate with
#    python -c "import secrets; print(secrets.token_urlsafe(24))"),
#    FRAUDFORT_JWT_ISSUER_URI and FRAUDFORT_JWT_AUDIENCE (your identity provider).
cp .env.example .env

# 2. Bring up Postgres, Redis and the scoring service (its image is built locally;
#    behind a TLS-intercepting proxy that build fails with "invalid peer certificate"
#    because the proxy's CA is not in the image: then start only the infra with
#    `docker compose up -d postgres redis` and run the scorer with uv, see
#    services/scoring/README.md)
docker compose up -d

# 3. Run the orchestrator (from services/orchestrator/). Spring does not read .env,
#    so export the variables first; it refuses to start without the required ones.
set -a; source ../../.env; set +a
./gradlew bootRun

# 4. Health check
curl http://localhost:8080/actuator/health

# 5. Create a transaction. The API is an OAuth2 resource server: send a bearer token
#    from your identity provider that carries the scope transactions:write.
curl -X POST http://localhost:8080/api/v1/transactions \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"cardId":"tok_card_8f3a91","customerId":"c-001","amount":129.90,"currency":"EUR","merchantCategory":"5411","country":"PL","deviceId":"dev-abc","occurredAt":"2026-06-10T12:34:56Z"}'
```

> **Data handling:** `cardId` (like `customerId` and `deviceId`) is stored, indexed and
> returned verbatim; the service neither validates nor masks it. Send a token or salted
> hash that identifies the card — never the card number (PAN).
>
> Every response carries `scoringStatus`: `SCORED` (with `fraudScore`, `scoreReasons`,
> `scoringModelVersion`, `scoredAt`), `UNAVAILABLE` (with `scoringFailure`, e.g. `TIMEOUT`) or
> `NOT_RECORDED` for transactions stored before outcomes were persisted.
>
> `GET /api/v1/transactions` accepts `?sort=` only for `amount`, `currency`, `country`,
> `merchantCategory`, `occurredAt` and `createdAt`; other properties return `400`.

---

## Project layout

```
FraudFort/
├── docs/
│   ├── architecture.md          # high-level design          [planned]
│   ├── runbook.md               # local dev commands        [planned]
│   ├── demo.md                  # 3-minute local demo (synthetic data)
│   ├── e2e.md                   # whole-stack E2E test: steps and expected results
│   └── adr/                     # architecture decision records (0005: stored scoring outcome)
├── services/
│   ├── orchestrator/            # Spring Boot — API, Kafka consumer, decision engine, analyst API
│   ├── scoring/                 # FastAPI — rule-based scoring (HeuristicModel)
│   ├── tx-generator/            # synthetic transaction producer (Kafka)
│   └── drift-monitor/           # PSI/KS/JS drift + model health reports
│   (analyst panel: services/orchestrator/src/main/resources/static/panel/)
├── infra/
│   ├── prometheus/                                                  # [stage 8]
│   ├── grafana/                                                     # [stage 8]
│   └── k8s/                                                         # [stage 8]
├── scripts/demo/               # local-only demo token helper
├── scripts/e2e/                # whole-stack E2E test (run_e2e.sh, check_stack.py)
├── shared/contracts/            # OpenAPI specs (Transaction, ...)
├── ml/                          # MLflow integration                    [stage 7]
├── docker-compose.yml
├── .env.example
└── README.md
```

---

## Model, data and limits

- **Scoring is a heuristic.** `HeuristicModel` adds fixed weights for: amount ≥ 1000 (0.20) or
  ≥ 5000 (0.40), 00:00–05:59 UTC (0.20), high-risk MCC 7995/6011/4829/6051 (0.30), listed country
  (0.25), missing device (0.15); clamped to [0, 1]. The weights are illustrative, not fitted to
  data, and the "score" is not a probability. No precision/recall claim is made.
- **Decision policy** (`fraudfort.decision.*`): score ≥ 0.70 → BLOCKED, ≥ 0.40 → REVIEW, amount
  ≥ 10000 → at least REVIEW, scorer unavailable → REVIEW (never auto-approve, never auto-block
  because a service is down). Amounts are compared in their own currency; there is no FX
  conversion.
- **No behavioural features.** There is no velocity, history or device graph per card or
  customer (the Redis feature store is not built), so card testing or account takeover patterns
  are not detected.
- **Drift monitoring** compares the fraud-score distribution of the newest 200 scored
  transactions with the oldest 200 (the baseline): PSI (10 bins, Laplace smoothing 0.5) ≥ 0.2,
  KS ≥ 0.15 or Jensen-Shannon ≥ 0.1 marks DRIFT. It watches score drift only, not per-feature input
  drift or label drift; "alert precision" uses analyst verdicts, which exist only for reviewed
  alerts (no ground truth for approved transactions).
- **Kafka intake** trusts its topic: events are recorded under a fixed client id
  (`kafka:tx-generator`), so the broker must stay on a private network (as in compose). There is no
  TLS/SASL on the demo broker.
- **Demo identity**: `scripts/demo/demo_token.py` signs tokens with a throwaway local key. The
  panel keeps the pasted token in the browser tab's session storage. Use a real identity provider
  outside a local demo.
- **Data**: synthetic only (`services/tx-generator`). Do not load real card or customer data into
  this demo.

---

## Development conventions

- **Commits:** [Conventional Commits](https://www.conventionalcommits.org/), atomic per change.
- **ADRs:** every non-obvious architectural decision is recorded in `docs/adr/` (Context · Decision · Consequences).
- **Tests:** JUnit 5 with Testcontainers (real Postgres, not mocks) for Spring; pytest for Python; Vitest + RTL for React.
- **Line endings:** LF enforced via `.gitattributes` for Windows/Linux parity.

---

## License

All rights reserved. © 2026 Paweł Jankowicz. No use, copying, modification or distribution without written permission. See [LICENSE](LICENSE).
