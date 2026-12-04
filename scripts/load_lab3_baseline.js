import http from 'k6/http';
import { check } from 'k6';
import { Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const LOGIN_EMAIL = __ENV.LOGIN_EMAIL || 'dealer@lab3.flashdrop.local';
const LOGIN_PASSWORD = __ENV.LOGIN_PASSWORD || 'FlashDropLab3!';

const availabilityDuration = new Trend('availability_duration', true);
const lotBidsDuration = new Trend('lot_bids_duration', true);

export const options = {
  vus: 20,
  duration: '30s',
  summaryTrendStats: ['avg', 'min', 'med', 'p(50)', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const res = http.post(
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

  const ok = check(res, {
    'login returned 200': (r) => r.status === 200,
    'login returned access_token': (r) => Boolean(r.json('access_token')),
  });

  if (!ok) {
    throw new Error(`Login failed with status ${res.status}: ${res.body}`);
  }

  return { token: res.json('access_token') };
}

function buildRandomCart(warehouseIndex) {
  const chosen = new Set();
  const items = [];
  while (items.length < 25) {
    const k = Math.floor(Math.random() * 50000);
    if (chosen.has(k)) {
      continue;
    }
    chosen.add(k);
    const g = warehouseIndex + 20 * k;
    items.push({
      sku_id: `00000000-0000-4000-8000-${g.toString(16).padStart(12, '0')}`,
      requested_qty: (g % 10) + 1,
    });
  }
  return items;
}

export default function (data) {
  const headers = {
    'Content-Type': 'application/json',
    Authorization: `Bearer ${data.token}`,
  };

  const warehouseIndex = Math.floor(Math.random() * 20) + 1;
  const warehouseId = `WH-${String(warehouseIndex).padStart(2, '0')}`;
  const availabilityPayload = JSON.stringify({
    warehouse_id: warehouseId,
    items: buildRandomCart(warehouseIndex),
  });

  const availRes = http.post(`${BASE_URL}/availability`, availabilityPayload, {
    headers,
    tags: { name: 'POST /availability' },
  });
  availabilityDuration.add(availRes.timings.duration);

  check(availRes, {
    'availability status 200': (r) => r.status === 200,
    'availability returned 25 items': (r) => {
      try {
        const body = r.json();
        return Array.isArray(body.items) && body.items.length === 25;
      } catch (_) {
        return false;
      }
    },
  });

  const lotIndex = Math.floor(Math.random() * 1000) + 1;
  const lotId = `22222222-2222-4222-8222-${lotIndex.toString(16).padStart(12, '0')}`;
  const bidsRes = http.get(`${BASE_URL}/lots/${lotId}/bids?limit=20`, {
    headers: { Authorization: `Bearer ${data.token}` },
    tags: { name: 'GET /lots/{id}/bids' },
  });
  lotBidsDuration.add(bidsRes.timings.duration);

  check(bidsRes, {
    'lot bids status 200': (r) => r.status === 200,
    'lot bids returned 20 rows': (r) => {
      try {
        const body = r.json();
        return Array.isArray(body) && body.length === 20;
      } catch (_) {
        return false;
      }
    },
  });
}

function fmtMs(val) {
  return typeof val === 'number' ? val.toFixed(2) : 'n/a';
}

function formatTrendLine(label, metric) {
  const v = (metric && metric.values) || {};
  return `  ${label.padEnd(26)} p50=${fmtMs(v['p(50)'])}ms  p95=${fmtMs(v['p(95)'])}ms  p99=${fmtMs(v['p(99)'])}ms  avg=${fmtMs(v.avg)}ms`;
}

export function handleSummary(data) {
  const m = data.metrics || {};
  const reqs = (m.http_reqs && m.http_reqs.values) || {};
  const failed = (m.http_req_failed && m.http_req_failed.values) || {};
  const errPct = typeof failed.rate === 'number' ? (failed.rate * 100).toFixed(2) : 'n/a';
  const reqRate = typeof reqs.rate === 'number' ? reqs.rate.toFixed(2) : 'n/a';

  const summary = [
    '',
    '=== Lab 3 Stage 1 Baseline Load Summary (20 VUs, 30s) ===',
    `  Total HTTP requests : ${reqs.count ?? 0}`,
    `  Request rate        : ${reqRate} req/s`,
    `  HTTP error rate     : ${errPct}%`,
    formatTrendLine('http_req_duration (all)', m.http_req_duration),
    formatTrendLine('POST /availability', m.availability_duration),
    formatTrendLine('GET /lots/{id}/bids', m.lot_bids_duration),
    '==========================================================',
    '',
  ].join('\n');

  return { stdout: summary };
}
