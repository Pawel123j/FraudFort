"""End-to-end check of the running FraudFort stack, on synthetic data only.

Drives the whole path generator -> Kafka -> orchestrator (scoring service + decision engine)
-> PostgreSQL -> analyst API/panel -> drift monitor, and asserts known results. Stdlib only.
Started by scripts/e2e/run_e2e.sh, which brings the stack up from a clean checkout.

Environment:
    ORCH_URL        orchestrator base URL            (default http://127.0.0.1:8080)
    DRIFT_URL       drift monitor base URL           (default http://127.0.0.1:8001)
    ANALYST_TOKEN   JWT: transactions:read transactions:analyst metrics:read
    CLIENT_TOKEN    JWT: transactions:write transactions:read (no analyst scope)
    GEN_CMD         command that runs generator.cli, e.g. "docker compose --profile tools run --rm -T tx-generator"
    RESTART_CMD     command that restarts the orchestrator (stored outcome must survive it)
"""

from __future__ import annotations

import argparse
import json
import os
import shlex
import subprocess
import sys
import time
import urllib.error
import urllib.request

ORCH = os.environ.get("ORCH_URL", "http://127.0.0.1:8080").rstrip("/")
DRIFT = os.environ.get("DRIFT_URL", "http://127.0.0.1:8001").rstrip("/")
ANALYST = os.environ.get("ANALYST_TOKEN", "")
CLIENT = os.environ.get("CLIENT_TOKEN", "")

# Expected outcomes. Derived from the deterministic generator (services/tx-generator), the
# rule-based HeuristicModel (services/scoring) and the default decision policy; documented in
# docs/e2e.md. A change in any of them must update this table and the docs together.
GOLDEN = {
    "golden-approve": ("APPROVED", 0.0, ["score_below_review_threshold"], []),
    "golden-review": ("REVIEW", 0.4, ["score_at_or_above_review_threshold"], ["elevated_amount", "off_hours_utc"]),
    "golden-block": ("BLOCKED", 0.7, ["score_at_or_above_block_threshold"], ["high_amount", "high_risk_mcc:gambling"]),
    "golden-amount": ("REVIEW", 0.4, ["score_at_or_above_review_threshold", "amount_at_or_above_review_limit"],
                      ["high_amount"]),
}
BASELINE_2_MIX = {"APPROVED": 198, "REVIEW": 2, "BLOCKED": 0}
SHIFTED_3_MIX = {"APPROVED": 116, "REVIEW": 65, "BLOCKED": 19}

results: list[tuple[str, bool, str]] = []


class CheckFailed(AssertionError):
    pass


def check(name: str, ok: bool, detail: str = "") -> None:
    results.append((name, ok, detail))
    print(f"[{'PASS' if ok else 'FAIL'}] {name}{' - ' + detail if detail else ''}", flush=True)
    if not ok:
        raise CheckFailed(name)


def http(method: str, url: str, token: str | None = None, body: dict | None = None) -> tuple[int, object, dict]:
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    if data is not None:
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=15) as res:
            raw = res.read().decode()
            status, headers = res.status, dict(res.headers)
    except urllib.error.HTTPError as err:
        raw = err.read().decode()
        status, headers = err.code, dict(err.headers)
    try:
        payload: object = json.loads(raw) if raw else None
    except json.JSONDecodeError:
        payload = raw
    return status, payload, headers


def wait_for(what: str, probe, timeout: float = 180, every: float = 2):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        try:
            last = probe()
            if last:
                return last
        except (urllib.error.URLError, ConnectionError, TimeoutError, OSError) as ex:
            last = ex
        time.sleep(every)
    check(f"wait: {what}", False, f"timed out after {timeout}s (last: {last!r})")


def publish(*args: str) -> None:
    cmd = shlex.split(os.environ["GEN_CMD"]) + list(args)
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=300)
    check(f"publish {' '.join(args)}", proc.returncode == 0, (proc.stdout + proc.stderr).strip()[-300:])


def total_transactions() -> int:
    status, page, _ = http("GET", f"{ORCH}/api/v1/transactions?size=1", ANALYST)
    return page["totalElements"] if status == 200 else -1


