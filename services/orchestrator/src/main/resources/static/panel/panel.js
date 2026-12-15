// Analyst panel: plain ES module, no build step, served by the orchestrator under /panel/.
// Every request carries the analyst's bearer token; nothing is rendered with innerHTML.
import { alertRow, apiErrorMessage, driftSummary } from './panel-core.js';

const TOKEN_KEY = 'fraudfort.analystToken';
let view = 'OPEN';

const $ = (sel) => document.querySelector(sel);

function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k === 'class') node.className = v;
    else if (k.startsWith('on')) node.addEventListener(k.slice(2), v);
    else node.setAttribute(k, v);
  }
  for (const c of children) node.append(c instanceof Node ? c : document.createTextNode(String(c ?? '')));
  return node;
}

async function api(path, options = {}) {
  const token = sessionStorage.getItem(TOKEN_KEY);
  if (!token) throw Object.assign(new Error('No token'), { status: 401 });
  const res = await fetch(path, {
    ...options,
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json', ...(options.headers ?? {}) },
  });
  if (!res.ok) throw Object.assign(new Error(apiErrorMessage(res.status)), { status: res.status });
  return res.status === 204 ? null : res.json();
}

function setStatus(target, text, isError = false) {
  target.textContent = text;
  target.classList.toggle('error', isError);
}

async function review(id, verdict) {
  const note = window.prompt(`Optional note for ${verdict} (max 500 chars):`, '') ?? null;
  if (note === null) return;
  try {
    await api(`/api/v1/transactions/${encodeURIComponent(id)}/review`, {
      method: 'POST', body: JSON.stringify({ verdict, note: note.slice(0, 500) }),
    });
  } catch (e) {
    setStatus($('#alerts-summary'), e.message, true);
  }
  await refresh();
}

function renderAlerts(page) {
  const body = $('#alerts tbody');
  body.replaceChildren();
  for (const alert of page.content) {
    const r = alertRow(alert);
    const verdictCell = r.verdict
      ? el('td', {}, el('span', { class: `badge ${r.verdict}` }, r.verdict), ` by ${r.reviewedBy}`)
      : el('td', {},
        el('button', { type: 'button', class: 'fraud', onclick: () => review(r.id, 'FRAUD') }, 'Fraud'), ' ',
        el('button', { type: 'button', class: 'legit', onclick: () => review(r.id, 'LEGIT') }, 'Legit'));
    body.append(el('tr', { 'data-id': r.id },
      el('td', {}, new Date(r.received).toLocaleString()),
      el('td', {}, el('span', { class: `badge ${r.decision}` }, r.decision)),
      el('td', {}, r.score),
      el('td', {}, el('ul', { class: 'reasons' }, ...r.why.map((w) => el('li', {}, w)))),
      el('td', {}, r.amount),
      el('td', {}, r.where),
      el('td', {}, r.channel),
      verdictCell));
  }
  const label = view === 'OPEN' ? 'open alerts' : 'reviewed alerts';
  setStatus($('#alerts-summary'), `${page.page?.totalElements ?? page.totalElements ?? page.content.length} ${label} (newest first, first page).`);
}

function renderDrift(report) {
  const s = driftSummary(report);
  const status = $('#drift-status');
  status.replaceChildren(el('span', { class: `badge ${s.status}` }, s.status),
    ` drift report from ${new Date(s.createdAt).toLocaleString()}`);
  const metrics = $('#drift-metrics');
  metrics.replaceChildren(...s.rows.flatMap((r) => [el('dt', {}, r.label),
    el('dd', { class: r.breached ? 'error' : '' }, r.value, r.breached ? ' — threshold exceeded' : '')]));
  $('#model-health').replaceChildren(...s.healthRows.flatMap((r) => [el('dt', {}, r.label), el('dd', {}, r.value)]));
}

async function refresh() {
  const monitoring = view === 'MONITORING';
  $('#alerts-view').hidden = monitoring;
  $('#monitoring-view').hidden = !monitoring;
  try {
    if (monitoring) renderDrift(await api('/api/v1/monitoring/drift'));
    else renderAlerts(await api(`/api/v1/alerts?state=${view}&size=50`));
    setStatus($('#auth-status'), 'Connected.');
  } catch (e) {
    const target = monitoring ? $('#drift-status') : $('#alerts-summary');
    setStatus(target, e.message, e.status !== 404);
    if (e.status === 401) setStatus($('#auth-status'), e.message, true);
  }
}

$('#token-form').addEventListener('submit', (ev) => {
  ev.preventDefault();
  sessionStorage.setItem(TOKEN_KEY, $('#token').value.trim());
  $('#token').value = '';
  refresh();
});
$('#logout').addEventListener('click', () => {
  sessionStorage.removeItem(TOKEN_KEY);
  setStatus($('#auth-status'), 'Token removed from this tab.');
});
$('#refresh').addEventListener('click', refresh);
for (const tab of document.querySelectorAll('.tab')) {
  tab.addEventListener('click', () => {
    view = tab.dataset.view;
    for (const t of document.querySelectorAll('.tab')) t.setAttribute('aria-pressed', String(t === tab));
    refresh();
  });
}
if (sessionStorage.getItem(TOKEN_KEY)) refresh();
