import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';
import exec from 'k6/execution';

const accepted = new Counter('reservations_accepted');
const soldOut = new Counter('reservations_sold_out');
const shed = new Counter('reservations_shed');
const oversell = new Counter('oversell_units');
const base = __ENV.INVENTORY_URL || 'http://localhost:8081';
const vus = Number(__ENV.VUS || 50);
const iterations = Number(__ENV.ITERATIONS || 300);
const stock = Number(__ENV.STOCK || 100);
const evalKey = __ENV.EVAL_ACCESS_KEY || 'local-development-eval-key';
const evalHeaders = { 'X-Eval-Key': evalKey };

export const options = {
  scenarios: {
    flash: { executor: 'shared-iterations', vus, iterations, maxDuration: __ENV.MAX_DURATION || '2m' },
  },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)'],
  thresholds: {
    oversell_units: ['count==0'],
    http_req_failed: ['rate<0.01'],
    checks: ['rate==1'],
  },
};

http.setResponseCallback(http.expectedStatuses(200, 409, 429));

export function setup() {
  if (vus < 1 || vus > 10000 || iterations < 1 || stock < 1) {
    throw new Error('Invalid VUS, ITERATIONS or STOCK');
  }
  const store = 'k6-' + Date.now() + '-' + Math.random().toString(36).slice(2);
  const response = http.post(base + '/api/eval/setup', JSON.stringify({
    store_id: store, product_id: 'flash-item', stock, users: vus,
  }), { headers: { ...evalHeaders, 'Content-Type': 'application/json' }, tags: { name: 'setup' } });
  if (response.status !== 200) throw new Error('Evaluation setup failed: ' + response.status);
  return { store, users: response.json('users'), stock };
}

export default function (data) {
  const user = data.users[exec.vu.idInTest - 1];
  const response = http.post(base + '/api/cart/reserve', JSON.stringify({
    store_id: data.store, product_id: 'flash-item', qty: 1,
  }), {
    headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + user.token },
    tags: { name: 'reserve' },
  });
  if (![200, 409, 429].includes(response.status)) {
    console.error(JSON.stringify({
      event: 'unexpected_reservation_response',
      status: response.status,
      error_code: response.error_code,
      correlation_id: response.headers['X-Correlation-Id'] || '',
    }));
  }
  accepted.add(response.status === 200 ? 1 : 0);
  soldOut.add(response.status === 409 ? 1 : 0);
  shed.add(response.status === 429 ? 1 : 0);
  check(response, { 'expected reservation response': r => [200, 409, 429].includes(r.status) });
}

export function teardown(data) {
  const response = http.get(base + '/api/eval/stock?store_id=' + encodeURIComponent(data.store)
    + '&product_id=flash-item', { headers: evalHeaders, tags: { name: 'audit' } });
  const valid = check(response, { 'stock audit succeeded': r => r.status === 200 });
  if (!valid) {
    oversell.add(1);
    return;
  }
  const audit = response.json();
  const allocated = audit.held + audit.confirmed;
  oversell.add(Math.max(0, allocated - data.stock, allocated + audit.available - data.stock));
  check(audit, { 'stock conserved': a => a.available >= 0 && a.available + allocated === data.stock });
}

export function handleSummary(data) {
  const metrics = data.metrics;
  const report = {
    requests_per_second: metrics.http_reqs?.values.rate,
    p95_ms: metrics.http_req_duration?.values['p(95)'],
    error_rate: metrics.http_req_failed?.values.rate,
    accepted: metrics.reservations_accepted?.values.count,
    sold_out: metrics.reservations_sold_out?.values.count,
    shed: metrics.reservations_shed?.values.count,
    oversell_units: metrics.oversell_units?.values.count,
  };
  return {
    stdout: JSON.stringify(report, null, 2) + '\n',
    '/results/summary.json': JSON.stringify(data, null, 2),
    '/results/report.json': JSON.stringify(report, null, 2),
  };
}
