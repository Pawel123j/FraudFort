# orchestrator

Spring Boot 4.0 service on Java 21 (virtual threads enabled). Owns the synchronous
transaction API, the streaming consumer (from stage 4), the decision engine, and
the call out to the Python scoring service.

## Local dev

Requires Docker (for Postgres + Redis from the root `docker-compose.yml`) and
JDK 21+ on PATH (the Gradle toolchain handles the rest).

```bash
# from repo root — bring up infra
docker compose up -d

# from services/orchestrator/
./gradlew bootRun

# health check
curl http://localhost:8080/actuator/health
```

## Access

Every `/api/**` request needs a JWT bearer token from the configured issuer and audience
(`FRAUDFORT_JWT_ISSUER_URI`, `FRAUDFORT_JWT_AUDIENCE`). Routes are allow-listed in
`SecurityConfig`; anything not listed is denied.

| Route | Needs |
|---|---|
| `POST /api/v1/transactions` | scope `transactions:write` |
| `GET /api/v1/transactions`, `GET /api/v1/transactions/{id}` | scope `transactions:read` (`transactions:analyst` additionally lifts the own-transactions filter) |
| `GET /actuator/health`, `/actuator/health/**`, `/actuator/info` | nothing (public probes) |
| `GET /actuator/metrics/**`, `/actuator/prometheus` | scope `metrics:read` |
| anything else (other paths, `PUT`/`DELETE`, …) | denied |

The token's `sub` identifies the client that owns the data: a client sees only the
transactions it created (exact, case-sensitive match), and list counts (`totalElements`)
include only those. A token without a `sub`, with a blank one, or with one longer than
255 characters is an invalid token.

Status codes: `401` when no token or an invalid token is sent, `403` when a valid token
lacks the scope or the route is not allow-listed. An invalid token is rejected with `401`
**even on the public probes**, so probes should send no `Authorization` header at all.

## Create response vs. later reads

The `201` body of `POST /api/v1/transactions` is the stored record, so a later
`GET /api/v1/transactions/{id}` returns the same values, with these caveats:

- **Timestamps** (`occurredAt`, `createdAt`) are kept to the **microsecond**: finer input is
  rounded half-up (`…56.1234565Z` → `…56.123457Z`) and both responses show the rounded value.
- **Amounts** are equal as numbers, not as text: the column has scale 4, so `129.90` reads
  back as `129.9000`.
- **The score** (`fraudScore`, `scoringStatus`, `scoreReasons`) appears only in the create
  response; it is not persisted yet (see ADR 0004), so reads omit it.

## Error responses

Every `400` caused by the request document is an RFC 9457 problem
(`Content-Type: application/problem+json`) with `status`, `title`, `detail`, `instance`
and an `errors` list of `"<field>: <message>"` strings:

| Request body | `title` | `errors` |
|---|---|---|
| valid JSON that breaks constraints, e.g. `{}` | `Validation failed` | every violation, sorted, e.g. `["amount: must not be null", "cardId: must not be blank", …]` |
| a value of the wrong type, e.g. `"amount": "abc"` | `Malformed request body` | `["amount: invalid value"]` |
| missing, not JSON, or not an object (`{`, `[]`) | `Malformed request body` | `[]` |

Parser messages are not echoed, so no internal class names leak into responses.

## Scoring service call

`POST /api/v1/transactions` scores each transaction synchronously by calling the
scoring service (`fraudfort.scoring.base-url`, env `SCORING_BASE_URL`). The call never
fails the request: if the scorer is down, answers with an error, or is too slow, the
transaction is still stored and returned with `"scoringStatus": "UNAVAILABLE"` and no
`fraudScore`.

| Property | Default | Meaning |
|---|---|---|
| `fraudfort.scoring.connect-timeout` | `200ms` | Time allowed to open the TCP connection. |
| `fraudfort.scoring.read-timeout` | `1s` | Deadline for the **whole response** (headers and body) once the request is sent — not an idle time between reads. A scorer that answers in time but stalls mid-body still falls back. |

So a slow scorer adds at most about `connect-timeout + read-timeout` (≈ 1.2 s by
default) to the create request.

The scorer is treated as a separate trust zone: a `fraud_score` outside `[0, 1]` is not
accepted (the transaction is returned as `UNAVAILABLE`), and scorer error bodies are never
logged — on contract drift FastAPI's `422` body echoes the request (`card_id`,
`customer_id`, …). The fallback log line names only the transaction id and the failure
type, e.g. `Cause: HTTP 422 (UnprocessableContent)`.

Timeouts are `java.time.Duration` values. Always give a unit (`ms`, `s`, or ISO-8601
such as `PT2S`): a **bare number is read as milliseconds**, so
`FRAUDFORT_SCORING_READ_TIMEOUT=2` means 2 ms — every call would then time out and
fall back — not 2 seconds. Both timeouts must be positive: a zero or negative value
stops the service from starting with
`fraudfort.scoring.<property> must be a positive duration`.

## Tests

```bash
./gradlew test
```

Integration tests start a real PostgreSQL via Testcontainers, so **Docker must be
running** before you run them. No mocks of the database — see ADR 0002 for the rationale.

## Troubleshooting

**`PKIX path building failed` / `unable to find valid certification path` on dependency
download.** You're behind a TLS-intercepting proxy (common in banking — Zscaler, etc.).
The proxy's CA is trusted by the OS but not by the JVM's bundled truststore. Point the
JVM at the OS trust store, e.g. on Windows:

```bash
./gradlew test -Djavax.net.ssl.trustStoreType=Windows-ROOT
```

or set it persistently in `~/.gradle/gradle.properties`:

```properties
systemProp.javax.net.ssl.trustStoreType=Windows-ROOT
```

**First build is slow.** Gradle downloads its distribution, the Java 21 toolchain (via the
Foojay resolver), and all dependencies on the first run. Subsequent runs are cached.

## Build

```bash
./gradlew build       # compile + test + jar
./gradlew bootJar     # just the runnable jar
```