def wait_total(expected: int) -> None:
    wait_for(f"{expected} transactions stored", lambda: total_transactions() >= expected)
    time.sleep(3)  # anything extra (a duplicate or a poison message stored by mistake) shows up now
    actual = total_transactions()
    check(f"exactly {expected} transactions stored", actual == expected, f"got {actual}")


def all_transactions() -> list[dict]:
    out, page_no = [], 0
    while True:
        status, page, _ = http("GET", f"{ORCH}/api/v1/transactions?size=100&page={page_no}&sort=createdAt", ANALYST)
        if status != 200:
            check("list transactions as analyst", False, f"HTTP {status}")
        out += page["content"]
        if page_no + 1 >= page["totalPages"]:
            return out
        page_no += 1


def by_event(txs: list[dict]) -> dict[str, dict]:
    return {t["sourceEventId"]: t for t in txs if t.get("sourceEventId")}


def metric(name: str) -> float:
    status, text, _ = http("GET", f"{ORCH}/actuator/prometheus", ANALYST)
    if status != 200:
        check("read /actuator/prometheus with metrics:read", False, f"HTTP {status}")
    total = 0.0
    for line in str(text).splitlines():
        if line.startswith(name + "{") or line.startswith(name + " "):
            total += float(line.rsplit(" ", 1)[1])
    return total


def run_drift() -> dict:
    status, report, _ = http("POST", f"{DRIFT}/run")
    check("drift monitor run", status == 200, f"HTTP {status}")
    return report


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--summary", help="write results as JSON here")
    args = parser.parse_args()
    try:
        steps()
    except CheckFailed:
        pass
    finally:
        if args.summary:
            with open(args.summary, "w") as fh:
                json.dump([{"check": n, "ok": ok, "detail": d} for n, ok, d in results], fh, indent=2)
    failed = [n for n, ok, _ in results if not ok]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    return 1 if failed else 0


