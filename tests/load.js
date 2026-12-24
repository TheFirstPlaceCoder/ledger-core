import http from 'k6/http';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

const base = __ENV.LEDGER_BASE_URL || 'http://localhost:8080';
const client = __ENV.LEDGER_CLIENT_TOKEN || 'local-ledger-client';
const admin = __ENV.LEDGER_ADMIN_TOKEN || 'local-ledger-admin';
const walletCount = 16;
const vus = Number(__ENV.LEDGER_LOAD_VUS || '8');
const duration = __ENV.LEDGER_LOAD_DURATION || '25s';

const latency = new Trend('transfer_latency_ms', true);
const settled = new Trend('successful_transfer_latency_ms', true);
const posted = new Counter('transfer_posted');
const declined = new Counter('transfer_declined');
const unexpected = new Counter('transfer_unexpected');

export const options = {
  discardResponseBodies: false,
  summaryTrendStats: ['min', 'med', 'p(95)', 'p(99)', 'max', 'count'],
  scenarios: {
    warmup: { executor: 'constant-vus', vus, duration: '5s', gracefulStop: '1s' },
    measured: { executor: 'constant-vus', vus, duration, startTime: '6s', gracefulStop: '1s' },
  },
  thresholds: { transfer_unexpected: ['count==0'], transfer_posted: ['count>0'] },
};

function post(path, body, token, key) {
  const headers = { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' };
  if (key) headers['Idempotency-Key'] = key;
  return http.post(base + '/api/v1' + path, JSON.stringify(body), {
    headers, timeout: '8s', responseCallback: http.expectedStatuses(path === '/admin/reconciliation' ? 200 : 201, 422),
  });
}

function requireStatus(response, status, label) {
  if (response.status !== status) exec.test.abort(label + ' returned ' + response.status);
}

export function setup() {
  const run = 'load-' + Date.now() + '-' + Math.floor(Math.random() * 1000000);
  const wallets = [];
  for (let index = 0; index <= walletCount; index++) {
    const created = post('/accounts', { currency: 'USD' }, client);
    requireStatus(created, 201, 'create wallet');
    const accountId = created.json('id');
    wallets.push(accountId);
    const amountMinor = index === 0 ? 5000 : 100000;
    const funding = post('/fundings', { accountId, currency: 'USD', amountMinor }, admin, run + '-fund-' + index);
    requireStatus(funding, 201, 'fund wallet');
  }
  return { run, wallets };
}

export default function (data) {
  const iteration = exec.scenario.iterationInTest;
  const user = exec.vu.idInTest;
  const hot = iteration % 20 < 7;
  const index = (iteration * 7 + user) % walletCount;
  const source = hot ? 0 : 1 + index;
  const destination = hot ? 1 + index : 1 + (index + 1 + iteration % (walletCount - 1)) % walletCount;
  const key = data.run + '-' + exec.scenario.name + '-' + user + '-' + iteration;
  const response = post('/transfers', {
    fromAccountId: data.wallets[source],
    toAccountId: data.wallets[destination],
    amountMinor: hot ? 100 : 1 + iteration % 20,
    currency: 'USD',
  }, client, key);

  if (exec.scenario.name === 'measured') {
    const success = response.status === 201;
    const expectedDecline = hot && response.status === 422 && response.json('code') === 'INSUFFICIENT_FUNDS';
    latency.add(response.timings.duration);
    posted.add(success ? 1 : 0);
    declined.add(expectedDecline ? 1 : 0);
    unexpected.add(success || expectedDecline ? 0 : 1);
    if (success) settled.add(response.timings.duration);
  }
}

export function teardown(data) {
  let postedTotal = 0;
  for (const account of data.wallets) {
    const response = http.get(base + '/api/v1/accounts/' + account, {
      headers: { Authorization: 'Bearer ' + client },
    });
    requireStatus(response, 200, 'read balance');
    if (response.json('availableMinor') < 0) exec.test.abort('Negative available balance');
    postedTotal += response.json('postedMinor');
  }
  if (postedTotal !== walletCount * 100000 + 5000) exec.test.abort('Wallet funds were not conserved');
  const reconciliation = post('/admin/reconciliation', null, admin);
  requireStatus(reconciliation, 200, 'reconcile');
  if (reconciliation.json('mismatchCount') !== 0) exec.test.abort('Projection mismatch');
}

export function handleSummary(summary) {
  const values = (metric) => summary.metrics[metric] ? summary.metrics[metric].values : {};
  const result = {
    vus,
    warmup: '5s',
    measured_duration: duration,
    posted: values('transfer_posted').count,
    expected_insufficient_funds: values('transfer_declined').count,
    unexpected: values('transfer_unexpected').count,
    transfer_ms: values('transfer_latency_ms'),
    successful_transfer_ms: values('successful_transfer_latency_ms'),
    k6_http_requests: values('http_reqs'),
  };
  const json = JSON.stringify(result, null, 2) + '\n';
  return { stdout: json, [__ENV.LEDGER_LOAD_REPORT || 'test-reports/load-summary.json']: json };
}
