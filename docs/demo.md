# Three-minute technical demo

One real result — the amount crosses the Java → Python boundary in the right unit and changes
the score — and one defended boundary: what a later read of the same record returns.

Everything runs locally on synthetic data. No real identity provider, no external system.

## Before the demo (not timed, ~2 min with warm caches)

Requires Docker, JDK 21 and [uv](https://docs.astral.sh/uv/). From the repository root:

```bash
# 1. Infra with throwaway passwords, generated per demo and never written down
export POSTGRES_PASSWORD=$(python3 -c "import secrets; print(secrets.token_urlsafe(24))")
export REDIS_PASSWORD=$(python3 -c "import secrets; print(secrets.token_urlsafe(24))")
docker compose up -d postgres redis

# 2. Real scoring service (rule-based HeuristicModel)
(cd services/scoring && uv sync --frozen && uv run --frozen uvicorn app.main:app --port 8000) &

# 3. Local demo identity: throwaway key + JWKS served on 127.0.0.1 only
TOKEN=$(uv run --no-project --with 'pyjwt[crypto]' python scripts/demo/demo_token.py)
(cd "${TMPDIR:-/tmp}/fraudfort-demo/jwks" && python3 -m http.server 8099 --bind 127.0.0.1) &

# 4. Orchestrator trusting only that local issuer
(cd services/orchestrator && \
  FRAUDFORT_JWT_ISSUER_URI=https://issuer.demo.local/ \
  FRAUDFORT_JWT_JWK_SET_URI=http://127.0.0.1:8099/jwks.json \
  FRAUDFORT_JWT_AUDIENCE=fraudfort-api ./gradlew bootRun) &
until curl -sf localhost:8080/actuator/health; do sleep 2; done   # {"status":"UP",...}
```

## On stage (3 minutes)

| Time | Say | Do |
|---|---|---|
| 0:00 | *Problem:* a card transaction enters the Java API; the fraud score comes from a separate Python service. If the two sides disagree on the amount's unit (EUR vs cents), every threshold is off by 100×. | Open `services/orchestrator/src/main/java/io/fraudfort/orchestrator/scoring/ScoreRequest.java`: the API `BigDecimal` is passed through unchanged, in major units. |
| 0:40 | *Result:* one cent across the threshold changes the score. | Run **A** (`999.99`) then **B** (`1000.00`) below. |
| 1:30 | *Boundary:* what does a later read return? | Run **C** with the id from B. |
| 2:15 | *Decision defended:* scoring never blocks intake. A slow, failing or out-of-contract scorer yields `UNAVAILABLE` within ~1.2 s, never a fake "0.0, no risk". | Point at the `scoringStatus` field. |
| 2:40 | *Audit trail:* the outcome is stored with the transaction and cannot be rewritten; rows from before that change say `NOT_RECORDED` instead of a made-up score. | Restart the orchestrator (`kill %3`, step 4 again) and repeat **C**: same answer. |

```bash
post() { curl -s -X POST localhost:8080/api/v1/transactions \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d "{\"cardId\":\"tok_demo_card_1\",\"customerId\":\"demo-cust-1\",\"amount\":$1,\"currency\":\"EUR\",\"merchantCategory\":\"5411\",\"country\":\"PL\",\"deviceId\":\"demo-dev-1\",\"occurredAt\":\"2026-06-10T12:34:56.1234565Z\"}"; echo; }

post 999.99    # A -> "fraudScore":0.0,"scoringStatus":"SCORED","scoreReasons":[],"decision":"APPROVED"
post 1000.00   # B -> "fraudScore":0.2,"scoringStatus":"SCORED","scoreReasons":["elevated_amount"]
               #      "decision":"APPROVED","decisionReasons":["score_below_review_threshold"]
               #      "occurredAt":"2026-06-10T12:34:56.123457Z" (stored precision: microseconds)

# C: read B back (paste its id)
curl -s localhost:8080/api/v1/transactions/<id-from-B> -H "Authorization: Bearer $TOKEN"; echo
# -> same id, amount (1000.0000), occurredAt and createdAt as in B, and the same stored outcome:
#    "scoringStatus":"SCORED","fraudScore":0.2,"scoreReasons":["elevated_amount"],
#    "scoringModelVersion":"heuristic-0.1.0","scoredAt":"..." (ADR 0005). The same after a restart.
```

For the whole stack (Kafka, decision engine, analyst panel, drift monitor) see "Run the whole
stack" in the README and [e2e.md](e2e.md).

What to say about the model: it is the rule-based `HeuristicModel` behind the `ScoringModel`
seam. Nothing in this demo uses MLflow or a trained model; that is roadmap stage 7.

## Trust boundaries

| Boundary | What is trusted | Enforced by |
|---|---|---|
| Caller → orchestrator API | only a JWT from the configured issuer, for audience `fraudfort-api`, with a usable `sub` and the route's scope | `SecurityConfig` (401 / 403); routes outside the allow-list are denied |
| Client → client | a client reads only rows whose `client_id` equals its own `sub` | `TransactionService` queries (`findByIdAndClientId`, `findAllByClientId`) |
| Orchestrator → scoring service | nothing: errors, timeouts, missing or out-of-range `fraud_score` become `UNAVAILABLE`; scorer error bodies are not logged | `ScoringClient`, `ScoringClientConfig` timeouts |
| Orchestrator → PostgreSQL | the database stores what the API accepted, verbatim (no masking) | validation in `CreateTransactionRequest` |

## Data, writes and visibility in the demo

| Element | Source | Written to | Visible to |
|---|---|---|---|
| `cardId`, `customerId`, `deviceId` | synthetic literals above (`tok_demo_*`, `demo-*`) — never a real PAN or person | `transactions` table (verbatim) | the owning client; analysts (`transactions:analyst`, not used here) |
| `amount`, `currency`, MCC, country, `occurredAt` | synthetic literals | `transactions` table; sent to the scorer | owner; scorer (not stored there) |
| `client_id` | token `sub` (`demo-client-a`) | `transactions.client_id` | never returned by the API; not sent to the scorer |
| `fraudScore`, `scoreReasons`, `scoringModelVersion`, `scoredAt`, `scoringFailure` | scoring service (failure: orchestrator's category of the outage) | `transactions` table, immutable (ADR 0005) | the owning client; analysts |
| Access token | `demo_token.py`, 15-minute lifetime, scopes `transactions:write transactions:read` | shell variable only | the presenter's terminal; do not paste it on slides |
| Signing key, JWKS | `demo_token.py` | `${TMPDIR:-/tmp}/fraudfort-demo/` (key `0600`), outside the repo | local machine; JWKS served on `127.0.0.1` only |
| Logs | orchestrator / scorer stdout | terminal only | WARN lines carry the transaction id and failure type, never request fields or scorer bodies |

Minimum scopes: `transactions:write` (create) and `transactions:read` (read back). The demo does
not need `transactions:analyst` or `metrics:read`.

## Clean up

```bash
kill %1 %2 %3 2>/dev/null
docker compose down -v
rm -r "${TMPDIR:-/tmp}/fraudfort-demo"
```
