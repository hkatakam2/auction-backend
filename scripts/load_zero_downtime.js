import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const LOGIN_EMAIL = __ENV.LOGIN_EMAIL || 'dealer@zerodowntime.flashdrop.local';
const LOGIN_PASSWORD = __ENV.LOGIN_PASSWORD || 'FlashDropLab3!';
const SEEDED_LOTS_COUNT = Number(__ENV.SEEDED_LOTS_COUNT || 50000);
const DURATION = __ENV.DURATION || '300s';

const postLotDuration = new Trend('post_lot_duration', true);
const getLotDuration = new Trend('get_lot_duration', true);
const postErrors = new Counter('post_lot_errors');
const getErrors = new Counter('get_lot_errors');

// Each iteration executes 1 POST /lots + 1 GET /lots/{id} = 2 HTTP requests.
// 15 iterations per 2 seconds = 7.5 iterations/sec = 15 HTTP requests/sec.
export const options = {
  scenarios: {
    continuous_lots_rw: {
      executor: 'constant-arrival-rate',
      rate: 15,
      timeUnit: '2s',
      duration: DURATION,
      preAllocatedVUs: 10,
      maxVUs: 40,
      gracefulStop: '10s',
    },
  },
  thresholds: {
    http_req_failed: ['rate==0'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(50)', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const loginRes = http.post(
    `${BASE_URL}/auth/login`,
    JSON.stringify({
      email: LOGIN_EMAIL,
      password: LOGIN_PASSWORD,
    }),
    {
      headers: { 'Content-Type': 'application/json' },
      tags: { name: 'POST /auth/login' },
    }
  );

  const ok = check(loginRes, {
    'login returned 200': (r) => r.status === 200,
    'login returned access_token': (r) => Boolean(r.json('access_token')),
  });
  if (!ok) {
    throw new Error(`Login failed (${loginRes.status}): ${loginRes.body}`);
  }

  return {
    token: loginRes.json('access_token'),
    dealerId: __ENV.DEALER_ID || '55555555-5555-4555-8555-000000000001',
  };
}

function seededLotId(idx) {
  return `44444444-4444-4444-8444-${idx.toString(16).padStart(12, '0')}`;
}

export default function (data) {
  const headers = {
    'Content-Type': 'application/json',
    Authorization: `Bearer ${data.token}`,
  };

  const closeTime = new Date(Date.now() + 2 * 3600 * 1000).toISOString();
  const amount = 10000 + ((__ITER % 500) * 100);
  const payload = JSON.stringify({
    seller_dealer_id: data.dealerId,
    title: `Live Load Lot VU${__VU}-${__ITER}`,
    description: 'Zero-downtime expand-and-contract verification',
    starting_price_cents: amount,
    min_increment_cents: 100,
    close_time: closeTime,
  });

  const postRes = http.post(`${BASE_URL}/lots`, payload, {
    headers,
    tags: { name: 'POST /lots' },
  });
  postLotDuration.add(postRes.timings.duration);

  let createdId = null;
  const postOk = check(postRes, {
    'POST /lots status 201': (r) => r.status === 201,
    'POST /lots has positive starting_amount_cents': (r) => {
      try {
        const body = r.json();
        createdId = body.id;
        return typeof body.starting_amount_cents === 'number' && body.starting_amount_cents > 0;
      } catch (_) {
        return false;
      }
    },
    'POST /lots has valid currency_code': (r) => {
      try {
        return ['USD', 'CAD', 'EUR'].includes(r.json().currency_code);
      } catch (_) {
        return false;
      }
    },
  });
  if (!postOk) {
    postErrors.add(1);
  }

  // Alternate reading the freshly written lot and a random pre-seeded lot.
  const targetId =
    createdId && __ITER % 2 === 0
      ? createdId
      : seededLotId(Math.floor(Math.random() * SEEDED_LOTS_COUNT) + 1);

  const getRes = http.get(`${BASE_URL}/lots/${targetId}`, {
    headers: { Authorization: `Bearer ${data.token}` },
    tags: { name: 'GET /lots/{id}' },
  });
  getLotDuration.add(getRes.timings.duration);

  const getOk = check(getRes, {
    'GET /lots/{id} status 200': (r) => r.status === 200,
    'GET /lots/{id} has positive starting_amount_cents': (r) => {
      try {
        const body = r.json();
        return typeof body.starting_amount_cents === 'number' && body.starting_amount_cents > 0;
      } catch (_) {
        return false;
      }
    },
    'GET /lots/{id} has valid currency_code': (r) => {
      try {
        return ['USD', 'CAD', 'EUR'].includes(r.json().currency_code);
      } catch (_) {
        return false;
      }
    },
  });
  if (!getOk) {
    getErrors.add(1);
  }
}

export function handleSummary(data) {
  const m = data.metrics || {};
  const reqs = (m.http_reqs && m.http_reqs.values) || {};
  const failed = (m.http_req_failed && m.http_req_failed.values) || {};
  const checks = (m.checks && m.checks.values) || {};
  const dur = (m.http_req_duration && m.http_req_duration.values) || {};

  const totalRequests = reqs.count || 0;
  const failedRequests = failed.passes || 0;
  const failedRate = typeof failed.rate === 'number' ? failed.rate : 0;
  const checksFailed = checks.fails || 0;
  const reqRate = typeof reqs.rate === 'number' ? reqs.rate.toFixed(2) : '0.00';

  const summaryText = [
    '',
    '=== Zero-Downtime Expand-and-Contract k6 Summary ===',
    `  Total HTTP requests : ${totalRequests}`,
    `  Failed HTTP requests: ${failedRequests} (${(failedRate * 100).toFixed(4)}%)`,
    `  Failed checks       : ${checksFailed}`,
    `  Request rate        : ${reqRate} req/s`,
    `  Latency (all)       : p50=${(dur['p(50)'] || 0).toFixed(2)}ms  p95=${(dur['p(95)'] || 0).toFixed(2)}ms  p99=${(dur['p(99)'] || 0).toFixed(2)}ms`,
    '===================================================',
    '',
  ].join('\n');

  const out = { stdout: summaryText };
  if (__ENV.SUMMARY_OUT) {
    out[__ENV.SUMMARY_OUT] = JSON.stringify({
      total_requests: totalRequests,
      failed_requests: failedRequests,
      failed_rate: failedRate,
      checks_failed: checksFailed,
      req_rate: Number(reqRate),
    });
  }
  return out;
}
