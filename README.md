# FraudFort

**Real-time transaction fraud detection — hybrid rules + ML, Kafka streaming, SOC analyst panel.**

A portfolio project demonstrating a production-shape fraud detection system for FinTech / banking:
a Spring Boot orchestrator, a Python ML scoring service, Kafka streaming, MLflow-tracked models with
drift monitoring (PSI/KS/JS), Prometheus/Grafana observability, Docker Compose for local development
and Kubernetes manifests for deploy.

**What runs today.** The target architecture below is built stage by stage (see Roadmap). In
the code now: the orchestrator's authenticated transaction API (JWT scopes, per-client data
ownership, PostgreSQL via Flyway) and the scoring service it calls synchronously. The scoring
service runs a transparent **rule-based** `HeuristicModel` behind the `ScoringModel` interface:
no trained model, MLflow, Kafka, decision engine, analyst panel or dashboards exist yet.
The scoring outcome taken at intake (score, reasons, rule-set version, or the reason the scorer
was unavailable) is stored with the transaction and returned unchanged by every later read,
also after a restart; older rows report `scoringStatus: NOT_RECORDED`
([ADR 0005](docs/adr/0005-persist-scoring-outcome.md)).

---

## Architecture

```mermaid
flowchart LR
    API[Client / REST]
    GEN["Transaction Generator<br/>(Python)"]
    KAFKA[("Kafka<br/>tx events")]
    ORCH["Orchestrator<br/>Spring Boot 4 · Java 21"]
    SCORE["Scoring Service<br/>FastAPI · Python"]
    DECISION{{"Decision Engine<br/>rules + ML score"}}
    PG[("PostgreSQL<br/>transactions, alerts")]
    REDIS[("Redis<br/>feature store / cache")]
    UI["React SOC Panel<br/>alert queue · HITL"]
    MLFLOW["MLflow Registry"]
    DRIFT["Drift Monitor<br/>PSI / KS / JS"]
    PROM["Prometheus"]
    GRAF["Grafana"]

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
runs the decision engine (hybrid rules + ML score from the scoring service) → status (APPROVED /
REVIEW / BLOCKED) plus the reason is persisted to PostgreSQL → REVIEW/BLOCKED items land in the
SOC analyst queue for human review → analyst feedback closes the loop. A drift monitor watches
scoring distributions over time and raises alerts when distributional drift exceeds threshold.

---

## Roadmap

| Stage | Scope | Status |
|---|---|---|
| 1 | Monorepo, Compose (Postgres + Redis), Spring Boot skeleton, Transaction entity + Flyway, POST/GET `/transactions`, integration tests | **in progress** |
| 2 | FastAPI scoring service + placeholder model, orchestrator → scoring call, dockerize | planned |
| 3 | Decision engine: rules + ML score → APPROVED / REVIEW / BLOCKED + reason | planned |
| 4 | Kafka streaming, synthetic transaction generator, orchestrator consumer + alerts | planned |
| 5 | React SOC analyst panel (alert queue, transaction detail, HITL feedback) | planned |
| 6 | Redis feature store (per-card/customer aggregates), latency measurement | planned |
| 7 | MLflow model registry integration, drift monitor service (PSI/KS/JS) | planned |
| 8 | Prometheus + Grafana dashboards, Kubernetes manifests | planned |

---

## Tech stack

| Layer | Choice |
|---|---|
| Orchestrator | Spring Boot 4.0 · Java 21 · Gradle (Kotlin DSL) |
| Scoring service | FastAPI · Python 3.12 · uv |
| ML model | scikit-learn · XGBoost · SHAP · Optuna (integrated at stage 7) |
| Storage | PostgreSQL 16 · Redis 7.4 |
| Migrations | Flyway 10 |
| Streaming | Apache Kafka (KRaft mode) |
| Frontend | React 18 · TypeScript · Vite |
| MLOps | MLflow registry · drift monitor (PSI/KS/JS) |
| Observability | Prometheus · Grafana |
| Testing | JUnit 5 + Testcontainers · pytest · Vitest + RTL |
| Local dev | Docker Compose v2 |
| Deploy target | Kubernetes |

---

## Quick start

> Status: stage 1 in progress. After stage 1 lands, the orchestrator + Postgres + Redis are runnable.

### Verify the build first (no Docker, no identity provider)

Requires JDK 21 on `PATH` and [uv](https://docs.astral.sh/uv/) (it installs Python 3.12
from `services/scoring/.python-version`). These run the Java↔Python scoring contract
tests from a clean checkout; nothing else needs to be running.

```bash
# Scoring service (Python): expect "13 passed"
cd services/scoring && uv sync --frozen && uv run --frozen python -m pytest

# Orchestrator side of the contract (Java): expect BUILD SUCCESSFUL
cd ../orchestrator && ./gradlew test --tests '*ScoringClientTest' --tests '*ScoringClientConfigTest' --tests '*ScoringPropertiesTest'
```

The full orchestrator suite (`./gradlew test`) also needs a running Docker daemon
(Testcontainers starts PostgreSQL).

For a scripted three-minute walkthrough on synthetic data, see [docs/demo.md](docs/demo.md).

### Run the stack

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
│   └── adr/                     # architecture decision records (0005: stored scoring outcome)
├── services/
│   ├── orchestrator/            # Spring Boot — main API + decision engine
│   ├── scoring/                 # FastAPI — ML scoring                 [stage 2]
│   ├── tx-generator/            # synthetic transaction producer       [stage 4]
│   ├── drift-monitor/           # PSI/KS/JS drift detection            [stage 7]
│   └── frontend/                # React SOC analyst panel              [stage 5]
├── infra/
│   ├── prometheus/                                                  # [stage 8]
│   ├── grafana/                                                     # [stage 8]
│   └── k8s/                                                         # [stage 8]
├── scripts/demo/               # local-only demo token helper
├── shared/contracts/            # OpenAPI specs (Transaction, ...)
├── ml/                          # MLflow integration                    [stage 7]
├── docker-compose.yml
├── .env.example
└── README.md
```

---

## Development conventions

- **Commits:** [Conventional Commits](https://www.conventionalcommits.org/), atomic per change.
- **ADRs:** every non-obvious architectural decision is recorded in `docs/adr/` (Context · Decision · Consequences).
- **Tests:** JUnit 5 with Testcontainers (real Postgres, not mocks) for Spring; pytest for Python; Vitest + RTL for React.
- **Line endings:** LF enforced via `.gitattributes` for Windows/Linux parity.

---

## License

All rights reserved. © 2026 Paweł Jankowicz. No use, copying, modification or distribution without written permission. See [LICENSE](LICENSE).
