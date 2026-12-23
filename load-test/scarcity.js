// 稀缺競爭（規格書第 10.1 節 C01／C02、12.3 節）
// 所有 VU 先登入，等到同一個起跑時間才一起搶；遇到 429／503 用原 key 重試到拿到明確結果。
// 結束時對帳：保留數必須恰好等於 min(容量, VU 數)。
// 例：-e VUS=300 -e CAPACITY=100
import { check } from 'k6';
import {
  adminSession, createEvent, loginIfNeeded, newKey, reconcile, reserveUntilDefinitive, summarize, waitUntil,
} from './lib/common.js';

const VUS = Number(__ENV.VUS || 300);
const CAPACITY = Number(__ENV.CAPACITY || 100);
const START_DELAY_MS = Number(__ENV.START_DELAY_MS || 20000);

export const options = {
  scenarios: {
    scarcity: {
      executor: 'per-vu-iterations',
      vus: VUS,
      iterations: 1,
      maxDuration: '5m',
    },
  },
  thresholds: {
    'http_req_duration{type:reserve}': ['max>=0'],
    reserve_held_duration: ['p(95)<2000'],
    technical_failures: ['rate<0.01'],
    admission_rejects: ['rate>=0'],
    checks: ['rate==1'],
  },
  setupTimeout: '120s',
};

export function setup() {
  const admin = adminSession();
  const now = Date.now();
  const event = createEvent(admin, {
    name: `k6 scarcity ${CAPACITY}/${VUS} ${new Date(now).toISOString()}`,
    saleStartAt: now - 1000,
    saleEndAt: now + 24 * 3600 * 1000,
    ticketTypes: [{ name: '限量票', price: 1000, capacity: CAPACITY }],
  });
  const startAt = now + START_DELAY_MS;
  console.log(`scarcity: ${VUS} buyers for ${CAPACITY} tickets, start at ${new Date(startAt).toISOString()}`);
  return { ...event, startAt };
}

export default function (data) {
  loginIfNeeded();
  waitUntil(data.startAt);
  const outcome = reserveUntilDefinitive(data.ticketTypeIds[0], newKey());
  check(outcome, { '拿到明確結果（保留或售完）': (o) => o.result === 'held' || o.result === 'sold_out' });
}

export function teardown(data) {
  const report = reconcile(adminSession(), data.eventId);
  const type = report && report.ticketTypes[0];
  const expected = Math.min(CAPACITY, VUS);
  check(type, {
    [`保留數恰好 ${expected}`]: (t) => t && t.held + t.confirmed === expected,
    '沒有超賣（可售 ≥ 0 且差異 0）': (t) => t && t.available >= 0 && t.diff === 0,
  });
  if (type) {
    console.log(`scarcity result: held=${type.held} available=${type.available} capacity=${type.capacity}`);
  }
}

export function handleSummary(data) {
  return summarize(`scarcity-${CAPACITY}-of-${VUS}`, data);
}