def steps() -> None:
    wait_for("orchestrator health", lambda: http("GET", f"{ORCH}/actuator/health")[0] == 200)
    wait_for("drift monitor health", lambda: http("GET", f"{DRIFT}/health")[0] == 200)

    # --- Trust boundaries --------------------------------------------------------------
    check("API without token is 401", http("GET", f"{ORCH}/api/v1/alerts")[0] == 401)
    check("alerts need the analyst scope (403 for a client token)",
          http("GET", f"{ORCH}/api/v1/alerts", CLIENT)[0] == 403)
    status, body, headers = http("GET", f"{ORCH}/panel/index.html")
    check("analyst panel served with strict CSP", status == 200 and "FraudFort" in str(body)
          and "default-src 'self'" in headers.get("Content-Security-Policy", ""))

    # --- Phase 1: golden events + baseline = reference window --------------------------
    publish("--golden")
    publish("--seed", "1", "--count", "196", "--profile", "baseline")
    wait_total(200)
    txs = all_transactions()
    events = by_event(txs)
    check("every event stored via KAFKA by the generator's client id",
          all(t["intakeChannel"] == "KAFKA" for t in txs) and len(events) == 200)
    check("every transaction scored by the real scoring service",
          all(t["scoringStatus"] == "SCORED" and t["scoringModelVersion"] == "heuristic-0.1.0" for t in txs))
    for event_id, (decision, score, decision_reasons, score_reasons) in GOLDEN.items():
        t = events.get(event_id, {})
        check(f"{event_id}: {decision}, score {score}",
              t.get("decision") == decision and t.get("fraudScore") == score
              and t.get("decisionReasons") == decision_reasons and t.get("scoreReasons") == score_reasons,
              json.dumps({k: t.get(k) for k in ("decision", "fraudScore", "decisionReasons", "scoreReasons")}))

    # --- Phase 2: redelivery, poison messages, more baseline ---------------------------
    duplicates_before = metric("fraudfort_intake_duplicates_total")
    rejected_before = metric("fraudfort_intake_rejected_total")
    publish("--golden")   # redelivered: must not be stored again
    publish("--poison")   # invalid: dead-letter topic, nothing stored
    publish("--seed", "2", "--count", "200", "--profile", "baseline")
    wait_total(400)
    check("4 redelivered golden events counted as duplicates",
          metric("fraudfort_intake_duplicates_total") - duplicates_before == 4)
    check("3 poison messages rejected to the dead-letter topic",
          metric("fraudfort_intake_rejected_total") - rejected_before == 3)

    report = run_drift()
    check("drift: same traffic -> OK", report["status"] == "OK",
          f"psi={report['psi']} ks={report['ks_statistic']} js={report['js_divergence']}")
    check("drift windows are 200 vs 200", report["reference_size"] == 200 and report["current_size"] == 200)
    check("model health: decision mix of baseline seed 2",
          report["details"]["model_health"]["decision_mix"] == BASELINE_2_MIX,
          str(report["details"]["model_health"]["decision_mix"]))

    # --- Analyst loop --------------------------------------------------------------------
    status, alerts, _ = http("GET", f"{ORCH}/api/v1/alerts?state=OPEN&size=100", ANALYST)
    open_events = {a["transaction"].get("sourceEventId") for a in alerts["content"]}
    check("open alert queue holds the golden REVIEW/BLOCKED events and not the approved one",
          status == 200 and {"golden-review", "golden-block", "golden-amount"} <= open_events
          and "golden-approve" not in open_events)
    block_id = events["golden-block"]["id"]
    review_id = events["golden-review"]["id"]
    status, created, _ = http("POST", f"{ORCH}/api/v1/transactions/{block_id}/review", ANALYST,
                              {"verdict": "FRAUD", "note": "synthetic: confirmed in E2E"})
    check("analyst confirms golden-block as FRAUD", status == 201 and created["verdict"] == "FRAUD")
    status, _, _ = http("POST", f"{ORCH}/api/v1/transactions/{block_id}/review", ANALYST, {"verdict": "LEGIT"})
    check("second verdict on the same transaction is refused (409)", status == 409)
    status, _, _ = http("POST", f"{ORCH}/api/v1/transactions/{review_id}/review", ANALYST,
                        {"verdict": "LEGIT"})
    check("analyst marks golden-review as LEGIT", status == 201)
    status, reviewed, _ = http("GET", f"{ORCH}/api/v1/alerts?state=REVIEWED", ANALYST)
    check("reviewed queue shows both verdicts", status == 200 and reviewed["totalElements"] == 2)

    # --- Phase 3: distribution shift -----------------------------------------------------
    publish("--seed", "3", "--count", "200", "--profile", "shifted")
    wait_total(600)
    report = run_drift()
    health = report["details"]["model_health"]
    check("drift: shifted traffic -> DRIFT on PSI, KS and JS",
          report["status"] == "DRIFT"
          and set(report["details"]["breaches"]) == {"psi", "ks_statistic", "js_divergence"},
          f"psi={report['psi']} ks={report['ks_statistic']} js={report['js_divergence']}")
    check("model health: decision mix of shifted seed 3", health["decision_mix"] == SHIFTED_3_MIX,
          str(health["decision_mix"]))
    check("model health: alert precision 1 of 2 reviewed", health["reviewed_alerts"] == 2
          and health["confirmed_fraud"] == 1 and health["alert_precision"] == 0.5)
    check("report is labelled as a rule-based model, not trained ML",
          "not a trained ML model" in report["details"]["model_kind"])
    status, latest, _ = http("GET", f"{ORCH}/api/v1/monitoring/drift", ANALYST)
    check("orchestrator serves the latest drift report to the panel",
          status == 200 and latest["status"] == "DRIFT" and latest["id"] == report["id"])

    # --- Durability: restart the orchestrator ----------------------------------------------
    restart = os.environ.get("RESTART_CMD")
    if restart:
        before = {k: events["golden-block"][k] for k in ("decision", "fraudScore", "decisionReasons", "scoredAt")}
        subprocess.run(restart, shell=True, check=True, timeout=180)
        wait_for("orchestrator health after restart", lambda: http("GET", f"{ORCH}/actuator/health")[0] == 200)
        status, after, _ = http("GET", f"{ORCH}/api/v1/transactions/{block_id}", ANALYST)
        check("stored decision and score unchanged after restart",
              status == 200 and {k: after[k] for k in before} == before)
        status, review, _ = http("GET", f"{ORCH}/api/v1/transactions/{block_id}/review", ANALYST)
        check("analyst verdict unchanged after restart", status == 200 and review["verdict"] == "FRAUD")
        check("no event re-ingested after restart (committed offsets)", total_transactions() == 600)


if __name__ == "__main__":
    sys.exit(main())
