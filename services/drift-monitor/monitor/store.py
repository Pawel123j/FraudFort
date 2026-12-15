"""PostgreSQL access: reads score windows and reviews, writes drift_reports (schema owned by the
orchestrator's Flyway migrations V3-V6). Reads only the columns it needs; never card/customer ids."""

from __future__ import annotations

import json

import psycopg

from monitor.report import Report, Reviews, Window

_WINDOW_SQL = """
    SELECT fraud_score, decision, scoring_status, scoring_model_version, created_at
    FROM transactions
    WHERE scoring_status IS NOT NULL
    ORDER BY created_at {order}, id {order}
    LIMIT %(limit)s
"""


def _window(rows: list[tuple]) -> Window:
    rows = sorted(rows, key=lambda r: r[4])
    return Window(
        scores=[float(r[0]) for r in rows if r[2] == "SCORED"],
        decisions=[r[1] for r in rows],
        scoring_statuses=[r[2] for r in rows],
        model_versions=[r[3] for r in rows],
        first_created_at=rows[0][4].isoformat() if rows else None,
        last_created_at=rows[-1][4].isoformat() if rows else None,
    )


def load_windows(conn: psycopg.Connection, reference_size: int, current_size: int) -> tuple[Window, Window]:
    """Reference = the oldest `reference_size` transactions with a recorded outcome (the baseline
    the model was accepted on); current = the newest `current_size`, never overlapping it."""
    with conn.cursor() as cur:
        cur.execute(_WINDOW_SQL.format(order="ASC"), {"limit": reference_size})
        reference_rows = cur.fetchall()
        cur.execute("SELECT count(*) FROM transactions WHERE scoring_status IS NOT NULL")
        total = cur.fetchone()[0]
        newest = max(0, min(current_size, total - len(reference_rows)))
        cur.execute(_WINDOW_SQL.format(order="DESC"), {"limit": newest})
        current_rows = cur.fetchall() if newest else []
    return _window(reference_rows), _window(current_rows)


def load_reviews(conn: psycopg.Connection) -> Reviews:
    with conn.cursor() as cur:
        cur.execute("""
            SELECT count(*), count(*) FILTER (WHERE r.verdict = 'FRAUD')
            FROM analyst_reviews r JOIN transactions t ON t.id = r.transaction_id
            WHERE t.decision IN ('REVIEW', 'BLOCKED')""")
        reviewed, fraud = cur.fetchone()
    return Reviews(reviewed_alerts=reviewed, confirmed_fraud=fraud)


def save_report(conn: psycopg.Connection, report: Report) -> int:
    with conn.cursor() as cur:
        cur.execute("""
            INSERT INTO drift_reports (status, reference_size, current_size, psi, ks_statistic,
                                       js_divergence, details)
            VALUES (%s, %s, %s, %s, %s, %s, %s) RETURNING id""",
                    (report.status, report.reference_size, report.current_size, report.psi,
                     report.ks_statistic, report.js_divergence, json.dumps(report.details, sort_keys=True)))
        report_id = cur.fetchone()[0]
    conn.commit()
    return report_id
