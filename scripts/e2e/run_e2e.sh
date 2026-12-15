#!/usr/bin/env bash
# FraudFort end-to-end test from a clean checkout, on synthetic data only.
#
#   scripts/e2e/run_e2e.sh                         # everything in containers (CI default)
#   FRAUDFORT_E2E_MODE=host scripts/e2e/run_e2e.sh # Postgres + Kafka in containers, the
#                                                  # services on the host (no image builds)
#
# Needs: Docker with Compose v2, JDK 21, uv, python3. Generates throwaway passwords and a
# throwaway signing key per run; nothing is written to the repository except
# e2e-summary.json (gitignored). Leaves nothing running: the trap tears everything down.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
MODE=${FRAUDFORT_E2E_MODE:-containers}
WORK=$(mktemp -d)
export FRAUDFORT_DEMO_DIR="$WORK/demo"
export POSTGRES_PASSWORD; POSTGRES_PASSWORD=$(python3 -c "import secrets; print(secrets.token_urlsafe(24))")
export REDIS_PASSWORD; REDIS_PASSWORD=$(python3 -c "import secrets; print(secrets.token_urlsafe(24))")
export DRIFT_INTERVAL_SECONDS=0   # reports only when the test asks (POST /run)
export KAFKA_PORT=${KAFKA_PORT:-9094}
COMPOSE=(docker compose -f "$ROOT/docker-compose.yml" --profile stack --profile tools)
PIDS=()

cleanup() {
  local code=$?
  if [ "$code" -ne 0 ]; then
    echo "::group::stack logs (failure)"
    "${COMPOSE[@]}" logs --no-color --tail 200 || true
    for f in "$WORK"/*.log; do [ -f "$f" ] && { echo "--- $f"; tail -n 100 "$f"; }; done
    echo "::endgroup::"
  fi
  for pid in "${PIDS[@]}"; do kill "$pid" 2>/dev/null || true; done
  if [ -f "$WORK/orchestrator.pid" ]; then kill "$(cat "$WORK/orchestrator.pid")" 2>/dev/null || true; fi
  "${COMPOSE[@]}" down -v --remove-orphans >/dev/null 2>&1 || true
  rm -rf "$WORK"
  exit "$code"
}
trap cleanup EXIT

echo "== Demo identity (throwaway key, 30-minute tokens)"
token() {
  uv run --no-project --with 'pyjwt[crypto]' python "$ROOT/scripts/demo/demo_token.py" \
    --dir "$FRAUDFORT_DEMO_DIR" --ttl 1800 "$@"
}
export CLIENT_TOKEN; CLIENT_TOKEN=$(token --sub demo-client-a --scope "transactions:write transactions:read")
export ANALYST_TOKEN; ANALYST_TOKEN=$(token --sub analyst-1 --scope "transactions:read transactions:analyst metrics:read")
chmod 755 "$FRAUDFORT_DEMO_DIR" "$FRAUDFORT_DEMO_DIR/jwks"; chmod 644 "$FRAUDFORT_DEMO_DIR/jwks/jwks.json"

echo "== Orchestrator jar"
(cd "$ROOT/services/orchestrator" && ./gradlew bootJar --no-daemon -q)

if [ "$MODE" = containers ]; then
  echo "== Build and start the whole stack"
  "${COMPOSE[@]}" build
  "${COMPOSE[@]}" up -d --wait --wait-timeout 300 postgres redis scoring kafka demo-jwks orchestrator drift-monitor
  export GEN_CMD="${COMPOSE[*]} run --rm -T tx-generator"
  export RESTART_CMD="${COMPOSE[*]} restart orchestrator"
elif [ "$MODE" = host ]; then
  echo "== Infra in containers, services on the host"
  "${COMPOSE[@]}" up -d --wait --wait-timeout 300 postgres kafka
  (cd "$ROOT/services/scoring" && uv sync --frozen -q && exec uv run --frozen uvicorn app.main:app \
      --host 127.0.0.1 --port 8000) > "$WORK/scoring.log" 2>&1 &
  PIDS+=($!)
  python3 -m http.server 8099 --bind 127.0.0.1 --directory "$FRAUDFORT_DEMO_DIR/jwks" > "$WORK/jwks.log" 2>&1 &
  PIDS+=($!)
  cat > "$WORK/orchestrator.sh" <<SH
#!/usr/bin/env bash
[ -f "$WORK/orchestrator.pid" ] && { kill \$(cat "$WORK/orchestrator.pid") 2>/dev/null; sleep 3; }
POSTGRES_HOST=127.0.0.1 KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:$KAFKA_PORT FRAUDFORT_KAFKA_ENABLED=true \
FRAUDFORT_JWT_ISSUER_URI=https://issuer.demo.local/ FRAUDFORT_JWT_JWK_SET_URI=http://127.0.0.1:8099/jwks.json \
FRAUDFORT_JWT_AUDIENCE=fraudfort-api POSTGRES_PASSWORD='$POSTGRES_PASSWORD' \
  nohup java -jar "$ROOT/services/orchestrator/build/libs/orchestrator.jar" >> "$WORK/orchestrator.log" 2>&1 &
echo \$! > "$WORK/orchestrator.pid"
SH
  chmod +x "$WORK/orchestrator.sh"
  "$WORK/orchestrator.sh"
  until curl -sf http://127.0.0.1:8080/actuator/health >/dev/null; do sleep 2; done
  (cd "$ROOT/services/drift-monitor" && uv sync --frozen -q && POSTGRES_HOST=127.0.0.1 DRIFT_BIND=127.0.0.1 \
      exec uv run --frozen python -m monitor.service) > "$WORK/drift.log" 2>&1 &
  PIDS+=($!)
  (cd "$ROOT/services/tx-generator" && uv sync --frozen -q)
  export GEN_CMD="uv run --directory $ROOT/services/tx-generator --frozen python -m generator.cli --bootstrap 127.0.0.1:$KAFKA_PORT"
  export RESTART_CMD="$WORK/orchestrator.sh"
else
  echo "FRAUDFORT_E2E_MODE must be containers or host" >&2
  exit 2
fi

echo "== End-to-end checks"
python3 "$ROOT/scripts/e2e/check_stack.py" --summary "$ROOT/e2e-summary.json"
