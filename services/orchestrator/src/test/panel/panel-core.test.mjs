// Unit tests for the analyst panel helpers: `node --test src/test/panel/` (Node 20+, no packages).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  alertRow, apiErrorMessage, driftSummary, explain, formatAmount, formatScore,
} from '../../main/resources/static/panel/panel-core.js';

const scored = {
  id: 't1', createdAt: '2026-06-10T12:00:00Z', decision: 'BLOCKED', scoringStatus: 'SCORED',
  fraudScore: 0.85, scoreReasons: ['high_amount', 'high_risk_mcc:gambling'],
  decisionReasons: ['score_at_or_above_block_threshold'], amount: 7500, currency: 'EUR',
  country: 'PL', merchantCategory: '7995', intakeChannel: 'KAFKA', sourceEventId: 'gen-1-000001',
};

test('score shows the stored outcome, never an invented number', () => {
  assert.equal(formatScore(scored), '0.85');
  assert.equal(formatScore({ scoringStatus: 'UNAVAILABLE', scoringFailure: 'TIMEOUT' }), 'n/a (TIMEOUT)');
  assert.equal(formatScore({ scoringStatus: 'NOT_RECORDED' }), 'not recorded');
});

test('amount keeps two decimals and the currency', () => {
  assert.equal(formatAmount({ amount: 1000, currency: 'EUR' }), '1,000.00 EUR');
  assert.equal(formatAmount({ amount: '999.9900', currency: 'PLN' }), '999.99 PLN');
});

test('explanation lists decision rules before scorer signals', () => {
  assert.deepEqual(explain(scored), [
    'rule: score_at_or_above_block_threshold', 'signal: high_amount', 'signal: high_risk_mcc:gambling']);
  assert.deepEqual(explain({}), []);
});

test('alert row carries verdict and channel', () => {
  const open = alertRow({ transaction: scored, review: null });
  assert.equal(open.verdict, null);
  assert.equal(open.channel, 'stream (gen-1-000001)');
  assert.equal(open.where, 'PL / 7995');
  const done = alertRow({ transaction: { ...scored, intakeChannel: 'API' }, review: { verdict: 'FRAUD', analystId: 'analyst-1' } });
  assert.equal(done.verdict, 'FRAUD');
  assert.equal(done.reviewedBy, 'analyst-1');
  assert.equal(done.channel, 'API');
});

test('error messages are specific for auth and conflicts', () => {
  assert.match(apiErrorMessage(401), /Token rejected/);
  assert.match(apiErrorMessage(403), /transactions:analyst/);
  assert.match(apiErrorMessage(409), /Already reviewed/);
  assert.equal(apiErrorMessage(500), 'Request failed (HTTP 500).');
});

test('drift summary flags breached metrics and reports model health', () => {
  const s = driftSummary({
    status: 'DRIFT', createdAt: '2026-06-10T12:00:00Z', referenceSize: 200, currentSize: 200,
    details: {
      model_kind: 'rule-based heuristic (not a trained ML model)',
      thresholds: { psi: 0.2, ks_statistic: 0.15, js_divergence: 0.1 },
      metrics: { psi: 1.234, ks_statistic: 0.4, js_divergence: 0.05 },
      breaches: ['psi', 'ks_statistic'],
      model_health: {
        decision_mix: { APPROVED: 120, REVIEW: 50, BLOCKED: 30 }, mean_score: 0.31,
        scoring_unavailable_rate: 0, model_versions: { 'heuristic-0.1.0': 200 },
        reviewed_alerts: 4, alert_precision: 0.75,
      },
    },
  });
  assert.equal(s.status, 'DRIFT');
  assert.deepEqual(s.rows.slice(0, 3).map((r) => r.breached), [true, true, false]);
  assert.match(s.rows[0].value, /^1\.2340 \(alert at ≥ 0\.20\)$/);
  const byLabel = Object.fromEntries(s.healthRows.map((r) => [r.label, r.value]));
  assert.equal(byLabel['Decision mix'], 'APPROVED 120 · REVIEW 50 · BLOCKED 30');
  assert.match(byLabel['Alert precision (analyst-confirmed fraud / reviewed alerts)'], /^75\.0 % of 4 reviewed$/);
  assert.match(byLabel.Model, /not a trained ML model/);
});

test('drift summary copes with an insufficient-data report', () => {
  const s = driftSummary({ status: 'INSUFFICIENT_DATA', createdAt: 'x', referenceSize: 3, currentSize: 0, details: {} });
  assert.equal(s.rows[0].value, 'n/a (alert at ≥ n/a)');
  assert.match(s.healthRows.at(-1).value, /n\/a \(0 reviewed\)/);
});
