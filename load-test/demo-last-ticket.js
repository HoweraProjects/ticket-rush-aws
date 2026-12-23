// 現場展示：最後一張票（規格書第 12.3、15 節）
// 容量 1，50 人在同一瞬間搶；印出得標者，以及每個請求由哪個節點處理。
// 例：-e VUS=50
import { check } from 'k6';
import {
  adminSession, createEvent, loginIfNeeded, myUsername, newKey, reconcile, reserveUntilDefinitive, summarize,
  waitUntil,
} from './lib/common.js';

const VUS = Number(__ENV.VUS || 50);
const START_DELAY_MS = Number(__ENV.START_DELAY_MS || 10000);

export const options = {
  scenarios: {
    lastTicket: { executor: 'per-vu-iterations', vus: VUS, iterations: 1, maxDuration: '2m' },
  },
  thresholds: {
    technical_failures: ['rate<0.01'],
    checks: ['rate==1'],
  },
  setupTimeout: '60s',
};

export function setup() {
  const admin = adminSession();
  const now = Date.now();
  const event = createEvent(admin, {
    name: `最後一張票 ${new Date(now).toISOString()}`,
    saleStartAt: now - 1000,
    saleEndAt: now + 3600 * 1000,
    ticketTypes: [{ name: '最後一張', price: 1000, capacity: 1 }],
  });
  const startAt = now + START_DELAY_MS;
  console.log(`last ticket: ${VUS} buyers, 1 ticket, go at ${new Date(startAt).toISOString()}`);
  return { ...event, startAt };
}

export default function (data) {
  loginIfNeeded();
  waitUntil(data.startAt);
  const outcome = reserveUntilDefinitive(data.ticketTypeIds[0], newKey());
  if (outcome.result === 'held') {
    console.log(`*** WINNER: ${myUsername()} got order #${outcome.res.json('orderId')} on node ${outcome.node} ***`);
  } else {
    console.log(`${myUsername()} → ${outcome.result} (node ${outcome.node})`);
  }
  check(outcome, { '拿到明確結果': (o) => o.result === 'held' || o.result === 'sold_out' });
}

export function teardown(data) {
  const report = reconcile(adminSession(), data.eventId);
  check(report, { '恰好一位得標者': (r) => r && r.ticketTypes[0].held === 1 && r.ticketTypes[0].available === 0 });
}

export function handleSummary(data) {
  return summarize('demo-last-ticket', data);
}
