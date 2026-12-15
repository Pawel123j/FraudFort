// Pure helpers for the analyst panel (no DOM): unit-tested with `node --test` (panel-core.test.mjs).

export const VIEWS = Object.freeze(['OPEN', 'REVIEWED', 'MONITORING']);

export function formatScore(tx) {
  if (tx.scoringStatus === 'SCORED') return Number(tx.fraudScore).toFixed(2);
  if (tx.scoringStatus === 'UNAVAILABLE') return `n/a (${tx.scoringFailure ?? 'UNKNOWN'})`;
  return 'not recorded';
}

export function formatAmount(tx) {
  const n = Number(tx.amount);
  const text = Number.isFinite(n)
    ? n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
    : String(tx.amount);
  return `${text} ${tx.currency}`;
}

/** Decision reasons first (why it is in the queue), then the scorer's signals. */
export function explain(tx) {
  const decision = (tx.decisionReasons ?? []).map((r) => `rule: ${r}`);
  const signals = (tx.scoreReasons ?? []).map((r) => `signal: ${r}`);
  return [...decision, ...signals];
}

export function alertRow(alert) {
  const tx = alert.transaction;
  return {
    id: tx.id,
    received: tx.createdAt,
    decision: tx.decision,
    score: formatScore(tx),
    why: explain(tx),
    amount: formatAmount(tx),
    where: `${tx.country} / ${tx.merchantCategory}`,
    channel: tx.intakeChannel === 'KAFKA' ? `stream (${tx.sourceEventId})` : 'API',
    verdict: alert.review ? alert.review.verdict : null,
    reviewedBy: alert.review ? alert.review.analystId : null,
  };
}

export function apiErrorMessage(status) {
  switch (status) {
    case 401: return 'Token rejected (expired, wrong issuer or audience). Paste a new one.';
    case 403: return 'Token lacks scope transactions:analyst.';
    case 404: return 'Nothing yet.';
    case 409: return 'Already reviewed by someone else. Refreshing.';
    default: return `Request failed (HTTP ${status}).`;
  }
}

const METRIC_LABELS = {
  psi: 'PSI (population stability index)',
  ks_statistic: 'KS statistic (two-sample)',
  js_divergence: 'Jensen-Shannon divergence (base 2)',
};

function fixed(v, digits = 4) {
  return v === null || v === undefined ? 'n/a' : Number(v).toFixed(digits);
}

/** Turns the latest drift report into rows for the panel. */
export function driftSummary(report) {
  const d = report.details ?? {};
  const thresholds = d.thresholds ?? {};
  const metrics = d.metrics ?? {};
  const breaches = new Set(d.breaches ?? []);
  const rows = Object.keys(METRIC_LABELS).map((key) => ({
    label: METRIC_LABELS[key],
    value: `${fixed(metrics[key])} (alert at ≥ ${fixed(thresholds[key], 2)})`,
    breached: breaches.has(key),
  }));
  rows.push({
    label: 'Windows compared',
    value: `reference ${report.referenceSize} vs current ${report.currentSize} scored transactions`,
    breached: false,
  });
  const health = d.model_health ?? {};
  const mix = health.decision_mix ?? {};
  const healthRows = [
    { label: 'Model', value: d.model_kind ?? 'unknown' },
    { label: 'Model versions', value: Object.entries(health.model_versions ?? {}).map(([k, v]) => `${k}: ${v}`).join(', ') || 'n/a' },
    { label: 'Decision mix', value: ['APPROVED', 'REVIEW', 'BLOCKED'].map((k) => `${k} ${mix[k] ?? 0}`).join(' · ') },
    { label: 'Mean score', value: fixed(health.mean_score, 3) },
    { label: 'Scorer unavailable', value: health.scoring_unavailable_rate == null ? 'n/a' : `${(health.scoring_unavailable_rate * 100).toFixed(1)} %` },
    {
      label: 'Alert precision (analyst-confirmed fraud / reviewed alerts)',
      value: health.alert_precision == null
        ? `n/a (${health.reviewed_alerts ?? 0} reviewed)`
        : `${(health.alert_precision * 100).toFixed(1)} % of ${health.reviewed_alerts} reviewed`,
    },
  ];
  return { status: report.status, createdAt: report.createdAt, rows, healthRows };
}
