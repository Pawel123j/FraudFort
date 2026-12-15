"""Drift monitor process: periodic reports plus a small HTTP API (stdlib only).

    GET  /health   liveness
    GET  /report   latest report (JSON), 404 before the first run
    POST /run      compute a report now and return it (used by the E2E test and the demo)
    GET  /metrics  Prometheus text format (psi, ks, js, status, decision mix)

Configuration (environment): POSTGRES_HOST/PORT/DB/USER/PASSWORD, DRIFT_REFERENCE_SIZE (200),
DRIFT_CURRENT_SIZE (200), DRIFT_MIN_WINDOW (50), DRIFT_PSI (0.2), DRIFT_KS (0.15), DRIFT_JS (0.1),
DRIFT_INTERVAL_SECONDS (60, 0 = only on POST /run), DRIFT_PORT (8001).
"""

from __future__ import annotations

import json
import logging
import os
import threading
from dataclasses import asdict
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import psycopg

from monitor.report import Report, Thresholds, build_report
from monitor.store import load_reviews, load_windows, save_report

log = logging.getLogger("drift-monitor")


class Monitor:
    def __init__(self, dsn: str, reference_size: int, current_size: int, thresholds: Thresholds):
        self.dsn = dsn
        self.reference_size = reference_size
        self.current_size = current_size
        self.thresholds = thresholds
        self.latest: dict | None = None
        self._lock = threading.Lock()

    def run_once(self) -> dict:
        with self._lock, psycopg.connect(self.dsn) as conn:
            reference, current = load_windows(conn, self.reference_size, self.current_size)
            report: Report = build_report(reference, current, load_reviews(conn), self.thresholds)
            report_id = save_report(conn, report)
        self.latest = {"id": report_id, **asdict(report)}
        log.info("drift report %s: %s (psi=%s ks=%s js=%s, ref=%s cur=%s)", report_id, report.status,
                 report.psi, report.ks_statistic, report.js_divergence, report.reference_size,
                 report.current_size)
        return self.latest


def prometheus_text(latest: dict | None) -> str:
    lines = ["# HELP fraudfort_drift_report_available 1 when a drift report exists",
             "# TYPE fraudfort_drift_report_available gauge",
             f"fraudfort_drift_report_available {1 if latest else 0}"]
    if not latest:
        return "\n".join(lines) + "\n"
    for key in ("psi", "ks_statistic", "js_divergence"):
        if latest.get(key) is not None:
            lines += [f"# TYPE fraudfort_drift_{key} gauge", f"fraudfort_drift_{key} {latest[key]}"]
    lines.append("# TYPE fraudfort_drift_status gauge")
    for status in ("OK", "DRIFT", "INSUFFICIENT_DATA"):
        lines.append(f'fraudfort_drift_status{{status="{status}"}} {1 if latest["status"] == status else 0}')
    mix = latest["details"].get("model_health", {}).get("decision_mix", {})
    lines.append("# TYPE fraudfort_window_decisions gauge")
    for decision, count in mix.items():
        lines.append(f'fraudfort_window_decisions{{decision="{decision}"}} {count}')
    return "\n".join(lines) + "\n"


def make_handler(monitor: Monitor):
    class Handler(BaseHTTPRequestHandler):
        def _send(self, status: int, body: str, content_type: str = "application/json") -> None:
            data = body.encode()
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self) -> None:  # noqa: N802 - http.server API
            if self.path == "/health":
                self._send(200, json.dumps({"status": "UP"}))
            elif self.path == "/report":
                if monitor.latest is None:
                    self._send(404, json.dumps({"detail": "no report yet"}))
                else:
                    self._send(200, json.dumps(monitor.latest, default=str))
            elif self.path == "/metrics":
                self._send(200, prometheus_text(monitor.latest), "text/plain; version=0.0.4")
            else:
                self._send(404, json.dumps({"detail": "not found"}))

        def do_POST(self) -> None:  # noqa: N802
            if self.path != "/run":
                self._send(404, json.dumps({"detail": "not found"}))
                return
            try:
                self._send(200, json.dumps(monitor.run_once(), default=str))
            except psycopg.Error as ex:
                log.warning("drift run failed: %s", type(ex).__name__)
                self._send(503, json.dumps({"detail": "database unavailable"}))

        def log_message(self, fmt: str, *args) -> None:  # quieter access log
            log.debug(fmt, *args)

    return Handler


def _dsn() -> str:
    password = os.environ.get("POSTGRES_PASSWORD")
    if not password:
        raise SystemExit("POSTGRES_PASSWORD is required")
    return psycopg.conninfo.make_conninfo(
        host=os.environ.get("POSTGRES_HOST", "localhost"), port=os.environ.get("POSTGRES_PORT", "5432"),
        dbname=os.environ.get("POSTGRES_DB", "fraudfort"), user=os.environ.get("POSTGRES_USER", "fraudfort"),
        password=password)


def main() -> None:
    logging.basicConfig(level=os.environ.get("DRIFT_LOG_LEVEL", "INFO"),
                        format="%(asctime)s %(levelname)s %(name)s %(message)s")
    env = os.environ.get
    monitor = Monitor(_dsn(), int(env("DRIFT_REFERENCE_SIZE", "200")), int(env("DRIFT_CURRENT_SIZE", "200")),
                      Thresholds(psi=float(env("DRIFT_PSI", "0.2")), ks_statistic=float(env("DRIFT_KS", "0.15")),
                                 js_divergence=float(env("DRIFT_JS", "0.1")),
                                 min_window=int(env("DRIFT_MIN_WINDOW", "50"))))
    interval = float(env("DRIFT_INTERVAL_SECONDS", "60"))
    stop = threading.Event()

    def loop() -> None:
        while not stop.wait(interval):
            try:
                monitor.run_once()
            except psycopg.Error as ex:  # schema not migrated yet, DB restarting, ...
                log.warning("scheduled drift run failed: %s", type(ex).__name__)

    if interval > 0:
        threading.Thread(target=loop, name="drift-loop", daemon=True).start()
    server = ThreadingHTTPServer((env("DRIFT_BIND", "0.0.0.0"), int(env("DRIFT_PORT", "8001"))), make_handler(monitor))
    log.info("drift monitor listening on %s:%s (interval %ss)", *server.server_address, interval)
    try:
        server.serve_forever()
    finally:
        stop.set()


if __name__ == "__main__":
    main()
