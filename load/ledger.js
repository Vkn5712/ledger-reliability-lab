// Steady, realistic traffic for the ledger API: half transfers, a quarter balance reads,
// a quarter statements. Used by the game days and by the Kubernetes zero-downtime test.
//
//   BASE_URL       where the API is (default http://localhost:8080)
//   RATE           requests per second (default 20)
//   DURATION       how long to run (default 5m)
//   ACCOUNTS       accounts to spread traffic over; created in setup() if missing (default 20)
//   MAX_FAIL_RATE  if set, the run fails when the share of failed requests is above it
//                  (the rollout test sets 0: not one request may fail)
import http from 'k6/http';
import { check } from 'k6';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const ACCOUNTS = parseInt(__ENV.ACCOUNTS || '20', 10);
const JSON_HEADERS = { 'Content-Type': 'application/json' };

export const options = {
  scenarios: {
    steady: {
      executor: 'constant-arrival-rate',
      rate: parseInt(__ENV.RATE || '20', 10),
      timeUnit: '1s',
      duration: __ENV.DURATION || '5m',
      preAllocatedVUs: 20,
      maxVUs: 200,
    },
  },
  thresholds: __ENV.MAX_FAIL_RATE !== undefined
    ? { http_req_failed: [`rate<=${__ENV.MAX_FAIL_RATE}`] }
    : {},
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

// 422 (insufficient funds) is a correct answer, not a failure.
http.setResponseCallback(http.expectedStatuses({ min: 200, max: 299 }, 422));

export function setup() {
  const ids = [];
  for (let i = 1; i <= ACCOUNTS; i++) {
    // 404 here just means "not created yet"; without this it would count as a failed request.
    let res = http.get(`${BASE}/accounts/${i}`,
      { tags: { name: 'setup' }, responseCallback: http.expectedStatuses(200, 404) });
    if (res.status === 404) {
      res = http.post(`${BASE}/accounts`, JSON.stringify({ owner: `load-${i}`, openingBalance: 1000000000 }),
        { headers: JSON_HEADERS, tags: { name: 'setup' } });
    }
    if (res.status !== 200 && res.status !== 201) {
      throw new Error(`setup: account ${i} answered ${res.status}: ${res.body}`);
    }
    ids.push(JSON.parse(res.body).id);
  }
  return { ids };
}

function pick(ids) {
  return ids[Math.floor(Math.random() * ids.length)];
}

export default function (data) {
  const roll = Math.random();
  const a = pick(data.ids);
  if (roll < 0.5) {
    let b = pick(data.ids);
    while (b === a) b = pick(data.ids);
    const amount = (1 + Math.floor(Math.random() * 500)) / 100;
    const res = http.post(`${BASE}/transfers`,
      JSON.stringify({ fromAccountId: a, toAccountId: b, amount, reference: 'k6' }),
      { headers: { ...JSON_HEADERS, 'Idempotency-Key': `k6-${__VU}-${__ITER}-${Date.now()}` },
        tags: { name: 'POST /transfers' } });
    check(res, { 'transfer accepted': (r) => r.status === 201 || r.status === 422 });
  } else if (roll < 0.75) {
    const res = http.get(`${BASE}/accounts/${a}`, { tags: { name: 'GET /accounts/{id}' } });
    check(res, { 'balance read': (r) => r.status === 200 });
  } else {
    const res = http.get(`${BASE}/accounts/${a}/statement?limit=20`, { tags: { name: 'GET /accounts/{id}/statement' } });
    check(res, { 'statement read': (r) => r.status === 200 });
  }
}
