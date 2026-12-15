-- V6: model and drift monitoring reports (stage 7).
--
-- Written by services/drift-monitor, which compares the recent fraud-score distribution with a
-- reference window (PSI, Kolmogorov-Smirnov, Jensen-Shannon) and summarises model health
-- (decision mix, scorer availability, analyst-confirmed precision). The orchestrator only reads
-- the latest report for the analyst panel. `details` holds the full JSON report.
CREATE TABLE drift_reports (
    id              BIGSERIAL        PRIMARY KEY,
    created_at      TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    status          VARCHAR(20)      NOT NULL
                    CHECK (status IN ('OK', 'DRIFT', 'INSUFFICIENT_DATA')),
    reference_size  INTEGER          NOT NULL CHECK (reference_size >= 0),
    current_size    INTEGER          NOT NULL CHECK (current_size >= 0),
    psi             DOUBLE PRECISION,
    ks_statistic    DOUBLE PRECISION,
    js_divergence   DOUBLE PRECISION,
    details         TEXT             NOT NULL
);

CREATE INDEX idx_drift_reports_created ON drift_reports (created_at DESC);
